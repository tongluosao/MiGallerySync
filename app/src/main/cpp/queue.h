// M3 upload queue: durable, resumable WebDAV uploads.
//
// The queue is dependency-injected (DavOps/QueueClock/QueueSleeper/WifiCheck) so
// host tests drive every branch without a socket or a real clock. Durable state
// lives in data_dir/queue.jsonl (append-only events) plus data_dir/queue.snap
// (compacted snapshot). Media files are opened O_RDONLY by the production
// DavOps and are never modified, moved or deleted by this module.
#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <map>
#include <memory>
#include <thread>
#include <mutex>
#include <string>
#include <vector>

#include "capture_guard.h"
#include "dav.h"
#include "guard.h"
#include "meta_snapshot.h"
#include "origin_ledger.h"
#include "slim_ledger.h"

namespace mgs {

namespace preview {
class MiPreviewGuard;
}

enum class ItemState { Pending, Uploading, PostProcessing, Ok, Skip, Fail };
const char* item_state_name(ItemState state);

struct QueueItemView {
    std::string path;  // relative to storage_root
    int64_t size = 0;
    int64_t mtime = 0;
    ItemState state = ItemState::Pending;
    int attempts = 0;
    int64_t retry_at_ms = 0;  // epoch ms; 0 means "ready now"
    std::string reason;       // skip reason / failure code
    int64_t ts = 0;
    // OS4 v2: bytes of the CURRENT attempt already handed to the transport, so
    // /status can show a live per-file bar while state == uploading. Reset to 0
    // when the attempt ends (its bytes then live in Counters::bytes_sent).
    int64_t progress = 0;
    // Basename of path (display only; never a full path).
    std::string name;
};

struct DavResult {
    int status = 0;            // HTTP status; 0 when the transport failed
    std::string code;          // stable short code ("timeout", "http_507")
    int64_t content_length = -1;
    std::string sha256_hex;
    std::string retry_after;  // raw Retry-After header, when present
    int64_t bytes_read = 0;   // body bytes read from the local file (PUT)
    int64_t bytes_sent = 0;   // body bytes handed to the transport (PUT)
};

// (local_abs, bytes handed to the transport in this attempt, total size)
using PutProgressFn = std::function<void(const std::string& local_abs, int64_t sent, int64_t total)>;

class DavOps {
  public:
    virtual ~DavOps() = default;
    virtual DavResult head(const std::string& url) = 0;
    // PROPFIND Depth:0 existence probe used when HEAD is rejected (403/405/501)
    // or carries no usable Content-Length. Returns 207 + content_length when the
    // server reports DAV:getcontentlength, 404 when absent, 0 on transport error.
    virtual DavResult propfind_size(const std::string& url) = 0;
    // Opens local_abs read-only; cancel is polled between chunks.
    virtual DavResult put(const std::string& url, const std::string& local_abs, int64_t size,
                          std::atomic<bool>* cancel) = 0;
    // t2 two-phase PUT seam: put_begin() sends the request head and the whole
    // body and returns WITHOUT waiting for the server's final response. When
    // the body was fully sent and the final response is still outstanding,
    // *handle is non-null and result.bytes_sent == size; the owner may hand the
    // handle to a background post-processing thread and call put_finish() later.
    // The default keeps the single-phase contract: it forwards to put() and
    // leaves *handle null, so the queue finalizes the item inline as before.
    class PutHandle {
      public:
        virtual ~PutHandle() = default;
    };
    virtual DavResult put_begin(const std::string& url, const std::string& local_abs,
                               int64_t size, std::atomic<bool>* cancel,
                               std::unique_ptr<PutHandle>* handle) {
        if (handle) handle->reset();
        return put(url, local_abs, size, cancel);
    }
    // Waits for the final response of a put_begin() handle. Consumes the handle.
    virtual DavResult put_finish(std::unique_ptr<PutHandle> handle,
                                 std::atomic<bool>* cancel) {
        (void)handle;
        (void)cancel;
        return DavResult{0, "no_handle", -1, "", ""};
    }
    // Optional live progress seam for put(): (local_abs, sent_in_this_attempt,
    // total). Called from the PUT worker thread after each chunk. Non-pure and
    // defaulted to a no-op so host-test doubles keep compiling; the production
    // implementation installs it once, before the first put().
    virtual void set_put_progress(PutProgressFn fn) { (void)fn; }
    // A length probe alone cannot distinguish an accepted PUT from a stale
    // same-sized object. Verify before journaling success or publishing metadata.
    virtual bool verify_uploaded(const std::string& url, int64_t size, const std::string& sha,
                                 std::atomic<bool>* cancel) = 0;
    virtual DavResult mkcol(const std::string& url) = 0;
    // mgs-meta/2 small-object GET/PUT (sidecar bodies only, <= max_bytes).
    // Non-pure with an "unsupported" default so existing host doubles keep
    // compiling; the production implementation handles GET 200/404 and PUT
    // with MKCOL of the .mgs-meta parent (405 tolerated). Result.status is the
    // HTTP status; code carries a short transport code or "" on success.
    virtual DavResult get_small(const std::string& url, size_t max_bytes, std::string* body) {
        (void)url;
        (void)max_bytes;
        (void)body;
        return DavResult{0, "unsupported", -1, "", ""};
    }
    virtual DavResult put_small(const std::string& url, const std::string& body) {
        (void)url;
        (void)body;
        return DavResult{0, "unsupported", -1, "", ""};
    }
};

struct QueueClock {
    virtual ~QueueClock() = default;
    virtual int64_t now_ms() = 0;  // epoch milliseconds (event ts / retry_at)
};

struct QueueSleeper {
    virtual ~QueueSleeper() = default;
    virtual void sleep_ms(int64_t ms) = 0;
};

struct WifiCheck {
    virtual ~WifiCheck() = default;
    virtual bool wifi_up() = 0;
};

// Production POSIX implementations.
QueueClock* system_clock();
QueueSleeper* system_sleeper();
WifiCheck* system_wifi_check();
// Production DavOps over mgs::dav; opens media O_RDONLY and never writes it.
DavOps* make_dav_ops(const dav::Options& options, const std::string& user,
                     const std::string& pass);

enum class FailureAction { None, Retry, Dismiss };

struct QueueConfig {
    std::string data_dir;
    std::string storage_root = "/storage/emulated/0";
    std::string base_url;                 // "https://host[:port]" (no trailing '/')
    std::string remote_root = "/MiGallerySync";
    int concurrency = 3;                  // clamped to 1..8
    int max_files_per_run = 50;           // 0 = unlimited
    int64_t max_bytes_per_run = 0;        // 0 = unlimited
    bool wifi_only = true;
    bool overwrite = false;               // upload even when the remote size matches
    // mgs-meta/2 upload-sidecar switch, injected from guard meta.enabled. When
    // false, write_upload_sidecar skips with reason=meta_disabled (no PUT, no
    // pendingMetaWrites entry); read-side restore is independent (§7.3).
    bool meta_enabled = true;
    dav::Options dav_options;
    int64_t recheck_id = 0;
    bool scanned_only = false;
    FailureAction failures = FailureAction::None;
    std::map<std::string, FailureAction> failure_items;  // full relative-path digests
};

// Live upload progress: one sample per >=64 KiB or >=250 ms, and the speed
// window used by Counters::speed_bps (same shape as the download lane).
constexpr int64_t kUploadProgressBytesStep = 64 * 1024;
constexpr int64_t kUploadProgressIntervalMs = 250;
constexpr int64_t kUploadSpeedWindowMs = 500;

// Retry policy (public so tests can assert the exact matrix).
constexpr int kMaxAttempts = 8;
int64_t retry_backoff_ms(int attempt);                     // attempts 1..8
int64_t retry_jitter_ms(int64_t base_ms, uint32_t sample); // sample 0..9999 -> +/-20%
enum class StatusClass { Success, Retryable, RetryAfter, Terminal };
StatusClass classify_status(int status);
// Retry-After: delta seconds or an HTTP date. Caps at 24 h. False when unparsable.
bool parse_retry_after(const std::string& value, int64_t now_ms, int64_t* delay_ms);

class Queue {
  public:
    struct RunStats {
        int attempted = 0;
        int uploaded = 0;
        int skipped = 0;
        int failed = 0;
        bool budget_hit = false;
        bool byte_budget_hit = false;
        int64_t bytes_charged = 0;  // only when a byte limit applies, retries counted once
        bool cancelled = false;
        bool safe_lock = false;
        bool wifi_blocked = false;
    };

    struct Counters {
        int pending = 0;
        int uploading = 0;
        // t2: uploads whose body reached 100% and whose response wait / verify /
        // journal / meta snapshot now runs on the background post pool. These
        // items are NOT counted in uploading; bytes_done already includes them.
        int post_processing = 0;
        int done = 0;    // ok + skip
        int failed = 0;  // terminal failures
        int local_changed = 0;  // subset requiring a fresh stability check
        int skipped = 0;  // v2: subset of done that was already in the cloud
        int64_t bytes_total = 0;  // sum of sizes of all tracked items
        // Sum of body bytes actually written to the network across every item
        // and attempt. Unlike bytes_total this is real traffic, and it keeps
        // the amount uploaded even when the item ends as remote_same/skip.
        int64_t bytes_sent = 0;
        // v2: bytes_done counts the same traffic PLUS the in-flight bytes of the
        // running PUT, so the App's total bar moves while a file uploads;
        // speed_bps is sampled over kUploadSpeedWindowMs.
        int64_t bytes_done = 0;
        int64_t speed_bps = 0;
        int64_t updated_at_ms = 0;
    };

    Queue(QueueConfig config, DavOps* dav, QueueClock* clock, QueueSleeper* sleeper,
          WifiCheck* wifi);
    ~Queue();
    Queue(const Queue&) = delete;
    Queue& operator=(const Queue&) = delete;

    // Opens/creates queue.jsonl, replays queue.snap + the journal, then compacts.
    bool open(std::string* err);
    void close();

    // Idempotent by path: an unchanged (size,mtime) record keeps its state, a
    // changed one resets to pending. Returns false only on a bad path/IO error.
    // Match only durable queue entries for the current target/reset generation.
    // Read-only snapshot for trash checks. Never opens the writable journal.
    bool load_receipts();
    bool receipt(const std::string& rel, int64_t deleted_ms, int64_t* size, std::string* sha) const;
    bool admit_known(const std::string& path, int64_t size, int64_t mtime);
    bool enqueue(const std::string& rel_path, int64_t size, int64_t mtime, std::string* err);

    // OS4 progress: the upload lane reports only the CURRENT round, never the
    // durable queue's 10k-item history. begin_session() clears every old mark
    // and adopts unfinished items (they still run in this round); enqueue()
    // marks new/changed items; completed history is not counted. The durable
    // all-time counters()/items() remain for logs and /queue.
    void begin_session();
    Counters session_counters() const;
    std::vector<QueueItemView> session_items() const;

    // Uploads ready items until the budget is hit, the queue drains, cancel is
    // set or SAFE_LOCK appears. Retries happen in place with backoff.
    // A self-drive scan may issue several file batches under one byte cap.
    RunStats run(std::atomic<bool>* cancel, int64_t prior_batch_bytes = 0);

    Counters counters() const;
    std::vector<QueueItemView> items() const;
    std::string remote_url(const std::string& rel_path) const;

    size_t journal_records() const;
    size_t unknown_ops() const;
    size_t dropped_paths() const;
    bool safe_lock_present() const;

    // Writes queue.snap (tmp+fsync+rename) and truncates queue.jsonl.
    bool compact(std::string* err);

    // P2.9: refuse to upload a Xiaomi-native slimmed preview (a low-res copy the
    // system gallery wrote into the cloud row) as if it were the original. The
    // lookup is a read-only gallery.db snapshot query, so this adds 0 DB writes.
    // nullptr (the default) disables the check entirely.
    void set_mi_preview_guard(preview::MiPreviewGuard* guard) { mi_guard_ = guard; }
    preview::MiPreviewGuard* mi_preview_guard() const { return mi_guard_; }

  private:
    struct Item {
        std::string path;
        int64_t size = 0;
        int64_t mtime = 0;
        ItemState state = ItemState::Pending;
        int attempts = 0;
        int64_t retry_at_ms = 0;
        std::string reason;
        std::string sha256;
        int64_t remote_size = -1;
        int64_t sent = 0;  // network bytes actually sent (sum over attempts)
        int64_t live = 0;  // bytes of the current attempt (progress sink)
        int64_t ts = 0;
        bool in_flight = false;
        // t2: an item retried from the post pool is re-picked by the scheduler
        // but must not consume the run budget / attempted count twice.
        bool budget_counted = false;
        // True while this item belongs to the current upload round (runtime
        // only; never persisted to queue.snap/jsonl).
        int64_t recheck_id = 0;
        bool session = false;
    };

    Counters counters_locked(bool session_only) const;
    std::vector<QueueItemView> items_locked(bool session_only) const;

    bool load_snapshot(std::string* err);
    bool replay_journal(std::string* err);
    bool replay_line(const std::string& line, bool* ok);
    bool append_event(const std::string& line, std::string* err);
    bool compact_locked(std::string* err);
    void process(Item* item, std::atomic<bool>* cancel, RunStats* stats,
                 std::atomic<int>* uploaded, std::atomic<int>* skipped,
                 std::atomic<int>* failed);
    struct RemoteProbe {
        int status = 0;          // effective HTTP status (HEAD or PROPFIND)
        std::string code;        // stable short code when status == 0
        int64_t size = -1;       // remote size when size_known
        bool size_known = false;
        bool absent = false;     // definitive 404
        bool via_propfind = false;
        std::string retry_after;
    };
    // HEAD first; on 3xx/403/405/501, a 2xx without Content-Length, or a
    // transport failure/timeout falls back to PROPFIND Depth:0. Logs one
    // remote_check line per method actually used.
    RemoteProbe probe_remote(const std::string& url, int64_t local_size,
                             std::atomic<bool>* cancel);
    bool handle_failure(Item* item, int attempt, const std::string& code,
                        int64_t forced_delay_ms);
    // t2 async post-processing (upload). A PostJob owns the still-outstanding
    // PUT handle (if any) and runs on the background pool: wait for the server's
    // response, verify via PROPFIND, late-landing recheck, journal + meta.
    struct PostJob {
        FileRevision revision{};
        std::string path;
        std::string url;
        int64_t size = 0;
        int64_t mtime = 0;
        int attempt = 0;
        bool mkcol_done = false;
        std::string sha256;
        DavResult result;
        std::unique_ptr<DavOps::PutHandle> handle;
        std::atomic<bool>* cancel = nullptr;
        std::atomic<int>* uploaded = nullptr;
        std::atomic<int>* failed = nullptr;
    };
    void enqueue_post(PostJob job);
    void run_post(PostJob* job);
    void post_fail(Item* item, PostJob* job, const std::string& code,
                   int64_t forced_delay_ms = 0);
    bool post_late_landing(Item* item, PostJob* job);
    void return_to_pending(Item* item, const char* reason);
    void cancel_attempt(Item* item, int attempt);
    void skip_item(Item* item, const char* reason, const std::string& sha = {});
    void ok_item(Item* item, const std::string& sha256);
    void terminal(Item* item, const std::string& code);
    // "" when the local bytes may be uploaded, else the skip reason
    // ("slim_preview", "slim_preview_hash", "slim_size_unknown", "slim_ledger").
    const char* slim_skip_reason(const std::string& abs_path, int64_t local_size);
    bool ensure_parent_dirs(const std::string& rel_path);
    std::string local_abs(const std::string& rel_path) const;
    std::string parent_url(const std::string& rel_path) const;
    // P0.5: appends one sidecar snapshot line for an uploaded file (read-only
    // gallery.db lookup + local EXIF). Must be called without mu_ held: the DB
    // probe and the ledger do their own I/O. Fail-open.
    void capture_meta_snapshot(const std::string& rel_path, int64_t size, int64_t mtime,
                               const std::string& sha256);
    bool meta_config_ready();
    // mgs-meta/2 (§7): write/refresh the remote sidecar after a verified upload.
    // Never fails the upload: on failure the write is queued in
    // metadata_v2_state.json pendingMetaWrites for the backfill worker.
    void write_upload_sidecar(const std::string& rel_path, int64_t size, int64_t mtime,
                              const std::string& sha256);
    std::string meta_url(const std::string& rel_path) const;
    // Live PUT progress sink installed on dav_. Maps local_abs back to a queue
    // row, throttles to >=64 KiB or >=250 ms, and records the in-flight bytes.
    // Called from the PUT worker thread, never with mu_ held.
    void note_put_progress(const std::string& local_abs, int64_t sent, int64_t total);
    std::string rel_from_abs(const std::string& abs_path) const;
    // Speed sampling for Counters::speed_bps; requires mu_ held.
    int64_t sample_speed_locked(int64_t now_ms, int64_t bytes_done) const;
    int64_t now_ms() const;
    uint32_t next_random();
    bool cancel_requested(std::atomic<bool>* cancel) const;
    // True when abs was landed by the module download lane at exactly size.
    // Such files are excluded from uploads (they already exist on WebDAV).
    bool origin_downloaded(const std::string& abs, int64_t size) const;
    // Single-host PUT gate: at most 2 concurrent PUTs even with 3-4 workers.
    bool acquire_put_slot(std::atomic<bool>* cancel);
    void release_put_slot();

    QueueConfig config_;
    DavOps* dav_ = nullptr;
    QueueClock* clock_ = nullptr;
    QueueSleeper* sleeper_ = nullptr;
    WifiCheck* wifi_ = nullptr;

    mutable std::mutex mu_;
    std::map<std::string, Item> items_;
    std::string data_dir_;
    std::string jsonl_path_;
    std::string snap_path_;
    std::string snap_tmp_path_;
    int jsonl_fd_ = -1;
    size_t records_ = 0;
    int unsynced_ = 0;
    size_t unknown_ops_ = 0;
    size_t dropped_paths_ = 0;
    uint32_t rng_ = 0x9e3779b9u;
    std::mutex put_mu_;
    std::condition_variable put_cv_;
    int put_active_ = 0;
    static constexpr int kMaxPutPerHost = 2;
    // t2 background post-processing pool (upload). Created per run() and
    // drained/joined before run() returns, so no job outlives its atomics.
    std::mutex post_mu_;
    std::condition_variable post_cv_;
    std::deque<PostJob> post_jobs_;
    std::vector<std::thread> post_threads_;
    bool post_stop_ = false;
    std::atomic<int> post_outstanding_{0};
    std::mutex rng_mu_;
    // Live progress throttle + speed window (guarded by mu_).
    mutable int64_t progress_at_ms_ = 0;
    mutable int64_t speed_at_ms_ = 0;
    mutable int64_t speed_bytes_ = 0;
    mutable int64_t speed_bps_ = 0;
    // P0.5 sidecar snapshot state (inert unless <data_dir>/meta_snapshot.json
    // enables capture).
    MetaOptions meta_options_;
    MetaLedger meta_ledger_;
    std::mutex meta_mu_;
    bool meta_ready_ = false;
    // P2.8 anti-re-upload guard: the slim ledger, (re)loaded when the file
    // changes and consulted before every PUT. An unreadable ledger fails closed
    // (no upload at all) because pushing a preview over the cloud original
    // cannot be undone. slim_mu_ guards the index and the cached stat.
    // P2.9 Xiaomi-native preview guard (borrowed, may be null).
    preview::MiPreviewGuard* mi_guard_ = nullptr;
    std::mutex slim_mu_;
    slim::LedgerIndex slim_index_;
    // Downloaded/recovered origin ledger (loaded in open(), read-only while the
    // queue runs). Matches exact absolute path + size.
    origin::Index origin_index_;
    bool slim_ledger_ok_ = true;
    int64_t slim_ledger_size_ = -1;
    int64_t slim_ledger_mtime_ = -1;
};

// True only for mode==upload with a valid config and no SAFE_LOCK/CRASH.
bool queue_start_allowed(const GuardState& guard);

}  // namespace mgs
