// P1b: native download queue (os4 parity §P1b).
//
// Semantics, in order of importance:
//   * off by default: download.enabled=false (or no download section) means
//     nothing is constructed: no request, no directory, no ledger line;
//   * dry run by default: download.dry_run=true only decides the landing and
//     appends it to download.jsonl; no media byte is written and no final name
//     is created;
//   * never overwrite (P0 landing policy, reused as-is): an existing target
//     with the same size is skipped without downloading; an existing target
//     with a different size is a conflict - the local file stays untouched and
//     the remote copy lands in the mirror instead; restore.overwrite has no
//     equivalent here;
//   * remote enumeration is bounded (PROPFIND Depth:1 recursion, depth and file
//     caps) and every file decision goes through one probe cache (HEAD, then
//     PROPFIND Depth:0) so a repeat run does not re-probe a fresh entry;
//   * bytes are verified: Content-Length/Content-Range when advertised, the
//     final size against the enumerated size, and SHA-256 over the whole file
//     (a journal digest, when one exists, must match);
//   * a damaged remote (all-zero body, media signature mismatch, truncated or
//     over-long body, digest mismatch) is quarantined: one backoff, then no
//     automatic retry until an operator retries it;
//   * 401/403/404 are terminal; 429/5xx/transport failures retry with an
//     exponential backoff; a retry resumes the same-process .part-<pid> file
//     with a Range request instead of starting over;
//   * concurrency is clamped to 1..2, so downloads never starve the upload
//     queue (they share dav/TLS/quota);
//   * download.jsonl (0600, append-only) plus download.snap (0600, compacted)
//     explain every item; download_status_json() exposes counters and the most
//     recent items[] (hashed paths only) for the P2 status API;
//   * the queue only runs what P1a (or an operator control call) triggered:
//     trigger_now() wakes the service worker, pause/resume/retry are explicit.
//
// Everything is dependency-injected (DownloadDav / DownloadFs / sleeper /
// RestoreMetaHook / JournalHash) so the host tests drive every branch without
// a device.
#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <map>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "dav.h"
#include "guard.h"
#include "meta_snapshot.h"
#include "restore.h"

namespace mgs {

// Contract limits (public so tests assert the exact values).
constexpr int kDlMaxDepth = 8;
constexpr int kDlMaxRemoteFiles = 5000;
constexpr int kDlMaxAttempts = 6;
constexpr int64_t kDlMaxFileBytes = 2LL * 1024 * 1024 * 1024;  // 2 GiB
constexpr int64_t kDlMinFreeBytes = 512LL * 1024 * 1024;       // OS1 MIN_FREE_BYTES
constexpr int64_t kDlSpaceSlackBytes = 64LL * 1024 * 1024;
constexpr size_t kDlMaxStatusItems = 32;
constexpr int64_t kDlProbeTtlMs = 300000;  // 5 min probe cache
constexpr int64_t kDlRetryAfterCapMs = 24LL * 3600 * 1000;
constexpr int kDlMaxConcurrency = 2;
// Speed is sampled over windows of at least this long, so a burst of small
// writes cannot report a rate the network never delivered.
constexpr int64_t kDlSpeedWindowMs = 500;
// OS4 v2 live progress: refresh a running item's bytes once it advanced by at
// least this many bytes or this many milliseconds (same throttle as uploads).
constexpr int64_t kDlProgressBytesStep = 64 * 1024;
constexpr int64_t kDlProgressIntervalMs = 250;

enum class DlState { Pending, Active, Planned, Done, Skip, Conflict, Failed, Quarantined };
const char* dl_state_name(DlState state);
bool dl_state_terminal(DlState state);
DlState dl_state_from_name(const std::string& name);

// Retry matrix (attempts 1..kDlMaxAttempts). Transport/5xx grows 5s, 30s,
// 2min, 10min, 30min, 2h; a damaged remote backs off 1min, 5min, 30min, 2h,
// 6h, 6h before it stays quarantined.
int64_t download_retry_delay_ms(int attempt);
int64_t download_corrupt_delay_ms(int attempt);

// Failure classification. code is a short token ("timeout", "http_503",
// "ContentLengthMismatch", ...). status is the HTTP status when known (0
// otherwise). Terminal codes never retry; Corrupt quarantines the item.
enum class DlFailure { Retry, Terminal, Corrupt };
DlFailure classify_download_failure(const std::string& code, int status);
const char* dl_failure_name(DlFailure failure);

// Payload gate (OS1 DownloadedPayloadGate): an all-zero body is always
// rejected; a file whose extension promises a known container must carry that
// container's magic. Returns "" when acceptable, else "zero_payload" or
// "bad_signature". Unknown extensions only get the all-zero check.
bool dl_all_zero(const unsigned char* data, size_t len);
bool dl_media_signature_ok(const std::string& rel, const unsigned char* head, size_t len);
const char* dl_payload_gate(const std::string& rel, const unsigned char* head, size_t len);

// "bytes 100-199/200" -> start=100, total=200; total "*" -> -1. False when the
// header is absent or malformed.
bool dl_parse_content_range(const std::string& value, int64_t* start, int64_t* total);

// Size/existence probe cache. A fresh entry answers without a request; a stale
// one is re-probed (HEAD, then PROPFIND Depth:0) and refreshed.
class DlProbeCache {
  public:
    explicit DlProbeCache(int64_t ttl_ms = kDlProbeTtlMs, size_t max_entries = 4096);
    bool lookup(const std::string& rel, int64_t now_ms, int64_t* size) const;
    void store(const std::string& rel, int64_t size, int64_t now_ms);
    void invalidate(const std::string& rel);
    size_t size() const;

  private:
    struct Entry {
        int64_t size = -1;
        int64_t at_ms = 0;
    };
    int64_t ttl_ms_;
    size_t max_entries_;
    std::map<std::string, Entry> entries_;
};

// One queued remote file, as exposed to /status: hashed path + display name.
struct DlItemView {
    std::string path_hash;
    // File basename only (display); never a path. Empty for an old snapshot.
    std::string name;
    DlState state = DlState::Pending;
    int64_t size = 0;
    // Bytes on disk for this item; while it is Active this already includes the
    // bytes of the in-flight GET, so the App's per-file bar advances live.
    int64_t bytes = 0;
    int attempts = 0;
    int64_t next_at = 0;  // unix seconds, 0 = ready now
    std::string reason;   // short code only
    int64_t updated_at = 0;
};

struct DlCounters {
    int pending = 0;
    int active = 0;
    int planned = 0;      // dry-run landings
    int done = 0;         // downloaded
    int failed = 0;       // terminal failures
    int quarantined = 0;  // damaged remotes, no automatic retry
    int skipped = 0;      // already present (same size)
    int conflicts = 0;    // different size, local copy kept
    int64_t bytes_total = 0;  // sum of sizes of tracked items
    int64_t bytes_done = 0;   // bytes actually written this process lifetime
    int64_t updated_at = 0;   // unix seconds
    bool paused = false;
    bool dry_run = true;
};

struct DownloadStatus {
    bool enabled = false;
    bool dry_run = true;
    bool paused = false;
    int concurrency = 1;
    // Bytes/second over the last sampling window (0 while idle or right after a
    // start). Computed by the queue, so /status never has to diff snapshots.
    int64_t speed_bps = 0;
    DlCounters counters;
    std::vector<DlItemView> items;  // most recent first, capped
};
std::string download_status_json(const DownloadStatus& status);

struct DownloadStats {
    int listed = 0;     // files found by this enumeration
    int attempted = 0;  // items a worker started
    int downloaded = 0;
    int skipped = 0;
    int conflicts = 0;
    int planned = 0;  // dry_run landings recorded
    int failed = 0;
    int quarantined = 0;
    int64_t bytes = 0;
    bool dry_run = false;
    bool paused = false;
    bool cancelled = false;
    bool safe_lock = false;
    bool budget_hit = false;
    bool nospace = false;
    bool depth_limit = false;
    bool file_limit = false;
    bool stopped = false;
    std::string err;  // first fatal configuration/transport problem
};

// ---------------------------------------------------------------------------
// Injectable seams

// Remote side. list() is one PROPFIND Depth:1; probe() is HEAD then PROPFIND
// Depth:0 (status < 0 means "no status", code carries the short failure);
// get() streams into fd and reports the bytes appended, the total resource size
// when the server advertised it (Content-Range/Content-Length), and a short
// failure code.
// (fd of the .part file, bytes written in this call, total resource size or -1)
using ProgressFn = std::function<void(int fd, int64_t written, int64_t total)>;

class DownloadDav {
  public:
    virtual ~DownloadDav() = default;
    virtual bool list(const dav::Url& url, std::string* xml, std::string* code) = 0;
    virtual bool probe(const dav::Url& url, int64_t* size, int* status, std::string* code) = 0;
    virtual bool get(const dav::Url& url, int fd, int64_t resume_from, int64_t max_bytes,
                     int64_t* written, int64_t* total_size, std::string* code) = 0;
    // Optional live progress seam for get(): (fd, bytes written in this call,
    // total resource size or -1). Called from the download worker thread after
    // every chunk. Non-pure so host-test doubles keep compiling unchanged.
    virtual void set_progress(ProgressFn fn) { (void)fn; }
};
DownloadDav* make_download_dav(const dav::Options& options, const std::string& user,
                               const std::string& pass);

// Local side. Implementations must never follow a symlink, truncate an
// existing final file or create the final name directly.
class DownloadFs {
  public:
    virtual ~DownloadFs() = default;
    virtual bool exists(const std::string& path) = 0;
    virtual bool is_symlink(const std::string& path) = 0;
    virtual bool stat_file(const std::string& path, int64_t* size, int64_t* mtime) = 0;
    virtual bool mkdir_p(const std::string& path, std::string* err) = 0;
    // Opens (creating) path 0600 for append; the fd is only ever written.
    virtual int open_append(const std::string& path, std::string* err) = 0;
    virtual bool write_all(int fd, const void* data, size_t len) = 0;
    virtual bool fsync(int fd) = 0;
    virtual void close_fd(int fd) = 0;
    virtual bool truncate_fd(int fd) = 0;
    // rename() but refuses to replace an existing target (lstat first).
    virtual bool rename_no_clobber(const std::string& from, const std::string& to) = 0;
    virtual bool unlink(const std::string& path) = 0;
    virtual bool free_bytes(const std::string& path, int64_t* out) = 0;
    // Appends one already-terminated line (O_APPEND|O_CREAT|O_CLOEXEC, 0600).
    virtual bool append_line(const std::string& path, const std::string& line) = 0;
    virtual bool read_head(const std::string& path, unsigned char* out, size_t max, size_t* got) = 0;
    virtual bool sha256_file(const std::string& path, std::string* hex) = 0;
    // Regular file names directly below dir (one level, no "." / "..").
    virtual bool list_dir(const std::string& dir, std::vector<std::string>* names) = 0;
    // Whole-file read; false with a short message when it is missing/unreadable.
    virtual bool read_file(const std::string& path, std::string* body, std::string* err) = 0;
    // Writes body to path through <path>.tmp + fsync + rename (0600).
    virtual bool write_file_atomic(const std::string& path, const std::string& body,
                                   std::string* err) = 0;
};
DownloadFs* posix_download_fs();

struct DownloadSleeper {
    virtual ~DownloadSleeper() = default;
    virtual void sleep_ms(int64_t ms) = 0;
};
DownloadSleeper* system_download_sleeper();

struct DownloadConfig {
    std::string data_dir;
    std::string storage_root = "/storage/emulated/0";
    std::string base_url;  // "https://host[:port]" (no trailing '/')
    std::string remote_root = "/MiGallerySync";
    std::string local_root;  // mirror root, resolved by download_local_root()
    std::string album_root;  // "" -> storage_root
    RestoreLanding landing = RestoreLanding::Mirror;
    bool album_allowed = false;  // may write below album_root
    bool dry_run = true;
    int concurrency = 1;    // clamped to 1..2
    int max_files = 50;     // per run, 0 = unlimited
    int64_t max_bytes = 0;  // per run, 0 = unlimited
    int max_depth = kDlMaxDepth;
    int64_t min_free_bytes = kDlMinFreeBytes;
    std::string part_tag = "0";
    bool resume = true;
    bool run_on_start = false;
    bool enumerate_on_cycle = true;
    // Test seam: monotonic "now" in ms for retry scheduling. Empty in
    // production (steady_clock).
    std::function<int64_t()> clock_ms;
    dav::Options dav_options;
};

// True only when the operator asked for downloads and no sentinel forbids it.
// Real writes additionally need a writable guard mode; dry runs do not.
bool download_start_allowed(const GuardState& guard);

// P1a -> P1b handoff. P1a publishes its cumulative event count; P1b runs one
// cycle per new count (P1a already debounces and throttles, so repeating a
// count would busy-loop an empty queue). The caller must only record the count
// as handled when the wake was actually delivered: P1a starts before P1b in
// some boot orders (and P1b may be disabled), so consuming the count without a
// live service would drop that event for the rest of the process lifetime.
bool p1b_event_pending(int64_t events, int64_t last_events);
bool download_album_mapping(const GuardState& guard);
RestoreLanding download_landing_mode(const GuardState& guard);
// <storage>/DCIM/.mgs-mirror, the hidden mirror root ("" when storage_root is
// empty). The default landing is the original album; this root only receives
// non-album paths and conflict copies.
std::string download_local_root(const GuardState& guard, const std::string& storage_root);

// ---------------------------------------------------------------------------
// Queue

class DownloadQueue {
  public:
    DownloadQueue(DownloadConfig config, DownloadDav* dav, DownloadFs* fs,
                  DownloadSleeper* sleeper, RestoreMetaHook* meta_hook = nullptr,
                  JournalHash* journal = nullptr);
    ~DownloadQueue();
    DownloadQueue(const DownloadQueue&) = delete;
    DownloadQueue& operator=(const DownloadQueue&) = delete;

    // Opens/creates download.jsonl, replays download.snap + the journal, drops
    // stale .part-<other-pid> files and compacts. False on an IO error.
    bool open(std::string* err);
    void close();

    // Idempotent by relative path: an unchanged (size) record keeps its state,
    // a changed size resets it to pending. False only for an unsafe path.
    bool enqueue(const std::string& rel, int64_t size, std::string* err);

    // PROPFIND Depth:1 recursion from remote_root, bounded by max_depth and
    // kDlMaxRemoteFiles; enqueues every file found. False when the root listing
    // failed.
    bool enumerate(std::atomic<bool>* cancel, DownloadStats* stats);

    // Processes ready items until the queue drains, the budget is hit, the
    // queue is paused, cancel is set or SAFE_LOCK appears.
    DownloadStats run(std::atomic<bool>* cancel);

    void pause();
    void resume();
    bool paused() const;

    // Resets one item (by relative path or by its status hash) to pending,
    // clearing quarantine. False when the item is unknown or unsafe.
    bool retry(const std::string& rel, std::string* err);
    bool retry_hash(const std::string& path_hash, std::string* err);
    int retry_all();

    DlCounters counters() const;
    std::vector<DlItemView> items() const;
    // Snapshot with counters, items and the current transfer speed.
    DownloadStatus status() const;
    std::string status_json() const;

    size_t journal_records() const;
    size_t unknown_ops() const;
    size_t dropped_paths() const;
    bool safe_lock_present() const;

    // Writes download.snap (tmp+fsync+rename) and truncates download.jsonl.
    bool compact(std::string* err);

    void set_log(std::function<void(const std::string&)> log);

    // OS4 v2: called (throttled) while a GET is streaming, so the owning service
    // can publish a fresh /status snapshot before the cycle ends. Empty by
    // default; always invoked without mu_ held.
    void set_progress_hint(std::function<void()> fn);

    // P2.9: land the mirrored cloud preview (<root>/.mgs-previews/<rel>) instead
    // of the original. Injected only for preview-only restores; nullptr (default)
    // keeps the plain download.
    void set_preview_mirror(preview::PreviewMirror* mirror) { mirror_ = mirror; }

    const DownloadConfig& config() const { return config_; }

  private:
    struct Item {
        std::string rel;
        std::string local;
        int64_t size = -1;
        int64_t local_size = -1;
        DlState state = DlState::Pending;
        int attempts = 0;
        int64_t retry_at_ms = 0;
        std::string reason;
        std::string sha256;
        std::string landing;  // "album" / "mirror"
        int64_t bytes = 0;
        int64_t live = 0;  // bytes on disk so far for the in-flight attempt
        int64_t ts = 0;
        bool in_flight = false;
        bool conflict = false;
    };

    struct Plan {
        std::string rel;
        int64_t size = -1;
        std::string local;
        RestoreLanding landing = RestoreLanding::Mirror;
        std::string root;
        bool skip = false;
        bool conflict = false;
        std::string reason;
        int64_t local_size = -1;
        int64_t local_mtime = 0;
    };

    bool load_snapshot(std::string* err);
    bool replay_journal(std::string* err);
    bool replay_line(const std::string& line, bool* ok);
    bool append_event(const std::string& line, std::string* err);
    bool compact_locked(std::string* err);
    bool make_url(const std::string& rel, dav::Url* out, std::string* err) const;
    bool parents_safe(const std::string& root, const std::string& rel);
    bool list_with_retries(const dav::Url& url, std::string* xml, std::string* code);
    bool probe_size(const std::string& rel, int64_t* size, std::string* code, int* status);
    bool plan_one(const std::string& rel, int64_t size, Plan* plan);
    void process(const std::string& rel, std::atomic<bool>* cancel,
                 std::atomic<int>* downloaded, std::atomic<int>* skipped,
                 std::atomic<int>* failed, std::atomic<int>* planned,
                 std::atomic<int>* quarantined, std::atomic<int>* conflicts,
                 std::atomic<int64_t>* bytes_used, std::atomic<bool>* budget_hit,
                 std::atomic<bool>* nospace, std::atomic<bool>* cancelled);
    void commit(const std::string& rel, DlState state, const char* reason, int64_t size,
                int64_t bytes, const std::string& sha, const std::string& local,
                const std::string& landing, bool conflict, int64_t retry_at_ms);
    void log_line(const std::string& line);
    int64_t now_ms() const;
    bool cleanup_stale_parts();
    bool item_ready(const Item& item, int64_t now_ms) const;
    void schedule_retry(const std::string& rel, int64_t delay_ms, const char* reason);
    void quarantine(const std::string& rel, const std::string& reason);
    // Live GET progress sink installed on dav_: maps the open fd to its item,
    // throttles to >=64 KiB or >=250 ms, and records the in-flight bytes. The
    // hint (if any) runs after mu_ is released.
    void note_progress(int fd, int64_t written, int64_t total);
    // Writes <root>/.nomedia once per process (hidden mirror root only).
    void ensure_mirror_nomedia(const std::string& root);
    void set_active_fd(int fd, const std::string& rel, int64_t base_bytes);
    void clear_active_fd(int fd);

    DownloadConfig config_;
    DownloadDav* dav_ = nullptr;
    DownloadFs* fs_ = nullptr;
    DownloadSleeper* sleeper_ = nullptr;
    RestoreMetaHook* meta_hook_ = nullptr;
    JournalHash* journal_ = nullptr;
    // P2.9 cloud preview mirror (borrowed, may be null).
    preview::PreviewMirror* mirror_ = nullptr;

    mutable std::mutex mu_;
    mutable std::mutex journal_mu_;
    std::map<std::string, Item> items_;
    std::map<std::string, std::string> damaged_;  // rel -> quarantine reason
    std::string data_dir_;
    std::string jsonl_path_;
    std::string snap_path_;
    size_t records_ = 0;
    size_t unknown_ops_ = 0;
    size_t dropped_paths_ = 0;
    std::atomic<bool> paused_{false};
    bool ledger_failed_ = false;
    dav::Url base_;
    bool base_ok_ = false;
    DlProbeCache probe_cache_;
    std::function<void(const std::string&)> log_;
    int64_t bytes_done_ = 0;
    int64_t counters_at_ = 0;
    // fd -> (rel, bytes already on disk when the GET started) for live progress.
    struct ActiveFd {
        std::string rel;
        int64_t base = 0;
    };
    std::map<int, ActiveFd> active_fd_;
    std::function<void()> progress_hint_;
    int64_t progress_at_ms_ = 0;
    bool nomedia_written_ = false;  // guarded by mu_
    // Speed sampling: bytes_done_ is monotonic, so a delta over >=500 ms is a
    // rate; shorter windows reuse the previous value instead of jittering. The
    // live in-flight bytes are passed in so a running bar advances too.
    mutable int64_t speed_at_ms_ = 0;
    mutable int64_t speed_bytes_ = 0;
    mutable int64_t speed_bps_ = 0;
    int64_t sample_speed_locked(int64_t now_ms, int64_t bytes_done) const;
};

// ---------------------------------------------------------------------------
// Service: owns the queue and one worker thread; trigger_now() runs one
// enumerate+process cycle. P2's /control maps onto pause/resume/retry.

class DownloadService {
  public:
    DownloadService(DownloadConfig config, DownloadDav* dav, DownloadFs* fs,
                    DownloadSleeper* sleeper, RestoreMetaHook* meta_hook = nullptr,
                    JournalHash* journal = nullptr);
    ~DownloadService();
    DownloadService(const DownloadService&) = delete;
    DownloadService& operator=(const DownloadService&) = delete;

    bool start(std::string* err);
    void stop();
    bool running() const;
    void trigger_now();
    void pause();
    void resume();
    bool retry(const std::string& rel, std::string* err);
    bool retry_hash(const std::string& path_hash, std::string* err);
    int retry_all();
    std::string status_json() const;
    bool wait_idle(int64_t timeout_ms);
    void set_status_sink(std::function<void(const std::string&)> sink);
    // Same publish point, structured form: P2's /status items[] needs the rows,
    // not a JSON string it would have to parse again. Called before the string
    // sink on every publish, from the worker thread only.
    void set_status_view_sink(std::function<void(const DownloadStatus&)> sink);
    void set_log(std::function<void(const std::string&)> log);
    DownloadQueue& queue() { return queue_; }

  private:
    void loop();
    void publish();

    DownloadQueue queue_;
    bool run_on_start_ = false;
    bool enumerate_on_cycle_ = true;
    std::atomic<bool> stop_{false};
    std::atomic<bool> cancel_{false};
    mutable std::mutex mu_;
    std::condition_variable cv_;
    std::condition_variable idle_cv_;
    bool wake_ = false;
    bool busy_ = false;
    bool first_ = false;
    bool opened_ = false;
    std::thread thread_;
    std::function<void(const std::string&)> status_sink_;
    std::function<void(const DownloadStatus&)> status_view_sink_;
};

}  // namespace mgs
