#include "event_watcher.h"

#include <cstdio>
#include <cstring>
#include <mutex>
#include <thread>
#include <vector>

#include "frb_hook.h"
#include "maps_base.h"
#include "ro_snapshot.h"
#include "sqlite_ro.h"

#if !defined(_WIN32)
#include <fcntl.h>
#include <poll.h>
#include <sys/inotify.h>
#include <unistd.h>
#include <chrono>
#include <ctime>
#endif

namespace mgs {

const char* p1a_source_name(P1aSource source) {
    switch (source) {
        case P1aSource::Wal: return "wal";
        case P1aSource::StatusCallback: return "callback";
        case P1aSource::Network: return "network";
        case P1aSource::PollFallback: return "poll";
    }
    return "unknown";
}

// --- Debouncer --------------------------------------------------------------

Debouncer::Debouncer(const DebounceConfig& config) : config_(config) {
    if (config_.quiet_ms < 0) config_.quiet_ms = 0;
    if (config_.max_hold_ms < config_.quiet_ms) config_.max_hold_ms = config_.quiet_ms;
    if (config_.max_pending < 1) config_.max_pending = 1;
}

void Debouncer::notify(int64_t now_ms) {
    if (pending_ == 0) first_event_ms_ = now_ms;
    last_event_ms_ = now_ms;
    // Saturate: 500+ notifications in one burst must not grow anything.
    if (pending_ < config_.max_pending) ++pending_;
}

void Debouncer::reset() {
    pending_ = 0;
    last_event_ms_ = -1;
    first_event_ms_ = -1;
}

bool Debouncer::due(int64_t now_ms) const {
    if (pending_ == 0) return false;
    if (now_ms - last_event_ms_ >= config_.quiet_ms) return true;
    // A WAL that never goes quiet is still reported once per max_hold window.
    return now_ms - first_event_ms_ >= config_.max_hold_ms;
}

bool Debouncer::take(int64_t now_ms) {
    if (!due(now_ms)) return false;
    reset();
    return true;
}

// --- CountDiff --------------------------------------------------------------

bool CountDiff::update(int64_t count, int64_t* delta) {
    if (count < 0) return false;  // an unreadable count neither seeds nor triggers
    if (last < 0) {
        last = count;
        return false;
    }
    const int64_t change = count - last;
    last = count;
    if (change == 0) return false;
    if (delta) *delta = change;
    return true;
}

// --- ThrottleGate -----------------------------------------------------------

ThrottleGate::ThrottleGate(const ThrottleConfig& config) : config_(config) {
    if (config_.min_interval_ms < 0) config_.min_interval_ms = 0;
    if (config_.min_global_ms < 0) config_.min_global_ms = 0;
    if (config_.max_per_minute < 1) config_.max_per_minute = 1;
    for (auto& last : last_ms_) last = -1;
}

ThrottleDecision ThrottleGate::admit(P1aSource source, int64_t now_ms) {
    ThrottleDecision decision;
    const int index = static_cast<int>(source);
    if (index < 0 || index >= kP1aSourceCount) return decision;
    bool allowed = true;
    if (last_ms_[index] >= 0 && now_ms - last_ms_[index] < config_.min_interval_ms) allowed = false;
    if (allowed && last_global_ms_ >= 0 && now_ms - last_global_ms_ < config_.min_global_ms) {
        allowed = false;
    }
    if (allowed) {
        if (window_start_ms_ < 0 || now_ms - window_start_ms_ >= 60000) {
            window_start_ms_ = now_ms;
            window_count_ = 0;
        }
        if (window_count_ >= config_.max_per_minute) allowed = false;
    }
    if (!allowed) {
        ++suppressed_[index];
        return decision;
    }
    decision.allowed = true;
    decision.suppressed = suppressed_[index];
    suppressed_[index] = 0;
    last_ms_[index] = now_ms;
    last_global_ms_ = now_ms;
    ++window_count_;
    return decision;
}

int ThrottleGate::suppressed(P1aSource source) const {
    const int index = static_cast<int>(source);
    if (index < 0 || index >= kP1aSourceCount) return 0;
    return suppressed_[index];
}

int ThrottleGate::suppressed_total() const {
    int total = 0;
    for (int i = 0; i < kP1aSourceCount; ++i) total += suppressed_[i];
    return total;
}

// --- formatting -------------------------------------------------------------

std::string p1a_format_event(const P1aEvent& event, bool dry_run) {
    char line[320];
    std::snprintf(line, sizeof(line),
                  "p1a_event src=%s reason=%s count=%lld delta=%lld suppressed=%d dry_run=%d",
                  p1a_source_name(event.source),
                  event.reason && *event.reason ? event.reason : "unknown",
                  static_cast<long long>(event.count), static_cast<long long>(event.delta),
                  event.suppressed, dry_run ? 1 : 0);
    return line;
}

std::string p1a_json_escape(const std::string& text) {
    std::string out;
    out.reserve(text.size() + 8);
    for (const char raw : text) {
        const unsigned char c = static_cast<unsigned char>(raw);
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char escaped[8];
                    std::snprintf(escaped, sizeof(escaped), "\\u%04x", c);
                    out += escaped;
                } else {
                    out += raw;
                }
        }
    }
    return out;
}

std::string p1a_status_json(const P1aStatus& status) {
    char numbers[512];
    std::snprintf(numbers, sizeof(numbers),
                  "\"enabled\":%s,\"dry_run\":%s,\"watch_ok\":%s,\"hooks_active\":%s,"
                  "\"hooks_installed\":%d,\"version_ok\":%s,\"events\":%lld,"
                  "\"suppressed\":%lld,\"wal_events\":%lld,"
                  "\"queries\":%lld,\"callback_calls\":[%lld,%lld],\"last_event_at\":%lld,"
                  "\"local_flag0_count\":%lld",
                  status.enabled ? "true" : "false", status.dry_run ? "true" : "false",
                  status.watch_ok ? "true" : "false", status.hooks_active ? "true" : "false",
                  status.hooks_installed, status.version_ok ? "true" : "false",
                  static_cast<long long>(status.events),
                  static_cast<long long>(status.suppressed),
                  static_cast<long long>(status.wal_events),
                  static_cast<long long>(status.queries),
                  static_cast<long long>(status.callback_calls[0]),
                  static_cast<long long>(status.callback_calls[1]),
                  static_cast<long long>(status.last_event_at),
                  static_cast<long long>(status.local_flag0_count));
    std::string out = "{";
    out += numbers;
    out += ",\"last_source\":\"";
    out += p1a_json_escape(status.last_source);
    out += "\",\"last_reason\":\"";
    out += p1a_json_escape(status.last_reason);
    out += "\",\"snapshot_ok\":";
    out += status.snapshot_ok ? "true" : "false";
    if (!status.snapshot_error.empty()) {
        out += ",\"snapshot_error\":\"";
        out += p1a_json_escape(status.snapshot_error);
        out += "\"";
    }
    out += ",\"off_reason\":\"";
    out += p1a_json_escape(status.off_reason);
    out += "\"}";
    return out;
}

// --- P1aCycle ---------------------------------------------------------------

P1aCycle::P1aCycle(const P1aCycleConfig& config, int64_t start_ms)
    : config_(config), debouncer_(config.debounce), gate_(config.throttle) {
    if (config_.poll_ms < 1000) config_.poll_ms = 1000;
    // The first tick seeds the baseline (CountDiff does not trigger on seed).
    next_poll_ms_ = start_ms;
    status_.local_flag0_count = -1;
}

void P1aCycle::on_wal_event(int64_t now_ms) {
    debouncer_.notify(now_ms);
    ++status_.wal_events;
}

P1aCycle::Request P1aCycle::tick(int64_t now_ms) {
    Request request;
    if (debouncer_.take(now_ms)) {
        request.query = true;
        request.source = P1aSource::Wal;
        return request;
    }
    if (now_ms >= next_poll_ms_) {
        request.query = true;
        request.source = P1aSource::PollFallback;
        next_poll_ms_ = now_ms + config_.poll_ms;
    }
    return request;
}

bool P1aCycle::on_count(P1aSource source, int64_t count, int64_t now_ms, P1aEvent* out) {
    ++status_.queries;
    int64_t delta = 0;
    const bool changed = diff_.update(count, &delta);
    if (count >= 0) status_.local_flag0_count = count;
    if (!changed) return false;
    return admit(source, "count_changed", count, delta, now_ms, out);
}

bool P1aCycle::on_hook_totals(int64_t app_calls, int64_t dart_calls, int64_t now_ms,
                              P1aEvent* out) {
    if (app_calls < 0) app_calls = 0;
    if (dart_calls < 0) dart_calls = 0;
    status_.callback_calls[0] = app_calls;
    status_.callback_calls[1] = dart_calls;
    const int64_t app_delta = app_calls - last_hook_calls_[0];
    const int64_t dart_delta = dart_calls - last_hook_calls_[1];
    last_hook_calls_[0] = app_calls;
    last_hook_calls_[1] = dart_calls;
    // A counter that moved backwards is not an event (process restart).
    if (app_delta <= 0 && dart_delta <= 0) return false;
    const int64_t delta = (app_delta > 0 ? app_delta : 0) + (dart_delta > 0 ? dart_delta : 0);
    return admit(P1aSource::StatusCallback, "callback_observed", status_.local_flag0_count, delta,
                 now_ms, out);
}

bool P1aCycle::admit(P1aSource source, const char* reason, int64_t count, int64_t delta,
                     int64_t now_ms, P1aEvent* out) {
    const ThrottleDecision decision = gate_.admit(source, now_ms);
    status_.suppressed = gate_.suppressed_total();
    if (!decision.allowed) return false;
    P1aEvent event;
    event.source = source;
    event.reason = reason;
    event.at_ms = now_ms;
    event.count = count;
    event.delta = delta;
    event.suppressed = decision.suppressed;
    if (out) *out = event;
    ++status_.events;
    status_.last_source = p1a_source_name(source);
    status_.last_reason = reason ? reason : "";
    return true;
}

P1aConfig p1a_config_from_guard(const GuardState& state) {
    P1aConfig config;
    // Default off, and never on with an unusable config: the watcher is an
    // explicit operator decision (events.auto_download / events.enabled).
    config.enabled = state.p1a_enabled && state.config_valid;
    config.dry_run = state.patch_dry_run;
    config.patch_write_mode = state.patch_enabled && !state.patch_dry_run;
    config.db_path = std::string(kGalleryDbDir) + "/" + kGalleryDbName;
    return config;
}

bool p1a_hook_gate(const P1aConfig& config, bool version_ok) {
    // Observe-only hook: only write-mode patch (enabled && !dry_run) blocks it.
    return config.hooks_enabled && !config.patch_write_mode && version_ok;
}

}  // namespace mgs

#if !defined(_WIN32)

// ===========================================================================
// Device glue. The host build compiles only the pure logic above.
// ===========================================================================

#include <sys/stat.h>

namespace {
// Only the call counter is kept: the argument registers are deliberately not
// recorded. A relaxed atomic store into an array nothing ever loads is dead
// and clang removes it, so keeping "captured" arguments would be a lie unless
// they were made volatile or exported - neither is worth two extra stores on
// the gallery UI thread. The observer stays a single relaxed increment.
std::atomic<unsigned long long> g_hook_calls[2];
}  // namespace

extern "C" {

// Backup entry points written by the libxposed hook; the naked proxies below
// branch through them so the gallery's own setter still runs unchanged.
__attribute__((visibility("hidden"))) void* mgs_p1a_backup_app = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p1a_backup_dart = nullptr;

// Runs on the gallery UI thread: one relaxed atomic increment. No allocation,
// no lock, no log, no call other than the compiler's own atomic helper, and no
// dereference of the arguments (their layout is unknown), so nothing the
// original setter relies on can be disturbed. Callers still pass both argument
// registers so the observer keeps the plain AAPCS signature.
__attribute__((visibility("hidden"))) void mgs_p1a_observe(int index,
                                                              unsigned long long,
                                                              unsigned long long) {
    if (index < 0 || index > 1) return;
    g_hook_calls[index].fetch_add(1, std::memory_order_relaxed);
}

// Observe-only inline hook proxy. Fail-open: every argument register (x0-x8),
// every floating-point argument register (q0-q7), and the frame pointer and
// link register (x29/x30) are saved, the observer runs, everything is restored,
// and control branches to the original function. Stack arguments are untouched
// because the frame lives below SP.
//
// x30 is essential. Entering the proxy by branch leaves x30 = the gallery
// caller's return address; the bl into the observer overwrites it with a
// proxy-internal address. Without restoring it, the original function's
// prologue saves that internal address as its own return address and its ret
// jumps back into this proxy with the frame already unwound - the setter is
// re-entered with corrupt registers and free() aborts on a tag-truncated
// pointer (t8 tombstone_03/04/05, SIGABRT). The frame is 224 bytes: x0-x7 at
// 0..63, x8 at 64, x29/x30 at 72..87, x18 at 88..95 (the platform register is
// saved too, so a compiler that uses it as scratch in the observer cannot
// corrupt a shadow-call-stack pointer held by the gallery), and q0-q7 at
// 96..223 (16-byte aligned for the q stores). SP stays 16-byte aligned.
// If no backup was installed yet the proxy returns without calling anything
// (the setter call is lost but the process stays alive).
extern "C" __attribute__((naked, noinline, used, visibility("hidden"))) void
mgs_p1a_proxy_app(void) {
    __asm__ __volatile__(
        "sub sp, sp, #224\n"
        "stp x29, x30, [sp, #72]\n"
        "str x18, [sp, #88]\n"
        "stp x0, x1, [sp, #0]\n"
        "stp x2, x3, [sp, #16]\n"
        "stp x4, x5, [sp, #32]\n"
        "stp x6, x7, [sp, #48]\n"
        "str x8, [sp, #64]\n"
        "stp q0, q1, [sp, #96]\n"
        "stp q2, q3, [sp, #128]\n"
        "stp q4, q5, [sp, #160]\n"
        "stp q6, q7, [sp, #192]\n"
        "mov x2, x1\n"
        "mov x1, x0\n"
        "mov x0, #0\n"
        "bl mgs_p1a_observe\n"
        "ldp x0, x1, [sp, #0]\n"
        "ldp x2, x3, [sp, #16]\n"
        "ldp x4, x5, [sp, #32]\n"
        "ldp x6, x7, [sp, #48]\n"
        "ldr x8, [sp, #64]\n"
        "ldp q0, q1, [sp, #96]\n"
        "ldp q2, q3, [sp, #128]\n"
        "ldp q4, q5, [sp, #160]\n"
        "ldp q6, q7, [sp, #192]\n"
        "ldr x18, [sp, #88]\n"
        "ldp x29, x30, [sp, #72]\n"
        "add sp, sp, #224\n"
        "adrp x16, mgs_p1a_backup_app\n"
        "add x16, x16, :lo12:mgs_p1a_backup_app\n"
        "ldr x16, [x16]\n"
        "cbz x16, 99f\n"
        "br x16\n"
        "99:\n"
        "ret\n");
}

extern "C" __attribute__((naked, noinline, used, visibility("hidden"))) void
mgs_p1a_proxy_dart(void) {
    __asm__ __volatile__(
        "sub sp, sp, #224\n"
        "stp x29, x30, [sp, #72]\n"
        "str x18, [sp, #88]\n"
        "stp x0, x1, [sp, #0]\n"
        "stp x2, x3, [sp, #16]\n"
        "stp x4, x5, [sp, #32]\n"
        "stp x6, x7, [sp, #48]\n"
        "str x8, [sp, #64]\n"
        "stp q0, q1, [sp, #96]\n"
        "stp q2, q3, [sp, #128]\n"
        "stp q4, q5, [sp, #160]\n"
        "stp q6, q7, [sp, #192]\n"
        "mov x2, x1\n"
        "mov x1, x0\n"
        "mov x0, #1\n"
        "bl mgs_p1a_observe\n"
        "ldp x0, x1, [sp, #0]\n"
        "ldp x2, x3, [sp, #16]\n"
        "ldp x4, x5, [sp, #32]\n"
        "ldp x6, x7, [sp, #48]\n"
        "ldr x8, [sp, #64]\n"
        "ldp q0, q1, [sp, #96]\n"
        "ldp q2, q3, [sp, #128]\n"
        "ldp q4, q5, [sp, #160]\n"
        "ldp q6, q7, [sp, #192]\n"
        "ldr x18, [sp, #88]\n"
        "ldp x29, x30, [sp, #72]\n"
        "add sp, sp, #224\n"
        "adrp x16, mgs_p1a_backup_dart\n"
        "add x16, x16, :lo12:mgs_p1a_backup_dart\n"
        "ldr x16, [x16]\n"
        "cbz x16, 99f\n"
        "br x16\n"
        "99:\n"
        "ret\n");
}

}  // extern "C"

namespace mgs {
namespace {

constexpr const char* kGalleryLibName = "libapp_gallery.so";

struct HookState {
    int installed = 0;
    bool version_ok = false;
    bool fatal = false;
    bool tried = false;
    const char* off_reason = "";
};

HookState g_hook_state;
std::mutex g_hook_mutex;

int64_t monotonic_ms() {
    using clock = std::chrono::steady_clock;
    return std::chrono::duration_cast<std::chrono::milliseconds>(clock::now().time_since_epoch())
            .count();
}

bool count_row_cb(void* ctx, const SqliteRow& row) {
    if (!ctx || row.empty()) return false;
    *static_cast<int64_t*>(ctx) = sqlite_cell_int(row[0]);
    return false;  // one row is enough
}

int64_t hook_count(int index) {
    if (index < 0 || index > 1) return 0;
    return static_cast<int64_t>(g_hook_calls[index].load(std::memory_order_relaxed));
}

}  // namespace

int p1a_install_hooks(const char* data_dir, const P1aConfig& config) {
    std::lock_guard<std::mutex> lock(g_hook_mutex);
    if (g_hook_state.installed == 2) return 2;
    if (g_hook_state.fatal) return g_hook_state.installed;
    g_hook_state.tried = true;
    if (!config.hooks_enabled) {
        g_hook_state.fatal = true;
        g_hook_state.off_reason = "hooks_disabled";
        return 0;
    }
    if (config.patch_write_mode) {
        // patch.enabled && !patch.dry_run: write mode is M5's business and
        // must not silently grow an observer.
        g_hook_state.fatal = true;
        g_hook_state.off_reason = "patch_write_mode";
        engine_log(data_dir, "p1a_hook_off reason=patch_write_mode");
        return 0;
    }

    std::vector<MapsRegion> regions;
    if (maps_read_self(&regions) == 0) {
        g_hook_state.fatal = true;
        g_hook_state.off_reason = "maps_unreadable";
        engine_log(data_dir, "p1a_hook_off reason=maps_unreadable");
        return 0;
    }
    ExportGuard app_guard;
    ExportGuard dart_guard;
    if (!maps_export_guard(kAppSetDownloadStatusCallbackVaddr,
                           "AppInterfaceRef_set_download_status_callback",
                           kSetDownloadStatusCallbackWords, &app_guard) ||
        !maps_export_guard(kDartSetDownloadStatusCallbackVaddr,
                           "DartDataService_set_download_status_callback",
                           kSetDownloadStatusCallbackWords, &dart_guard)) {
        g_hook_state.fatal = true;
        g_hook_state.off_reason = "guard_decode_failed";
        engine_log(data_dir, "p1a_hook_off reason=guard_decode_failed");
        return 0;
    }
    // Base selection + version check in one pass: the base must carry the ELF
    // header AND both export prologues. On H4 three offset==0 mappings exist
    // and only the one belonging to the executable load verifies, so a base is
    // never guessed from a single mapping.
    const ExportGuard guards[2] = {app_guard, dart_guard};
    MapsBaseSearchStats stats;
    const uintptr_t base = maps_find_verified_base(regions, kGalleryLibName, maps_read_self_mem,
                                                   nullptr, guards, 2, &stats);
    if (base == 0) {
        if (stats.elf_headers == 0) {
            const int read_errno = maps_last_read_errno();
            // candidates > 0 but no ELF header means the mappings are there and
            // the memory read failed (EACCES on /proc/self/mem before the
            // process_vm_readv fix); candidates == 0 means the library is not
            // mapped yet. Both stay retryable.
            g_hook_state.off_reason =
                    (stats.candidates > 0 && read_errno != 0) ? "mem_unreadable" : "base_not_found";
            // The install loop retries every 500 ms; log the first few attempts
            // and then one in twenty so engine.log can prove what happened
            // without a 120-line flood.
            static int diag_attempts = 0;
            ++diag_attempts;
            if (diag_attempts <= 3 || diag_attempts % 20 == 0) {
                engine_log(data_dir,
                           "p1a_hook_off reason=%s candidates=%d elf=0 read=%s errno=%d attempt=%d",
                           g_hook_state.off_reason, stats.candidates, maps_read_self_mode(),
                           read_errno, diag_attempts);
            }
            return 0;
        }
        // Version changed: every offset in the table is suspect, so nothing is
        // hooked and the observer stays off until the table is rebuilt.
        g_hook_state.fatal = true;
        g_hook_state.version_ok = false;
        g_hook_state.off_reason = "version_mismatch";
        engine_log(data_dir,
                   "p1a_hook_off reason=version_mismatch target=download_callback "
                   "candidates=%d elf=%d expected=%s",
                   stats.candidates, stats.elf_headers, kSetDownloadStatusCallbackWords);
        return 0;
    }
    g_hook_state.version_ok = true;
    engine_log(data_dir,
               "p1a_version_ok base=0x%llx candidates=%d elf=%d exports=2 bytes=16 match=2",
               static_cast<unsigned long long>(base), stats.candidates, stats.elf_headers);

    const FrbHookApi api = frb_hook_api();
    if (!api.hook) {
        g_hook_state.fatal = true;
        g_hook_state.off_reason = "no_hook_api";
        engine_log(data_dir, "p1a_hook_off reason=no_hook_api");
        return 0;
    }
    if (!p1a_hook_gate(config, g_hook_state.version_ok)) {
        g_hook_state.fatal = true;
        g_hook_state.off_reason = "gate_off";
        engine_log(data_dir, "p1a_hook_off reason=gate_off");
        return 0;
    }

    mgs_p1a_backup_app = nullptr;
    int rc = api.hook(reinterpret_cast<void*>(base + kAppSetDownloadStatusCallbackVaddr),
                      reinterpret_cast<void*>(&mgs_p1a_proxy_app), &mgs_p1a_backup_app);
    if (rc != 0 || !mgs_p1a_backup_app) {
        g_hook_state.fatal = true;
        g_hook_state.off_reason = rc != 0 ? "install_failed" : "no_backup";
        engine_log(data_dir, "p1a_hook_off reason=%s target=app idx=0 rc=%d",
                   g_hook_state.off_reason, rc);
        mgs_p1a_backup_app = nullptr;
        return 0;
    }

    mgs_p1a_backup_dart = nullptr;
    rc = api.hook(reinterpret_cast<void*>(base + kDartSetDownloadStatusCallbackVaddr),
                  reinterpret_cast<void*>(&mgs_p1a_proxy_dart), &mgs_p1a_backup_dart);
    if (rc != 0 || !mgs_p1a_backup_dart) {
        // Keep the pair consistent: one observation hook alone misses events.
        if (api.unhook && mgs_p1a_backup_app) api.unhook(mgs_p1a_backup_app);
        mgs_p1a_backup_app = nullptr;
        mgs_p1a_backup_dart = nullptr;
        g_hook_state.fatal = true;
        g_hook_state.off_reason = rc != 0 ? "install_failed" : "no_backup";
        engine_log(data_dir, "p1a_hook_off reason=%s target=dart idx=1 rc=%d",
                   g_hook_state.off_reason, rc);
        return 0;
    }
    g_hook_state.installed = 2;
    engine_log(data_dir, "p1a_hook_on gate=observe targets=2 idx=0,1");
    return 2;
}

P1aHookReport p1a_hook_report() {
    std::lock_guard<std::mutex> lock(g_hook_mutex);
    P1aHookReport report;
    report.installed = g_hook_state.installed;
    report.version_ok = g_hook_state.version_ok;
    report.fatal = g_hook_state.fatal;
    report.off_reason = g_hook_state.off_reason;
    return report;
}

void p1a_uninstall_hooks() {
    std::lock_guard<std::mutex> lock(g_hook_mutex);
    const FrbHookApi api = frb_hook_api();
    if (api.unhook) {
        if (mgs_p1a_backup_app) api.unhook(mgs_p1a_backup_app);
        if (mgs_p1a_backup_dart) api.unhook(mgs_p1a_backup_dart);
    }
    mgs_p1a_backup_app = nullptr;
    mgs_p1a_backup_dart = nullptr;
    g_hook_state.installed = 0;
}

bool p1a_hooks_active() { return p1a_hook_report().installed > 0; }

namespace {

// One watcher thread. Everything it does is read-only.
struct P1aRuntime {
    std::mutex mutex;
    std::thread thread;
    std::atomic<bool> stop{false};
    bool running = false;
    std::string data_dir;
};

P1aRuntime g_runtime;

int open_wal_watch() {
    const int fd = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    if (fd < 0) return -1;
    // Watch the directory, not the file: the gallery recreates gallery.db-wal
    // on checkpoint, and a watch on a removed inode would go silent.
    const int wd = inotify_add_watch(fd, kGalleryDbDir,
                                     IN_MODIFY | IN_CLOSE_WRITE | IN_ATTRIB | IN_MOVED_TO |
                                             IN_CREATE);
    if (wd < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

void p1a_thread_main(std::string data_dir, P1aStatusSink sink, std::atomic<bool>* cancel,
                     P1aConfig config) {
    P1aCycleConfig cycle_config;
    cycle_config.debounce.quiet_ms = config.debounce_ms;
    cycle_config.throttle.min_interval_ms = config.throttle_ms;
    cycle_config.poll_ms = config.poll_ms;
    P1aCycle cycle(cycle_config, monotonic_ms());
    cycle.status().enabled = true;
    cycle.status().dry_run = config.dry_run;

    // All queries run against a private copy of gallery.db: the live database
    // belongs to the gallery's own SQLite and opening it from here is what
    // crashed the process (see ro_snapshot.h).
    SnapshotPolicy snapshot_policy;
    SnapshotCache gallery_snapshot;
    gallery_snapshot.dir = snapshot_dir_for(data_dir);
    gallery_snapshot.source_db = config.db_path;

    const int watch_fd = open_wal_watch();
    cycle.status().watch_ok = watch_fd >= 0;
    if (watch_fd < 0) cycle.status().off_reason = "wal_watch_unavailable";
    engine_log(data_dir.c_str(),
               "p1a_start watch=%s debounce_ms=%d poll_ms=%d dry_run=%d sqlite=%s "
               "snapshot_dir=%s",
               watch_fd >= 0 ? "on" : "off", config.debounce_ms, config.poll_ms,
               config.dry_run ? 1 : 0, sqlite_ro_available() ? sqlite_ro_lib() : "unavailable",
               gallery_snapshot.dir.c_str());

    int64_t next_hook_try = 0;
    int hook_attempts = 0;
    int64_t next_lock_check = 0;
    int64_t next_publish = 0;
    int64_t last_query_error_ms = -1;
    bool published_event = true;

    while (!g_runtime.stop.load() && !(cancel && cancel->load())) {
        if (watch_fd >= 0) {
            struct pollfd pfd {};
            pfd.fd = watch_fd;
            pfd.events = POLLIN;
            const int ready = poll(&pfd, 1, 50);
            if (ready > 0 && (pfd.revents & POLLIN)) {
                char buffer[4096] __attribute__((aligned(__alignof__(struct inotify_event))));
                ssize_t got = 0;
                while ((got = read(watch_fd, buffer, sizeof(buffer))) > 0) {
                    for (char* p = buffer; p < buffer + got;) {
                        const auto* event = reinterpret_cast<const inotify_event*>(p);
                        if (event->len > 0 &&
                            std::strcmp(event->name, kGalleryDbWalName) == 0) {
                            cycle.on_wal_event(monotonic_ms());
                        }
                        p += sizeof(struct inotify_event) + event->len;
                    }
                }
            }
        } else {
            struct timespec pause {0, 50 * 1000 * 1000};
            nanosleep(&pause, nullptr);
        }

        const int64_t cycle_now = monotonic_ms();
        const P1aCycle::Request request = cycle.tick(cycle_now);
        if (request.query) {
            int64_t count = -1;
            // snapshot_query copies gallery.db (+ -wal) into <data_dir>/ro_snap
            // and queries that private copy; it never opens the live file.
            const SnapshotQueryResult result = snapshot_query(
                    &gallery_snapshot, "SELECT count(*) FROM cloud WHERE localFlag=0", nullptr,
                    count_row_cb, &count, cycle_now, snapshot_policy);
            cycle.status().snapshot_ok = result.ok;
            cycle.status().snapshot_error = result.ok ? std::string() : result.error;
            if (result.ok) {
                P1aEvent event;
                if (cycle.on_count(request.source, count, cycle_now, &event)) {
                    engine_log(data_dir.c_str(), "%s", p1a_format_event(event, config.dry_run).c_str());
                    cycle.status().last_event_at = static_cast<int64_t>(time(nullptr));
                    published_event = true;
                }
            } else if (last_query_error_ms < 0 || cycle_now - last_query_error_ms >= 60000) {
                // One line per minute: a permanently unreadable DB must not
                // flood engine.log.
                last_query_error_ms = cycle_now;
                engine_log(data_dir.c_str(),
                           "p1a_query_failed reason=%s rc=%d retried_wal=%d retried_copy=%d sqlite=%s",
                           result.error.c_str(), result.rc,
                           result.retried_without_wal ? 1 : 0, result.retried_full_copy ? 1 : 0,
                           sqlite_ro_available() ? sqlite_ro_lib() : "unavailable");
            }
        }

        if (cycle.status().hooks_active == false && hook_attempts < 120 &&
            !p1a_hook_report().fatal && cycle_now >= next_hook_try) {
            const int installed = p1a_install_hooks(data_dir.c_str(), config);
            const P1aHookReport report = p1a_hook_report();
            cycle.status().version_ok = report.version_ok;
            cycle.status().hooks_installed = report.installed;
            cycle.status().hooks_active = installed > 0;
            if (installed > 0) {
                cycle.status().off_reason.clear();
            } else if (report.fatal) {
                cycle.status().off_reason = report.off_reason;
                hook_attempts = 120;  // stop retrying
            } else {
                cycle.status().off_reason = report.off_reason;
                ++hook_attempts;
            }
            next_hook_try = cycle_now + 500;
        }

        {
            P1aEvent event;
            const int64_t app_calls = hook_count(0);
            const int64_t dart_calls = hook_count(1);
            if (cycle.on_hook_totals(app_calls, dart_calls, cycle_now, &event)) {
                engine_log(data_dir.c_str(), "%s", p1a_format_event(event, config.dry_run).c_str());
                cycle.status().last_event_at = static_cast<int64_t>(time(nullptr));
                published_event = true;
            }
        }

        if (cycle_now >= next_publish || published_event) {
            next_publish = cycle_now + 1000;
            published_event = false;
            // Re-read the hook layer every publish: a proxy that uninstalled
            // itself must show up as hooks_installed=0 even though this cycle
            // did not attempt an install.
            cycle.status().hooks_installed = p1a_hook_report().installed;
            if (sink.publish) sink.publish(sink.ctx, cycle.status());
        }

        if (cycle_now >= next_lock_check) {
            next_lock_check = cycle_now + 2000;
            const std::string lock = data_dir + "/SAFE_LOCK";
            if (access(lock.c_str(), F_OK) == 0) {
                engine_log(data_dir.c_str(), "p1a_stop reason=safe_lock");
                break;
            }
        }
    }

    if (watch_fd >= 0) close(watch_fd);
    p1a_uninstall_hooks();
    cycle.status().hooks_installed = 0;
    cycle.status().hooks_active = false;
    cycle.status().enabled = false;
    if (sink.publish) sink.publish(sink.ctx, cycle.status());
    engine_log(data_dir.c_str(), "p1a_stop events=%lld suppressed=%lld wal_events=%lld queries=%lld",
               static_cast<long long>(cycle.status().events),
               static_cast<long long>(cycle.status().suppressed),
               static_cast<long long>(cycle.status().wal_events),
               static_cast<long long>(cycle.status().queries));

    std::lock_guard<std::mutex> lock(g_runtime.mutex);
    g_runtime.running = false;
}

}  // namespace

bool p1a_start_for_process(const char* data_dir, const GuardState& state,
                           const P1aStatusSink& sink, std::atomic<bool>* cancel) {
    if (!data_dir || !*data_dir) return false;
    const P1aConfig config = p1a_config_from_guard(state);
    // Two explicit gates on top of the caller's own checks (mgs_native only
    // starts the watcher when the guard is ready): the config switch, and the
    // SAFE_LOCK sentinel. Both fail closed; the default state of a fresh
    // install is "not running".
    if (!config.enabled) {
        engine_log(data_dir, "p1a_skip reason=disabled");
        return false;
    }
    const std::string lock = std::string(data_dir) + "/SAFE_LOCK";
    if (access(lock.c_str(), F_OK) == 0) {
        engine_log(data_dir, "p1a_skip reason=sentinel");
        return false;
    }
    std::lock_guard<std::mutex> lock_guard(g_runtime.mutex);
    if (g_runtime.running) return false;
    g_runtime.data_dir = data_dir;
    g_runtime.stop.store(false);
    g_runtime.running = true;
    // The thread object starts inside the lock; p1a_stop_for_process joins it.
    g_runtime.thread = std::thread(p1a_thread_main, g_runtime.data_dir, sink, cancel, config);
    return true;
}

void p1a_stop_for_process() {
    std::thread worker;
    {
        std::lock_guard<std::mutex> lock(g_runtime.mutex);
        if (!g_runtime.running) return;
        g_runtime.stop.store(true);
        worker = std::move(g_runtime.thread);
    }
    if (worker.joinable()) worker.join();
}

}  // namespace mgs

#else  // _WIN32: host build has no inotify / libxposed glue.

namespace mgs {

int p1a_install_hooks(const char*, const P1aConfig&) { return 0; }
P1aHookReport p1a_hook_report() {
    P1aHookReport report;
    report.off_reason = "unsupported_on_host";
    return report;
}
void p1a_uninstall_hooks() {}
bool p1a_hooks_active() { return false; }
bool p1a_start_for_process(const char*, const GuardState&, const P1aStatusSink&,
                           std::atomic<bool>*) {
    return false;
}
void p1a_stop_for_process() {}

}  // namespace mgs

#endif
