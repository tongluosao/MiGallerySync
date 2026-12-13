// M5: FRB getter number rewrite. See frb_hook.h for the safety model.
#include "frb_hook.h"

#include <atomic>
#include <chrono>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <memory>
#include <string>
#include <thread>

namespace mgs {
namespace {

// libxposed hook entry points, stored once from native_init. Kept as two
// pointer atomics (both are 8 bytes and lock-free) so no 16-byte atomic and no
// libatomic is needed on any ABI.
std::atomic<int (*)(void*, void*, void**)> g_hook_fn{nullptr};
std::atomic<int (*)(void*)> g_unhook_fn{nullptr};

}  // namespace

void frb_set_hook_api(const FrbHookApi& api) {
    g_hook_fn.store(api.hook);
    g_unhook_fn.store(api.unhook);
}

FrbHookApi frb_hook_api() {
    FrbHookApi api;
    api.hook = g_hook_fn.load();
    api.unhook = g_unhook_fn.load();
    return api;
}

namespace {

constexpr int kFrbStructBytes = 0x180;  // wire struct allocated by the getters
constexpr size_t kMaxMapsBytes = 96 * 1024;

void copy_str(char* dst, size_t dstlen, const char* src) {
    if (!dst || dstlen == 0) return;
    if (!src) {
        dst[0] = 0;
        return;
    }
    size_t n = strlen(src);
    if (n >= dstlen) n = dstlen - 1;
    memcpy(dst, src, n);
    dst[n] = 0;
}

}  // namespace

const char* frb_target_name(FrbTarget target) {
    switch (target) {
        case FrbTarget::SyncedCount: return "synced_count";
        case FrbTarget::CloudTotal: return "cloud_total";
        case FrbTarget::CloudUsed: return "cloud_used";
    }
    return "unknown";
}

const char* frb_target_symbol(FrbTarget target) {
    // Gallery 5.4.2.26 .dynsym (verified with llvm-nm -D): the CloudSync getters
    // live under ...__cloud_sync__, the CloudSpaceInfo getters under
    // ...__cloud_space_info__ (two different Rust crates). Mixing them up makes
    // dlsym and the exact .dynsym lookup miss both cloud-space targets.
    switch (target) {
        case FrbTarget::SyncedCount:
            return "frbgen_hyper_gallery_ui_wire__crate__api__front_end__cloud_sync__"
                   "CloudSync_get_synced_media_count";
        case FrbTarget::CloudTotal:
            return "frbgen_hyper_gallery_ui_wire__crate__api__front_end__cloud_space_info__"
                   "CloudSpaceInfo_get_total";
        case FrbTarget::CloudUsed:
            return "frbgen_hyper_gallery_ui_wire__crate__api__front_end__cloud_space_info__"
                   "CloudSpaceInfo_get_used";
    }
    return "";
}

const char* frb_target_suffix(FrbTarget target) {
    switch (target) {
        case FrbTarget::SyncedCount: return "CloudSync_get_synced_media_count";
        case FrbTarget::CloudTotal: return "CloudSpaceInfo_get_total";
        case FrbTarget::CloudUsed: return "CloudSpaceInfo_get_used";
    }
    return "";
}

bool frb_target_from_index(int index, FrbTarget* out) {
    if (index < 0 || index >= kFrbTargetCount || !out) return false;
    *out = static_cast<FrbTarget>(index);
    return true;
}

// ---------------------------------------------------------------------------
// Bounded install retry (F1)

const char* frb_stop_reason_name(FrbStopReason reason) {
    switch (reason) {
        case FrbStopReason::None: return "none";
        case FrbStopReason::SafeLock: return "safe_lock";
        case FrbStopReason::Cancel: return "cancelled";
        case FrbStopReason::Shutdown: return "shutdown";
    }
    return "unknown";
}

const char* frb_retry_end_name(FrbRetryEnd end) {
    switch (end) {
        case FrbRetryEnd::Installed: return "installed";
        case FrbRetryEnd::NotLoaded: return "lib_not_loaded";
        case FrbRetryEnd::Failed: return "install_failed";
        case FrbRetryEnd::Stopped: return "stopped";
    }
    return "unknown";
}

FrbRetryEnd frb_retry_loop(const FrbRetryPlan& plan, const FrbRetryHooks& hooks,
                           int* attempts_out) {
    if (attempts_out) *attempts_out = 0;
    if (!hooks.attempt) return FrbRetryEnd::Failed;
    int max_attempts = plan.max_attempts;
    if (max_attempts < 1) max_attempts = 1;
    int interval_ms = plan.interval_ms;
    if (interval_ms < 0) interval_ms = 0;
    for (int attempt = 1; attempt <= max_attempts; ++attempt) {
        // SAFE_LOCK / cancel / shutdown win over another attempt.
        if (hooks.should_stop) {
            const FrbStopReason reason = hooks.should_stop(hooks.ctx);
            if (reason != FrbStopReason::None) {
                if (attempts_out) *attempts_out = attempt - 1;
                return FrbRetryEnd::Stopped;
            }
        }
        const FrbAttempt result = hooks.attempt(hooks.ctx);
        if (attempts_out) *attempts_out = attempt;
        if (result == FrbAttempt::Installed) return FrbRetryEnd::Installed;
        if (result == FrbAttempt::Failed) return FrbRetryEnd::Failed;
        if (attempt == max_attempts) break;
        if (hooks.sleep_ms && interval_ms > 0) hooks.sleep_ms(interval_ms);
    }
    return FrbRetryEnd::NotLoaded;
}

// ---------------------------------------------------------------------------
// Configuration

FrbPatchConfig frb_config_from_guard(const GuardState& state) {
    FrbPatchConfig cfg;
    cfg.enabled = state.patch_enabled;
    cfg.dry_run = state.patch_dry_run;
    cfg.synced_count = state.patch_synced_count;
    cfg.cloud_space = state.patch_cloud_space;
    cfg.synced_count_offset = state.patch_synced_count_offset;
    cfg.synced_count_width = state.patch_synced_count_width;
    cfg.cloud_total_offset = state.patch_cloud_total_offset;
    cfg.cloud_used_offset = state.patch_cloud_used_offset;
    cfg.cloud_width = state.patch_cloud_width;
    cfg.probe_limit = state.patch_probe_limit;
    cfg.local_media_count = state.patch_local_media_count;
    return cfg;
}

FrbGate frb_gate(const FrbPatchConfig& cfg) {
    if (!cfg.enabled) return FrbGate::Off;
    if (cfg.dry_run) return FrbGate::DryRun;
    return FrbGate::Write;
}

bool frb_target_enabled(const FrbPatchConfig& cfg, FrbTarget target) {
    if (!cfg.enabled) return false;
    if (target == FrbTarget::SyncedCount) return cfg.synced_count;
    return cfg.cloud_space;
}

// ---------------------------------------------------------------------------
// Values

namespace {
FrbValueProvider g_value_provider = nullptr;
}  // namespace

void frb_set_value_provider(FrbValueProvider provider) { g_value_provider = provider; }

FrbValues frb_current_values() {
    FrbValues values;
    if (g_value_provider) g_value_provider(&values);
    return values;
}

// ---------------------------------------------------------------------------
// Validation

const char* frb_range_name(FrbRange range) {
    switch (range) {
        case FrbRange::Ok: return "ok";
        case FrbRange::NoLocalCount: return "no_local_count";
        case FrbRange::CountOutOfRange: return "count_out_of_range";
        case FrbRange::TotalNotPositive: return "total_not_positive";
        case FrbRange::UsedOutOfRange: return "used_out_of_range";
    }
    return "unknown";
}

FrbRange frb_check_range(FrbTarget target, int64_t value, const FrbPatchConfig& cfg,
                         const FrbValues& values) {
    switch (target) {
        case FrbTarget::SyncedCount: {
            if (cfg.local_media_count <= 0) return FrbRange::NoLocalCount;
            const int64_t limit = cfg.local_media_count * 2;
            if (value < 0 || value > limit) return FrbRange::CountOutOfRange;
            return FrbRange::Ok;
        }
        case FrbTarget::CloudTotal:
            if (value <= 0) return FrbRange::TotalNotPositive;
            return FrbRange::Ok;
        case FrbTarget::CloudUsed:
            if (values.cloud_total <= 0) return FrbRange::TotalNotPositive;
            if (value < 0 || value > values.cloud_total) return FrbRange::UsedOutOfRange;
            return FrbRange::Ok;
    }
    return FrbRange::CountOutOfRange;
}

bool frb_width_ok(int width) { return width == 4 || width == 8; }

bool frb_span_ok(int offset, int width, size_t len) {
    if (offset < 0 || !frb_width_ok(width)) return false;
    const size_t off = static_cast<size_t>(offset);
    const size_t w = static_cast<size_t>(width);
    if (off > len || w > len - off) return false;
    return true;
}

const char* frb_outcome_name(FrbPatchOutcome outcome) {
    switch (outcome) {
        case FrbPatchOutcome::Applied: return "applied";
        case FrbPatchOutcome::SkipGateOff: return "skip_gate_off";
        case FrbPatchOutcome::SkipDryRun: return "skip_dry_run";
        case FrbPatchOutcome::SkipSubSwitch: return "skip_sub_switch";
        case FrbPatchOutcome::SkipNoOffset: return "skip_no_offset";
        case FrbPatchOutcome::SkipSpan: return "skip_span";
        case FrbPatchOutcome::SkipRange: return "skip_range";
        case FrbPatchOutcome::SkipUnreadable: return "skip_unreadable";
    }
    return "unknown";
}

FrbPatchOutcome frb_apply(FrbTarget target, const FrbPatchConfig& cfg, const FrbValues& values,
                          unsigned char* buf, size_t len, char* reason, size_t reason_len) {
    if (reason && reason_len) reason[0] = 0;
    const FrbGate gate = frb_gate(cfg);
    if (gate == FrbGate::Off) return FrbPatchOutcome::SkipGateOff;
    if (gate == FrbGate::DryRun) return FrbPatchOutcome::SkipDryRun;
    if (!frb_target_enabled(cfg, target)) return FrbPatchOutcome::SkipSubSwitch;
    if (!buf) return FrbPatchOutcome::SkipUnreadable;

    int offset = -1;
    int width = 8;
    int64_t value = 0;
    switch (target) {
        case FrbTarget::SyncedCount:
            offset = cfg.synced_count_offset;
            width = cfg.synced_count_width;
            value = values.synced_count;
            break;
        case FrbTarget::CloudTotal:
            offset = cfg.cloud_total_offset;
            width = cfg.cloud_width;
            value = values.cloud_total;
            break;
        case FrbTarget::CloudUsed:
            offset = cfg.cloud_used_offset;
            width = cfg.cloud_width;
            value = values.cloud_used;
            break;
    }
    if (offset < 0) {
        copy_str(reason, reason_len, "offset_unknown");
        return FrbPatchOutcome::SkipNoOffset;
    }
    if (!frb_span_ok(offset, width, len)) {
        copy_str(reason, reason_len, "span_out_of_bounds");
        return FrbPatchOutcome::SkipSpan;
    }
    const FrbRange range = frb_check_range(target, value, cfg, values);
    if (range != FrbRange::Ok) {
        copy_str(reason, reason_len, frb_range_name(range));
        return FrbPatchOutcome::SkipRange;
    }
    const uint64_t u = static_cast<uint64_t>(value);
    for (int i = 0; i < width; ++i) {
        buf[offset + i] = static_cast<unsigned char>((u >> (8 * i)) & 0xffu);
    }
    copy_str(reason, reason_len, "ok");
    return FrbPatchOutcome::Applied;
}

// ---------------------------------------------------------------------------
// Dry-run helpers

bool frb_maps_readable(const char* maps_text, uintptr_t addr, size_t len) {
    if (!maps_text || !*maps_text) return false;
    if (len == 0) len = 1;
    const uintptr_t want_start = addr;
    if (addr + len < addr) return false;  // overflow
    const uintptr_t want_end = addr + len;
    const char* p = maps_text;
    while (*p) {
        const char* eol = strchr(p, '\n');
        const size_t line_len = eol ? static_cast<size_t>(eol - p) : strlen(p);
        char line[512];
        size_t n = line_len < sizeof(line) - 1 ? line_len : sizeof(line) - 1;
        memcpy(line, p, n);
        line[n] = 0;
        unsigned long long start = 0;
        unsigned long long end = 0;
        char perms[8] = {};
        if (sscanf(line, "%llx-%llx %7s", &start, &end, perms) == 3 && perms[0] == 'r') {
            if (static_cast<uintptr_t>(start) <= want_start &&
                want_end <= static_cast<uintptr_t>(end)) {
                return true;
            }
        }
        if (!eol) break;
        p = eol + 1;
    }
    return false;
}

void frb_hex(const void* data, size_t n, char* out, size_t out_len) {
    if (!out || out_len == 0) return;
    out[0] = 0;
    if (!data || n == 0) return;
    if (n > 32) n = 32;
    static const char* kHex = "0123456789abcdef";
    const unsigned char* b = static_cast<const unsigned char*>(data);
    size_t off = 0;
    for (size_t i = 0; i < n && off + 2 < out_len; ++i) {
        out[off++] = kHex[b[i] >> 4];
        out[off++] = kHex[b[i] & 0x0f];
    }
    out[off] = 0;
}

FrbProbeLog::FrbProbeLog(int limit_per_target) : limit_(limit_per_target) {
    if (limit_ < 0) limit_ = 0;
    if (limit_ > 20) limit_ = 20;
}

bool FrbProbeLog::should_record(FrbTarget target) const { return count(target) < limit_; }

bool FrbProbeLog::add(const FrbProbeRecord& record) {
    if (!should_record(record.target)) return false;
    FrbProbeRecord copy = record;
    copy.seq = count(record.target) + 1;
    records_.push_back(copy);
    return true;
}

int FrbProbeLog::count(FrbTarget target) const {
    int n = 0;
    for (const FrbProbeRecord& r : records_) {
        if (r.target == target) ++n;
    }
    return n;
}

std::string FrbProbeLog::format(const FrbProbeRecord& record) const {
    char line[256];
    snprintf(line, sizeof(line), "frb_probe target=%s seq=%d ret=0x%llx readable=%d hex=%s caller=%s",
             frb_target_name(record.target), record.seq,
             static_cast<unsigned long long>(record.ret), record.readable ? 1 : 0,
             record.hex[0] ? record.hex : "-", record.caller[0] ? record.caller : "unknown");
    return std::string(line);
}

std::string FrbProbeLog::format_target_line(const char* name, uint64_t vaddr, uintptr_t rt,
                                            uint64_t size) {
    return format_target_line(name, vaddr, rt, size, true);
}

std::string FrbProbeLog::format_target_line(const char* name, uint64_t vaddr, uintptr_t rt,
                                            uint64_t size, bool size_known) {
    char line[192];
    if (size_known) {
        snprintf(line, sizeof(line), "frb_hook_target name=%s vaddr=0x%llx rt=0x%llx size=%llu",
                 name ? name : "unknown", static_cast<unsigned long long>(vaddr),
                 static_cast<unsigned long long>(rt), static_cast<unsigned long long>(size));
    } else {
        snprintf(line, sizeof(line), "frb_hook_target name=%s vaddr=0x%llx rt=0x%llx size=unknown",
                 name ? name : "unknown", static_cast<unsigned long long>(vaddr),
                 static_cast<unsigned long long>(rt));
    }
    return std::string(line);
}

// ---------------------------------------------------------------------------
// Controller

FrbHookController::FrbHookController(FrbHookApi api, FrbPatchConfig cfg, FrbProbeLog* probes,
                                     FrbValues* values)
    : api_(api), cfg_(cfg), probes_(probes), values_(values) {
    for (int i = 0; i < kFrbTargetCount; ++i) {
        slots_[i].target = static_cast<FrbTarget>(i);
    }
}

FrbHookSlot* FrbHookController::slot(FrbTarget target) {
    const int i = static_cast<int>(target);
    if (i < 0 || i >= kFrbTargetCount) return nullptr;
    return &slots_[i];
}

const FrbHookSlot* FrbHookController::slot(FrbTarget target) const {
    const int i = static_cast<int>(target);
    if (i < 0 || i >= kFrbTargetCount) return nullptr;
    return &slots_[i];
}

void FrbHookController::log(const char* fmt, ...) {
    if (!log_) return;
    char line[256];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof(line), fmt, ap);
    va_end(ap);
    log_(line);
}

bool FrbHookController::install(FrbTarget target, void* addr, void* proxy) {
    FrbHookSlot* s = slot(target);
    if (!s) return false;
    if (!api_.hook) {
        // No libxposed hook entry point: nothing can be installed. Name the
        // target so the failure is diagnosable instead of a silent false.
        log("frb_hook_off target=%s reason=no_hook_api", frb_target_name(target));
        return false;
    }
    if (!addr || !proxy) return false;
    if (s->installed) return true;
    void* backup = nullptr;
    const int rc = api_.hook(addr, proxy, &backup);
    if (rc != 0 || !backup) {
        log("frb_hook_off target=%s reason=%s rc=%d", frb_target_name(target),
            rc != 0 ? "install_failed" : "no_backup", rc);
        // A hook that reported failure may still have left a trampoline behind.
        if (backup && api_.unhook) api_.unhook(backup);
        s->backup = nullptr;
        s->addr = nullptr;
        s->installed = false;
        return false;
    }
    s->addr = addr;
    s->backup = backup;
    s->installed = true;
    return true;
}

bool FrbHookController::uninstall(FrbTarget target) {
    FrbHookSlot* s = slot(target);
    if (!s || !s->installed) return false;
    int rc = -1;
    if (api_.unhook && s->backup) rc = api_.unhook(s->backup);
    s->installed = false;
    s->backup = nullptr;
    s->addr = nullptr;
    log("frb_hook_off target=%s reason=uninstall rc=%d", frb_target_name(target), rc);
    return rc == 0;
}

void FrbHookController::uninstall_all() {
    for (int i = 0; i < kFrbTargetCount; ++i) {
        if (slots_[i].installed) uninstall(static_cast<FrbTarget>(i));
    }
}

bool FrbHookController::installed(FrbTarget target) const {
    const FrbHookSlot* s = slot(target);
    return s && s->installed;
}

void* FrbHookController::backup(FrbTarget target) const {
    const FrbHookSlot* s = slot(target);
    return s ? s->backup : nullptr;
}

int FrbHookController::installed_count() const {
    int n = 0;
    for (int i = 0; i < kFrbTargetCount; ++i) {
        if (slots_[i].installed) ++n;
    }
    return n;
}

FrbPatchOutcome FrbHookController::handle(FrbTarget target, unsigned char* buf, size_t len,
                                          char* reason, size_t reason_len) {
    if (reason && reason_len) reason[0] = 0;
    const FrbGate gate = frb_gate(cfg_);
    if (gate == FrbGate::Off) return FrbPatchOutcome::SkipGateOff;
    if (gate == FrbGate::DryRun) return FrbPatchOutcome::SkipDryRun;
    return frb_apply(target, cfg_, *values_, buf, len, reason, reason_len);
}

namespace {

void sink_line(const FrbLogSink& sink, const char* fmt, ...) {
    if (!sink.write) return;
    char line[256];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof(line), fmt, ap);
    va_end(ap);
    sink.write(sink.ctx, line);
}

}  // namespace

FrbInstallResult frb_install_targets(FrbHookController& controller, const FrbPatchConfig& cfg,
                                     FrbGate gate, const FrbInstallOps& ops,
                                     const FrbLogSink& sink) {
    FrbInstallResult result;
    for (int i = 0; i < kFrbTargetCount; ++i) {
        const FrbTarget target = static_cast<FrbTarget>(i);
        // Dry-run probes every target; write mode only the enabled sub-switches.
        if (gate != FrbGate::DryRun && !frb_target_enabled(cfg, target)) continue;
        ++result.attempted;

        uint64_t vaddr = 0;
        uint64_t size = 0;
        bool size_known = false;
        void* rt = ops.resolve
                           ? ops.resolve(ops.ctx, target, frb_target_symbol(target), &vaddr, &size,
                                         &size_known)
                           : nullptr;
        if (!rt && ops.resolve_suffix) {
            char name[256] = {};
            uint64_t suffix_vaddr = 0;
            uint64_t suffix_size = 0;
            bool suffix_known = false;
            void* suffix_rt = ops.resolve_suffix(ops.ctx, target, frb_target_suffix(target),
                                                 &suffix_vaddr, &suffix_size, &suffix_known, name,
                                                 sizeof(name));
            if (suffix_rt) {
                rt = suffix_rt;
                vaddr = suffix_vaddr;
                size = suffix_size;
                size_known = suffix_known;
                sink_line(sink, "frb_symbol_fallback target=%s name=%s", frb_target_name(target),
                          name[0] ? name : "unknown");
            }
        }
        if (!rt) {
            // One missing symbol must not hide the other targets.
            sink_line(sink, "frb_hook_off target=%s reason=symbol_missing",
                      frb_target_name(target));
            result.any_failed = true;
            continue;
        }
        sink_line(sink, "%s",
                  FrbProbeLog::format_target_line(frb_target_name(target), vaddr,
                                                  reinterpret_cast<uintptr_t>(rt), size, size_known)
                      .c_str());
        void* proxy = ops.proxy ? ops.proxy(ops.ctx, target) : nullptr;
        if (!proxy) {
            sink_line(sink, "frb_hook_off target=%s reason=no_proxy", frb_target_name(target));
            result.any_failed = true;
            continue;
        }
        if (!controller.install(target, rt, proxy)) {
            // controller.install already logged the concrete reason
            // (no_hook_api / install_failed / no_backup): keep the other targets.
            result.any_failed = true;
            continue;
        }
        ++result.targets;
    }
    if (result.targets > 0) {
        sink_line(sink, "frb_hook_on gate=%s targets=%d probe_limit=%d",
                  gate == FrbGate::DryRun ? "dry_run" : "write", result.targets, cfg.probe_limit);
    }
    return result;
}

// ---------------------------------------------------------------------------
// Device glue

}  // namespace mgs

#if !defined(_WIN32)
#include <dlfcn.h>
#include <link.h>
#include <fcntl.h>
#include <unistd.h>

#include "elf_dynsym.h"

namespace mgs {
namespace {

constexpr const char* kGalleryLib = "libapp_gallery.so";
constexpr int kPatchLogLimit = 5;

char g_frb_data_dir[256] = {};
FrbProbeLog* g_frb_probes = nullptr;
FrbHookController* g_frb_controller = nullptr;
int g_frb_patch_logs[kFrbTargetCount] = {};

struct ModuleInfo {
    uintptr_t base = 0;
    char path[512] = {};
    uint64_t size = 0;
};

int find_module_cb(struct dl_phdr_info* info, size_t, void* data) {
    auto* out = static_cast<ModuleInfo*>(data);
    if (!info || !info->dlpi_name) return 0;
    const char* base = strrchr(info->dlpi_name, '/');
    base = base ? base + 1 : info->dlpi_name;
    if (strcmp(base, kGalleryLib) != 0) return 0;
    out->base = static_cast<uintptr_t>(info->dlpi_addr);
    copy_str(out->path, sizeof(out->path), info->dlpi_name);
    uint64_t hi = 0;
    for (int i = 0; i < info->dlpi_phnum; ++i) {
        const ElfW(Phdr)& ph = info->dlpi_phdr[i];
        if (ph.p_type == PT_LOAD) {
            const uint64_t end = static_cast<uint64_t>(ph.p_vaddr) + ph.p_memsz;
            if (end > hi) hi = end;
        }
    }
    out->size = hi;
    return 1;
}

size_t read_maps(char* buf, size_t cap) {
    if (!buf || cap == 0) return 0;
    int fd = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    size_t off = 0;
    while (off + 1 < cap) {
        const ssize_t n = read(fd, buf + off, cap - 1 - off);
        if (n <= 0) break;
        off += static_cast<size_t>(n);
    }
    close(fd);
    buf[off] = 0;
    return off;
}

void caller_tag(void* ra, char* out, size_t out_len) {
    if (!out || out_len == 0) return;
    out[0] = 0;
    if (!ra) {
        copy_str(out, out_len, "unknown");
        return;
    }
    Dl_info info {};
    if (dladdr(ra, &info) == 0 || !info.dli_fname) {
        copy_str(out, out_len, "unknown");
        return;
    }
    const char* base = strrchr(info.dli_fname, '/');
    base = base ? base + 1 : info.dli_fname;
    const uintptr_t off = reinterpret_cast<uintptr_t>(ra) - reinterpret_cast<uintptr_t>(info.dli_fbase);
    snprintf(out, out_len, "%s+0x%lx", base, static_cast<unsigned long>(off));
}

void record_probe(FrbTarget target, void* ret, void* ra) {
    FrbHookController* c = g_frb_controller;
    FrbProbeLog* probes = g_frb_probes;
    if (!c || !probes || !ret || !probes->should_record(target)) return;
    char maps[kMaxMapsBytes];
    if (read_maps(maps, sizeof(maps)) == 0) {
        // Without maps we cannot prove the pointer is readable: never touch it.
        engine_log(g_frb_data_dir, "frb_hook_off reason=maps_unreadable");
        c->uninstall_all();
        return;
    }
    FrbProbeRecord rec;
    rec.target = target;
    rec.ret = reinterpret_cast<uintptr_t>(ret);
    rec.ts = static_cast<int64_t>(time(nullptr));
    rec.readable = frb_maps_readable(maps, rec.ret, 32);
    if (rec.readable) {
        frb_hex(ret, 32, rec.hex, sizeof(rec.hex));
    } else {
        copy_str(rec.hex, sizeof(rec.hex), "");
    }
    caller_tag(ra, rec.caller, sizeof(rec.caller));
    if (probes->add(rec)) {
        engine_log(g_frb_data_dir, "%s", probes->format(probes->records().back()).c_str());
    }
}

void log_patch(FrbTarget target, FrbPatchOutcome outcome, const char* reason) {
    const int i = static_cast<int>(target);
    if (i < 0 || i >= kFrbTargetCount) return;
    if (outcome != FrbPatchOutcome::Applied && g_frb_patch_logs[i] >= kPatchLogLimit) return;
    ++g_frb_patch_logs[i];
    if (outcome == FrbPatchOutcome::Applied) {
        engine_log(g_frb_data_dir, "frb_patch target=%s result=applied reason=ok",
                   frb_target_name(target));
    } else {
        // Contract wording: a rejected rewrite is a patch_skip, and the original
        // value is returned untouched.
        engine_log(g_frb_data_dir, "frb_patch_skip target=%s reason=%s",
                   frb_target_name(target), reason && reason[0] ? reason : frb_outcome_name(outcome));
    }
}

using FrbGetter2 = void* (*)(uint64_t, void*);

__attribute__((noinline)) void* frb_call(FrbTarget target, uint64_t a0, void* a1) {
    FrbHookController* c = g_frb_controller;
    if (!c) return nullptr;
    auto orig = reinterpret_cast<FrbGetter2>(c->backup(target));
    void* ret = orig ? orig(a0, a1) : nullptr;
    if (!ret) return ret;
    void* ra = __builtin_extract_return_addr(__builtin_return_address(0));
    if (frb_gate(c->config()) == FrbGate::DryRun) {
        record_probe(target, ret, ra);
        return ret;
    }
    char maps[kMaxMapsBytes];
    if (read_maps(maps, sizeof(maps)) == 0) {
        engine_log(g_frb_data_dir, "frb_hook_off reason=maps_unreadable");
        c->uninstall_all();
        return ret;
    }
    const FrbPatchConfig& cfg = c->config();
    int offset = -1;
    int width = 8;
    if (target == FrbTarget::SyncedCount) {
        offset = cfg.synced_count_offset;
        width = cfg.synced_count_width;
    } else if (target == FrbTarget::CloudTotal) {
        offset = cfg.cloud_total_offset;
        width = cfg.cloud_width;
    } else {
        offset = cfg.cloud_used_offset;
        width = cfg.cloud_width;
    }
    if (offset < 0 || !frb_span_ok(offset, width, kFrbStructBytes) ||
        !frb_maps_readable(maps, reinterpret_cast<uintptr_t>(ret) + static_cast<uintptr_t>(offset),
                           static_cast<size_t>(width))) {
        log_patch(target, FrbPatchOutcome::SkipUnreadable, "pointer_unreadable");
        return ret;
    }
    c->set_values(frb_current_values());
    char reason[64] = {};
    const FrbPatchOutcome outcome = c->handle(target, static_cast<unsigned char*>(ret),
                                              kFrbStructBytes, reason, sizeof(reason));
    log_patch(target, outcome, reason);
    return ret;
}

void* frb_proxy_synced(uint64_t a0, void* a1) {
    return frb_call(FrbTarget::SyncedCount, a0, a1);
}
void* frb_proxy_total(uint64_t a0, void* a1) { return frb_call(FrbTarget::CloudTotal, a0, a1); }
void* frb_proxy_used(uint64_t a0, void* a1) { return frb_call(FrbTarget::CloudUsed, a0, a1); }

void* proxy_for(FrbTarget target) {
    switch (target) {
        case FrbTarget::SyncedCount: return reinterpret_cast<void*>(frb_proxy_synced);
        case FrbTarget::CloudTotal: return reinterpret_cast<void*>(frb_proxy_total);
        case FrbTarget::CloudUsed: return reinterpret_cast<void*>(frb_proxy_used);
    }
    return nullptr;
}

void controller_log(const char* line) { engine_log(g_frb_data_dir, "%s", line); }

}  // namespace

namespace {

enum class InstallOutcome { Installed, NotLoaded, Failed };

// Resolver state for the device build: the mapped gallery library.
struct DeviceResolveCtx {
    const ModuleInfo* mod = nullptr;
    void* handle = nullptr;
};

void* resolve_symbol_device(void* ctx, FrbTarget target, const char* symbol, uint64_t* vaddr,
                            uint64_t* size, bool* size_known) {
    (void)target;
    auto* c = static_cast<DeviceResolveCtx*>(ctx);
    if (!c || !c->mod || !symbol || !vaddr || !size || !size_known) return nullptr;
    void* rt = c->handle ? dlsym(c->handle, symbol) : nullptr;
    // A dlsym hit gives only the address; .dynsym is the only source for the
    // symbol size, so query it even when dlsym succeeded.
    ElfSymInfo info;
    char err[96] = {};
    const char* names[1] = {symbol};
    if (dynsym_find(c->mod->path, names, 1, &info, err, sizeof(err)) && info.value != 0) {
        *vaddr = info.value;
        *size = info.size;
        *size_known = true;
        if (!rt) rt = reinterpret_cast<void*>(c->mod->base + static_cast<uintptr_t>(info.value));
    }
    if (rt && *vaddr == 0) *vaddr = reinterpret_cast<uintptr_t>(rt) - c->mod->base;
    return rt;
}

void* resolve_suffix_device(void* ctx, FrbTarget target, const char* suffix, uint64_t* vaddr,
                            uint64_t* size, bool* size_known, char* name_out, size_t name_len) {
    (void)target;
    auto* c = static_cast<DeviceResolveCtx*>(ctx);
    if (!c || !c->mod || !suffix || !vaddr || !size || !size_known) return nullptr;
    // A gallery update may move the Rust crate path: fall back to a unique
    // suffix match (the same matcher the M0 census uses).
    char names[4][256];
    ElfSymInfo infos[4];
    char err[96] = {};
    const size_t n = dynsym_match(c->mod->path, suffix, &names[0][0], sizeof(names[0]), infos, 4,
                                  err, sizeof(err));
    if (n != 1 || infos[0].value == 0) return nullptr;
    *vaddr = infos[0].value;
    *size = infos[0].size;
    *size_known = true;
    if (name_out && name_len) copy_str(name_out, name_len, names[0]);
    return reinterpret_cast<void*>(c->mod->base + static_cast<uintptr_t>(infos[0].value));
}

void* proxy_device(void* ctx, FrbTarget target) {
    (void)ctx;
    return proxy_for(target);
}

void engine_sink(void* ctx, const char* line) {
    engine_log(static_cast<const char*>(ctx), "%s", line);
}

// One install attempt. NotLoaded means "the gallery library is not mapped yet"
// and is the only outcome the bounded retry keeps waiting for; Failed is final
// (fail closed, no retry).
InstallOutcome install_once(const char* data_dir, const GuardState& state,
                            int64_t local_media_count, bool verbose) {
    FrbPatchConfig cfg = frb_config_from_guard(state);
    cfg.local_media_count = local_media_count;
    if (frb_gate(cfg) == FrbGate::Off) return InstallOutcome::Failed;  // nothing resolved
    if (!data_dir) return InstallOutcome::Failed;
    copy_str(g_frb_data_dir, sizeof(g_frb_data_dir), data_dir);
    if (g_frb_controller && g_frb_controller->installed_count() > 0) {
        return InstallOutcome::Installed;  // already installed once in this process
    }

    // F3: the controller must be built from the API libxposed handed to
    // native_init. An empty API is reported per target by install() itself
    // (frb_hook_off target=... reason=no_hook_api).
    const FrbHookApi api = frb_hook_api();

    ModuleInfo mod;
    dl_iterate_phdr(find_module_cb, &mod);
    if (mod.base == 0) {
        if (verbose) engine_log(g_frb_data_dir, "frb_hook_off reason=lib_not_loaded");
        return InstallOutcome::NotLoaded;
    }
    void* handle = dlopen(mod.path, RTLD_NOW | RTLD_NOLOAD);
    if (!handle) handle = RTLD_DEFAULT;

    static FrbValues values;
    static FrbProbeLog probes(cfg.probe_limit);
    static FrbHookController controller(api, cfg, &probes, &values);
    g_frb_probes = &probes;
    g_frb_controller = &controller;
    controller.set_log(controller_log);

    const FrbGate gate = frb_gate(cfg);
    DeviceResolveCtx resolve_ctx;
    resolve_ctx.mod = &mod;
    resolve_ctx.handle = handle;
    FrbInstallOps ops;
    ops.resolve = resolve_symbol_device;
    ops.resolve_suffix = resolve_suffix_device;
    ops.proxy = proxy_device;
    ops.ctx = &resolve_ctx;
    FrbLogSink sink;
    sink.write = engine_sink;
    sink.ctx = g_frb_data_dir;

    const FrbInstallResult result = frb_install_targets(controller, cfg, gate, ops, sink);
    if (handle && handle != RTLD_DEFAULT) dlclose(handle);
    if (result.targets == 0) {
        controller.uninstall_all();
        if (gate != FrbGate::DryRun && result.attempted == 0) {
            // Write mode without any enabled sub-switch: nothing to hook.
            engine_log(g_frb_data_dir, "frb_hook_off reason=no_target_enabled");
        } else {
            engine_log(g_frb_data_dir, "frb_hook_off reason=all_targets_failed");
        }
        return InstallOutcome::Failed;
    }
    return InstallOutcome::Installed;
}

std::atomic<bool> g_frb_retry_running{false};
std::atomic<bool> g_frb_retry_stop{false};

struct RetryCtx {
    std::string data_dir;
    GuardState state;
    int64_t local_media = 0;
    std::atomic<bool>* cancel = nullptr;
};

FrbAttempt retry_attempt(void* p) {
    auto* ctx = static_cast<RetryCtx*>(p);
    switch (install_once(ctx->data_dir.c_str(), ctx->state, ctx->local_media, false)) {
        case InstallOutcome::Installed: return FrbAttempt::Installed;
        case InstallOutcome::NotLoaded: return FrbAttempt::NotLoaded;
        case InstallOutcome::Failed: return FrbAttempt::Failed;
    }
    return FrbAttempt::Failed;
}

FrbStopReason retry_should_stop(void* p) {
    auto* ctx = static_cast<RetryCtx*>(p);
    if (g_frb_retry_stop.load()) return FrbStopReason::Shutdown;
    if (ctx->cancel && ctx->cancel->load()) return FrbStopReason::Cancel;
    const std::string lock = ctx->data_dir + "/SAFE_LOCK";
    if (access(lock.c_str(), F_OK) == 0) return FrbStopReason::SafeLock;
    return FrbStopReason::None;
}

void retry_sleep(int ms) {
    std::this_thread::sleep_for(std::chrono::milliseconds(ms));
}

}  // namespace

bool frb_install_for_process(const char* data_dir, const GuardState& state,
                             int64_t local_media_count) {
    return install_once(data_dir, state, local_media_count, true) == InstallOutcome::Installed;
}

bool frb_start_install_retry(const char* data_dir, const GuardState& state,
                             int64_t local_media_count, const FrbRetryPlan& plan,
                             std::atomic<bool>* cancel) {
    FrbPatchConfig cfg = frb_config_from_guard(state);
    cfg.local_media_count = local_media_count;
    if (frb_gate(cfg) == FrbGate::Off) return false;  // default: no thread, no log
    if (!data_dir) return false;
    // Without libxposed's hook_func a retry can never succeed; install_once has
    // already logged frb_hook_off reason=no_hook_api, so do not start a thread.
    if (!frb_hook_api().hook) return false;
    bool expected = false;
    if (!g_frb_retry_running.compare_exchange_strong(expected, true)) return false;
    g_frb_retry_stop.store(false);
    auto ctx = std::make_shared<RetryCtx>();
    ctx->data_dir = data_dir;
    ctx->state = state;
    ctx->local_media = local_media_count;
    ctx->cancel = cancel;
    std::thread([ctx, plan] {
        FrbRetryHooks hooks;
        hooks.attempt = retry_attempt;
        hooks.should_stop = retry_should_stop;
        hooks.sleep_ms = retry_sleep;
        hooks.ctx = ctx.get();
        int attempts = 0;
        const FrbRetryEnd end = frb_retry_loop(plan, hooks, &attempts);
        switch (end) {
            case FrbRetryEnd::Installed:
                break;  // install_once already logged frb_hook_on
            case FrbRetryEnd::NotLoaded:
                engine_log(ctx->data_dir.c_str(),
                           "frb_hook_off reason=lib_not_loaded_after_retry attempts=%d", attempts);
                break;
            case FrbRetryEnd::Stopped:
                engine_log(ctx->data_dir.c_str(), "frb_hook_off reason=retry_stopped attempts=%d",
                           attempts);
                break;
            case FrbRetryEnd::Failed:
                break;  // the failing install path already logged its reason
        }
        g_frb_retry_running.store(false);
    }).detach();
    return true;
}

void frb_stop_install_retry() { g_frb_retry_stop.store(true); }

bool frb_hooks_active() { return g_frb_controller && g_frb_controller->installed_count() > 0; }

void frb_uninstall_for_process() {
    frb_stop_install_retry();
    if (!g_frb_controller) return;
    g_frb_controller->uninstall_all();
}

}  // namespace mgs

#else  // _WIN32: host build has no hook glue.

namespace mgs {
bool frb_install_for_process(const char*, const GuardState&, int64_t) { return false; }
bool frb_start_install_retry(const char*, const GuardState&, int64_t, const FrbRetryPlan&,
                             std::atomic<bool>*) {
    return false;
}
void frb_stop_install_retry() {}
bool frb_hooks_active() { return false; }
void frb_uninstall_for_process() {}
}  // namespace mgs

#endif
