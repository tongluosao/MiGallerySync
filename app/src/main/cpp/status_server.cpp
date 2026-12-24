#include "status_server.h"

#include <algorithm>
#include <cctype>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <exception>
#include <random>
#include <thread>

#include "dav.h"
#include "guard.h"
#include "json_lite.h"

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#else
#include <arpa/inet.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <unistd.h>
#endif

namespace mgs {
namespace {

const char* status_text(int status) {
    switch (status) {
        case 200: return "OK";
        case 400: return "Bad Request";
        case 401: return "Unauthorized";
        case 403: return "Forbidden";
        case 404: return "Not Found";
        case 405: return "Method Not Allowed";
        case 409: return "Conflict";
        case 413: return "Payload Too Large";
        case 500: return "Internal Server Error";
        case 503: return "Service Unavailable";
        default: return "Error";
    }
}

void append_int(std::string& out, int64_t value) { out += std::to_string(value); }

std::string json_escape(const std::string& text) {
    std::string out;
    out.reserve(text.size() + 8);
    for (unsigned char c : text) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += static_cast<char>(c);
                }
        }
    }
    return out;
}

void append_json_string(std::string& out, const std::string& value) {
    out += '"';
    out += json_escape(value);
    out += '"';
}

void append_scan_json(std::string& out, const ScanStatus& scan) {
    out += "\"scan\":{\"state\":";
    append_json_string(out, scan.state);
    out += ",\"files\":";
    append_int(out, scan.files);
    out += ",\"queued\":";
    append_int(out, scan.queued);
    out += ",\"dup\":";
    append_int(out, scan.dup);
    out += ",\"errors\":";
    append_int(out, scan.errors);
    out += ",\"budget_hit\":";
    out += scan.budget_hit ? "true" : "false";
    out += ",\"updated_at\":";
    append_int(out, scan.updated_at);
    out += '}';
}

void append_queue_json(std::string& out, const QueueStatus& queue) {
    out += "\"queue\":{\"pending\":";
    append_int(out, queue.pending);
    out += ",\"uploading\":";
    append_int(out, queue.uploading);
    out += ",\"done\":";
    append_int(out, queue.done);
    out += ",\"failed\":";
    append_int(out, queue.failed);
    out += ",\"bytes_total\":";
    append_int(out, queue.bytes_total);
    out += ",\"bytes_sent\":";
    append_int(out, queue.bytes_sent);
    out += ",\"updated_at\":";
    append_int(out, queue.updated_at);
    out += '}';
}

// v2 upload progress block. Deliberately the SAME key names as "download"
// (running/queued/done/failed/skipped/bytes_done/bytes_total/speed_bps), so the
// App can drive both lanes with one progress component. Additive only: "queue"
// keeps its v1 keys untouched for older readers.
void append_upload_json(std::string& out, const QueueStatus& queue) {
    out += "\"upload\":{\"running\":";
    append_int(out, queue.uploading);
    out += ",\"queued\":";
    append_int(out, queue.pending);
    // "done" here excludes "skipped" (already in the cloud) so the two counters
    // do not double count; QueueStatus::done keeps the v1 ok+skip total.
    int done = queue.done - queue.skipped;
    if (done < 0) done = 0;
    out += ",\"done\":";
    append_int(out, done);
    out += ",\"failed\":";
    append_int(out, queue.failed);
    out += ",\"skipped\":";
    append_int(out, queue.skipped);
    out += ",\"bytes_done\":";
    append_int(out, queue.bytes_done);
    out += ",\"bytes_total\":";
    append_int(out, queue.bytes_total);
    out += ",\"speed_bps\":";
    append_int(out, queue.speed_bps);
    out += ",\"post_processing\":";
    append_int(out, queue.post_processing);
    out += '}';
}

void append_webdav_json(std::string& out, const WebdavStatus& webdav) {
    out += "\"webdav\":{\"reachable\":";
    out += webdav.reachable ? "true" : "false";
    out += ",\"quota_used\":";
    append_int(out, webdav.quota_used);
    out += ",\"quota_available\":";
    append_int(out, webdav.quota_available);
    out += ",\"last_ok_at\":";
    append_int(out, webdav.last_ok_at);
    out += ",\"last_error\":";
    append_json_string(out, webdav.last_error);
    out += '}';
}

void append_restore_json(std::string& out, const RestoreStatus& restore) {
    out += "\"restore\":{\"dry_run\":";
    out += restore.dry_run ? "true" : "false";
    out += ",\"count\":";
    append_int(out, restore.count);
    out += ",\"skipped\":";
    append_int(out, restore.skipped);
    out += ",\"conflicts\":";
    append_int(out, restore.conflicts);
    out += ",\"failed\":";
    append_int(out, restore.failed);
    out += ",\"updated_at\":";
    append_int(out, restore.updated_at);
    out += ",\"restored\":[";
    const size_t limit = restore.items.size() < kMaxRestoredPaths ? restore.items.size()
                                                                  : kMaxRestoredPaths;
    for (size_t i = 0; i < limit; ++i) {
        const RestoredPathStatus& item = restore.items[i];
        if (i) out += ',';
        out += "{\"path\":";
        append_json_string(out, item.path);
        out += ",\"path_hash\":";
        append_json_string(out, item.path_hash);
        out += ",\"size\":";
        append_int(out, item.size);
        out += ",\"at\":";
        append_int(out, item.at);
        out += '}';
    }
    out += "]}";
}

std::string transfer_item_json(const TransferItemStatus& item) {
    std::string out = "{\"dir\":";
    append_json_string(out, item.dir);
    out += ",\"path_hash\":";
    append_json_string(out, item.path_hash);
    out += ",\"state\":";
    append_json_string(out, item.state);
    // v2: display name (basename only). Re-derived here so no caller can leak a
    // full path into the wire format even by mistake; omitted when empty so an
    // engine without names stays byte-compatible with v1 readers.
    const std::string name = dav::path_basename(item.name);
    if (!name.empty()) {
        out += ",\"name\":";
        append_json_string(out, name);
    }
    // t2: local thumbnail path hint (loopback /status only; validated, never
    // derived from untrusted log data). Omitted when empty or unsafe.
    if (!item.rel.empty() && status_rel_ok(item.rel)) {
        out += ",\"rel\":";
        append_json_string(out, item.rel);
    }
    out += ",\"size\":";
    append_int(out, item.size);
    out += ",\"bytes\":";
    append_int(out, item.bytes);
    out += ",\"attempts\":";
    append_int(out, item.attempts);
    out += ",\"reason\":";
    append_json_string(out, item.reason);
    out += ",\"updated_at\":";
    append_int(out, item.updated_at);
    out += '}';
    return out;
}

std::string item_json(const QueueItemStatus& item) {
    std::string out = "{\"path_hash\":";
    append_json_string(out, item.path_hash);
    out += ",\"state\":";
    append_json_string(out, item.state);
    out += ",\"size\":";
    append_int(out, item.size);
    out += ",\"sent\":";
    append_int(out, item.sent);
    out += ",\"attempts\":";
    append_int(out, item.attempts);
    out += ",\"next_at\":";
    append_int(out, item.next_at);
    out += ",\"error\":";
    append_json_string(out, item.error);
    out += ",\"updated_at\":";
    append_int(out, item.updated_at);
    out += '}';
    return out;
}

// Content-Length of a request head, 0 when absent or malformed (the caller
// treats a malformed header as "no body" and the route rejects it when a body
// is required).
size_t content_length(const std::string& raw, size_t head_end) {
    const std::string head = raw.substr(0, head_end);
    const std::string name = "content-length:";
    size_t pos = 0;
    while (pos < head.size()) {
        const size_t eol = head.find("\r\n", pos);
        const std::string line =
                eol == std::string::npos ? head.substr(pos) : head.substr(pos, eol - pos);
        if (line.size() > name.size()) {
            std::string lower;
            lower.reserve(name.size());
            for (size_t i = 0; i < name.size(); ++i) {
                lower += static_cast<char>(std::tolower(static_cast<unsigned char>(line[i])));
            }
            if (lower == name) {
                size_t value = 0;
                bool any = false;
                for (size_t i = name.size(); i < line.size(); ++i) {
                    const char c = line[i];
                    if (c == ' ' || c == '\t') continue;
                    if (c < '0' || c > '9') return 0;
                    any = true;
                    if (value > 100000ul) return 0;
                    value = value * 10 + static_cast<size_t>(c - '0');
                }
                return any ? value : 0;
            }
        }
        if (eol == std::string::npos) break;
        pos = eol + 2;
    }
    return 0;
}

// One request per connection: the head (8 KiB / 5 s) and, when advertised by a
// Content-Length, the body (kMaxControlBody / 5 s). An oversized body is left
// unread on purpose - the route answers 413 from the header alone, so a hostile
// client cannot make the server buffer megabytes.
//
// Invariant (F5): the moment the request is complete (head terminator seen and,
// for a body, Content-Length bytes buffered) the function returns immediately.
// It must never fall through to another blocking recv() - that would hold every
// GET /health, /status or /control response until SO_RCVTIMEO (5 s) elapsed,
// which on device showed up as a fixed ~5.4 s latency and blew the App client's
// 1.2 s read timeout.
bool read_request(ServerSocket& socket, int fd, std::string* raw) {
    char buffer[1024];
    const auto deadline =
            std::chrono::steady_clock::now() + std::chrono::milliseconds(kStatusRequestTimeoutMs);
    size_t head_end = std::string::npos;
    size_t want = 0;
    while (raw->size() <= kMaxRequestHead + kMaxControlBody) {
        if (head_end == std::string::npos) {
            const size_t found = raw->find("\r\n\r\n");
            if (found != std::string::npos) {
                head_end = found + 4;
                want = content_length(*raw, head_end);
                if (want > kMaxControlBody) return true;  // route reports 413
            }
        }
        if (head_end != std::string::npos && raw->size() >= head_end + want) {
            return true;  // complete request: answer now, never wait for more input
        }
        if (std::chrono::steady_clock::now() > deadline) return !raw->empty();
        const int n = socket.read_some(fd, buffer, sizeof(buffer));
        if (n <= 0) return !raw->empty();
        raw->append(buffer, static_cast<size_t>(n));
    }
    return true;  // too large: parse_http_request reports TooLarge -> 400
}

}  // namespace

// ---------------------------------------------------------------------------
// StatusStore

void StatusStore::set_identity(int pid, int64_t started_at, const std::string& mode) {
    std::lock_guard<std::mutex> lock(mu_);
    pid_ = pid;
    started_at_ = started_at;
    mode_ = mode;
}

void StatusStore::set_engine_flags(bool safe_lock, bool config_present) {
    std::lock_guard<std::mutex> lock(mu_);
    safe_lock_ = safe_lock;
    config_present_ = config_present;
}

void StatusStore::set_journal(int64_t records, int64_t bytes) {
    std::lock_guard<std::mutex> lock(mu_);
    journal_records_ = records;
    journal_bytes_ = bytes;
}

void StatusStore::set_scan(const ScanStatus& scan) {
    std::lock_guard<std::mutex> lock(mu_);
    scan_ = scan;
    has_scan_ = true;
}

void StatusStore::set_scan_state(const std::string& state) {
    std::lock_guard<std::mutex> lock(mu_);
    scan_.state = state;
    scan_.updated_at = static_cast<int64_t>(time(nullptr));
    has_scan_ = true;
}

void StatusStore::clear_scan() {
    std::lock_guard<std::mutex> lock(mu_);
    has_scan_ = false;
    scan_ = ScanStatus{};
}

void StatusStore::set_queue_providers(QueueCountersFn counters, QueueItemsFn items) {
    std::lock_guard<std::mutex> lock(mu_);
    queue_counters_ = std::move(counters);
    queue_items_ = std::move(items);
    has_queue_ = static_cast<bool>(queue_counters_);
}

void StatusStore::clear_queue() {
    std::lock_guard<std::mutex> lock(mu_);
    has_queue_ = false;
    queue_counters_ = nullptr;
    queue_items_ = nullptr;
}

void StatusStore::set_webdav(const WebdavStatus& webdav) {
    std::lock_guard<std::mutex> lock(mu_);
    webdav_ = webdav;
    has_webdav_ = true;
}

void StatusStore::clear_webdav() {
    std::lock_guard<std::mutex> lock(mu_);
    has_webdav_ = false;
    webdav_ = WebdavStatus{};
}

void StatusStore::set_restore(const RestoreStatus& restore) {
    std::lock_guard<std::mutex> lock(mu_);
    restore_ = restore;
    if (restore_.items.size() > kMaxRestoredPaths) restore_.items.resize(kMaxRestoredPaths);
    has_restore_ = true;
}

void StatusStore::clear_restore() {
    std::lock_guard<std::mutex> lock(mu_);
    has_restore_ = false;
    restore_ = RestoreStatus{};
}

void StatusStore::set_p1a(const std::string& json) {
    std::lock_guard<std::mutex> lock(mu_);
    p1a_json_ = json;
    has_p1a_ = true;
}

void StatusStore::clear_p1a() {
    std::lock_guard<std::mutex> lock(mu_);
    has_p1a_ = false;
    p1a_json_.clear();
}

void StatusStore::set_p1c(const std::string& json) {
    std::lock_guard<std::mutex> lock(mu_);
    p1c_json_ = json;
    has_p1c_ = true;
}

void StatusStore::clear_p1c() {
    std::lock_guard<std::mutex> lock(mu_);
    has_p1c_ = false;
    p1c_json_.clear();
}

void StatusStore::set_download(const std::string& json) {
    std::lock_guard<std::mutex> lock(mu_);
    download_json_ = json;
    has_download_ = true;
}

void StatusStore::clear_download() {
    std::lock_guard<std::mutex> lock(mu_);
    has_download_ = false;
    download_json_.clear();
}

void StatusStore::set_download_items(std::vector<TransferItemStatus> items) {
    if (items.size() > kMaxItemsLimit) items.resize(kMaxItemsLimit);
    std::lock_guard<std::mutex> lock(mu_);
    download_items_ = std::move(items);
}

void StatusStore::clear_download_items() {
    std::lock_guard<std::mutex> lock(mu_);
    download_items_.clear();
}

void StatusStore::set_p25(const std::string& json) {
    std::lock_guard<std::mutex> lock(mu_);
    p25_json_ = json;
    has_p25_ = true;
}

void StatusStore::clear_p25() {
    std::lock_guard<std::mutex> lock(mu_);
    has_p25_ = false;
    p25_json_.clear();
}

void StatusStore::set_p26(const std::string& json) {
    std::lock_guard<std::mutex> lock(mu_);
    p26_json_ = json;
    has_p26_ = true;
}

void StatusStore::clear_p26() {
    std::lock_guard<std::mutex> lock(mu_);
    has_p26_ = false;
    p26_json_.clear();
}

void StatusStore::set_slim(const std::string& json) {
    std::lock_guard<std::mutex> lock(mu_);
    slim_json_ = json;
    has_slim_ = true;
}

void StatusStore::clear_slim() {
    std::lock_guard<std::mutex> lock(mu_);
    has_slim_ = false;
    slim_json_.clear();
}

void StatusStore::set_meta(const std::string& json) {
    std::lock_guard<std::mutex> lock(mu_);
    meta_json_ = json;
    has_meta_ = true;
}

void StatusStore::clear_meta() {
    std::lock_guard<std::mutex> lock(mu_);
    has_meta_ = false;
    meta_json_.clear();
}

void StatusStore::set_preview_provider(std::function<std::string()> provider) {
    std::lock_guard<std::mutex> lock(mu_);
    preview_provider_ = std::move(provider);
}

void StatusStore::set_meta_provider(std::function<std::string()> provider) {
    std::lock_guard<std::mutex> lock(mu_);
    meta_provider_ = std::move(provider);
}

StatusStore::Snapshot StatusStore::snapshot() const {
    Snapshot snap;
    QueueCountersFn counters;
    std::function<std::string()> meta_provider, preview_provider;
    {
        std::lock_guard<std::mutex> lock(mu_);
        snap.pid = pid_;
        snap.started_at = started_at_;
        snap.mode = mode_;
        snap.safe_lock = safe_lock_;
        snap.config_present = config_present_;
        snap.journal_records = journal_records_;
        snap.journal_bytes = journal_bytes_;
        snap.has_scan = has_scan_;
        snap.scan = scan_;
        snap.has_webdav = has_webdav_;
        snap.webdav = webdav_;
        snap.has_restore = has_restore_;
        snap.restore = restore_;
        snap.has_p1a = has_p1a_;
        snap.p1a_json = p1a_json_;
        snap.has_p1c = has_p1c_;
        snap.p1c_json = p1c_json_;
        snap.has_download = has_download_;
        snap.download_json = download_json_;
        snap.download_items = download_items_;
        snap.has_p25 = has_p25_;
        snap.p25_json = p25_json_;
        snap.has_p26 = has_p26_;
        snap.p26_json = p26_json_;
        snap.has_slim = has_slim_;
        snap.slim_json = slim_json_;
        snap.has_meta = has_meta_;
        snap.meta_json = meta_json_;
        meta_provider = meta_provider_;
        preview_provider = preview_provider_;
        counters = queue_counters_;
    }
    if (preview_provider) snap.preview_json = preview_provider();
    if (meta_provider) {
        std::string live = meta_provider();
        if (!live.empty()) {
            snap.has_meta = true;
            snap.meta_json = std::move(live);
        }
    }
    if (counters) {
        QueueStatus queue;
        if (counters(&queue)) {
            snap.has_queue = true;
            snap.queue = queue;
        }
    }
    return snap;
}

std::vector<QueueItemStatus> StatusStore::queue_items() const {
    QueueItemsFn items;
    {
        std::lock_guard<std::mutex> lock(mu_);
        items = queue_items_;
    }
    if (!items) return {};
    return items();
}

bool StatusStore::has_queue() const {
    std::lock_guard<std::mutex> lock(mu_);
    return has_queue_;
}

// ---------------------------------------------------------------------------
// Journal stats

JournalStats read_journal_stats(const std::string& data_dir) {
    JournalStats stats;
    const std::string path = data_dir + "/journal.log";
    std::FILE* file = std::fopen(path.c_str(), "rb");
    if (!file) return stats;
    char buffer[64 * 1024];
    size_t n = 0;
    while ((n = std::fread(buffer, 1, sizeof(buffer), file)) > 0) {
        stats.bytes += static_cast<int64_t>(n);
        for (size_t i = 0; i < n; ++i) {
            if (buffer[i] == '\n') ++stats.records;
        }
    }
    std::fclose(file);
    return stats;
}

// ---------------------------------------------------------------------------
// HTTP

HttpParseResult parse_http_request(const std::string& raw, HttpRequest* out) {
    if (!out) return HttpParseResult::BadRequest;
    *out = HttpRequest{};
    if (raw.size() > kMaxRequestHead) return HttpParseResult::TooLarge;
    if (raw.find('\0') != std::string::npos) return HttpParseResult::BadRequest;

    const size_t head_end = raw.find("\r\n\r\n");
    if (head_end == std::string::npos) return HttpParseResult::BadRequest;

    const std::string head = raw.substr(0, head_end);
    size_t pos = 0;
    bool first = true;
    while (pos <= head.size()) {
        const size_t eol = head.find("\r\n", pos);
        const std::string line =
                eol == std::string::npos ? head.substr(pos) : head.substr(pos, eol - pos);
        if (first) {
            first = false;
            const size_t sp1 = line.find(' ');
            if (sp1 == std::string::npos || sp1 == 0) return HttpParseResult::BadRequest;
            const size_t sp2 = line.find(' ', sp1 + 1);
            if (sp2 == std::string::npos || sp2 == sp1 + 1) return HttpParseResult::BadRequest;
            const std::string version = line.substr(sp2 + 1);
            if (version != "HTTP/1.1" && version != "HTTP/1.0") return HttpParseResult::BadRequest;
            out->method = line.substr(0, sp1);
            out->target = line.substr(sp1 + 1, sp2 - sp1 - 1);
            if (out->method.empty() || out->method.size() > 16) return HttpParseResult::BadRequest;
            for (unsigned char c : out->method) {
                if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'))) {
                    return HttpParseResult::BadRequest;
                }
            }
            if (out->target.empty() || out->target[0] != '/') return HttpParseResult::BadRequest;
            const size_t q = out->target.find('?');
            out->path = q == std::string::npos ? out->target : out->target.substr(0, q);
            out->query = q == std::string::npos ? "" : out->target.substr(q + 1);
        } else if (!line.empty()) {
            const size_t colon = line.find(':');
            if (colon == std::string::npos || colon == 0) return HttpParseResult::BadRequest;
            for (size_t i = 0; i < colon; ++i) {
                const unsigned char c = static_cast<unsigned char>(line[i]);
                if (c <= 0x20 || c >= 0x7f) return HttpParseResult::BadRequest;
            }
            for (size_t i = colon + 1; i < line.size(); ++i) {
                const unsigned char c = static_cast<unsigned char>(line[i]);
                if (c < 0x20 && c != '\t') return HttpParseResult::BadRequest;
            }
        }
        if (eol == std::string::npos) break;
        pos = eol + 2;
    }
    return first ? HttpParseResult::BadRequest : HttpParseResult::Ok;
}

std::string build_http_response(int status, const std::string& body_in) {
    std::string body = body_in;
    if (body.size() > kMaxResponseBytes) {
        status = 500;
        body = "{\"error\":\"internal\"}";
    }
    std::string out = "HTTP/1.1 ";
    out += std::to_string(status);
    out += ' ';
    out += status_text(status);
    out += "\r\nContent-Type: application/json\r\nCache-Control: no-store\r\n"
           "Connection: close\r\nContent-Length: ";
    out += std::to_string(body.size());
    out += "\r\n\r\n";
    out += body;
    return out;
}

std::string build_error_json(const char* code) {
    std::string out = "{\"error\":";
    append_json_string(out, code ? code : "internal");
    out += '}';
    return out;
}

std::string build_health_json(const StatusStore::Snapshot& snapshot, int64_t now_s) {
    int64_t uptime = snapshot.started_at > 0 && now_s > snapshot.started_at
                             ? now_s - snapshot.started_at
                             : 0;
    std::string out = "{\"engine\":\"mgs-native\",\"api\":";
    append_int(out, kStatusApi);
    out += ",\"pid\":";
    append_int(out, snapshot.pid);
    out += ",\"uptime_s\":";
    append_int(out, uptime);
    out += ",\"mode\":";
    append_json_string(out, snapshot.mode);
    out += '}';
    return out;
}

std::string build_status_json(const StatusStore::Snapshot& snapshot,
                              const std::vector<TransferItemStatus>& items) {
    std::string out = "{\"engine\":\"mgs-native\",\"api\":";
    append_int(out, kStatusApi);
    out += ",\"pid\":";
    append_int(out, snapshot.pid);
    out += ",\"started_at\":";
    append_int(out, snapshot.started_at);
    out += ",\"mode\":";
    append_json_string(out, snapshot.mode);
    out += ",\"safe_lock\":";
    out += snapshot.safe_lock ? "true" : "false";
    out += ",\"config_present\":";
    out += snapshot.config_present ? "true" : "false";
    // Always present: 0/0 means "no journal yet", not an error.
    out += ",\"journal\":{\"records\":";
    append_int(out, snapshot.journal_records);
    out += ",\"bytes\":";
    append_int(out, snapshot.journal_bytes);
    out += '}';
    if (snapshot.has_scan) {
        out += ',';
        append_scan_json(out, snapshot.scan);
    }
    if (snapshot.has_queue) {
        out += ',';
        append_queue_json(out, snapshot.queue);
        out += ',';
        append_upload_json(out, snapshot.queue);
    }
    if (snapshot.has_webdav) {
        out += ',';
        append_webdav_json(out, snapshot.webdav);
    }
    if (snapshot.has_restore) {
        out += ',';
        append_restore_json(out, snapshot.restore);
    }
    out += ",\"patch\":{\"synced_count\":";
    append_int(out, snapshot.patch_synced_count);
    out += ",\"cloud_space_used\":";
    append_int(out, snapshot.patch_cloud_space_used);
    out += ",\"cloud_space_total\":";
    append_int(out, snapshot.patch_cloud_space_total);
    out += '}';  // close "patch"
    // v2: merged upload+download rows (hashed paths only). Always present, so a
    // reader can tell "no transfers" from "old engine".
    out += ",\"items\":";
    out += build_items_json(items);
    if (snapshot.has_p1a) {
        out += ",\"p1a\":";
        out += snapshot.p1a_json;
    }
    if (snapshot.has_p1c) {
        out += ",\"p1c\":";
        out += snapshot.p1c_json;
    }
    if (snapshot.has_download) {
        out += ",\"download\":";
        out += snapshot.download_json;
    }
    // OS4 P2.5/P2.6: read-only module summaries. Always additive: a v1 reader
    // ignores them, and a disabled module still reports enabled=false.
    if (snapshot.has_p25) {
        out += ",\"p25\":";
        out += snapshot.p25_json;
    }
    if (snapshot.has_p26) {
        out += ",\"p26\":";
        out += snapshot.p26_json;
    }
    // OS4 P2.8 slim: counters, byte totals and path hashes only.
    if (snapshot.has_slim) {
        out += ",\"slim\":";
        out += snapshot.slim_json;
    }
    // mgs-meta/2 counters: additive, no paths or credentials.
    if (!snapshot.preview_json.empty()) {
        out += ",\"mi_preview_guard\":";
        out += snapshot.preview_json;
    }
    if (snapshot.has_meta) {
        out += ",\"meta\":";
        out += snapshot.meta_json;
    }
    out += '}';
    return out;
}

std::string build_queue_json(const std::vector<QueueItemStatus>& items, size_t limit) {
    if (limit > static_cast<size_t>(kMaxQueueLimit)) limit = kMaxQueueLimit;
    std::vector<QueueItemStatus> ordered = items;
    std::stable_sort(ordered.begin(), ordered.end(),
                     [](const QueueItemStatus& a, const QueueItemStatus& b) {
                         return a.updated_at > b.updated_at;
                     });
    if (ordered.size() > limit) ordered.resize(limit);
    std::string body = "{\"items\":[";
    size_t used = 0;
    bool first = true;
    for (const QueueItemStatus& item : ordered) {
        const std::string encoded = item_json(item);
        // Keep room for the closing bracket and stay under the hard cap.
        if (body.size() + encoded.size() + 4 > kMaxResponseBytes) break;
        if (!first) body += ',';
        body += encoded;
        used += encoded.size();
        first = false;
    }
    (void)used;
    body += "]}";
    return body;
}

std::string build_items_json(const std::vector<TransferItemStatus>& items) {
    std::string body = "[";
    bool first = true;
    for (const TransferItemStatus& item : items) {
        const std::string encoded = transfer_item_json(item);
        if (body.size() + encoded.size() + 2 > kMaxResponseBytes) break;
        if (!first) body += ',';
        body += encoded;
        first = false;
    }
    body += ']';
    return body;
}

bool status_rel_ok(const std::string& rel) {
    if (rel.empty() || rel.size() > 512) return false;
    if (rel.front() == '/' || rel.back() == '/') return false;
    if (rel.compare(0, 5, "DCIM/") != 0) return false;
    // Strict UTF-8 validation plus control/backslash rejection, segment by
    // segment (no empty, "." or ".." components; no drive-relative tricks).
    size_t i = 0;
    while (i < rel.size()) {
        const size_t slash = rel.find('/', i);
        const size_t end = slash == std::string::npos ? rel.size() : slash;
        if (end == i) return false;
        if (end - i == 1 && rel[i] == '.') return false;
        if (end - i == 2 && rel[i] == '.' && rel[i + 1] == '.') return false;
        for (size_t k = i; k < end; ++k) {
            const unsigned char c = static_cast<unsigned char>(rel[k]);
            if (c == '\\' || c < 0x20 || c == 0x7f) return false;
            if (c < 0x80) continue;
            size_t need = 0;
            if ((c & 0xe0) == 0xc0) need = 1;
            else if ((c & 0xf0) == 0xe0) need = 2;
            else if ((c & 0xf8) == 0xf0) need = 3;
            else return false;
            if (k + need >= end) return false;
            for (size_t m = 1; m <= need; ++m) {
                if ((static_cast<unsigned char>(rel[k + m]) & 0xc0) != 0x80) return false;
            }
            k += need;
        }
        if (slash == std::string::npos) break;
        i = slash + 1;
    }
    return true;
}

std::vector<TransferItemStatus> merge_transfer_items(
        const std::vector<QueueItemStatus>& upload,
        const std::vector<TransferItemStatus>& download, size_t limit,
        bool include_rel) {
    // 0 means "no rows" (the caller distinguishes absent ?limit from limit=0);
    // the default is applied by the route, not here.
    if (limit == 0) return {};
    if (limit > kMaxItemsLimit) limit = kMaxItemsLimit;
    std::vector<TransferItemStatus> merged;
    merged.reserve(upload.size() + download.size());
    for (const QueueItemStatus& item : upload) {
        TransferItemStatus row;
        row.dir = "upload";
        row.path_hash = item.path_hash;
        row.state = item.state;
        row.name = item.name;
        row.size = item.size;
        row.bytes = item.sent;
        row.attempts = item.attempts;
        row.reason = item.error;
        row.updated_at = item.updated_at;
        if (include_rel) row.rel = item.rel;
        merged.push_back(std::move(row));
    }
    for (const TransferItemStatus& item : download) {
        TransferItemStatus row = item;
        if (row.dir != "upload") row.dir = "download";
        if (!include_rel) row.rel.clear();
        merged.push_back(std::move(row));
    }
    // t7: active/needs-attention rows first so finished uploads/downloads
    // cannot evict them from the /status window. Priority: active/uploading;
    // failed/conflict/quarantined; pending/retry/planned; post_processing;
    // done/skip/skipped. Within a priority deterministic: newest updated_at,
    // then dir, path_hash, name, state, reason. High limits sort the same way
    // before truncating.
    auto priority = [](const std::string& state) {
        if (state == "active" || state == "uploading") return 0;
        if (state == "failed" || state == "conflict" || state == "quarantined") return 1;
        if (state == "pending" || state == "retry" || state == "planned") return 2;
        if (state == "post_processing") return 3;
        if (state == "done" || state == "skip" || state == "skipped") return 4;
        return 2;
    };
    std::stable_sort(merged.begin(), merged.end(),
                     [&](const TransferItemStatus& a, const TransferItemStatus& b) {
                         const int pa = priority(a.state);
                         const int pb = priority(b.state);
                         if (pa != pb) return pa < pb;
                         if (a.updated_at != b.updated_at) return a.updated_at > b.updated_at;
                         if (a.dir != b.dir) return a.dir < b.dir;
                         if (a.path_hash != b.path_hash) return a.path_hash < b.path_hash;
                         if (a.name != b.name) return a.name < b.name;
                         if (a.state != b.state) return a.state < b.state;
                         return a.reason < b.reason;
                     });
    if (merged.size() > limit) merged.resize(limit);
    return merged;
}

int parse_queue_limit(const std::string& query) {
    size_t pos = 0;
    while (pos < query.size()) {
        const size_t amp = query.find('&', pos);
        const std::string pair = query.substr(pos, amp == std::string::npos ? std::string::npos
                                                                            : amp - pos);
        if (pair.rfind("limit=", 0) == 0) {
            const std::string value = pair.substr(6);
            if (value.empty()) return kDefaultQueueLimit;
            int64_t parsed = 0;
            for (char c : value) {
                if (c < '0' || c > '9') return kDefaultQueueLimit;
                parsed = parsed * 10 + (c - '0');
                if (parsed > 1000000) return kMaxQueueLimit;
            }
            if (parsed > kMaxQueueLimit) return kMaxQueueLimit;
            return static_cast<int>(parsed);
        }
        if (amp == std::string::npos) break;
        pos = amp + 1;
    }
    return kDefaultQueueLimit;
}

std::string path_hash8(const std::string& relative_path) {
    const std::string hex = dav::Sha256::hex_of(relative_path.data(), relative_path.size());
    return hex.substr(0, 8);
}

WebdavStatus make_webdav_status(bool reachable, bool quota_present, int64_t quota_used,
                                int64_t quota_available, int http_status, const char* error_code,
                                int64_t now_s) {
    WebdavStatus status;
    if (reachable) {
        // The server answered. Whether it advertises RFC 4331 quota is a
        // capability, not a health signal: QuotaAbsent keeps quota_* unknown
        // (-1) instead of turning the endpoint unreachable.
        status.reachable = true;
        status.quota_used = quota_present ? quota_used : -1;
        status.quota_available = quota_present ? quota_available : -1;
        status.last_ok_at = now_s;
        status.last_error.clear();
        return status;
    }
    status.reachable = false;
    status.quota_used = -1;
    status.quota_available = -1;
    if (error_code && *error_code) {
        status.last_error = error_code;
    } else if (http_status > 0) {
        status.last_error = "http_" + std::to_string(http_status);
    } else {
        status.last_error = "unreachable";
    }
    return status;
}

// ---------------------------------------------------------------------------
// control.token + POST /control

std::string control_token_path(const std::string& data_dir) {
    return data_dir + "/" + kControlTokenName;
}

std::string make_control_token() {
    unsigned char bytes[kControlTokenHex / 2] = {};
    std::random_device device;
    for (size_t i = 0; i < sizeof(bytes); ++i) {
        bytes[i] = static_cast<unsigned char>(device() & 0xffu);
    }
    // Some emulated devices return a constant from random_device. Mixing in the
    // clock keeps a restart from reusing a token an old UI session still holds.
    const uint64_t seed = static_cast<uint64_t>(time(nullptr)) ^
                          static_cast<uint64_t>(
                                  std::chrono::steady_clock::now().time_since_epoch().count());
    for (size_t i = 0; i < sizeof(bytes); ++i) {
        bytes[i] = static_cast<unsigned char>(bytes[i] ^
                                              static_cast<unsigned char>((seed >> ((i % 8) * 8)) & 0xffu));
    }
    static const char kHex[] = "0123456789abcdef";
    std::string out;
    out.reserve(kControlTokenHex);
    for (size_t i = 0; i < sizeof(bytes); ++i) {
        out += kHex[bytes[i] >> 4];
        out += kHex[bytes[i] & 0x0fu];
    }
    return out;
}

bool write_control_token(const std::string& data_dir, const std::string& token, std::string* err) {
    if (data_dir.empty()) {
        if (err) *err = "no_data_dir";
        return false;
    }
    if (token.size() != kControlTokenHex) {
        if (err) *err = "bad_token";
        return false;
    }
    const std::string path = control_token_path(data_dir);
    const std::string staged = path + ".new";
    std::FILE* file = std::fopen(staged.c_str(), "wb");
    if (!file) {
        if (err) *err = "token_open";
        return false;
    }
    const std::string body = token + "\n";
    const size_t wrote = std::fwrite(body.data(), 1, body.size(), file);
    const bool flushed = std::fflush(file) == 0;
    std::fclose(file);
    if (wrote != body.size() || !flushed) {
        std::remove(staged.c_str());
        if (err) *err = "token_write";
        return false;
    }
#ifndef _WIN32
    // 0600 before the rename: the final name never exists with looser bits.
    if (::chmod(staged.c_str(), 0600) != 0) {
        std::remove(staged.c_str());
        if (err) *err = "token_chmod";
        return false;
    }
#endif
#ifdef _WIN32
    // Host tests only: rename() cannot replace an existing file on Windows, so
    // dropping the old token first is the equivalent step. The device build uses
    // the atomic rename below.
    std::remove(path.c_str());
#endif
    if (std::rename(staged.c_str(), path.c_str()) != 0) {
        std::remove(staged.c_str());
        if (err) *err = "token_rename";
        return false;
    }
    return true;
}

bool ensure_control_token(const std::string& data_dir, std::string* token, std::string* err) {
    const std::string fresh = make_control_token();
    if (!write_control_token(data_dir, fresh, err)) return false;
    if (token) *token = fresh;
    return true;
}

bool control_token_matches(const std::string& expected, const std::string& provided) {
    if (expected.empty() || provided.empty()) return false;
    if (expected.size() != provided.size()) return false;
    unsigned char diff = 0;
    for (size_t i = 0; i < expected.size(); ++i) {
        diff = static_cast<unsigned char>(diff | (static_cast<unsigned char>(expected[i]) ^
                                                  static_cast<unsigned char>(provided[i])));
    }
    return diff == 0;
}

bool http_header_value(const std::string& raw, const std::string& name, std::string* value) {
    if (value) value->clear();
    const size_t head_end = raw.find("\r\n\r\n");
    if (head_end == std::string::npos) return false;
    size_t pos = 0;
    bool first_line = true;
    while (pos < head_end) {
        const size_t eol = raw.find("\r\n", pos);
        const size_t stop = eol == std::string::npos || eol > head_end ? head_end : eol;
        const std::string line = raw.substr(pos, stop - pos);
        if (first_line) {
            first_line = false;
        } else if (!line.empty()) {
            const size_t colon = line.find(':');
            if (colon != std::string::npos && colon == name.size()) {
                bool match = true;
                for (size_t i = 0; i < colon; ++i) {
                    const unsigned char a = static_cast<unsigned char>(line[i]);
                    const unsigned char b = static_cast<unsigned char>(name[i]);
                    if (std::tolower(a) != std::tolower(b)) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    size_t start = colon + 1;
                    while (start < line.size() && (line[start] == ' ' || line[start] == '\t')) {
                        ++start;
                    }
                    std::string out = line.substr(start);
                    while (!out.empty() &&
                           (out.back() == ' ' || out.back() == '\t' || out.back() == '\r')) {
                        out.pop_back();
                    }
                    if (value) *value = out;
                    return true;
                }
            }
        }
        if (eol == std::string::npos || eol >= head_end) break;
        pos = eol + 2;
    }
    return false;
}

namespace {

bool control_action_allowed(const std::string& action) {
    return action == "pause" || action == "resume" || action == "retry" ||
           action == "download_now" || action == "slim_now" || action == "restore_original" ||
           action == "meta_backfill" || action == "retry_upload" || action == "dismiss_upload";
}

// Absolute media path for restore_original: no relative segments, no doubled
// slashes, bounded length. The engine re-checks it against storage_root before
// touching anything.
bool control_path_ok(const std::string& path) {
    if (path.size() < 2 || path.size() > 1024) return false;
    if (path[0] != '/' || path.back() == '/') return false;
    if (path.find("/../") != std::string::npos) return false;
    if (path.size() >= 3 && path.compare(path.size() - 3, 3, "/..") == 0) return false;
    if (path.find("//") != std::string::npos) return false;
    return true;
}

// 8..64 lowercase hex chars, as produced by path_hash8 (longer is allowed so a
// future full-digest hash keeps working without a protocol break).
bool control_hash_ok(const std::string& hash) {
    if (hash.size() < 8 || hash.size() > 64) return false;
    for (char c : hash) {
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
    }
    return true;
}

std::string build_control_json(bool ok, const std::string& key, const std::string& value) {
    std::string out = "{\"ok\":";
    out += ok ? "true" : "false";
    out += ',';
    append_json_string(out, key);
    out += ':';
    append_json_string(out, value);
    out += '}';
    return out;
}

}  // namespace

std::string handle_control_request(const std::string& raw, const HttpRequest& request,
                                   const RequestContext& context) {
    (void)request;
    const size_t head_end = raw.find("\r\n\r\n");
    const std::string body = head_end == std::string::npos ? std::string() : raw.substr(head_end + 4);
    const auto reject = [&context](const char* code, const char* reason, int status) {
        if (!context.data_dir.empty()) {
            engine_log(context.data_dir.c_str(), "control_reject reason=%s code=%d", reason, status);
        }
        return build_http_response(status, build_error_json(code));
    };
    if (body.size() > kMaxControlBody) return reject("too_large", "too_large", 413);
    // Auth order matters: loopback first (never reveal whether a token exists),
    // then the disabled switch, then the token itself.
    if (!context.loopback) return reject("control_forbidden", "not_loopback", 403);
    if (context.control_token.empty()) return reject("control_disabled", "disabled", 403);
    std::string provided;
    http_header_value(raw, "x-mgs-token", &provided);
    if (!control_token_matches(context.control_token, provided)) {
        return reject("unauthorized", "unauthorized", 401);
    }
    if (body.empty()) return reject("bad_request", "no_body", 400);
    json::Value root;
    char err[128] = {};
    if (!json::parse(body.c_str(), body.size(), &root, err, sizeof(err)) || !root.is_object()) {
        return reject("bad_request", "bad_json", 400);
    }
    const json::Value* action = root.find("action");
    if (!action || !action->is_string() || !control_action_allowed(action->str)) {
        return reject("bad_action", "bad_action", 400);
    }
    ControlRequest control;
    control.action = action->str;
    const json::Value* hash = root.find("path_hash");
    if (hash) {
        if (!hash->is_string() || !control_hash_ok(hash->str)) {
            return reject("bad_path_hash", "bad_path_hash", 400);
        }
        control.path_hash = hash->str;
    }
    if (control.action == "retry_upload" || control.action == "dismiss_upload") {
        if (hash && control.path_hash.size() != 64)
            return reject("bad_path_hash", "invalid_upload_target", 400);
    } else if (control.action != "retry" && !control.path_hash.empty()) {
        return reject("bad_path_hash", "path_hash_without_retry", 400);
    }
    const json::Value* path = root.find("path");
    if (path) {
        if (!path->is_string() || !control_path_ok(path->str)) {
            return reject("bad_path", "bad_path", 400);
        }
        control.path = path->str;
    }
    if (control.action != "restore_original" && !control.path.empty()) {
        return reject("bad_path", "path_without_restore", 400);
    }
    if (control.action == "restore_original" && control.path.empty()) {
        return reject("bad_path", "path_required", 400);
    }
    if (!context.control) return reject("control_unavailable", "unavailable", 503);
    std::string reason;
    bool accepted = false;
    try {
        accepted = context.control(control, &reason);
    } catch (...) {
        accepted = false;
        reason = "internal";
    }
    if (!accepted) {
        std::string error = reason.empty() ? "rejected" : reason;
        if (!context.data_dir.empty()) {
            engine_log(context.data_dir.c_str(), "control_reject action=%s reason=%s code=409",
                       control.action.c_str(), error.c_str());
        }
        return build_http_response(409, build_control_json(false, "error", error));
    }
    if (!context.data_dir.empty()) {
        engine_log(context.data_dir.c_str(), "control_ok action=%s", control.action.c_str());
    }
    return build_http_response(200, build_control_json(true, "action", control.action));
}

std::string handle_http_request(const StatusStore& store, const std::string& raw, int64_t now_s,
                                const RequestContext& context) {
    try {
        HttpRequest request;
        const HttpParseResult parsed = parse_http_request(raw, &request);
        if (parsed != HttpParseResult::Ok) {
            return build_http_response(400, build_error_json("bad_request"));
        }
        if (request.path == "/control") {
            if (request.method != "POST") {
                return build_http_response(405, build_error_json("method_not_allowed"));
            }
            return handle_control_request(raw, request, context);
        }
        if (request.method != "GET") {
            return build_http_response(405, build_error_json("method_not_allowed"));
        }
        if (request.path == "/health") {
            return build_http_response(200, build_health_json(store.snapshot(), now_s));
        }
        if (request.path == "/status") {
            const StatusStore::Snapshot snap = store.snapshot();
            size_t limit = kDefaultItemsLimit;
            if (request.query.find("limit=") != std::string::npos) {
                limit = static_cast<size_t>(parse_queue_limit(request.query));
            }
            // t2: rel (local thumbnail path hint) is served ONLY to loopback
            // callers; remote /status requests never see it.
            const std::vector<TransferItemStatus> items =
                    merge_transfer_items(store.queue_items(), snap.download_items, limit,
                                         context.loopback);
            return build_http_response(200, build_status_json(snap, items));
        }
        if (request.path == "/queue") {
            const int limit = parse_queue_limit(request.query);
            return build_http_response(200, build_queue_json(store.queue_items(),
                                                             static_cast<size_t>(limit)));
        }
        return build_http_response(404, build_error_json("not_found"));
    } catch (...) {
        return build_http_response(500, build_error_json("internal"));
    }
}

// ---------------------------------------------------------------------------
// Listener

#ifdef _WIN32

namespace {
class UnsupportedServerSocket : public ServerSocket {
  public:
    int listen_loopback(int) override { return -1; }
    int accept_client(int) override { return -1; }
    int read_some(int, void*, size_t) override { return -1; }
    bool write_all(int, const void*, size_t) override { return false; }
    void close_fd(int) override {}
};
}  // namespace

std::shared_ptr<ServerSocket> make_posix_server_socket() {
    return std::make_shared<UnsupportedServerSocket>();
}

#else

namespace {
class PosixServerSocket : public ServerSocket {
  public:
    int listen_loopback(int port) override {
        const int fd = ::socket(AF_INET, SOCK_STREAM, 0);
        if (fd < 0) return -1;
        int one = 1;
        ::setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
        struct sockaddr_in addr {};
        addr.sin_family = AF_INET;
        addr.sin_port = htons(static_cast<uint16_t>(port));
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        if (::bind(fd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) != 0 ||
            ::listen(fd, 16) != 0) {
            ::close(fd);
            return -1;
        }
        return fd;
    }

    int accept_client(int listen_fd) override {
        for (;;) {
            const int fd = ::accept(listen_fd, nullptr, nullptr);
            if (fd < 0) {
                if (errno == EINTR) continue;
                return -1;
            }
            struct timeval tv {};
            tv.tv_sec = kStatusRequestTimeoutMs / 1000;
            tv.tv_usec = 0;
            ::setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
            ::setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
            return fd;
        }
    }

    int read_some(int fd, void* buf, size_t len) override {
        const ssize_t n = ::recv(fd, buf, len, 0);
        if (n <= 0) return -1;
        return static_cast<int>(n);
    }

    bool write_all(int fd, const void* buf, size_t len) override {
        const char* data = static_cast<const char*>(buf);
        size_t off = 0;
        while (off < len) {
            const ssize_t n = ::send(fd, data + off, len - off, 0);
            if (n <= 0) {
                if (n < 0 && errno == EINTR) continue;
                return false;
            }
            off += static_cast<size_t>(n);
        }
        return true;
    }

    void close_fd(int fd) override { ::close(fd); }

    // /control only ever authorizes a peer inside 127.0.0.0/8, whatever the
    // listen address or any proxy header claims.
    bool peer_is_loopback(int fd) override {
        struct sockaddr_in addr {};
        socklen_t len = sizeof(addr);
        if (::getpeername(fd, reinterpret_cast<struct sockaddr*>(&addr), &len) != 0) return false;
        if (addr.sin_family != AF_INET) return false;
        const uint32_t host = ntohl(static_cast<uint32_t>(addr.sin_addr.s_addr));
        return (host >> 24) == 127u;
    }
};
}  // namespace

std::shared_ptr<ServerSocket> make_posix_server_socket() {
    return std::make_shared<PosixServerSocket>();
}

#endif  // _WIN32

int bind_loopback_with_fallback(ServerSocket& socket, int base_port, int max_fallbacks,
                                const std::string& data_dir, std::string* err, int* bound_port) {
    if (bound_port) *bound_port = 0;
    if (base_port < 1024 || base_port > 65535) {
        if (err) *err = "port out of range";
        return -1;
    }
    if (max_fallbacks < 0) max_fallbacks = 0;
    for (int i = 0; i <= max_fallbacks; ++i) {
        const int port = base_port + i;
        if (port > 65535) break;
        const int fd = socket.listen_loopback(port);
        if (fd >= 0) {
            engine_log(data_dir.c_str(), "status_listen port=%d", port);
            if (bound_port) *bound_port = port;
            return fd;
        }
    }
    engine_log(data_dir.c_str(), "status_listen_failed port=%d", base_port);
    if (err) *err = "no free loopback port";
    return -1;
}

bool start_status_server(StatusStore* store, const StatusServerOptions& options,
                         std::shared_ptr<ServerSocket> socket, std::string* err,
                         int* bound_port) {
    if (!store) {
        if (err) *err = "no status store";
        return false;
    }
    if (!socket) socket = make_posix_server_socket();
    int chosen = 0;
    const int listen_fd = bind_loopback_with_fallback(*socket, options.port, options.max_fallbacks,
                                                      options.data_dir, err, &chosen);
    if (listen_fd < 0) return false;
    if (bound_port) *bound_port = chosen;

    // Control is opt-in per server: no handler keeps /control answering 403
    // control_disabled, exactly like a missing token file.
    RequestContext context;
    context.data_dir = options.data_dir;
    context.control = options.control;
    if (options.control) {
        std::string token;
        std::string token_err;
        if (ensure_control_token(options.data_dir, &token, &token_err)) {
            context.control_token = token;
            if (!options.data_dir.empty()) {
                engine_log(options.data_dir.c_str(), "control_listen token_file=%s",
                           kControlTokenName);
            }
        } else {
            // Never fatal: /status keeps working, /control stays closed.
            context.control = nullptr;
            if (!options.data_dir.empty()) {
                engine_log(options.data_dir.c_str(), "control_disabled reason=%s",
                           token_err.c_str());
            }
        }
    }
    std::thread([store, socket, listen_fd, context] {
        for (;;) {
            const int client = socket->accept_client(listen_fd);
            if (client < 0) {
                std::this_thread::sleep_for(std::chrono::milliseconds(10));
                continue;
            }
            std::string raw;
            read_request(*socket, client, &raw);
            if (!raw.empty()) {
                RequestContext per_request = context;
                per_request.loopback = socket->peer_is_loopback(client);
                const std::string response = handle_http_request(
                        *store, raw, static_cast<int64_t>(time(nullptr)), per_request);
                socket->write_all(client, response.data(), response.size());
            }
            socket->close_fd(client);
        }
    }).detach();
    return true;
}

}  // namespace mgs
