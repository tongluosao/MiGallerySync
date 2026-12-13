#include "journal.h"

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#ifdef _WIN32
#include <io.h>
#endif

#include "json_lite.h"

#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif
#ifndef O_BINARY
#define O_BINARY 0
#endif

namespace mgs {
namespace {

constexpr size_t kReadChunk = 64 * 1024;
constexpr size_t kMaxLineBytes = 8 * 1024;
constexpr size_t kMaxSeen = 300 * 1024;

void set_err(std::string* err, const char* fmt, const char* detail) {
    if (!err) return;
    char buf[160];
    snprintf(buf, sizeof(buf), fmt, detail ? detail : "");
    *err = buf;
}

int sync_fd(int fd) {
#ifdef _WIN32
    return _commit(fd);
#else
    return fsync(fd);
#endif
}

bool truncate_file(int fd, uint64_t size) {
#ifdef _WIN32
    return _chsize_s(fd, static_cast<long long>(size)) == 0;
#else
    return ftruncate(fd, static_cast<off_t>(size)) == 0;
#endif
}

}  // namespace

std::string journal_escape(const std::string& text) {
    std::string out;
    out.reserve(text.size() + 8);
    for (unsigned char c : text) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char esc[8];
                    snprintf(esc, sizeof(esc), "\\u%04x", c);
                    out += esc;
                } else {
                    out += static_cast<char>(c);
                }
        }
    }
    return out;
}

Journal::~Journal() { close(); }

uint64_t Journal::key_hash(const std::string& rel_path, int64_t size, int64_t mtime) {
    uint64_t h = 1469598103934665603ull;  // FNV-1a
    auto mix = [&h](const char* data, size_t len) {
        for (size_t i = 0; i < len; ++i) {
            h ^= static_cast<unsigned char>(data[i]);
            h *= 1099511628211ull;
        }
    };
    mix(rel_path.data(), rel_path.size());
    const char sep = '\x1f';
    mix(&sep, 1);
    const std::string size_text = std::to_string(size);
    mix(size_text.data(), size_text.size());
    mix(&sep, 1);
    const std::string mtime_text = std::to_string(mtime);
    mix(mtime_text.data(), mtime_text.size());
    return h;
}

bool Journal::seen(const std::string& rel_path, int64_t size, int64_t mtime) const {
    return seen_.find(key_hash(rel_path, size, mtime)) != seen_.end();
}

bool Journal::replay(const std::string& line) {
    if (line.empty()) return false;
    json::Value value;
    char err[96] = {};
    if (!json::parse(line.data(), line.size(), &value, err, sizeof(err)) || !value.is_object()) {
        return false;
    }
    const json::Value* op = value.find("op");
    const json::Value* path = value.find("path");
    const json::Value* size = value.find("size");
    const json::Value* mtime = value.find("mtime");
    if (!op || !op->is_string() || !path || !path->is_string() || !size || !size->is_number() ||
        !mtime || !mtime->is_number()) {
        return false;
    }
    ++records_;
    if (op->str == "add" && seen_.size() < kMaxSeen) {
        seen_.insert(key_hash(path->str, static_cast<int64_t>(size->number),
                              static_cast<int64_t>(mtime->number)));
    }
    return true;
}

bool Journal::open(const std::string& path, std::string* err) {
    close();
    path_ = path;
    int fd = ::open(path.c_str(), O_RDWR | O_APPEND | O_CREAT | O_CLOEXEC | O_BINARY, 0600);
    if (fd < 0) {
        set_err(err, "journal open: %s", strerror(errno));
        return false;
    }
#ifndef _WIN32
    fchmod(fd, 0600);
#endif
    fd_ = fd;

    std::string pending;
    std::string chunk;
    chunk.resize(kReadChunk);
    uint64_t good = 0;  // byte offset just past the last valid record
    bool corrupt = false;
    while (!corrupt) {
        ssize_t n = ::read(fd, chunk.data(), chunk.size());
        if (n < 0) {
            if (errno == EINTR) continue;
            set_err(err, "journal read: %s", strerror(errno));
            close();
            return false;
        }
        if (n == 0) break;
        pending.append(chunk.data(), static_cast<size_t>(n));
        size_t start = 0;
        while (true) {
            size_t nl = pending.find('\n', start);
            if (nl == std::string::npos) break;
            const std::string line = pending.substr(start, nl - start);
            if (!replay(line)) {
                corrupt = true;
                break;
            }
            good += static_cast<uint64_t>(nl - start) + 1;
            start = nl + 1;
        }
        if (corrupt) break;
        if (start > 0) pending.erase(0, start);
        if (pending.size() > kMaxLineBytes) {  // no newline in sight: treat as corrupt
            corrupt = true;
            break;
        }
    }

    const off_t end = lseek(fd, 0, SEEK_END);
    if (end > static_cast<off_t>(good)) {
        truncated_bytes_ = static_cast<uint64_t>(end) - good;
        if (!truncate_file(fd, good)) {
            set_err(err, "journal truncate: %s", strerror(errno));
            close();
            return false;
        }
    }
    return true;
}

void Journal::close() {
    if (fd_ >= 0) {
        if (unsynced_ > 0) sync_fd(fd_);
        ::close(fd_);
    }
    fd_ = -1;
    path_.clear();
    records_ = 0;
    truncated_bytes_ = 0;
    unsynced_ = 0;
    seen_.clear();
}

bool Journal::write_all(const char* data, size_t len, std::string* err) {
    size_t off = 0;
    while (off < len) {
        ssize_t w = ::write(fd_, data + off, len - off);
        if (w < 0) {
            if (errno == EINTR) continue;
            set_err(err, "journal write: %s", strerror(errno));
            return false;
        }
        off += static_cast<size_t>(w);
    }
    return true;
}

bool Journal::append_add(const std::string& rel_path, int64_t size, int64_t mtime, int64_t ts,
                         std::string* err) {
    if (fd_ < 0) {
        set_err(err, "journal not open%s", nullptr);
        return false;
    }
    const std::string line = "{\"op\":\"add\",\"path\":\"" + journal_escape(rel_path) +
                             "\",\"size\":" + std::to_string(size) + ",\"mtime\":" +
                             std::to_string(mtime) + ",\"ts\":" + std::to_string(ts) + "}\n";
    if (!write_all(line.data(), line.size(), err)) return false;
    ++records_;
    if (seen_.size() < kMaxSeen) seen_.insert(key_hash(rel_path, size, mtime));
    if (sync_every_ > 0 && ++unsynced_ >= sync_every_) {
        sync_fd(fd_);
        unsynced_ = 0;
    }
    return true;
}

}  // namespace mgs
