#include "queue.h"
#include "dav_verify.h"

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <mutex>
#include <thread>
#include <utility>

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <io.h>
#include <windows.h>
#else
#include <ifaddrs.h>
#include <net/if.h>
#endif

#include "journal.h"
#include "json_lite.h"
#include "preview_guard.h"
#include "sidecar_v2.h"

#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif
#ifndef O_BINARY
#define O_BINARY 0
#endif

namespace mgs {
namespace {

constexpr int64_t kSecond = 1000;
constexpr int64_t kMinute = 60 * kSecond;
constexpr int64_t kHour = 60 * kMinute;
constexpr int64_t kDay = 24 * kHour;
constexpr int64_t kWifiRetryMs = 60 * kSecond;
constexpr int64_t kMaxRetryAfterMs = kDay;
constexpr size_t kSyncEvery = 32;
constexpr size_t kCompactEvery = 1000;
constexpr size_t kMaxStateFileBytes = 64 * 1024 * 1024;

void set_err(std::string* err, const char* fmt, const char* detail = nullptr) {
    if (!err) return;
    char buf[192];
    if (detail) {
        snprintf(buf, sizeof(buf), fmt, detail);
    } else {
        snprintf(buf, sizeof(buf), "%s", fmt);
    }
    *err = buf;
}

int sync_fd(int fd) {
#ifdef _WIN32
    return _commit(fd);
#else
    return fsync(fd);
#endif
}

bool truncate_fd(int fd, uint64_t size) {
#ifdef _WIN32
    return _chsize_s(fd, static_cast<long long>(size)) == 0;
#else
    return ftruncate(fd, static_cast<off_t>(size)) == 0;
#endif
}

bool stat_file(const std::string& path, int64_t* size, int64_t* mtime, FileRevision* revision = nullptr) {
#ifdef _WIN32
    struct _stat64 st;
    if (revision) {
        // The Windows CRT sets st_ino to zero. Read identity and timestamps
        // from the same open file so an atomic replacement cannot pass as the
        // source just verified, even when size and mtime were preserved.
        const int fd = _open(path.c_str(), _O_RDONLY | _O_BINARY);
        if (fd < 0) return false;
        BY_HANDLE_FILE_INFORMATION info{};
        const bool ok = _fstat64(fd, &st) == 0 &&
                GetFileInformationByHandle(reinterpret_cast<HANDLE>(_get_osfhandle(fd)), &info);
        _close(fd);
        if (!ok) return false;
        *revision = FileRevision::from(st);
        revision->inode = static_cast<int64_t>(
                (static_cast<uint64_t>(info.nFileIndexHigh) << 32) | info.nFileIndexLow);
        revision->modified_ns = ((static_cast<uint64_t>(info.ftLastWriteTime.dwHighDateTime) << 32) |
                                 info.ftLastWriteTime.dwLowDateTime) % 10000000 * 100;
    } else if (_stat64(path.c_str(), &st) != 0) {
        return false;
    }
#else
    struct stat st;
    if (::stat(path.c_str(), &st) != 0) return false;
    if (revision) *revision = FileRevision::from(st);
#endif
    *size = static_cast<int64_t>(st.st_size);
    *mtime = static_cast<int64_t>(st.st_mtime);
    return true;
}

bool unchanged(const std::string& path, int64_t size, int64_t mtime, const FileRevision& initial) {
    FileRevision current;
    int64_t bytes, modified;
    return stat_file(path, &bytes, &modified, &current) && bytes == size &&
           modified == mtime && !(current != initial);
}

bool file_exists(const std::string& path) {
    int64_t size = 0;
    int64_t mtime = 0;
    return stat_file(path, &size, &mtime);
}

std::string join_path(const std::string& dir, const std::string& name) {
    if (dir.empty()) return name;
    if (dir.back() == '/') return dir + name;
    return dir + "/" + name;
}

std::string trim(const std::string& text) {
    size_t begin = 0;
    size_t end = text.size();
    while (begin < end && (text[begin] == ' ' || text[begin] == '\t')) ++begin;
    while (end > begin && (text[end - 1] == ' ' || text[end - 1] == '\t')) --end;
    return text.substr(begin, end - begin);
}

bool is_digits(const std::string& text) {
    if (text.empty()) return false;
    for (char c : text) {
        if (c < '0' || c > '9') return false;
    }
    return true;
}

int month_index(const char* name) {
    static const char* kMonths[] = {"Jan", "Feb", "Mar", "Apr", "May", "Jun",
                                    "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};
    for (int i = 0; i < 12; ++i) {
        if (strncmp(name, kMonths[i], 3) == 0) return i;
    }
    return -1;
}

// "Sun, 06 Nov 1994 08:49:37 GMT" -> epoch ms. False when unparsable.
bool parse_http_date(const std::string& text, int64_t* epoch_ms) {
    char weekday[8] = {};
    char month[8] = {};
    int day = 0;
    int year = 0;
    int hh = 0;
    int mm = 0;
    int ss = 0;
    if (sscanf(text.c_str(), "%7[^,], %d %7s %d %d:%d:%d", weekday, &day, month, &year, &hh, &mm,
               &ss) != 7) {
        return false;
    }
    const int mon = month_index(month);
    if (mon < 0 || day < 1 || day > 31 || year < 1970 || hh > 23 || mm > 59 || ss > 60) return false;
    struct tm tm_value {};
    tm_value.tm_year = year - 1900;
    tm_value.tm_mon = mon;
    tm_value.tm_mday = day;
    tm_value.tm_hour = hh;
    tm_value.tm_min = mm;
    tm_value.tm_sec = ss;
#ifdef _WIN32
    const time_t seconds = _mkgmtime(&tm_value);
#else
    const time_t seconds = timegm(&tm_value);
#endif
    if (seconds == static_cast<time_t>(-1)) return false;
    *epoch_ms = static_cast<int64_t>(seconds) * 1000;
    return true;
}

const char* state_text(ItemState state) {
    switch (state) {
        case ItemState::Pending: return "pending";
        case ItemState::Uploading: return "uploading";
        case ItemState::PostProcessing: return "post_processing";
        case ItemState::Ok: return "ok";
        case ItemState::Skip: return "skip";
        case ItemState::Fail: return "fail";
    }
    return "pending";
}

ItemState parse_state(const std::string& text) {
    if (text == "uploading") return ItemState::Uploading;
    // post_processing is runtime-only (never persisted as such): a crash while
    // the post pool was running replays as pending.
    if (text == "ok") return ItemState::Ok;
    if (text == "skip") return ItemState::Skip;
    if (text == "fail") return ItemState::Fail;
    return ItemState::Pending;
}

int64_t json_number(const json::Value* value, int64_t fallback) {
    if (!value || !value->is_number()) return fallback;
    return static_cast<int64_t>(value->number);
}

const char* json_string(const json::Value* value, const char* fallback) {
    if (!value || !value->is_string()) return fallback;
    return value->str.c_str();
}

}  // namespace

const char* item_state_name(ItemState state) { return state_text(state); }

int64_t retry_backoff_ms(int attempt) {
    static const int64_t kSteps[] = {30 * kSecond, 2 * kMinute, 10 * kMinute, kHour,
                                     6 * kHour,   kDay,        kDay,       kDay};
    if (attempt < 1) attempt = 1;
    if (attempt > kMaxAttempts) attempt = kMaxAttempts;
    return kSteps[attempt - 1];
}

int64_t retry_jitter_ms(int64_t base_ms, uint32_t sample) {
    if (sample > 9999) sample = 9999;
    const int64_t low = base_ms * 80 / 100;
    const int64_t span = base_ms * 40 / 100;
    return low + span * static_cast<int64_t>(sample) / 9999;
}

StatusClass classify_status(int status) {
    if (status >= 200 && status < 300) return StatusClass::Success;
    if (status == 429) return StatusClass::RetryAfter;
    if (status == 507) return StatusClass::Terminal;  // insufficient storage: do not retry
    if (status == 0 || status == 408 || status == 425 || status >= 500) {
        return StatusClass::Retryable;
    }
    return StatusClass::Terminal;
}

bool is_tls_cert_error(const std::string& code) {
    // A missing trust anchor or a hostname/chain mismatch cannot be fixed by
    // retrying, so these become terminal on the first failure instead of
    // walking the 35s -> 681s backoff (t21 F4).
    return code == "TlsVerify" || code == "TlsUnavailable";
}

bool parse_retry_after(const std::string& value, int64_t now_ms, int64_t* delay_ms) {
    const std::string text = trim(value);
    if (text.empty()) return false;
    if (is_digits(text)) {
        int64_t seconds = 0;
        for (char c : text) {
            seconds = seconds * 10 + (c - '0');
            if (seconds > kMaxRetryAfterMs / 1000) {
                seconds = kMaxRetryAfterMs / 1000;
                break;
            }
        }
        *delay_ms = seconds * 1000;
        return true;
    }
    int64_t epoch_ms = 0;
    if (!parse_http_date(text, &epoch_ms)) return false;
    int64_t delta = epoch_ms - now_ms;
    if (delta < 0) delta = 0;
    if (delta > kMaxRetryAfterMs) delta = kMaxRetryAfterMs;
    *delay_ms = delta;
    return true;
}

QueueClock* system_clock() {
    class Impl final : public QueueClock {
      public:
        int64_t now_ms() override {
            return std::chrono::duration_cast<std::chrono::milliseconds>(
                           std::chrono::system_clock::now().time_since_epoch())
                    .count();
        }
    };
    static Impl impl;
    return &impl;
}

QueueSleeper* system_sleeper() {
    class Impl final : public QueueSleeper {
      public:
        void sleep_ms(int64_t ms) override {
            if (ms <= 0) return;
            std::this_thread::sleep_for(std::chrono::milliseconds(ms));
        }
    };
    static Impl impl;
    return &impl;
}

WifiCheck* system_wifi_check() {
    class Impl final : public WifiCheck {
      public:
        bool wifi_up() override {
#ifdef _WIN32
            return true;
#else
            struct ifaddrs* list = nullptr;
            if (getifaddrs(&list) != 0) return false;
            bool up = false;
            for (struct ifaddrs* it = list; it; it = it->ifa_next) {
                if (!it->ifa_name || !it->ifa_addr) continue;
                if (it->ifa_addr->sa_family != AF_INET) continue;
                if ((it->ifa_flags & IFF_UP) == 0) continue;
                if (strncmp(it->ifa_name, "wlan", 4) == 0) {
                    up = true;
                    break;
                }
            }
            freeifaddrs(list);
            return up;
#endif
        }
    };
    static Impl impl;
    return &impl;
}

namespace {

int64_t parse_content_length(const std::string& text) {
    if (text.empty()) return -1;
    char* end = nullptr;
    errno = 0;
    const long long value = strtoll(text.c_str(), &end, 10);
    if (errno != 0 || !end || *end != '\0' || value < 0) return -1;
    return static_cast<int64_t>(value);
}

void log_remote_check(const std::string& data_dir, const char* method, int64_t size,
                      const std::string& result) {
    // Never logs the URL, user or Authorization: only method/size/result.
    engine_log(data_dir.c_str(), "remote_check method=%s size=%lld result=%s", method,
               static_cast<long long>(size), result.c_str());
}

class DavOpsImpl final : public DavOps {
  public:
    DavOpsImpl(dav::Options options, std::string user, std::string pass)
        : options_(options), user_(std::move(user)), pass_(std::move(pass)) {
        if (!options_.log) {
            // TLS diagnostics (tls_ca / tls_verify) go to engine.log: never the
            // URL, credentials or certificate bodies.
            options_.log = [](const std::string& line) {
                engine_log(kDefaultDataDir, "%s", line.c_str());
            };
        }
    }

    DavResult head(const std::string& url) override {
        dav::Url parsed;
        std::string err;
        if (!dav::parse_url(url, &parsed, &err)) return DavResult{0, "bad_url", -1, "", ""};
        apply_auth(&parsed);
        const dav::Result result = dav::head_request(parsed, options_);
        DavResult out;
        out.status = result.status;
        out.code = result.error == dav::Error::Ok ? "" : dav::error_name(result.error);
        out.content_length = parse_content_length(result.head.header("Content-Length"));
        out.retry_after = result.head.header("Retry-After");
        return out;
    }

    DavResult propfind_size(const std::string& url) override {
        dav::Url parsed;
        std::string err;
        if (!dav::parse_url(url, &parsed, &err)) return DavResult{0, "bad_url", -1, "", ""};
        apply_auth(&parsed);
        const dav::Result result = dav::propfind_resource(parsed, options_);
        DavResult out;
        out.status = result.status;
        out.code = result.error == dav::Error::Ok ? "" : dav::error_name(result.error);
        out.content_length = result.content_length;
        out.retry_after = result.head.header("Retry-After");
        return out;
    }

    DavResult put(const std::string& url, const std::string& local_abs, int64_t size,
                  std::atomic<bool>* cancel) override {
        std::unique_ptr<DavOps::PutHandle> handle;
        DavResult out = put_begin(url, local_abs, size, cancel, &handle);
        if (handle) return put_finish(std::move(handle), cancel);
        return out;
    }

    DavResult put_begin(const std::string& url, const std::string& local_abs, int64_t size,
                        std::atomic<bool>* cancel,
                        std::unique_ptr<DavOps::PutHandle>* handle) override {
        if (handle) handle->reset();
        dav::Url parsed;
        std::string err;
        if (!dav::parse_url(url, &parsed, &err)) return DavResult{0, "bad_url", -1, "", ""};
        apply_auth(&parsed);
        const int fd = ::open(local_abs.c_str(), O_RDONLY | O_CLOEXEC);
        if (fd < 0) return DavResult{0, "local_gone", -1, "", ""};
        dav::Options options = put_options(cancel, local_abs);
        dav::PutBegin begin = dav::put_file_begin(parsed, fd, size, options);
        DavResult out = to_dav_result(begin.result);
        if (begin.session && handle) {
            *handle = std::make_unique<PutHandleImpl>(std::move(begin.session), fd);
            return out;
        }
        ::close(fd);
        if (begin.session) {
            // No handle requested: finish inline so the fd can be closed.
            const dav::Result fin = dav::put_file_complete(std::move(begin.session), options);
            return to_dav_result(fin);
        }
        return out;
    }

    DavResult put_finish(std::unique_ptr<DavOps::PutHandle> handle,
                         std::atomic<bool>* cancel) override {
        auto* impl = static_cast<PutHandleImpl*>(handle.get());
        if (!impl || !impl->session) return DavResult{0, "no_handle", -1, "", ""};
        dav::Options options = put_options(cancel, std::string());
        const dav::Result fin = dav::put_file_complete(std::move(impl->session), options);
        return to_dav_result(fin);
    }

    void set_put_progress(PutProgressFn fn) override {
        std::lock_guard<std::mutex> lock(progress_mu_);
        put_progress_ = std::move(fn);
    }

    DavResult mkcol(const std::string& url) override {
        dav::Url parsed;
        std::string err;
        if (!dav::parse_url(url, &parsed, &err)) return DavResult{0, "bad_url", -1, "", ""};
        apply_auth(&parsed);
        // RFC 4918 §9.3: MKCOL targets the collection URL, trailing slash and
        // all. nginx dav answers 301 to the slash-less form (t3 F3).
        const dav::Result result = dav::mkcol(dav::collection_url(parsed), options_);
        DavResult out;
        out.status = result.status;
        out.code = result.error == dav::Error::Ok ? "" : dav::error_name(result.error);
        return out;
    }

    dav::Options small_options() const {
        dav::Options o = options_;
        o.connect_timeout_ms = 15000;
        o.io_timeout_ms = 30000;
        o.metadata_timeout_ms = 30000;
        o.max_body_bytes = 64 * 1024;
        o.cancel = nullptr;
        o.progress = nullptr;
        return o;
    }

    bool verify_uploaded(const std::string& url, int64_t size, const std::string& sha,
                         std::atomic<bool>* cancel) override {
        dav::Url parsed;
        std::string err, actual;
        if (sha.size() != 64 || !dav::parse_url(url, &parsed, &err)) return false;
        apply_auth(&parsed);
        auto options = options_;
        options.cancel = cancel;
        options.progress = nullptr;
        return dav::read_original_digest(parsed, options, size, &actual, &err) && actual == sha;
    }

    DavResult get_small(const std::string& url, size_t max_bytes, std::string* body) override {
        dav::Url parsed;
        std::string err;
        if (!dav::parse_url(url, &parsed, &err)) return DavResult{0, "bad_url", -1, "", ""};
        apply_auth(&parsed);
        dav::Request req;
        req.method = "GET";
        req.sidecar_get = true;
        req.url = parsed;
        dav::Options options = small_options();
        dav::Result result = dav::request(req, options);
        DavResult out;
        out.status = result.status;
        out.code = result.error == dav::Error::Ok ? "" : dav::error_name(result.error);
        if (result.error == dav::Error::Ok && result.status == 200) {
            if (result.body.size() > max_bytes) {
                out.code = "too_large";
                return out;
            }
            if (body) *body = result.body;
        }
        return out;
    }

    DavResult put_small(const std::string& url, const std::string& body) override {
        dav::Url parsed;
        std::string err;
        if (!dav::parse_url(url, &parsed, &err)) return DavResult{0, "bad_url", -1, "", ""};
        apply_auth(&parsed);
        dav::Options options = small_options();
        // Some providers create parents on PUT even if MKCOL is unsupported.
        (void)dav::ensure_sidecar_parent(parsed, options);
        dav::Request req;
        req.method = "PUT";
        req.url = parsed;
        req.headers.emplace_back("Content-Type", "application/json");
        req.body = body.data();
        req.body_len = body.size();
        const dav::Result result = dav::request(req, options);
        DavResult out;
        out.status = result.status;
        out.code = result.error == dav::Error::Ok ? "" : dav::error_name(result.error);
        out.bytes_sent = result.bytes_sent;
        return out;
    }

  private:
    class PutHandleImpl final : public DavOps::PutHandle {
      public:
        PutHandleImpl(std::unique_ptr<dav::PutSession> s, int fd) : session(std::move(s)), fd_(fd) {}
        ~PutHandleImpl() override {
            if (fd_ >= 0) ::close(fd_);
        }
        std::unique_ptr<dav::PutSession> session;

      private:
        int fd_ = -1;
    };

    static DavResult to_dav_result(const dav::Result& result) {
        DavResult out;
        out.status = result.status;
        out.code = result.error == dav::Error::Ok ? "" : dav::error_name(result.error);
        out.sha256_hex = result.sha256_hex;
        out.retry_after = result.head.header("Retry-After");
        out.bytes_read = result.bytes_read;
        out.bytes_sent = result.bytes_sent;
        return out;
    }

    dav::Options put_options(std::atomic<bool>* cancel, const std::string& local_abs) {
        dav::Options options = options_;
        options.cancel = cancel;
        PutProgressFn sink;
        {
            std::lock_guard<std::mutex> lock(progress_mu_);
            sink = put_progress_;
        }
        options.progress = [cancel, sink, local_abs](int64_t sent, int64_t total) {
            if (sink) sink(local_abs, sent, total);
            return !(cancel && cancel->load());
        };
        return options;
    }

    void apply_auth(dav::Url* url) const {
        if (user_.empty()) return;
        url->has_userinfo = true;
        url->user = user_;
        url->pass = pass_;
    }

    dav::Options options_;
    std::string user_;
    std::string pass_;
    std::mutex progress_mu_;
    PutProgressFn put_progress_;
};

}  // namespace

DavOps* make_dav_ops(const dav::Options& options, const std::string& user,
                     const std::string& pass) {
    return new DavOpsImpl(options, user, pass);
}

bool queue_start_allowed(const GuardState& guard) {
    return guard.mode == Mode::Upload && guard.config_valid && !guard.safe_lock &&
           !guard.crash_flag;
}

Queue::Queue(QueueConfig config, DavOps* dav, QueueClock* clock, QueueSleeper* sleeper,
             WifiCheck* wifi)
    : config_(std::move(config)), dav_(dav), clock_(clock), sleeper_(sleeper), wifi_(wifi) {
    if (config_.concurrency < 1) config_.concurrency = 1;
    if (config_.concurrency > 8) config_.concurrency = 8;
    data_dir_ = config_.data_dir;
    jsonl_path_ = join_path(data_dir_, "queue.jsonl");
    snap_path_ = join_path(data_dir_, "queue.snap");
    snap_tmp_path_ = join_path(data_dir_, "queue.snap.tmp");
    meta_options_ = meta_options_from_data_dir(data_dir_);
    // OS4 v2: live per-file upload progress. Installed once, before any worker
    // runs, so the PUT thread can report bytes without touching the queue lock.
    if (dav_) {
        dav_->set_put_progress([this](const std::string& local_abs, int64_t sent, int64_t total) {
            note_put_progress(local_abs, sent, total);
        });
    }
}

Queue::~Queue() { close(); }

int64_t Queue::now_ms() const { return clock_ ? clock_->now_ms() : 0; }

uint32_t Queue::next_random() {
    // xorshift32, seeded per queue; deterministic for tests. Guarded: the
    // scheduler and the post pool both draw jitter samples.
    std::lock_guard<std::mutex> lock(rng_mu_);
    uint32_t x = rng_;
    x ^= x << 13;
    x ^= x >> 17;
    x ^= x << 5;
    rng_ = x ? x : 0x9e3779b9u;
    return rng_;
}

std::string Queue::local_abs(const std::string& rel_path) const {
    std::string root = config_.storage_root;
    while (root.size() > 1 && root.back() == '/') root.pop_back();
    return root + "/" + rel_path;
}

std::string Queue::rel_from_abs(const std::string& abs_path) const {
    std::string root = config_.storage_root;
    while (root.size() > 1 && root.back() == '/') root.pop_back();
    if (abs_path.size() > root.size() + 1 && abs_path.compare(0, root.size(), root) == 0 &&
        abs_path[root.size()] == '/') {
        return abs_path.substr(root.size() + 1);
    }
    return abs_path;
}

void Queue::note_put_progress(const std::string& local_abs, int64_t sent, int64_t total) {
    if (sent <= 0) return;
    const std::string rel = rel_from_abs(local_abs);
    std::lock_guard<std::mutex> lock(mu_);
    auto it = items_.find(rel);
    if (it == items_.end()) return;
    Item& item = it->second;
    if (!item.in_flight || item.state != ItemState::Uploading) return;
    if (sent <= item.live) return;  // stale sample (an earlier attempt)
    if (total > 0 && sent > item.size) sent = item.size;
    const int64_t now = now_ms();
    const bool step_hit = sent - item.live >= kUploadProgressBytesStep;
    const bool time_hit = progress_at_ms_ <= 0 || now - progress_at_ms_ >= kUploadProgressIntervalMs;
    if (!step_hit && !time_hit) return;
    item.live = sent;
    progress_at_ms_ = now;
}

std::string Queue::remote_url(const std::string& rel_path) const {
    std::string base = config_.base_url;
    while (!base.empty() && base.back() == '/') base.pop_back();
    std::string root = config_.remote_root;
    if (root.empty() || root.front() != '/') root = "/" + root;
    while (root.size() > 1 && root.back() == '/') root.pop_back();
    return base + root + "/" + dav::encode_path(rel_path);
}

std::string Queue::parent_url(const std::string& rel_path) const {
    const size_t slash = rel_path.rfind('/');
    if (slash == std::string::npos) return remote_url("");
    std::string dir = rel_path.substr(0, slash);
    return remote_url(dir);
}

bool Queue::safe_lock_present() const { return file_exists(join_path(data_dir_, "SAFE_LOCK")); }

bool Queue::cancel_requested(std::atomic<bool>* cancel) const {
    return cancel && cancel->load();
}

bool Queue::acquire_put_slot(std::atomic<bool>* cancel) {
    std::unique_lock<std::mutex> lock(put_mu_);
    while (put_active_ >= kMaxPutPerHost) {
        if (cancel_requested(cancel)) return false;
        put_cv_.wait_for(lock, std::chrono::milliseconds(100));
    }
    if (cancel_requested(cancel)) return false;
    ++put_active_;
    return true;
}

void Queue::release_put_slot() {
    {
        std::lock_guard<std::mutex> lock(put_mu_);
        --put_active_;
    }
    put_cv_.notify_one();
}

namespace {

bool valid_rel_path(const std::string& path) {
    if (path.empty() || path.front() == '/' || path.back() == '/') return false;
    size_t start = 0;
    while (start <= path.size()) {
        const size_t slash = path.find('/', start);
        const std::string part = path.substr(start, slash == std::string::npos
                                                       ? std::string::npos
                                                       : slash - start);
        if (part.empty() || part == "." || part == "..") return false;
        for (unsigned char c : part) {
            if (c < 0x20 || c == '\\') return false;
        }
        if (slash == std::string::npos) break;
        start = slash + 1;
    }
    return true;
}

std::string event_path(const std::string& path) {
    return "\"path\":\"" + journal_escape(path) + "\"";
}

}  // namespace

Queue::Counters Queue::counters() const {
    std::lock_guard<std::mutex> lock(mu_);
    return counters_locked(false);
}

Queue::Counters Queue::session_counters() const {
    std::lock_guard<std::mutex> lock(mu_);
    return counters_locked(true);
}

bool Queue::origin_downloaded(const std::string& abs, int64_t size) const {
    return origin::has_downloaded(origin_index_, abs, size);
}

void Queue::begin_session() {
    std::lock_guard<std::mutex> lock(mu_);
    for (auto& kv : items_) {
        Item& item = kv.second;
        const bool live = item.state == ItemState::Pending || item.state == ItemState::Uploading ||
                          item.state == ItemState::PostProcessing;
        // Stale pending entries for files we downloaded ourselves are not part
        // of this round and must not inflate its counters.
        item.session = !config_.scanned_only && live && !origin_downloaded(local_abs(item.path), item.size);
    }
}

Queue::Counters Queue::counters_locked(bool session_only) const {
    Counters next;
    int64_t live = 0;
    for (const auto& kv : items_) {
        const Item& item = kv.second;
        if (session_only && !item.session) continue;
        switch (item.state) {
            case ItemState::Pending: ++next.pending; break;
            case ItemState::Uploading: ++next.uploading; break;
            case ItemState::PostProcessing: ++next.post_processing; break;
            case ItemState::Ok: ++next.done; break;
            case ItemState::Skip:
                ++next.done;
                ++next.skipped;
                break;
            case ItemState::Fail:
                ++next.failed;
                if (item.reason == "local_changed") ++next.local_changed;
                break;
        }
        // Real network traffic, kept even when the item ends as remote_same:
        // the bytes were already uploaded before the skip was detected.
        // t2: retries may re-send body bytes, but a single object can never
        // contribute more than its size to the progress totals (no inflation).
        next.bytes_sent += (item.size > 0 && item.sent > item.size) ? item.size : item.sent;
        live += item.live;
        next.bytes_total += item.size;
        if (item.ts > next.updated_at_ms) next.updated_at_ms = item.ts;
    }
    // bytes_done = confirmed traffic + the bytes of the PUT that is running
    // right now, so the App's total bar advances while a file uploads.
    next.bytes_done = next.bytes_sent + live;
    next.speed_bps = sample_speed_locked(now_ms(), next.bytes_done);
    return next;
}

int64_t Queue::sample_speed_locked(int64_t now_ms_value, int64_t bytes_done) const {
    // Same window/algorithm as the download lane, so both bars move alike.
    if (speed_at_ms_ <= 0) {
        speed_at_ms_ = now_ms_value;
        speed_bytes_ = bytes_done;
        return 0;
    }
    const int64_t elapsed = now_ms_value - speed_at_ms_;
    if (elapsed < kUploadSpeedWindowMs) return speed_bps_;
    const int64_t delta = bytes_done - speed_bytes_;
    speed_bps_ = delta > 0 ? delta * 1000 / elapsed : 0;
    speed_at_ms_ = now_ms_value;
    speed_bytes_ = bytes_done;
    return speed_bps_;
}

std::vector<QueueItemView> Queue::items() const {
    std::lock_guard<std::mutex> lock(mu_);
    return items_locked(false);
}

std::vector<QueueItemView> Queue::session_items() const {
    std::lock_guard<std::mutex> lock(mu_);
    return items_locked(true);
}

std::vector<QueueItemView> Queue::items_locked(bool session_only) const {
    std::vector<QueueItemView> out;
    out.reserve(items_.size());
    for (const auto& kv : items_) {
        const Item& item = kv.second;
        if (session_only && !item.session) continue;
        QueueItemView view;
        view.path = item.path;
        view.size = item.size;
        view.mtime = item.mtime;
        view.state = item.state;
        view.attempts = item.attempts;
        view.retry_at_ms = item.retry_at_ms;
        view.reason = item.reason;
        view.ts = item.ts;
        view.progress = item.state == ItemState::PostProcessing ? item.size : item.live;
        view.name = dav::path_basename(item.path);
        out.push_back(std::move(view));
    }
    std::sort(out.begin(), out.end(), [](const QueueItemView& a, const QueueItemView& b) {
        if (a.mtime != b.mtime) return a.mtime < b.mtime;
        return a.path < b.path;
    });
    return out;
}

size_t Queue::journal_records() const {
    std::lock_guard<std::mutex> lock(mu_);
    return records_;
}

size_t Queue::unknown_ops() const {
    std::lock_guard<std::mutex> lock(mu_);
    return unknown_ops_;
}

size_t Queue::dropped_paths() const {
    std::lock_guard<std::mutex> lock(mu_);
    return dropped_paths_;
}

bool Queue::append_event(const std::string& line, std::string* err) {
    if (jsonl_fd_ < 0) {
        set_err(err, "queue journal not open");
        return false;
    }
    size_t off = 0;
    while (off < line.size()) {
        const ssize_t written = ::write(jsonl_fd_, line.data() + off, line.size() - off);
        if (written < 0) {
            if (errno == EINTR) continue;
            set_err(err, "queue journal write: %s", strerror(errno));
            return false;
        }
        off += static_cast<size_t>(written);
    }
    ++records_;
    if (++unsynced_ >= static_cast<int>(kSyncEvery)) {
        sync_fd(jsonl_fd_);
        unsynced_ = 0;
    }
    if (records_ >= kCompactEvery) {
        std::string compact_err;
        compact_locked(&compact_err);
    }
    return true;
}

bool Queue::compact_locked(std::string* err) {
    std::string body = "{\"version\":1,\"items\":[";
    bool first = true;
    for (const auto& kv : items_) {
        const Item& item = kv.second;
        if (!first) body += ",";
        first = false;
        body += "{\"path\":\"" + journal_escape(item.path) + "\",\"size\":" +
                std::to_string(item.size) + ",\"mtime\":" + std::to_string(item.mtime) +
                ",\"recheck_id\":" + std::to_string(item.recheck_id) +
                ",\"state\":\"" +
                        state_text(item.state == ItemState::PostProcessing ? ItemState::Pending
                                                                           : item.state) +
                        "\",\"attempts\":" +
                std::to_string(item.attempts) + ",\"retry_at\":" +
                std::to_string(item.retry_at_ms) + ",\"reason\":\"" +
                journal_escape(item.reason) + "\",\"sha256\":\"" +
                journal_escape(item.sha256) + "\",\"remote_size\":" +
                std::to_string(item.remote_size) + ",\"sent\":" + std::to_string(item.sent) +
                ",\"ts\":" + std::to_string(item.ts) + "}";
    }
    body += "]}\n";

    const int fd = ::open(snap_tmp_path_.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC | O_BINARY,
                          0600);
    if (fd < 0) {
        set_err(err, "snapshot open: %s", strerror(errno));
        return false;
    }
    size_t off = 0;
    while (off < body.size()) {
        const ssize_t written = ::write(fd, body.data() + off, body.size() - off);
        if (written < 0) {
            if (errno == EINTR) continue;
            set_err(err, "snapshot write: %s", strerror(errno));
            ::close(fd);
            return false;
        }
        off += static_cast<size_t>(written);
    }
    if (sync_fd(fd) != 0) {
        set_err(err, "snapshot fsync: %s", strerror(errno));
        ::close(fd);
        return false;
    }
    ::close(fd);
#ifdef _WIN32
    // Windows rename() refuses to replace an existing file.
    ::remove(snap_path_.c_str());
#endif
    if (::rename(snap_tmp_path_.c_str(), snap_path_.c_str()) != 0) {
        set_err(err, "snapshot rename: %s", strerror(errno));
        return false;
    }
    if (jsonl_fd_ >= 0 && !truncate_fd(jsonl_fd_, 0)) {
        set_err(err, "journal truncate: %s", strerror(errno));
        return false;
    }
    records_ = 0;
    unsynced_ = 0;
    return true;
}

bool Queue::compact(std::string* err) {
    std::lock_guard<std::mutex> lock(mu_);
    return compact_locked(err);
}

bool Queue::load_snapshot(std::string* err) {
    if (!file_exists(snap_path_)) return true;
    std::FILE* file = std::fopen(snap_path_.c_str(), "rb");
    if (!file) {
        set_err(err, "snapshot open: %s", strerror(errno));
        return false;
    }
    std::string text;
    char buffer[8192];
    size_t n = 0;
    while ((n = std::fread(buffer, 1, sizeof(buffer), file)) > 0) {
        text.append(buffer, n);
        if (text.size() > kMaxStateFileBytes) break;
    }
    std::fclose(file);
    json::Value root;
    char parse_err[128] = {};
    if (!json::parse(text.data(), text.size(), &root, parse_err, sizeof(parse_err)) ||
        !root.is_object()) {
        set_err(err, "snapshot parse: %s", parse_err[0] ? parse_err : "invalid");
        return false;
    }
    const json::Value* items = root.find("items");
    if (!items || !items->is_array()) {
        set_err(err, "snapshot missing items");
        return false;
    }
    for (const json::Value& entry : items->array) {
        if (!entry.is_object()) continue;
        const char* path = json_string(entry.find("path"), "");
        if (!valid_rel_path(path)) {
            ++dropped_paths_;
            continue;
        }
        Item item;
        item.path = path;
        item.recheck_id = json_number(entry.find("recheck_id"), 0);
        item.size = json_number(entry.find("size"), 0);
        item.mtime = json_number(entry.find("mtime"), 0);
        item.state = parse_state(json_string(entry.find("state"), "pending"));
        item.attempts = static_cast<int>(json_number(entry.find("attempts"), 0));
        item.retry_at_ms = json_number(entry.find("retry_at"), 0);
        item.reason = json_string(entry.find("reason"), "");
        item.sha256 = json_string(entry.find("sha256"), "");
        item.remote_size = json_number(entry.find("remote_size"), -1);
        item.sent = json_number(entry.find("sent"), 0);
        item.ts = json_number(entry.find("ts"), 0);
        if (item.state == ItemState::Uploading) {
            item.state = ItemState::Pending;
        }
        items_[item.path] = std::move(item);
    }
    return true;
}

bool Queue::replay_line(const std::string& line, bool* ok) {
    *ok = true;
    if (line.empty()) return true;
    json::Value value;
    char err[128] = {};
    if (!json::parse(line.data(), line.size(), &value, err, sizeof(err)) || !value.is_object()) {
        return false;
    }
    const json::Value* op = value.find("op");
    if (!op || !op->is_string()) return false;
    const json::Value* path = value.find("path");
    if (!path || !path->is_string()) return false;
    if (!valid_rel_path(path->str)) {
        ++dropped_paths_;
        return true;
    }
    const std::string& rel = path->str;
    const std::string op_name = op->str;
    auto ensure_item = [&]() -> Item& {
        auto it = items_.find(rel);
        if (it == items_.end()) {
            Item item;
            item.path = rel;
            it = items_.emplace(rel, std::move(item)).first;
        }
        return it->second;
    };
    if (op_name == "enqueue") {
        const int64_t generation = json_number(value.find("recheck_id"), 0);
        const int64_t size = json_number(value.find("size"), 0);
        const int64_t mtime = json_number(value.find("mtime"), 0);
        auto it = items_.find(rel);
        if (it == items_.end()) {
            Item item;
            item.path = rel;
            item.recheck_id = generation;
            item.size = size;
            item.mtime = mtime;
            item.ts = json_number(value.find("ts"), 0);
            items_.emplace(rel, std::move(item));
        } else if (it->second.size != size || it->second.mtime != mtime ||
                   it->second.recheck_id != generation) {
            it->second.recheck_id = generation;
            it->second.sha256.clear();
            it->second.remote_size = -1;
            it->second.size = size;
            it->second.mtime = mtime;
            it->second.state = ItemState::Pending;
            it->second.attempts = 0;
            it->second.retry_at_ms = 0;
            it->second.reason.clear();
            it->second.sent = 0;
        }
        return true;
    }
    if (op_name == "retry_upload" || op_name == "dismiss_upload") {
        auto it = items_.find(rel);
        if (it != items_.end() && it->second.state == ItemState::Fail) {
            Item& item = it->second;
            if (op_name == "retry_upload") {
                item.state = ItemState::Pending;
                item.attempts = 0;
                item.retry_at_ms = item.sent = 0;
                item.reason.clear();
            } else {
                item.reason = "user_ignored";
            }
        }
        return true;
    }
    if (op_name == "attempt") {
        Item& item = ensure_item();
        item.state = ItemState::Uploading;
        item.attempts = static_cast<int>(json_number(value.find("n"), item.attempts));
        item.ts = json_number(value.find("ts"), item.ts);
        return true;
    }
    if (op_name == "ok") {
        Item& item = ensure_item();
        item.state = ItemState::Ok;
        item.attempts = static_cast<int>(json_number(value.find("n"), item.attempts));
        item.sha256 = json_string(value.find("sha256"), "");
        item.remote_size = json_number(value.find("remote_size"), -1);
        item.sent = json_number(value.find("sent"), item.sent);
        item.reason.clear();
        item.retry_at_ms = 0;
        item.ts = json_number(value.find("ts"), item.ts);
        return true;
    }
    if (op_name == "skip") {
        Item& item = ensure_item();
        item.state = ItemState::Skip;
        item.sha256 = json_string(value.find("sha256"), "");
        item.reason = json_string(value.find("reason"), "skipped");
        item.sent = json_number(value.find("sent"), item.sent);
        item.retry_at_ms = 0;
        item.ts = json_number(value.find("ts"), item.ts);
        return true;
    }
    if (op_name == "fail") {
        Item& item = ensure_item();
        const int64_t retry_at = json_number(value.find("retry_at"), 0);
        item.attempts = static_cast<int>(json_number(value.find("n"), item.attempts));
        item.reason = json_string(value.find("err"), "failed");
        item.sent = json_number(value.find("sent"), item.sent);
        item.ts = json_number(value.find("ts"), item.ts);
        if (retry_at > 0 || item.reason == "cancelled") {
            item.state = ItemState::Pending;
            item.retry_at_ms = retry_at;
        } else {
            item.state = ItemState::Fail;
            item.retry_at_ms = 0;
        }
        return true;
    }
    if (op_name == "done") {
        auto it = items_.find(rel);
        if (it != items_.end()) it->second.ts = json_number(value.find("ts"), it->second.ts);
        return true;
    }
    ++unknown_ops_;
    return true;
}

bool Queue::replay_journal(std::string* err) {
    if (!file_exists(jsonl_path_)) return true;
    std::FILE* file = std::fopen(jsonl_path_.c_str(), "rb");
    if (!file) {
        set_err(err, "queue journal open: %s", strerror(errno));
        return false;
    }
    std::string text;
    char buffer[8192];
    size_t n = 0;
    while ((n = std::fread(buffer, 1, sizeof(buffer), file)) > 0) {
        text.append(buffer, n);
        if (text.size() > kMaxStateFileBytes) break;
    }
    std::fclose(file);

    uint64_t good = 0;
    size_t start = 0;
    while (start < text.size()) {
        const size_t newline = text.find('\n', start);
        if (newline == std::string::npos) break;  // partial tail, truncated below
        const std::string line = text.substr(start, newline - start);
        bool ok = true;
        if (!replay_line(line, &ok)) break;  // corrupt line: stop at the previous record
        good = newline + 1;
        start = newline + 1;
    }
    const uint64_t end = text.size();
    if (end > good && jsonl_fd_ < 0) return false;
    if (end > good && jsonl_fd_ >= 0) {
        if (!truncate_fd(jsonl_fd_, good)) {
            set_err(err, "queue journal truncate: %s", strerror(errno));
            return false;
        }
    }
    return true;
}

bool Queue::load_receipts() {
    if (jsonl_fd_ >= 0 || data_dir_.empty()) return false;
    items_.clear();
    std::string err;
    return load_snapshot(&err) && replay_journal(&err);
}

bool Queue::receipt(const std::string& rel, int64_t deleted_ms, int64_t* size,
                    std::string* sha) const {
    const auto it = items_.find(rel);
    if (it == items_.end()) return false;
    const auto& item = it->second;
    if (item.state != ItemState::Ok &&
        !(item.state == ItemState::Skip && item.reason == "remote_same")) return false;
    if (item.sha256.size() != 64 || item.size <= 0 || item.ts <= 0 ||
        item.ts > deleted_ms || item.recheck_id != config_.recheck_id) return false;
    *size = item.size;
    *sha = item.sha256;
    return true;
}

bool Queue::open(std::string* err) {
    close();
    std::lock_guard<std::mutex> lock(mu_);
    data_dir_ = config_.data_dir;
    origin_index_.clear();
    if (data_dir_.empty()) {
        set_err(err, "queue data dir empty");
        return false;
    }
    jsonl_path_ = join_path(data_dir_, "queue.jsonl");
    snap_path_ = join_path(data_dir_, "queue.snap");
    snap_tmp_path_ = join_path(data_dir_, "queue.snap.tmp");
    const int fd = ::open(jsonl_path_.c_str(), O_RDWR | O_APPEND | O_CREAT | O_CLOEXEC | O_BINARY,
                          0600);
    if (fd < 0) {
        set_err(err, "queue journal open: %s", strerror(errno));
        return false;
    }
#ifndef _WIN32
    fchmod(fd, 0600);
#endif
    jsonl_fd_ = fd;
    items_.clear();
    records_ = 0;
    unsynced_ = 0;
    unknown_ops_ = 0;
    dropped_paths_ = 0;
    if (!load_snapshot(err) || !replay_journal(err)) {
        close();
        return false;
    }
    for (auto& kv : items_) {
        if (kv.second.state == ItemState::Uploading) kv.second.state = ItemState::Pending;
    }
    // P2.8: load the slim ledger. A failure is not fatal for the queue itself,
    // but process() then refuses to upload (fail closed). The cached stat lets
    // slim_skip_reason() notice a ledger written by a later slim pass.
    {
        std::lock_guard<std::mutex> slim_lock(slim_mu_);
        std::string slim_err;
        slim_ledger_ok_ = slim_index_.load(data_dir_, &slim_err);
        slim_ledger_size_ = -1;
        slim_ledger_mtime_ = -1;
        struct stat ledger_st {};
        const std::string ledger_path = data_dir_ + "/" + slim::kSlimLedgerName;
        if (::stat(ledger_path.c_str(), &ledger_st) == 0) {
            slim_ledger_size_ = static_cast<int64_t>(ledger_st.st_size);
            slim_ledger_mtime_ = static_cast<int64_t>(ledger_st.st_mtime);
        }
        if (!slim_ledger_ok_) {
            engine_log(data_dir_.c_str(), "slim_ledger unavailable reason=%s", slim_err.c_str());
        }
    }
    // Origin ledger: files landed by our download/restore/slim lanes must not be
    // offered back to WebDAV. A missing ledger is empty; an unreadable one is
    // ignored (fail open, uploads behave as before).
    {
        if (!origin::load_downloaded(data_dir_, &origin_index_)) {
            origin_index_.clear();
            engine_log(data_dir_.c_str(), "origin_ledger unavailable");
        }
    }
    return compact_locked(err);
}

void Queue::close() {
    std::lock_guard<std::mutex> lock(mu_);
    if (jsonl_fd_ >= 0) {
        if (unsynced_ > 0) sync_fd(jsonl_fd_);
        ::close(jsonl_fd_);
        jsonl_fd_ = -1;
    }
    items_.clear();
    origin_index_.clear();
    records_ = 0;
    unsynced_ = 0;
    {
        // P0.5: flush and close the sidecar ledger (0600, append-only).
        std::lock_guard<std::mutex> meta_lock(meta_mu_);
        meta_ledger_.close();
        meta_ready_ = false;
    }
}

bool Queue::admit_known(const std::string& path, int64_t size, int64_t mtime) {
    std::lock_guard<std::mutex> lock(mu_);
    auto it = items_.find(path);
    if (it == items_.end()) return false;
    Item& item = it->second;
    if (item.size != size || item.mtime != mtime || item.recheck_id != config_.recheck_id)
        return false;
    // An atomic replacement can preserve both length and second-resolution mtime.
    if (item.state == ItemState::Fail && item.reason == "local_changed") return false;
    // Only act on unchanged failed sources still present in the selected albums.
    // Dismissal never grants "uploaded" status. A new revision or recheck supersedes it.
    if (item.state == ItemState::Fail) {
        if (item.reason == "user_ignored") return true;
        auto action = config_.failures;
        if (!config_.failure_items.empty()) {
            const auto key = dav::Sha256::hex_of(path.data(), path.size());
            const auto target = config_.failure_items.find(key);
            if (target != config_.failure_items.end()) action = target->second;
        }
        if (action != FailureAction::None) {
            const bool retry = action == FailureAction::Retry;
            const std::string op = retry ? "retry_upload" : "dismiss_upload";
            const auto event = "{\"op\":\"" + op + "\"," + event_path(path) + "}\n";
            std::string err;
            // Compaction inside append_event must see the updated item.
            const Item previous = item;
            bool ok = false;
            if (!replay_line(event, &ok) || !ok || !append_event(event, &err)) {
                item = previous;
            } else if (!retry) {
                return true;
            }
        }
    }
    // Preserve retry deadlines and terminal failures until an explicit recheck.
    if (item.state == ItemState::Pending || item.state == ItemState::Fail) item.session = true;
    return true;
}

bool Queue::enqueue(const std::string& rel_path, int64_t size, int64_t mtime, std::string* err) {
    if (!valid_rel_path(rel_path) || size <= 0) {
        set_err(err, "queue enqueue: invalid path or empty source");
        return false;
    }
    std::lock_guard<std::mutex> lock(mu_);
    auto it = items_.find(rel_path);
    const bool is_new = it == items_.end();
    const bool changed = !is_new && ((it->second.state == ItemState::Fail &&
                                     it->second.reason == "local_changed") || it->second.size != size || it->second.mtime != mtime ||
                                     it->second.recheck_id != config_.recheck_id);
    if (!is_new && !changed) return true;
    Item& item = is_new ? items_[rel_path] : it->second;
    const Item previous = item;
    if (is_new) item.path = rel_path;
    item.recheck_id = config_.recheck_id;
    item.session = true;
    item.size = size;
    item.mtime = mtime;
    item.state = ItemState::Pending;
    item.attempts = 0;
    item.retry_at_ms = 0;
    item.reason.clear();
    item.sha256.clear();
    item.remote_size = -1;
    item.sent = 0;
    item.ts = now_ms();
    const std::string line = "{\"op\":\"enqueue\"," + event_path(rel_path) + ",\"size\":" +
                             std::to_string(size) + ",\"mtime\":" + std::to_string(mtime) +
                             ",\"recheck_id\":" + std::to_string(item.recheck_id) +
                             ",\"ts\":" + std::to_string(item.ts) + "}\n";
    if (append_event(line, err)) return true;
    if (is_new) items_.erase(rel_path);
    else item = previous;
    return false;
}

Queue::RemoteProbe Queue::probe_remote(const std::string& url, int64_t local_size,
                                       std::atomic<bool>* cancel) {
    RemoteProbe probe;
    const DavResult head = dav_->head(url);
    probe.status = head.status;
    probe.code = head.code;
    probe.retry_after = head.retry_after;
    probe.size = head.content_length;
    // HEAD never follows redirects (dav::request keeps the 3xx), so any 3xx
    // here means "HEAD cannot tell us the size": use PROPFIND Depth:0. This
    // covers OpenList's cross-host signed 302 for existing objects.
    const bool head_redirect = head.status == 301 || head.status == 302 ||
                               head.status == 303 || head.status == 307 || head.status == 308;
    const bool head_rejected = head.status == 403 || head.status == 405 || head.status == 501 ||
                               head_redirect;
    const bool head_no_length =
            head.status >= 200 && head.status < 300 && head.content_length <= 0;
    // A HEAD timeout/transport failure is not authoritative: right after a PUT
    // some servers stall HEAD (on-demand processing of the new object) while
    // PROPFIND answers immediately. Retrying the same HEAD would just burn
    // another io_timeout, so go straight to PROPFIND (t24 F1).
    const bool head_transport_failed = head.status == 0 && head.code != "Cancelled";
    if (head_transport_failed && is_tls_cert_error(head.code)) {
        // A certificate/trust failure would fail identically for PROPFIND.
        log_remote_check(data_dir_, "head", -1, head.code);
        return probe;
    }
    if (!head_rejected && !head_no_length && !head_transport_failed) {
        if (head.status == 404) {
            probe.absent = true;
            log_remote_check(data_dir_, "head", head.content_length, "absent");
        } else if (head.status >= 200 && head.status < 300 && head.content_length >= 0) {
            probe.size_known = true;
            log_remote_check(data_dir_, "head", head.content_length,
                             head.content_length == local_size ? "same" : "differs");
        } else if (head.status == 0) {
            log_remote_check(data_dir_, "head", -1,
                             head.code.empty() ? "transport" : head.code);
        } else {
            log_remote_check(data_dir_, "head", head.content_length,
                             head.code.empty() ? "http_" + std::to_string(head.status)
                                               : head.code);
        }
        return probe;
    }

    std::string head_result;
    if (head_rejected) {
        head_result = "http_" + std::to_string(head.status);
    } else if (head_transport_failed) {
        head_result = head.code.empty() ? "transport" : head.code;
    } else {
        head_result = "unavailable";
    }
    log_remote_check(data_dir_, "head", head.content_length, head_result);
    if (cancel && cancel->load()) {
        probe.status = 0;
        probe.code = "Cancelled";
        return probe;
    }
    const DavResult pf = dav_->propfind_size(url);
    probe.status = pf.status;
    probe.code = pf.code;
    probe.retry_after = pf.retry_after;
    probe.size = pf.content_length;
    probe.via_propfind = true;
    if (pf.status == 0) {
        log_remote_check(data_dir_, "propfind", -1,
                         pf.code.empty() ? "transport" : pf.code);
    } else if (pf.status == 207 && pf.content_length >= 0) {
        probe.size_known = true;
        log_remote_check(data_dir_, "propfind", pf.content_length,
                         pf.content_length == local_size ? "same" : "differs");
    } else if (pf.status == 404) {
        probe.absent = true;
        log_remote_check(data_dir_, "propfind", pf.content_length, "absent");
    } else {
        log_remote_check(data_dir_, "propfind", pf.content_length,
                         pf.code.empty() ? "http_" + std::to_string(pf.status) : pf.code);
    }
    return probe;
}

void Queue::process(Item* item, std::atomic<bool>* cancel, RunStats* stats,
                    std::atomic<int>* uploaded, std::atomic<int>* skipped,
                    std::atomic<int>* failed) {
    (void)stats;
    int64_t size = 0;
    int64_t mtime = 0;
    const std::string abs = local_abs(item->path);
    FileRevision revision;
    if (!stat_file(abs, &size, &mtime, &revision)) {
        terminal(item, "local_gone");
        ++*failed;
        return;
    }
    // P2.8 / downloaded-origin exclusion: a file landed by the download,
    // restore or slim lane is already on WebDAV. Never probe or PUT it again,
    // even when it was queued before the origin ledger existed.
    if (origin_downloaded(abs, size)) {
        {
            std::lock_guard<std::mutex> lock(mu_);
            item->session = false;
        }
        skip_item(item, "downloaded_origin");
        ++*skipped;
        return;
    }
    // P2.9: the system gallery keeps a downscaled preview for some cloud photos.
    // Uploading it would replace the real original on WebDAV with a low-res copy,
    // so it is skipped before any network work. The check reads gallery.db
    // through a read-only snapshot (0 writes) and fails open: a database that
    // cannot be read never blocks a normal upload.
    if (mi_guard_ != nullptr) {
        const int before = mi_guard_->misses();
        const char* mi_reason = mi_guard_->check(abs, size);
        const int misses = mi_guard_->misses();
        if (misses > before && (misses == 1 || misses % 512 == 0)) {
            engine_log(data_dir_.c_str(), "event=mi_preview_guard_miss reason=%s count=%d",
                       mi_guard_->last_error().empty() ? "no_row" : "lookup", misses);
        }
        if (mi_reason != nullptr && mi_reason[0] != '\0') {
            engine_log(data_dir_.c_str(), "event=upload_skip reason=%s size=%lld",
                       mi_reason, static_cast<long long>(size));
            skip_item(item, mi_reason);
            ++*skipped;
            return;
        }
    }
    if (size <= 0 || size != item->size || mtime != item->mtime) {
        // A P2.8 slim pass rewrites the file in place, so the queued
        // (size,mtime) no longer match. When the new bytes are the recorded
        // preview, skip instead of failing: the original is already uploaded.
        const char* slim_reason = slim_skip_reason(abs, size);
        if (slim_reason[0] != '\0' && std::strcmp(slim_reason, "slim_ledger") != 0) {
            skip_item(item, slim_reason);
            ++*skipped;
            return;
        }
        terminal(item, "local_changed");
        ++*failed;
        return;
    }
    // P2.8: never push the small preview back over the cloud original.
    {
        const char* slim_reason = slim_skip_reason(abs, size);
        if (slim_reason[0] != '\0') {
            skip_item(item, slim_reason);
            ++*skipped;
            return;
        }
    }

    bool mkcol_done = false;
    for (;;) {
        if (cancel_requested(cancel)) {
            return_to_pending(item, "cancelled");
            return;
        }
        if (safe_lock_present()) {
            return_to_pending(item, "safe_lock");
            return;
        }
        int attempt = 0;
        {
            std::lock_guard<std::mutex> lock(mu_);
            attempt = ++item->attempts;
            item->state = ItemState::Uploading;
            item->live = 0;  // a new attempt starts from zero bytes
            item->ts = now_ms();
            std::string write_err;
            append_event("{\"op\":\"attempt\"," + event_path(item->path) + ",\"n\":" +
                                 std::to_string(attempt) + ",\"ts\":" +
                                 std::to_string(item->ts) + "}\n",
                         &write_err);
        }
        const std::string url = remote_url(item->path);
        engine_debug_phase(data_dir_.c_str(), "upload", "probe_start");
        const RemoteProbe probe = probe_remote(url, item->size, cancel);
        if (cancel_requested(cancel)) {
            cancel_attempt(item, attempt);
            return;
        }
        if (probe.status == 0) {
            const std::string code = probe.code.empty() ? "transport" : probe.code;
            if (is_tls_cert_error(code)) {
                terminal(item, code);
                ++*failed;
                return;
            }
            if (!handle_failure(item, attempt, code, 0)) {
                ++*failed;
                return;
            }
            continue;
        }
        if (probe.size_known) {
            if (probe.size == 0 && probe.via_propfind && item->size > 0) {
                // HEAD alone may omit the length. Only a confirmed zero-length
                // DAV object can be repaired without replacing a nonempty original.
                log_remote_check(data_dir_, "propfind", 0, "empty_reupload");
            } else if (probe.size == item->size) {
                // HEAD only dedupes on 200 (unchanged); PROPFIND 207 is enough.
                if (!config_.overwrite && (probe.via_propfind || probe.status == 200)) {
                    if (item->sent > 0) {
                        // An earlier attempt of this item already uploaded the
                        // bytes: a matching size is our own upload, not a
                        // pre-existing remote object, so it counts as uploaded
                        // (t24 counting semantics).
                        std::string sha;
                        {
                            std::lock_guard<std::mutex> lock(mu_);
                            sha = item->sha256;
                        }
                        if (sha.empty()) meta_sha256_file(abs, &sha, nullptr);
                        engine_debug_phase(data_dir_.c_str(), "upload", "verify_start");
                        if (!dav_->verify_uploaded(url, item->size, sha, cancel)) {
                            if (!handle_failure(item, attempt, "integrity_fail", 0)) {
                                ++*failed;
                                return;
                            }
                            continue;
                        }
                        if (!unchanged(abs, size, mtime, revision)) {
                            terminal(item, "local_changed");
                            ++*failed;
                            return;
                        }
                        ok_item(item, sha);
                        capture_meta_snapshot(item->path, item->size, item->mtime, sha);
                        write_upload_sidecar(item->path, item->size, item->mtime, sha);
                        ++*uploaded;
                        return;
                    }
                    // An existing object of the same size can still contain different bytes.
                    std::string local_sha;
                    engine_debug_phase(data_dir_.c_str(), "upload", "verify_start");
                    if (!meta_sha256_file(abs, &local_sha, nullptr) ||
                        !dav_->verify_uploaded(url, item->size, local_sha, cancel)) {
                        if (cancel_requested(cancel)) {
                            cancel_attempt(item, attempt);
                            return;
                        }
                        if (!handle_failure(item, attempt, "integrity_fail", 0)) {
                            ++*failed;
                            return;
                        }
                        continue;
                    }
                    if (!unchanged(abs, size, mtime, revision)) {
                        terminal(item, "local_changed");
                        ++*failed;
                        return;
                    }
                    skip_item(item, "remote_same", local_sha);
                    ++*skipped;
                    return;
                }
            } else if (probe.via_propfind || !config_.overwrite) {
                // A size reported by PROPFIND is authoritative: never overwrite a
                // different remote object, even when overwrite=true.
                terminal(item, "remote_conflict");
                ++*failed;
                return;
            }
        } else if (probe.absent) {
            // 404 from HEAD or PROPFIND: the target does not exist; PUT below.
        } else if (probe.via_propfind) {
            // HEAD was rejected and PROPFIND could not report a size.
            if (!config_.overwrite) {
                terminal(item, "remote_conflict");
                ++*failed;
                return;
            }
        } else if (probe.status == 429) {
            int64_t delay = 0;
            if (!parse_retry_after(probe.retry_after, now_ms(), &delay)) delay = 0;
            if (!handle_failure(item, attempt, "http_429", delay)) {
                ++*failed;
                return;
            }
            if (cancel_requested(cancel)) {
                cancel_attempt(item, attempt);
                return;
            }
            continue;
        } else if (classify_status(probe.status) == StatusClass::Retryable) {
            if (!handle_failure(item, attempt, probe.code.empty()
                                                      ? "http_" + std::to_string(probe.status)
                                                      : probe.code,
                                0)) {
                ++*failed;
                return;
            }
            continue;
        } else {
            terminal(item, probe.code.empty() ? "http_" + std::to_string(probe.status)
                                              : probe.code);
            ++*failed;
            return;
        }

        DavResult put;
        std::unique_ptr<DavOps::PutHandle> handle;
        for (;;) {
            if (!acquire_put_slot(cancel)) {
                cancel_attempt(item, attempt);
                return;
            }
            dav::Url dbg_u; std::string dbg_e; dav::parse_url(url, &dbg_u, &dbg_e);
            if (!unchanged(abs, size, mtime, revision)) {
                release_put_slot();
                terminal(item, "local_changed");
                ++*failed;
                return;
            }
            engine_debug_phase(data_dir_.c_str(), "upload", "put_start");
            put = dav_->put_begin(url, abs, item->size, cancel, &handle);
            release_put_slot();
            {
                // Count every attempt, including ones that end in an error: the
                // bytes already left the device. The in-flight counter is folded
                // into sent here so bytes_done never counts a byte twice.
                std::lock_guard<std::mutex> lock(mu_);
                if (put.bytes_sent > 0) item->sent += put.bytes_sent;
                item->live = 0;
            }
            if (handle) break;  // body 100% sent; the response wait runs async
            if (cancel_requested(cancel) || (put.status == 0 && put.code == "Cancelled")) {
                cancel_attempt(item, attempt);
                return;
            }
            if ((put.status == 404 || put.status == 409) && !mkcol_done) {
                // RFC 4918 §9.7.1: a PUT whose parent collection is missing must
                // be answered 409 Conflict. nginx dav does exactly that, and a
                // 409 treated as terminal made every first upload into a brand
                // new album directory fail (t3 F1). A 404 is the other common
                // spelling of the same condition. Either way: create the parent
                // directories, then retry. This is not an upload attempt, so it
                // stays inside the same attempt counter.
                mkcol_done = true;
                if (ensure_parent_dirs(item->path)) continue;
                terminal(item, "mkcol_failed");
                ++*failed;
                return;
            }
            break;
        }
        if (handle) {
            // t2: the full body left the device and the PUT slot is already
            // released. Hand the response wait + post-write verify + journal +
            // meta snapshot to the background post pool so this worker can pick
            // the next file immediately.
            PostJob job;
            job.revision = revision;
            job.path = item->path;
            job.url = url;
            job.size = item->size;
            job.mtime = item->mtime;
            job.attempt = attempt;
            job.mkcol_done = mkcol_done;
            job.sha256 = put.sha256_hex;
            job.result = put;
            job.handle = std::move(handle);
            job.cancel = cancel;
            job.uploaded = uploaded;
            job.failed = failed;
            {
                std::lock_guard<std::mutex> lock(mu_);
                if (!put.sha256_hex.empty()) item->sha256 = put.sha256_hex;
                item->state = ItemState::PostProcessing;
                item->retry_at_ms = 0;
                item->reason.clear();
                item->ts = now_ms();
            }
            enqueue_post(std::move(job));
            return;
        }
        if (put.status == 404 || put.status == 409) {
            // The parents are known to exist now, so this is a real rejection.
            terminal(item, "http_" + std::to_string(put.status));
            ++*failed;
            return;
        }
        if (put.status == 507) {
            terminal(item, "http_507");
            ++*failed;
            return;
        }
        if (put.status == 429) {
            int64_t delay = 0;
            if (!parse_retry_after(put.retry_after, now_ms(), &delay)) delay = 0;
            if (!handle_failure(item, attempt, "http_429", delay)) {
                ++*failed;
                return;
            }
            if (cancel_requested(cancel)) {
                cancel_attempt(item, attempt);
                return;
            }
            continue;
        }
        if (put.status >= 200 && put.status < 300) {
            if (!put.sha256_hex.empty()) {
                // Keep the digest so a retry that finds the object already in
                // place can still finish with the real sha256.
                std::lock_guard<std::mutex> lock(mu_);
                item->sha256 = put.sha256_hex;
            }
            // Verify with PROPFIND Depth:0 only. HEAD is unreliable right after
            // a write (servers may stall it for tens of seconds while they
            // process the new object) and cannot report a size when it answers
            // with a cross-host 302 (t24 F1).
            const DavResult verify = dav_->propfind_size(url);
            if (verify.status == 0) {
                log_remote_check(data_dir_, "propfind", -1,
                                 verify.code.empty() ? "transport" : verify.code);
            } else if (verify.status == 207 && verify.content_length >= 0) {
                log_remote_check(data_dir_, "propfind", verify.content_length,
                                 verify.content_length == item->size ? "same" : "differs");
            } else {
                log_remote_check(data_dir_, "propfind", verify.content_length,
                                 verify.code.empty() ? "http_" + std::to_string(verify.status)
                                                     : verify.code);
            }
            if (cancel_requested(cancel)) {
                cancel_attempt(item, attempt);
                return;
            }
            if (verify.status == 207 && verify.content_length > 0 && verify.content_length == item->size) {
                engine_debug_phase(data_dir_.c_str(), "upload", "verify_start");
                if (!dav_->verify_uploaded(url, item->size, put.sha256_hex, cancel)) {
                    if (!handle_failure(item, attempt, "integrity_fail", 0)) {
                        ++*failed;
                        return;
                    }
                    continue;
                }
                if (!unchanged(abs, size, mtime, revision)) {
                    terminal(item, "local_changed");
                    ++*failed;
                    return;
                }
                ok_item(item, put.sha256_hex);
                capture_meta_snapshot(item->path, item->size, item->mtime, put.sha256_hex);
                write_upload_sidecar(item->path, item->size, item->mtime, put.sha256_hex);
                ++*uploaded;
                return;
            }
            if (verify.status == 0) {
                const std::string code = verify.code.empty() ? "transport" : verify.code;
                if (is_tls_cert_error(code)) {
                    terminal(item, code);
                    ++*failed;
                    return;
                }
                if (!handle_failure(item, attempt, code, 0)) {
                    ++*failed;
                    return;
                }
                continue;
            }
            if (verify.status == 404 || verify.status == 207) {
                // 404 right after a 2xx PUT means the object vanished; 207 with
                // a different (or unknown) length means a truncated/rewritten
                // upload. Both are retried, never silently accepted.
                if (!handle_failure(item, attempt, "integrity_fail", 0)) {
                    ++*failed;
                    return;
                }
                continue;
            }
            if (verify.status == 429) {
                int64_t delay = 0;
                if (!parse_retry_after(verify.retry_after, now_ms(), &delay)) delay = 0;
                if (!handle_failure(item, attempt, "http_429", delay)) {
                    ++*failed;
                    return;
                }
                continue;
            }
            if (classify_status(verify.status) == StatusClass::Retryable) {
                if (!handle_failure(item, attempt,
                                    verify.code.empty() ? "http_" + std::to_string(verify.status)
                                                        : verify.code,
                                    0)) {
                    ++*failed;
                    return;
                }
                continue;
            }
            terminal(item, verify.code.empty() ? "http_" + std::to_string(verify.status)
                                               : verify.code);
            ++*failed;
            return;
        }
        if (put.status == 0 || put.status == 408 || put.status == 425 || put.status >= 500) {
            const std::string code = put.code.empty() ? "transport" : put.code;
            if (is_tls_cert_error(code)) {
                terminal(item, code);
                ++*failed;
                return;
            }
            if (!handle_failure(item, attempt, code, 0)) {
                ++*failed;
                return;
            }
            continue;
        }
        terminal(item, put.code.empty() ? "http_" + std::to_string(put.status) : put.code);
        ++*failed;
        return;
    }
}

bool Queue::handle_failure(Item* item, int attempt, const std::string& code,
                           int64_t forced_delay_ms) {
    if (attempt >= kMaxAttempts) {
        terminal(item, code);
        return false;
    }
    int64_t delay = forced_delay_ms;
    if (delay <= 0) {
        delay = retry_jitter_ms(retry_backoff_ms(attempt), next_random() % 10000);
    }
    {
        std::lock_guard<std::mutex> lock(mu_);
        item->state = ItemState::Pending;
        item->retry_at_ms = now_ms() + delay;
        item->reason = code;
        item->ts = now_ms();
        std::string write_err;
        append_event("{\"op\":\"fail\"," + event_path(item->path) + ",\"n\":" +
                             std::to_string(attempt) + ",\"err\":\"" + journal_escape(code) +
                             "\",\"sent\":" + std::to_string(item->sent) + ",\"retry_at\":" +
                             std::to_string(item->retry_at_ms) + ",\"ts\":" +
                             std::to_string(item->ts) + "}\n",
                     &write_err);
    }
    sleeper_->sleep_ms(delay);
    return true;
}

const char* Queue::slim_skip_reason(const std::string& abs_path, int64_t local_size) {
    std::lock_guard<std::mutex> lock(slim_mu_);
    const std::string ledger_path = data_dir_ + "/" + slim::kSlimLedgerName;
    int64_t size_now = -1;
    int64_t mtime_now = -1;
    struct stat ledger_st {};
    if (::stat(ledger_path.c_str(), &ledger_st) == 0 && S_ISREG(ledger_st.st_mode)) {
        size_now = static_cast<int64_t>(ledger_st.st_size);
        mtime_now = static_cast<int64_t>(ledger_st.st_mtime);
    }
    if (size_now != slim_ledger_size_ || mtime_now != slim_ledger_mtime_) {
        std::string err;
        slim_ledger_ok_ = slim_index_.load(data_dir_, &err);
        slim_ledger_size_ = size_now;
        slim_ledger_mtime_ = mtime_now;
        if (!slim_ledger_ok_) {
            engine_log(data_dir_.c_str(), "slim_ledger unavailable reason=%s", err.c_str());
        }
    }
    if (!slim_ledger_ok_) return "slim_ledger";
    const slim::UploadDecision decision = slim::upload_decision(slim_index_, abs_path, local_size, "");
    if (decision == slim::UploadDecision::Allow) return "";
    return slim::upload_reason(decision);
}

void Queue::return_to_pending(Item* item, const char* reason) {
    std::lock_guard<std::mutex> lock(mu_);
    item->state = ItemState::Pending;
    item->retry_at_ms = 0;
    item->reason = reason;
    item->ts = now_ms();
}

void Queue::cancel_attempt(Item* item, int attempt) {
    {
        std::lock_guard<std::mutex> lock(mu_);
        item->attempts = attempt - 1;
        item->state = ItemState::Pending;
        item->retry_at_ms = now_ms();
        item->reason = "cancelled";
        item->ts = now_ms();
        std::string write_err;
        append_event("{\"op\":\"fail\"," + event_path(item->path) + ",\"n\":" +
                             std::to_string(attempt - 1) + ",\"err\":\"cancelled\",\"sent\":" +
                             std::to_string(item->sent) + ",\"retry_at\":" +
                             std::to_string(item->retry_at_ms) + ",\"ts\":" +
                             std::to_string(item->ts) + "}\n",
                     &write_err);
    }
}

void Queue::skip_item(Item* item, const char* reason, const std::string& sha) {
    std::lock_guard<std::mutex> lock(mu_);
    item->state = ItemState::Skip;
    item->sha256 = sha;
    item->reason = reason;
    item->retry_at_ms = 0;
    item->ts = now_ms();
    std::string write_err;
    append_event("{\"op\":\"skip\"," + event_path(item->path) +
                         ",\"sha256\":\"" + journal_escape(sha) + "\",\"reason\":\"" +
                         journal_escape(reason) + "\",\"sent\":" +
                         std::to_string(item->sent) + ",\"ts\":" + std::to_string(item->ts) + "}\n",
                 &write_err);
    append_event("{\"op\":\"done\"," + event_path(item->path) + ",\"ts\":" +
                         std::to_string(item->ts) + "}\n",
                 &write_err);
}

void Queue::ok_item(Item* item, const std::string& sha256) {
    engine_debug_phase(data_dir_.c_str(), "upload", "verify_done");
    std::lock_guard<std::mutex> lock(mu_);
    item->state = ItemState::Ok;
    item->sha256 = sha256;
    item->remote_size = item->size;
    item->retry_at_ms = 0;
    item->ts = now_ms();
    std::string write_err;
    append_event("{\"op\":\"ok\"," + event_path(item->path) + ",\"n\":" +
                         std::to_string(item->attempts) + ",\"sha256\":\"" +
                         journal_escape(sha256) + "\",\"remote_size\":" +
                         std::to_string(item->size) + ",\"sent\":" +
                         std::to_string(item->sent) + ",\"ts\":" + std::to_string(item->ts) +
                         "}\n",
                 &write_err);
    append_event("{\"op\":\"done\"," + event_path(item->path) + ",\"ts\":" +
                         std::to_string(item->ts) + "}\n",
                 &write_err);
}

bool Queue::meta_config_ready() {
    if (meta_ready_) return true;
    if (!meta_options_.enabled) return false;
    std::string err;
    if (!meta_ledger_.open(meta_options_.ledger_path, &err)) {
        engine_log(data_dir_.c_str(), "meta_snapshot_off reason=ledger_%s",
                   err.empty() ? "open" : err.c_str());
        meta_options_.enabled = false;
        return false;
    }
    meta_ready_ = true;
    return true;
}

std::string Queue::meta_url(const std::string& rel_path) const {
    std::string base = config_.base_url;
    while (!base.empty() && base.back() == '/') base.pop_back();
    std::string root = config_.remote_root;
    if (root.empty() || root.front() != '/') root = "/" + root;
    while (root.size() > 1 && root.back() == '/') root.pop_back();
    return base + root + "/.mgs-meta/" + dav::encode_path(rel_path) + ".mgs-meta.json";
}

void Queue::write_upload_sidecar(const std::string& rel_path, int64_t size, int64_t mtime,
                                 const std::string& sha256) {
    engine_debug_phase(data_dir_.c_str(), "upload", "sidecar_check");
    using namespace mgs::meta_v2;
    if (!config_.meta_enabled) {
        engine_log(data_dir_.c_str(), "event=meta_write_skipped rel_hash=%s reason=meta_disabled",
                   path_hash(rel_path).c_str());
        return;
    }
    auto fail_soft = [&](const char* reason) {
        stats().write_failed.fetch_add(1);
        State st;
        load_state(data_dir_, &st);
        state_add_pending(&st, rel_path, sha256, size, now_ms());
        save_state(data_dir_, st);
        engine_log(data_dir_.c_str(), "event=meta_write_failed rel_hash=%s size=%lld reason=%s",
                   path_hash(rel_path).c_str(), static_cast<long long>(size), reason);
    };
    if (!valid_rel(rel_path) || rel_path.find(".mgs-meta") != std::string::npos) {
        fail_soft("bad_rel");
        return;
    }
    std::string kind, format;
    if (!kind_for_rel(rel_path, &kind, &format)) {
        engine_log(data_dir_.c_str(), "event=meta_write_skipped rel_hash=%s reason=unknown_kind",
                   path_hash(rel_path).c_str());
        return;
    }
    if (sha256.size() != 64) {
        engine_log(data_dir_.c_str(), "event=meta_write_skipped rel_hash=%s reason=bytes_not_verified",
                   path_hash(rel_path).c_str());
        return;
    }
    const std::string abs = local_abs(rel_path);
    MetaSnapshot snap;
    bool have_snap = false;
    {
        std::lock_guard<std::mutex> lock(meta_mu_);
        if (meta_ledger_.is_open()) have_snap = meta_ledger_.lookup(abs, rel_path, &snap);
    }
    // Never bind the sidecar to bytes that are not the current local original
    // (a preview/slim rewrite or a stale job would silently corrupt metadata).
    {
        std::string actual;
        std::string why_sha;
        if (!meta_sha256_file(abs, &actual, &why_sha) || actual != sha256) {
            engine_log(data_dir_.c_str(), "event=meta_write_skipped rel_hash=%s reason=bytes_not_verified",
                       path_hash(rel_path).c_str());
            return;
        }
    }
    const std::string url = meta_url(rel_path);
    std::atomic<bool>* cancel = nullptr;
    // §7.1 / §5.3 / §8.4: read the existing sidecar body first (never compare
    // only its byte length against the new body). An existing v2 bound to this
    // upload's length+sha256 is idempotent (0 PUT) and keeps its remote bytes
    // and fields (gallery/taken/embedded); an existing v1 bound to the same
    // bytes is upgraded with the v1 time baseline; a valid sidecar bound to
    // other bytes is a conflict and is never overwritten. Read/parse failures
    // keep the pending entry for retry instead of guessing the sidecar absent.
    MetaV2 baseline_meta;
    bool have_baseline = false;
    bool upgrading_v1 = false;
    {
        const DavResult probe = dav_->propfind_size(url);
        bool missing = false;
        if (probe.status == 404 || probe.status == 410) {
            missing = true;
        } else if (probe.status == 207 && probe.content_length > static_cast<int64_t>(kMaxMetaBytes)) {
            stats().invalid.fetch_add(1);
            engine_log(data_dir_.c_str(), "event=meta_invalid rel_hash=%s reason=invalid_too_large",
                       path_hash(rel_path).c_str());
            fail_soft("invalid_too_large");
            return;
        } else if (probe.status != 207) {
            const std::string reason = probe.status == 0
                                           ? (probe.code.empty() ? std::string("timeout") : probe.code)
                                           : (probe.code.empty() ? "http_" + std::to_string(probe.status)
                                                                 : probe.code);
            stats().read_failed.fetch_add(1);
            engine_log(data_dir_.c_str(), "event=meta_read_failed rel_hash=%s reason=%s",
                       path_hash(rel_path).c_str(), reason.c_str());
            fail_soft(reason.c_str());
            return;
        }
        if (!missing) {
            std::string old_body;
            const DavResult got = dav_->get_small(url, kMaxMetaBytes, &old_body);
            if (got.status == 404 || got.status == 410) {
                missing = true;
            } else if (got.status != 200 || !got.code.empty()) {
                const std::string reason = got.code.empty() ? "http_" + std::to_string(got.status) : got.code;
                stats().read_failed.fetch_add(1);
                engine_log(data_dir_.c_str(), "event=meta_read_failed rel_hash=%s reason=%s",
                           path_hash(rel_path).c_str(), reason.c_str());
                fail_soft(reason.c_str());
                return;
            } else if (old_body.size() > kMaxMetaBytes) {
                stats().invalid.fetch_add(1);
                engine_log(data_dir_.c_str(), "event=meta_invalid rel_hash=%s reason=invalid_too_large",
                           path_hash(rel_path).c_str());
                fail_soft("invalid_too_large");
                return;
            } else {
                const ReadResult rr = parse_sidecar_body(old_body);
                if (!rr.ok) {
                    const std::string reason = rr.reason.empty() ? std::string("bad_json") : rr.reason;
                    bool unknown_schema = false;
                    if (reason == "bad_schema") {
                        json::Value root;
                        char err[128];
                        if (json::parse(old_body.c_str(), old_body.size(), &root, err, sizeof(err))) {
                            const json::Value* sv = root.find("schema");
                            unknown_schema = sv && sv->type == json::Value::Type::String &&
                                             sv->str != "mgs-meta/1" && sv->str != "mgs-meta/2";
                        }
                    }
                    stats().invalid.fetch_add(1);
                    engine_log(data_dir_.c_str(), "event=%s rel_hash=%s reason=%s",
                               unknown_schema ? "meta_unknown_schema" : "meta_invalid",
                               path_hash(rel_path).c_str(), reason.c_str());
                    // Never silently replace a sidecar we cannot parse or do not understand.
                    fail_soft(unknown_schema ? "bad_schema" : reason.c_str());
                    return;
                }
                const bool has_sha = rr.meta.has_sha && rr.meta.sha256.size() == 64;
                const bool same_sha = has_sha && rr.meta.sha256 == sha256;
                if (rr.meta.schema == 2) {
                    if (rr.meta.length == size && same_sha) {
                        State st;
                        load_state(data_dir_, &st);
                        state_remove_pending(&st, rel_path, sha256);
                        save_state(data_dir_, st);
                        engine_log(data_dir_.c_str(),
                                   "event=meta_write_skipped rel_hash=%s reason=existing_v2",
                                   path_hash(rel_path).c_str());
                        return;
                    }
                    // A valid v2 bound to other bytes belongs to other data: no PUT.
                    engine_log(data_dir_.c_str(), "event=meta_conflict rel_hash=%s sidecar=v2 reason=%s",
                               path_hash(rel_path).c_str(),
                               rr.meta.length != size ? "mismatch_length" : "mismatch_sha256");
                    return;
                }
                // v1: upgrade only when its length+sha256 (sha optional) bind to
                // the bytes just uploaded. A v1 whose sha is explicitly different
                // must not graft its old time onto this file.
                if (rr.meta.length != size || (has_sha && !same_sha)) {
                    engine_log(data_dir_.c_str(), "event=meta_conflict rel_hash=%s sidecar=v1 reason=%s",
                               path_hash(rel_path).c_str(),
                               rr.meta.length != size ? "mismatch_length" : "mismatch_sha256");
                    return;
                }
                baseline_meta = rr.meta;
                have_baseline = true;
                upgrading_v1 = true;
            }
        }
    }
    MetaV2 meta;
    std::string why;
    int64_t mtime_ms = mtime > 0 ? (mtime > 100000000000LL ? mtime : mtime * 1000LL) : 0;
    if (mtime_ms <= 0) {
        struct stat stt;
        if (::stat(abs.c_str(), &stt) == 0) mtime_ms = static_cast<int64_t>(stt.st_mtime) * 1000LL;
    }
    if (!build_for_local(abs, rel_path, size, sha256, mtime_ms, have_snap ? &snap : nullptr,
                         have_baseline ? &baseline_meta : nullptr, &meta, &why)) {
        fail_soft(why.c_str());
        return;
    }
    std::string body;
    if (!encode(meta, &body, &why)) {
        fail_soft(why.c_str());
        return;
    }
    const int64_t delays[3] = {1000, 5000, 15000};
    for (int attempt = 0; attempt < 3; ++attempt) {
        if (cancel && cancel->load()) break;
        const DavResult put = dav_->put_small(url, body);
        bool ok = put.status >= 200 && put.status < 300 && put.code.empty();
        if (ok) {
            const DavResult verify = dav_->propfind_size(url);
            ok = verify.status == 207 && verify.content_length == static_cast<int64_t>(body.size());
            if (ok) {
                std::string stored;
                const auto checked = dav_->get_small(url, kMaxMetaBytes, &stored);
                if (checked.status != 200 || !checked.code.empty() || stored != body) {
                    fail_soft("verify_content");
                    return;
                }
            }
        }
        if (ok) {
            State st;
            load_state(data_dir_, &st);
            state_remove_pending(&st, rel_path, sha256);
            save_state(data_dir_, st);
            if (upgrading_v1) {
                stats().v1_upgraded.fetch_add(1);
                engine_log(data_dir_.c_str(),
                           "event=meta_v1_upgraded rel_hash=%s size=%lld bytes=%zu source=upload "
                           "previous=mgs-meta/1",
                           path_hash(rel_path).c_str(), static_cast<long long>(size), body.size());
            } else {
                stats().v2_written.fetch_add(1);
                engine_log(data_dir_.c_str(),
                           "event=meta_v2_written rel_hash=%s size=%lld bytes=%zu source=upload",
                           path_hash(rel_path).c_str(), static_cast<long long>(size), body.size());
            }
            return;
        }
        if (attempt < 2 && sleeper_) sleeper_->sleep_ms(delays[attempt]);
    }
    fail_soft("write_failed");
}

void Queue::capture_meta_snapshot(const std::string& rel_path, int64_t size, int64_t mtime,
                                  const std::string& sha256) {
    std::lock_guard<std::mutex> lock(meta_mu_);
    if (!meta_config_ready()) return;
    MetaCaptureRequest request;
    request.abs_path = local_abs(rel_path);
    request.rel_path = rel_path;
    request.size = size;
    request.mtime = mtime;
    request.sha256 = sha256;
    request.ts = now_ms() / 1000;
    MetaSnapshot snapshot;
    std::string reason;
    const MetaSqliteApi* api = meta_sqlite_default(nullptr);
    if (!meta_snapshot_capture(api, meta_options_, request, &meta_ledger_, &snapshot, &reason)) {
        engine_log(data_dir_.c_str(), "meta_snapshot_fail path=%s reason=%s", rel_path.c_str(),
                   reason.c_str());
        return;
    }
    if (snapshot.db_state != "ok") {
        engine_log(data_dir_.c_str(), "meta_snapshot_miss path=%s detail=%s", rel_path.c_str(),
                   snapshot.db_state.c_str());
        return;
    }
    engine_log(data_dir_.c_str(), "meta_snapshot path=%s media=%s album=%s source=%s sha=%d",
               rel_path.c_str(), snapshot.media_id.empty() ? "-" : snapshot.media_id.c_str(),
               snapshot.album_id.empty() ? "-" : snapshot.album_id.c_str(),
               snapshot.source.c_str(), snapshot.orig_sha256.empty() ? 0 : 1);
}

void Queue::terminal(Item* item, const std::string& code) {
    std::lock_guard<std::mutex> lock(mu_);
    item->state = ItemState::Fail;
    item->reason = code;
    item->retry_at_ms = 0;
    item->ts = now_ms();
    std::string write_err;
    append_event("{\"op\":\"fail\"," + event_path(item->path) + ",\"n\":" +
                         std::to_string(item->attempts) + ",\"err\":\"" +
                         journal_escape(code) + "\",\"sent\":" +
                         std::to_string(item->sent) + ",\"retry_at\":0,\"ts\":" +
                         std::to_string(item->ts) + "}\n",
                 &write_err);
    append_event("{\"op\":\"done\"," + event_path(item->path) + ",\"ts\":" +
                         std::to_string(item->ts) + "}\n",
                 &write_err);
}

bool Queue::ensure_parent_dirs(const std::string& rel_path) {
    const size_t slash = rel_path.rfind('/');
    if (slash == std::string::npos) return true;  // file at the root: root already exists
    const std::string dir = rel_path.substr(0, slash);
    std::string prefix;
    size_t start = 0;
    while (start <= dir.size()) {
        const size_t next = dir.find('/', start);
        const std::string part = dir.substr(start, next == std::string::npos
                                                      ? std::string::npos
                                                      : next - start);
        if (!prefix.empty()) prefix += "/";
        prefix += part;
        const DavResult result = dav_->mkcol(remote_url(prefix));
        const bool accepted = result.status == 200 || result.status == 201 ||
                              result.status == 405 || result.status == 301;
        if (!accepted) return false;
        if (next == std::string::npos) break;
        start = next + 1;
    }
    return true;
}

void Queue::enqueue_post(PostJob job) {
    post_outstanding_.fetch_add(1);
    {
        std::lock_guard<std::mutex> lock(post_mu_);
        post_jobs_.push_back(std::move(job));
    }
    post_cv_.notify_one();
}

bool Queue::post_late_landing(Item* item, PostJob* job) {
    (void)item;
    // The whole body was already sent: a timeout / 423 / 5xx on the response
    // does not prove the server did not commit it. HEAD (PROPFIND fallback)
    // confirms the size; a match means our upload landed and must not be re-sent.
    const RemoteProbe probe = probe_remote(job->url, job->size, job->cancel);
    return probe.size_known && probe.size > 0 && probe.size == job->size;
}

void Queue::post_fail(Item* item, PostJob* job, const std::string& code,
                      int64_t forced_delay_ms) {
    if (job->cancel && job->cancel->load()) {
        cancel_attempt(item, job->attempt);
        return;
    }
    if (job->attempt >= kMaxAttempts || is_tls_cert_error(code)) {
        terminal(item, code);
        ++*job->failed;
        return;
    }
    int64_t delay = forced_delay_ms;
    if (delay <= 0) {
        delay = retry_jitter_ms(retry_backoff_ms(job->attempt), next_random() % 10000);
    }
    {
        std::lock_guard<std::mutex> lock(mu_);
        item->state = ItemState::Pending;
        item->retry_at_ms = now_ms() + delay;
        item->reason = code;
        item->ts = now_ms();
        std::string write_err;
        append_event("{\"op\":\"fail\"," + event_path(item->path) + ",\"n\":" +
                             std::to_string(job->attempt) + ",\"err\":\"" +
                             journal_escape(code) + "\",\"sent\":" +
                             std::to_string(item->sent) + ",\"retry_at\":" +
                             std::to_string(item->retry_at_ms) + ",\"ts\":" +
                             std::to_string(item->ts) + "}\n",
                     &write_err);
    }
    // No sleep here: this runs on a post-pool thread. The scheduler re-picks
    // the pending item once retry_at is reached.
}


void Queue::run_post(PostJob* job) {
    engine_debug_phase(data_dir_.c_str(), "upload", "put_response_wait");
    DavResult fin = job->result;
    if (job->handle) fin = dav_->put_finish(std::move(job->handle), job->cancel);
    Item* item = nullptr;
    {
        std::lock_guard<std::mutex> lock(mu_);
        auto it = items_.find(job->path);
        if (it == items_.end()) return;
        item = &it->second;
        if (!fin.sha256_hex.empty()) item->sha256 = fin.sha256_hex;
    }
    const bool cancelled = job->cancel && job->cancel->load();
    std::string sha;
    {
        std::lock_guard<std::mutex> lock(mu_);
        sha = item->sha256;
    }
    auto finish_ok = [&]() {
        engine_debug_phase(data_dir_.c_str(), "upload", "verify_start");
        if (!dav_->verify_uploaded(job->url, job->size, sha, job->cancel)) {
            post_fail(item, job, "integrity_fail");
            return;
        }
        if (!unchanged(local_abs(job->path), job->size, job->mtime, job->revision)) {
            terminal(item, "local_changed");
            ++*job->failed;
            return;
        }
        ok_item(item, sha);
        capture_meta_snapshot(item->path, job->size, job->mtime, sha);
        write_upload_sidecar(item->path, job->size, job->mtime, sha);
        ++*job->uploaded;
    };
    if (fin.status >= 200 && fin.status < 300) {
        // Verify with PROPFIND Depth:0 only (same rule as the inline path:
        // HEAD is unreliable right after a write and PROPFIND is authoritative).
        const DavResult verify = dav_->propfind_size(job->url);
        if (verify.status == 0) {
            log_remote_check(data_dir_, "propfind", -1,
                             verify.code.empty() ? "transport" : verify.code);
        } else if (verify.status == 207 && verify.content_length >= 0) {
            log_remote_check(data_dir_, "propfind", verify.content_length,
                             verify.content_length == job->size ? "same" : "differs");
        } else {
            log_remote_check(data_dir_, "propfind", verify.content_length,
                             verify.code.empty() ? "http_" + std::to_string(verify.status)
                                                 : verify.code);
        }
        if (verify.status == 207 && verify.content_length > 0 && verify.content_length == job->size) {
            finish_ok();
            return;
        }
        if (verify.status == 207 || verify.status == 404) {
            // A differing length, or an object that vanished right after the
            // 2xx, is never accepted: retry rather than silently keeping it.
            post_fail(item, job, "integrity_fail");
            return;
        }
        if (!cancelled && post_late_landing(item, job)) {
            finish_ok();
            return;
        }
        if (verify.status == 0) {
            const std::string code = verify.code.empty() ? "transport" : verify.code;
            if (is_tls_cert_error(code)) {
                terminal(item, code);
                ++*job->failed;
                return;
            }
            post_fail(item, job, code);
            return;
        }
        if (verify.status == 429) {
            int64_t delay = 0;
            if (!parse_retry_after(verify.retry_after, now_ms(), &delay)) delay = 0;
            post_fail(item, job, "http_429", delay);
            return;
        }
        const std::string code =
                verify.code.empty() ? "http_" + std::to_string(verify.status) : verify.code;
        if (classify_status(verify.status) == StatusClass::Retryable) {
            post_fail(item, job, code);
            return;
        }
        terminal(item, code);
        ++*job->failed;
        return;
    }
    // Non-2xx / transport failure after the full body was sent.
    const std::string code =
            fin.code.empty()
                    ? (fin.status == 0 ? std::string("transport")
                                       : "http_" + std::to_string(fin.status))
                    : fin.code;
    // t2's async PUT waits for the response on this post pool, so a missing
    // parent collection (409/404 from nginx dav after the body was sent) has
    // to create the parents here too; the inline branch in process() only
    // covers failures before the body finished. Keep it inside the same
    // attempt counter and re-pick almost immediately.
    if ((fin.status == 404 || fin.status == 409) && !job->mkcol_done) {
        job->mkcol_done = true;
        if (!ensure_parent_dirs(job->path)) {
            terminal(item, "mkcol_failed");
            ++*job->failed;
            return;
        }
        std::lock_guard<std::mutex> lock(mu_);
        if (item->attempts > 0) --item->attempts;
        item->state = ItemState::Pending;
        item->retry_at_ms = now_ms() + 100;
        item->reason = code;
        item->ts = now_ms();
        return;
    }
    const bool retryableish = fin.status == 0 || fin.status == 408 || fin.status == 423 ||
                              fin.status == 425 || fin.status == 429 || fin.status >= 500;
    if (cancelled) {
        cancel_attempt(item, job->attempt);
        return;
    }
    if (retryableish) {
        if (post_late_landing(item, job)) {
            finish_ok();
            return;
        }
    }
    if (is_tls_cert_error(code)) {
        terminal(item, code);
        ++*job->failed;
        return;
    }
    if (fin.status == 429) {
        int64_t delay = 0;
        if (!parse_retry_after(fin.retry_after, now_ms(), &delay)) delay = 0;
        post_fail(item, job, "http_429", delay);
        return;
    }
    if (fin.status != 0 && classify_status(fin.status) == StatusClass::Terminal &&
        fin.status != 404 && fin.status != 409) {
        terminal(item, code);
        ++*job->failed;
        return;
    }
    post_fail(item, job, code);
}

Queue::RunStats Queue::run(std::atomic<bool>* cancel, int64_t prior_batch_bytes) {
    RunStats stats;
    std::atomic<int> uploaded{0};
    std::atomic<int> skipped{0};
    std::atomic<int> failed{0};

    std::vector<Item*> order;
    {
        std::lock_guard<std::mutex> lock(mu_);
        for (auto& kv : items_) {
            // A retry handed back by the post pool is still owned by this run:
            // it keeps its (already counted) budget slot and is re-picked below
            // once retry_at is reached. A fresh pending item is counted once.
            if (config_.scanned_only && !kv.second.session) continue;
            kv.second.budget_counted = false;
            if (kv.second.state == ItemState::Pending ||
                kv.second.state == ItemState::PostProcessing || kv.second.in_flight) {
                order.push_back(&kv.second);
            }
        }
    }
    std::sort(order.begin(), order.end(), [](const Item* a, const Item* b) {
        if (a->mtime != b->mtime) return a->mtime < b->mtime;
        return a->path < b->path;
    });

    std::mutex work_mu;
    std::condition_variable work_cv;
    std::deque<Item*> work;
    bool stop = false;
    int in_flight = 0;

    // Concurrent PUT workers follow upload.concurrency (clamped 1..8; Settings
    // default 3) and match the UI slider range.
    const int pool = std::max(1, std::min(config_.concurrency, 8));
    // t2: background post-processing pool (bounded 2..4 threads). It waits for
    // the PUT response, verifies, journals and captures the meta snapshot while
    // the upload worker is already free for the next file.
    const int post_pool = std::max(2, std::min(8, config_.concurrency));
    post_stop_ = false;
    post_outstanding_.store(0);
    post_threads_.clear();
    post_threads_.reserve(static_cast<size_t>(post_pool));
    for (int i = 0; i < post_pool; ++i) {
        post_threads_.emplace_back([this] {
            for (;;) {
                PostJob job;
                {
                    std::unique_lock<std::mutex> lock(post_mu_);
                    post_cv_.wait(lock, [this] { return post_stop_ || !post_jobs_.empty(); });
                    if (post_jobs_.empty()) {
                        if (post_stop_) return;
                        continue;
                    }
                    job = std::move(post_jobs_.front());
                    post_jobs_.pop_front();
                }
                run_post(&job);
                post_outstanding_.fetch_sub(1);
            }
        });
    }

    std::vector<std::thread> workers;
    workers.reserve(static_cast<size_t>(pool));
    for (int i = 0; i < pool; ++i) {
        workers.emplace_back([&] {
            for (;;) {
                Item* item = nullptr;
                {
                    std::unique_lock<std::mutex> lock(work_mu);
                    work_cv.wait(lock, [&] { return stop || !work.empty(); });
                    if (work.empty()) {
                        if (stop) return;
                        continue;
                    }
                    item = work.front();
                    work.pop_front();
                }
                process(item, cancel, &stats, &uploaded, &skipped, &failed);
                {
                    std::lock_guard<std::mutex> lock(mu_);
                    item->in_flight = false;
                }
                {
                    std::lock_guard<std::mutex> lock(work_mu);
                    --in_flight;
                }
                work_cv.notify_all();
            }
        });
    }

    int files_started = 0;
    const int64_t byte_limit = std::max<int64_t>(0, config_.max_bytes_per_run);
    const int64_t allowance = byte_limit - std::clamp<int64_t>(prior_batch_bytes, 0, byte_limit);
    for (;;) {
        if (cancel_requested(cancel)) {
            stats.cancelled = true;
            break;
        }
        if (safe_lock_present()) {
            stats.safe_lock = true;
            break;
        }
        if (config_.wifi_only && wifi_ && !wifi_->wifi_up()) {
            stats.wifi_blocked = true;
            sleeper_->sleep_ms(kWifiRetryMs);
            continue;
        }
        Item* pick = nullptr;
        int64_t wait_until = 0;
        {
            std::lock_guard<std::mutex> lock(mu_);
            const int64_t now = now_ms();
            for (Item* item : order) {
                if (item->state != ItemState::Pending || item->in_flight) continue;
                if (item->retry_at_ms > now) {
                    if (wait_until == 0 || item->retry_at_ms < wait_until) {
                        wait_until = item->retry_at_ms;
                    }
                    continue;
                }
                pick = item;
                break;
            }
        }
        if (!pick) {
            if (wait_until > 0) {
                const int64_t delta = wait_until - now_ms();
                if (delta > 0) {
                    sleeper_->sleep_ms(std::min<int64_t>(delta, kWifiRetryMs));
                    continue;
                }
            }
            // Stay alive while a worker is still finishing or a post job is
            // running: either may hand an item back as pending (retry) or mark
            // it done. Real-time poll (not sleeper_) so virtual clocks/tests
            // do not observe polling as a backoff sleep.
            bool busy = false;
            {
                std::lock_guard<std::mutex> lock(work_mu);
                busy = in_flight > 0;
            }
            if (busy || post_outstanding_.load() > 0) {
                std::this_thread::sleep_for(std::chrono::milliseconds(2));
                continue;
            }
            break;
        }
        bool counted = false;
        {
            std::lock_guard<std::mutex> lock(mu_);
            counted = pick->budget_counted;
        }
        if (!counted) {
            // Check bytes first so an exact file/byte boundary never schedules
            // an empty follow-up batch. Subtraction avoids signed overflow.
            if (byte_limit > 0 && pick->size > allowance - stats.bytes_charged) {
                stats.budget_hit = true;
                stats.byte_budget_hit = true;
                break;
            }
            if (config_.max_files_per_run > 0 && files_started >= config_.max_files_per_run) {
                stats.budget_hit = true;
                break;
            }
        }
        {
            std::lock_guard<std::mutex> lock(mu_);
            pick->in_flight = true;
            if (!counted) {
                pick->budget_counted = true;
                ++files_started;
                if (byte_limit > 0) stats.bytes_charged += pick->size;
                ++stats.attempted;
            }
        }
        {
            std::lock_guard<std::mutex> lock(work_mu);
            work.push_back(pick);
            ++in_flight;
        }
        work_cv.notify_one();
    }
    {
        std::lock_guard<std::mutex> lock(work_mu);
        stop = true;
    }
    work_cv.notify_all();
    for (auto& worker : workers) worker.join();
    // Drain the post pool: every queued response wait / verify / journal /
    // meta snapshot must finish before run() returns (and before the caller
    // clears the status queue). Jobs already queued keep running to completion.
    {
        std::lock_guard<std::mutex> lock(post_mu_);
        post_stop_ = true;
    }
    post_cv_.notify_all();
    for (auto& thread : post_threads_) thread.join();
    post_threads_.clear();
    post_outstanding_.store(0);
    if (cancel_requested(cancel)) stats.cancelled = true;
    if (safe_lock_present()) stats.safe_lock = true;
    stats.uploaded = uploaded.load();
    stats.skipped = skipped.load();
    stats.failed = failed.load();
    return stats;
}

}  // namespace mgs
