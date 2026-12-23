#pragma once

// Downloaded-origin sidecar: records media bytes landed by the module's
// download/restore path so the upload scanner does not queue them back for an
// upload probe. Header-only so every host test binary that compiles
// download_queue.cpp or scanner.cpp gets the implementation without new build
// inputs.

#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <fcntl.h>
#include <map>
#include <mutex>
#include <string>
#include <sys/stat.h>
#ifdef _WIN32
#include <io.h>
#else
#include <unistd.h>
#endif

namespace mgs::origin {

struct Entry {
    int64_t size = 0;
    int64_t ts = 0;
};

using Index = std::map<std::string, Entry>;

inline int origin_open_flags(int flags) {
#ifdef O_CLOEXEC
    return flags | O_CLOEXEC;
#else
    return flags;
#endif
}

inline int origin_fsync(int fd) {
#ifdef _WIN32
    return ::_commit(fd);
#else
    return ::fsync(fd);
#endif
}

inline const char* kLedgerName = "downloaded_origin.tsv";
inline constexpr size_t kMaxLedgerBytes = 64u * 1024u * 1024u;

inline std::string hex_encode(const std::string& input) {
    static const char* kHex = "0123456789abcdef";
    std::string out;
    out.reserve(input.size() * 2);
    for (unsigned char c : input) {
        out.push_back(kHex[c >> 4]);
        out.push_back(kHex[c & 0x0f]);
    }
    return out;
}

inline bool hex_decode(const std::string& input, std::string* out) {
    if (!out || input.empty() || (input.size() % 2) != 0) return false;
    auto nibble = [](char c) -> int {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    };
    out->clear();
    out->reserve(input.size() / 2);
    for (size_t i = 0; i < input.size(); i += 2) {
        const int hi = nibble(input[i]);
        const int lo = nibble(input[i + 1]);
        if (hi < 0 || lo < 0) return false;
        out->push_back(static_cast<char>((hi << 4) | lo));
    }
    return true;
}

inline std::string ledger_path(const std::string& data_dir) {
    return data_dir + "/" + kLedgerName;
}

// Appends one absolute path + landed size. Best effort: a failed append must
// never fail a completed download (the worst case is one later upload probe).
inline bool append_downloaded(const std::string& data_dir, const std::string& abs_path,
                              int64_t size) {
    if (data_dir.empty() || abs_path.empty() || size <= 0) return false;
    const int64_t now_s = static_cast<int64_t>(time(nullptr));
    const std::string line = hex_encode(abs_path) + "\t" + std::to_string(size) + "\t" +
                             std::to_string(now_s) + "\n";
    static std::mutex mu;
    std::lock_guard<std::mutex> lock(mu);
    const std::string path = ledger_path(data_dir);
    const int fd = ::open(path.c_str(),
                           origin_open_flags(O_WRONLY | O_CREAT | O_APPEND), 0600);
    if (fd < 0) return false;
    size_t off = 0;
    bool ok = true;
    while (off < line.size()) {
        const ssize_t n = ::write(fd, line.data() + off, line.size() - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            ok = false;
            break;
        }
        if (n == 0) {
            ok = false;
            break;
        }
        off += static_cast<size_t>(n);
    }
    if (ok && origin_fsync(fd) != 0) ok = false;
    ::close(fd);
    return ok;
}

// Loads <data_dir>/downloaded_origin.tsv. A missing file is an empty index.
// Malformed/oversized lines are ignored; the last valid line for a path wins.
inline bool load_downloaded(const std::string& data_dir, Index* out) {
    if (!out) return false;
    out->clear();
    if (data_dir.empty()) return false;
    const std::string path = ledger_path(data_dir);
    const int fd = ::open(path.c_str(), origin_open_flags(O_RDONLY));
    if (fd < 0) return errno == ENOENT;
    struct stat st;
    if (::fstat(fd, &st) != 0 || st.st_size < 0 ||
        static_cast<uint64_t>(st.st_size) > kMaxLedgerBytes) {
        ::close(fd);
        return false;
    }
    std::string body;
    body.resize(static_cast<size_t>(st.st_size));
    size_t got = 0;
    while (got < body.size()) {
        const ssize_t n = ::read(fd, &body[got], body.size() - got);
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (n == 0) break;
        got += static_cast<size_t>(n);
    }
    ::close(fd);
    size_t pos = 0;
    while (pos < got) {
        size_t end = body.find('\n', pos);
        if (end == std::string::npos) end = got;
        const std::string line = body.substr(pos, end - pos);
        pos = end + 1;
        const size_t tab1 = line.find('\t');
        if (tab1 == std::string::npos) continue;
        const size_t tab2 = line.find('\t', tab1 + 1);
        if (tab2 == std::string::npos) continue;
        std::string abs_path;
        if (!hex_decode(line.substr(0, tab1), &abs_path)) continue;
        const std::string size_text = line.substr(tab1 + 1, tab2 - tab1 - 1);
        const std::string ts_text = line.substr(tab2 + 1);
        char* size_end = nullptr;
        const long long size = std::strtoll(size_text.c_str(), &size_end, 10);
        if (!size_end || *size_end != '\0' || size <= 0) continue;
        char* ts_end = nullptr;
        const long long ts = std::strtoll(ts_text.c_str(), &ts_end, 10);
        const int64_t ts_value = (ts_end && *ts_end == '\0' && ts > 0) ? ts : 0;
        (*out)[abs_path] = Entry{static_cast<int64_t>(size), ts_value};
    }
    return true;
}

inline bool has_downloaded(const Index& index, const std::string& abs_path, int64_t size) {
    const auto it = index.find(abs_path);
    return it != index.end() && it->second.size == size;
}

}  // namespace mgs::origin
