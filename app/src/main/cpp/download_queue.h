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
//   * concurrency is clamped to 1..16 (Settings default 8), matching the
//     App transfer slider and the upload lane range;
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
#include <deque>
#include <functional>
#include <map>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <vector>

#include "dav.h"
#include "guard.h"
#include "meta_snapshot.h"
#include "restore.h"

namespace mgs {

// OS4 t9: native download self-drive cadence, aligned with OS1/OS3
// NativeDownloadHook.SELF_DRIVE_INTERVAL_MS (10 min). The hidden config key
// download.self_drive_test_interval_ms can accelerate it in fixtures; the
// normalized range is 500..600000 ms (guard.cpp clamps it at load time).
constexpr int64_t kDlSelfDriveIntervalMs = 600000;
constexpr int64_t kDlSelfDriveMinIntervalMs = 500;
constexpr int64_t kDlSelfDriveMaxIntervalMs = 600000;

struct WifiCheck;

// Contract limits (public so tests assert the exact values).
constexpr int kDlMaxDepth = 8;
// Per-enumeration budget of NEW remote files enqueued; local-present files
// (same size, skipped), non-media objects and (in album mode) remote folders
// outside DCIM/Pictures/Movies never consume it, so remote-only files behind a
// large existing library stay reachable.
constexpr int kDlMaxRemoteFiles = 5000;
constexpr int kDlMaxAttempts = 6;
constexpr int64_t kDlMaxFileBytes = 2LL * 1024 * 1024 * 1024;  // 2 GiB
constexpr int64_t kDlMinFreeBytes = 512LL * 1024 * 1024;       // OS1 MIN_FREE_BYTES
constexpr int64_t kDlSpaceSlackBytes = 64LL * 1024 * 1024;
constexpr size_t kDlMaxStatusItems = 200;
constexpr int64_t kDlProbeTtlMs = 300000;  // 5 min probe cache
constexpr int64_t kDlRetryAfterCapMs = 24LL * 3600 * 1000;
constexpr int kDlMaxConcurrency = 16;
// Speed is sampled over windows of at least this long, so a burst of small
// writes cannot report a rate the network never delivered.
constexpr int64_t kDlSpeedWindowMs = 500;
// OS4 v2 live progress: refresh a running item's bytes once it advanced by at
// least this many bytes or this many milliseconds (same throttle as uploads).
constexpr int64_t kDlProgressBytesStep = 64 * 1024;
constexpr int64_t kDlProgressIntervalMs = 250;

enum class DlState {
    Pending,
    Active,
    Planned,
    Done,
    Skip,
    Conflict,
    Failed,
    Quarantined,
    // t2: body 100% is on disk in .part and the lane is already free; fsync,
    // payload gate, SHA-256, hash compare, rename, EXIF/mtime hook and the
    // journal commit run on the background post pool. Runtime-only: a crash or
    // snapshot replay maps it back to pending.
    PostProcessing,
    // mgs-meta/2 (§10.6): the verified original is on disk, the sidecar restore
    // (mtime/EXIF/counters) did not finish. Non-terminal and persisted: the
    // next run retries ONLY the metadata restore (no re-download) with the
    // transport backoff; it fails as meta_restore_failed after the attempt cap.
    MetaPending
};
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
    // t2: POSIX relative path below storage_root (loopback /status only, for
    // local thumbnail decoding; never logged, never written to the ledger).
    std::string rel;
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
    // t2: items whose body was fully received and whose fsync/verify/rename/
    // EXIF commit now runs on the post pool. Excluded from "active"; their
    // bytes are already included in bytes_done.
    int post_processing = 0;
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
    bool dry_run = false;
};

struct DownloadStatus {
    bool enabled = false;
    bool dry_run = false;
    bool paused = false;
    int concurrency = 8;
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
    int skipped_local = 0;  // enumeration found the local original already present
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
    // mgs-meta/2: download a small sidecar body (GET, <= max_bytes). Non-pure
    // with an "unsupported" default so existing host doubles keep compiling.
    // Returns true when a body was read (status 200); false otherwise with
    // *status the HTTP status when known (404 = missing) and *code a short
    // transport/size code ("" for a clean 404).
    virtual bool get_meta(const dav::Url& url, size_t max_bytes, std::string* body, int* status,
                          std::string* code) {
        (void)url; (void)max_bytes; (void)body;
        if (status) *status = 0;
        if (code) *code = "unsupported";
        return false;
    }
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
    bool dry_run = false;
    int concurrency = 8;    // clamped to 1..16
    // Per run() batch budget, 0 = unlimited. DownloadService auto-continues
    // another batch when a batch ends on this budget with ready work left, so
    // these bound one batch (file count / counted bytes), never the lifetime
    // of a wake cycle.
    int max_files = 50;     // per batch, 0 = unlimited
    int64_t max_bytes = 0;  // per batch, 0 = unlimited
    int max_depth = kDlMaxDepth;
    int64_t min_free_bytes = kDlMinFreeBytes;
    std::string part_tag = "0";
    bool resume = true;
    bool run_on_start = false;
    // OS4 t9: native automatic-download self-drive (startup resume + periodic
    // ticks), independent of run_on_start (the module App's manual entry) and
    // of P1a events. These are the static switches resolved in mgs_native from
    // GuardState; the service re-evaluates the live gate on every tick.
    bool self_drive_enabled = false;        // download.enabled
    bool self_drive_auto_download = false;  // events.auto_download (p1a_enabled)
    int64_t self_drive_interval_ms = kDlSelfDriveIntervalMs;
    // Optional future device state for the pure gate. OS4 runs the OS1/OS3
    // fail-open downgrade (NativeDownloadHook.isForeground() falls back to
    // true), so production leaves foreground=true and never blocks on
    // foreground/charging until a reliable native signal exists.
    bool self_drive_foreground = true;
    bool self_drive_plugged = false;
    bool enumerate_on_cycle = true;
    // mgs-meta/2: restore file-level metadata from the WebDAV sidecar after a
    // verified original lands (meta.restore_enabled, default true).
    bool meta_restore_enabled = true;
    // Test seam: monotonic "now" in ms for retry scheduling. Empty in
    // production (steady_clock).
    std::function<int64_t()> clock_ms;
    dav::Options dav_options;
};

// True only when the operator asked for downloads and no sentinel forbids it.
// Real writes additionally need a writable guard mode; dry runs do not.
bool download_start_allowed(const GuardState& guard);

// OS4 t9: pure self-drive gate (single source of truth for the periodic and
// startup trigger and for the structured skip reasons). It allows only when
// download.enabled && events.auto_download && !download.dry_run &&
// download_album_mapping(guard) && service present && not paused &&
// no sentinel/SAFE_LOCK, and (OS1/OS3 Wi-Fi-only cadence) Wi-Fi is up.
// foreground/plugged are optional future device signals; the default
// foreground=true keeps the OS4 fail-open behaviour (no foreground/charging
// block). Precedence of returned reasons is the order of the checks below.
enum class DownloadSelfDriveGate {
    Allow,
    ServiceAbsent,
    Sentinel,
    Disabled,
    AutoDownloadOff,
    DryRun,
    AlbumNotAllowed,
    Paused,
    NoWifi,
    Background,
};
struct DownloadSelfDrivePolicy {
    bool service_present = true;
    bool sentinel = false;
    bool download_enabled = false;
    bool auto_download = false;
    bool dry_run = false;
    bool album_allowed = false;
    bool paused = false;
    bool wifi_up = false;
    bool foreground = true;
    bool plugged = false;
};
DownloadSelfDriveGate download_self_drive_gate(const DownloadSelfDrivePolicy& policy);
// "allow" for Allow; otherwise the structured skip reason written after
// "event=download_self_drive_skip reason=".
const char* download_self_drive_reason(DownloadSelfDriveGate gate);
bool download_self_drive_allowed(const DownloadSelfDrivePolicy& policy);
// Clamps a requested interval to 500..600000 ms (production default 600000).
int64_t download_self_drive_normalize_interval(int64_t ms);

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

enum class SidecarRestoreOutcome { Applied, AppliedNoop, Missing, Invalid, Stale, Skipped, Retry };

// Shared with the stand-alone RestoreEngine. Does not open or mutate a download queue.
RestoreConfig::ApplyMetadata make_restore_metadata(const RestoreConfig& config,
                                                   DownloadDav* dav, DownloadFs* fs);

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
    // kDlMaxRemoteFiles (new files enqueued per pass; skipped local-present
    // files do not count); enqueues every file found otherwise. False when the
    // root listing failed.
    bool enumerate(std::atomic<bool>* cancel, DownloadStats* stats);

    // Processes ready items until no item is ready now, the per-batch budget
    // is hit, the queue is paused, cancel is set or SAFE_LOCK appears. Items
    // in retry backoff stay Pending and make run() return; DownloadService
    // waits for their next_at (or a new trigger) and runs another batch.
    DownloadStats run(std::atomic<bool>* cancel);

    // t5 service auto-continuation helper: false when no item is Pending.
    // *ready_now counts Pending items ready to run now; *wait_ms is the time
    // until the earliest backoff item becomes ready (0 when ready_now > 0).
    bool pending_schedule(int* ready_now, int64_t* wait_ms, int* pending_total = nullptr) const;
    // Monotonic count of retry schedules (items that failed this run and went
    // to backoff). Lets the service tell real batch work from a batch that
    // only hit the per-item max_bytes budget without touching any item.
    uint64_t work_sequence() const { return work_seq_.load(std::memory_order_relaxed); }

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
        // mgs-meta/2 restore state for a landed original (persisted as
        // state=meta_pending; the raw digest/length are of the verified bytes
        // before any EXIF rewrite, so the sidecar still binds them).
        bool meta_pending_restore = false;
        std::string meta_raw_sha;
        int64_t meta_raw_size = -1;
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
        // t15 (§10.4): the target is a meta-restored derivative recorded in
        // meta_restore_ledger.jsonl and the remote raw changed (or could not be
        // confirmed). The verified download replaces it atomically instead of
        // being treated as a user conflict; local_sha is the restored digest
        // observed at planning time (re-checked before the replace).
        bool replace_restored = false;
        std::string local_sha;
    };

    struct RestoreLedgerEntry {
        std::string raw_sha;
        std::string local_sha;
    };
    struct RemoteBinding {
        std::string sha;
        int64_t size = -1;
        std::string validator;  // listing ETag / Last-Modified at bind time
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
    // mgs-meta/2 (§10): restore file-level metadata from the remote sidecar for
    // an already verified+landed original. Retry means the item has already
    // been parked or failed and the caller must not finalize it as Done.
    SidecarRestoreOutcome restore_meta_for_item(const std::string& rel, const std::string& local, int64_t raw_size,
                                             const std::string& raw_sha, int attempts,
                                             const std::string& expected_local_sha,
                                             const std::string& landing_name, bool conflict);
    bool meta_url_for(const std::string& rel, dav::Url* out) const;
    bool aux_url_for(const std::string& rel, const char* dir, const char* suffix, dav::Url* out) const;
    // t15 (§10.4): restored-local detection. meta_restore_ledger.jsonl is read
    // lazily (latest valid applied line per rel, truncated/bad lines ignored)
    // and re-read when its size/mtime changes.
    void refresh_restore_ledger();
    bool restore_ledger_lookup(const std::string& rel, std::string* raw_sha, std::string* local_sha);
    // Remote raw SHA evidence for a restored local file: .mgs-hashes sidecar
    // (primary), the in-process binding verified when the sidecar was restored
    // (with a matching listing validator), or a fresh .mgs-meta read when there
    // is no cached binding. Returns false when the remote digest cannot be
    // established reliably (callers must fail safe and download).
    bool remote_raw_sha_for_restore(const std::string& rel, int64_t size, std::string* sha);
    void cache_remote_binding(const std::string& rel, const std::string& sha, int64_t size);
    void finalize_landed_done(const std::string& rel, const std::string& local, int64_t raw_size,
                              int64_t written, std::string raw_sha, const std::string& landing,
                              bool conflict, bool meta_applied);
    bool restore_meta_enabled() const { return config_.meta_restore_enabled && !config_.dry_run; }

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
    // t15: meta restore ledger cache + verified remote raw bindings (guarded by mu_).
    std::map<std::string, RestoreLedgerEntry> restore_ledger_;
    bool restore_ledger_loaded_ = false;
    int64_t restore_ledger_size_ = -1;
    int64_t restore_ledger_mtime_ = 0;
    std::map<std::string, RemoteBinding> remote_bindings_;
    // rel -> listing validator (ETag else Last-Modified) from the most recent
    // enumerate; used to notice a same-size remote change without a GET.
    std::map<std::string, std::string> listing_validators_;
    std::string data_dir_;
    std::string jsonl_path_;
    std::string snap_path_;
    size_t records_ = 0;
    size_t unknown_ops_ = 0;
    size_t dropped_paths_ = 0;
    std::atomic<bool> paused_{false};
    std::atomic<uint64_t> work_seq_{0};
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
    // t2 background post-processing pool (download). Jobs are self-contained
    // lambdas capturing only run()-scoped atomics; run() drains and joins them
    // before returning.
    std::mutex post_mu_;
    std::condition_variable post_cv_;
    std::deque<std::function<void()>> post_jobs_;
    std::vector<std::thread> post_threads_;
    bool post_stop_ = false;
    std::atomic<int> post_outstanding_{0};
    int64_t progress_at_ms_ = 0;
    bool nomedia_written_ = false;  // guarded by mu_
    // Speed sampling: bytes_done_ is monotonic, so a delta over >=500 ms is a
    // rate; shorter windows reuse the previous value instead of jittering. The
    // live in-flight bytes are passed in so a running bar advances too.
    mutable int64_t speed_at_ms_ = 0;
    mutable int64_t speed_bytes_ = 0;
    mutable int64_t speed_bps_ = 0;
    int64_t sample_speed_locked(int64_t now_ms, int64_t bytes_done) const;
    // Enumerate skips local-original files without enqueueing them; remember
    // the unique relative paths so the next run() can still report them in
    // DownloadStats::skipped (once) without showing phantom pending rows.
    std::set<std::string> enum_skipped_rels_;
    int enum_skipped_ = 0;
};

// ---------------------------------------------------------------------------
// Service: owns the queue and one worker thread; trigger_now() runs one
// enumerate+process cycle. A cycle keeps draining batches while the per-batch
// budget ends with ready work left; it never re-enumerates for those internal
// batches. Backoff items are awaited until their next_at (no busy loop) and
// then continued without a new trigger. pause/cancel/stop/SAFE_LOCK/no-space/
// fatal errors end the auto-continuation until the next wake. P2's /control
// maps onto pause/resume/retry.

class DownloadService {
  public:
    DownloadService(DownloadConfig config, DownloadDav* dav, DownloadFs* fs,
                    DownloadSleeper* sleeper, RestoreMetaHook* meta_hook = nullptr,
                    JournalHash* journal = nullptr, WifiCheck* wifi = nullptr);
    ~DownloadService();
    DownloadService(const DownloadService&) = delete;
    DownloadService& operator=(const DownloadService&) = delete;

    bool start(std::string* err);
    void stop();
    bool running() const;
    // OS4 t9: evaluate the self-drive policy now (reason=resume) and then once
    // per interval (reason=periodic), logging event=download_self_drive or
    // event=download_self_drive_skip through set_log(). Idempotent while the
    // thread is live; stop() joins it. The engine calls this after start() and
    // after g_download is published; start() has already published the initial
    // snapshot before this first tick.
    void start_self_drive();
    bool self_drive_running() const;
    int64_t self_drive_interval_ms() const { return self_drive_interval_ms_; }
    void trigger_now();
    void pause();
    void resume();
    bool retry(const std::string& rel, std::string* err);
    bool retry_hash(const std::string& path_hash, std::string* err);
    int retry_all();
    // Publish the current queue snapshot now. Used by /control right after a
    // retry/download-now mutation so the transfer page updates before the next
    // network progress event. Status sinks are thread-safe.
    void refresh_status() { publish(); }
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
    void self_drive_loop();
    void log_self_drive(const std::string& line);
    DownloadSelfDrivePolicy self_drive_policy() const;

    DownloadQueue queue_;
    bool run_on_start_ = false;
    bool enumerate_on_cycle_ = true;
    std::atomic<bool> stop_{false};
    std::atomic<bool> cancel_{false};
    mutable std::mutex mu_;
    std::condition_variable cv_;
    std::condition_variable idle_cv_;
    // Serializes publish(): /status snapshots can be emitted by the service
    // loop, live byte progress, and /control refresh_status() from another
    // thread; sinks must see one complete snapshot at a time in order.
    std::mutex publish_mu_;
    bool wake_ = false;
    bool busy_ = false;
    bool first_ = false;
    bool opened_ = false;
    std::thread thread_;
    std::function<void(const std::string&)> status_sink_;
    std::function<void(const DownloadStatus&)> status_view_sink_;
    WifiCheck* wifi_ = nullptr;
    std::function<void(const std::string&)> log_;
    bool self_drive_enabled_ = false;
    bool self_drive_auto_download_ = false;
    int64_t self_drive_interval_ms_ = kDlSelfDriveIntervalMs;
    bool self_drive_foreground_ = true;
    bool self_drive_plugged_ = false;
    bool self_drive_initial_run_on_start_ = false;
    std::atomic<bool> self_drive_stop_{false};
    mutable std::mutex self_drive_mu_;
    std::condition_variable self_drive_cv_;
    std::thread self_drive_thread_;
};

}  // namespace mgs
