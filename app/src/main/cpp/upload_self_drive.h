// OS4 t11: native upload self-drive.
//
// The old startup path ran one scan+queue round on a detached thread and then
// closed everything. A gallery process that stayed alive therefore never
// noticed new or changed media. This module keeps the startup round and adds a
// 10-minute periodic rescan (same cadence as OS1/OS3 and the t9 download
// self-drive), with a policy gate before any scanner/queue/network work.
//
// The thread is serial: one round at a time, then an interruptible wait. A long
// round can never overlap the next tick and missed ticks are not replayed
// immediately. Host tests inject the clock, interval and log sink.
#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

#include "guard.h"
#include "queue.h"
#include "scanner.h"

namespace mgs {

namespace preview {
class MiPreviewGuard;
}
class StatusStore;

// Production cadence is fixed at 10 minutes. The hidden guard key
// download.self_drive_test_interval_ms (already owned by t9) is the only test
// acceleration knob; no UI maps it and no new config key is introduced.
constexpr int64_t kUploadSelfDriveIntervalMs = 600000;
constexpr int64_t kUploadSelfDriveMinIntervalMs = 500;
constexpr int64_t kUploadSelfDriveMaxIntervalMs = 600000;

int64_t upload_self_drive_normalize_interval(int64_t ms);
int64_t upload_self_drive_interval_from_guard(const GuardState& guard);

// Upload-only policy gate. Precedence is fixed so a multi-failure tick emits
// one deterministic skip reason. Wi-Fi is required only when upload.wifi_only
// is enabled (same meaning as QueueConfig::wifi_only / system_wifi_check()).
enum class UploadSelfDriveGate {
    Allow,
    GuardNotReady,
    ScanDisabled,
    ModeNotUpload,
    ConfigInvalid,
    SafeLock,
    CrashFlag,
    NoUrl,
    WifiDown,
};

const char* upload_self_drive_reason(UploadSelfDriveGate gate);
UploadSelfDriveGate upload_self_drive_gate(const GuardState& guard, bool guard_ready,
                                           bool wifi_up);
bool upload_self_drive_allowed(const GuardState& guard, bool guard_ready, bool wifi_up);

// ---- one upload round (scan journal + queue) --------------------------------
//
// Extracted from the old mgs_native startup thread so host tests can run the
// real Scanner + Queue + StatusStore against a temporary tree and a fake DavOps.
// Each call opens/closes its own Journal and Queue, registers queue providers
// only after Queue::open succeeds, and detaches them before returning. Pending
// or failed work remains visible as a bounded snapshot until the next scan.
struct UploadRoundConfig {
    ScanConfig scan;
    QueueConfig queue;
    std::string journal_path;
    // WebDAV credentials are passed to make_dav_ops and never logged.
    std::string webdav_user;
    std::string webdav_pass;
    bool upload = true;  // true under the self-drive gate; false = scan only
};

struct UploadRoundStats {
    int dirs = 0;
    int files = 0;
    int candidates = 0;
    int queued = 0;
    int skipped_origin = 0;  // local files excluded as module-downloaded/slim
    bool scanned = false;
    bool cancelled = false;
    bool journal_failed = false;
    bool queue_open_failed = false;
    bool queue_ran = false;
    int64_t revisit_ms = 0;
    int64_t duration_ms = 0;  // filled by UploadSelfDrive around run_upload_round
};

struct UploadRoundHooks {
    // mgs-native.log / engine.log sinks. Neither receives media paths, remote
    // names, URLs or credentials.
    std::function<void(const std::string&)> log;
    std::function<void(const std::string&)> engine_log;
    // Optional seams for tests; production uses make_dav_ops/system_wifi_check.
    std::function<DavOps*(const dav::Options&, const std::string&, const std::string&)> make_dav;
    std::function<WifiCheck*()> wifi;
    StatusStore* status = nullptr;
    preview::MiPreviewGuard* mi_guard = nullptr;
    // metadata-v2-spec §8: after the upload round, run one synchronous
    // backfill pass (same thread, bounded by max_files; never blocks the
    // queue — it starts only after the queue closed). Empty in tests that do
    // not exercise the backfill.
    std::function<void()> meta_backfill_round;
};

UploadRoundStats run_upload_round(const UploadRoundConfig& config, const UploadRoundHooks& hooks,
                                  std::atomic<bool>* cancel);

// ---- self-drive thread ------------------------------------------------------

// Interruptible wait seam. Production uses condition_variable::wait_for; tests
// use a virtual clock and advance it explicitly, so no test sleeps 10 minutes.
class UploadSelfDriveClock {
  public:
    virtual ~UploadSelfDriveClock() = default;
    virtual void prepare() {}
    virtual bool media_event() const { return false; }
    // Waits up to ms unless stop becomes true. Returns true when stopped.
    virtual bool wait_for(int64_t ms, const std::atomic<bool>& stop) = 0;
    virtual void wake() = 0;
};

class UploadSelfDrive {
  public:
    struct Hooks {
        // Required. Evaluated at the start of every tick, before any scan/queue/
        // network work. A non-Allow result only logs a structured skip line.
        std::function<UploadSelfDriveGate()> gate;
        // Required. Runs the single serial scan+queue round. Never called for a
        // skipped tick and never called concurrently with itself.
        std::function<UploadRoundStats()> run_round;
        // Optional: true exits the loop at the next checkpoint (g_scan_cancel).
        std::function<bool()> cancelled;
        // Structured log line without prefix/newline. Never receive media
        // paths, remote names, URLs or credentials.
        std::function<void(const std::string&)> log;
        // Monotonic milliseconds for duration_ms. Defaults to steady_clock.
        std::function<int64_t()> now_ms;
    };

    UploadSelfDrive(Hooks hooks, int64_t interval_ms,
                    std::unique_ptr<UploadSelfDriveClock> clock = nullptr);
    ~UploadSelfDrive();
    UploadSelfDrive(const UploadSelfDrive&) = delete;
    UploadSelfDrive& operator=(const UploadSelfDrive&) = delete;

    void start();
    void stop();  // idempotent; wakes the wait and joins the thread
    bool running() const;
    void request_round() { clock_->wake(); }
    bool stop_requested() const;
    int64_t interval_ms() const { return interval_ms_; }

  private:
    void loop();
    void emit(const std::string& line) const;
    bool cancelled() const;
    int64_t now_ms() const;

    Hooks hooks_;
    int64_t interval_ms_;
    std::unique_ptr<UploadSelfDriveClock> clock_;
    std::atomic<bool> stop_{false};
    mutable std::mutex mu_;
    std::thread thread_;
    bool started_ = false;
};

}  // namespace mgs
