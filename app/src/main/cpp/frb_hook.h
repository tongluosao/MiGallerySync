// M5: FRB getter number rewrite (optional, default off, dry-run first).
//
// The gallery UI reads "synced media count" and "cloud space total/used" from
// Rust FRB getters exported by libapp_gallery.so. This module installs
// call-through inline hooks (libxposed NativeAPIEntries.hook_func) on those
// getters and rewrites only the numbers inside the wire struct the original
// getter allocated; the pointer itself is never replaced, so FRB's
// allocation/free semantics stay untouched.
//
// Safety model:
//  - Default off: without patch.enabled=true nothing is resolved or hooked.
//  - dry-run first: the hook only records the first 32 bytes of the returned
//    struct (plus readability/caller) and never writes to it.
//  - Writes require an explicit offset (measured in dry-run) and pass range
//    checks (count 0..2*local_media_count, 0<=used<=total, total>0).
//  - Any install failure / empty backup / unreadable pointer unhooks
//    everything and leaves the gallery untouched.
//
// Everything except the device glue (guarded by !_WIN32) is host-testable.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "guard.h"

namespace mgs {

// ---------------------------------------------------------------------------
// Targets

enum class FrbTarget : int {
    SyncedCount = 0,
    CloudTotal = 1,
    CloudUsed = 2,
};
constexpr int kFrbTargetCount = 3;

const char* frb_target_name(FrbTarget target);
const char* frb_target_symbol(FrbTarget target);
// Last path component of the symbol (e.g. "CloudSpaceInfo_get_total"): used as
// a unique-suffix fallback when a gallery update moves the Rust crate path.
const char* frb_target_suffix(FrbTarget target);
bool frb_target_from_index(int index, FrbTarget* out);

// ---------------------------------------------------------------------------
// Configuration (patch section of config.json)

struct FrbPatchConfig {
    bool enabled = false;   // patch.enabled
    bool dry_run = true;    // patch.dry_run (default true until an offset is proven)
    bool synced_count = false;  // patch.synced_count
    bool cloud_space = false;   // patch.cloud_space
    int synced_count_offset = -1;  // -1 = not measured yet -> dry-run only
    int synced_count_width = 8;    // 4 or 8
    int cloud_total_offset = -1;
    int cloud_used_offset = -1;
    int cloud_width = 8;           // 4 or 8
    int probe_limit = 5;           // dry-run records per target (0..20)
    int64_t local_media_count = 0; // upper-bound source for the count check
};

// Copies the patch fields out of the guard state (no side effects).
FrbPatchConfig frb_config_from_guard(const GuardState& state);

// Off / DryRun / Write. DryRun wins over the sub-switches: a dry run probes
// every target so the offsets can be measured.
enum class FrbGate { Off, DryRun, Write };
FrbGate frb_gate(const FrbPatchConfig& cfg);

// Sub-switch check for one target (only meaningful in Write mode).
bool frb_target_enabled(const FrbPatchConfig& cfg, FrbTarget target);

// ---------------------------------------------------------------------------
// Values pushed into the UI

struct FrbValues {
    int64_t synced_count = 0;
    int64_t cloud_total = 0;
    int64_t cloud_used = 0;
};

// Engine-side provider (installed by mgs_native). Called from the gallery UI
// thread; must be cheap and never block on network I/O.
using FrbValueProvider = void (*)(FrbValues* out);
void frb_set_value_provider(FrbValueProvider provider);
FrbValues frb_current_values();

// ---------------------------------------------------------------------------
// Validation

enum class FrbRange {
    Ok = 0,
    NoLocalCount,     // local_media_count <= 0 -> 2x bound unknown
    CountOutOfRange,  // not in 0..2*local_media_count
    TotalNotPositive, // total <= 0
    UsedOutOfRange,   // used < 0 or used > total
};
const char* frb_range_name(FrbRange range);
FrbRange frb_check_range(FrbTarget target, int64_t value, const FrbPatchConfig& cfg,
                         const FrbValues& values);

bool frb_width_ok(int width);
bool frb_span_ok(int offset, int width, size_t len);

enum class FrbPatchOutcome {
    Applied = 0,
    SkipGateOff,
    SkipDryRun,
    SkipSubSwitch,
    SkipNoOffset,
    SkipSpan,
    SkipRange,
    SkipUnreadable,
};
const char* frb_outcome_name(FrbPatchOutcome outcome);

// Writes the little-endian value for target at the configured offset when the
// gate is Write. Never writes in dry-run / when the gate is off.
FrbPatchOutcome frb_apply(FrbTarget target, const FrbPatchConfig& cfg, const FrbValues& values,
                          unsigned char* buf, size_t len, char* reason, size_t reason_len);

// ---------------------------------------------------------------------------
// Dry-run helpers

// True when [addr, addr+len) is covered by a readable mapping in a
// /proc/self/maps text snapshot.
bool frb_maps_readable(const char* maps_text, uintptr_t addr, size_t len);

// Lowercase hex of up to n bytes (n clamped to 32); out gets 2*n+1 bytes.
void frb_hex(const void* data, size_t n, char* out, size_t out_len);

struct FrbProbeRecord {
    FrbTarget target = FrbTarget::SyncedCount;
    int seq = 0;
    uintptr_t ret = 0;
    bool readable = false;
    char hex[65] = {};
    char caller[64] = {};  // basename+offset only, never a full path
    int64_t ts = 0;
};

// Per-target capped dry-run log.
class FrbProbeLog {
  public:
    explicit FrbProbeLog(int limit_per_target);
    bool should_record(FrbTarget target) const;
    bool add(const FrbProbeRecord& record);  // false when the cap is reached
    int count(FrbTarget target) const;
    int total() const { return static_cast<int>(records_.size()); }
    const std::vector<FrbProbeRecord>& records() const { return records_; }
    // "frb_probe target=... seq=... ret=0x... readable=1 hex=... caller=..."
    std::string format(const FrbProbeRecord& record) const;
    // "frb_hook_target name=... vaddr=0x... rt=0x... size=..."
    static std::string format_target_line(const char* name, uint64_t vaddr, uintptr_t rt,
                                          uint64_t size);
    // Same line, but "size=unknown" when .dynsym had no entry for the symbol
    // (a dlsym hit alone gives no size, so 0 must not be read as a real size).
    static std::string format_target_line(const char* name, uint64_t vaddr, uintptr_t rt,
                                          uint64_t size, bool size_known);

  private:
    int limit_;
    std::vector<FrbProbeRecord> records_;
};

// ---------------------------------------------------------------------------
// Bounded install retry (F1: libapp_gallery.so loads after native_init)

// The gallery library is mapped by the Flutter/hyper engine after native_init
// ran, so the first install attempt fails with "library not loaded". The retry
// loop re-attempts at a fixed interval, bounded by max_attempts.
struct FrbRetryPlan {
    int interval_ms = 250;   // pause between attempts
    int max_attempts = 240;  // 240 * 250 ms = 60 s
};

// Result of one install attempt.
enum class FrbAttempt {
    Installed = 0,  // at least one hook is live
    NotLoaded,      // libapp_gallery.so is not mapped yet -> keep retrying
    Failed,         // resolve/install failed -> stop (fail closed)
};

enum class FrbStopReason {
    None = 0,
    SafeLock,  // <data_dir>/SAFE_LOCK appeared
    Cancel,    // the caller's cancel flag was set
    Shutdown,  // the engine tore the hooks down
};
const char* frb_stop_reason_name(FrbStopReason reason);

struct FrbRetryHooks {
    FrbAttempt (*attempt)(void* ctx) = nullptr;
    FrbStopReason (*should_stop)(void* ctx) = nullptr;
    void (*sleep_ms)(int ms) = nullptr;
    void* ctx = nullptr;
};

enum class FrbRetryEnd {
    Installed = 0,
    NotLoaded,  // the library never appeared before max_attempts
    Failed,     // an install attempt failed
    Stopped,    // should_stop asked us to give up
};
const char* frb_retry_end_name(FrbRetryEnd end);

// Runs the bounded retry loop: one immediate attempt, then interval_ms between
// attempts, at most max_attempts attempts. should_stop is checked before every
// attempt (including the first). Pure logic: the host tests inject attempt,
// should_stop and sleep, so no device is needed.
FrbRetryEnd frb_retry_loop(const FrbRetryPlan& plan, const FrbRetryHooks& hooks,
                           int* attempts_out);

// ---------------------------------------------------------------------------
// Hook installation (injectable so the host tests need no device)

struct FrbHookApi {
    int (*hook)(void* target, void* proxy, void** backup) = nullptr;
    int (*unhook)(void* backup) = nullptr;
};

// Process-wide libxposed hook API. native_init() receives it from LSPosed
// (NativeAPIEntries) and stores it here before any install attempt; the device
// install path builds its controller from it. When the API is empty every
// enabled target logs "frb_hook_off target=... reason=no_hook_api" instead of
// failing silently.
void frb_set_hook_api(const FrbHookApi& api);
FrbHookApi frb_hook_api();

struct FrbHookSlot {
    FrbTarget target = FrbTarget::SyncedCount;
    void* addr = nullptr;
    void* backup = nullptr;
    bool installed = false;
};

class FrbHookController {
  public:
    FrbHookController(FrbHookApi api, FrbPatchConfig cfg, FrbProbeLog* probes, FrbValues* values);

    void set_log(void (*log)(const char* line)) { log_ = log; }

    // Installs one hook. On failure the slot is uninstalled again and false is
    // returned (the caller must then tear everything down).
    bool install(FrbTarget target, void* addr, void* proxy);
    bool uninstall(FrbTarget target);
    void uninstall_all();
    bool installed(FrbTarget target) const;
    void* backup(FrbTarget target) const;
    int installed_count() const;
    bool any_installed() const { return installed_count() > 0; }

    // Called from a proxy with the pointer the original getter returned.
    FrbPatchOutcome handle(FrbTarget target, unsigned char* buf, size_t len, char* reason,
                           size_t reason_len);

    const FrbPatchConfig& config() const { return cfg_; }
    void set_values(const FrbValues& values) { *values_ = values; }
    FrbProbeLog* probes() { return probes_; }

  private:
    FrbHookSlot* slot(FrbTarget target);
    const FrbHookSlot* slot(FrbTarget target) const;
    void log(const char* fmt, ...);

    FrbHookApi api_;
    FrbPatchConfig cfg_;
    FrbProbeLog* probes_;
    FrbValues* values_;
    FrbHookSlot slots_[kFrbTargetCount];
    void (*log_)(const char* line) = nullptr;
};

// ---------------------------------------------------------------------------
// Host-testable install loop (production path)
//
// Symbol resolution and proxy selection are injected: the device glue uses
// dlopen/.dynsym, the host tests use a fake table, but both go through the same
// per-target loop. Each target is attempted independently: a missing symbol or
// a failed install only logs "frb_hook_off target=... reason=..." and the loop
// continues; the hooks are torn down only when no target is left installed.

struct FrbInstallOps {
    // Exact symbol lookup. Returns the runtime address, or nullptr when the
    // symbol is absent; fills vaddr/size/size_known when it resolves.
    void* (*resolve)(void* ctx, FrbTarget target, const char* symbol, uint64_t* vaddr,
                     uint64_t* size, bool* size_known) = nullptr;
    // Unique-suffix fallback used when the exact name moved between gallery
    // versions. Returns nullptr when there is no unique match.
    void* (*resolve_suffix)(void* ctx, FrbTarget target, const char* suffix, uint64_t* vaddr,
                            uint64_t* size, bool* size_known, char* name_out,
                            size_t name_len) = nullptr;
    // Replacement entry point passed to the hook API for one target.
    void* (*proxy)(void* ctx, FrbTarget target) = nullptr;
    void* ctx = nullptr;
};

struct FrbLogSink {
    void (*write)(void* ctx, const char* line) = nullptr;
    void* ctx = nullptr;
};

struct FrbInstallResult {
    int targets = 0;     // hooks live after the loop
    int attempted = 0;   // targets enabled for the current gate
    bool any_failed = false;
};

// Installs every enabled target through controller. Emits one
// "frb_hook_on gate=... targets=N probe_limit=..." line when at least one hook
// is live (and never when none is). Returns the per-target counters.
FrbInstallResult frb_install_targets(FrbHookController& controller, const FrbPatchConfig& cfg,
                                     FrbGate gate, const FrbInstallOps& ops,
                                     const FrbLogSink& sink);

// Device glue: resolves the FRB getters in libapp_gallery.so and installs the
// hooks. Returns true when at least one hook is installed. Compiled out on the
// host (no dl_iterate_phdr/dlfcn on MinGW).
bool frb_install_for_process(const char* data_dir, const GuardState& state,
                             int64_t local_media_count);
// Starts the bounded retry thread (F1). Returns false when the gate is off
// (nothing is resolved, no thread starts) or a retry is already running.
bool frb_start_install_retry(const char* data_dir, const GuardState& state,
                             int64_t local_media_count, const FrbRetryPlan& plan,
                             std::atomic<bool>* cancel);
// Stops a running retry thread (idempotent). Called on teardown.
void frb_stop_install_retry();
bool frb_hooks_active();
void frb_uninstall_for_process();

}  // namespace mgs
