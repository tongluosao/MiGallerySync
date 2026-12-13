// P3.3 read-only probe. See video_play_probe.h for the contract.
#include "video_play_probe.h"

#include <chrono>
#include <cstdio>
#include <cstring>

#include "got_hook.h"

#if !defined(_WIN32)
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

namespace mgs::p33 {

#if defined(__GNUC__) && !defined(_WIN32)
#define MGS_P33_HIDDEN __attribute__((visibility("hidden")))
#else
#define MGS_P33_HIDDEN
#endif

namespace {

int64_t now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

Probe*& probe_slot() {
    static Probe* probe = nullptr;
    return probe;
}

#if !defined(__aarch64__)
// Only present so the host build has a proxy address to hand to a fake hook API;
// on device the naked wrapper below replaces it.
void host_proxy_stub(void) {}
#endif

}  // namespace

const char* verdict_name(Verdict verdict) {
    switch (verdict) {
        case Verdict::Ok: return "ok";
        case Verdict::Unreadable: return "unreadable";
        case Verdict::Mismatch: return "mismatch";
    }
    return "unknown";
}

const char* gate_name(Gate gate) {
    switch (gate) {
        case Gate::Off: return "off";
        case Gate::Probe: return "probe";
    }
    return "unknown";
}

bool p33_parse_words(const char* words, unsigned char* out, size_t cap, size_t* out_len) {
    // Same grammar as the P0.0 export guards ("d101c3ff a9026ffe ...").
    return maps_parse_guard_words(words, out, cap, out_len);
}

void p33_hex(const unsigned char* data, size_t n, char* out, size_t cap) {
    if (!out || cap == 0) return;
    static const char kHex[] = "0123456789abcdef";
    size_t i = 0;
    if (data) {
        for (; i < n && (i * 2 + 2) <= cap; ++i) {
            out[i * 2] = kHex[(data[i] >> 4) & 0x0f];
            out[i * 2 + 1] = kHex[data[i] & 0x0f];
        }
    }
    // The terminator index must stay inside the buffer: with cap == n*2 the loop
    // above consumes every byte, and out[n*2] would be one past the end.
    size_t end = i * 2;
    if (end >= cap) end = cap - 1;
    out[end] = '\0';
}

namespace {

Verdict check_words_at(MapsByteReader reader, void* ctx, uintptr_t base, uint64_t vaddr,
                       const char* words, char* got_hex, size_t hex_cap) {
    unsigned char want[16] = {};
    size_t want_len = 0;
    if (!p33_parse_words(words, want, sizeof(want), &want_len) || want_len == 0) {
        return Verdict::Mismatch;
    }
    unsigned char got[16] = {};
    if (reader == nullptr || !reader(ctx, base + static_cast<uintptr_t>(vaddr), got, want_len)) {
        if (got_hex && hex_cap) {
            got_hex[0] = '-';
            if (hex_cap > 1) got_hex[1] = '\0';
        }
        return Verdict::Unreadable;
    }
    if (got_hex && hex_cap) p33_hex(got, want_len, got_hex, hex_cap);
    return memcmp(got, want, want_len) == 0 ? Verdict::Ok : Verdict::Mismatch;
}

}  // namespace

Verdict p33_check_prologue(MapsByteReader reader, void* ctx, uintptr_t base, char* got_hex,
                           size_t hex_cap) {
    return check_words_at(reader, ctx, base, kGetVideoPlayInfoVaddr, kGetVideoPlayInfoWords, got_hex,
                          hex_cap);
}

Verdict p33_check_base_guard(MapsByteReader reader, void* ctx, uintptr_t base, char* got_hex,
                             size_t hex_cap) {
    return check_words_at(reader, ctx, base, kBaseGuardVaddr, kBaseGuardWords, got_hex, hex_cap);
}

const char* GateReport::reason() const {
    if (base_guard != Verdict::Ok) {
        return base_guard == Verdict::Unreadable ? "base_guard_unreadable" : "base_guard_mismatch";
    }
    if (prologue != Verdict::Ok) {
        return prologue == Verdict::Unreadable ? "prologue_unreadable" : "prologue_mismatch";
    }
    if (!symbol_ok) return sym_value == 0 && sym_size == 0 ? "symbol_missing" : "symbol_mismatch";
    return "";
}

GateReport p33_verify(MapsByteReader reader, void* ctx, uintptr_t base) {
    GateReport report;
    if (base == 0) {
        report.base_guard = Verdict::Unreadable;
        report.prologue = Verdict::Unreadable;
        return report;
    }
    report.base_guard = p33_check_base_guard(reader, ctx, base, report.got_base,
                                             sizeof(report.got_base));
    report.prologue = p33_check_prologue(reader, ctx, base, report.got_prologue,
                                         sizeof(report.got_prologue));
    if (report.base_guard != Verdict::Ok || report.prologue != Verdict::Ok) return report;

    got::ElfDynamic dyn;
    got::GotStatus st = got::GotStatus::Ok;
    if (!got::got_parse_dynamic(reader, ctx, base, &dyn, &st)) return report;
    uint64_t value = 0, size = 0;
    unsigned char info = 0;
    if (!got::got_dynsym_find(reader, ctx, dyn, kGetVideoPlayInfoSymbol, &value, &size, &info,
                              &st)) {
        return report;
    }
    report.sym_value = value;
    report.sym_size = size;
    report.symbol_ok = value == kGetVideoPlayInfoVaddr && size == kGetVideoPlayInfoSize &&
                       (info & 0x0f) == got::kElfSymTypeFunc;
    return report;
}

Gate p33_gate(const Config& cfg, bool safe_lock, bool crash_flag) {
    if (safe_lock || crash_flag) return Gate::Off;
    return cfg.enabled ? Gate::Probe : Gate::Off;
}

// ---------------------------------------------------------------------------
// Probe

void Probe::configure(const Config& cfg) {
    cfg_ = cfg;
    if (cfg_.rate_ms < 0) cfg_.rate_ms = 0;
    if (cfg_.rate_ms > 5000) cfg_.rate_ms = 5000;
    if (cfg_.max_records < 1) cfg_.max_records = 1;
    if (cfg_.max_records > static_cast<int>(kMaxRecords)) cfg_.max_records = kMaxRecords;
}

void Probe::set_reader(MapsByteReader reader, void* ctx) {
    reader_ = reader;
    reader_ctx_ = ctx;
}

void Probe::set_sink(Sink sink, void* ctx) {
    sink_ = sink;
    sink_ctx_ = ctx;
}

void Probe::observe(uintptr_t ret, uintptr_t ret1, uintptr_t caller) {
    if (!cfg_.enabled) return;
    const int64_t now = now_ ? now_() : now_ms();
    if (cfg_.rate_ms > 0 && last_ms_ != 0 && now - last_ms_ < cfg_.rate_ms) {
        ++dropped_;
        return;
    }
    if (count_ >= cfg_.max_records) {
        ++dropped_;
        return;
    }

    Record record;
    record.seq = ++seq_;
    record.ret = ret;
    record.ret1 = ret1;
    record.caller = caller;
    record.caller_off = (module_base_ != 0 && caller > module_base_) ? (caller - module_base_) : 0;
    record.ts = now;
    unsigned char bytes[kDumpBytes] = {};
    // Read-only: the returned struct is copied out, never modified. ret is an
    // opaque pointer, so an unreadable one is recorded (and counted) instead of
    // guessed at.
    if (reader_ != nullptr && ret != 0 && reader_(reader_ctx_, ret, bytes, kDumpBytes)) {
        record.readable = true;
        record.bytes = kDumpBytes;
        p33_hex(bytes, kDumpBytes, record.hex, sizeof(record.hex));
    } else {
        record.readable = false;
        record.bytes = 0;
        record.hex[0] = '\0';
        ++unreadable_;
    }
    records_[count_] = record;
    ++count_;
    last_ms_ = now;
    if (sink_ != nullptr) {
        char line[384];
        const size_t n = format(record, line, sizeof(line));
        if (n != 0) sink_(sink_ctx_, line, n);
    }
}

size_t Probe::format(const Record& record, char* out, size_t cap) const {
    if (!out || cap == 0) return 0;
    const int n = snprintf(out, cap,
                           "p33 seq=%u ret=0x%llx ret1=0x%llx readable=%d bytes=%u caller=0x%llx "
                           "off=0x%llx ts=%lld hex=%s",
                           record.seq, static_cast<unsigned long long>(record.ret),
                           static_cast<unsigned long long>(record.ret1), record.readable ? 1 : 0,
                           static_cast<unsigned>(record.bytes),
                           static_cast<unsigned long long>(record.caller),
                           static_cast<unsigned long long>(record.caller_off),
                           static_cast<long long>(record.ts),
                           record.readable ? record.hex : "-");
    if (n < 0) {
        out[0] = '\0';
        return 0;
    }
    return static_cast<size_t>(n) < cap ? static_cast<size_t>(n) : cap - 1;
}

std::string Probe::summary() const {
    char buf[160];
    snprintf(buf, sizeof(buf), "p33_probe enabled=%d records=%d dropped=%llu unreadable=%llu",
             cfg_.enabled ? 1 : 0, count_, static_cast<unsigned long long>(dropped_),
             static_cast<unsigned long long>(unreadable_));
    return std::string(buf);
}

void Probe::reset() {
    count_ = 0;
    dropped_ = 0;
    unreadable_ = 0;
    seq_ = 0;
    last_ms_ = 0;
    for (size_t i = 0; i < kMaxRecords; ++i) records_[i] = Record{};
}

Probe* p33_probe() { return probe_slot(); }

void p33_set_probe(Probe* probe) { probe_slot() = probe; }

extern "C" void p33_observe_ret(uintptr_t ret, uintptr_t ret1, uintptr_t caller) noexcept {
    Probe* probe = probe_slot();
    if (probe == nullptr) return;
    probe->observe(ret, ret1, caller);
}

// ---------------------------------------------------------------------------
// Naked call wrapper

#if defined(__aarch64__)

extern "C" {

// Backup entry point written by the hook API. The wrapper calls it *through a
// register* (blr), then restores x0/x1 with what the original returned.
MGS_P33_HIDDEN void* mgs_p33_backup = nullptr;

// 240-byte frame (16-byte aligned):
//   0..63    x0-x7      64..71  x8        72..79 x29    80..87 x30
//   88..95   x18        96..223 q0-q7     224..231 ret1 232..239 ret0
// The q stores start at 96, a multiple of 16, so stp q works. x30 is saved
// before the blr and restored after the observer, because the blr overwrites it
// with a proxy-internal return address; without that the original's ret would
// come back into the wrapper with its frame already unwound.
//
// The only thing taken from the original is x0/x1 (its return value). Nothing is
// written to the returned struct and no register the gallery passed is changed.
extern "C" __attribute__((naked, noinline, used)) MGS_P33_HIDDEN void mgs_p33_proxy(void) {
    __asm__ __volatile__(
            "sub sp, sp, #240\n"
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
            "adrp x16, mgs_p33_backup\n"
            "add x16, x16, :lo12:mgs_p33_backup\n"
            "ldr x16, [x16]\n"
            "cbz x16, 98f\n"
            "blr x16\n"
            "str x0, [sp, #232]\n"
            "str x1, [sp, #224]\n"
            "ldr x2, [sp, #80]\n"
            "bl p33_observe_ret\n"
            "ldr x0, [sp, #232]\n"
            "ldr x1, [sp, #224]\n"
            "b 97f\n"
            "98:\n"
            "ldp x0, x1, [sp, #0]\n"
            "97:\n"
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
            "add sp, sp, #240\n"
            "ret\n");
}

}  // extern "C"

#endif  // __aarch64__

// ---------------------------------------------------------------------------
// Install

InstallReport p33_install(MapsByteReader reader, void* ctx, uintptr_t base, const HookApi& api) {
    InstallReport report;
    report.gate = p33_verify(reader, ctx, base);
    report.target = base + static_cast<uintptr_t>(kGetVideoPlayInfoVaddr);
    if (!report.gate.ok()) {
        snprintf(report.detail, sizeof(report.detail), "gate=%s", report.gate.reason());
        return report;
    }
    if (api.hook == nullptr) {
        snprintf(report.detail, sizeof(report.detail), "no_hook_api");
        return report;
    }
#if defined(__aarch64__)
    void* proxy = reinterpret_cast<void*>(&mgs_p33_proxy);
#else
    void* proxy = reinterpret_cast<void*>(&host_proxy_stub);
#endif
    void* backup = nullptr;
    if (api.hook(reinterpret_cast<void*>(report.target), proxy, &backup) != 0) {
        snprintf(report.detail, sizeof(report.detail), "hook_failed");
        return report;
    }
    if (backup == nullptr) {
        // A wrapper that cannot call the original would return garbage to the
        // gallery. Undo the hook instead of leaving a broken slot behind.
        if (api.unhook != nullptr) api.unhook(backup);
        snprintf(report.detail, sizeof(report.detail), "no_backup");
        return report;
    }
#if defined(__aarch64__)
    mgs_p33_backup = backup;
#endif
    report.backup = backup;
    report.backup_ok = true;
    report.installed = true;
    snprintf(report.detail, sizeof(report.detail), "on@0x%llx size=%llu",
             static_cast<unsigned long long>(report.target),
             static_cast<unsigned long long>(report.gate.sym_size));
    return report;
}

// ---------------------------------------------------------------------------
// Device glue

#if !defined(_WIN32)

bool p33_open_log(const char* data_dir, LogFile* log, char* err, size_t errlen) {
    if (!data_dir || !log) return false;
    char path[512];
    const int n = snprintf(path, sizeof(path), "%s/p33_video_probe.log", data_dir);
    if (n <= 0 || static_cast<size_t>(n) >= sizeof(path)) {
        if (err && errlen) snprintf(err, errlen, "path_too_long");
        return false;
    }
    // This is the engine's own open(2), not the gallery's GOT slot, so P3.1
    // cannot recurse into it.
    const int fd = ::open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0) {
        if (err && errlen) snprintf(err, errlen, "open_failed");
        return false;
    }
    log->fd = fd;
    log->bytes = 0;
    return true;
}

void p33_close_log(LogFile* log) {
    if (!log) return;
    if (log->fd >= 0) ::close(log->fd);
    log->fd = -1;
}

void p33_file_sink(void* ctx, const char* line, size_t len) {
    LogFile* log = static_cast<LogFile*>(ctx);
    if (!log || log->fd < 0 || !line || len == 0) return;
    if (log->bytes + len > log->max_bytes) return;  // capped evidence file
    const ssize_t n = ::write(log->fd, line, len);
    if (n > 0) log->bytes += static_cast<uint64_t>(n);
}

#endif  // !_WIN32

}  // namespace mgs::p33
