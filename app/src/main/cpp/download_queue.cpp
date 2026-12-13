// P1b: native download queue. See download_queue.h for the contract.
//
// The queue is a state machine over the remote tree. Everything that touches
// the network or the filesystem goes through an injected interface, so the host
// tests drive every failure branch without a device, a socket or a real clock.

#include "download_queue.h"

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <deque>
#include <utility>

#include <fcntl.h>
#include <sys/stat.h>

#ifdef _WIN32
#include <io.h>
#include <windows.h>
#else
#include <dirent.h>
#include <sys/statvfs.h>
#include <unistd.h>
#endif

#include "journal.h"
#include "json_lite.h"
#include "preview_cloud.h"

namespace mgs {

namespace {

constexpr size_t kMaxStateBytes = 4 * 1024 * 1024;
constexpr size_t kCompactEvery = 1000;
constexpr size_t kHeadProbeBytes = 4096;
constexpr int kListRetries = 3;
constexpr int kMaxRangeResync = 2;

void set_err(std::string* err, const std::string& text) {
    if (err) *err = text;
}

std::string lower_copy(std::string text) {
    for (char& c : text) c = static_cast<char>(::tolower(static_cast<unsigned char>(c)));
    return text;
}

bool starts_with(const std::string& text, const char* prefix) {
    return text.rfind(prefix, 0) == 0;
}

bool ends_with_ci(const std::string& text, const char* suffix) {
    const std::string lower = lower_copy(text);
    const std::string tail = lower_copy(suffix);
    return lower.size() >= tail.size() && lower.compare(lower.size() - tail.size(), tail.size(), tail) == 0;
}

int64_t unix_now() { return static_cast<int64_t>(std::time(nullptr)); }

std::string trim_copy(const std::string& text) {
    size_t begin = 0;
    size_t end = text.size();
    while (begin < end && static_cast<unsigned char>(text[begin]) <= 0x20) ++begin;
    while (end > begin && static_cast<unsigned char>(text[end - 1]) <= 0x20) --end;
    return text.substr(begin, end - begin);
}

bool parse_int64_text(const std::string& text, int64_t* out) {
    if (text.empty() || text.size() > 20) return false;
    int64_t value = 0;
    for (char c : text) {
        if (c < '0' || c > '9') return false;
        if (value > (INT64_MAX - (c - '0')) / 10) return false;
        value = value * 10 + (c - '0');
    }
    *out = value;
    return true;
}

int status_from_code(const std::string& code) {
    const std::string lower = lower_copy(code);
    if (!starts_with(lower, "http_")) return 0;
    int64_t value = 0;
    if (!parse_int64_text(lower.substr(5), &value) || value < 100 || value > 599) return 0;
    return static_cast<int>(value);
}

// 5xx, 429, timeouts and transport hiccups are worth retrying; auth/4xx and
// integrity failures are not.
bool retryable_code(const std::string& code, int status) {
    const int effective = status != 0 ? status : status_from_code(code);
    if (effective == 408 || effective == 425 || effective == 429) return true;
    if (effective >= 500) return true;
    const std::string lower = lower_copy(code);
    return lower == "timeout" || lower == "connectfailed" || lower == "resolvefailed" ||
           lower == "recvfailed" || lower == "sendfailed" || lower == "tlshandshake" ||
           lower == "tlsunavailable" || lower == "badresponse" || lower == "local_io";
}

std::string json_quote(const std::string& text) { return "\"" + journal_escape(text) + "\""; }

const char* json_str(const json::Value* object, const char* key) {
    if (!object) return "";
    const json::Value* value = object->find(key);
    return value && value->is_string() ? value->str.c_str() : "";
}

std::string json_string(const json::Value* object, const char* key) { return json_str(object, key); }

int64_t json_number(const json::Value* object, const char* key, int64_t fallback) {
    if (!object) return fallback;
    const json::Value* value = object->find(key);
    if (!value || !value->is_number()) return fallback;
    return static_cast<int64_t>(value->number);
}

bool json_bool(const json::Value* object, const char* key, bool fallback) {
    if (!object) return fallback;
    const json::Value* value = object->find(key);
    if (!value || !value->is_bool()) return fallback;
    return value->boolean;
}

std::string parent_dir(const std::string& path) {
    const size_t slash = path.rfind('/');
    return slash == std::string::npos ? std::string() : path.substr(0, slash);
}

}  // namespace

// ---------------------------------------------------------------------------
// Contract helpers

const char* dl_state_name(DlState state) {
    switch (state) {
        case DlState::Pending: return "pending";
        case DlState::Active: return "active";
        case DlState::Planned: return "planned";
        case DlState::Done: return "done";
        case DlState::Skip: return "skip";
        case DlState::Conflict: return "conflict";
        case DlState::Failed: return "failed";
        case DlState::Quarantined: return "quarantined";
    }
    return "pending";
}

DlState dl_state_from_name(const std::string& name) {
    if (name == "active") return DlState::Active;
    if (name == "planned") return DlState::Planned;
    if (name == "done") return DlState::Done;
    if (name == "skip") return DlState::Skip;
    if (name == "conflict") return DlState::Conflict;
    if (name == "failed") return DlState::Failed;
    if (name == "quarantined") return DlState::Quarantined;
    return DlState::Pending;
}

bool dl_state_terminal(DlState state) {
    switch (state) {
        case DlState::Pending:
        case DlState::Active:
        case DlState::Planned: return false;
        default: return true;
    }
}

int64_t download_retry_delay_ms(int attempt) {
    static const int64_t kDelays[] = {5000, 30000, 120000, 600000, 1800000, 7200000};
    if (attempt < 1 || attempt > kDlMaxAttempts) return 0;
    return kDelays[attempt - 1];
}

int64_t download_corrupt_delay_ms(int attempt) {
    static const int64_t kDelays[] = {60000, 300000, 1800000, 7200000, 21600000, 21600000};
    if (attempt < 1 || attempt > kDlMaxAttempts) return 0;
    return kDelays[attempt - 1];
}

DlFailure classify_download_failure(const std::string& code, int status) {
    const int effective = status != 0 ? status : status_from_code(code);
    const std::string lower = lower_copy(code);
    if (lower == "hash_mismatch" || lower == "contentlengthmismatch" ||
        lower == "length_mismatch" || lower == "zero_payload" || lower == "bad_signature") {
        return DlFailure::Corrupt;
    }
    if (effective == 401 || effective == 403 || effective == 404 || effective == 400 ||
        effective == 405 || effective == 507) {
        return DlFailure::Terminal;
    }
    if (retryable_code(code, effective)) return DlFailure::Retry;
    return DlFailure::Terminal;
}

const char* dl_failure_name(DlFailure failure) {
    switch (failure) {
        case DlFailure::Retry: return "retry";
        case DlFailure::Terminal: return "terminal";
        case DlFailure::Corrupt: return "corrupt";
    }
    return "terminal";
}

bool dl_all_zero(const unsigned char* data, size_t len) {
    if (!data || len == 0) return false;
    for (size_t i = 0; i < len; ++i) {
        if (data[i] != 0) return false;
    }
    return true;
}

bool dl_media_signature_ok(const std::string& rel, const unsigned char* head, size_t len) {
    (void)rel;
    if (!head || len < 2) return false;
    if (len >= 3 && head[0] == 0xFF && head[1] == 0xD8 && head[2] == 0xFF) return true;  // JPEG
    if (len >= 8 && std::memcmp(head, "\x89PNG\r\n\x1a\n", 8) == 0) return true;         // PNG
    if (len >= 6 && (std::memcmp(head, "GIF87a", 6) == 0 || std::memcmp(head, "GIF89a", 6) == 0)) {
        return true;  // GIF
    }
    if (len >= 12 && std::memcmp(head, "RIFF", 4) == 0 && std::memcmp(head + 8, "WEBP", 4) == 0) {
        return true;  // WebP
    }
    if (len >= 12 && std::memcmp(head + 4, "ftyp", 4) == 0) return true;  // MP4/MOV/HEIC
    if (len >= 4 && head[0] == 0x49 && head[1] == 0x49 && head[2] == 0x2A && head[3] == 0x00) {
        return true;  // TIFF (little endian)
    }
    if (len >= 4 && head[0] == 0x4D && head[1] == 0x4D && head[2] == 0x00 && head[3] == 0x2A) {
        return true;  // TIFF (big endian)
    }
    if (len >= 2 && head[0] == 0x42 && head[1] == 0x4D) return true;  // BMP
    return false;
}

const char* dl_payload_gate(const std::string& rel, const unsigned char* head, size_t len) {
    if (!head || len == 0) return "";
    if (dl_all_zero(head, len)) return "zero_payload";
    const bool promises_container =
            ends_with_ci(rel, ".jpg") || ends_with_ci(rel, ".jpeg") || ends_with_ci(rel, ".png") ||
            ends_with_ci(rel, ".gif") || ends_with_ci(rel, ".webp") || ends_with_ci(rel, ".heic") ||
            ends_with_ci(rel, ".heif") || ends_with_ci(rel, ".mp4") || ends_with_ci(rel, ".mov") ||
            ends_with_ci(rel, ".3gp") || ends_with_ci(rel, ".tif") || ends_with_ci(rel, ".tiff") ||
            ends_with_ci(rel, ".bmp");
    if (!promises_container) return "";
    return dl_media_signature_ok(rel, head, len) ? "" : "bad_signature";
}

bool dl_parse_content_range(const std::string& value, int64_t* start, int64_t* total) {
    if (start) *start = -1;
    if (total) *total = -1;
    const std::string text = trim_copy(value);
    const std::string lower = lower_copy(text);
    if (!starts_with(lower, "bytes ")) return false;
    const std::string rest = text.substr(6);
    const size_t dash = rest.find('-');
    const size_t slash = rest.find('/');
    if (dash == std::string::npos || slash == std::string::npos || dash > slash) return false;
    int64_t first = 0;
    int64_t last = 0;
    if (!parse_int64_text(rest.substr(0, dash), &first)) return false;
    if (!parse_int64_text(rest.substr(dash + 1, slash - dash - 1), &last)) return false;
    if (last < first) return false;
    int64_t resource = -1;
    const std::string resource_text = rest.substr(slash + 1);
    if (resource_text != "*" && !parse_int64_text(resource_text, &resource)) return false;
    if (start) *start = first;
    if (total) *total = resource;
    return true;
}

// ---------------------------------------------------------------------------
// Probe cache

DlProbeCache::DlProbeCache(int64_t ttl_ms, size_t max_entries)
    : ttl_ms_(ttl_ms), max_entries_(max_entries) {}

bool DlProbeCache::lookup(const std::string& rel, int64_t now_ms, int64_t* size) const {
    const auto it = entries_.find(rel);
    if (it == entries_.end()) return false;
    if (ttl_ms_ > 0 && now_ms - it->second.at_ms > ttl_ms_) return false;
    if (size) *size = it->second.size;
    return true;
}

void DlProbeCache::store(const std::string& rel, int64_t size, int64_t now_ms) {
    if (max_entries_ > 0 && entries_.size() >= max_entries_ &&
        entries_.find(rel) == entries_.end()) {
        auto oldest = entries_.begin();
        for (auto it = entries_.begin(); it != entries_.end(); ++it) {
            if (it->second.at_ms < oldest->second.at_ms) oldest = it;
        }
        entries_.erase(oldest);
    }
    Entry entry;
    entry.size = size;
    entry.at_ms = now_ms;
    entries_[rel] = entry;
}

void DlProbeCache::invalidate(const std::string& rel) { entries_.erase(rel); }

size_t DlProbeCache::size() const { return entries_.size(); }

// ---------------------------------------------------------------------------
// Guard policy

bool download_start_allowed(const GuardState& guard) {
    if (guard.safe_lock || guard.crash_flag || !guard.config_valid) return false;
    if (!guard.download_enabled) return false;
    if (guard.download_dry_run) return true;
    return guard.mode != Mode::ReadOnly;
}

bool p1b_event_pending(int64_t events, int64_t last_events) {
    // events == 0 is the initial publish ("watching, nothing seen yet"), and an
    // unchanged count means the previous event already ran a cycle.
    return events > 0 && events != last_events;
}

bool download_album_mapping(const GuardState& guard) {
    return guard.download_album_mode && guard.download_album_allowed;
}

RestoreLanding download_landing_mode(const GuardState& guard) {
    return download_album_mapping(guard) ? RestoreLanding::Album : RestoreLanding::Mirror;
}

std::string download_local_root(const GuardState& guard, const std::string& storage_root) {
    (void)guard;
    if (storage_root.empty()) return std::string();
    // OS4 t1: the mirror/conflict fallback lives in a HIDDEN directory so MIUI's
    // media scanner never indexes it as a second "MiGallerySync" album while the
    // default landing is the original album (guard: download.mode=album). Same
    // layout as OS1/OS3.
    return dav::normalize_root(storage_root) + "/DCIM/.mgs-mirror";
}

// ---------------------------------------------------------------------------
// Production remote side over mgs::dav

namespace {

class DavDownload : public DownloadDav {
  public:
    DavDownload(dav::Options options, std::string user, std::string pass)
        : options_(std::move(options)), user_(std::move(user)), pass_(std::move(pass)) {}

    bool list(const dav::Url& url_in, std::string* xml, std::string* code) override {
        const dav::Url url = with_auth(url_in);
        dav::Options options = options_;
        options.max_body_bytes = 8 * 1024 * 1024;
        const dav::Result result = dav::propfind_list(url, 1, options);
        if (result.error != dav::Error::Ok) {
            // A non-2xx answer also sets Result::error=HttpStatus; keep the
            // numeric status so 5xx retries and 401/403 stay terminal.
            *code = result.error == dav::Error::HttpStatus && result.status > 0
                            ? "http_" + std::to_string(result.status)
                            : dav::error_name(result.error);
            return false;
        }
        if (result.status < 200 || result.status >= 300) {
            *code = "http_" + std::to_string(result.status);
            return false;
        }
        *xml = result.body;
        return true;
    }

    bool probe(const dav::Url& url_in, int64_t* size, int* status, std::string* code) override {
        const dav::Url url = with_auth(url_in);
        *status = 0;
        dav::Result head = dav::head_request(url, options_);
        bool need_propfind = true;
        if (head.error == dav::Error::Ok) {
            *status = head.status;
            if (head.status >= 200 && head.status < 300) {
                int64_t declared = -1;
                if (parse_int64_text(trim_copy(head.head.header("Content-Length")), &declared)) {
                    *size = declared;
                    return true;
                }
                // A 200 without a length is answered by PROPFIND Depth:0.
            } else if (head.status == 401 || head.status == 403 || head.status == 404 ||
                       head.status >= 500) {
                *code = "http_" + std::to_string(head.status);
                return false;
            }
            if (head.status == 405) need_propfind = true;
        } else if (head.error != dav::Error::HttpStatus) {
            *code = dav::error_name(head.error);
            return false;
        }
        (void)need_propfind;
        const dav::Result prop = dav::propfind_resource(url, options_);
        if (prop.error != dav::Error::Ok) {
            *code = dav::error_name(prop.error);
            return false;
        }
        if (prop.status < 200 || prop.status >= 300) {
            *status = prop.status;
            *code = "http_" + std::to_string(prop.status);
            return false;
        }
        if (prop.content_length >= 0) {
            *size = prop.content_length;
            *status = prop.status;
            return true;
        }
        *code = "no_length";
        return false;
    }

    void set_progress(ProgressFn fn) override {
        std::lock_guard<std::mutex> lock(progress_mu_);
        progress_ = std::move(fn);
    }

    bool get(const dav::Url& url_in, int fd, int64_t resume_from, int64_t max_bytes,
             int64_t* written, int64_t* total_size, std::string* code) override {
        const dav::Url url = with_auth(url_in);
        // Copy the options so two workers never share one progress callback, then
        // forward every chunk to the queue (dav::get_to_fd_range already calls
        // Options::progress after each 64 KiB piece).
        dav::Options options = options_;
        ProgressFn sink;
        {
            std::lock_guard<std::mutex> lock(progress_mu_);
            sink = progress_;
        }
        if (sink) {
            options.progress = [sink, fd](int64_t sent, int64_t total) {
                sink(fd, sent, total);
                return true;
            };
        }
        const dav::Result result = dav::get_to_fd_range(url, fd, options, resume_from, max_bytes);
        *written = result.bytes_read;
        *total_size = -1;
        const std::string content_range = result.head.header("Content-Range");
        int64_t first = -1;
        int64_t resource = -1;
        if (dl_parse_content_range(content_range, &first, &resource)) {
            if (first >= 0 && first != resume_from) {
                *code = "range_mismatch";
                return false;
            }
            *total_size = resource;
        }
        if (result.error != dav::Error::Ok) {
            *code = result.error == dav::Error::HttpStatus && result.status > 0
                            ? "http_" + std::to_string(result.status)
                            : dav::error_name(result.error);
            return false;
        }
        if (result.status == 200 && resume_from > 0) {
            // The server ignored the Range header and sent the whole resource;
            // the caller must truncate the .part file and start over.
            *code = "range_ignored";
            return false;
        }
        if (result.status != 200 && result.status != 206) {
            *code = "http_" + std::to_string(result.status);
            return false;
        }
        if (*total_size < 0 && result.content_length >= 0) {
            *total_size = result.content_length + (result.status == 206 ? resume_from : 0);
        }
        return true;
    }

  private:
    dav::Url with_auth(dav::Url url) const {
        if (!user_.empty() || !pass_.empty()) {
            url.user = user_;
            url.pass = pass_;
            url.has_userinfo = true;
        }
        return url;
    }

    dav::Options options_;
    std::string user_;
    std::string pass_;
    std::mutex progress_mu_;
    ProgressFn progress_;
};

}  // namespace

DownloadDav* make_download_dav(const dav::Options& options, const std::string& user,
                               const std::string& pass) {
    return new DavDownload(options, user, pass);
}

// ---------------------------------------------------------------------------
// Production local side (POSIX). The host test build injects a fake filesystem.

#ifndef _WIN32
namespace {

class PosixDownloadFs : public DownloadFs {
  public:
    bool exists(const std::string& path) override {
        struct stat st {};
        return lstat(path.c_str(), &st) == 0;
    }

    bool is_symlink(const std::string& path) override {
        struct stat st {};
        return lstat(path.c_str(), &st) == 0 && S_ISLNK(st.st_mode);
    }

    bool stat_file(const std::string& path, int64_t* size, int64_t* mtime) override {
        struct stat st {};
        if (lstat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) return false;
        if (size) *size = static_cast<int64_t>(st.st_size);
        if (mtime) *mtime = static_cast<int64_t>(st.st_mtime);
        return true;
    }

    bool mkdir_p(const std::string& path, std::string* err) override {
        if (path.empty()) {
            if (err) *err = "empty path";
            return false;
        }
        std::string cur = path.front() == '/' ? "/" : "";
        size_t i = path.front() == '/' ? 1 : 0;
        for (;;) {
            const size_t slash = path.find('/', i);
            const std::string comp =
                    path.substr(i, slash == std::string::npos ? std::string::npos : slash - i);
            if (!comp.empty()) {
                if (!cur.empty() && cur.back() != '/') cur += '/';
                cur += comp;
                struct stat st {};
                if (lstat(cur.c_str(), &st) == 0) {
                    if (!S_ISDIR(st.st_mode)) {
                        if (err) *err = "not a directory";
                        return false;
                    }
                } else if (mkdir(cur.c_str(), 0700) != 0 && errno != EEXIST) {
                    if (err) *err = std::strerror(errno);
                    return false;
                }
            }
            if (slash == std::string::npos) break;
            i = slash + 1;
        }
        return true;
    }

    int open_append(const std::string& path, std::string* err) override {
#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif
        const int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
        if (fd < 0 && err) *err = std::strerror(errno);
        return fd;
    }

    bool write_all(int fd, const void* data, size_t len) override {
        const char* bytes = static_cast<const char*>(data);
        size_t off = 0;
        while (off < len) {
            const ssize_t n = ::write(fd, bytes + off, len - off);
            if (n < 0) {
                if (errno == EINTR) continue;
                return false;
            }
            if (n == 0) return false;
            off += static_cast<size_t>(n);
        }
        return true;
    }

    bool fsync(int fd) override { return ::fsync(fd) == 0; }

    void close_fd(int fd) override {
        if (fd >= 0) ::close(fd);
    }

    bool truncate_fd(int fd) override { return ftruncate(fd, 0) == 0 && lseek(fd, 0, SEEK_SET) == 0; }

    bool rename_no_clobber(const std::string& from, const std::string& to) override {
        struct stat st {};
        if (lstat(to.c_str(), &st) == 0) return false;
        return ::rename(from.c_str(), to.c_str()) == 0;
    }

    bool unlink(const std::string& path) override { return ::unlink(path.c_str()) == 0; }

    bool free_bytes(const std::string& path, int64_t* out) override {
        if (!out) return false;
        std::string probe = path;
        struct statvfs vfs {};
        for (;;) {
            if (!probe.empty() && statvfs(probe.c_str(), &vfs) == 0) break;
            const size_t slash = probe.rfind('/');
            if (slash == std::string::npos) return false;
            probe = slash == 0 ? "/" : probe.substr(0, slash);
            if (probe == "/") {
                if (statvfs("/", &vfs) != 0) return false;
                break;
            }
        }
        *out = static_cast<int64_t>(vfs.f_bavail) * static_cast<int64_t>(vfs.f_frsize);
        return true;
    }

    bool append_line(const std::string& path, const std::string& line) override {
        if (line.empty()) return true;
        const int fd = open_append(path, nullptr);
        if (fd < 0) return false;
        const bool ok = write_all(fd, line.data(), line.size());
        ::close(fd);
        return ok;
    }

    bool read_head(const std::string& path, unsigned char* out, size_t max, size_t* got) override {
        if (got) *got = 0;
        const int fd = open(path.c_str(), O_RDONLY);
        if (fd < 0) return false;
        const ssize_t n = ::read(fd, out, max);
        ::close(fd);
        if (n < 0) return false;
        if (got) *got = static_cast<size_t>(n);
        return true;
    }

    bool sha256_file(const std::string& path, std::string* hex) override {
        const int fd = open(path.c_str(), O_RDONLY);
        if (fd < 0) return false;
        struct stat st {};
        if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
            ::close(fd);
            return false;
        }
        dav::Error err = dav::Error::Ok;
        std::string detail;
        const bool ok = dav::sha256_fd(fd, static_cast<int64_t>(st.st_size), hex, nullptr, &err,
                                       &detail);
        ::close(fd);
        return ok;
    }

    bool list_dir(const std::string& dir, std::vector<std::string>* names) override {
        if (!names) return false;
        DIR* handle = opendir(dir.c_str());
        if (!handle) return false;
        for (;;) {
            struct dirent* entry = readdir(handle);
            if (!entry) break;
            const std::string name = entry->d_name;
            if (name == "." || name == "..") continue;
            names->push_back(name);
        }
        closedir(handle);
        return true;
    }

    bool read_file(const std::string& path, std::string* body, std::string* err) override {
        if (!body) return false;
        std::FILE* file = std::fopen(path.c_str(), "rb");
        if (!file) {
            if (err) *err = std::strerror(errno);
            return false;
        }
        body->clear();
        char buffer[8192];
        size_t n = 0;
        while ((n = std::fread(buffer, 1, sizeof(buffer), file)) > 0) {
            body->append(buffer, n);
            if (body->size() > kMaxStateBytes) {
                std::fclose(file);
                if (err) *err = "state too large";
                return false;
            }
        }
        std::fclose(file);
        return true;
    }

    bool write_file_atomic(const std::string& path, const std::string& body,
                           std::string* err) override {
        const std::string tmp = path + ".tmp";
        const int fd = open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
        if (fd < 0) {
            if (err) *err = std::strerror(errno);
            return false;
        }
        const bool wrote = write_all(fd, body.data(), body.size());
        const bool synced = fsync(fd);
        ::close(fd);
        if (!wrote || !synced) {
            if (err) *err = "write failed";
            ::unlink(tmp.c_str());
            return false;
        }
#ifdef _WIN32
        ::remove(path.c_str());
#endif
        if (::rename(tmp.c_str(), path.c_str()) != 0) {
            if (err) *err = std::strerror(errno);
            ::unlink(tmp.c_str());
            return false;
        }
        return true;
    }
};

class PosixSleeper : public DownloadSleeper {
  public:
    void sleep_ms(int64_t ms) override {
        if (ms <= 0) return;
        struct timespec ts {};
        ts.tv_sec = static_cast<time_t>(ms / 1000);
        ts.tv_nsec = static_cast<long>((ms % 1000) * 1000000);
        while (nanosleep(&ts, &ts) != 0 && errno == EINTR) {
        }
    }
};

}  // namespace

DownloadFs* posix_download_fs() { return new PosixDownloadFs(); }
DownloadSleeper* system_download_sleeper() { return new PosixSleeper(); }
#else
DownloadFs* posix_download_fs() { return nullptr; }

namespace {
class WinSleeper : public DownloadSleeper {
  public:
    void sleep_ms(int64_t ms) override {
        if (ms > 0) Sleep(static_cast<DWORD>(ms));
    }
};
}  // namespace
DownloadSleeper* system_download_sleeper() { return new WinSleeper(); }
#endif

// ---------------------------------------------------------------------------
// JSON status

namespace {

void append_json_string(std::string& out, const std::string& text) {
    out += json_quote(text);
}

void append_number(std::string& out, int64_t value) { out += std::to_string(value); }

}  // namespace

std::string download_status_json(const DownloadStatus& status) {
    std::string out = "{\"enabled\":";
    out += status.enabled ? "true" : "false";
    out += ",\"dry_run\":";
    out += status.dry_run ? "true" : "false";
    out += ",\"paused\":";
    out += status.paused ? "true" : "false";
    out += ",\"concurrency\":";
    append_number(out, status.concurrency);
    out += ",\"speed_bps\":";
    append_number(out, status.speed_bps);
    const DlCounters& c = status.counters;
    out += ",\"counters\":{\"pending\":";
    append_number(out, c.pending);
    out += ",\"active\":";
    append_number(out, c.active);
    out += ",\"planned\":";
    append_number(out, c.planned);
    out += ",\"done\":";
    append_number(out, c.done);
    out += ",\"failed\":";
    append_number(out, c.failed);
    out += ",\"quarantined\":";
    append_number(out, c.quarantined);
    out += ",\"skipped\":";
    append_number(out, c.skipped);
    out += ",\"conflicts\":";
    append_number(out, c.conflicts);
    out += ",\"bytes_total\":";
    append_number(out, c.bytes_total);
    out += ",\"bytes_done\":";
    append_number(out, c.bytes_done);
    out += ",\"updated_at\":";
    append_number(out, c.updated_at);
    out += '}';
    out += ",\"items\":[";
    bool first = true;
    for (const DlItemView& item : status.items) {
        if (!first) out += ',';
        first = false;
        out += "{\"path_hash\":";
        append_json_string(out, item.path_hash);
        // v2: basename only, re-derived here so a full path can never leak.
        const std::string name = dav::path_basename(item.name);
        if (!name.empty()) {
            out += ",\"name\":";
            append_json_string(out, name);
        }
        out += ",\"state\":";
        append_json_string(out, dl_state_name(item.state));
        out += ",\"size\":";
        append_number(out, item.size);
        out += ",\"bytes\":";
        append_number(out, item.bytes);
        out += ",\"attempts\":";
        append_number(out, item.attempts);
        out += ",\"next_at\":";
        append_number(out, item.next_at);
        out += ",\"reason\":";
        append_json_string(out, item.reason);
        out += ",\"updated_at\":";
        append_number(out, item.updated_at);
        out += '}';
    }
    out += "]}";
    return out;
}

// ---------------------------------------------------------------------------
// DownloadQueue

DownloadQueue::DownloadQueue(DownloadConfig config, DownloadDav* dav, DownloadFs* fs,
                             DownloadSleeper* sleeper, RestoreMetaHook* meta_hook,
                             JournalHash* journal)
    : config_(std::move(config)), dav_(dav), fs_(fs), sleeper_(sleeper), meta_hook_(meta_hook),
      journal_(journal) {
    if (config_.concurrency < 1) config_.concurrency = 1;
    if (config_.concurrency > kDlMaxConcurrency) config_.concurrency = kDlMaxConcurrency;
    if (config_.max_depth < 1) config_.max_depth = 1;
    if (config_.max_depth > kDlMaxDepth) config_.max_depth = kDlMaxDepth;
    if (config_.max_files < 0) config_.max_files = 0;
    if (config_.part_tag.empty()) config_.part_tag = "0";
    config_.remote_root = dav::normalize_root(config_.remote_root);
    if (config_.album_root.empty()) config_.album_root = config_.storage_root;
    if (config_.local_root.empty() && !config_.storage_root.empty()) {
        config_.local_root = download_local_root(GuardState{}, config_.storage_root);
    }
    if (!config_.base_url.empty()) {
        dav::Url base;
        std::string err;
        if (dav::parse_url(config_.base_url, &base, &err)) {
            base_ = std::move(base);
            base_ok_ = true;
        }
    }
    // OS4 v2: live per-file progress. Installed before any worker starts.
    if (dav_) {
        dav_->set_progress([this](int fd, int64_t written, int64_t total) {
            note_progress(fd, written, total);
        });
    }
}

DownloadQueue::~DownloadQueue() { close(); }

void DownloadQueue::close() {
    // Nothing is held open between runs; the ledger is append-only by path.
}

void DownloadQueue::set_log(std::function<void(const std::string&)> log) { log_ = std::move(log); }

void DownloadQueue::ensure_mirror_nomedia(const std::string& root) {
    if (root.empty() || !fs_) return;
    {
        std::lock_guard<std::mutex> lock(mu_);
        if (nomedia_written_) return;
        nomedia_written_ = true;  // claim it: a failure must not retry per file
    }
    std::string err;
    fs_->write_file_atomic(root + "/.nomedia", std::string(), &err);
}

void DownloadQueue::set_progress_hint(std::function<void()> fn) {
    std::lock_guard<std::mutex> lock(mu_);
    progress_hint_ = std::move(fn);
}

void DownloadQueue::set_active_fd(int fd, const std::string& rel, int64_t base_bytes) {
    std::lock_guard<std::mutex> lock(mu_);
    active_fd_[fd] = ActiveFd{rel, base_bytes};
    auto it = items_.find(rel);
    if (it != items_.end()) it->second.live = base_bytes;
}

void DownloadQueue::clear_active_fd(int fd) {
    std::lock_guard<std::mutex> lock(mu_);
    active_fd_.erase(fd);
}

void DownloadQueue::note_progress(int fd, int64_t written, int64_t total) {
    std::function<void()> hint;
    {
        std::lock_guard<std::mutex> lock(mu_);
        auto active = active_fd_.find(fd);
        if (active == active_fd_.end()) return;
        auto it = items_.find(active->second.rel);
        if (it == items_.end()) return;
        Item& item = it->second;
        // A GET that announces the remote total fills an unknown size, so the
        // App can compute a per-file percentage mid-transfer.
        if (item.size <= 0 && total > 0) item.size = total;
        int64_t live = active->second.base + written;
        if (live <= item.live) return;  // stale/duplicate sample
        if (item.size > 0 && live > item.size) live = item.size;
        const int64_t now = now_ms();
        const bool step_hit = live - item.live >= kDlProgressBytesStep;
        const bool time_hit = progress_at_ms_ <= 0 || now - progress_at_ms_ >= kDlProgressIntervalMs;
        if (!step_hit && !time_hit) return;
        item.live = live;
        progress_at_ms_ = now;
        hint = progress_hint_;
    }
    // Outside mu_ on purpose: the hint publishes a /status snapshot, which takes
    // the queue lock again through status()/counters().
    if (hint) hint();
}

void DownloadQueue::log_line(const std::string& line) {
    if (log_) log_(line);
    if (!config_.data_dir.empty()) engine_log(config_.data_dir.c_str(), "%s", line.c_str());
}

int64_t DownloadQueue::now_ms() const {
    if (config_.clock_ms) return config_.clock_ms();
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

bool DownloadQueue::safe_lock_present() const {
    return fs_ && !config_.data_dir.empty() && fs_->exists(config_.data_dir + "/SAFE_LOCK");
}

bool DownloadQueue::make_url(const std::string& rel, dav::Url* out, std::string* err) const {
    if (!out) return false;
    if (!base_ok_) {
        set_err(err, "bad base url");
        return false;
    }
    std::string path = config_.remote_root;
    if (!rel.empty()) {
        if (!restore_rel_safe(rel)) {
            set_err(err, "unsafe rel");
            return false;
        }
        if (!path.empty() && path.back() == '/') path.pop_back();
        path += "/" + rel;
    }
    const std::string prefix = dav::normalize_root(base_.path);
    if (prefix != "/") path = prefix + path;
    dav::Url url = base_;
    url.path = dav::encode_path(path);
    url.query.clear();
    *out = std::move(url);
    return true;
}

bool DownloadQueue::parents_safe(const std::string& root, const std::string& rel) {
    if (root.empty() || !restore_rel_safe(rel)) return false;
    if (fs_->is_symlink(root)) return false;
    std::string path = root;
    size_t start = 0;
    for (;;) {
        const size_t slash = rel.find('/', start);
        if (slash == std::string::npos) break;
        path += "/" + rel.substr(start, slash - start);
        if (fs_->is_symlink(path)) return false;
        start = slash + 1;
    }
    return true;
}

bool DownloadQueue::load_snapshot(std::string* err) {
    if (!fs_->exists(snap_path_)) return true;
    std::string body;
    std::string read_err;
    if (!fs_->read_file(snap_path_, &body, &read_err)) {
        set_err(err, "snapshot read: " + read_err);
        return false;
    }
    if (body.empty()) return true;
    json::Value root;
    char parse_err[128] = {};
    if (!json::parse(body.data(), body.size(), &root, parse_err, sizeof(parse_err)) ||
        !root.is_object()) {
        set_err(err, std::string("snapshot parse: ") + (parse_err[0] ? parse_err : "invalid"));
        return false;
    }
    const json::Value* items = root.find("items");
    if (!items || !items->is_array()) {
        set_err(err, "snapshot missing items");
        return false;
    }
    for (const json::Value& entry : items->array) {
        if (!entry.is_object()) continue;
        const std::string rel = json_string(&entry, "rel");
        if (!restore_rel_safe(rel)) {
            ++dropped_paths_;
            continue;
        }
        Item item;
        item.rel = rel;
        item.local = json_string(&entry, "local");
        item.size = json_number(&entry, "size", -1);
        item.local_size = json_number(&entry, "local_size", -1);
        item.state = dl_state_from_name(json_string(&entry, "state"));
        if (item.state == DlState::Active) item.state = DlState::Pending;
        item.attempts = static_cast<int>(json_number(&entry, "attempts", 0));
        item.retry_at_ms = json_number(&entry, "retry_at", 0);
        item.reason = json_string(&entry, "reason");
        item.sha256 = json_string(&entry, "sha256");
        item.landing = json_string(&entry, "landing");
        item.bytes = json_number(&entry, "bytes", 0);
        item.ts = json_number(&entry, "ts", 0);
        item.conflict = json_bool(&entry, "conflict", false);
        if (item.state == DlState::Quarantined) damaged_[rel] = item.reason;
        items_[rel] = std::move(item);
    }
    return true;
}

bool DownloadQueue::replay_line(const std::string& line, bool* ok) {
    if (ok) *ok = false;
    if (line.empty()) return false;
    json::Value root;
    char parse_err[128] = {};
    if (!json::parse(line.data(), line.size(), &root, parse_err, sizeof(parse_err)) ||
        !root.is_object()) {
        return false;
    }
    const std::string op = json_string(&root, "op");
    const std::string rel = json_string(&root, "rel");
    if (rel.empty() || !restore_rel_safe(rel)) {
        ++dropped_paths_;
        return false;
    }
    // Reject an unknown op before it can create an item: a corrupted or
    // downgraded journal line must never become a downloadable path.
    const bool known_op = op == "enqueue" || op == "attempt" || op == "plan" || op == "ok" ||
                          op == "skip" || op == "conflict" || op == "fail" ||
                          op == "quarantine" || op == "retry";
    if (!known_op) {
        ++unknown_ops_;
        return false;
    }
    const int64_t ts = json_number(&root, "ts", 0);
    Item& item = items_[rel];
    item.rel = rel;
    if (item.ts == 0) item.ts = ts;
    if (op == "enqueue") {
        if (item.state == DlState::Pending && item.size < 0) {
            item.size = json_number(&root, "size", -1);
        }
    } else if (op == "attempt") {
        item.state = DlState::Pending;
        item.attempts = static_cast<int>(json_number(&root, "attempts", item.attempts));
        item.retry_at_ms = json_number(&root, "retry_at", 0);
        item.reason = json_string(&root, "reason");
    } else if (op == "plan") {
        item.state = DlState::Planned;
        item.size = json_number(&root, "size", item.size);
        item.local = json_string(&root, "local");
        item.landing = json_string(&root, "landing");
        item.reason = json_string(&root, "reason");
        item.conflict = json_bool(&root, "conflict", false);
    } else if (op == "ok") {
        item.state = DlState::Done;
        item.size = json_number(&root, "size", item.size);
        item.bytes = json_number(&root, "bytes", 0);
        item.sha256 = json_string(&root, "sha256");
        item.local = json_string(&root, "local");
        item.landing = json_string(&root, "landing");
        item.reason.clear();
        item.conflict = json_bool(&root, "conflict", false);
        item.retry_at_ms = 0;
    } else if (op == "skip") {
        item.state = DlState::Skip;
        item.reason = json_string(&root, "reason");
        item.local = json_string(&root, "local");
        item.landing = json_string(&root, "landing");
        item.retry_at_ms = 0;
    } else if (op == "conflict") {
        item.state = DlState::Conflict;
        item.reason = json_string(&root, "reason");
        item.local = json_string(&root, "local");
        item.landing = json_string(&root, "landing");
        item.conflict = true;
        item.retry_at_ms = 0;
    } else if (op == "fail") {
        item.state = DlState::Failed;
        item.reason = json_string(&root, "reason");
        item.retry_at_ms = 0;
    } else if (op == "quarantine") {
        item.state = DlState::Quarantined;
        item.reason = json_string(&root, "reason");
        damaged_[rel] = item.reason;
        item.retry_at_ms = json_number(&root, "retry_at", 0);
    } else if (op == "retry") {
        item.state = DlState::Pending;
        item.attempts = 0;
        item.retry_at_ms = 0;
        item.reason.clear();
        damaged_.erase(rel);
    } else {
        ++unknown_ops_;
        return false;
    }
    if (item.ts == 0) item.ts = ts;
    if (ok) *ok = true;
    return true;
}

bool DownloadQueue::append_event(const std::string& line, std::string* err) {
    if (!fs_ || jsonl_path_.empty()) {
        set_err(err, "download journal not open");
        return false;
    }
    std::lock_guard<std::mutex> lock(journal_mu_);
    if (!fs_->append_line(jsonl_path_, line)) {
        set_err(err, "download journal write failed");
        return false;
    }
    ++records_;
    if (records_ >= kCompactEvery) {
        std::string compact_err;
        compact_locked(&compact_err);
    }
    return true;
}

bool DownloadQueue::compact_locked(std::string* err) {
    std::string body = "{\"version\":1,\"ts\":";
    body += std::to_string(unix_now());
    body += ",\"items\":[";
    {
        std::lock_guard<std::mutex> lock(mu_);
        bool first = true;
        for (const auto& kv : items_) {
            const Item& item = kv.second;
            if (!first) body += ',';
            first = false;
            body += "{\"rel\":" + json_quote(item.rel);
            body += ",\"local\":" + json_quote(item.local);
            body += ",\"size\":" + std::to_string(item.size);
            body += ",\"local_size\":" + std::to_string(item.local_size);
            body += ",\"state\":\"" + std::string(dl_state_name(item.state)) + "\"";
            body += ",\"attempts\":" + std::to_string(item.attempts);
            body += ",\"retry_at\":" + std::to_string(item.retry_at_ms);
            body += ",\"reason\":" + json_quote(item.reason);
            body += ",\"sha256\":" + json_quote(item.sha256);
            body += ",\"landing\":" + json_quote(item.landing);
            body += ",\"bytes\":" + std::to_string(item.bytes);
            body += ",\"conflict\":";
            body += item.conflict ? "true" : "false";
            body += ",\"ts\":" + std::to_string(item.ts);
            body += '}';
        }
    }
    body += "]}\n";
    if (!fs_->write_file_atomic(snap_path_, body, err)) return false;
    if (!fs_->write_file_atomic(jsonl_path_, std::string(), err)) return false;
    records_ = 0;
    return true;
}

bool DownloadQueue::compact(std::string* err) {
    std::lock_guard<std::mutex> lock(journal_mu_);
    return compact_locked(err);
}

bool DownloadQueue::replay_journal(std::string* err) {
    if (!fs_->exists(jsonl_path_)) return true;
    std::string body;
    std::string read_err;
    if (!fs_->read_file(jsonl_path_, &body, &read_err)) {
        set_err(err, "journal read: " + read_err);
        return false;
    }
    size_t pos = 0;
    size_t complete = 0;
    while (pos < body.size()) {
        const size_t eol = body.find('\n', pos);
        if (eol == std::string::npos) break;  // torn tail: dropped below
        bool ok = false;
        replay_line(body.substr(pos, eol - pos), &ok);
        pos = eol + 1;
        complete = pos;
    }
    if (complete < body.size()) {
        std::string trunc_err;
        if (!fs_->write_file_atomic(jsonl_path_, body.substr(0, complete), &trunc_err)) {
            set_err(err, "journal truncate: " + trunc_err);
            return false;
        }
    }
    return true;
}

bool DownloadQueue::open(std::string* err) {
    if (!fs_) {
        set_err(err, "no filesystem");
        return false;
    }
    if (config_.data_dir.empty()) {
        set_err(err, "no data dir");
        return false;
    }
    data_dir_ = config_.data_dir;
    jsonl_path_ = data_dir_ + "/download.jsonl";
    snap_path_ = data_dir_ + "/download.snap";
    std::string mkdir_err;
    if (!fs_->mkdir_p(data_dir_, &mkdir_err)) {
        set_err(err, "data dir: " + mkdir_err);
        return false;
    }
    if (!load_snapshot(err)) return false;
    if (!replay_journal(err)) return false;
    cleanup_stale_parts();
    return compact(err);
}

bool DownloadQueue::cleanup_stale_parts() {
    if (!fs_) return false;
    std::vector<std::string> dirs;
    std::vector<std::string> own_parts;
    {
        std::lock_guard<std::mutex> lock(mu_);
        for (const auto& kv : items_) {
            const Item& item = kv.second;
            if (item.local.empty()) continue;
            const std::string dir = parent_dir(item.local);
            if (dir.empty()) continue;
            if (std::find(dirs.begin(), dirs.end(), dir) == dirs.end()) dirs.push_back(dir);
            if (dl_state_terminal(item.state)) own_parts.push_back(item.local + ".part-" + config_.part_tag);
        }
    }
    const std::string suffix = ".part-" + config_.part_tag;
    for (const std::string& dir : dirs) {
        std::vector<std::string> names;
        if (!fs_->list_dir(dir, &names)) continue;
        for (const std::string& name : names) {
            const size_t part = name.find(".part-");
            if (part == std::string::npos) continue;
            const std::string path = dir + "/" + name;
            const bool ours = name.size() >= suffix.size() &&
                              name.compare(name.size() - suffix.size(), suffix.size(), suffix) == 0;
            if (!ours) {
                // A .part from another pid: never resumed, always removed.
                fs_->unlink(path);
                continue;
            }
            if (std::find(own_parts.begin(), own_parts.end(), path) != own_parts.end()) {
                fs_->unlink(path);
            }
        }
    }
    return true;
}

bool DownloadQueue::enqueue(const std::string& rel, int64_t size, std::string* err) {
    if (!restore_rel_safe(rel)) {
        set_err(err, "unsafe rel");
        return false;
    }
    bool changed = false;
    bool inserted = false;
    {
        std::lock_guard<std::mutex> lock(mu_);
        auto it = items_.find(rel);
        if (it == items_.end()) {
            Item item;
            item.rel = rel;
            item.size = size;
            item.ts = unix_now();
            items_[rel] = std::move(item);
            changed = true;
            inserted = true;
        } else if (size >= 0 && it->second.size != size) {
            it->second.size = size;
            it->second.state = DlState::Pending;
            it->second.attempts = 0;
            it->second.retry_at_ms = 0;
            it->second.reason.clear();
            it->second.sha256.clear();
            it->second.ts = unix_now();
            damaged_.erase(rel);
            changed = true;
        }
    }
    if (!changed) return true;
    std::string line = "{\"ts\":" + std::to_string(unix_now()) + ",\"op\":\"enqueue\",\"rel\":" +
                       json_quote(rel) + ",\"size\":" + std::to_string(size) + "}\n";
    std::string append_err;
    if (!append_event(line, &append_err)) {
        // A ledger write failure never loses the in-memory item: it is logged
        // once and the item still runs (the snapshot catches up on compaction).
        if (!ledger_failed_) {
            ledger_failed_ = true;
            log_line("download_ledger_fail path=download.jsonl");
        }
        set_err(err, append_err);
    }
    (void)inserted;
    return true;
}

bool DownloadQueue::list_with_retries(const dav::Url& url, std::string* xml, std::string* code) {
    for (int attempt = 0;; ++attempt) {
        std::string err_code;
        if (dav_->list(url, xml, &err_code)) return true;
        *code = err_code.empty() ? "unknown" : err_code;
        if (!retryable_code(*code, status_from_code(*code)) || attempt >= kListRetries) return false;
        sleeper_->sleep_ms(download_retry_delay_ms(attempt + 1));
    }
}

bool DownloadQueue::enumerate(std::atomic<bool>* cancel, DownloadStats* stats) {
    if (!dav_ || !fs_ || !sleeper_) {
        stats->err = "queue not wired";
        return false;
    }
    if (!base_ok_) {
        stats->err = "bad base url";
        return false;
    }
    struct Dir {
        std::string rel;
        int depth = 0;
    };
    std::vector<Dir> stack;
    stack.push_back({"", 0});
    int files = 0;
    while (!stack.empty()) {
        if (cancel && cancel->load()) {
            stats->stopped = true;
            return false;
        }
        const Dir dir = stack.back();
        stack.pop_back();
        dav::Url url;
        std::string err;
        if (!make_url(dir.rel, &url, &err)) {
            stats->err = err;
            return false;
        }
        std::string xml;
        std::string code;
        if (!list_with_retries(url, &xml, &code)) {
            if (dir.rel.empty()) {
                stats->err = code;
                return false;
            }
            log_line("download_enum_fail depth=" + std::to_string(dir.depth) + " reason=" + code);
            continue;
        }
        const std::string base_path = dav::percent_decode(url.path);
        std::vector<RestoreEntry> entries;
        std::string parse_err;
        if (!parse_restore_entries(xml, base_path, &entries, &parse_err)) {
            if (dir.rel.empty()) {
                stats->err = parse_err;
                return false;
            }
            log_line("download_enum_fail depth=" + std::to_string(dir.depth) + " reason=" + parse_err);
            continue;
        }
        for (const RestoreEntry& entry : entries) {
            const std::string rel = dir.rel.empty() ? entry.rel : dir.rel + "/" + entry.rel;
            // F4: a dot-prefixed component is infrastructure (.mgs-previews,
            // .mgs-hashes, .mgs-meta, .DS_Store ...), never media: do not descend
            // into a hidden collection and never queue a hidden file.
            if (restore_is_hidden_rel(rel)) {
                log_line("download_enum_skip path_hash=" + restore_path_hash(rel) +
                         " reason=hidden");
                continue;
            }
            if (entry.collection) {
                if (dir.depth + 1 > config_.max_depth) {
                    stats->depth_limit = true;
                    continue;
                }
                if (!restore_rel_safe(rel)) {
                    log_line("download_fail path_hash=" + restore_path_hash(entry.rel) +
                             " reason=bad_path");
                    continue;
                }
                stack.push_back({rel, dir.depth + 1});
                continue;
            }
            if (files >= kDlMaxRemoteFiles) {
                stats->file_limit = true;
                break;
            }
            if (!restore_rel_safe(rel)) {
                log_line("download_fail path_hash=" + restore_path_hash(rel) + " reason=bad_path");
                continue;
            }
            std::string enqueue_err;
            if (!enqueue(rel, entry.size, &enqueue_err)) {
                log_line("download_fail path_hash=" + restore_path_hash(rel) + " reason=bad_path");
                continue;
            }
            ++files;
        }
        if (files >= kDlMaxRemoteFiles) {
            stats->file_limit = true;
            break;
        }
    }
    stats->listed = files;
    return true;
}

bool DownloadQueue::probe_size(const std::string& rel, int64_t* size, std::string* code, int* status) {
    if (status) *status = 0;
    const int64_t now = now_ms();
    {
        std::lock_guard<std::mutex> lock(mu_);
        int64_t cached = -1;
        if (probe_cache_.lookup(rel, now, &cached)) {
            *size = cached;
            if (status) *status = 200;
            return true;
        }
    }
    dav::Url url;
    std::string err;
    if (!make_url(rel, &url, &err)) {
        *code = "bad_path";
        return false;
    }
    int http_status = 0;
    int64_t probed = -1;
    if (!dav_->probe(url, &probed, &http_status, code)) {
        if (status) *status = http_status;
        return false;
    }
    *size = probed;
    if (status) *status = http_status;
    {
        std::lock_guard<std::mutex> lock(mu_);
        probe_cache_.store(rel, probed, now);
    }
    return true;
}

bool DownloadQueue::plan_one(const std::string& rel, int64_t size, Plan* plan) {
    plan->rel = rel;
    plan->size = size;
    if (!restore_landing_path(config_.local_root, config_.album_root, rel, config_.album_allowed,
                              &plan->local, &plan->landing)) {
        return false;
    }
    plan->root = plan->landing == RestoreLanding::Album ? config_.album_root : config_.local_root;
    if (!parents_safe(plan->root, rel)) return false;
    int64_t local_size = -1;
    int64_t local_mtime = 0;
    if (!fs_->stat_file(plan->local, &local_size, &local_mtime)) return true;
    plan->local_size = local_size;
    plan->local_mtime = local_mtime;
    if (size >= 0 && local_size == size) {
        plan->skip = true;
        plan->reason = "exists_same_size";
        return true;
    }
    plan->conflict = true;
    plan->reason = "size_mismatch";
    if (plan->landing != RestoreLanding::Album) {
        plan->skip = true;
        return true;
    }
    std::string mirror_local;
    RestoreLanding mirror_landing = RestoreLanding::Mirror;
    if (!restore_landing_path(config_.local_root, config_.album_root, rel, false, &mirror_local,
                              &mirror_landing)) {
        plan->skip = true;
        return true;
    }
    if (!parents_safe(config_.local_root, rel)) return false;
    plan->local = mirror_local;
    plan->landing = mirror_landing;
    plan->root = config_.local_root;
    int64_t mirror_size = -1;
    int64_t mirror_mtime = 0;
    if (fs_->stat_file(mirror_local, &mirror_size, &mirror_mtime)) {
        plan->skip = true;
        plan->local_size = mirror_size;
        plan->local_mtime = mirror_mtime;
        plan->reason = (size >= 0 && mirror_size == size) ? "conflict_mirror_exists"
                                                          : "conflict_mirror_differs";
        return true;
    }
    plan->local_size = -1;
    plan->local_mtime = 0;
    return true;
}

bool DownloadQueue::item_ready(const Item& item, int64_t now_ms_value) const {
    return item.state == DlState::Pending && !item.in_flight &&
           item.retry_at_ms <= now_ms_value;
}

void DownloadQueue::commit(const std::string& rel, DlState state, const char* reason, int64_t size,
                           int64_t bytes, const std::string& sha, const std::string& local,
                           const std::string& landing, bool conflict, int64_t retry_at_ms) {
    std::string op;
    switch (state) {
        case DlState::Planned: op = "plan"; break;
        case DlState::Done: op = "ok"; break;
        case DlState::Skip: op = "skip"; break;
        case DlState::Conflict: op = "conflict"; break;
        case DlState::Failed: op = "fail"; break;
        case DlState::Quarantined: op = "quarantine"; break;
        default: op = "attempt"; break;
    }
    const int64_t now = unix_now();
    std::string line = "{\"ts\":" + std::to_string(now) + ",\"op\":\"" + op + "\",\"rel\":" +
                       json_quote(rel) + ",\"state\":\"" + dl_state_name(state) + "\"";
    if (size >= 0) line += ",\"size\":" + std::to_string(size);
    if (bytes > 0) line += ",\"bytes\":" + std::to_string(bytes);
    if (!sha.empty()) line += ",\"sha256\":\"" + sha + "\"";
    if (!local.empty()) line += ",\"local\":" + json_quote(local);
    if (!landing.empty()) line += ",\"landing\":\"" + landing + "\"";
    if (reason && reason[0]) line += ",\"reason\":\"" + std::string(reason) + "\"";
    if (conflict) line += ",\"conflict\":true";
    if (retry_at_ms > 0) line += ",\"retry_at\":" + std::to_string(retry_at_ms);
    line += "}\n";
    {
        std::lock_guard<std::mutex> lock(mu_);
        auto it = items_.find(rel);
        if (it == items_.end()) return;
        Item& item = it->second;
        item.state = state;
        // commit() always ends this dispatch: a pending item (retry, budget,
        // no_space, cancelled) must become ready for the next run again.
        item.in_flight = false;
        item.reason = reason ? reason : "";
        item.bytes = bytes;
        if (size >= 0) item.size = size;
        if (!sha.empty()) item.sha256 = sha;
        if (!local.empty()) item.local = local;
        if (!landing.empty()) item.landing = landing;
        item.conflict = conflict;
        item.retry_at_ms = state == DlState::Pending ? retry_at_ms : 0;
        // The dispatch is over: the finalized byte count lives in item.bytes, so
        // the live counter must not survive (it would double count bytes_done).
        item.live = 0;
        item.ts = now;
        if (state == DlState::Done) {
            item.local_size = size;
            bytes_done_ += bytes;
        }
        if (state == DlState::Failed || state == DlState::Quarantined) {
            item.attempts = item.attempts;
        }
        counters_at_ = now;
    }
    std::string append_err;
    if (!append_event(line, &append_err) && !ledger_failed_) {
        ledger_failed_ = true;
        log_line("download_ledger_fail path=download.jsonl");
    }
}

void DownloadQueue::schedule_retry(const std::string& rel, int64_t delay_ms, const char* reason) {
    int attempts = 0;
    {
        std::lock_guard<std::mutex> lock(mu_);
        auto it = items_.find(rel);
        if (it == items_.end()) return;
        attempts = ++it->second.attempts;
    }
    const int64_t retry_at = now_ms() + delay_ms;
    commit(rel, DlState::Pending, reason, -1, 0, std::string(), std::string(), std::string(), false,
           retry_at);
    log_line("download_retry path_hash=" + restore_path_hash(rel) + " attempt=" +
             std::to_string(attempts) + " reason=" + reason);
}

void DownloadQueue::quarantine(const std::string& rel, const std::string& reason) {
    int attempts = 0;
    {
        std::lock_guard<std::mutex> lock(mu_);
        auto it = items_.find(rel);
        if (it != items_.end()) attempts = it->second.attempts + 1;
        damaged_[rel] = reason;
    }
    const int64_t retry_at = now_ms() + download_corrupt_delay_ms(attempts);
    commit(rel, DlState::Quarantined, reason.c_str(), -1, 0, std::string(), std::string(),
           std::string(), false, retry_at);
    log_line("download_quarantine path_hash=" + restore_path_hash(rel) + " reason=" + reason);
}

void DownloadQueue::process(const std::string& rel, std::atomic<bool>* cancel,
                            std::atomic<int>* downloaded, std::atomic<int>* skipped,
                            std::atomic<int>* failed, std::atomic<int>* planned,
                            std::atomic<int>* quarantined, std::atomic<int>* conflicts,
                            std::atomic<int64_t>* bytes_used, std::atomic<bool>* budget_hit,
                            std::atomic<bool>* nospace, std::atomic<bool>* cancelled) {
    const std::string hash = restore_path_hash(rel);
    int64_t size = -1;
    int attempts = 0;
    {
        std::lock_guard<std::mutex> lock(mu_);
        auto it = items_.find(rel);
        if (it == items_.end()) return;
        if (it->second.state != DlState::Active) return;
        size = it->second.size;
        attempts = it->second.attempts;
    }
    // A directory listing without getcontentlength leaves the size unknown:
    // probe once (HEAD, then PROPFIND Depth:0) and cache the answer.
    if (size < 0) {
        std::string code;
        int status = 0;
        int64_t probed = -1;
        if (!probe_size(rel, &probed, &code, &status)) {
            const DlFailure failure = classify_download_failure(code, status);
            if (failure == DlFailure::Terminal) {
                ++(*failed);
                commit(rel, DlState::Failed, code.c_str(), -1, 0, std::string(), std::string(),
                       std::string(), false, 0);
                log_line("download_fail path_hash=" + hash + " reason=" + code);
                return;
            }
            if (attempts + 1 >= kDlMaxAttempts) {
                ++(*failed);
                commit(rel, DlState::Failed, "too_many_attempts", -1, 0, std::string(),
                       std::string(), std::string(), false, 0);
                log_line("download_fail path_hash=" + hash + " reason=too_many_attempts");
                return;
            }
            schedule_retry(rel, download_retry_delay_ms(attempts + 1), code.c_str());
            return;
        }
        if (probed < 0) {
            ++(*failed);
            commit(rel, DlState::Failed, "no_length", -1, 0, std::string(), std::string(),
                   std::string(), false, 0);
            log_line("download_fail path_hash=" + hash + " reason=no_length");
            return;
        }
        size = probed;
        {
            std::lock_guard<std::mutex> lock(mu_);
            auto it = items_.find(rel);
            if (it != items_.end()) it->second.size = size;
        }
    }
    Plan plan;
    if (!plan_one(rel, size, &plan)) {
        ++(*failed);
        commit(rel, DlState::Failed, "bad_path", size, 0, std::string(), std::string(),
               std::string(), false, 0);
        log_line("download_fail path_hash=" + hash + " reason=bad_path");
        return;
    }
    if (plan.skip) {
        if (plan.conflict) {
            ++(*conflicts);
        } else {
            ++(*skipped);
        }
        commit(rel, plan.conflict ? DlState::Conflict : DlState::Skip, plan.reason.c_str(), size, 0,
               std::string(), plan.local, restore_landing_name(plan.landing), plan.conflict, 0);
        log_line(std::string("download_") + (plan.conflict ? "conflict" : "skip") +
                 " path_hash=" + hash + " reason=" + plan.reason);
        return;
    }
    if (config_.dry_run) {
        ++(*planned);
        commit(rel, DlState::Planned, plan.conflict ? "size_mismatch" : "dry_run", size, 0,
               std::string(), plan.local, restore_landing_name(plan.landing), plan.conflict, 0);
        log_line("download_plan path_hash=" + hash + " landing=" +
                 restore_landing_name(plan.landing) + " size=" + std::to_string(size) +
                 (plan.conflict ? " conflict=1" : ""));
        return;
    }
    if (cancel && cancel->load()) {
        if (cancelled) cancelled->store(true);
        commit(rel, DlState::Pending, "cancelled", size, 0, std::string(), plan.local,
               restore_landing_name(plan.landing), plan.conflict, 0);
        return;
    }
    if (config_.max_bytes > 0 && size >= 0 && bytes_used->load() + size > config_.max_bytes) {
        if (budget_hit) budget_hit->store(true);
        commit(rel, DlState::Pending, "budget", size, 0, std::string(), plan.local,
               restore_landing_name(plan.landing), plan.conflict, 0);
        return;
    }
    int64_t free_space = 0;
    if (!fs_->free_bytes(plan.root, &free_space) ||
        free_space < size + kDlSpaceSlackBytes ||
        free_space < config_.min_free_bytes + size) {
        if (nospace) nospace->store(true);
        commit(rel, DlState::Pending, "no_space", size, 0, std::string(), plan.local,
               restore_landing_name(plan.landing), plan.conflict, 0);
        log_line("download_fail path_hash=" + hash + " reason=no_space");
        return;
    }
    const std::string parent = parent_dir(plan.local);
    std::string mkdir_err;
    if (parent.empty() || !fs_->mkdir_p(parent, &mkdir_err)) {
        ++(*failed);
        commit(rel, DlState::Failed, "mkdir_failed", size, 0, std::string(), plan.local,
               restore_landing_name(plan.landing), plan.conflict, 0);
        log_line("download_fail path_hash=" + hash + " reason=mkdir_failed");
        return;
    }
    // P2.9: land the mirrored cloud preview instead of the original when this
    // device mirrored one (injected only for preview-only restores). A miss or a
    // failure falls through to the normal download; the preview's ledger line is
    // written by the mirror itself, so the meta hook is not called here (no
    // original was downloaded to re-encode).
    if (mirror_ != nullptr) {
        preview::PreviewMirrorRequest request;
        request.rel = rel;
        request.local_abs = plan.local;
        request.orig_size = size > 0 ? size : 0;
        request.orig_mtime = plan.local_mtime > 0 ? plan.local_mtime : 0;
        request.now_s = now_ms() / 1000;
        preview::PreviewMirrorResult mirrored;
        const preview::PreviewMirror::Outcome outcome = mirror_->land(request, &mirrored);
        if (outcome == preview::PreviewMirror::Outcome::Landed) {
            ++(*downloaded);
            bytes_used->fetch_add(mirrored.preview_size);
            if (plan.conflict) ++(*conflicts);
            commit(rel, DlState::Done, "preview_mirror", mirrored.preview_size,
                   mirrored.preview_size, mirrored.preview_sha256, plan.local,
                   restore_landing_name(plan.landing), plan.conflict, 0);
            log_line("download_preview path_hash=" + hash +
                     " size=" + std::to_string(mirrored.preview_size) +
                     " landing=" + restore_landing_name(plan.landing));
            return;
        }
        log_line("download_preview_miss path_hash=" + hash + " reason=" +
                 (outcome == preview::PreviewMirror::Outcome::Missing
                      ? std::string("missing")
                      : (mirrored.reason.empty() ? std::string("mirror") : mirrored.reason)));
    }
    const std::string part = plan.local + ".part-" + config_.part_tag;
    int64_t resume = 0;
    int fd = -1;
    std::string open_err;
    if (fs_->exists(part) && !fs_->is_symlink(part)) {
        int64_t part_size = -1;
        int64_t part_mtime = 0;
        if (config_.resume && fs_->stat_file(part, &part_size, &part_mtime) && part_size >= 0 &&
            (size < 0 || part_size <= size)) {
            resume = part_size;
            fd = fs_->open_append(part, &open_err);
            if (fd >= 0 && resume > 0) {
                log_line("download_resume path_hash=" + hash + " from=" + std::to_string(resume));
            }
        } else {
            fs_->unlink(part);
        }
    }
    if (fd < 0) {
        fs_->unlink(part);
        fd = fs_->open_append(part, &open_err);
        resume = 0;
    }
    if (fd < 0) {
        ++(*failed);
        commit(rel, DlState::Failed, "part_open", size, 0, std::string(), plan.local,
               restore_landing_name(plan.landing), plan.conflict, 0);
        log_line("download_fail path_hash=" + hash + " reason=part_open");
        return;
    }
    // OS4 v2: expose this fd's live bytes to /status until the dispatch ends.
    // The guard clears the mapping on EVERY return path below.
    struct ActiveFdGuard {
        DownloadQueue* queue;
        int fd;
        ~ActiveFdGuard() { queue->clear_active_fd(fd); }
    };
    set_active_fd(fd, rel, resume);
    ActiveFdGuard active_fd_guard{this, fd};
    dav::Url url;
    std::string url_err;
    if (!make_url(rel, &url, &url_err)) {
        fs_->close_fd(fd);
        fs_->unlink(part);
        ++(*failed);
        commit(rel, DlState::Failed, "bad_url", size, 0, std::string(), plan.local,
               restore_landing_name(plan.landing), plan.conflict, 0);
        return;
    }
    const int64_t item_max_bytes = size > 0 ? size : kDlMaxFileBytes;
    int64_t total = -1;
    int64_t written = 0;
    int range_resync = 0;
    for (;;) {
        if (cancel && cancel->load()) {
            fs_->close_fd(fd);
            if (cancelled) cancelled->store(true);
            commit(rel, DlState::Pending, "cancelled", size, written, std::string(), plan.local,
                   restore_landing_name(plan.landing), plan.conflict, 0);
            log_line("download_fail path_hash=" + hash + " reason=cancelled");
            return;
        }
        int64_t chunk = 0;
        std::string code;
        total = -1;
        const bool ok = dav_->get(url, fd, resume, item_max_bytes, &chunk, &total, &code);
        resume += chunk;
        written += chunk;
        if (ok) break;
        if ((code == "range_ignored" || code == "range_mismatch" || code == "http_416") &&
            range_resync < kMaxRangeResync) {
            ++range_resync;
            if (!fs_->truncate_fd(fd)) break;
            resume = 0;
            written = 0;
            set_active_fd(fd, rel, 0);  // the progress base restarts at zero
            log_line("download_part_reset path_hash=" + hash + " reason=" + code);
            continue;
        }
        const DlFailure failure = classify_download_failure(code, status_from_code(code));
        if (failure == DlFailure::Corrupt) {
            fs_->close_fd(fd);
            fs_->unlink(part);
            ++(*quarantined);
            quarantine(rel, code);
            return;
        }
        if (failure == DlFailure::Retry) {
            ++attempts;
            if (attempts < kDlMaxAttempts) {
                fs_->close_fd(fd);
                schedule_retry(rel, download_retry_delay_ms(attempts), code.c_str());
                if (sleeper_) sleeper_->sleep_ms(download_retry_delay_ms(attempts));
                // Resume the same-process .part file on the next cycle.
                return;
            }
            fs_->close_fd(fd);
            fs_->unlink(part);
            {
                // Persist the final attempt count: schedule_retry() is the only
                // other writer of Item::attempts.
                std::lock_guard<std::mutex> lock(mu_);
                auto it = items_.find(rel);
                if (it != items_.end()) it->second.attempts = attempts;
            }
            ++(*failed);
            commit(rel, DlState::Failed, "too_many_attempts", size, written, std::string(),
                   plan.local, restore_landing_name(plan.landing), plan.conflict, 0);
            log_line("download_fail path_hash=" + hash + " reason=too_many_attempts");
            return;
        }
        fs_->close_fd(fd);
        fs_->unlink(part);
        ++(*failed);
        commit(rel, DlState::Failed, code.c_str(), size, written, std::string(), plan.local,
               restore_landing_name(plan.landing), plan.conflict, 0);
        log_line("download_fail path_hash=" + hash + " reason=" + code);
        return;
    }
    // Verification: advertised total, on-disk length, payload gate, SHA-256.
    if (total >= 0 && size >= 0 && total != size) {
        fs_->close_fd(fd);
        fs_->unlink(part);
        ++(*quarantined);
        quarantine(rel, "size_mismatch_remote");
        return;
    }
    if (size >= 0 && resume != size) {
        fs_->close_fd(fd);
        fs_->unlink(part);
        ++(*quarantined);
        quarantine(rel, "length_mismatch");
        return;
    }
    if (!fs_->fsync(fd)) {
        fs_->close_fd(fd);
        fs_->unlink(part);
        ++(*failed);
        commit(rel, DlState::Failed, "fsync_failed", size, written, std::string(), plan.local,
               restore_landing_name(plan.landing), plan.conflict, 0);
        return;
    }
    fs_->close_fd(fd);
    unsigned char head[kHeadProbeBytes];
    size_t head_len = 0;
    if (fs_->read_head(part, head, sizeof(head), &head_len) && head_len > 0) {
        const char* gate = dl_payload_gate(rel, head, head_len);
        if (gate[0] != '\0') {
            fs_->unlink(part);
            ++(*quarantined);
            quarantine(rel, gate);
            return;
        }
    }
    std::string sha;
    if (!fs_->sha256_file(part, &sha)) {
        fs_->unlink(part);
        ++(*failed);
        commit(rel, DlState::Failed, "sha_failed", size, written, std::string(), plan.local,
               restore_landing_name(plan.landing), plan.conflict, 0);
        return;
    }
    std::string expected_sha;
    if (journal_ && journal_->lookup(rel, &expected_sha) && !expected_sha.empty() &&
        lower_copy(expected_sha) != lower_copy(sha)) {
        fs_->unlink(part);
        ++(*quarantined);
        quarantine(rel, "hash_mismatch");
        return;
    }
    int64_t raced_size = -1;
    int64_t raced_mtime = 0;
    if (fs_->stat_file(plan.local, &raced_size, &raced_mtime) || fs_->is_symlink(plan.local)) {
        fs_->unlink(part);
        ++(*skipped);
        commit(rel, DlState::Skip, "exists_race", raced_size >= 0 ? raced_size : size, 0,
               std::string(), plan.local, restore_landing_name(plan.landing), plan.conflict, 0);
        log_line("download_skip path_hash=" + hash + " reason=exists_race");
        return;
    }
    if (!fs_->rename_no_clobber(part, plan.local)) {
        fs_->unlink(part);
        ++(*skipped);
        commit(rel, DlState::Skip, "exists_race", raced_size >= 0 ? raced_size : size, 0,
               std::string(), plan.local, restore_landing_name(plan.landing), plan.conflict, 0);
        log_line("download_skip path_hash=" + hash + " reason=exists_race");
        return;
    }
    int64_t final_size = size;
    int64_t final_mtime = 0;
    if (!fs_->stat_file(plan.local, &final_size, &final_mtime)) final_size = resume;
    if (meta_hook_) {
        // P0.5: EXIF/mtime write-back. Fail-open by contract.
        meta_hook_->on_landed(plan.local, rel, sha);
    }
    bytes_used->fetch_add(final_size);
    ++(*downloaded);
    commit(rel, DlState::Done, plan.conflict ? "size_mismatch" : "", final_size, written, sha,
           plan.local, restore_landing_name(plan.landing), plan.conflict, 0);
    // OS4 t1: keep the hidden mirror root out of the media scanner even on
    // devices whose scanner does descend into dot directories. Written once per
    // process, best effort, only after a real file landed there.
    if (plan.landing != RestoreLanding::Album) ensure_mirror_nomedia(plan.root);
    log_line("download_ok path_hash=" + hash + " size=" + std::to_string(final_size) +
             " landing=" + restore_landing_name(plan.landing) +
             (plan.conflict ? " conflict=size_mismatch" : ""));
}

DownloadStats DownloadQueue::run(std::atomic<bool>* cancel) {
    DownloadStats stats;
    stats.dry_run = config_.dry_run;
    if (!dav_ || !fs_ || !sleeper_) {
        stats.err = "queue not wired";
        return stats;
    }
    if (!base_ok_) {
        stats.err = "bad base url";
        return stats;
    }
    if (config_.local_root.empty()) {
        stats.err = "no local root";
        return stats;
    }
    std::atomic<int> downloaded{0};
    std::atomic<int> skipped{0};
    std::atomic<int> failed{0};
    std::atomic<int> planned{0};
    std::atomic<int> quarantined{0};
    std::atomic<int> conflicts{0};
    std::atomic<int64_t> bytes_used{0};
    std::atomic<bool> budget_hit{false};
    std::atomic<bool> nospace{false};
    std::atomic<bool> cancelled{false};

    std::deque<std::string> ready;
    std::mutex work_mu;
    std::condition_variable work_cv;
    bool stop_workers = false;
    int active_workers = 0;
    const int thread_count = config_.concurrency;
    std::vector<std::thread> workers;
    workers.reserve(static_cast<size_t>(thread_count));
    for (int i = 0; i < thread_count; ++i) {
        workers.emplace_back([&]() {
            for (;;) {
                std::string rel;
                {
                    std::unique_lock<std::mutex> lock(work_mu);
                    work_cv.wait(lock, [&]() { return stop_workers || !ready.empty(); });
                    if (ready.empty()) return;
                    rel = std::move(ready.front());
                    ready.pop_front();
                }
                process(rel, cancel, &downloaded, &skipped, &failed, &planned, &quarantined,
                        &conflicts, &bytes_used, &budget_hit, &nospace, &cancelled);
                {
                    std::lock_guard<std::mutex> lock(work_mu);
                    --active_workers;
                }
                work_cv.notify_all();
            }
        });
    }
    for (;;) {
        if (cancel && cancel->load()) break;
        if (paused_.load()) {
            stats.paused = true;
            break;
        }
        if (safe_lock_present()) {
            stats.safe_lock = true;
            break;
        }
        if (config_.max_files > 0 && stats.attempted >= config_.max_files) {
            stats.budget_hit = true;
            break;
        }
        if (nospace.load() || budget_hit.load()) break;
        std::string next;
        {
            std::lock_guard<std::mutex> lock(mu_);
            const int64_t now = now_ms();
            for (auto& kv : items_) {
                Item& item = kv.second;
                if (!item_ready(item, now)) continue;
                item.in_flight = true;
                item.state = DlState::Active;
                next = kv.first;
                break;
            }
        }
        if (next.empty()) {
            std::unique_lock<std::mutex> lock(work_mu);
            if (ready.empty() && active_workers == 0) break;
            work_cv.wait_for(lock, std::chrono::milliseconds(50));
            continue;
        }
        ++stats.attempted;
        {
            std::lock_guard<std::mutex> lock(work_mu);
            ready.push_back(next);
            ++active_workers;
        }
        work_cv.notify_one();
    }
    {
        std::lock_guard<std::mutex> lock(work_mu);
        stop_workers = true;
    }
    work_cv.notify_all();
    for (std::thread& worker : workers) {
        if (worker.joinable()) worker.join();
    }
    stats.downloaded = downloaded.load();
    stats.skipped = skipped.load();
    stats.failed = failed.load();
    stats.planned = planned.load();
    stats.quarantined = quarantined.load();
    stats.conflicts = conflicts.load();
    stats.bytes = bytes_used.load();
    stats.budget_hit = stats.budget_hit || budget_hit.load();
    stats.nospace = nospace.load();
    stats.cancelled = cancelled.load();
    stats.paused = stats.paused || paused_.load();
    return stats;
}

void DownloadQueue::pause() {
    paused_.store(true);
    log_line("download_pause");
}

void DownloadQueue::resume() {
    paused_.store(false);
    log_line("download_resume");
}

bool DownloadQueue::paused() const { return paused_.load(); }

bool DownloadQueue::retry(const std::string& rel, std::string* err) {
    if (!restore_rel_safe(rel)) {
        set_err(err, "unsafe rel");
        return false;
    }
    bool found = false;
    {
        std::lock_guard<std::mutex> lock(mu_);
        auto it = items_.find(rel);
        if (it == items_.end()) {
            set_err(err, "unknown item");
            return false;
        }
        it->second.state = DlState::Pending;
        it->second.attempts = 0;
        it->second.retry_at_ms = 0;
        it->second.reason.clear();
        it->second.in_flight = false;
        it->second.ts = unix_now();
        damaged_.erase(rel);
        found = true;
    }
    if (found) {
        std::string line = "{\"ts\":" + std::to_string(unix_now()) + ",\"op\":\"retry\",\"rel\":" +
                           json_quote(rel) + "}\n";
        std::string append_err;
        append_event(line, &append_err);
    }
    return found;
}

bool DownloadQueue::retry_hash(const std::string& path_hash, std::string* err) {
    std::string rel;
    {
        std::lock_guard<std::mutex> lock(mu_);
        for (const auto& kv : items_) {
            if (restore_path_hash(kv.first) == path_hash) {
                rel = kv.first;
                break;
            }
        }
    }
    if (rel.empty()) {
        set_err(err, "unknown path hash");
        return false;
    }
    return retry(rel, err);
}

int DownloadQueue::retry_all() {
    std::vector<std::string> targets;
    {
        std::lock_guard<std::mutex> lock(mu_);
        for (const auto& kv : items_) {
            if (kv.second.state == DlState::Failed || kv.second.state == DlState::Quarantined) {
                targets.push_back(kv.first);
            }
        }
    }
    int count = 0;
    for (const std::string& rel : targets) {
        std::string err;
        if (retry(rel, &err)) ++count;
    }
    return count;
}

DlCounters DownloadQueue::counters() const {
    std::lock_guard<std::mutex> lock(mu_);
    DlCounters out;
    out.dry_run = config_.dry_run;
    out.paused = paused_.load();
    out.updated_at = counters_at_;
    int64_t live = 0;
    for (const auto& kv : items_) {
        const Item& item = kv.second;
        switch (item.state) {
            case DlState::Pending: ++out.pending; break;
            case DlState::Active: ++out.active; break;
            case DlState::Planned: ++out.planned; break;
            case DlState::Done: ++out.done; break;
            case DlState::Skip: ++out.skipped; break;
            case DlState::Conflict: ++out.conflicts; break;
            case DlState::Failed: ++out.failed; break;
            case DlState::Quarantined: ++out.quarantined; break;
        }
        if (item.size > 0) out.bytes_total += item.size;
        live += item.live;
    }
    // bytes_done counts finalized bytes plus whatever the GETs have written so
    // far, so the total bar advances during a transfer instead of after it.
    out.bytes_done = bytes_done_ + live;
    return out;
}

std::vector<DlItemView> DownloadQueue::items() const {
    std::vector<DlItemView> out;
    {
        std::lock_guard<std::mutex> lock(mu_);
        out.reserve(items_.size());
        for (const auto& kv : items_) {
            const Item& item = kv.second;
            DlItemView view;
            view.path_hash = restore_path_hash(item.rel);
            view.name = dav::path_basename(item.rel);
            view.state = item.state;
            view.size = item.size;
            view.bytes = item.live > item.bytes ? item.live : item.bytes;
            view.attempts = item.attempts;
            view.next_at = item.retry_at_ms > 0
                                   ? item.retry_at_ms / 1000
                                   : 0;
            view.reason = item.reason;
            view.updated_at = item.ts;
            out.push_back(std::move(view));
        }
    }
    std::stable_sort(out.begin(), out.end(), [](const DlItemView& a, const DlItemView& b) {
        if (a.updated_at != b.updated_at) return a.updated_at > b.updated_at;
        return a.path_hash < b.path_hash;
    });
    if (out.size() > kDlMaxStatusItems) out.resize(kDlMaxStatusItems);
    return out;
}

int64_t DownloadQueue::sample_speed_locked(int64_t now_ms_value, int64_t bytes_done) const {
    if (speed_at_ms_ <= 0) {
        speed_at_ms_ = now_ms_value;
        speed_bytes_ = bytes_done;
        return 0;
    }
    const int64_t elapsed = now_ms_value - speed_at_ms_;
    if (elapsed < kDlSpeedWindowMs) return speed_bps_;
    const int64_t delta = bytes_done - speed_bytes_;
    speed_bps_ = delta > 0 ? delta * 1000 / elapsed : 0;
    speed_at_ms_ = now_ms_value;
    speed_bytes_ = bytes_done;
    return speed_bps_;
}

DownloadStatus DownloadQueue::status() const {
    DownloadStatus out;
    out.enabled = true;
    out.dry_run = config_.dry_run;
    out.paused = paused_.load();
    out.concurrency = config_.concurrency;
    {
        std::lock_guard<std::mutex> lock(mu_);
        int64_t live = 0;
        for (const auto& kv : items_) live += kv.second.live;
        out.speed_bps = sample_speed_locked(now_ms(), bytes_done_ + live);
    }
    out.counters = counters();
    out.items = items();
    return out;
}

std::string DownloadQueue::status_json() const { return download_status_json(status()); }

size_t DownloadQueue::journal_records() const {
    std::lock_guard<std::mutex> lock(journal_mu_);
    return records_;
}

size_t DownloadQueue::unknown_ops() const {
    std::lock_guard<std::mutex> lock(mu_);
    return unknown_ops_;
}

size_t DownloadQueue::dropped_paths() const {
    std::lock_guard<std::mutex> lock(mu_);
    return dropped_paths_;
}

// ---------------------------------------------------------------------------
// DownloadService

DownloadService::DownloadService(DownloadConfig config, DownloadDav* dav, DownloadFs* fs,
                                 DownloadSleeper* sleeper, RestoreMetaHook* meta_hook,
                                 JournalHash* journal)
    : queue_(std::move(config), dav, fs, sleeper, meta_hook, journal) {
    run_on_start_ = queue_.config().run_on_start;
    enumerate_on_cycle_ = queue_.config().enumerate_on_cycle;
}

DownloadService::~DownloadService() { stop(); }

bool DownloadService::start(std::string* err) {
    if (thread_.joinable()) {
        set_err(err, "already running");
        return false;
    }
    if (!opened_) {
        if (!queue_.open(err)) return false;
        opened_ = true;
    }
    stop_.store(false);
    cancel_.store(false);
    // v2: mid-cycle /status refreshes while a file streams (throttled upstream).
    queue_.set_progress_hint([this] { publish(); });
    {
        std::lock_guard<std::mutex> lock(mu_);
        busy_ = run_on_start_;
        first_ = run_on_start_;
        wake_ = false;
    }
    thread_ = std::thread([this]() { loop(); });
    if (run_on_start_) cv_.notify_all();
    return true;
}

void DownloadService::stop() {
    {
        std::lock_guard<std::mutex> lock(mu_);
        stop_.store(true);
        cancel_.store(true);
    }
    cv_.notify_all();
    if (thread_.joinable()) thread_.join();
}

bool DownloadService::running() const { return thread_.joinable() && !stop_.load(); }

void DownloadService::trigger_now() {
    {
        std::lock_guard<std::mutex> lock(mu_);
        wake_ = true;
    }
    cv_.notify_all();
}

void DownloadService::pause() { queue_.pause(); }

void DownloadService::resume() {
    queue_.resume();
    trigger_now();
}

bool DownloadService::retry(const std::string& rel, std::string* err) {
    const bool ok = queue_.retry(rel, err);
    if (ok) trigger_now();
    return ok;
}

bool DownloadService::retry_hash(const std::string& path_hash, std::string* err) {
    const bool ok = queue_.retry_hash(path_hash, err);
    if (ok) trigger_now();
    return ok;
}

int DownloadService::retry_all() {
    const int count = queue_.retry_all();
    if (count > 0) trigger_now();
    return count;
}

std::string DownloadService::status_json() const { return queue_.status_json(); }

bool DownloadService::wait_idle(int64_t timeout_ms) {
    std::unique_lock<std::mutex> lock(mu_);
    if (timeout_ms <= 0) timeout_ms = 1;
    return idle_cv_.wait_for(lock, std::chrono::milliseconds(timeout_ms),
                             [&]() { return !busy_ && !wake_; });
}

void DownloadService::set_status_sink(std::function<void(const std::string&)> sink) {
    std::lock_guard<std::mutex> lock(mu_);
    status_sink_ = std::move(sink);
}

void DownloadService::set_status_view_sink(std::function<void(const DownloadStatus&)> sink) {
    std::lock_guard<std::mutex> lock(mu_);
    status_view_sink_ = std::move(sink);
}

void DownloadService::set_log(std::function<void(const std::string&)> log) {
    queue_.set_log(std::move(log));
}

void DownloadService::publish() {
    // One snapshot per cycle: the JSON string and the structured view must
    // describe the same instant, otherwise /status could show items[] from one
    // run and counters from the next.
    const DownloadStatus status = queue_.status();
    const std::string json = download_status_json(status);
    std::function<void(const std::string&)> sink;
    std::function<void(const DownloadStatus&)> view_sink;
    {
        std::lock_guard<std::mutex> lock(mu_);
        sink = status_sink_;
        view_sink = status_view_sink_;
    }
    if (view_sink) view_sink(status);
    if (sink) sink(json);
}

void DownloadService::loop() {
    for (;;) {
        {
            std::unique_lock<std::mutex> lock(mu_);
            cv_.wait(lock, [&]() { return stop_.load() || wake_ || busy_; });
            if (stop_.load()) return;
            wake_ = false;
            run_on_start_ = false;
            busy_ = true;
        }
        cancel_.store(false);
        std::atomic<bool> cancel{false};
        DownloadStats stats;
        if (enumerate_on_cycle_) {
            queue_.enumerate(&cancel, &stats);
        }
        queue_.run(&cancel);
        publish();
        {
            std::lock_guard<std::mutex> lock(mu_);
            busy_ = false;
        }
        idle_cv_.notify_all();
    }
}

}  // namespace mgs
