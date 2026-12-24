// P1b: native download queue. See download_queue.h for the contract.
//
// The queue is a state machine over the remote tree. Everything that touches
// the network or the filesystem goes through an injected interface, so the host
// tests drive every failure branch without a device, a socket or a real clock.

#include "download_queue.h"

#include "exif_writer.h"
#include "sidecar_v2.h"
#include "guard.h"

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
#include "origin_ledger.h"
#include "preview_cloud.h"
#include "queue.h"

namespace mgs {

namespace {

// A queue entry is ~330 bytes of JSON; 13k entries (a large album library that
// was fully mirrored and then got a batch of pending downloads) is already
// > 4 MiB. Keep the anti-corruption guard, but leave headroom for real
// libraries (this cap silently disabled auto-download with "state too large").
constexpr size_t kMaxStateBytes = 32 * 1024 * 1024;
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

bool is_sha256_hex(const std::string& text) {
    if (text.size() != 64) return false;
    for (char c : text) {
        const bool digit = c >= '0' && c <= '9';
        const bool lower = c >= 'a' && c <= 'f';
        const bool upper = c >= 'A' && c <= 'F';
        if (!digit && !lower && !upper) return false;
    }
    return true;
}

bool ends_with_ci(const std::string& text, const char* suffix) {
    const std::string lower = lower_copy(text);
    const std::string tail = lower_copy(suffix);
    return lower.size() >= tail.size() && lower.compare(lower.size() - tail.size(), tail.size(), tail) == 0;
}

// Same gallery-media allowlist as OS1/OS3 DownloadQueue.isGalleryMedia: a
// download enumeration must never pull .nomedia, .DS_Store, probe .bin files
// or other non-media objects from the remote tree into the photo library.
bool dl_is_gallery_media_name(const std::string& name) {
    const size_t slash = name.find_last_of('/');
    const std::string base = slash == std::string::npos ? name : name.substr(slash + 1);
    const size_t dot = base.rfind('.');
    if (dot == std::string::npos || dot + 1 >= base.size()) return false;
    const std::string ext = lower_copy(base.substr(dot + 1));
    static const char* const kExts[] = {
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif", "dng",
            "mp4", "m4v", "mov", "3gp", "3gpp", "mkv", "webm", "avi", "mpeg", "mpg",
    };
    for (const char* allowed : kExts) {
        if (ext == allowed) return true;
    }
    return false;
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
        case DlState::PostProcessing: return "post_processing";
        case DlState::MetaPending: return "meta_pending";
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
    if (name == "meta_pending") return DlState::MetaPending;
    // post_processing is runtime-only: replaying a snapshot/journal that still
    // says post_processing restarts the item as pending.
    return DlState::Pending;
}

bool dl_state_terminal(DlState state) {
    switch (state) {
        case DlState::Pending:
        case DlState::Active:
        case DlState::Planned:
        case DlState::PostProcessing:
        case DlState::MetaPending: return false;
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

// ---- OS4 t9: native download self-drive policy ----
int64_t download_self_drive_normalize_interval(int64_t ms) {
    if (ms < kDlSelfDriveMinIntervalMs) return kDlSelfDriveMinIntervalMs;
    if (ms > kDlSelfDriveMaxIntervalMs) return kDlSelfDriveMaxIntervalMs;
    return ms;
}

DownloadSelfDriveGate download_self_drive_gate(const DownloadSelfDrivePolicy& policy) {
    // Fixed precedence so a multi-failure tick has one deterministic skip log.
    if (!policy.service_present) return DownloadSelfDriveGate::ServiceAbsent;
    if (policy.sentinel) return DownloadSelfDriveGate::Sentinel;
    if (!policy.download_enabled) return DownloadSelfDriveGate::Disabled;
    if (!policy.auto_download) return DownloadSelfDriveGate::AutoDownloadOff;
    if (policy.dry_run) return DownloadSelfDriveGate::DryRun;
    if (!policy.album_allowed) return DownloadSelfDriveGate::AlbumNotAllowed;
    if (policy.paused) return DownloadSelfDriveGate::Paused;
    if (!policy.wifi_up) return DownloadSelfDriveGate::NoWifi;
    // Optional future device signal. OS4 production leaves foreground=true
    // (OS1/OS3 fail-open downgrade), so this never blocks there.
    if (!policy.foreground && !policy.plugged) return DownloadSelfDriveGate::Background;
    return DownloadSelfDriveGate::Allow;
}

const char* download_self_drive_reason(DownloadSelfDriveGate gate) {
    switch (gate) {
        case DownloadSelfDriveGate::Allow: return "allow";
        case DownloadSelfDriveGate::ServiceAbsent: return "service_absent";
        case DownloadSelfDriveGate::Sentinel: return "sentinel";
        case DownloadSelfDriveGate::Disabled: return "disabled";
        case DownloadSelfDriveGate::AutoDownloadOff: return "auto_download_off";
        case DownloadSelfDriveGate::DryRun: return "dry_run";
        case DownloadSelfDriveGate::AlbumNotAllowed: return "album_not_allowed";
        case DownloadSelfDriveGate::Paused: return "paused";
        case DownloadSelfDriveGate::NoWifi: return "no_wifi";
        case DownloadSelfDriveGate::Background: return "background";
    }
    return "unknown";
}

bool download_self_drive_allowed(const DownloadSelfDrivePolicy& policy) {
    return download_self_drive_gate(policy) == DownloadSelfDriveGate::Allow;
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

    bool get_meta(const dav::Url& url_in, size_t max_bytes, std::string* body, int* status,
                  std::string* code) override {
        const dav::Url url = with_auth(url_in);
        dav::Options options = options_;
        options.connect_timeout_ms = 15000;
        options.io_timeout_ms = 30000;
        options.metadata_timeout_ms = 30000;
        options.max_body_bytes = std::min<size_t>(max_bytes, 64 * 1024);
        options.cancel = nullptr;
        options.progress = nullptr;
        dav::Request req;
        req.method = "GET";
        req.sidecar_get = true;
        req.url = url;
        const dav::Result result = dav::request(req, options);
        if (result.error == dav::Error::HttpStatus) {
            if (status) *status = result.status;
            if (result.status == 404) {
                if (code) code->clear();
            } else if (code) {
                *code = "http_" + std::to_string(result.status);
            }
            return false;
        }
        if (result.error != dav::Error::Ok) {
            if (status) *status = 0;
            if (code) {
                *code = result.error == dav::Error::BodyTooLarge ? "too_large" : dav::error_name(result.error);
            }
            return false;
        }
        if (status) *status = result.status;
        if (result.status >= 400 && result.status < 500) {
            if (result.status == 404) {
                if (code) code->clear();
            } else if (code) {
                *code = "http_" + std::to_string(result.status);
            }
            return false;
        }
        if (result.status != 200 || result.body.size() > max_bytes) {
            if (code) *code = result.body.size() > max_bytes ? "too_large" : "http_" + std::to_string(result.status);
            return false;
        }
        if (body) *body = result.body;
        if (code) code->clear();
        return true;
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
    out += ",\"post_processing\":";
    append_number(out, c.post_processing);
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
    // Only update the live byte counter here. This runs inside the GET worker
    // on the data path; never publish /status synchronously from a worker.
    // Publishing serialises a full snapshot (items() over the whole queue), so
    // calling it from all lanes made every worker wait on publish_mu_ and
    // starve the network reads. DownloadQueue::run() publishes on its own
    // 250 ms cadence while transfers are in flight.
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
    item.live = live;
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
        if (item.state == DlState::MetaPending || item.reason == "meta_restore_failed") {
            item.meta_pending_restore = item.state == DlState::MetaPending;
            item.meta_raw_sha = json_string(&entry, "raw_sha");
            item.meta_raw_size = json_number(&entry, "raw_size", item.size);
        }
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
        const std::string state_name = json_string(&root, "state");
        if (state_name == "meta_pending") {
            item.state = DlState::MetaPending;
            item.meta_pending_restore = true;
            item.meta_raw_sha = json_string(&root, "raw_sha");
            item.size = json_number(&root, "size", item.size);
            item.meta_raw_size = json_number(&root, "raw_size", item.size);
            item.local = json_string(&root, "local");
            item.sha256 = json_string(&root, "sha256");
            item.landing = json_string(&root, "landing");
            item.conflict = json_bool(&root, "conflict", false);
        } else {
            item.state = DlState::Pending;
            item.meta_pending_restore = false;
        }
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
        item.state = (item.meta_pending_restore ||
                      (item.reason == "meta_restore_failed" && !item.meta_raw_sha.empty()))
                         ? DlState::MetaPending : DlState::Pending;
        item.attempts = 0;
        item.retry_at_ms = 0;
        item.reason.clear();
        damaged_.erase(rel);
    } else {
        ++unknown_ops_;
        return false;
    }
    item.meta_pending_restore = item.state == DlState::MetaPending;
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
            body += ",\"state\":\"" +
                    std::string(dl_state_name(item.meta_pending_restore ? DlState::MetaPending :
                                              item.state == DlState::PostProcessing
                                                      ? DlState::Pending
                                                      : item.state)) +
                    "\"";
            if (item.meta_pending_restore || item.reason == "meta_restore_failed") {
                body += ",\"raw_sha\":" + json_quote(item.meta_raw_sha);
                body += ",\"raw_size\":" + std::to_string(item.meta_raw_size);
            }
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
            it->second.meta_pending_restore = false;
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
    int queued = 0;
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
            const bool album_scope =
                    config_.album_allowed && config_.landing == RestoreLanding::Album;
            if (entry.collection) {
                // Album landing only maps DCIM/, Pictures/ and Movies/ back to
                // their visible locations; any other top-level remote folder
                // would always land in the hidden .mgs-mirror. In album mode
                // (the default) those folders are not part of the gallery and
                // must not consume the per-pass budget (the remote root also
                // holds unrelated app folders and old test artifacts).
                if (album_scope && dir.depth == 0 && rel != "DCIM" && rel != "Pictures" &&
                    rel != "Movies") {
                    log_line("download_enum_skip path_hash=" + restore_path_hash(rel) +
                             " reason=outside_album");
                    continue;
                }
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
            if (album_scope && !restore_album_rel(rel)) {
                log_line("download_enum_skip path_hash=" + restore_path_hash(rel) +
                         " reason=outside_album");
                continue;
            }
            // Only gallery media is a download candidate. Non-media objects
            // (.nomedia, .DS_Store, probe .bin files, sidecars) are ignored
            // before the budget/skip checks so they can never starve real
            // photos or be fetched into the library.
            if (!dl_is_gallery_media_name(entry.rel)) continue;
            // Cap only the new files enqueued in this pass. Files already local
            // with the same size are skipped below and must not consume the
            // budget: once a remote tree holds more than the cap, counting the
            // thousands of local originals here would hide every remote-only
            // file after the first N entries forever.
            if (queued >= kDlMaxRemoteFiles) {
                stats->file_limit = true;
                break;
            }
            if (!restore_rel_safe(rel)) {
                log_line("download_fail path_hash=" + restore_path_hash(rel) + " reason=bad_path");
                continue;
            }
            {
                // t15: remember the listing validator (ETag / Last-Modified) for
                // the restored-local remote-change check.
                std::string validator;
                if (!entry.etag.empty()) {
                    validator = "etag:" + entry.etag;
                } else if (!entry.last_modified.empty()) {
                    validator = "lm:" + entry.last_modified;
                }
                std::lock_guard<std::mutex> lock(mu_);
                listing_validators_[rel] = validator;
            }
            // OS4: a remote file whose local original is already present with
            // the same size is not a download task. Do not enqueue it (a file
            // just uploaded from this device must not appear as pending); if an
            // older snapshot queued it, settle that Pending record as skipped.
            Plan present;
            if (entry.size >= 0 && plan_one(rel, entry.size, &present) && present.skip &&
                !present.conflict &&
                (present.reason == "exists_same_size" || present.reason == "restored_local")) {
                ++files;
                ++stats->skipped_local;
                if (enum_skipped_rels_.insert(rel).second) ++enum_skipped_;
                if (present.reason == "restored_local") {
                    log_line("download_enum_skip path_hash=" + restore_path_hash(rel) +
                             " reason=restored_local");
                }
                bool pending_before = false;
                {
                    std::lock_guard<std::mutex> lock(mu_);
                    auto it = items_.find(rel);
                    pending_before = it != items_.end() && it->second.state == DlState::Pending;
                }
                if (pending_before) {
                    commit(rel, DlState::Skip, present.reason.c_str(), entry.size, 0, std::string(),
                           present.local, restore_landing_name(present.landing), false, 0);
                }
                continue;
            }
            std::string enqueue_err;
            if (!enqueue(rel, entry.size, &enqueue_err)) {
                log_line("download_fail path_hash=" + restore_path_hash(rel) + " reason=bad_path");
                continue;
            }
            ++files;
            ++queued;
        }
        if (queued >= kDlMaxRemoteFiles) {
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
    // t15 (§10.4): a local original rewritten by meta restore has a different
    // digest from the remote raw bytes. Identify it by its real SHA-256 against
    // the ledger's localSha256, verify the remote raw digest, and skip only
    // when the remote is unchanged. A changed or unconfirmable remote always
    // falls through to a normal download over this derivative (it is ours, not
    // a user edit); no preview/conflict fallback applies here.
    {
        std::string ledger_raw;
        std::string ledger_local;
        if (restore_ledger_lookup(rel, &ledger_raw, &ledger_local)) {
            std::string local_sha;
            if (fs_->sha256_file(plan->local, &local_sha) && is_sha256_hex(local_sha) &&
                lower_copy(local_sha) == ledger_local) {
                std::string remote_sha;
                const bool confirmed =
                        remote_raw_sha_for_restore(rel, size, &remote_sha) &&
                        lower_copy(remote_sha) == ledger_raw;
                if (confirmed) {
                    plan->skip = true;
                    plan->conflict = false;
                    plan->reason = "restored_local";
                    return true;
                }
                plan->replace_restored = true;
                plan->local_sha = lower_copy(local_sha);
                plan->skip = false;
                plan->conflict = false;
                plan->reason.clear();
                return true;
            }
        }
    }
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
    return (item.state == DlState::Pending || (!config_.dry_run && item.state == DlState::MetaPending)) && !item.in_flight &&
           item.retry_at_ms <= now_ms_value;
}

bool DownloadQueue::pending_schedule(int* ready_now, int64_t* wait_ms, int* pending_total) const {
    std::lock_guard<std::mutex> lock(mu_);
    const int64_t now = now_ms();
    int ready = 0;
    int total = 0;
    int64_t earliest_future = 0;
    bool any = false;
    for (const auto& kv : items_) {
        const Item& item = kv.second;
        if ((item.state != DlState::Pending && (config_.dry_run || item.state != DlState::MetaPending)) || item.in_flight) continue;
        any = true;
        ++total;
        if (item.retry_at_ms <= now) {
            ++ready;
        } else if (earliest_future == 0 || item.retry_at_ms < earliest_future) {
            earliest_future = item.retry_at_ms;
        }
    }
    if (ready_now) *ready_now = ready;
    if (pending_total) *pending_total = total;
    if (wait_ms) {
        if (ready > 0) *wait_ms = 0;
        else if (earliest_future > now) *wait_ms = earliest_future - now;
        else *wait_ms = 0;
    }
    return any;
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
    if (state == DlState::MetaPending) {
        int attempts_now = 0;
        std::string raw_sha;
        int64_t raw_size = -1;
        {
            std::lock_guard<std::mutex> lock(mu_);
            auto it = items_.find(rel);
            if (it != items_.end()) {
                attempts_now = it->second.attempts;
                raw_sha = it->second.meta_raw_sha;
                raw_size = it->second.meta_raw_size;
            }
        }
        line += ",\"attempts\":" + std::to_string(attempts_now);
        if (!raw_sha.empty()) line += ",\"raw_sha\":\"" + raw_sha + "\"";
        if (raw_size >= 0) line += ",\"raw_size\":" + std::to_string(raw_size);
    }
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
        item.retry_at_ms = (state == DlState::Pending || state == DlState::MetaPending || state == DlState::Planned)
                               ? retry_at_ms
                               : 0;
        // The dispatch is over: the finalized byte count lives in item.bytes, so
        // the live counter must not survive (it would double count bytes_done).
        item.live = 0;
        item.ts = now;
        if (state == DlState::Done) {
            item.local_size = size;
            if (item.meta_pending_restore) item.attempts = 0;
            item.meta_pending_restore = false;
            bytes_done_ += bytes;
        } else if (state == DlState::MetaPending) {
            item.meta_pending_restore = true;
            item.local_size = size;
        } else if (state == DlState::Failed || state == DlState::Skip) {
            item.meta_pending_restore = false;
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

static bool build_aux_url(std::string base, std::string root, const std::string& rel,
                          const char* dir, const char* suffix, dav::Url* out) {
    while (!base.empty() && base.back() == '/') base.pop_back();
    if (root.empty() || root.front() != '/') root = "/" + root;
    while (root.size() > 1 && root.back() == '/') root.pop_back();
    const std::string url = base + (root == "/" ? "" : root) + "/" + dir + "/" + dav::encode_path(rel) + suffix;
    std::string err;
    return dav::parse_url(url, out, &err);
}

bool DownloadQueue::aux_url_for(const std::string& rel, const char* dir, const char* suffix,
                               dav::Url* out) const {
    return build_aux_url(config_.base_url, config_.remote_root, rel, dir, suffix, out);
}

bool DownloadQueue::meta_url_for(const std::string& rel, dav::Url* out) const {
    return aux_url_for(rel, ".mgs-meta", ".mgs-meta.json", out);
}

// t15 (§10.4): latest valid applied row per rel. Truncated / malformed lines and
// unknown reasons are ignored; the newest valid line wins. The cache is
// invalidated when the file size or mtime changes (a restore in this or another
// thread appends a row).
void DownloadQueue::refresh_restore_ledger() {
    if (!fs_ || data_dir_.empty()) return;
    const std::string path = data_dir_ + "/meta_restore_ledger.jsonl";
    int64_t file_size = -1;
    int64_t file_mtime = 0;
    const bool exists = fs_->stat_file(path, &file_size, &file_mtime);
    const int64_t seen_size = exists ? file_size : -1;
    const int64_t seen_mtime = exists ? file_mtime : 0;
    {
        std::lock_guard<std::mutex> lock(mu_);
        if (restore_ledger_loaded_ && restore_ledger_size_ == seen_size &&
            restore_ledger_mtime_ == seen_mtime) {
            return;
        }
    }
    std::map<std::string, RestoreLedgerEntry> parsed;
    if (exists) {
        std::string body;
        std::string read_err;
        if (fs_->read_file(path, &body, &read_err)) {
            size_t pos = 0;
            while (pos < body.size()) {
                const size_t nl = body.find('\n', pos);
                std::string line = body.substr(pos, nl == std::string::npos ? std::string::npos : nl - pos);
                pos = nl == std::string::npos ? body.size() : nl + 1;
                if (!line.empty() && line.back() == '\r') line.pop_back();
                if (line.empty()) continue;
                json::Value root;
                char perr[64] = {};
                if (!json::parse(line.data(), line.size(), &root, perr, sizeof(perr)) ||
                    !root.is_object()) {
                    continue;
                }
                const std::string rel = json_string(&root, "rel");
                const std::string raw = lower_copy(json_string(&root, "rawSha256"));
                const std::string local = lower_copy(json_string(&root, "localSha256"));
                const std::string reason = json_string(&root, "reason");
                if (!restore_rel_safe(rel) || !is_sha256_hex(raw) || !is_sha256_hex(local)) continue;
                if (!reason.empty() && reason != "applied") continue;
                RestoreLedgerEntry entry;
                entry.raw_sha = raw;
                entry.local_sha = local;
                parsed[rel] = std::move(entry);
            }
        }
    }
    std::lock_guard<std::mutex> lock(mu_);
    restore_ledger_.swap(parsed);
    restore_ledger_loaded_ = true;
    restore_ledger_size_ = seen_size;
    restore_ledger_mtime_ = seen_mtime;
}

bool DownloadQueue::restore_ledger_lookup(const std::string& rel, std::string* raw_sha,
                                          std::string* local_sha) {
    refresh_restore_ledger();
    std::lock_guard<std::mutex> lock(mu_);
    auto it = restore_ledger_.find(rel);
    if (it == restore_ledger_.end()) return false;
    if (raw_sha) *raw_sha = it->second.raw_sha;
    if (local_sha) *local_sha = it->second.local_sha;
    return true;
}

void DownloadQueue::cache_remote_binding(const std::string& rel, const std::string& sha, int64_t size) {
    if (!is_sha256_hex(sha) || size < 0) return;
    std::lock_guard<std::mutex> lock(mu_);
    RemoteBinding binding;
    binding.sha = lower_copy(sha);
    binding.size = size;
    auto vit = listing_validators_.find(rel);
    if (vit != listing_validators_.end()) binding.validator = vit->second;
    remote_bindings_[rel] = std::move(binding);
}

bool DownloadQueue::remote_raw_sha_for_restore(const std::string& rel, int64_t size,
                                               std::string* sha) {
    if (!dav_ || size < 0 || !sha) return false;
    // 1) .mgs-hashes/<rel>.sha256: small, authoritative and updated by the
    // upload/backfill paths. A length disagreement or malformed body is stale
    // evidence and must not authorize a skip.
    dav::Url hash_url;
    if (aux_url_for(rel, ".mgs-hashes", ".sha256", &hash_url)) {
        std::string body;
        int status = 0;
        std::string code;
        const bool ok = dav_->get_meta(hash_url, 2048, &body, &status, &code);
        if (ok) {
            std::string hs;
            int64_t hlen = -1;
            if (mgs::meta_v2::parse_hash_sidecar(body, &hs, &hlen) && is_sha256_hex(hs) &&
                hlen == size) {
                *sha = lower_copy(hs);
                return true;
            }
            return false;
        }
        const bool missing = status == 404 || code == "http_404";
        // Transport/5xx/auth failures: cannot confirm the remote digest -> fail
        // safe and download normally.
        if (!missing) return false;
    }
    // 2) In-process binding verified when the restored sidecar was read. The
    // listing validator (ETag / Last-Modified) and size must still match; this
    // keeps repeated download_now cycles free of an extra sidecar GET while a
    // changed listing invalidates the cache.
    {
        std::lock_guard<std::mutex> lock(mu_);
        auto it = remote_bindings_.find(rel);
        if (it != remote_bindings_.end()) {
            const RemoteBinding& binding = it->second;
            if (binding.size != size) return false;
            std::string current;
            auto vit = listing_validators_.find(rel);
            if (vit != listing_validators_.end()) current = vit->second;
            if (!binding.validator.empty() && !current.empty() && binding.validator != current) {
                return false;
            }
            *sha = binding.sha;
            return true;
        }
    }
    // 3) Fresh process (no cached binding): read the sidecar binding once. Its
    // v2 length+sha256 (or a v1 sidecar that carries a sha) is the remote digest.
    dav::Url meta_url;
    if (!meta_url_for(rel, &meta_url)) return false;
    std::string body;
    int status = 0;
    std::string code;
    if (!dav_->get_meta(meta_url, mgs::meta_v2::kMaxMetaBytes, &body, &status, &code)) return false;
    mgs::meta_v2::MetaV2 meta;
    std::string why;
    if (!mgs::meta_v2::parse(body, &meta, &why)) return false;
    if (meta.schema == 2) {
        if (meta.length != size || !is_sha256_hex(meta.sha256)) return false;
        *sha = lower_copy(meta.sha256);
        return true;
    }
    if (meta.schema == 1 && meta.has_sha && is_sha256_hex(meta.sha256) &&
        (meta.length < 0 || meta.length == size)) {
        *sha = lower_copy(meta.sha256);
        return true;
    }
    return false;
}

void DownloadQueue::finalize_landed_done(const std::string& rel, const std::string& local,
                                         int64_t raw_size, int64_t written, std::string raw_sha,
                                         const std::string& landing, bool conflict, bool meta_applied) {
    engine_debug_phase(data_dir_.c_str(), "download", "finalize_start");
    const std::string hash = restore_path_hash(rel);
    int64_t final_size = raw_size;
    int64_t final_mtime = 0;
    std::string final_sha = raw_sha;
    // The sidecar binds the ORIGINAL bytes (raw_sha); after an EXIF rewrite the
    // local digest/size change but the remote digest recorded stays raw_sha.
    if (meta_applied && fs_->stat_file(local, &final_size, &final_mtime)) {
        std::string recomputed;
        if (fs_->sha256_file(local, &recomputed) && !recomputed.empty()) final_sha = recomputed;
    } else {
        fs_->stat_file(local, &final_size, &final_mtime);
    }
    if (meta_hook_) {
        // P0.5: EXIF/mtime write-back. Fail-open by contract.
        meta_hook_->on_landed(local, rel, raw_sha);
    }
    // Downloaded/restored bytes belong to this module, not to the user's new
    // media: record them so the upload scanner skips them. Fail-open.
    engine_debug_phase(data_dir_.c_str(), "download", "finalize_done");
    origin::append_downloaded(data_dir_, local, final_size);
    const std::string landing_name = landing.empty() ? std::string("mirror") : landing;
    commit(rel, DlState::Done, conflict ? "size_mismatch" : "", final_size, written, final_sha, local,
           landing_name, conflict, 0);
    // OS4 t1: keep the hidden mirror root out of the media scanner.
    if (landing_name != "album") {
        std::string root = config_.local_root;
        while (root.size() > 1 && root.back() == '/') root.pop_back();
        ensure_mirror_nomedia(root);
    }
    log_line("download_ok path_hash=" + hash + " size=" + std::to_string(final_size) +
             " landing=" + landing_name + (conflict ? " conflict=size_mismatch" : ""));
}

struct MetadataAttempt {
    bool bound = false;
    bool read_failure = false;
    std::string reason;
};

// Both native restore paths validate the raw remote binding, merge the same
// whitelist and write mtime last. Each caller owns its own retry policy.
static SidecarRestoreOutcome apply_remote_sidecar(
        DownloadDav* dav, DownloadFs* fs, const dav::Url& url, const std::string& data_dir,
        const std::string& rel, const std::string& local, int64_t raw_size, const std::string& raw_sha,
        std::string& local_binding, MetadataAttempt& result,
        const std::function<void(const std::string&)>& log_line) {
    using namespace mgs::meta_v2;
    set_mtime_restored_flag(false);
    const std::string hash = restore_path_hash(rel);
    auto retry_or_fail = [&](const char* reason, bool read_failure) {
        result.reason = reason;
        result.read_failure = read_failure;
        return SidecarRestoreOutcome::Retry;
    };
    const std::string ledger_path = data_dir + "/meta_restore_ledger.jsonl";
    auto append_ledger = [&](const std::string& raw, const std::string& final_sha, const char* fields,
                             const char* reason) {
        std::string line = "{\"rel\":" + json_quote(rel) + ",\"rawSha256\":\"" + raw +
                           "\",\"localSha256\":\"" + final_sha + "\",\"appliedAt\":" +
                           std::to_string(unix_now()) + ",\"fields\":" + fields + ",\"reason\":\"" +
                           reason + "\"}\n";
        fs->append_line(ledger_path, line);
    };
    std::string body;
    int status = 0;
    std::string code;
    const bool ok = dav->get_meta(url, kMaxMetaBytes, &body, &status, &code);

    if (!ok) {
        if (status == 404 || status == 410) {
            log_line("meta_missing rel_hash=" + hash + " reason=not_found");
            return SidecarRestoreOutcome::Missing;
        }
        if (code == "too_large") {
            stats().invalid.fetch_add(1);
            log_line("meta_invalid rel_hash=" + hash + " reason=invalid_size");
            return SidecarRestoreOutcome::Invalid;
        }
        return retry_or_fail(code.empty() ? "timeout" : code.c_str(), true);
    }
    MetaV2 meta;
    std::string why;
    if (!parse(body, &meta, &why)) {
        stats().invalid.fetch_add(1);
        const char* token = why == "bad_schema" ? "meta_unknown_schema" : "meta_invalid";
        log_line(std::string(token) + " rel_hash=" + hash + " reason=" + why);
        return SidecarRestoreOutcome::Invalid;
    }
    // Binding: v2 length+sha256 must equal the landed original's raw bytes.
    const bool v2 = meta.schema == 2;
    if (v2) {
        if (meta.length != raw_size || meta.sha256 != raw_sha) {
            log_line("meta_stale rel_hash=" + hash + " reason=mismatch_sha256");
            return SidecarRestoreOutcome::Stale;
        }
    } else if (meta.has_sha && !meta.sha256.empty()) {
        if (meta.sha256 != raw_sha) {
            log_line("meta_stale rel_hash=" + hash + " reason=mismatch_sha256");
            return SidecarRestoreOutcome::Stale;
        }
    } else if (raw_sha.empty()) {
        log_line("meta_skipped rel_hash=" + hash + " reason=meta_sha_unknown");
        return SidecarRestoreOutcome::Skipped;
    }
    // A retry can run long after landing. Recheck the current file after DAV I/O,
    // before writing anything. A previous EXIF write can legitimately change its hash.
    if (!is_sha256_hex(local_binding)) return retry_or_fail("missing_local_digest", false);
    {
        std::string current;
        if (fs->is_symlink(local) || !fs->sha256_file(local, &current) || current != local_binding) {
            return retry_or_fail("local_changed", false);
        }
    }
    result.bound = v2 || (meta.has_sha && !meta.sha256.empty());
    const std::string kind = meta.kind.empty() ? "image" : meta.kind;
    const bool is_jpeg = kind == "image" && (meta.media.format == "jpeg" || meta.media.format.empty()) &&
                         exif_is_jpeg(local);
    std::string applied_fields;
    auto add_field = [&](const char* f) {
        if (!applied_fields.empty()) applied_fields += ",";
        applied_fields += f;
    };
    // 1) EXIF (whitelist merge) for JPEG when the sidecar carries embedded.exif.
    // Non-JPEG images and videos: the embedded EXIF/MP4 sections are not writable
    // (spec §10.7), reported as meta_skipped not_supported_format.
    bool exif_written = false;
    const bool sidecar_exif = v2 && meta.embedded.has_exif &&
                              (!meta.embedded.exif.values.empty() || !meta.embedded.gps.empty());
    if (sidecar_exif && !is_jpeg) {
        log_line("meta_skipped rel_hash=" + hash + " reason=not_supported_format");
    }
    if (sidecar_exif && is_jpeg) {
        std::map<std::string, std::string> tags = meta.embedded.exif.values;
        if (meta.embedded.gps.has_lat && meta.embedded.gps.has_lon) {
            char a[64], b[64];
            std::snprintf(a, sizeof(a), "%.7g", meta.embedded.gps.lat);
            std::snprintf(b, sizeof(b), "%.7g", meta.embedded.gps.lon);
            tags["gps:lat"] = a;
            tags["gps:lon"] = b;
        }
        for (const auto& kv : meta.embedded.gps.extra) tags["gps:" + kv.first] = kv.second;
        std::string exif_reason;
        const bool wr = exif_write_whitelist(local, tags, &exif_reason);
        if (!wr) {
            return retry_or_fail(exif_reason == "io" ? "io"
                                : exif_reason == "bad_exif" ? "exif_write_failed"
                                : exif_reason.empty() ? "exif_write_failed" : exif_reason.c_str(), false);
        }
        if (exif_reason == "nothing") {
            log_line("meta_applied rel_hash=" + hash + " exif=noop");
        } else {
            exif_written = true;
            add_field("exif");
        }
    }
    // 2) mtime must be last (after any EXIF rewrite).
    if (meta.has_mtime_ms) {
        std::string mreason;
        if (!exif_set_mtime_ms(local, meta.mtime_ms, &mreason)) {
            if (exif_written) {
                std::string updated;
                if (fs->sha256_file(local, &updated) && is_sha256_hex(updated)) local_binding = updated;
            }
            return retry_or_fail("set_mtime", false);
        }
        add_field("mtime");
    }
    // 3) record + digest of the landed file.
    std::string local_sha = raw_sha;
    {
        std::string recomputed;
        if (fs->sha256_file(local, &recomputed) && !recomputed.empty()) local_sha = recomputed;
    }
    // takenMs alone is not applied to the read-only gallery database.
    // v1 is weak-restore: time only (no sha present -> accepted after mtime).
    std::string fields_json = "[";
    {
        size_t s = 0;
        while (s <= applied_fields.size()) {
            if (!applied_fields.empty()) {
                if (s > 0) fields_json += ",";
                const size_t c = applied_fields.find(',', s);
                fields_json += "\"" + applied_fields.substr(s, c == std::string::npos ? std::string::npos : c - s) + "\"";
                if (c == std::string::npos) break;
                s = c + 1;
            } else {
                break;
            }
        }
    }
    fields_json += "]";
    append_ledger(raw_sha, local_sha, fields_json.c_str(), "applied");
    // Gallery fields are Java-only (C++ keeps gallery.db read-only).
    if (!meta.gallery.empty()) {
        log_line("meta_skipped rel_hash=" + hash + " reason=album_db_readonly");
    }

    log_line(std::string("meta_applied rel_hash=") + hash +
             (exif_written ? " exif=written" : " exif=noop") + " mtime=" +
             (meta.has_mtime_ms ? "set" : "none"));
    engine_log(data_dir.c_str(), "event=meta_applied rel_hash=%s schema=%d mtime=%d exif=%d",
               hash.c_str(), meta.schema, meta.has_mtime_ms ? 1 : 0, exif_written ? 1 : 0);
    // The meta_hook (EXIF/mtime P0.5 write-back) runs in finalize; normalize_mtime
    // must not override the sidecar mtime.
    set_mtime_restored_flag(meta.has_mtime_ms || exif_written);
    return exif_written || meta.has_mtime_ms ? SidecarRestoreOutcome::Applied : SidecarRestoreOutcome::AppliedNoop;
}

RestoreConfig::ApplyMetadata make_restore_metadata(const RestoreConfig& config,
                                                   DownloadDav* dav, DownloadFs* fs) {
    return [base = config.base_url, root = dav::normalize_root(config.remote_root),
            data = config.data_dir, dav, fs](const std::string& rel, const std::string& local,
                                           int64_t size, const std::string& raw, std::string* current) {
        dav::Url url;
        if (!dav || !fs || !current || !is_sha256_hex(raw) || !is_sha256_hex(*current) ||
            !restore_rel_safe(rel) || !build_aux_url(base, root, rel, ".mgs-meta", ".mgs-meta.json", &url))
            return false;
        MetadataAttempt attempt;
        auto log = [&](const std::string& line) { engine_log(data.c_str(), "%s", line.c_str()); };
        const auto outcome = apply_remote_sidecar(dav, fs, url, data, rel, local, size, raw, *current,
                                                   attempt, log);
        if (outcome != SidecarRestoreOutcome::Retry) return true;
        if (attempt.read_failure) meta_v2::stats().read_failed.fetch_add(1);
        log("meta_restore_failed rel_hash=" + restore_path_hash(rel) + " reason=" + attempt.reason);
        return false;
    };
}

SidecarRestoreOutcome DownloadQueue::restore_meta_for_item(
        const std::string& rel, const std::string& local, int64_t raw_size, const std::string& raw_sha,
        int attempts, const std::string& expected_local_sha, const std::string& landing_name,
        bool conflict) {
    using namespace mgs::meta_v2;
    const std::string hash = restore_path_hash(rel);
    std::string local_binding = expected_local_sha;
    if (!restore_meta_enabled()) {
        log_line("meta_skipped rel_hash=" + hash + " reason=readonly");
        return SidecarRestoreOutcome::Skipped;
    }
    auto retry_or_fail = [&](const char* reason, bool read_failure) -> SidecarRestoreOutcome {
        // Metadata restore failed for a verified original: keep the original,
        // do not mark Done. Retry ONLY this restore on the next run with the
        // transport backoff; after kDlMaxAttempts -> Failed meta_restore_failed.
        if (read_failure) {
            stats().read_failed.fetch_add(1);
        }
        const int next_attempts = attempts + 1;
        {
            std::lock_guard<std::mutex> lock(mu_);
            auto it = items_.find(rel);
            if (it != items_.end()) {
                it->second.meta_pending_restore = true;
                it->second.meta_raw_sha = raw_sha;
                it->second.meta_raw_size = raw_size;
                it->second.attempts = next_attempts;
            }
        }
        if (next_attempts >= kDlMaxAttempts) {
            commit(rel, DlState::Failed, "meta_restore_failed", raw_size, 0, local_binding, local, landing_name,
                   conflict, 0);
            log_line(std::string("meta_restore_failed rel_hash=") + hash + " reason=" + reason);
            engine_log(data_dir_.c_str(), "event=meta_restore_failed rel_hash=%s reason=%s",
                       hash.c_str(), reason);
            return SidecarRestoreOutcome::Retry;
        }
        const int64_t delay = download_retry_delay_ms(next_attempts);
        commit(rel, DlState::MetaPending, reason, raw_size, 0, local_binding, local, landing_name, conflict,
               now_ms() + delay);
        // bytes_done_ was not advanced by commit() for MetaPending; no change.
        log_line(std::string(read_failure ? "meta_read_failed rel_hash=" : "meta_restore_failed rel_hash=") +
                 hash + " reason=" + reason + " attempt=" + std::to_string(next_attempts));
        engine_log(data_dir_.c_str(), "event=%s rel_hash=%s reason=%s attempt=%d",
                   read_failure ? "meta_read_failed" : "meta_restore_failed", hash.c_str(), reason,
                   next_attempts);
        return SidecarRestoreOutcome::Retry;
    };
    dav::Url url;
    if (!meta_url_for(rel, &url)) {
        return retry_or_fail("bad_url", true);
    }
    MetadataAttempt result;
    const auto outcome = apply_remote_sidecar(dav_, fs_, url, data_dir_, rel, local, raw_size,
                                               raw_sha, local_binding, result,
                                               [this](const std::string& line) { log_line(line); });
    if (outcome == SidecarRestoreOutcome::Retry) {
        return retry_or_fail(result.reason.c_str(), result.read_failure);
    }
    if (result.bound) cache_remote_binding(rel, raw_sha, raw_size);
    if (outcome == SidecarRestoreOutcome::Applied || outcome == SidecarRestoreOutcome::AppliedNoop) {
        refresh_restore_ledger();
    }
    return outcome;
}

void DownloadQueue::schedule_retry(const std::string& rel, int64_t delay_ms, const char* reason) {
    work_seq_.fetch_add(1, std::memory_order_relaxed);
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
    bool meta_retry = false;
    std::string meta_local, meta_local_sha, meta_landing;
    bool meta_conflict = false;
    std::string meta_raw_sha;
    int64_t meta_raw_size = -1;
    {
        std::lock_guard<std::mutex> lock(mu_);
        auto it = items_.find(rel);
        if (it == items_.end()) return;
        if (it->second.state != DlState::Active) return;
        size = it->second.size;
        attempts = it->second.attempts;
        meta_retry = it->second.meta_pending_restore;
        meta_local = it->second.local;
        meta_local_sha = it->second.sha256;
        meta_landing = it->second.landing;
        meta_conflict = it->second.conflict;
        meta_raw_sha = it->second.meta_raw_sha;
        meta_raw_size = it->second.meta_raw_size;
    }
    if (meta_retry) {
        // §10.6: retry ONLY the metadata restore for the verified original that
        // already landed; never re-download or overwrite it.
        int64_t on_disk = -1;
        int64_t d_mtime = 0;
        std::string current;
        if (meta_local.empty() || !is_sha256_hex(meta_raw_sha) || !is_sha256_hex(meta_local_sha) ||
            fs_->is_symlink(meta_local) || !fs_->stat_file(meta_local, &on_disk, &d_mtime) ||
            (meta_local_sha == meta_raw_sha && on_disk != meta_raw_size) ||
            !fs_->sha256_file(meta_local, &current) || current != meta_local_sha) {
            commit(rel, DlState::Failed, "meta_restore_failed", meta_raw_size, 0, meta_local_sha, meta_local,
                   meta_landing, meta_conflict, 0);
            log_line("meta_restore_failed rel_hash=" + hash + " reason=local_changed");
            return;
        }
        const SidecarRestoreOutcome outcome =
                restore_meta_for_item(rel, meta_local, meta_raw_size, meta_raw_sha, attempts,
                                      meta_local_sha, meta_landing, meta_conflict);
        if (outcome == SidecarRestoreOutcome::Retry) return;
        // Complete (applied / missing / invalid / stale / skipped): the item
        // was already downloaded in this run or an earlier one; no re-download.
        int64_t landed_size = meta_raw_size >= 0 ? meta_raw_size : size;
        int64_t final_size = landed_size;
        int64_t fm = 0;
        fs_->stat_file(meta_local, &final_size, &fm);
        if (outcome == SidecarRestoreOutcome::Applied || outcome == SidecarRestoreOutcome::AppliedNoop) {
            ++(*downloaded);
        }
        // MetaPending does not credit bytes_done_ until completion.
        finalize_landed_done(rel, meta_local, final_size, meta_raw_size, meta_raw_sha, meta_landing,
                             meta_conflict, true);
        meta_v2::set_mtime_restored_flag(false);
        return;
    }
    // A directory listing without getcontentlength leaves the size unknown:
    // probe once (HEAD, then PROPFIND Depth:0) and cache the answer.
    if (size < 0) {
        std::string code;
        int status = 0;
        int64_t probed = -1;
        engine_debug_phase(data_dir_.c_str(), "download", "probe_start");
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
        engine_debug_phase(data_dir_.c_str(), "download", "get_start");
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
    // t2: the full body is on disk in .part. Publish post_processing, release
    // the lane and hand fsync + payload gate + SHA-256 + hash compare + rename +
    // EXIF/mtime hook + journal commit to the background post pool so this
    // worker can start the next download immediately.
    {
        std::lock_guard<std::mutex> lock(mu_);
        auto it = items_.find(rel);
        if (it != items_.end()) {
            it->second.state = DlState::PostProcessing;
            it->second.live = written;
            it->second.ts = unix_now();
        }
    }
    clear_active_fd(fd);
    // Reserve the bytes this attempt already pulled so a following dispatch in
    // the same cycle sees the budget consumed (the post block adjusts the
    // reservation to the final landed size on success, or releases it on any
    // failure / skip, keeping stats.bytes exactly as before).
    bytes_used->fetch_add(written);
    post_outstanding_.fetch_add(1);
    {
        std::lock_guard<std::mutex> lock(post_mu_);
        post_jobs_.push_back([this, rel, hash, plan, part, size, written, resume, total, fd,
                              downloaded, skipped, failed, quarantined, bytes_used]() {
            struct BudgetReservation {
                std::atomic<int64_t>* bytes;
                int64_t amount;
                bool keep = false;
                ~BudgetReservation() {
                    if (!keep) bytes->fetch_sub(amount);
                }
            } reservation{bytes_used, written};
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
            const bool target_exists =
                    fs_->stat_file(plan.local, &raced_size, &raced_mtime) || fs_->is_symlink(plan.local);
            std::string backup_path;
            if (target_exists) {
                // t15 (§10.4): a changed/unconfirmed remote replaces the restored
                // derivative, but only when the target is still exactly the file
                // recorded in the restore ledger. Keep the old bytes until the new
                // original has been renamed into place; any failure restores them.
                bool replace_ok = false;
                if (plan.replace_restored && !plan.local_sha.empty() && !fs_->is_symlink(plan.local)) {
                    std::string current_sha;
                    if (fs_->sha256_file(plan.local, &current_sha) &&
                        lower_copy(current_sha) == plan.local_sha) {
                        backup_path = plan.local + ".mgs-replaced-" + config_.part_tag;
                        fs_->unlink(backup_path);
                        if (fs_->rename_no_clobber(plan.local, backup_path)) replace_ok = true;
                    }
                }
                if (!replace_ok) {
                    fs_->unlink(part);
                    ++(*skipped);
                    commit(rel, DlState::Skip, "exists_race", raced_size >= 0 ? raced_size : size, 0,
                           std::string(), plan.local, restore_landing_name(plan.landing), plan.conflict, 0);
                    log_line("download_skip path_hash=" + hash + " reason=exists_race");
                    return;
                }
            }
            if (!fs_->rename_no_clobber(part, plan.local)) {
                if (!backup_path.empty()) fs_->rename_no_clobber(backup_path, plan.local);
                fs_->unlink(part);
                ++(*skipped);
                commit(rel, DlState::Skip, "exists_race", raced_size >= 0 ? raced_size : size, 0,
                       std::string(), plan.local, restore_landing_name(plan.landing), plan.conflict, 0);
                log_line("download_skip path_hash=" + hash + " reason=exists_race");
                return;
            }
            if (!backup_path.empty()) fs_->unlink(backup_path);
            int64_t final_size = size;
            int64_t final_mtime = 0;
            if (!fs_->stat_file(plan.local, &final_size, &final_mtime)) final_size = resume;
            // mgs-meta/2 (§10): restore file-level metadata from the sidecar
            // BEFORE the item counts as Done. A retryable failure keeps the
            // verified original on disk and parks the item in MetaPending.
            {
                const auto outcome = restore_meta_for_item(rel, plan.local, final_size, sha, 0,
                                                           sha, restore_landing_name(plan.landing), plan.conflict);
                if (outcome == SidecarRestoreOutcome::Retry) {
                    // Failed (attempt cap) or parked MetaPending: the verified
                    // original stays; budget keeps the landed bytes; do not
                    // mark downloaded/Done.
                    reservation.keep = true;
                    if (final_size > written) bytes_used->fetch_add(final_size - written);
                    return;
                }
            }
            reservation.keep = true;
            if (final_size > written) bytes_used->fetch_add(final_size - written);
            ++(*downloaded);
            finalize_landed_done(rel, plan.local, final_size, written, sha, restore_landing_name(plan.landing),
                                 plan.conflict, true);
            meta_v2::set_mtime_restored_flag(false);

        });
    }
    post_cv_.notify_one();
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
    int64_t last_status_hint_ms = -1;
    // t2: background post-processing pool (bounded 2 threads). Created per run
    // and drained/joined before run() returns so no job outlives the atomics.
    post_stop_ = false;
    post_outstanding_.store(0);
    post_threads_.clear();
    for (int i = 0; i < 2; ++i) {
        post_threads_.emplace_back([this]() {
            for (;;) {
                std::function<void()> job;
                {
                    std::unique_lock<std::mutex> lock(post_mu_);
                    post_cv_.wait(lock, [this]() { return post_stop_ || !post_jobs_.empty(); });
                    if (post_jobs_.empty()) {
                        if (post_stop_) return;
                        continue;
                    }
                    job = std::move(post_jobs_.front());
                    post_jobs_.pop_front();
                }
                job();
                post_outstanding_.fetch_sub(1);
            }
        });
    }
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
        if (cancel && cancel->load()) {
            stats.cancelled = true;
            break;
        }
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
        // Publish the queue state while this run is still in flight. Without
        // this, /status only changes on byte progress or after run() returns;
        // a slow/timing-out GET (no bytes) or a retry sleep would leave the
        // transfer page showing stale Pending rows and zero active lanes even
        // though items are really attempting in the background. Throttle to
        // 250 ms; progress_hint is installed by the service (no-op in tests).
        {
            const int64_t wall_now = static_cast<int64_t>(
                    std::chrono::duration_cast<std::chrono::milliseconds>(
                            std::chrono::steady_clock::now().time_since_epoch())
                            .count());
            if (last_status_hint_ms < 0 || wall_now - last_status_hint_ms >= 250) {
                last_status_hint_ms = wall_now;
                std::function<void()> hint;
                {
                    std::lock_guard<std::mutex> lock(mu_);
                    hint = progress_hint_;
                }
                if (hint) hint();
            }
        }
        // Never mark more items Active than there are worker lanes: only this
        // thread dispatches, and workers decrement active_workers when done.
        {
            std::unique_lock<std::mutex> lock(work_mu);
            if (active_workers >= thread_count) {
                work_cv.wait_for(lock, std::chrono::milliseconds(50),
                                 [&]() { return active_workers < thread_count; });
                continue;
            }
        }
        std::string next;
        {
            std::lock_guard<std::mutex> lock(mu_);
            const int64_t now = now_ms();
            bool picked_pending_first = false;
            for (int pass = 0; pass < 2 && next.empty(); ++pass) {
                for (auto& kv : items_) {
                    Item& item = kv.second;
                    if (!item_ready(item, now)) continue;
                    const bool is_meta = item.meta_pending_restore || item.state == DlState::MetaPending;
                    if ((pass == 0) != is_meta) continue;
                    if (is_meta) {
                        // Metadata restore retry: pick quickly (out of backoff).
                        item.in_flight = true;
                        item.state = DlState::Active;
                        item.ts = unix_now();
                        next = kv.first;
                        picked_pending_first = pass == 0;
                        break;
                    }
                    if (pass == 0) continue;
                    item.in_flight = true;
                    item.state = DlState::Active;
                    item.reason.clear();
                    item.ts = unix_now();
                    next = kv.first;
                    break;
                }
            }
            (void)picked_pending_first;
        }
        if (next.empty()) {
            std::unique_lock<std::mutex> lock(work_mu);
            if (ready.empty() && active_workers == 0 && post_outstanding_.load() == 0) break;
            work_cv.wait_for(lock, std::chrono::milliseconds(10));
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
    // Drain the post pool: every fsync/verify/rename/EXIF/journal commit must
    // finish before run() returns. Queued jobs always run to completion.
    {
        std::lock_guard<std::mutex> lock(post_mu_);
        post_stop_ = true;
    }
    post_cv_.notify_all();
    for (std::thread& thread : post_threads_) {
        if (thread.joinable()) thread.join();
    }
    post_threads_.clear();
    post_outstanding_.store(0);
    stats.downloaded = downloaded.load();
    stats.skipped = skipped.load() + enum_skipped_;
    enum_skipped_ = 0;
    enum_skipped_rels_.clear();
    stats.failed = failed.load();
    stats.planned = planned.load();
    stats.quarantined = quarantined.load();
    stats.conflicts = conflicts.load();
    stats.bytes = bytes_used.load();
    stats.budget_hit = stats.budget_hit || budget_hit.load();
    stats.nospace = nospace.load();
    stats.cancelled = stats.cancelled || cancelled.load();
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
        if (it->second.state == DlState::PostProcessing) {
            set_err(err, "item is post-processing");
            return false;
        }
        if (it->second.in_flight) {
            set_err(err, "item is active");
            return false;
        }
        const bool metadata = it->second.meta_pending_restore ||
                (it->second.reason == "meta_restore_failed" && !it->second.meta_raw_sha.empty());
        it->second.meta_pending_restore = metadata;
        it->second.state = metadata ? DlState::MetaPending : DlState::Pending;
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
            if (kv.second.state == DlState::Failed || kv.second.state == DlState::Conflict ||
                kv.second.state == DlState::Quarantined) {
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
            case DlState::MetaPending: ++out.pending; break;
            case DlState::Active: ++out.active; break;
            case DlState::PostProcessing: ++out.post_processing; break;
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
            // t2: rel for local thumbnail decoding is the *landed* path relative
            // to the primary storage root (album: DCIM/Camera/x.jpg; mirror
            // fallback: DCIM/.mgs-mirror/DCIM/Camera/x.jpg). Derived from the
            // planned absolute path, so it is only set when it really sits
            // below storage_root; otherwise left empty (status_server also
            // validates it before serializing on loopback /status).
            std::string local = item.local;
            RestoreLanding landing = RestoreLanding::Mirror;
            if (local.empty()) {
                std::string planned;
                if (restore_landing_path(config_.local_root, config_.album_root, item.rel,
                                         config_.album_allowed, &planned, &landing)) {
                    local = planned;
                }
            }
            const std::string storage = dav::normalize_root(config_.storage_root);
            if (!local.empty() && !storage.empty() && local.size() > storage.size() &&
                local.compare(0, storage.size(), storage) == 0 &&
                local[storage.size()] == '/') {
                view.rel = local.substr(storage.size() + 1);
            }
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
    // t7: the 32-row window must show work that still needs attention, not
    // let a streak of finished downloads evict the active/pending/failed rows.
    // Deterministic order: active; failed/conflict/quarantined;
    // pending/planned; post_processing; done/skip. Within a priority newest
    // first, then path_hash/name/reason so the window is reproducible.
    auto priority = [](DlState state) {
        switch (state) {
            case DlState::Active: return 0;
            case DlState::MetaPending: return 5;
            case DlState::Failed:
            case DlState::Conflict:
            case DlState::Quarantined: return 1;
            case DlState::Pending:
            case DlState::Planned: return 2;
            case DlState::PostProcessing: return 3;
            case DlState::Done:
            case DlState::Skip: return 4;
        }
        return 2;
    };
    const auto cmp = [&](const DlItemView& a, const DlItemView& b) {
        const int pa = priority(a.state);
        const int pb = priority(b.state);
        if (pa != pb) return pa < pb;
        if (a.updated_at != b.updated_at) return a.updated_at > b.updated_at;
        if (a.path_hash != b.path_hash) return a.path_hash < b.path_hash;
        if (a.name != b.name) return a.name < b.name;
        if (a.state != b.state) return a.state < b.state;
        return a.reason < b.reason;
    };
    // The status window only needs the first kDlMaxStatusItems rows. Selecting
    // them with nth_element + a small sort avoids moving/sorting the whole
    // 10k-row queue on every 250 ms publish.
    const size_t cap = out.size() < static_cast<size_t>(kDlMaxStatusItems)
                               ? out.size()
                               : static_cast<size_t>(kDlMaxStatusItems);
    if (out.size() > cap) {
        std::nth_element(out.begin(), out.begin() + static_cast<std::ptrdiff_t>(cap), out.end(),
                         cmp);
        out.resize(cap);
    }
    std::sort(out.begin(), out.end(), cmp);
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
        bool transferring = post_outstanding_.load() > 0;
        for (const auto& kv : items_) {
            const Item& item = kv.second;
            live += item.live;
            if (item.in_flight || item.state == DlState::Active ||
                item.state == DlState::PostProcessing || item.state == DlState::MetaPending) {
                transferring = true;
            }
        }
        const int64_t now = now_ms();
        if (!transferring) {
            // t5: idle means no active GET and no post-processing work. Report
            // 0 immediately instead of leaving the last window's rate visible
            // until another >=500 ms sample happens to observe no delta.
            speed_at_ms_ = now;
            speed_bytes_ = bytes_done_;
            speed_bps_ = 0;
            out.speed_bps = 0;
        } else {
            out.speed_bps = sample_speed_locked(now, bytes_done_ + live);
        }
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
                                 JournalHash* journal, WifiCheck* wifi)
    : queue_(std::move(config), dav, fs, sleeper, meta_hook, journal), wifi_(wifi) {
    run_on_start_ = queue_.config().run_on_start;
    enumerate_on_cycle_ = queue_.config().enumerate_on_cycle;
    // OS4 t9: snapshot the immutable self-drive settings from the queue config.
    self_drive_enabled_ = queue_.config().self_drive_enabled;
    self_drive_auto_download_ = queue_.config().self_drive_auto_download;
    self_drive_interval_ms_ =
            download_self_drive_normalize_interval(queue_.config().self_drive_interval_ms);
    self_drive_foreground_ = queue_.config().self_drive_foreground;
    self_drive_plugged_ = queue_.config().self_drive_plugged;
    self_drive_initial_run_on_start_ = queue_.config().run_on_start;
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
    // OS4 t9: publish the loaded download.snap/pending snapshot once before any
    // worker wake or self-drive tick, so /status has a real download section
    // from startup (no fabricated bytes/active rows). Sinks are set before
    // start() by the engine and by the host tests.
    publish();
    {
        std::lock_guard<std::mutex> lock(mu_);
        busy_ = false;
        first_ = run_on_start_;
        wake_ = run_on_start_;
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
    // OS4 t9: stop the self-drive timer first and join it, so a stop request
    // can never leave a detached timer that fires after the service is gone.
    self_drive_stop_.store(true);
    self_drive_cv_.notify_all();
    if (self_drive_thread_.joinable()) self_drive_thread_.join();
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

void DownloadService::pause() {
    queue_.pause();
    // Wake a service that is waiting for a retry next_at so the pause takes
    // effect before the timer fires; the loop will not enumerate while paused.
    trigger_now();
}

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
    {
        std::lock_guard<std::mutex> lock(mu_);
        log_ = log;
    }
    queue_.set_log(std::move(log));
}

// ---- OS4 t9: self-drive timer (startup resume + periodic ticks) ----

void DownloadService::start_self_drive() {
    std::lock_guard<std::mutex> lock(self_drive_mu_);
    if (self_drive_thread_.joinable()) return;  // idempotent, never two timers
    if (!running()) return;
    self_drive_stop_.store(false);
    self_drive_thread_ = std::thread([this]() { self_drive_loop(); });
}

bool DownloadService::self_drive_running() const {
    std::lock_guard<std::mutex> lock(self_drive_mu_);
    return self_drive_thread_.joinable();
}

DownloadSelfDrivePolicy DownloadService::self_drive_policy() const {
    DownloadSelfDrivePolicy policy;
    policy.service_present = true;
    policy.sentinel = queue_.safe_lock_present();
    policy.download_enabled = self_drive_enabled_;
    policy.auto_download = self_drive_auto_download_;
    policy.dry_run = queue_.config().dry_run;
    // download_album_mapping(guard): mode=album AND allow_album. The engine
    // resolves both into album_allowed/landing; require both to agree.
    policy.album_allowed =
            queue_.config().album_allowed && queue_.config().landing == RestoreLanding::Album;
    policy.paused = queue_.paused();
    policy.wifi_up = wifi_ != nullptr && wifi_->wifi_up();
    policy.foreground = self_drive_foreground_;
    policy.plugged = self_drive_plugged_;
    return policy;
}

void DownloadService::log_self_drive(const std::string& line) {
    std::function<void(const std::string&)> log;
    {
        std::lock_guard<std::mutex> lock(mu_);
        log = log_;
    }
    if (log) log(line);
}

void DownloadService::self_drive_loop() {
    bool first = true;
    for (;;) {
        if (self_drive_stop_.load() || stop_.load()) return;
        const DownloadSelfDriveGate gate = download_self_drive_gate(self_drive_policy());
        const std::string interval = std::to_string(self_drive_interval_ms_);
        if (gate == DownloadSelfDriveGate::Allow) {
            if (self_drive_stop_.load() || stop_.load()) return;
            // Trigger and skip lines are the t9/t10 log contract: no paths, no
            // credentials, no remote names.
            log_self_drive(std::string("event=download_self_drive reason=") +
                           (first ? "resume" : "periodic") + " interval_ms=" + interval);
            // run_on_start already woke the worker for this startup instant
            // (the legacy manual entry); do not queue a duplicate cycle, but
            // keep periodic ticks armed. With the default run_on_start=false
            // the resume tick is the startup trigger.
            if (!(first && self_drive_initial_run_on_start_)) trigger_now();
        } else {
            log_self_drive(std::string("event=download_self_drive_skip reason=") +
                           download_self_drive_reason(gate));
        }
        first = false;
        std::unique_lock<std::mutex> lock(self_drive_mu_);
        // One wait per interval: no busy loop. stop()/stop_ wake it at once.
        if (self_drive_cv_.wait_for(lock, std::chrono::milliseconds(self_drive_interval_ms_),
                                    [this]() { return self_drive_stop_.load() || stop_.load(); })) {
            return;
        }
    }
}

void DownloadService::publish() {
    std::lock_guard<std::mutex> publish_lock(publish_mu_);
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
    const bool test_clock = static_cast<bool>(queue_.config().clock_ms);
    // True while this wake cycle may start another batch on its own: either a
    // per-batch budget left ready work behind, or only backoff items remain and
    // the loop is waiting for their next_at. Cleared by pause/cancel/stop/
    // SAFE_LOCK/no-space/fatal errors and by a budget hit that made no progress.
    bool auto_continue = false;
    for (;;) {
        bool enumerate_now = false;
        {
            std::unique_lock<std::mutex> lock(mu_);
            for (;;) {
                if (stop_.load()) return;
                if (wake_) break;
                if (auto_continue) {
                    int ready_now = 0;
                    int64_t wait_ms = 0;
                    if (queue_.pending_schedule(&ready_now, &wait_ms)) {
                        if (ready_now > 0) break;
                        if (wait_ms < 0) wait_ms = 0;
                        // Wait for the earliest retry next_at or a new trigger.
                        // Production sleeps the full deadline; an injected test
                        // clock is not driven by steady time, so re-check it in
                        // short slices instead of busy-spinning.
                        int64_t slice = (test_clock && wait_ms > 50) ? 50 : wait_ms;
                        if (slice < 1) slice = 1;
                        cv_.wait_for(lock, std::chrono::milliseconds(slice),
                                     [&]() { return stop_.load() || wake_; });
                        continue;
                    }
                    auto_continue = false;
                }
                cv_.wait(lock, [&]() { return stop_.load() || wake_; });
            }
            if (stop_.load()) return;
            const bool from_wake = wake_;
            wake_ = false;
            if (from_wake) run_on_start_ = false;
            // Auto-continuation batches never enumerate; only an external
            // wake/trigger (or run_on_start) starts a new enumeration cycle.
            enumerate_now = from_wake && enumerate_on_cycle_ && !queue_.paused();
            busy_ = true;
        }
        bool clean_end = true;
        for (;;) {
            DownloadStats stats;
            if (enumerate_now) {
                queue_.enumerate(&cancel_, &stats);
                enumerate_now = false;
            }
            int ignored_ready = 0;
            int pending_before = 0;
            int64_t ignored_wait = 0;
            queue_.pending_schedule(&ignored_ready, &ignored_wait, &pending_before);
            const uint64_t work_before = queue_.work_sequence();
            stats = queue_.run(&cancel_);
            publish();
            if (stop_.load() || cancel_.load() || queue_.paused() || stats.paused ||
                stats.safe_lock || queue_.safe_lock_present() || stats.nospace ||
                stats.cancelled || !stats.err.empty()) {
                clean_end = false;
                break;
            }
            int ready_after = 0;
            int pending_after = 0;
            int64_t wait_ms = 0;
            const bool has_pending =
                    queue_.pending_schedule(&ready_after, &wait_ms, &pending_after);
            // Auto-continue only when this batch left ready work AND actually
            // moved items out of Pending. Comparing pending totals (not ready
            // counts) stays correct when backoff items mature while the batch
            // runs, and the progress check keeps a permanently over-budget file
            // (size > max_bytes, rejected every batch as "budget") from
            // spinning forever: that case waits for a new trigger. Backoff-only
            // remainders fall through with clean_end, and the outer wait sleeps
            // until their next_at.
            const bool made_progress =
                    pending_after < pending_before || queue_.work_sequence() > work_before;
            if (has_pending && ready_after > 0 && made_progress) {
                continue;
            }
            if (ready_after > 0) clean_end = false;
            break;
        }
        {
            std::lock_guard<std::mutex> lock(mu_);
            busy_ = false;
        }
        idle_cv_.notify_all();
        auto_continue = clean_end;
    }
}

}  // namespace mgs
