#include "upload_self_drive.h"

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstdarg>
#include <cstdio>
#include <ctime>
#include <utility>
#include <vector>

#include "journal.h"
#include "origin_ledger.h"
#include "slim_ledger.h"
#include "status_server.h"

namespace mgs {
namespace {

std::string linef(const char* fmt, ...) __attribute__((format(printf, 1, 2)));
std::string linef(const char* fmt, ...) {
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    std::vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    return std::string(buf);
}

QueueStatus queue_status(const Queue::Counters& c) {
    QueueStatus result;
    result.pending = c.pending;
    result.uploading = c.uploading;
    result.done = c.done;
    result.failed = c.failed;
    result.bytes_total = c.bytes_total;
    result.bytes_sent = c.bytes_sent;
    result.skipped = c.skipped;
    result.bytes_done = c.bytes_done;
    result.speed_bps = c.speed_bps;
    result.post_processing = c.post_processing;
    result.updated_at = c.updated_at_ms / 1000;
    return result;
}

// Keep a bounded, detached snapshot for unfinished work and conflicts. Never
// retain the closed Queue, its DAV client or a reference to the round's hooks.
void finish_status(StatusStore* status, const Queue::Counters& counters) {
    if (!status) return;
    if (counters.pending == 0 && counters.failed == 0) {
        status->clear_queue();
        return;
    }
    auto summary = queue_status(counters);
    summary.speed_bps = 0;
    auto rows = status->queue_items();
    std::erase_if(rows, [](const QueueItemStatus& row) { return row.state == "done"; });
    constexpr size_t kRetainedRows = kMaxQueueLimit;
    if (rows.size() > kRetainedRows) {
        std::stable_partition(rows.begin(), rows.end(),
                              [](const QueueItemStatus& row) { return row.state == "failed"; });
        rows.resize(kRetainedRows);
    }
    status->set_queue_providers(
            [summary](QueueStatus* out) {
                if (!out) return false;
                *out = summary;
                return true;
            },
            [rows = std::move(rows)] { return rows; });
}

class CvUploadSelfDriveClock final : public UploadSelfDriveClock {
  public:
    bool wait_for(int64_t ms, const std::atomic<bool>& stop) override {
        std::unique_lock<std::mutex> lock(mu_);
        if (stop.load()) return true;
        const int64_t wait_ms = ms > 0 ? ms : 0;
        cv_.wait_for(lock, std::chrono::milliseconds(wait_ms),
                     [this, &stop] { return stop.load() || requested_; });
        requested_ = false;
        return stop.load();
    }
    void wake() override {
        std::lock_guard<std::mutex> lock(mu_);
        requested_ = true;
        cv_.notify_all();
    }

  private:
    std::mutex mu_;
    std::condition_variable cv_;
    bool requested_ = false;
};

}  // namespace

int64_t upload_self_drive_normalize_interval(int64_t ms) {
    if (ms < kUploadSelfDriveMinIntervalMs) return kUploadSelfDriveMinIntervalMs;
    if (ms > kUploadSelfDriveMaxIntervalMs) return kUploadSelfDriveMaxIntervalMs;
    return ms;
}

int64_t upload_self_drive_interval_from_guard(const GuardState& guard) {
    return upload_self_drive_normalize_interval(guard.download_self_drive_interval_ms);
}

UploadSelfDriveGate upload_self_drive_gate(const GuardState& guard, bool guard_ready,
                                           bool wifi_up) {
    // Fixed precedence: one deterministic skip reason per tick.
    if (!guard_ready) return UploadSelfDriveGate::GuardNotReady;
    if (!guard.scan_enabled) return UploadSelfDriveGate::ScanDisabled;
    if (!queue_start_allowed(guard)) {
        if (guard.mode != Mode::Upload) return UploadSelfDriveGate::ModeNotUpload;
        if (!guard.config_valid) return UploadSelfDriveGate::ConfigInvalid;
        if (guard.safe_lock) return UploadSelfDriveGate::SafeLock;
        if (guard.crash_flag) return UploadSelfDriveGate::CrashFlag;
        return UploadSelfDriveGate::ConfigInvalid;  // unreachable with current gate
    }
    if (guard.webdav_url.empty()) return UploadSelfDriveGate::NoUrl;
    // Same meaning as QueueConfig::wifi_only: wifi_only=false never blocks on
    // the radio state. The default guard config keeps wifi_only=true.
    if (guard.wifi_only && !wifi_up) return UploadSelfDriveGate::WifiDown;
    return UploadSelfDriveGate::Allow;
}

const char* upload_self_drive_reason(UploadSelfDriveGate gate) {
    switch (gate) {
        case UploadSelfDriveGate::Allow: return "allow";
        case UploadSelfDriveGate::GuardNotReady: return "guard_not_ready";
        case UploadSelfDriveGate::ScanDisabled: return "scan_disabled";
        case UploadSelfDriveGate::ModeNotUpload: return "mode_not_upload";
        case UploadSelfDriveGate::ConfigInvalid: return "config_invalid";
        case UploadSelfDriveGate::SafeLock: return "safe_lock";
        case UploadSelfDriveGate::CrashFlag: return "crash_flag";
        case UploadSelfDriveGate::NoUrl: return "no_url";
        case UploadSelfDriveGate::WifiDown: return "no_wifi";
    }
    return "unknown";
}

bool upload_self_drive_allowed(const GuardState& guard, bool guard_ready, bool wifi_up) {
    return upload_self_drive_gate(guard, guard_ready, wifi_up) == UploadSelfDriveGate::Allow;
}

UploadRoundStats run_upload_round(const UploadRoundConfig& config, const UploadRoundHooks& hooks,
                                  std::atomic<bool>* cancel) {
    UploadRoundStats out;
    const auto emit = [&hooks](const std::string& line) {
        if (hooks.log) hooks.log(line);
    };
    const auto emit_engine = [&hooks](const std::string& line) {
        if (hooks.engine_log) hooks.engine_log(line);
    };

    if (!config.upload || config.queue.base_url.empty()) return out;
    Journal journal;
    std::string err;
    if (!journal.open(config.journal_path, &err)) {
        const std::string line = linef("scan_journal_failed path=%s err=%s",
                                       config.journal_path.c_str(), err.c_str());
        emit(line);
        emit_engine(line);
        out.journal_failed = true;
        return out;
    }

    std::unique_ptr<DavOps> dav;
    std::shared_ptr<Queue> queue;
    ScanConfig scan_config = config.scan;
    // OS4: files landed by this module's download/restore path (the origin
    // sidecar) or holding a SLIMMED local preview (slim ledger) must not be
    // re-queued by the upload scanner. They are neither added to the upload
    // journal nor counted as upload candidates; the Queue's own slim guard
    // remains the fail-closed last line for anything that slips through.
    auto origin_index = std::make_shared<origin::Index>();
    if (!config.queue.data_dir.empty()) {
        origin::load_downloaded(config.queue.data_dir, origin_index.get());
    }
    auto slim_index = std::make_shared<slim::LedgerIndex>();
    if (!config.queue.data_dir.empty()) {
        slim_index->load(config.queue.data_dir, nullptr);
    }
    scan_config.skip_local = [origin_index, slim_index](const std::string& abs, int64_t size,
                                                        int64_t) {
        if (origin::has_downloaded(*origin_index, abs, size)) return true;
        const slim::LedgerEntry* entry = slim_index->find_path(abs);
        return entry && entry->state == slim::SlimState::Slimmed && size > 0 &&
               entry->preview_size == size;
    };
    if (config.upload) {
        QueueConfig queue_config = config.queue;
        queue_config.scanned_only = true;
        DavOps* dav_ptr = hooks.make_dav
                                  ? hooks.make_dav(queue_config.dav_options, config.webdav_user,
                                                   config.webdav_pass)
                                  : make_dav_ops(queue_config.dav_options, config.webdav_user,
                                                 config.webdav_pass);
        dav.reset(dav_ptr);
        WifiCheck* wifi = hooks.wifi ? hooks.wifi() : system_wifi_check();
        if (dav) {
            queue = std::make_shared<Queue>(queue_config, dav.get(), system_clock(),
                                            system_sleeper(), wifi);
            if (hooks.mi_guard) queue->set_mi_preview_guard(hooks.mi_guard);
            std::string queue_err;
            if (!queue->open(&queue_err)) {
                const std::string line =
                        linef("queue_open_failed err=%s", queue_err.c_str());
                emit(line);
                emit_engine(line);
                out.queue_open_failed = true;
                queue.reset();
            } else {
                queue->begin_session();
                scan_config.known = [q = queue.get()](const std::string& rel, int64_t size,
                                                       int64_t mtime) {
                    return q->admit_known(rel, size, mtime);
                };
                scan_config.enqueue = [q = queue.get(), log = hooks.log](
                                               const std::string& rel, int64_t size,
                                               int64_t mtime) {
                    std::string enqueue_err;
                    if (!q->enqueue(rel, size, mtime, &enqueue_err)) {
                        // Never log the relative path (user media); the failure
                        // is reflected in the scan/queue counters.
                        if (log) log("queue_enqueue_failed");
                        return false;
                    }
                    return true;
                };
                const Queue::Counters counters = queue->counters();
                const std::string line =
                        linef("queue_start pending=%d concurrency=%d max_files=%d max_bytes=%lld "
                              "wifi_only=%d overwrite=%d",
                              counters.pending, queue_config.concurrency,
                              queue_config.max_files_per_run,
                              static_cast<long long>(queue_config.max_bytes_per_run),
                              queue_config.wifi_only ? 1 : 0, queue_config.overwrite ? 1 : 0);
                emit(line);
                emit_engine(line);
                if (hooks.status) {
                    std::weak_ptr<mgs::Queue> weak_queue = queue;
                    hooks.status->set_queue_providers(
                            [weak_queue](mgs::QueueStatus* qout) -> bool {
                                const auto q = weak_queue.lock();
                                if (!q || !qout) return false;
                                const mgs::Queue::Counters c = q->session_counters();
                                *qout = queue_status(c);
                                return true;
                            },
                            [weak_queue]() {
                                std::vector<mgs::QueueItemStatus> items;
                                const auto q = weak_queue.lock();
                                if (!q) return items;
                                const int64_t now_ms =
                                        static_cast<int64_t>(time(nullptr)) * 1000;
                                for (const mgs::QueueItemView& view : q->session_items()) {
                                    mgs::QueueItemStatus item;
                                    item.path_hash = dav::Sha256::hex_of(
                                            view.path.data(), view.path.size());
                                    switch (view.state) {
                                        case mgs::ItemState::Pending:
                                            item.state = view.retry_at_ms > now_ms ? "retry"
                                                                                   : "pending";
                                            break;
                                        case mgs::ItemState::Uploading:
                                            item.state = "uploading";
                                            break;
                                        case mgs::ItemState::PostProcessing:
                                            item.state = "post_processing";
                                            break;
                                        case mgs::ItemState::Ok:
                                        case mgs::ItemState::Skip:
                                            item.state = "done";
                                            break;
                                        case mgs::ItemState::Fail:
                                            item.state = "failed";
                                            break;
                                    }
                                    item.size = view.size;
                                    if (view.state == mgs::ItemState::Ok ||
                                        view.state == mgs::ItemState::PostProcessing) {
                                        item.sent = view.size;
                                    } else if (view.state == mgs::ItemState::Uploading) {
                                        item.sent = view.progress;
                                    } else {
                                        item.sent = 0;
                                    }
                                    item.name = view.name;
                                    item.rel = view.path;
                                    item.attempts = view.attempts;
                                    item.next_at =
                                            view.retry_at_ms > 0 ? view.retry_at_ms / 1000 : 0;
                                    item.error = view.reason;
                                    item.updated_at = view.ts / 1000;
                                    items.push_back(std::move(item));
                                }
                                return items;
                            });
                }
            }
        } else {
            const std::string line = linef("queue_open_failed err=%s", "no_dav");
            emit(line);
            emit_engine(line);
            out.queue_open_failed = true;
        }
    }

    if (!queue) return out;
    Scanner scanner(posix_fs_ops(), scan_config, &journal);
    const ScanConfig& eff = scanner.effective_config();
    if (hooks.status) hooks.status->set_scan_state("running");
    emit(linef("scan_start journal=%s cfg_roots=%llu cfg_excludes=%llu roots=%llu excludes=%llu "
               "stability_ms=%lld budget_ms=%lld max_files=%d",
               config.journal_path.c_str(),
               static_cast<unsigned long long>(config.scan.roots.size()),
               static_cast<unsigned long long>(config.scan.excludes.size()),
               static_cast<unsigned long long>(eff.roots.size()),
               static_cast<unsigned long long>(eff.excludes.size()),
               static_cast<long long>(eff.stability_ms),
               static_cast<long long>(eff.budget_ms), eff.max_new_files));
    emit_engine(linef("scan_start roots=%llu excludes=%llu max_files=%d stability_ms=%lld "
                      "budget_ms=%lld",
                      static_cast<unsigned long long>(eff.roots.size()),
                      static_cast<unsigned long long>(eff.excludes.size()), eff.max_new_files,
                      static_cast<long long>(eff.stability_ms),
                      static_cast<long long>(eff.budget_ms)));
    const ScanStats stats = scanner.run(cancel);
    out.scanned = true;
    out.dirs = stats.dirs;
    out.files = stats.files;
    out.candidates = stats.candidates;
    out.queued = stats.queued;
    out.revisit_ms = stats.revisit_ms;
    out.skipped_origin = stats.skipped_origin;
    out.cancelled = stats.cancelled;
    if (hooks.status) {
        ScanStatus scan_status;
        scan_status.state = stats.cancelled ? "cancelled" : "done";
        scan_status.files = stats.files;
        scan_status.queued = stats.queued;
        scan_status.dup = stats.skipped_dup;
        scan_status.errors = stats.errors;
        scan_status.budget_hit = stats.budget_hit;
        scan_status.updated_at = static_cast<int64_t>(time(nullptr));
        hooks.status->set_scan(scan_status);
    }
    emit(linef("scan_done dirs=%d files=%d cand=%d queued=%d origin=%d ext=%d zero=%d "
               "unstable=%d dup=%d excl=%d err=%d budget=%d cancel=%d records=%llu",
               stats.dirs, stats.files, stats.candidates, stats.queued, stats.skipped_origin,
               stats.skipped_ext, stats.skipped_zero, stats.skipped_unstable, stats.skipped_dup,
               stats.skipped_excluded, stats.errors, stats.budget_hit ? 1 : 0,
               stats.cancelled ? 1 : 0,
               static_cast<unsigned long long>(journal.record_count())));
    emit_engine(linef("scan_done dirs=%d files=%d cand=%d queued=%d origin=%d ext=%d zero=%d "
                      "unstable=%d dup=%d excl=%d err=%d budget=%d cancel=%d",
                      stats.dirs, stats.files, stats.candidates, stats.queued,
                      stats.skipped_origin, stats.skipped_ext, stats.skipped_zero,
                      stats.skipped_unstable, stats.skipped_dup, stats.skipped_excluded,
                      stats.errors, stats.budget_hit ? 1 : 0, stats.cancelled ? 1 : 0));
    // A file cap bounds one worker batch, not the time until the next file.
    // Reuse this scan and its live status across batches. A byte budget remains
    // a hard round limit, including when the very first file exceeds it.
    Queue::Counters counters = queue->session_counters();
    int batch = 0;
    int64_t charged = 0;
    for (;;) {
        const int pending_before = counters.pending;
        const Queue::RunStats qs = queue->run(cancel, charged);
        charged += qs.bytes_charged;
        out.queue_ran = true;
        if (qs.cancelled) out.cancelled = true;
        counters = queue->session_counters();
        const bool more = qs.budget_hit && config.queue.max_files_per_run > 0 &&
                !qs.byte_budget_hit && qs.attempted > 0 &&
                counters.pending > 0 && counters.pending < pending_before &&
                !qs.safe_lock && !out.cancelled && !(cancel && cancel->load());
        const std::string line = linef(
                "queue_done attempted=%d uploaded=%d skipped=%d failed=%d budget=%d cancel=%d "
                "safe_lock=%d wifi_blocked=%d pending=%d done=%d failed_total=%d "
                "bytes_total=%lld bytes_sent=%lld post_processing=%d byte_budget=%d batch=%d more=%d",
                qs.attempted, qs.uploaded, qs.skipped, qs.failed, qs.budget_hit ? 1 : 0,
                qs.cancelled ? 1 : 0, qs.safe_lock ? 1 : 0, qs.wifi_blocked ? 1 : 0,
                counters.pending, counters.done, counters.failed,
                static_cast<long long>(counters.bytes_total),
                static_cast<long long>(counters.bytes_sent), counters.post_processing,
                qs.byte_budget_hit ? 1 : 0, ++batch, more ? 1 : 0);
        emit(line);
        emit_engine(line);
        if (!more) break;
    }
    // An interrupted scan or a file replaced during verification needs a fresh
    // stability check. Do not treat a permanent conflict as a reason to rescan.
    if (counters.local_changed > 0 && !out.revisit_ms) out.revisit_ms = 15000;
    finish_status(hooks.status, counters);
    queue->close();
    queue.reset();
    // metadata-v2-spec §8: backfill old remotes after the upload queue is
    // closed (independent connection options, bounded, cancellable).
    if (hooks.meta_backfill_round && !out.cancelled && !out.revisit_ms && counters.pending == 0 &&
        !(cancel && cancel->load()) && !config.queue.data_dir.empty()) {
        hooks.meta_backfill_round();
    }
    journal.close();
    if (hooks.status) {
        const JournalStats js = read_journal_stats(config.queue.data_dir);
        hooks.status->set_journal(js.records, js.bytes);
    }
    return out;
}

UploadSelfDrive::UploadSelfDrive(Hooks hooks, int64_t interval_ms,
                                 std::unique_ptr<UploadSelfDriveClock> clock)
    : hooks_(std::move(hooks)),
      interval_ms_(upload_self_drive_normalize_interval(interval_ms)),
      clock_(std::move(clock)) {
    if (!clock_) clock_ = std::make_unique<CvUploadSelfDriveClock>();
}

UploadSelfDrive::~UploadSelfDrive() { stop(); }

void UploadSelfDrive::emit(const std::string& line) const {
    if (hooks_.log) hooks_.log(line);
}

bool UploadSelfDrive::cancelled() const {
    return hooks_.cancelled && hooks_.cancelled();
}

int64_t UploadSelfDrive::now_ms() const {
    if (hooks_.now_ms) return hooks_.now_ms();
    return std::chrono::duration_cast<std::chrono::milliseconds>(
                   std::chrono::steady_clock::now().time_since_epoch())
            .count();
}

void UploadSelfDrive::start() {
    std::lock_guard<std::mutex> lock(mu_);
    if (started_) return;
    stop_.store(false);
    started_ = true;
    thread_ = std::thread([this] { loop(); });
}

void UploadSelfDrive::stop() {
    {
        std::lock_guard<std::mutex> lock(mu_);
        stop_.store(true);
    }
    if (clock_) clock_->wake();
    std::thread to_join;
    {
        std::lock_guard<std::mutex> lock(mu_);
        started_ = false;
        if (thread_.joinable()) to_join = std::move(thread_);
    }
    if (to_join.joinable()) to_join.join();
}

bool UploadSelfDrive::running() const {
    std::lock_guard<std::mutex> lock(mu_);
    return started_;
}

bool UploadSelfDrive::stop_requested() const { return stop_.load(); }

void UploadSelfDrive::loop() {
    clock_->prepare();
    bool first = true;
    while (!stop_.load()) {
        if (cancelled()) break;
        int64_t wait_ms = interval_ms_;
        const char* phase = first ? "resume" : (clock_->media_event() ? "media_saved" : "periodic");
        first = false;
        const UploadSelfDriveGate gate =
                hooks_.gate ? hooks_.gate() : UploadSelfDriveGate::GuardNotReady;
        if (gate == UploadSelfDriveGate::Allow) {
            const int64_t started_ms = now_ms();
            emit(linef("event=upload_self_drive reason=%s interval_ms=%lld", phase,
                       static_cast<long long>(interval_ms_)));
            UploadRoundStats stats;
            if (hooks_.run_round) stats = hooks_.run_round();
            int64_t elapsed = now_ms() - started_ms;
            if (elapsed < 0) elapsed = 0;
            stats.duration_ms = elapsed;
            if (stats.revisit_ms > 0) {
                wait_ms = std::min(interval_ms_, std::max<int64_t>(1000, stats.revisit_ms));
                emit(linef("event=upload_deferred reason=media_processing interval_ms=%lld",
                           static_cast<long long>(wait_ms)));
            }
            emit(linef("event=upload_self_drive_done reason=%s dirs=%d files=%d cand=%d queued=%d "
                       "duration_ms=%lld cancelled=%d",
                       phase, stats.dirs, stats.files, stats.candidates, stats.queued,
                       static_cast<long long>(stats.duration_ms), stats.cancelled ? 1 : 0));
        } else {
            emit(linef("event=upload_self_drive_skip reason=%s",
                       upload_self_drive_reason(gate)));
        }
        if (stop_.load()) break;
        if (cancelled()) break;
        if (clock_->wait_for(wait_ms, stop_)) break;
    }
}

}  // namespace mgs
