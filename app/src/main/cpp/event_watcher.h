// P1a: event-driven download triggers (default dry-run: record, never download).
//
// Three triggers feed one throttle gate which is the only place that reports
// to engine.log and /status:
//   1. the two set_download_status_callback exports
//      (AppInterfaceRef@0x1621fa8, DartDataService@0x166b044 - both, or events
//      are lost), observed fail-open through libxposed and gated by
//      patch.dry_run plus the P0.0 byte check;
//   2. inotify(gallery.db-wal) -> 300 ms debounce -> read-only
//      SELECT count(*) FROM cloud WHERE localFlag=0 diffed against the last
//      value (P0.0 S4: 0.6-0.9 s from UI action to the first IN_MODIFY);
//   3. a low-frequency reconciliation poll, because an idle gallery can leave
//      the WAL silent for minutes (P0.0 S4: 120 s = 0 events).
//
// Nothing here downloads, writes config, or touches the album database: the
// count query is a READONLY short connection (sqlite_ro) and a trigger only
// produces a log line plus status counters. P1b consumes events later.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <string>

#include "guard.h"

namespace mgs {

constexpr const char* kGalleryDbDir = "/data/data/com.miui.gallery/databases";
constexpr const char* kGalleryDbName = "gallery.db";
constexpr const char* kGalleryDbWalName = "gallery.db-wal";

enum class P1aSource : int {
    Wal = 0,
    StatusCallback = 1,
    Network = 2,
    PollFallback = 3,
};
constexpr int kP1aSourceCount = 4;
const char* p1a_source_name(P1aSource source);

// --- debounce ---------------------------------------------------------------

struct DebounceConfig {
    int quiet_ms = 300;
    int max_hold_ms = 2000;   // fires even when events never stop
    int max_pending = 10000;  // saturating counter: memory stays bounded
};

class Debouncer {
  public:
    explicit Debouncer(const DebounceConfig& config = DebounceConfig{});
    void notify(int64_t now_ms);
    void reset();
    bool pending() const { return pending_ > 0; }
    int pending_count() const { return pending_; }
    int64_t last_event_ms() const { return last_event_ms_; }
    bool due(int64_t now_ms) const;
    // due() and consumes the window (returns false when nothing is pending).
    bool take(int64_t now_ms);

  private:
    DebounceConfig config_;
    int pending_ = 0;
    int64_t last_event_ms_ = -1;
    int64_t first_event_ms_ = -1;
};

// --- count diff -------------------------------------------------------------

// The first sample only seeds the baseline (the engine starts without one) and
// never triggers. A changed count returns true with the signed delta.
struct CountDiff {
    int64_t last = -1;
    bool seeded() const { return last >= 0; }
    bool update(int64_t count, int64_t* delta);
};

// --- throttle gate ----------------------------------------------------------

// One per-source minimum interval plus a global rate cap, so a busy WAL cannot
// flood engine.log or /status. Suppressed events are counted and carried into
// the next admitted line: nothing is dropped silently.
struct ThrottleConfig {
    int min_interval_ms = 2000;  // per source
    int min_global_ms = 250;     // any source
    int max_per_minute = 120;    // all sources
};

struct ThrottleDecision {
    bool allowed = false;
    int suppressed = 0;
};

class ThrottleGate {
  public:
    explicit ThrottleGate(const ThrottleConfig& config = ThrottleConfig{});
    // Mutates when allowed: records the emission time and clears the counter.
    ThrottleDecision admit(P1aSource source, int64_t now_ms);
    int suppressed(P1aSource source) const;
    int suppressed_total() const;

  private:
    ThrottleConfig config_;
    int64_t last_ms_[kP1aSourceCount] = {};
    int suppressed_[kP1aSourceCount] = {};
    int64_t last_global_ms_ = -1;
    int64_t window_start_ms_ = -1;
    int window_count_ = 0;
};

// --- one reported event -----------------------------------------------------

struct P1aEvent {
    P1aSource source = P1aSource::Wal;
    const char* reason = "";
    int64_t at_ms = 0;
    int64_t count = -1;  // localFlag=0 count, -1 when unknown
    int64_t delta = 0;
    int suppressed = 0;
};

// "p1a_event src=wal reason=count_changed count=13461 delta=2 suppressed=0 dry_run=1"
std::string p1a_format_event(const P1aEvent& event, bool dry_run);

struct P1aStatus {
    bool enabled = false;
    bool dry_run = false;
    bool watch_ok = false;
    // hooks_active: the watcher thread currently sees >=1 live hook.
    bool hooks_active = false;
    // hooks_installed: raw report from the hook layer (0..2). A reader can tell
    // "never tried", "tried and failed" (off_reason) and "installed but the
    // watcher is not running" apart only when both numbers are visible.
    int hooks_installed = 0;
    bool version_ok = false;
    int64_t events = 0;
    int64_t suppressed = 0;
    int64_t wal_events = 0;      // raw inotify notifications
    int64_t queries = 0;         // read-only count queries
    int64_t callback_calls[2] = {0, 0};
    int64_t last_event_at = 0;   // unix seconds, 0 = never
    std::string last_source;
    std::string last_reason;
    int64_t local_flag0_count = -1;
    // The count comes from a private copy of gallery.db (see ro_snapshot.h):
    // the live database is never opened, because that is what crashed the
    // gallery with SIGBUS. snapshot_error explains a failed copy/query.
    bool snapshot_ok = true;
    std::string snapshot_error;
    std::string off_reason;  // why a trigger is inactive ("" when all are on)
};

std::string p1a_json_escape(const std::string& text);
std::string p1a_status_json(const P1aStatus& status);

// --- per-cycle state machine (host-testable, no I/O) ------------------------

struct P1aCycleConfig {
    DebounceConfig debounce;
    ThrottleConfig throttle;
    int64_t poll_ms = 60000;
};

// WAL notification -> debounce -> count query -> diff -> throttle -> event.
// The device thread owns inotify, sqlite and the log; this class owns the
// timing, the diff and the throttle, so the host test can drive it with a
// synthetic clock.
class P1aCycle {
  public:
    P1aCycle(const P1aCycleConfig& config, int64_t start_ms);

    void on_wal_event(int64_t now_ms);

    struct Request {
        bool query = false;
        P1aSource source = P1aSource::PollFallback;
    };
    // Asks the caller for a count when a debounce window closed or the
    // reconciliation poll is due. Calling it never issues I/O itself.
    Request tick(int64_t now_ms);

    // Feeds the count read by the caller. Returns true and fills out when the
    // count changed AND the throttle gate admitted the event.
    bool on_count(P1aSource source, int64_t count, int64_t now_ms, P1aEvent* out);

    // Hook counters are monotonic totals; any increase is one callback event.
    bool on_hook_totals(int64_t app_calls, int64_t dart_calls, int64_t now_ms, P1aEvent* out);

    P1aStatus& status() { return status_; }
    const P1aStatus& status() const { return status_; }
    int pending_wal() const { return debouncer_.pending_count(); }
    int64_t next_poll_ms() const { return next_poll_ms_; }

  private:
    bool admit(P1aSource source, const char* reason, int64_t count, int64_t delta,
               int64_t now_ms, P1aEvent* out);

    P1aCycleConfig config_;
    Debouncer debouncer_;
    CountDiff diff_;
    ThrottleGate gate_;
    int64_t next_poll_ms_ = 0;
    int64_t last_hook_calls_[2] = {0, 0};
    P1aStatus status_;
};

// --- configuration and device glue -----------------------------------------

struct P1aConfig {
    // Explicit switch (config events.auto_download / events.enabled). Default
    // off: the watcher only runs when the operator asked for it, on top of the
    // SAFE_LOCK sentinel check.
    bool enabled = false;
    // The WAL watcher and the poll only read; they are on by default. The two
    // callback hooks observe only; they are blocked only while patch is in
    // write mode (patch.enabled && !patch.dry_run), never by dry_run being off.
    bool watch_enabled = true;
    bool hooks_enabled = true;
    bool dry_run = false;   // patch.dry_run (reported only; not a gate)
    bool patch_write_mode = false;  // patch.enabled && !patch.dry_run
    int debounce_ms = 300;
    int poll_ms = 60000;
    int throttle_ms = 2000;
    std::string db_path;
};
P1aConfig p1a_config_from_guard(const GuardState& state);

// True when the two observe-only callback hooks may be installed: hooks are
// enabled, the patch section is not in write mode, and the P0.0 byte check
// passed. dry_run being false does not block the observer.
bool p1a_hook_gate(const P1aConfig& config, bool version_ok);

struct P1aStatusSink {
    void (*publish)(void* ctx, const P1aStatus& status) = nullptr;
    void* ctx = nullptr;
};

// Installs the two observe-only hooks when the gate and the version check
// allow it. Returns the number of live hooks (0..2). Never throws.
int p1a_install_hooks(const char* data_dir, const P1aConfig& config);

struct P1aHookReport {
    int installed = 0;
    bool version_ok = false;
    // True when retrying cannot help (wrong library version, no hook API, or
    // the dry-run gate is off).
    bool fatal = false;
    const char* off_reason = "";
};
P1aHookReport p1a_hook_report();
void p1a_uninstall_hooks();
bool p1a_hooks_active();

// Starts the watcher thread (inotify + debounce + poll + hook drain). Returns
// false when already running or when data_dir is empty. On the host build this
// is a stub returning false.
bool p1a_start_for_process(const char* data_dir, const GuardState& state,
                           const P1aStatusSink& sink, std::atomic<bool>* cancel);
void p1a_stop_for_process();

}  // namespace mgs
