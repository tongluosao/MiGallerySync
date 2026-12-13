#include "probe_suite.h"

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "elf_dynsym.h"
#include "elf_symbols.h"
#include "frb_hook.h"
#include "json_lite.h"
#include "status_server.h"

#if !defined(_WIN32)
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

namespace mgs {
namespace {

constexpr const char* kSlotNames[kP26SlotCount] = {
        "frb0", "frb1", "frb2", "frb3", "frb4", "frb5", "frb6", "frb7",
        "post_cobject", "unlink", "unlinkat", "rename", "ftruncate64",
        "cleaner_slim",
};

constexpr const char* kSlotKindNames[4] = {"frb", "post_cobject", "fs", "cleaner"};

int64_t p26_now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

// Reads a NUL-terminated C string through the injected reader. Bounded to
// kP26PathMax bytes and always terminated locally; only the hash leaves.
bool p26_read_path(MapsByteReader reader, void* ctx, uintptr_t addr, char* out, size_t cap,
                   size_t* len) {
    if (!reader || !addr || !out || cap < 2) return false;
    memset(out, 0, cap);
    if (!reader(ctx, addr, reinterpret_cast<unsigned char*>(out), cap - 1)) return false;
    out[cap - 1] = '\0';
    size_t n = 0;
    while (n + 1 < cap && out[n] != '\0') ++n;
    *len = n;
    return true;
}

}  // namespace

const char* p26_slot_name(int slot) {
    if (slot < 0 || slot >= kP26SlotCount) return "invalid";
    return kSlotNames[slot];
}

const char* p26_slot_kind_name(P26SlotKind kind) {
    int k = static_cast<int>(kind);
    if (k < 0 || k > 3) return "invalid";
    return kSlotKindNames[k];
}

uint64_t p26_hash64(const void* data, size_t len) {
    const unsigned char* p = static_cast<const unsigned char*>(data);
    uint64_t h = 14695981039346656037ull;  // FNV-1a 64 offset basis
    for (size_t i = 0; i < len; ++i) {
        h ^= static_cast<uint64_t>(p[i]);
        h *= 1099511628211ull;
    }
    return h;
}

bool p26_format_hash(uint64_t hash, char* out, size_t cap) {
    if (!out || cap < 17) return false;
    static const char kHex[] = "0123456789abcdef";
    for (int i = 15; i >= 0; --i) {
        out[i] = kHex[hash & 0xfull];
        hash >>= 4;
    }
    out[16] = '\0';
    return true;
}

bool p26_name_has_prefix(const char* name, const char* prefix) {
    if (!name || !prefix) return false;
    size_t n = strlen(prefix);
    if (n == 0) return false;
    return strncmp(name, prefix, n) == 0;
}

int p26_got_slot_index(const char* name) {
    if (!name) return -1;
    for (size_t i = 0; i < kP26GotSlotCount; ++i) {
        if (strcmp(name, kP26GotSlots[i].name) == 0) return static_cast<int>(i);
    }
    return -1;
}

uintptr_t p26_got_slot_abs(uintptr_t base, int index) {
    if (index < 0 || index >= static_cast<int>(kP26GotSlotCount) || base == 0) return 0;
    return base + static_cast<uintptr_t>(kP26GotSlots[index].offset);
}

bool p26_addr_is_executable(const std::vector<MapsRegion>& regions, uintptr_t addr) {
    if (addr == 0) return false;
    for (const MapsRegion& r : regions) {
        if (addr >= r.start && addr < r.end) return r.executable();
    }
    return false;
}

const char* p26_global_verdict_name(P26GlobalVerdict verdict) {
    switch (verdict) {
        case P26GlobalVerdict::Ok: return "ok";
        case P26GlobalVerdict::Zero: return "zero";
        case P26GlobalVerdict::Unreadable: return "unreadable";
        case P26GlobalVerdict::NotExecutable: return "not_executable";
        case P26GlobalVerdict::WrongLibrary: return "wrong_library";
    }
    return "unreadable";
}

P26GlobalVerdict p26_check_global_target(uint64_t global_value,
                                         const std::vector<MapsRegion>& regions,
                                         uintptr_t* target_out) {
    if (target_out) *target_out = 0;
    if (global_value == 0) return P26GlobalVerdict::Zero;
    const uintptr_t addr = static_cast<uintptr_t>(global_value);
    for (const MapsRegion& r : regions) {
        if (addr < r.start || addr >= r.end) continue;
        // The engine's text mapping is r-xp: a writable, shared or non-exec
        // mapping at that address is not the function pointer we expect.
        if (!r.executable() || !r.private_map()) return P26GlobalVerdict::NotExecutable;
        if (!maps_path_matches(r.path, kP26FlutterLib)) return P26GlobalVerdict::WrongLibrary;
        if (target_out) *target_out = addr;
        return P26GlobalVerdict::Ok;
    }
    return P26GlobalVerdict::Unreadable;
}

DartCObjectSummary p26_summarize_cobject(MapsByteReader reader, void* ctx, uintptr_t message) {
    DartCObjectSummary out;
    if (!reader || message == 0) return out;
    // dart_api.h: struct Dart_CObject { Dart_CObject_Type type; union {...} value; }
    // type is a 32-bit enum at 0 and the union starts at 8 on arm64.
    unsigned char head[32] = {};
    if (!reader(ctx, message, head, sizeof(head))) return out;
    int32_t type = 0;
    memcpy(&type, head, sizeof(type));
    out.type = type;
    out.ok = true;
    auto u64_at = [&](size_t off) {
        uint64_t v = 0;
        memcpy(&v, head + off, sizeof(v));
        return v;
    };
    auto i32_at = [&](size_t off) {
        int32_t v = 0;
        memcpy(&v, head + off, sizeof(v));
        return v;
    };
    auto copy_payload = [&](uintptr_t ptr, uint32_t len) {
        if (ptr == 0) return;
        unsigned char buf[kP26PayloadPrefix] = {};
        uint32_t want = len < kP26PayloadPrefix ? len : static_cast<uint32_t>(kP26PayloadPrefix);
        if (want == 0) want = static_cast<uint32_t>(kP26PayloadPrefix);
        if (!reader(ctx, ptr, buf, want)) return;
        out.prefix_bytes = want;
        memcpy(out.prefix, buf, want);
        out.data_hash = p26_hash64(buf, want);
    };
    switch (static_cast<DartCObjectType>(type)) {
        case DartCObjectType::Null:
            snprintf(out.kind, sizeof(out.kind), "null");
            break;
        case DartCObjectType::Bool:
            out.ivalue = i32_at(8) != 0 ? 1 : 0;
            snprintf(out.kind, sizeof(out.kind), "bool");
            break;
        case DartCObjectType::Int32:
            out.ivalue = i32_at(8);
            snprintf(out.kind, sizeof(out.kind), "int32");
            break;
        case DartCObjectType::Int64:
            out.ivalue = static_cast<int64_t>(u64_at(8));
            snprintf(out.kind, sizeof(out.kind), "int64");
            break;
        case DartCObjectType::Double: {
            // Store the raw IEEE-754 bits: the log prints them in hex and no
            // floating point formatting (and thus no locale) enters the path.
            out.ivalue = static_cast<int64_t>(u64_at(8));
            snprintf(out.kind, sizeof(out.kind), "double");
            break;
        }
        case DartCObjectType::String: {
            // Dart_CObject_String is just const char*: the length is not stored.
            out.payload = u64_at(8);
            snprintf(out.kind, sizeof(out.kind), "string");
            copy_payload(static_cast<uintptr_t>(out.payload), 0);
            uint32_t n = 0;
            while (n < out.prefix_bytes && out.prefix[n] != 0) ++n;
            out.length = n;
            break;
        }
        case DartCObjectType::Array: {
            uint64_t len = u64_at(8);
            out.length = len > 0xffffffffull ? 0xffffffffu : static_cast<uint32_t>(len);
            out.payload = u64_at(16);
            snprintf(out.kind, sizeof(out.kind), "array");
            copy_payload(static_cast<uintptr_t>(out.payload), 0);
            break;
        }
        case DartCObjectType::TypedData:
        case DartCObjectType::ExternalTypedData: {
            int32_t inner = i32_at(8);
            uint64_t len = u64_at(16);
            out.payload = u64_at(24);
            out.length = len > 0xffffffffull ? 0xffffffffu : static_cast<uint32_t>(len);
            snprintf(out.kind, sizeof(out.kind), "%s:%d",
                     type == static_cast<int32_t>(DartCObjectType::TypedData) ? "typed_data"
                                                                             : "ext_typed_data",
                     inner);
            copy_payload(static_cast<uintptr_t>(out.payload), out.length);
            break;
        }
        default:
            snprintf(out.kind, sizeof(out.kind), "unsupported");
            break;
    }
    return out;
}

void p26_ring_reset(P26Ring* ring) {
    if (!ring) return;
    ring->claimed.store(0, std::memory_order_relaxed);
    for (int i = 0; i < kP26EventCap; ++i) {
        ring->ready[i].store(0, std::memory_order_relaxed);
        ring->slots[i] = P26Event{};
    }
}

size_t p26_format_event(const P26Event& e, char* out, size_t cap) {
    if (!out || cap == 0) return 0;
    char hash[17] = {0};
    char aux[17] = {0};
    char hex[2 * kP26PayloadPrefix + 1] = {0};
    size_t hn = 0;
    if (e.flags & kP26FlagSummary) p26_format_hash(e.summary, hash, sizeof(hash));
    if (e.aux != 0) p26_format_hash(e.aux, aux, sizeof(aux));
    for (uint32_t i = 0; i < e.prefix_bytes && i < kP26PayloadPrefix; ++i) {
        snprintf(hex + hn, sizeof(hex) - hn, "%02x", e.prefix[i]);
        hn += 2;
    }
    int n = snprintf(out, cap,
                     "slot=%s kind=%s seq=%llu ts=%lld caller=0x%llx a0=0x%llx a1=0x%llx "
                     "a2=0x%llx summary=%s aux=%s len=%u flags=0x%x hex=%s",
                     p26_slot_name(e.slot), p26_slot_kind_name(static_cast<P26SlotKind>(e.kind)),
                     static_cast<unsigned long long>(e.seq), static_cast<long long>(e.ts_ms),
                     static_cast<unsigned long long>(e.caller),
                     static_cast<unsigned long long>(e.a0),
                     static_cast<unsigned long long>(e.a1),
                     static_cast<unsigned long long>(e.a2),
                     (e.flags & kP26FlagSummary) ? hash : "-", e.aux != 0 ? aux : "-", e.length,
                     e.flags, hex);
    if (n < 0) return 0;
    if (static_cast<size_t>(n) >= cap) return cap - 1;
    return static_cast<size_t>(n);
}

P26EventPlan p26_plan_event(int slot, uint64_t a0, uint64_t a1, uint64_t a2, MapsByteReader reader,
                            void* ctx) {
    P26EventPlan plan;
    static_cast<void>(a2);  // no slot uses a third argument word
    if (slot < 0 || slot >= kP26SlotCount) return plan;
    plan.slot = static_cast<uint8_t>(slot);
    plan.record = true;
    plan.kind = static_cast<uint8_t>(P26SlotKind::Frb);
    if (slot < kP26MaxFrbSlots) {
        // Probe A: the first argument word is the only summary kept. It is a
        // pointer or an integer, never text.
        plan.summary = a0;
        plan.flags = kP26FlagSummary;
        return plan;
    }
    if (slot == kP26SlotPostCobject) {
        plan.kind = static_cast<uint8_t>(P26SlotKind::PostCobject);
        DartCObjectSummary s = p26_summarize_cobject(reader, ctx, static_cast<uintptr_t>(a0));
        if (!s.ok) {
            // The call itself is still logged; only the payload read failed.
            plan.flags = kP26FlagReadable;
            return plan;
        }
        plan.flags = kP26FlagSummary;
        plan.summary = s.data_hash;
        plan.aux = static_cast<uint64_t>(s.length);
        plan.length = s.length;
        plan.prefix_bytes = static_cast<uint8_t>(s.prefix_bytes);
        if (s.prefix_bytes > 0) memcpy(plan.prefix, s.prefix, s.prefix_bytes);
        return plan;
    }
    if (slot == kP26SlotCleaner) {
        plan.kind = static_cast<uint8_t>(P26SlotKind::Cleaner);
        plan.summary = a0;
        plan.flags = kP26FlagSummary;
        return plan;
    }
    // Probe C: filesystem calls. unlink(a0), unlinkat(a0 dirfd, a1 path),
    // rename(a0 old, a1 new), ftruncate64(a0 fd, a1 length - no path at all).
    plan.kind = static_cast<uint8_t>(P26SlotKind::Fs);
    if (slot == kP26SlotFtruncate) {
        // No path argument: record the descriptor and the requested length.
        plan.summary = a0;
        plan.aux = a1;
        plan.flags = kP26FlagSummary;
        return plan;
    }
    uintptr_t path_addr = 0;
    if (slot == kP26SlotUnlink) {
        path_addr = static_cast<uintptr_t>(a0);
    } else if (slot == kP26SlotUnlinkat) {
        path_addr = static_cast<uintptr_t>(a1);
    } else if (slot == kP26SlotRename) {
        path_addr = static_cast<uintptr_t>(a0);
    }
    char buf[kP26PathMax + 1] = {0};
    size_t len = 0;
    if (!p26_read_path(reader, ctx, path_addr, buf, sizeof(buf), &len)) {
        plan.flags = kP26FlagReadable;
        return plan;
    }
    plan.summary = p26_hash64(buf, len);
    plan.length = static_cast<uint32_t>(len);
    plan.flags = kP26FlagSummary;
    if (slot == kP26SlotRename) {
        char buf2[kP26PathMax + 1] = {0};
        size_t len2 = 0;
        if (p26_read_path(reader, ctx, static_cast<uintptr_t>(a1), buf2, sizeof(buf2), &len2)) {
            plan.aux = p26_hash64(buf2, len2);
        }
    }
    return plan;
}

void p26_observe(int slot, uint64_t a0, uint64_t a1, uint64_t a2, uint64_t caller,
                 P26Observer& obs) {
    if (!obs.ring || !obs.counters) return;
    if (slot < 0 || slot >= kP26SlotCount) return;
    obs.counters->per_slot[slot].fetch_add(1, std::memory_order_relaxed);
    if (obs.limit != 0 && obs.counters->events.load(std::memory_order_relaxed) >= obs.limit) {
        obs.counters->dropped.fetch_add(1, std::memory_order_relaxed);
        return;
    }
    // Per-slot rate limit: one recorded event per slot per rate_ms window. The
    // CAS keeps the hot path lock-free; a lost race simply drops the event.
    if (obs.last_ms && obs.rate_ms > 0) {
        int64_t now = p26_now_ms();
        int64_t prev = obs.last_ms[slot].load(std::memory_order_relaxed);
        if (prev != 0 && now - prev < static_cast<int64_t>(obs.rate_ms)) {
            obs.counters->dropped.fetch_add(1, std::memory_order_relaxed);
            return;
        }
        if (!obs.last_ms[slot].compare_exchange_strong(prev, now, std::memory_order_relaxed)) {
            obs.counters->dropped.fetch_add(1, std::memory_order_relaxed);
            return;
        }
    }
    P26EventPlan plan = p26_plan_event(slot, a0, a1, a2, obs.read, obs.read_ctx);
    if (!plan.record) return;
    if (plan.flags & kP26FlagReadable) {
        obs.counters->unreadable.fetch_add(1, std::memory_order_relaxed);
    }
    uint32_t idx = obs.ring->claimed.fetch_add(1, std::memory_order_relaxed);
    if (idx >= static_cast<uint32_t>(kP26EventCap)) {
        obs.counters->dropped.fetch_add(1, std::memory_order_relaxed);
        return;
    }
    P26Event& e = obs.ring->slots[idx];
    e = P26Event{};
    e.seq = obs.counters->events.fetch_add(1, std::memory_order_relaxed) + 1;
    e.ts_ms = static_cast<uint64_t>(p26_now_ms());
    e.caller = static_cast<uintptr_t>(caller);
    e.a0 = a0;
    e.a1 = a1;
    e.a2 = a2;
    e.summary = plan.summary;
    e.aux = plan.aux;
    e.length = plan.length;
    e.flags = plan.flags;
    e.slot = plan.slot;
    e.kind = plan.kind;
    e.prefix_bytes = plan.prefix_bytes;
    if (plan.prefix_bytes > 0) memcpy(e.prefix, plan.prefix, plan.prefix_bytes);
    obs.ring->ready[idx].store(1, std::memory_order_release);
}

namespace {

void p26_json_escape(const char* in, char* out, size_t cap) {
    if (!out || cap == 0) return;
    size_t n = 0;
    for (const char* p = in; p && *p && n + 2 < cap; ++p) {
        unsigned char c = static_cast<unsigned char>(*p);
        if (c == '"' || c == '\\') {
            out[n++] = '\\';
            out[n++] = static_cast<char>(c);
        } else if (c < 0x20 || c > 0x7e) {
            out[n++] = '?';
        } else {
            out[n++] = static_cast<char>(c);
        }
    }
    out[n] = '\0';
}

}  // namespace

std::string p26_status_json(const P26Status& s) {
    char gate[24] = {0};
    char reason[96] = {0};
    char warn[128] = {0};
    char a_prefixes[8] = {0};
    p26_json_escape(s.gate, gate, sizeof(gate));
    p26_json_escape(s.reason, reason, sizeof(reason));
    p26_json_escape(s.warn, warn, sizeof(warn));
    snprintf(a_prefixes, sizeof(a_prefixes), "%u", static_cast<unsigned>(kP26FrbPrefixCount));
    char buf[1024];
    int n = snprintf(buf, sizeof(buf),
                     "{\"enabled\":%s,\"dry_run\":%s,\"gate\":\"%s\",\"installed\":%d,"
                     "\"a\":{\"prefixes\":%s,\"slots\":%d,\"names\":%d},"
                     "\"b\":{\"global_ok\":%s,\"verified\":%s,\"hooked\":%s,"
                     "\"addr\":\"0x%llx\"},"
                     "\"c\":{\"got\":%d,\"hooked\":%d,\"cleaner_symbol\":%s,"
                     "\"cleaner_hooked\":%s},"
                     "\"events\":%llu,\"dropped\":%llu,\"unreadable\":%llu,\"retry_attempts\":%u,"
                     "\"per_slot\":[",
                     s.enabled ? "true" : "false", s.dry_run ? "true" : "false", gate, s.installed,
                     a_prefixes, s.a_slots, s.a_names, s.b_global_ok ? "true" : "false",
                     s.b_verified ? "true" : "false", s.b_hooked ? "true" : "false",
                     static_cast<unsigned long long>(s.post_cobject), s.c_got_slots, s.c_hooked,
                     s.cleaner_symbol ? "true" : "false", s.cleaner_hooked ? "true" : "false",
                     static_cast<unsigned long long>(s.events),
                     static_cast<unsigned long long>(s.dropped),
                     static_cast<unsigned long long>(s.unreadable), s.retry_attempts);
    if (n < 0) return "{}";
    std::string out(buf, static_cast<size_t>(n));
    for (int i = 0; i < kP26SlotCount; ++i) {
        char item[32];
        snprintf(item, sizeof(item), "%s%llu", i == 0 ? "" : ",",
                 static_cast<unsigned long long>(s.per_slot[i]));
        out += item;
    }
    char tail[512];
    int m = snprintf(tail, sizeof(tail),
                     "],\"base\":\"0x%llx\",\"reason\":\"%s\",\"warn\":\"%s\"}",
                     static_cast<unsigned long long>(s.base), reason, warn);
    if (m > 0) out.append(tail, static_cast<size_t>(m));
    return out;
}

RetryOutcome p26_classify_failure(const char* reason) {
    if (!reason) return RetryOutcome::Stop;
    // libapp_gallery.so is mapped after native_init (and the Dart_PostCObject
    // global is written by the engine a moment later), so these are transient.
    if (strcmp(reason, "maps_unavailable") == 0) return RetryOutcome::Retry;
    if (strcmp(reason, "base_unverified") == 0) return RetryOutcome::Retry;
    if (strcmp(reason, "lib_path_missing") == 0) return RetryOutcome::Retry;
    if (strcmp(reason, "store_unreadable") == 0) return RetryOutcome::Retry;
    if (strcmp(reason, "b_global_unreadable") == 0) return RetryOutcome::Retry;
    // An optional symbol (Cleaner_start_slim_scan) is not installed on every
    // build. That is a warning, never a terminal Stop: the A/B probes must
    // still be attempted (phase4-final-pass.md, t5 blocker 2).
    if (strcmp(reason, "cleaner_symbol_missing") == 0) return RetryOutcome::Retry;
    // Everything else (guard_parse, store_layout_mismatch, b_not_executable,
    // b_wrong_library, no_hook_api, install_failed, sentinel, ...) is a
    // build/layout mismatch: retrying cannot fix it, so fail closed.
    return RetryOutcome::Stop;
}

bool probe_gate_open(const GuardState& guard, const char** reason) {
    if (reason) *reason = nullptr;
    if (!guard.probe_enabled) {
        if (reason) *reason = "off";
        return false;
    }
    if (guard.safe_lock || guard.crash_flag) {
        if (reason) *reason = "sentinel";
        return false;
    }
    if (!guard.config_present || !guard.config_valid) {
        if (reason) *reason = "config_invalid";
        return false;
    }
    return true;
}

#if !defined(_WIN32)

namespace {

// ---------------------------------------------------------------------------
// Naked proxies. Same 224-byte frame as the device-verified P1a proxies
// (event_watcher.cpp:356-434): x29/x30 at #72, x18 at #88, x0-x8, q0-q7. x30,
// the return address of the ORIGINAL caller, is passed as the 5th argument so
// every event records the caller; it is restored across the bl for the t8
// SIGABRT reason recorded there.
#define MGS_P26_PROXY(N)                                                        \
    extern "C" __attribute__((naked, noinline, used, visibility("hidden"))) void \
    mgs_p26_proxy_##N(void) {                                                   \
        __asm__ __volatile__(                                                   \
            "sub sp, sp, #224\n"                                                \
            "stp x29, x30, [sp, #72]\n"                                         \
            "str x18, [sp, #88]\n"                                              \
            "stp x0, x1, [sp, #0]\n"                                            \
            "stp x2, x3, [sp, #16]\n"                                           \
            "stp x4, x5, [sp, #32]\n"                                           \
            "stp x6, x7, [sp, #48]\n"                                           \
            "str x8, [sp, #64]\n"                                               \
            "stp q0, q1, [sp, #96]\n"                                           \
            "stp q2, q3, [sp, #128]\n"                                          \
            "stp q4, q5, [sp, #160]\n"                                          \
            "stp q6, q7, [sp, #192]\n"                                          \
            "mov x4, x30\n"                                                     \
            "mov x3, x2\n"                                                      \
            "mov x2, x1\n"                                                      \
            "mov x1, x0\n"                                                      \
            "mov x0, #" #N "\n"                                                 \
            "bl mgs_p26_observe\n"                                              \
            "ldp q6, q7, [sp, #192]\n"                                          \
            "ldp q4, q5, [sp, #160]\n"                                          \
            "ldp q2, q3, [sp, #128]\n"                                          \
            "ldp q0, q1, [sp, #96]\n"                                           \
            "ldr x8, [sp, #64]\n"                                               \
            "ldp x6, x7, [sp, #48]\n"                                           \
            "ldp x4, x5, [sp, #32]\n"                                           \
            "ldp x2, x3, [sp, #16]\n"                                           \
            "ldp x0, x1, [sp, #0]\n"                                            \
            "ldr x18, [sp, #88]\n"                                              \
            "ldp x29, x30, [sp, #72]\n"                                         \
            "add sp, sp, #224\n"                                                \
            "adrp x16, mgs_p26_backup_" #N "\n"                                 \
            "add x16, x16, :lo12:mgs_p26_backup_" #N "\n"                       \
            "ldr x16, [x16]\n"                                                  \
            "cbz x16, 99f\n"                                                    \
            "br x16\n"                                                          \
            "99:\n"                                                             \
            "ret\n");                                                           \
    }

extern "C" {
__attribute__((visibility("hidden"))) void* mgs_p26_backup_0 = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p26_backup_1 = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p26_backup_2 = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p26_backup_3 = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p26_backup_4 = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p26_backup_5 = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p26_backup_6 = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p26_backup_7 = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p26_backup_8 = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p26_backup_9 = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p26_backup_10 = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p26_backup_11 = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p26_backup_12 = nullptr;
__attribute__((visibility("hidden"))) void* mgs_p26_backup_13 = nullptr;
}

MGS_P26_PROXY(0)
MGS_P26_PROXY(1)
MGS_P26_PROXY(2)
MGS_P26_PROXY(3)
MGS_P26_PROXY(4)
MGS_P26_PROXY(5)
MGS_P26_PROXY(6)
MGS_P26_PROXY(7)
MGS_P26_PROXY(8)
MGS_P26_PROXY(9)
MGS_P26_PROXY(10)
MGS_P26_PROXY(11)
MGS_P26_PROXY(12)
MGS_P26_PROXY(13)

void (*const kP26Proxies[kP26SlotCount])(void) = {
        mgs_p26_proxy_0,  mgs_p26_proxy_1,  mgs_p26_proxy_2,  mgs_p26_proxy_3,
        mgs_p26_proxy_4,  mgs_p26_proxy_5,  mgs_p26_proxy_6,  mgs_p26_proxy_7,
        mgs_p26_proxy_8,  mgs_p26_proxy_9,  mgs_p26_proxy_10, mgs_p26_proxy_11,
        mgs_p26_proxy_12, mgs_p26_proxy_13,
};

void** const kP26Backups[kP26SlotCount] = {
        &mgs_p26_backup_0,  &mgs_p26_backup_1,  &mgs_p26_backup_2,  &mgs_p26_backup_3,
        &mgs_p26_backup_4,  &mgs_p26_backup_5,  &mgs_p26_backup_6,  &mgs_p26_backup_7,
        &mgs_p26_backup_8,  &mgs_p26_backup_9,  &mgs_p26_backup_10, &mgs_p26_backup_11,
        &mgs_p26_backup_12, &mgs_p26_backup_13,
};

struct P26Runtime {
    std::mutex mu;
    P26Status status;
    P26Ring ring;
    P26Counters counters;
    std::atomic<int64_t> last_ms[kP26SlotCount] = {};
    std::atomic<bool> stop{false};
    std::atomic<bool> starting{false};
    std::atomic<uint32_t> retry_attempts{0};
    std::thread thread;
    std::string data_dir;
    StatusStore* status_store = nullptr;
    P26Observer observer;
    void* backups[kP26SlotCount] = {};
    uint8_t hooked[kP26SlotCount] = {};
    uint32_t rate_ms = 250;
    uint32_t limit = 32;
    bool log_full = false;
    int log_lines = 0;
    char frb_names[kP26MaxFrbSlots][96] = {};
};

P26Runtime g_p26;

void p26_reason(const char* reason) {
    std::lock_guard<std::mutex> lock(g_p26.mu);
    snprintf(g_p26.status.reason, sizeof(g_p26.status.reason), "%s", reason ? reason : "");
}

void p26_append_line(const char* line);

// Non-fatal observation: recorded in status.warn and the probe log, never in
// status.reason, so p26_classify_failure() cannot turn it into a Stop.
void p26_warn(const char* warn) {
    {
        std::lock_guard<std::mutex> lock(g_p26.mu);
        snprintf(g_p26.status.warn, sizeof(g_p26.status.warn), "%s", warn ? warn : "");
    }
    if (!warn || !*warn) return;
    char line[128];
    snprintf(line, sizeof(line), "p26_warn warn=%s\n", warn);
    p26_append_line(line);
}

void p26_append_line(const char* line) {
    if (!line || !*line || g_p26.data_dir.empty() || g_p26.log_full) return;
    std::string path = g_p26.data_dir + "/p26_probe.log";
    int fd = ::open(path.c_str(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0) return;
    size_t len = strlen(line);
    size_t off = 0;
    bool ok = true;
    while (off < len) {
        ssize_t written = ::write(fd, line + off, len - off);
        if (written <= 0) {
            ok = false;
            break;
        }
        off += static_cast<size_t>(written);
    }
    struct stat st;
    if (ok && ::fstat(fd, &st) == 0 && st.st_size > 1024 * 1024) g_p26.log_full = true;
    if (!ok) g_p26.log_full = true;
    ::close(fd);
    if (ok) ++g_p26.log_lines;
}

bool p26_resolve_base(uintptr_t* base_out, std::vector<MapsRegion>* regions, std::string* so_path) {
    if (!base_out || !regions || !so_path) return false;
    if (maps_read_self(regions) == 0) {
        p26_reason("maps_unavailable");
        return false;
    }
    ExportGuard guard{};
    if (!maps_export_guard(kAppSetDownloadStatusCallbackVaddr, "AppSetDownloadStatusCallback",
                           "d101c3ff a9026ffe a90367fa a9045ff8", &guard)) {
        p26_reason("guard_parse");
        return false;
    }
    MapsBaseSearchStats stats{};
    uintptr_t base = maps_find_verified_base(*regions, kP26GalleryLib, maps_read_self_mem, nullptr,
                                             &guard, 1, &stats);
    if (base == 0) {
        p26_reason("base_unverified");
        return false;
    }
    for (const MapsRegion& r : *regions) {
        if (!r.path.empty() && maps_path_matches(r.path.c_str(), kP26GalleryLib)) {
            *so_path = r.path;
            break;
        }
    }
    *base_out = base;
    return true;
}

// Confirms the build still matches the measured layout of the 12 B
// store_dart_post_cobject before the global it writes is trusted:
// adrp x8, #page(0x2544120) / str x0, [x8, #0x120] / ret.
bool p26_check_store_layout(uintptr_t base) {
    unsigned char bytes[12] = {};
    if (!maps_read_self_mem(nullptr, base + static_cast<uintptr_t>(kP26StoreDartPostCobjectVaddr),
                            bytes, sizeof(bytes))) {
        p26_reason("store_unreadable");
        return false;
    }
    uint32_t w0 = 0, w1 = 0, w2 = 0;
    memcpy(&w0, bytes, 4);
    memcpy(&w1, bytes + 4, 4);
    memcpy(&w2, bytes + 8, 4);
    bool adrp = (w0 & 0x9f000000u) == 0x90000000u;
    bool str_slot = (w1 & 0xffc00000u) == 0xf9000000u;
    if (!adrp || !str_slot || w2 != 0xd65f03c0u) {
        p26_reason("store_layout_mismatch");
        return false;
    }
    return true;
}

bool p26_install_slot(int slot, uintptr_t target, const char* name) {
    if (slot < 0 || slot >= kP26SlotCount || target == 0) return false;
    if (g_p26.hooked[slot]) return true;
    FrbHookApi api = frb_hook_api();
    if (!api.hook) {
        p26_reason("no_hook_api");
        return false;
    }
    int rc = api.hook(reinterpret_cast<void*>(target),
                      reinterpret_cast<void*>(kP26Proxies[slot]), kP26Backups[slot]);
    void* backup = *kP26Backups[slot];
    if (rc != 0 || !backup) {
        p26_reason("install_failed");
        if (backup && api.unhook) api.unhook(backup);
        *kP26Backups[slot] = nullptr;
        return false;
    }
    g_p26.backups[slot] = backup;
    g_p26.hooked[slot] = 1;
    g_p26.status.installed++;
    char line[288];
    snprintf(line, sizeof(line), "p26_install slot=%s target=0x%llx name=%s\n",
             p26_slot_name(slot), static_cast<unsigned long long>(target), name ? name : "-");
    p26_append_line(line);
    return true;
}

int p26_install_frb(uintptr_t base, const std::string& so_path, int max_slots) {
    if (max_slots <= 0) max_slots = kP26MaxFrbSlots;
    if (max_slots > kP26MaxFrbSlots) max_slots = kP26MaxFrbSlots;
    std::vector<char> names(512 * 160);
    std::vector<ElfSymInfo> infos(512);
    char err[160] = {};
    uintptr_t seen[kP26MaxFrbSlots] = {};
    int seen_n = 0;
    int installed = 0;
    int matched = 0;
    for (size_t p = 0; p < kP26FrbPrefixCount && installed < max_slots; ++p) {
        memset(err, 0, sizeof(err));
        size_t n = dynsym_match(so_path.c_str(), kP26FrbPrefixes[p], names.data(), 160,
                                infos.data(), infos.size(), err, sizeof(err));
        for (size_t i = 0; i < n && installed < max_slots; ++i) {
            const char* name = names.data() + i * 160;
            if (!p26_name_has_prefix(name, kP26FrbPrefixes[p])) continue;
            if (infos[i].value == 0) continue;
            uintptr_t addr = base + static_cast<uintptr_t>(infos[i].value);
            bool dup = false;
            for (int k = 0; k < seen_n; ++k) {
                if (seen[k] == addr) dup = true;
            }
            if (dup) continue;
            ++matched;
            if (!p26_install_slot(kP26SlotFrbBase + installed, addr, name)) continue;
            snprintf(g_p26.frb_names[installed], sizeof(g_p26.frb_names[installed]), "%s", name);
            seen[seen_n++] = addr;
            ++installed;
        }
    }
    g_p26.status.a_slots = installed;
    g_p26.status.a_names = matched;
    return installed;
}

// B probe: READ-ONLY. The inline hook that used to sit on Dart_PostCObject
// crashed the gallery on the first FRB reply (tombstone_06/07: pc=0 on the
// app-frb-pool thread, b.global_ok=false afterwards), so this path only reads
// base+0x2544120, validates that the pointer lands in executable text of
// libhyper_os_flutter.so and records the verdict in p26_probe.log. It never
// touches a code page and never installs a slot.
bool p26_install_post_cobject(uintptr_t base, const std::vector<MapsRegion>& regions) {
    void* ptr = nullptr;
    if (!maps_read_self_mem(nullptr, base + static_cast<uintptr_t>(kP26DartPostCobjectGlobalVaddr),
                            reinterpret_cast<unsigned char*>(&ptr), sizeof(ptr))) {
        p26_reason("b_global_unreadable");
        return false;
    }
    const uintptr_t value = reinterpret_cast<uintptr_t>(ptr);
    uintptr_t target = 0;
    const P26GlobalVerdict verdict = p26_check_global_target(value, regions, &target);
    {
        std::lock_guard<std::mutex> lock(g_p26.mu);
        g_p26.status.post_cobject = value;
        // Never hooked: kept false so /status cannot suggest a patch is live.
        g_p26.status.b_hooked = false;
        if (verdict == P26GlobalVerdict::Ok) {
            g_p26.status.b_global_ok = true;
            g_p26.status.b_verified = true;
        }
    }
    {
        char line[192];
        snprintf(line, sizeof(line), "p26_b_readonly addr=0x%llx verdict=%s hooked=0\n",
                 static_cast<unsigned long long>(value), p26_global_verdict_name(verdict));
        p26_append_line(line);
    }
    switch (verdict) {
        case P26GlobalVerdict::Ok:
            return true;
        case P26GlobalVerdict::Zero:
        case P26GlobalVerdict::Unreadable:
            // The engine writes the global a moment after native_init.
            p26_reason("b_global_unreadable");
            return false;
        case P26GlobalVerdict::NotExecutable:
            p26_reason("b_not_executable");
            return false;
        case P26GlobalVerdict::WrongLibrary:
            p26_reason("b_wrong_library");
            return false;
    }
    p26_reason("b_not_executable");
    return false;
}

int p26_install_got(uintptr_t base, const std::vector<MapsRegion>& regions) {
    struct GotTarget {
        const char* name;
        int slot;
    };
    const GotTarget targets[4] = {
            {"unlink", kP26SlotUnlink},
            {"unlinkat", kP26SlotUnlinkat},
            {"rename", kP26SlotRename},
            {"ftruncate64", kP26SlotFtruncate},
    };
    int installed = 0;
    int readable = 0;
    for (const GotTarget& t : targets) {
        int idx = p26_got_slot_index(t.name);
        uintptr_t slot_addr = p26_got_slot_abs(base, idx);
        if (slot_addr == 0) continue;
        void* fn = nullptr;
        if (!maps_read_self_mem(nullptr, slot_addr, reinterpret_cast<unsigned char*>(&fn),
                                sizeof(fn)) ||
            fn == nullptr) {
            continue;
        }
        ++readable;
        if (!p26_addr_is_executable(regions, reinterpret_cast<uintptr_t>(fn))) continue;
        if (p26_install_slot(t.slot, reinterpret_cast<uintptr_t>(fn), t.name)) ++installed;
    }
    g_p26.status.c_got_slots = readable;
    g_p26.status.c_hooked = installed;
    return installed;
}

bool p26_install_cleaner(uintptr_t base, const std::string& so_path) {
    ElfSymInfo infos[kP26CleanerSymbolCount] = {};
    char err[160] = {};
    uint64_t value = 0;
    if (dynsym_find(so_path.c_str(), kP26CleanerSymbols, kP26CleanerSymbolCount, infos, err,
                    sizeof(err))) {
        for (size_t i = 0; i < kP26CleanerSymbolCount; ++i) {
            if (infos[i].value != 0) {
                value = infos[i].value;
                break;
            }
        }
    }
    if (value == 0) {
        // Optional symbol: not every gallery build carries it. Warn only, so
        // the A/B probes still run and the retry loop is not stopped.
        p26_warn("cleaner_symbol_missing");
        return false;
    }
    g_p26.status.cleaner_symbol = true;
    if (!p26_install_slot(kP26SlotCleaner, base + static_cast<uintptr_t>(value),
                          "Cleaner_start_slim_scan")) {
        return false;
    }
    g_p26.status.cleaner_hooked = true;
    return true;
}

void p26_publish() {
    P26Status copy;
    {
        std::lock_guard<std::mutex> lock(g_p26.mu);
        g_p26.status.events = g_p26.counters.events.load(std::memory_order_relaxed);
        g_p26.status.dropped = g_p26.counters.dropped.load(std::memory_order_relaxed);
        g_p26.status.unreadable = g_p26.counters.unreadable.load(std::memory_order_relaxed);
        for (int i = 0; i < kP26SlotCount; ++i) {
            g_p26.status.per_slot[i] = g_p26.counters.per_slot[i].load(std::memory_order_relaxed);
        }
        copy = g_p26.status;
    }
    if (g_p26.status_store) g_p26.status_store->set_p26(p26_status_json(copy));
}

size_t p26_drain(uint32_t* cursor, char* buf, size_t cap, size_t max) {
    size_t used = 0;
    for (size_t k = 0; k < max; ++k) {
        uint32_t idx = *cursor;
        if (idx >= static_cast<uint32_t>(kP26EventCap) ||
            idx >= g_p26.ring.claimed.load(std::memory_order_relaxed)) {
            break;
        }
        if (g_p26.ring.ready[idx].load(std::memory_order_acquire) == 0) break;
        size_t n = p26_format_event(g_p26.ring.slots[idx], buf + used, cap - used - 1);
        g_p26.ring.ready[idx].store(0, std::memory_order_release);
        ++(*cursor);
        if (n == 0) break;
        used += n;
        buf[used++] = '\n';
    }
    return used;
}

void p26_thread_main() {
    uint32_t cursor = 0;
    int64_t last_publish = 0;
    char buf[8 * 512];
    while (!g_p26.stop.load(std::memory_order_relaxed)) {
        size_t used = p26_drain(&cursor, buf, sizeof(buf), 8);
        if (used > 0) p26_append_line(std::string(buf, used).c_str());
        int64_t now = p26_now_ms();
        if (now - last_publish >= 1000) {
            p26_publish();
            last_publish = now;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
    }
    size_t used = p26_drain(&cursor, buf, sizeof(buf), 8);
    if (used > 0) p26_append_line(std::string(buf, used).c_str());
    p26_publish();
}

}  // namespace

extern "C" __attribute__((used, visibility("hidden"))) void mgs_p26_observe(
        int slot, unsigned long long a0, unsigned long long a1, unsigned long long a2,
        unsigned long long caller) {
    p26_observe(slot, a0, a1, a2, caller, g_p26.observer);
}

// True when the last failed attempt recorded a transient reason.
RetryOutcome p26_classify_current() {
    char reason[sizeof(g_p26.status.reason)] = {};
    {
        std::lock_guard<std::mutex> lock(g_p26.mu);
        snprintf(reason, sizeof(reason), "%s", g_p26.status.reason);
    }
    return p26_classify_failure(reason);
}

RetryOutcome probe_start_for_process(const char* data_dir, const GuardState& guard,
                                     StatusStore* status, const std::atomic<bool>* cancel) {
    bool enabled = guard.probe_enabled;
    {
        std::lock_guard<std::mutex> lock(g_p26.mu);
        g_p26.status = P26Status{};
        g_p26.status.enabled = enabled;
        g_p26.status.retry_attempts = g_p26.retry_attempts.load(std::memory_order_relaxed);
        g_p26.status.dry_run = guard.probe_dry_run;
        snprintf(g_p26.status.gate, sizeof(g_p26.status.gate), "%s",
                 enabled ? "read_only" : "off");
        g_p26.status_store = status;
    }
    // Gate order lives in probe_gate_open (pure, host-tested). Default off stays
    // silent: no library probe, no hook, no log file.
    const char* gate_reason = nullptr;
    if (!probe_gate_open(guard, &gate_reason)) {
        if (strcmp(gate_reason, "off") != 0) p26_reason(gate_reason);
        p26_publish();
        return RetryOutcome::Stop;
    }
    if (cancel && cancel->load()) {
        p26_reason("cancelled");
        p26_publish();
        return RetryOutcome::Stop;
    }
    if (g_p26.thread.joinable() || g_p26.status.installed > 0) return RetryOutcome::Done;
    if (g_p26.starting.exchange(true)) return RetryOutcome::Retry;

    g_p26.data_dir = data_dir ? data_dir : "";
    g_p26.rate_ms = guard.probe_rate_ms;
    g_p26.limit = guard.probe_limit;
    g_p26.observer.ring = &g_p26.ring;
    g_p26.observer.counters = &g_p26.counters;
    g_p26.observer.read = maps_read_self_mem;
    g_p26.observer.read_ctx = nullptr;
    g_p26.observer.last_ms = g_p26.last_ms;
    g_p26.observer.rate_ms = g_p26.rate_ms;
    g_p26.observer.limit = g_p26.limit;
    p26_ring_reset(&g_p26.ring);
    for (int i = 0; i < kP26SlotCount; ++i) g_p26.last_ms[i].store(0, std::memory_order_relaxed);
    g_p26.stop.store(false);
    g_p26.log_full = false;
    g_p26.log_lines = 0;

    std::vector<MapsRegion> regions;
    std::string so_path;
    uintptr_t base = 0;
    if (!p26_resolve_base(&base, &regions, &so_path)) {
        const RetryOutcome result = p26_classify_current();
        g_p26.starting.store(false);
        p26_publish();
        return result;
    }
    {
        std::lock_guard<std::mutex> lock(g_p26.mu);
        g_p26.status.base = base;
    }
    if (!p26_check_store_layout(base)) {
        const RetryOutcome result = p26_classify_current();
        g_p26.starting.store(false);
        p26_publish();
        return result;
    }
    if (so_path.empty()) {
        p26_reason("lib_path_missing");
        g_p26.starting.store(false);
        p26_publish();
        return p26_classify_failure("lib_path_missing");
    }
    if (guard.probe_frb) p26_install_frb(base, so_path, guard.probe_frb_max);
    // B is a read-only verification now, so a validated global counts as a
    // successful probe even though nothing was hooked (installed stays 0).
    if (guard.probe_post_cobject) p26_install_post_cobject(base, regions);
    if (guard.probe_got) {
        p26_install_got(base, regions);
        p26_install_cleaner(base, so_path);
    }
    if (g_p26.status.installed == 0 && !g_p26.status.b_verified) {
        p26_reason("no_probe_installed");
        g_p26.starting.store(false);
        p26_publish();
        return RetryOutcome::Stop;
    }
    char line[288];
    snprintf(line, sizeof(line),
             "p26_start base=0x%llx a=%d b_verified=%d b_hooked=%d c=%d cleaner=%d warn=%s\n",
             static_cast<unsigned long long>(base), g_p26.status.a_slots,
             g_p26.status.b_verified ? 1 : 0, g_p26.status.b_hooked ? 1 : 0,
             g_p26.status.c_hooked, g_p26.status.cleaner_hooked ? 1 : 0,
             g_p26.status.warn[0] ? g_p26.status.warn : "-");
    p26_append_line(line);
    g_p26.thread = std::thread(p26_thread_main);
    g_p26.starting.store(false);
    p26_publish();
    return RetryOutcome::Done;
}

namespace {
std::atomic<bool> g_p26_retry_running{false};
std::atomic<bool> g_p26_retry_stop{false};

struct P26RetryCtx {
    std::string data_dir;
    GuardState guard;
    StatusStore* status = nullptr;
    const std::atomic<bool>* cancel = nullptr;
};

RetryOutcome p26_retry_attempt(void* p) {
    auto* ctx = static_cast<P26RetryCtx*>(p);
    const uint32_t attempt = g_p26.retry_attempts.fetch_add(1, std::memory_order_relaxed) + 1;
    {
        std::lock_guard<std::mutex> lock(g_p26.mu);
        g_p26.status.retry_attempts = attempt;
    }
    // Publish before the attempt so /status shows the retry is live.
    p26_publish();
    return probe_start_for_process(ctx->data_dir.c_str(), ctx->guard, ctx->status, ctx->cancel);
}

RetryStop p26_retry_should_stop(void* p) {
    auto* ctx = static_cast<P26RetryCtx*>(p);
    if (g_p26_retry_stop.load(std::memory_order_relaxed)) return RetryStop::Shutdown;
    if (ctx->cancel && ctx->cancel->load()) return RetryStop::Cancelled;
    const std::string lock = ctx->data_dir + "/SAFE_LOCK";
    if (access(lock.c_str(), F_OK) == 0) return RetryStop::SafeLock;
    return RetryStop::None;
}

void p26_retry_sleep(void* /*ctx*/, uint32_t ms) {
    std::this_thread::sleep_for(std::chrono::milliseconds(ms));
}

}  // namespace

bool probe_start_retry_for_process(const char* data_dir, const GuardState& guard,
                                   StatusStore* status, const std::atomic<bool>* cancel,
                                   const RetryPlan& plan) {
    if (!data_dir || !*data_dir) return false;
    // Default off: no retry thread is ever created.
    if (!guard.probe_enabled) return false;
    if (guard.safe_lock || guard.crash_flag) return false;
    if (!frb_hook_api().hook) return false;  // the attempt logged no_hook_api already
    bool expected = false;
    if (!g_p26_retry_running.compare_exchange_strong(expected, true)) return false;
    g_p26_retry_stop.store(false, std::memory_order_relaxed);
    g_p26.retry_attempts.store(0, std::memory_order_relaxed);
    auto ctx = std::make_shared<P26RetryCtx>();
    ctx->data_dir = data_dir;
    ctx->guard = guard;
    ctx->status = status;
    ctx->cancel = cancel;
    std::thread([ctx, plan] {
        RetryHooks hooks;
        hooks.attempt = p26_retry_attempt;
        hooks.should_stop = p26_retry_should_stop;
        hooks.sleep_ms = p26_retry_sleep;
        hooks.ctx = ctx.get();
        uint32_t attempts = 0;
        const RetryEnd end = retry_run(plan, hooks, &attempts);
        switch (end) {
            case RetryEnd::Done:
                break;  // the successful attempt already logged p26_start
            case RetryEnd::Exhausted: {
                char line[96];
                snprintf(line, sizeof(line), "p26_retry_off reason=lib_not_loaded attempts=%u\n",
                         attempts);
                p26_append_line(line);
                break;
            }
            case RetryEnd::Stopped: {
                char line[96];
                snprintf(line, sizeof(line), "p26_retry_off reason=stopped attempts=%u\n",
                         attempts);
                p26_append_line(line);
                break;
            }
            case RetryEnd::Aborted:
                break;  // the failing attempt already recorded its reason
        }
        p26_publish();
        g_p26_retry_running.store(false, std::memory_order_relaxed);
    }).detach();
    return true;
}

void probe_stop_for_process() {
    g_p26_retry_stop.store(true, std::memory_order_relaxed);
    g_p26.stop.store(true);
    if (g_p26.thread.joinable()) g_p26.thread.join();
    FrbHookApi api = frb_hook_api();
    for (int slot = 0; slot < kP26SlotCount; ++slot) {
        if (!g_p26.hooked[slot]) continue;
        if (api.unhook && g_p26.backups[slot]) api.unhook(g_p26.backups[slot]);
        g_p26.hooked[slot] = 0;
        g_p26.backups[slot] = nullptr;
    }
    {
        std::lock_guard<std::mutex> lock(g_p26.mu);
        g_p26.status.enabled = false;
        g_p26.status.installed = 0;
        g_p26.status.b_hooked = false;
        g_p26.status.c_hooked = 0;
        g_p26.status.cleaner_hooked = false;
        snprintf(g_p26.status.gate, sizeof(g_p26.status.gate), "off");
        g_p26.starting.store(false);
    }
    p26_publish();
}

P26Status probe_current_status() {
    std::lock_guard<std::mutex> lock(g_p26.mu);
    return g_p26.status;
}

#else  // host build: no hook API, no /proc, no threads.

RetryOutcome probe_start_for_process(const char*, const GuardState&, StatusStore*,
                                     const std::atomic<bool>*) {
    return RetryOutcome::Stop;
}

bool probe_start_retry_for_process(const char*, const GuardState&, StatusStore*,
                                   const std::atomic<bool>*, const RetryPlan&) {
    return false;
}

void probe_stop_for_process() {}

P26Status probe_current_status() {
    P26Status status;
    snprintf(status.reason, sizeof(status.reason), "%s", "host_build");
    return status;
}

#endif

}  // namespace mgs


