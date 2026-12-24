// M4 loopback status server (STATUS-API v2).
//
// JSON over HTTP/1.1 on 127.0.0.1. GET routes stay read-only; the single
// write route is POST /control, which requires a loopback peer AND the token
// file written at startup (<data_dir>/control.token, 0600). The transport is
// injectable (ServerSocket) and the HTTP/JSON layer is pure, so host tests
// exercise every route without a socket. No path, credential or URL ever
// reaches a response: items are identified by the first 8 hex chars of
// SHA-256(relative path). Nothing in a response echoes the control token.
//
// v2 is additive: every v1 key keeps its name and meaning, so a v1 reader
// still parses the payload; it sees api=2 and ignores the new items[] object.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace mgs {

constexpr int kStatusApi = 2;
// The api value v1 readers accept. /status is additive-only, so a v1 reader
// still gets every field it knows; the bump marks the new items[] object.
constexpr int kStatusApiV1 = 1;
constexpr int kDefaultStatusPort = 39217;
// Base port plus at most 9 fallbacks = 10 ports, matching the UI probe range
// 39217..39226 in STATUS-API v1 §1.
constexpr int kMaxStatusPortFallbacks = 9;
constexpr size_t kMaxRequestHead = 8 * 1024;
// 传输页按 limit=200 拉完整队列窗口；给 200 条 rel/name 留出余量，与
// NativeStatusClient.MAX_BYTES（512 KiB）保持一致。
constexpr size_t kMaxResponseBytes = 512 * 1024;
constexpr int kStatusRequestTimeoutMs = 5000;
constexpr int kDefaultQueueLimit = 50;
constexpr int kMaxQueueLimit = 200;
// /status items[]: recent upload+download entries, newest first.
constexpr size_t kDefaultItemsLimit = 32;
constexpr size_t kMaxItemsLimit = 200;
// POST /control is the only route with a body; keep it tiny on purpose.
constexpr size_t kMaxControlBody = 2048;
// control.token holds 16 random bytes as 32 lowercase hex chars + '\n'.
constexpr size_t kControlTokenHex = 32;
constexpr const char* kControlTokenName = "control.token";

struct ScanStatus {
    std::string state = "idle";  // idle|running|done|cancelled
    int files = 0;
    int queued = 0;
    int dup = 0;
    int errors = 0;
    bool budget_hit = false;
    int64_t updated_at = 0;  // unix seconds
};

struct QueueStatus {
    int pending = 0;
    int uploading = 0;
    int done = 0;
    int failed = 0;
    int64_t bytes_total = 0;
    int64_t bytes_sent = 0;
    int64_t updated_at = 0;
    // v2 upload progress block (top-level "upload"). skipped counts "already
    // present in the cloud" rows, bytes_done counts bytes confirmed on the wire
    // (live while a PUT streams), speed_bps is sampled engine-side. Kept here so
    // one provider call feeds both "queue" (v1 keys) and "upload" (v2 keys).
    int skipped = 0;
    int64_t bytes_done = 0;
    int64_t speed_bps = 0;
    // t2: uploads whose body reached 100% and that now wait for the server
    // response / verification on the background post pool. Excluded from
    // "running"/v1 "uploading"; their bytes are part of bytes_done.
    int post_processing = 0;
};

struct WebdavStatus {
    bool reachable = false;
    int64_t quota_used = -1;
    int64_t quota_available = -1;
    int64_t last_ok_at = 0;
    std::string last_error;  // short code only, never a URL or credential
};

// On-disk journal.log stats: complete lines ('\n') and file bytes. Missing
// file yields 0/0. Shared by mgs_native (fills /status) and host tests.
struct JournalStats {
    int64_t records = 0;
    int64_t bytes = 0;
};

JournalStats read_journal_stats(const std::string& data_dir);

// M6 v2: the most recent files this run restored to disk. The App feeds these
// paths to MediaScannerConnection.scanFile() so a restored photo shows up in
// the gallery immediately. They are device-local media paths (never URLs or
// credentials) and the only paths /status ever returns.
constexpr size_t kMaxRestoredPaths = 32;

struct RestoredPathStatus {
    std::string path;       // device-local absolute path
    std::string path_hash;  // SHA-256(remote relative path) first 8 hex chars
    int64_t size = 0;
    int64_t at = 0;         // unix seconds
};

struct RestoreStatus {
    bool dry_run = false;
    int count = 0;      // restored in this run
    int skipped = 0;    // already present / lost a rename race
    int conflicts = 0;  // existing target with a different size, never overwritten
    int failed = 0;
    int64_t updated_at = 0;
    std::vector<RestoredPathStatus> items;  // most recent first, capped
};

struct QueueItemStatus {
    std::string path_hash;  // SHA-256(relative path) first 8 hex chars
    std::string state;      // pending|uploading|done|failed|retry
    std::string name;       // basename only; "" when the engine has none
    // t2: POSIX relative path below storage_root (loopback /status only, for
    // local thumbnail decoding). Emitted only when status_rel_ok() passes.
    std::string rel;
    int64_t size = 0;
    int64_t sent = 0;
    int attempts = 0;
    int64_t next_at = 0;  // unix seconds; 0 when ready now
    std::string error;    // short code only
    int64_t updated_at = 0;
};

// One row of the v2 items[] array: an upload OR a download entry, already
// normalized by mgs_native (this header knows nothing about either queue).
// dir distinguishes the two lanes for the App's two-column progress page.
struct TransferItemStatus {
    std::string dir;        // "upload" | "download"
    std::string path_hash;  // SHA-256(relative path) first 8 hex chars
    // t2: POSIX relative path below storage_root; serialized ONLY when the
    // loopback /status caller asked for it and status_rel_ok() accepts it.
    // Never part of logs, journals or snapshots.
    std::string rel;
    std::string state;      // upload: pending|uploading|post_processing|retry|done|failed
                            // download: pending|active|post_processing|planned|done|skip|
                            //           conflict|failed|quarantined
    // Display name: the file's basename ONLY (never a path). Empty means "old
    // engine": the App then falls back to path_hash[:8]. Produced by
    // dav::path_basename() on the engine side and re-sanitized when serialized.
    std::string name;
    int64_t size = 0;
    int64_t bytes = 0;   // sent (upload) / downloaded (download)
    int attempts = 0;
    std::string reason;  // short code only, "" when none
    int64_t updated_at = 0;
};

// Aggregated engine state. Scanner pushes snapshots; the queue is exposed as
// pull providers so /status always reports live counters without the queue
// having to wake this thread on every event. Providers may be empty (the queue
// object is omitted from /status, as the contract requires).
class StatusStore {
  public:
    using QueueCountersFn = std::function<bool(QueueStatus*)>;
    using QueueItemsFn = std::function<std::vector<QueueItemStatus>()>;

    void set_identity(int pid, int64_t started_at, const std::string& mode);
    // Startup guard facts (SAFE_LOCK sentinel / config.json presence).
    void set_engine_flags(bool safe_lock, bool config_present);
    // On-disk journal.log stats; 0/0 when the file does not exist.
    void set_journal(int64_t records, int64_t bytes);
    void set_scan(const ScanStatus& scan);
    void set_scan_state(const std::string& state);
    void clear_scan();
    void set_queue_providers(QueueCountersFn counters, QueueItemsFn items);
    void clear_queue();
    void set_webdav(const WebdavStatus& webdav);
    void clear_webdav();
    void set_restore(const RestoreStatus& restore);
    void clear_restore();
    // P1a / P1c publish pre-serialized, read-only status objects (counters and
    // short codes only: no paths, no credentials). The objects are built by
    // p1a_status_json / trash_status_json in the event modules.
    void set_p1a(const std::string& json);
    void clear_p1a();
    void set_p1c(const std::string& json);
    void clear_p1c();
    // P1b: pre-serialized download queue status (counters + hashed items only,
    // built by download_status_json).
    void set_download(const std::string& json);
    void clear_download();
    // P1b items for the v2 merged items[] array (upload entries are pulled
    // through queue_items(); download entries are pushed here by mgs_native).
    void set_download_items(std::vector<TransferItemStatus> items);
    void clear_download_items();
    // OS4 P2.5 / P2.6: pre-serialized, read-only status objects built by
    // text_status_json / p26_status_json (counters and short codes only: no
    // paths, no text samples, no credentials).
    void set_p25(const std::string& json);
    void clear_p25();
    void set_p26(const std::string& json);
    void clear_p26();
    // OS4 P2.8: pre-serialized slim summary (slim_status_json: counters, byte
    // totals and 8-hex path hashes only - never a path, digest of a photo, or
    // credential).
    void set_slim(const std::string& json);
    void clear_slim();
    // mgs-meta/2 counters (no paths, credentials or digests of photos).
    void set_meta(const std::string& json);
    void clear_meta();
    // Live meta counters: when set, /status calls this provider on every
    // snapshot (after releasing the store lock), so backfill/upload/restore
    // updates are visible without waiting for an explicit publish call.
    void set_preview_provider(std::function<std::string()> provider);
    void set_meta_provider(std::function<std::string()> provider);

    struct Snapshot {
        int pid = 0;
        int64_t started_at = 0;
        std::string mode = "read_only";
        bool safe_lock = false;       // SAFE_LOCK sentinel present at startup
        bool config_present = false;  // config.json present at startup
        int64_t journal_records = 0;  // complete lines in journal.log
        int64_t journal_bytes = 0;    // size of journal.log in bytes
        bool has_scan = false;
        ScanStatus scan;
        bool has_queue = false;
        QueueStatus queue;
        bool has_webdav = false;
        WebdavStatus webdav;
        bool has_restore = false;
        RestoreStatus restore;
        bool has_p1a = false;
        std::string p1a_json;
        bool has_p1c = false;
        std::string p1c_json;
        bool has_download = false;
        std::string download_json;
        bool has_p25 = false;
        std::string p25_json;
        bool has_p26 = false;
        std::string p26_json;
        bool has_slim = false;
        std::string slim_json;
        bool has_meta = false;
        std::string meta_json;
        std::string preview_json;
        std::vector<TransferItemStatus> download_items;  // capped, newest first
        // M5 fills these; v1 always reports -1.
        int64_t patch_synced_count = -1;
        int64_t patch_cloud_space_used = -1;
        int64_t patch_cloud_space_total = -1;
    };

    Snapshot snapshot() const;
    std::vector<QueueItemStatus> queue_items() const;
    bool has_queue() const;

  private:
    mutable std::mutex mu_;
    int pid_ = 0;
    int64_t started_at_ = 0;
    std::string mode_ = "read_only";
    bool safe_lock_ = false;
    bool config_present_ = false;
    int64_t journal_records_ = 0;
    int64_t journal_bytes_ = 0;
    bool has_scan_ = false;
    ScanStatus scan_;
    bool has_queue_ = false;
    QueueCountersFn queue_counters_;
    QueueItemsFn queue_items_;
    bool has_webdav_ = false;
    WebdavStatus webdav_;
    bool has_restore_ = false;
    RestoreStatus restore_;
    bool has_p1a_ = false;
    std::string p1a_json_;
    bool has_p1c_ = false;
    std::string p1c_json_;
    bool has_download_ = false;
    std::string download_json_;
    bool has_p25_ = false;
    std::string p25_json_;
    bool has_p26_ = false;
    std::string p26_json_;
    bool has_slim_ = false;
    std::string slim_json_;
    bool has_meta_ = false;
    std::string meta_json_;
    std::function<std::string()> meta_provider_;
    std::function<std::string()> preview_provider_;
    std::vector<TransferItemStatus> download_items_;
};

// ---------------------------------------------------------------------------
// HTTP (pure functions; unit-tested without a socket)

struct HttpRequest {
    std::string method;
    std::string target;  // path[?query]
    std::string path;
    std::string query;
};

enum class HttpParseResult { Ok, BadRequest, TooLarge };

// Parses exactly one request head (request line + headers + blank line).
// > kMaxRequestHead is TooLarge; anything malformed is BadRequest.
HttpParseResult parse_http_request(const std::string& raw, HttpRequest* out);

std::string build_http_response(int status, const std::string& body);
std::string build_health_json(const StatusStore::Snapshot& snapshot, int64_t now_s);
// items: the merged upload+download rows for the v2 items[] array (empty is
// valid and still emitted). v1 keys are unchanged.
std::string build_status_json(const StatusStore::Snapshot& snapshot,
                              const std::vector<TransferItemStatus>& items = {});
std::string build_queue_json(const std::vector<QueueItemStatus>& items, size_t limit);
std::string build_items_json(const std::vector<TransferItemStatus>& items);
std::string build_error_json(const char* code);

// Upload rows (from the queue provider) + download rows, newest first, capped
// at kMaxItemsLimit and trimmed so the encoded array stays under the response
// cap. Upload wins a tie: the App sorts by lane anyway.
std::vector<TransferItemStatus> merge_transfer_items(
        const std::vector<QueueItemStatus>& upload,
        const std::vector<TransferItemStatus>& download, size_t limit,
        bool include_rel = false);

// t2: validation for the optional items[].rel field served on loopback /status:
// non-empty, <= 512 bytes, valid UTF-8, starts with "DCIM/", no backslash, no
// control characters (< 0x20 or 0x7f), no leading/trailing '/', and no empty,
// "." or ".." segment. Returns false for anything else (the field is omitted).
bool status_rel_ok(const std::string& rel);

// ---------------------------------------------------------------------------
// POST /control (v2)

// One control verb. retry without path_hash -> retry_all; with path_hash ->
// retry the matching download item. slim_now starts one optimisation pass;
// restore_original needs an absolute media path (and nothing else does).
struct ControlRequest {
    std::string action;  // pause|resume|retry|download_now|slim_now|restore_original
    std::string path_hash;  // optional, retry only (8 lowercase hex chars)
    // Absolute device path for restore_original only. Never echoed back: the
    // /status slim block reports the path hash, not the path.
    std::string path;
};

// Runs one control verb. Returns true when it was accepted; on false it fills
// reason with a short code ("download_disabled", "unknown_item", ...).
using ControlHandlerFn = std::function<bool(const ControlRequest& request, std::string* reason)>;

// Per-request facts the pure handler needs. Defaults are the safe ones: a
// caller that forgets to build a context gets 403 on /control (fail closed).
struct RequestContext {
    bool loopback = true;       // false => /control forbidden even with a token
    std::string control_token;  // empty => /control disabled
    ControlHandlerFn control;   // null => /control unavailable
    std::string data_dir;       // engine.log only; never echoed
};

// Returns the full HTTP response for one raw request. Never throws: an internal
// failure becomes 500 {"error":"internal"}.
std::string handle_http_request(const StatusStore& store, const std::string& raw, int64_t now_s,
                                const RequestContext& context = RequestContext{});

// limit: absent/non-numeric/negative -> 50; 0 -> 0; >200 -> 200.
int parse_queue_limit(const std::string& query);

// SHA-256(relative path) first 8 lowercase hex chars.
std::string path_hash8(const std::string& relative_path);

// Maps one quota probe to the /status webdav object.
//   * reachable is the transport/HTTP verdict (dav::quota_probe_reachable), NOT
//     "the server has RFC 4331 quota": a 2xx PROPFIND without quota fields is a
//     reachable server with an unknown quota, so reachable=true, last_ok_at is
//     refreshed, quota_used/available stay -1 and last_error is cleared.
//   * reachable=false keeps quota_* at -1 and records only a short code (never a
//     URL or credential): error_code when given, else http_<status>, else
//     "unreachable".
WebdavStatus make_webdav_status(bool reachable, bool quota_present, int64_t quota_used,
                                int64_t quota_available, int http_status, const char* error_code,
                                int64_t now_s);

// control.token helpers. The token is 16 random bytes rendered as 32 lowercase
// hex chars; the file is written through <path>.new + rename with 0600 so a
// crash never leaves a half token behind and no other uid can read it.
std::string make_control_token();
std::string control_token_path(const std::string& data_dir);
bool write_control_token(const std::string& data_dir, const std::string& token, std::string* err);
// Creates a fresh token (overwrites the previous one: a restarted engine
// invalidates tokens held by an older UI session). False with a short reason on
// any IO failure; the caller keeps serving /status and disables /control.
bool ensure_control_token(const std::string& data_dir, std::string* token, std::string* err);
// Constant-time comparison; false when either side is empty.
bool control_token_matches(const std::string& expected, const std::string& provided);

// Case-insensitive header lookup in a raw request head. Returns false when the
// header is absent; a present-but-oversized value still returns true.
bool http_header_value(const std::string& raw, const std::string& name, std::string* value);

// Control route for an already parsed request (pure: no socket, no clock).
// Returns the full HTTP response. Exposed so host tests can drive every auth
// branch without a listener.
std::string handle_control_request(const std::string& raw, const HttpRequest& request,
                                   const RequestContext& context);

// ---------------------------------------------------------------------------
// Transport / listener

class ServerSocket {
  public:
    virtual ~ServerSocket() = default;
    // Binds 127.0.0.1:port and listens. Returns a fd >= 0 or -1.
    virtual int listen_loopback(int port) = 0;
    // Blocks until one client connects; returns a fd >= 0 or -1.
    virtual int accept_client(int listen_fd) = 0;
    // >0 bytes, 0 EOF, -1 error/timeout.
    virtual int read_some(int fd, void* buf, size_t len) = 0;
    virtual bool write_all(int fd, const void* buf, size_t len) = 0;
    virtual void close_fd(int fd) = 0;
    // Peer address check for /control. Default false (fail closed): a socket
    // implementation that does not implement it can never authorize control.
    virtual bool peer_is_loopback(int fd) { (void)fd; return false; }
};

// Production POSIX implementation; on Windows listen_loopback always fails.
std::shared_ptr<ServerSocket> make_posix_server_socket();

// Tries base_port .. base_port+max_fallbacks (inclusive) on 127.0.0.1.
// Logs status_listen port=<p> on success (engine.log under data_dir) and
// status_listen_failed on exhaustion. Returns the listen fd or -1.
int bind_loopback_with_fallback(ServerSocket& socket, int base_port, int max_fallbacks,
                                const std::string& data_dir, std::string* err,
                                int* bound_port = nullptr);

struct StatusServerOptions {
    int port = kDefaultStatusPort;
    std::string data_dir;
    int max_fallbacks = kMaxStatusPortFallbacks;
    // Non-null enables POST /control. A token is generated at start and written
    // to <data_dir>/control.token; when that fails the server still starts and
    // control stays disabled (it logs control_disabled, never the token).
    ControlHandlerFn control;
};

// Starts the detached accept thread. Returns false (and does not throw) when no
// port could be bound; the engine keeps running.
bool start_status_server(StatusStore* store, const StatusServerOptions& options,
                         std::shared_ptr<ServerSocket> socket, std::string* err,
                         int* bound_port);

}  // namespace mgs
