// P3.3: read-only probe for AppInterfaceRef_get_video_play_info.
//
// What it is for
// --------------
// Playback inside the gallery uses a source that only this export can name
// (0x160dee8, 1464 bytes, Rust FRB wire struct with no symbols), so the only way
// to learn which field carries the play source is to look at real return values
// on a device. This probe does exactly that and nothing else: it calls the
// original, records the first 128 bytes of the returned struct as hex together
// with the returning registers, and passes the return value through untouched.
//
// Safety model
// ------------
//  * Read-only by construction: the probe never writes to the returned struct,
//    never changes a register the original returned, and never changes a policy
//    decision. There is no write mode to accidentally enable.
//  * Version gate first: nothing is hooked unless the library still carries the
//    S2 fingerprint at 0x1a01a00 (f0005a08 f9009100 d65f03c0) AND the first four
//    instructions at 0x160dee8 are still d10483ff fd005be8 a90c7bfd a90d6ffc
//    AND .dynsym still says the symbol is 1464 bytes at that vaddr. A gallery
//    update changes any of those and the probe refuses to install.
//  * Default off (p33.enabled=false), SAFE_LOCK/CRASH veto, and a backup entry
//    from the hook API is mandatory: a stub that cannot call the original would
//    be worse than no probe at all.
//  * Rate limited (p33.rate_ms, default 250 ms) and bounded (p33.max_records),
//    so a hot playback path cannot turn into a log firehose.
//
// The proxy
// ---------
// Unlike the P1a/P2.6 observe-only proxies this one must run *after* the
// original returns, so it is a call wrapper: a 240-byte frame that saves
// x29/x30/x18, x0-x8 and q0-q7 (16-byte aligned), calls the original through the
// hook API backup, saves the returned x0/x1, calls the observer, then restores
// every register and returns. The original's return value reaches the gallery
// unchanged - the observer only reads it.
//
// p3_disasm_gate.py is the paired gate: it re-checks the same fingerprint and
// the same relocation/symbol facts against the shipping libapp_gallery.so.
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>

#include "maps_base.h"

namespace mgs::p33 {

// P0.0-S2 / OS4 feasibility fingerprint (2026-12-12, gallery 5.4.2.26-1008-cn).
constexpr uint64_t kGetVideoPlayInfoVaddr = 0x160dee8;
constexpr uint64_t kGetVideoPlayInfoSize = 1464;
// The exported name is the full flutter_rust_bridge symbol; "get_video_play_info"
// only appears as its suffix inside .dynstr (index 2527 of .dynsym).
constexpr const char* kGetVideoPlayInfoSymbol =
        "frbgen_hyper_gallery_ui_wire__crate__api__front_end__app__AppInterfaceRef_"
        "get_video_play_info";
constexpr const char* kGetVideoPlayInfoWords = "d10483ff fd005be8 a90c7bfd a90d6ffc";
constexpr uint64_t kBaseGuardVaddr = 0x1a01a00;
constexpr const char* kBaseGuardWords = "f0005a08 f9009100 d65f03c0";

constexpr size_t kDumpBytes = 128;              // first 128 bytes of the return value
constexpr size_t kHexChars = kDumpBytes * 2;    // 256 lowercase hex characters
constexpr size_t kMaxRecords = 32;
constexpr size_t kGuardWords = 4;

enum class Verdict {
    Ok = 0,
    Unreadable,   // the reader refused the address
    Mismatch,     // bytes read, but not the expected instructions
};
const char* verdict_name(Verdict verdict);

// "d10483ff fd005be8 a90c7bfd a90d6ffc" -> 16 little-endian bytes.
bool p33_parse_words(const char* words, unsigned char* out, size_t cap, size_t* out_len);
// Lowercase hex of n bytes (n*2+1 bytes needed).
void p33_hex(const unsigned char* data, size_t n, char* out, size_t cap);

// First four instructions at base+vaddr compared with the constant above.
Verdict p33_check_prologue(MapsByteReader reader, void* ctx, uintptr_t base, char* got_hex,
                           size_t hex_cap);
Verdict p33_check_base_guard(MapsByteReader reader, void* ctx, uintptr_t base, char* got_hex,
                             size_t hex_cap);

struct GateReport {
    Verdict base_guard = Verdict::Unreadable;
    Verdict prologue = Verdict::Unreadable;
    bool symbol_ok = false;    // .dynsym still has it at 0x160dee8 with size 1464
    uint64_t sym_value = 0;
    uint64_t sym_size = 0;
    char got_base[33] = {};
    char got_prologue[33] = {};
    bool ok() const {
        return base_guard == Verdict::Ok && prologue == Verdict::Ok && symbol_ok;
    }
    // "prologue_mismatch", "base_guard_unreadable", "symbol_missing",
    // "symbol_size=1234", "" when ok.
    const char* reason() const;
};

// Runs the whole version gate. A failed gate means "do not hook this build".
GateReport p33_verify(MapsByteReader reader, void* ctx, uintptr_t base);

// ---------------------------------------------------------------------------
// Configuration

struct Config {
    bool enabled = false;   // p33.enabled
    int rate_ms = 250;      // p33.rate_ms (0..5000)
    int max_records = 16;   // p33.max_records (1..kMaxRecords)
};

enum class Gate { Off = 0, Probe = 1 };
const char* gate_name(Gate gate);
Gate p33_gate(const Config& cfg, bool safe_lock, bool crash_flag);

// ---------------------------------------------------------------------------
// Records

struct Record {
    uint32_t seq = 0;
    uintptr_t ret = 0;
    uintptr_t ret1 = 0;
    uintptr_t caller = 0;
    uint64_t caller_off = 0;
    bool readable = false;
    size_t bytes = 0;
    int64_t ts = 0;
    char hex[kHexChars + 1] = {};
};

using Sink = void (*)(void* ctx, const char* line, size_t len);

class Probe {
  public:
    void configure(const Config& cfg);
    void set_reader(MapsByteReader reader, void* ctx);
    void set_sink(Sink sink, void* ctx);
    void set_module_base(uintptr_t base) { module_base_ = base; }
    void set_clock(int64_t (*now_ms)()) { now_ = now_ms; }

    // Called from the naked proxy after the original returned. Reads at most
    // cfg.dump_bytes from ret and hands one line to the sink. Never writes.
    void observe(uintptr_t ret, uintptr_t ret1, uintptr_t caller);

    int count() const { return count_; }
    uint64_t dropped() const { return dropped_; }
    uint64_t unreadable() const { return unreadable_; }
    const Record& at(int index) const { return records_[index]; }
    size_t format(const Record& record, char* out, size_t cap) const;
    std::string summary() const;
    void reset();

  private:
    Config cfg_{};
    MapsByteReader reader_ = nullptr;
    void* reader_ctx_ = nullptr;
    Sink sink_ = nullptr;
    void* sink_ctx_ = nullptr;
    uintptr_t module_base_ = 0;
    int64_t (*now_)() = nullptr;
    Record records_[kMaxRecords] = {};
    int count_ = 0;
    uint64_t dropped_ = 0;
    uint64_t unreadable_ = 0;
    uint32_t seq_ = 0;
    int64_t last_ms_ = 0;
};

// Process-wide probe used by the stub (installed before the hook).
Probe* p33_probe();
void p33_set_probe(Probe* probe);

// Entry point called from the naked stub: ret = x0, ret1 = x1, caller = the
// original caller's x30. Read-only.
extern "C" void p33_observe_ret(uintptr_t ret, uintptr_t ret1, uintptr_t caller) noexcept;

#if defined(__aarch64__)
// Naked call wrapper (240-byte frame). Calls the backup, then the observer,
// then returns exactly what the original returned.
extern "C" void mgs_p33_proxy(void);
#endif

// ---------------------------------------------------------------------------
// Install (injectable hook API so the host tests need no device)

struct HookApi {
    // libxposed NativeAPIEntries.hook_func signature.
    int (*hook)(void* target, void* proxy, void** backup) = nullptr;
    int (*unhook)(void* backup) = nullptr;
};

struct InstallReport {
    GateReport gate;
    bool installed = false;
    bool backup_ok = false;
    uintptr_t target = 0;
    void* backup = nullptr;
    char detail[256] = {};
};

// Verifies the gate, then hooks base+0x160dee8 with the naked probe. The hook is
// undone when the API returns no backup (nothing is left half-installed).
InstallReport p33_install(MapsByteReader reader, void* ctx, uintptr_t base, const HookApi& api);

// ---------------------------------------------------------------------------
// Device glue

#if !defined(_WIN32)
// Appends probe lines to <data_dir>/p33_video_probe.log (O_APPEND, 0600, capped).
// The sink runs on the gallery thread, so it is one write(2) with no allocation.
struct LogFile {
    int fd = -1;
    uint64_t bytes = 0;
    uint64_t max_bytes = 1u << 20;
};
bool p33_open_log(const char* data_dir, LogFile* log, char* err, size_t errlen);
void p33_close_log(LogFile* log);
void p33_file_sink(void* ctx, const char* line, size_t len);
#endif

}  // namespace mgs::p33
