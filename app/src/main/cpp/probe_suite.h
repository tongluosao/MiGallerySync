// OS4 P2.6 read-only probe suite: FRB call trace, Dart_PostCObject payload
// summaries and GOT/slim observation. All three probes are OFF by default and
// have no write path at all: they observe, hash and log, never intercept.
//
// Probe A (FRB call trace): observe-only inline hooks on the gallery's FRB
// exports (cloud_sync__*, cleaner__*, app__AppInterfaceRef_get_*). Each hit
// records the call sequence and the first argument words. Fail-open: a missing
// symbol or a failed install just leaves the probe off.
//
// Probe B (Dart_PostCObject): READ-ONLY. store_dart_post_cobject@0x1a01a00 is
// 12 bytes
//     adrp x8, #0x2544000 / str x0, [x8, #0x120] / ret
// so it is NOT hooked (appendix C2). The global at base+0x2544120 is read and
// the pointer it holds is validated, read-only, to land in executable text of
// libhyper_os_flutter.so; the verdict goes to /status and p26_probe.log and no
// code page is ever written. An earlier build hooked that pointer instead and
// crashed the gallery on the first FRB reply (tombstone_06/07: pc=0 on the
// app-frb-pool thread), so slot 8 is permanently reserved and unused.
//
// Probe C (GOT + slim, PoC-F): the .rela.plt survey (1859 R_AARCH64_JUMP_SLOT
// entries) gives one GOT slot per imported symbol. At runtime the slot holds the
// resolved libc address, so the module reads *(void**)(base + offset), verifies
// it points into an executable mapping, and hooks unlink / unlinkat / rename /
// ftruncate64 observe-only (path hash + caller only; the call is always
// forwarded unchanged). Cleaner_start_slim_scan is resolved through .dynsym and
// its entry is recorded the same way.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "guard.h"
#include "maps_base.h"
#include "retry_policy.h"

namespace mgs {

class StatusStore;

// ---------------------------------------------------------------------------
// Measured anchors (gallery 5.4.2.26-1008-cn; budget report §2.1/§2.2).
constexpr const char* kP26GalleryLib = "libapp_gallery.so";
// The engine that owns the Dart_PostCObject function pointer. B is only ever
// *validated* against this mapping: nothing is ever patched there (the inline
// hook at 0x2544120's target crashed the gallery, tombstone_06/07).
constexpr const char* kP26FlutterLib = "libhyper_os_flutter.so";
// The 12 B store_dart_post_cobject is never hooked; its global is read instead.
constexpr uint64_t kP26StoreDartPostCobjectVaddr = 0x1a01a00;
constexpr uint64_t kP26DartPostCobjectGlobalVaddr = 0x2544120;
constexpr uint64_t kP26CleanerStartSlimScanVaddr = 0x163e95c;
constexpr const char* kP26CleanerSymbols[2] = {
        "Cleaner_start_slim_scan",
        "cleaner__Cleaner_start_slim_scan",
};
constexpr size_t kP26CleanerSymbolCount = 2;

// FRB export prefixes (plan P2.6 A). Matched at the start of the symbol name.
constexpr const char* kP26FrbPrefixes[3] = {
        "cloud_sync__",
        "cleaner__",
        "app__AppInterfaceRef_get_",
};
constexpr size_t kP26FrbPrefixCount = 3;

// GOT slots from the .rela.plt survey: one R_AARCH64_JUMP_SLOT per imported
// symbol, so these offsets are the slot addresses. Runtime value = the libc
// function address the linker wrote into the slot.
struct P26GotSlot {
    const char* name;
    uint64_t offset;
};
constexpr P26GotSlot kP26GotSlots[13] = {
        {"unlink", 0x2528f28},
        {"unlinkat", 0x252aab0},
        {"rename", 0x2528aa8},
        {"ftruncate64", 0x2528e10},
        {"open", 0x252a318},
        {"openat", 0x252aaa8},
        {"mkdir", 0x252aa20},
        {"sqlite3_prepare_v2", 0x252a870},
        {"sqlite3_step", 0x252a858},
        {"getaddrinfo", 0x252aa28},
        {"connect", 0x252a998},
        {"read", 0x2527728},
        {"send", 0x252ab30},
};
constexpr size_t kP26GotSlotCount = 13;

// Slot layout: 0..7 FRB trace, 8 Dart_PostCObject, 9..12 filesystem calls,
// 13 Cleaner_start_slim_scan. One naked proxy per slot.
constexpr int kP26SlotFrbBase = 0;
constexpr int kP26MaxFrbSlots = 8;
constexpr int kP26SlotPostCobject = 8;
constexpr int kP26SlotUnlink = 9;
constexpr int kP26SlotUnlinkat = 10;
constexpr int kP26SlotRename = 11;
constexpr int kP26SlotFtruncate = 12;
constexpr int kP26SlotCleaner = 13;
constexpr int kP26SlotCount = 14;

constexpr int kP26EventCap = 64;
constexpr size_t kP26PathMax = 255;
constexpr size_t kP26PayloadPrefix = 32;

enum class P26SlotKind : int {
    Frb = 0,
    PostCobject = 1,
    Fs = 2,
    Cleaner = 3,
};

const char* p26_slot_name(int slot);
const char* p26_slot_kind_name(P26SlotKind kind);

// ---------------------------------------------------------------------------
// Pure helpers.

// FNV-1a 64: correlation hash only. It exists so a log line can be matched
// across runs without ever writing the path/string itself.
uint64_t p26_hash64(const void* data, size_t len);
bool p26_format_hash(uint64_t hash, char* out, size_t cap);  // 16 lowercase hex
bool p26_name_has_prefix(const char* name, const char* prefix);
int p26_got_slot_index(const char* name);  // -1 when unknown
uintptr_t p26_got_slot_abs(uintptr_t base, int index);
bool p26_addr_is_executable(const std::vector<MapsRegion>& regions, uintptr_t addr);

// Read-only verdict for the Dart_PostCObject global (B). Pure: the device path
// reads the global and calls this; the host tests feed it hand-built maps.
enum class P26GlobalVerdict : int {
    Ok = 0,            // inside an r-xp mapping of kP26FlutterLib
    Zero = 1,          // the engine has not written it yet (transient)
    Unreadable = 2,    // no mapping contains the address
    NotExecutable = 3, // mapped, but not executable text
    WrongLibrary = 4,  // executable, but not libhyper_os_flutter.so
};
const char* p26_global_verdict_name(P26GlobalVerdict verdict);

// Validates that global_value points into kP26FlutterLib executable text.
// Never writes memory, never installs a hook. On Ok, *target_out = global_value.
P26GlobalVerdict p26_check_global_target(uint64_t global_value,
                                         const std::vector<MapsRegion>& regions,
                                         uintptr_t* target_out);

// dart_api.h Dart_CObject_Type values.
enum class DartCObjectType : int32_t {
    Null = 0,
    Bool = 1,
    Int32 = 2,
    Int64 = 3,
    Double = 4,
    String = 5,
    Array = 6,
    TypedData = 7,
    ExternalTypedData = 8,
    Unsupported = 9,
};

struct DartCObjectSummary {
    bool ok = false;
    int32_t type = -1;
    int64_t ivalue = 0;
    uint64_t payload = 0;   // string/array/typed-data pointer (never logged raw)
    uint64_t data_hash = 0; // hash of the bounded payload prefix
    uint32_t length = 0;
    uint32_t prefix_bytes = 0;
    uint8_t prefix[kP26PayloadPrefix] = {};
    char kind[16] = {};
};

// Reads a Dart_CObject through the injected reader. Bounded: at most 32 bytes
// of payload are copied, and a pointer that does not read back is reported as
// unreadable rather than dereferenced.
DartCObjectSummary p26_summarize_cobject(MapsByteReader reader, void* ctx, uintptr_t message);

// ---------------------------------------------------------------------------
// Event ring (preallocated; the hook never allocates or locks).

struct P26Event {
    uint64_t seq = 0;
    uint64_t ts_ms = 0;
    uintptr_t caller = 0;
    uint64_t a0 = 0;
    uint64_t a1 = 0;
    uint64_t a2 = 0;
    uint64_t summary = 0;  // path hash / payload hash / first argument
    uint64_t aux = 0;      // second path hash (rename) / payload length
    uint32_t length = 0;
    uint32_t flags = 0;    // bit0 summary valid, bit1 readable, bit2 payload ok
    uint8_t slot = 0;
    uint8_t kind = 0;
    uint8_t prefix_bytes = 0;
    uint8_t prefix[kP26PayloadPrefix] = {};
};

constexpr uint32_t kP26FlagSummary = 1u << 0;
constexpr uint32_t kP26FlagReadable = 1u << 1;
constexpr uint32_t kP26FlagPayload = 1u << 2;

struct P26Ring {
    P26Event slots[kP26EventCap];
    std::atomic<uint8_t> ready[kP26EventCap] = {};
    std::atomic<uint32_t> claimed{0};
};

void p26_ring_reset(P26Ring* ring);
size_t p26_format_event(const P26Event& event, char* out, size_t cap);

struct P26Counters {
    std::atomic<uint64_t> events{0};
    std::atomic<uint64_t> dropped{0};
    std::atomic<uint64_t> unreadable{0};
    std::atomic<uint64_t> per_slot[kP26SlotCount] = {};
};

// What one hit records. Pure: decides from the slot and arguments only.
struct P26EventPlan {
    bool record = false;
    uint8_t slot = 0;
    uint8_t kind = 0;
    uint32_t flags = 0;
    uint32_t length = 0;
    uint64_t summary = 0;
    uint64_t aux = 0;
    uint8_t prefix_bytes = 0;
    uint8_t prefix[kP26PayloadPrefix] = {};
};

P26EventPlan p26_plan_event(int slot, uint64_t a0, uint64_t a1, uint64_t a2, MapsByteReader reader,
                            void* ctx);

struct P26Observer {
    P26Ring* ring = nullptr;
    P26Counters* counters = nullptr;
    MapsByteReader read = nullptr;
    void* read_ctx = nullptr;
    std::atomic<int64_t>* last_ms = nullptr;  // per-slot rate limiter, kP26SlotCount entries
    uint32_t rate_ms = 250;
    uint32_t limit = 32;  // total recorded events
};

// One hook hit. Never allocates, never locks, never writes anything.
void p26_observe(int slot, uint64_t a0, uint64_t a1, uint64_t a2, uint64_t caller,
                 P26Observer& obs);

// ---------------------------------------------------------------------------
// Read-only status for /status ("p26" object).

struct P26Status {
    bool enabled = false;
    bool dry_run = false;
    int installed = 0;
    int a_slots = 0;
    int a_names = 0;
    bool b_global_ok = false;   // the global was read and validated (read-only)
    bool b_verified = false;    // p26_check_global_target() returned Ok
    // b_hooked stays in the schema for compatibility and is always false now:
    // B is read-only after the crash (tombstone_06/07).
    bool b_hooked = false;
    int c_got_slots = 0;
    int c_hooked = 0;
    bool cleaner_symbol = false;
    bool cleaner_hooked = false;
    uint64_t events = 0;
    uint64_t dropped = 0;
    uint64_t unreadable = 0;
    uint64_t per_slot[kP26SlotCount] = {};
    uint32_t retry_attempts = 0;
    uintptr_t base = 0;
    uintptr_t post_cobject = 0;
    char gate[12] = "off";
    // Terminal/retry reason (drives p26_classify_failure). Empty when healthy.
    char reason[48] = {};
    // Non-fatal observation (e.g. an optional symbol is missing). Never blocks
    // A/B retries and never turns into a terminal Stop.
    char warn[64] = {};
};

std::string p26_status_json(const P26Status& status);

// ---------------------------------------------------------------------------
// Retry classification (pure: covered by the host tests).

// A missing / not-yet-mapped library is transient (libapp_gallery.so is mapped
// after native_init); a layout or symbol mismatch is terminal so a gallery
// update fails closed instead of being retried for a minute.
RetryOutcome p26_classify_failure(const char* reason);

// Gate order checked before any library work, shared by the device start path
// and the host tests: probe.enabled, then the SAFE_LOCK/CRASH sentinel, then
// the presence and validity of config.json. Returns false and sets *reason
// (when non-null) to one of "off", "sentinel", "config_invalid"; on true
// *reason is cleared.
bool probe_gate_open(const GuardState& guard, const char** reason);

// ---------------------------------------------------------------------------
// Device entry points (host build keeps stubs).

RetryOutcome probe_start_for_process(const char* data_dir, const GuardState& guard,
                                     StatusStore* status, const std::atomic<bool>* cancel);

// One immediate attempt plus the bounded background retry (250 ms x 240 by
// default). Starts only when probe.enabled=true, no sentinel is present and the
// hook API exists; returns false when no retry thread was started.
bool probe_start_retry_for_process(const char* data_dir, const GuardState& guard,
                                   StatusStore* status, const std::atomic<bool>* cancel,
                                   const RetryPlan& plan);
void probe_stop_for_process();
P26Status probe_current_status();

}  // namespace mgs
