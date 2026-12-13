// P3.1: on-demand original restore by intercepting open(2) / openat(2) through
// the P3.0 GOT slots (open 0x252a318, openat 0x252aaa8 in gallery 5.4.2.26).
//
// What it does
// ------------
// When the gallery opens a media file that P2.8 replaced with an HD preview
// (a SLIMMED entry in slim_ledger.jsonl), the original bytes are only in the
// cloud, so the gallery shows the preview (or fails). If the hook sees such an
// open it asks the engine to pull the original back first, then lets the very
// same open proceed - the gallery code is unchanged and never knows.
//
// Non-negotiable safety rules
// ---------------------------
//  * Default off. p31.enabled=false means nothing is resolved and no slot is
//    patched; <data_dir>/SAFE_LOCK and CRASH veto even an enabled config.
//  * dry_run defaults to true: hits are logged, the behaviour never changes.
//  * Whitelist first: only absolute paths under /storage/emulated/0/DCIM/,
//    .../Pictures/ or .../Movies/ are considered at all, and the path must be
//    free of "..", "." and "//" components.
//  * Unregistered paths are 100% pass-through: the ledger snapshot is a
//    read-only hash table built once at init; a miss means the original open is
//    called with the untouched arguments.
//  * The snapshot is never written: this module does not append to
//    slim_ledger.jsonl, does not touch localFlag and does not change any SLIMMED
//    entry. Pulling the original back is the engine's job (PullFn), and even a
//    failed pull is fail-open: the original open still runs, so the gallery
//    falls back to its own cloud download exactly as without the module.
//  * Hot path: pure C-style code, zero heap allocation, no locks on the common
//    path (whitelist miss / unregistered / not SLIMMED), no logging, no
//    exceptions. The only operation is a bounded strlen + FNV-1a hash + one
//    open-addressing probe with a memcmp on a hash+length hit.
//
// How the interception works
// --------------------------
// open is variadic, so the proxy must not disturb x0..x8 or q0..q7. The naked
// ARM64 stubs save the same 224-byte frame the device-verified P1a/P2.6 proxies
// use (event_watcher.cpp:356-434), call the dispatcher with (path, caller), then
// restore every register and tail-branch to the original libc function saved in
// the GOT slot. Returning is therefore the original function's own ret.
//
// The dispatch entry points are extern "C" and allocation-free so they can be
// called from the assembler stub verbatim.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "got_hook.h"
#include "slim_ledger.h"

namespace mgs::origopen {

// ---------------------------------------------------------------------------
// Limits

constexpr size_t kMaxPathLen = 512;       // longer paths are never intercepted
constexpr size_t kMaxQueuedPath = 256;    // paths longer than this are not queued
constexpr size_t kMaxHitRecords = 64;     // HitLog capacity (fixed, no allocation)
constexpr size_t kMaxPrefixes = 8;
constexpr size_t kMaxSnapshotEntries = mgs::slim::kSlimLedgerMaxEntries;
constexpr int kMaxPullQueue = 64;

// ---------------------------------------------------------------------------
// Gate

enum class Gate { Off = 0, DryRun = 1, Pull = 2 };
const char* gate_name(Gate gate);

struct Config {
    bool enabled = false;     // p31.enabled
    bool dry_run = true;      // p31.dry_run (true until a dry run proved the hits)
    bool pull_sync = false;   // p31.pull_sync: false = queue + worker (default)
    int rate_ms = 250;        // p31.rate_ms (50..5000)
    int max_hits = kMaxHitRecords;  // p31.max_hits (1..kMaxHitRecords)
    int queue_capacity = 32;  // p31.queue (1..kMaxPullQueue)
};

// Off when disabled or when a sentinel is present; DryRun while cfg.dry_run;
// Pull otherwise. SAFE_LOCK/CRASH win over everything (一票否决).
Gate origopen_gate(const Config& cfg, bool safe_lock, bool crash_flag);

// ---------------------------------------------------------------------------
// Path policy (all pure, no allocation)

struct PrefixSet {
    const char* items[kMaxPrefixes] = {};
    size_t count = 0;
};

// /storage/emulated/0/{DCIM,Pictures,Movies}/ - the three media roots the plan
// names. /sdcard/... aliases are deliberately NOT included: they are rare in
// the gallery's own code paths, and a miss is a safe pass-through.
PrefixSet origopen_default_prefixes();

// Absolute, shorter than kMaxPathLen, no "//", no "/./", no "/../" component.
bool origopen_path_is_safe(const char* path, size_t len);

// Prefix match against the whitelist. Every prefix must end with '/', so
// ".../DCIMfoo" can never match ".../DCIM/".
bool origopen_path_prefix_match(const char* path, size_t len, const PrefixSet& set);
bool origopen_path_whitelisted(const char* path, size_t len);

// FNV-1a 64 over the path bytes: the snapshot key.
uint64_t origopen_hash_path(const char* path, size_t len) noexcept;

// ---------------------------------------------------------------------------
// Read-only ledger snapshot

enum class SnapshotState : uint8_t {
    Empty = 0,  // not registered -> pass through
    Slimmed = 1,
    Restored = 2,
    Failed = 3,
};
const char* snapshot_state_name(SnapshotState state);

struct SnapshotEntry {
    const char* path = nullptr;
    SnapshotState state = SnapshotState::Empty;
};

// Fixed-capacity open-addressing table: one allocation in build(), then
// read-only. probe() never allocates and never locks.
class Snapshot {
  public:
    Snapshot();
    ~Snapshot();
    Snapshot(const Snapshot&) = delete;
    Snapshot& operator=(const Snapshot&) = delete;

    // Duplicate paths keep the last state (the ledger's own rule). Paths that
    // are not safe absolute media paths are skipped: the hot path would never
    // honour them anyway.
    bool build(const SnapshotEntry* entries, size_t count, char* err, size_t errlen);
    // Read-only view of the P2.8 ledger. Nothing is appended; localFlag and
    // every ledger entry stay as they are.
    bool build_from_ledger(const mgs::slim::LedgerIndex& index, char* err, size_t errlen);
    void reset();

    bool empty() const { return count_ == 0; }
    size_t size() const { return count_; }
    size_t capacity() const { return cap_; }
    size_t bytes() const { return bytes_; }
    // Diagnostics only: hash+length matched but the bytes differed.
    uint64_t hash_mismatches() const { return mismatches_.load(std::memory_order_relaxed); }

    // Hot path. Open addressing with linear probing over a power-of-two table;
    // the stored bytes are compared on a hash+length hit, so a 64-bit collision
    // can never turn an unregistered path into a hit. No allocation, no lock,
    // no exception: this is the whole per-open cost on the intercept path.
    SnapshotState probe(const char* path, size_t len) const noexcept {
        if (cap_ == 0 || slots_ == nullptr || arena_ == nullptr || path == nullptr || len == 0 ||
            len >= kMaxPathLen) {
            return SnapshotState::Empty;
        }
        const uint64_t h = origopen_hash_path(path, len);
        size_t i = static_cast<size_t>(h) & (cap_ - 1);
        for (size_t probes = 0; probes < cap_; ++probes) {
            const Slot& s = slots_[i];
            if (s.hash == 0 && s.len == 0) return SnapshotState::Empty;
            if (s.hash == h && s.len == len) {
                if (memcmp(arena_ + s.path_off, path, len) == 0) {
                    return static_cast<SnapshotState>(s.state);
                }
                mismatches_.fetch_add(1, std::memory_order_relaxed);
            }
            i = (i + 1) & (cap_ - 1);
        }
        return SnapshotState::Empty;
    }

  private:
    struct Slot {
        uint64_t hash;
        uint32_t len;
        uint32_t path_off;
        uint8_t state;
        uint8_t pad[3];
    };
        Slot* slots_ = nullptr;
    char* arena_ = nullptr;
    size_t cap_ = 0;    // power of two, 0 when not built
    size_t count_ = 0;
    size_t bytes_ = 0;
    mutable std::atomic<uint64_t> mismatches_{0};
};

// The hot path itself, C-style so the proxy can call it directly.
SnapshotState origopen_snapshot_probe(const Snapshot* snap, const char* path, size_t len) noexcept;

// ---------------------------------------------------------------------------
// Rate-limited hit log (dry_run evidence)

struct HitRecord {
    uint64_t hash = 0;
    uintptr_t caller = 0;
    uint64_t caller_off = 0;
    uint32_t len = 0;
    int64_t ts = 0;
    const char* symbol = "open";
};

class HitLog {
  public:
    HitLog();
    void configure(int max_records, int rate_ms);
    // Rate-limited append. Returns false when the line was dropped (interval or
    // capacity). Never allocates.
    bool record(const HitRecord& record, int64_t now_ms);
    int count() const { return count_; }
    uint64_t dropped() const { return dropped_; }
    const HitRecord& at(int index) const { return records_[index]; }
    void reset();

    // "p31_hit sym=open hash=0123456789abcdef len=57 caller_off=0x1a3f20
    //  caller=0x7a3fbe1f20 ts=1234" - the caller is an offset into
    //  libapp_gallery.so plus the raw address, never a file path.
    size_t format(const HitRecord& record, char* out, size_t cap) const;

  private:
    HitRecord records_[kMaxHitRecords] = {};
    int max_records_ = kMaxHitRecords;
    int rate_ms_ = 250;
    int count_ = 0;
    uint64_t dropped_ = 0;
    int64_t last_ms_ = 0;
};

// ---------------------------------------------------------------------------
// Async pull queue (bounded, preallocated; push copies the path in place)

struct QueueEntry {
    uint64_t hash = 0;
    uint32_t len = 0;
    char path[kMaxQueuedPath] = {};
};

using PullFn = bool (*)(void* ctx, const char* path, size_t len);

class PullQueue {
  public:
    PullQueue();
    bool init(int capacity);   // one allocation; capacity clamped to 1..kMaxPullQueue
    void reset();
    bool empty() const;
    size_t size() const;
    size_t capacity() const { return cap_; }

    // Hot-ish path (only reached on a SLIMMED hit). Copies the path; returns
    // false when the queue is full, when the same hash is already in flight, or
    // when the path does not fit in QueueEntry. Never allocates.
    bool push(const char* path, size_t len, uint64_t hash);
    bool pop(QueueEntry* out);

    uint64_t pushed() const { return pushed_.load(std::memory_order_relaxed); }
    uint64_t popped() const { return popped_.load(std::memory_order_relaxed); }
    uint64_t dropped() const { return dropped_.load(std::memory_order_relaxed); }
    uint64_t deduped() const { return deduped_.load(std::memory_order_relaxed); }

  private:
    std::vector<QueueEntry> ring_;
    uint32_t cap_ = 0;
    uint32_t head_ = 0;   // guarded by lock_
    uint32_t tail_ = 0;
    std::atomic_flag lock_ = ATOMIC_FLAG_INIT;
    std::atomic<uint64_t> pushed_{0};
    std::atomic<uint64_t> popped_{0};
    std::atomic<uint64_t> dropped_{0};
    std::atomic<uint64_t> deduped_{0};
};

// ---------------------------------------------------------------------------
// Runtime state and the hot-path decision

struct Counters {
    std::atomic<uint64_t> calls{0};
    std::atomic<uint64_t> whitelisted{0};
    std::atomic<uint64_t> hits{0};
    std::atomic<uint64_t> slimmed{0};
    std::atomic<uint64_t> dry_hits{0};
    std::atomic<uint64_t> enqueued{0};
    std::atomic<uint64_t> pulled_sync{0};
    std::atomic<uint64_t> pull_failed{0};
    std::atomic<uint64_t> queue_full{0};
    std::atomic<uint64_t> pass_through{0};
    std::atomic<uint64_t> vetoed{0};
    std::atomic<uint64_t> unregistered{0};
    // "p31 calls=... whitelisted=... hits=... slimmed=... dry_hits=..."
    std::string format() const;
    void reset();
};

enum class Action : uint8_t {
    PassThrough = 0,   // original open runs untouched
    Vetoed = 1,        // gate off / sentinel / runtime not installed
    NotWhitelisted = 2,
    Unregistered = 3,  // whitelisted but not in the snapshot (fail-open)
    NotSlimmed = 4,    // registered as RESTORED/FAILED -> the local file is intact
    DryRunHit = 5,     // SLIMMED hit, dry_run: logged, behaviour unchanged
    Enqueued = 6,      // SLIMMED hit, async pull queued
    PulledSync = 7,    // SLIMMED hit, sync pull succeeded -> the open reads the original
    PullFailed = 8,    // pull attempted and failed -> fail-open pass-through
    QueueFull = 9,     // async queue full/duplicate -> fail-open pass-through
};
const char* action_name(Action action);

struct Runtime {
    Config cfg{};
    Gate gate = Gate::Off;
    const Snapshot* snapshot = nullptr;
    PullQueue* queue = nullptr;
    HitLog* hits = nullptr;
    Counters* counters = nullptr;
    PullFn pull = nullptr;
    void* pull_ctx = nullptr;
    uintptr_t module_base = 0;         // libapp_gallery.so load base (caller_off)
    int64_t (*now_ms)() = nullptr;     // injectable clock (host tests)
};

// The single hot-path decision. Never allocates, never throws, never logs by
// itself (HitLog only stores the record; formatting/writing happens elsewhere).
Action origopen_dispatch(Runtime* rt, const char* path, size_t len, uintptr_t caller) noexcept;

// Process-wide runtime used by the assembler stubs. Set before installing.
Runtime* origopen_runtime();
void origopen_set_runtime(Runtime* rt);
int64_t origopen_now_ms();

// Entry points called from the naked stubs (extern "C" so the asm names bind).
extern "C" int origopen_on_open(const char* path, uintptr_t caller) noexcept;
extern "C" int origopen_on_openat(int dirfd, const char* path, uintptr_t caller) noexcept;

#if defined(__aarch64__)
// Naked ARM64 stubs: save x0..x8/q0..q7/x18/x29/x30, call the dispatcher, restore,
// then tail-branch to the original libc open/openat stored in the GOT backup.
extern "C" void mgs_p31_open_proxy(void);
extern "C" void mgs_p31_openat_proxy(void);
#endif

// ---------------------------------------------------------------------------
// Install (injectable, so the host tests need no device)

struct InstallOps {
    MapsByteReader reader = nullptr;
    void* reader_ctx = nullptr;
    uintptr_t base = 0;
    // Returns the stub for "open" / "openat" (the device passes the naked
    // proxies; the host test passes a dummy).
    void* (*proxy)(const char* symbol) = nullptr;
    got::GotTable* table = nullptr;
    bool dry_run = false;
    // True when the slot currently holds a pointer into an executable mapping.
    // A slot that still points at the lazy-binding stub (or garbage) must never
    // be tail-called, so install refuses it.
    bool (*is_executable)(void* ctx, uintptr_t addr) = nullptr;
    void* exec_ctx = nullptr;
};

struct InstallReport {
    int resolved = 0;
    int installed = 0;
    int dry_run = 0;
    int failed = 0;
    bool open_ok = false;
    bool openat_ok = false;
    char detail[256] = {};
};

// Resolves both slots through P3.0 and installs the proxies (or records the
// dry-run plan). A missing/openat-only result is reported, never fatal.
InstallReport origopen_install(const InstallOps& ops);

// "p31_open gate=dry_run enabled=1 dry_run=1 snapshot=12 queue=0 hits=0"
std::string origopen_status_line(const Runtime& rt);

// ---------------------------------------------------------------------------
// Device glue

#if !defined(_WIN32)
// Appends hit lines to <data_dir>/p31_hits.log (O_APPEND, 0600, capped). The
// engine calls this from its log thread, never from the open path.
struct HitFileSink {
    int fd = -1;
    uint64_t bytes = 0;
    uint64_t max_bytes = 1u << 20;
};
bool origopen_open_hit_sink(const char* data_dir, HitFileSink* sink, char* err, size_t errlen);
void origopen_close_hit_sink(HitFileSink* sink);
void origopen_file_sink(void* ctx, const char* line, size_t len);

// Drains the PullQueue off the gallery UI thread and calls runtime->pull.
class PullWorker {
  public:
    PullWorker() = default;
    ~PullWorker();
    PullWorker(const PullWorker&) = delete;
    PullWorker& operator=(const PullWorker&) = delete;
    bool start(Runtime* rt, int idle_ms = 100);
    void stop();
    bool running() const { return running_.load(std::memory_order_acquire); }

  private:
    void loop();
    Runtime* rt_ = nullptr;
    int idle_ms_ = 100;
    std::atomic<bool> stop_{false};
    std::atomic<bool> running_{false};
    void* thread_ = nullptr;  // std::thread* (kept out of the header)
};
#endif

}  // namespace mgs::origopen
