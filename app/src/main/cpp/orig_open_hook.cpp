// P3.1 open/openat interposer. See orig_open_hook.h for the contract.
#include "orig_open_hook.h"

#include <cstdarg>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <new>

#if !defined(_WIN32)
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <thread>
#endif

namespace mgs::origopen {

// MinGW has no visibility attributes: the device build gets hidden symbols (the
// stubs are only ever called through the patched GOT slot), the host build does
// not need them and would warn.
#if defined(__GNUC__) && !defined(_WIN32)
#define MGS_P31_HIDDEN __attribute__((visibility("hidden")))
#else
#define MGS_P31_HIDDEN
#endif

// ---------------------------------------------------------------------------
// Gate

const char* gate_name(Gate gate) {
    switch (gate) {
        case Gate::Off: return "off";
        case Gate::DryRun: return "dry_run";
        case Gate::Pull: return "pull";
    }
    return "unknown";
}

Gate origopen_gate(const Config& cfg, bool safe_lock, bool crash_flag) {
    // SAFE_LOCK / CRASH veto everything: an operator stop must also stop a hook
    // that is cheap in the common case.
    if (safe_lock || crash_flag) return Gate::Off;
    if (!cfg.enabled) return Gate::Off;
    if (cfg.dry_run) return Gate::DryRun;
    return Gate::Pull;
}

// ---------------------------------------------------------------------------
// Path policy

namespace {

const PrefixSet& default_prefix_set() {
    static const PrefixSet set = [] {
        PrefixSet s;
        s.items[0] = "/storage/emulated/0/DCIM/";
        s.items[1] = "/storage/emulated/0/Pictures/";
        s.items[2] = "/storage/emulated/0/Movies/";
        s.count = 3;
        return s;
    }();
    return set;
}

}  // namespace

PrefixSet origopen_default_prefixes() { return default_prefix_set(); }

bool origopen_path_is_safe(const char* path, size_t len) {
    if (!path || len == 0 || len >= kMaxPathLen) return false;
    if (path[0] != '/') return false;
    if (memchr(path, '\0', len) != nullptr) return false;  // embedded NUL: refuse
    for (size_t i = 0; i < len; ++i) {
        const char c = path[i];
        if (c == '/') {
            if (i + 1 < len && path[i + 1] == '/') return false;          // "//"
            if (i + 2 < len && path[i + 1] == '.' && path[i + 2] == '/') return false;  // "/./"
            if (i + 2 < len && path[i + 1] == '.' && path[i + 2] == '.') {
                // "/.." must be the last component ("/../" or a bare "/..").
                if (i + 3 >= len) return false;
                if (path[i + 3] == '/') return false;
            }
        }
    }
    // Trailing "/." or "/.." (no trailing slash).
    if (len >= 2 && path[len - 1] == '.' &&
        (path[len - 2] == '/' || (len >= 3 && path[len - 2] == '.' && path[len - 3] == '/'))) {
        return false;
    }
    return true;
}

bool origopen_path_prefix_match(const char* path, size_t len, const PrefixSet& set) {
    if (!path || len == 0) return false;
    const size_t max = set.count > kMaxPrefixes ? kMaxPrefixes : set.count;
    for (size_t i = 0; i < max; ++i) {
        const char* prefix = set.items[i];
        if (!prefix || prefix[0] == '\0') continue;
        const size_t n = strlen(prefix);
        if (n == 0 || n > len) continue;
        if (prefix[n - 1] != '/') continue;  // a prefix must end at a component boundary
        if (memcmp(path, prefix, n) == 0) return true;
    }
    return false;
}

bool origopen_path_whitelisted(const char* path, size_t len) {
    return origopen_path_is_safe(path, len) &&
           origopen_path_prefix_match(path, len, default_prefix_set());
}

uint64_t origopen_hash_path(const char* path, size_t len) noexcept {
    uint64_t h = 14695981039346656037ull;  // FNV-1a 64 offset basis
    for (size_t i = 0; i < len; ++i) {
        h ^= static_cast<uint64_t>(static_cast<unsigned char>(path[i]));
        h *= 1099511628211ull;
    }
    // 0 is the empty-slot marker; fold it away so a real path can never look
    // like a hole in the table.
    return h == 0 ? 1 : h;
}

// ---------------------------------------------------------------------------
// Snapshot

const char* snapshot_state_name(SnapshotState state) {
    switch (state) {
        case SnapshotState::Empty: return "empty";
        case SnapshotState::Slimmed: return "slimmed";
        case SnapshotState::Restored: return "restored";
        case SnapshotState::Failed: return "failed";
    }
    return "unknown";
}

Snapshot::Snapshot() = default;

Snapshot::~Snapshot() { reset(); }

void Snapshot::reset() {
    // build() allocates slots_ + arena_ as a single calloc block (arena_ is an
    // interior pointer), so exactly one free.
    free(slots_);
    slots_ = nullptr;
    arena_ = nullptr;
    cap_ = 0;
    count_ = 0;
    bytes_ = 0;
    mismatches_.store(0, std::memory_order_relaxed);
}

namespace {

size_t next_pow2(size_t v) {
    size_t p = 16;
    while (p < v && p < (size_t{1} << 20)) p <<= 1;
    return p;
}

SnapshotState map_slim_state(mgs::slim::SlimState state) {
    switch (state) {
        case mgs::slim::SlimState::Slimmed: return SnapshotState::Slimmed;
        case mgs::slim::SlimState::Restored: return SnapshotState::Restored;
        case mgs::slim::SlimState::Failed: return SnapshotState::Failed;
    }
    return SnapshotState::Failed;
}

}  // namespace

bool Snapshot::build(const SnapshotEntry* entries, size_t count, char* err, size_t errlen) {
    auto fail = [&](const char* why) {
        if (err && errlen) snprintf(err, errlen, "%s", why);
        return false;
    };
    reset();
    if (entries == nullptr || count == 0) {
        if (err && errlen) err[0] = '\0';
        return true;  // an empty ledger is a valid, always-pass-through snapshot
    }
    if (count > kMaxSnapshotEntries) return fail("too_many_entries");

    size_t usable = 0;
    size_t arena_bytes = 0;
    for (size_t i = 0; i < count; ++i) {
        const char* p = entries[i].path;
        if (!p) continue;
        const size_t n = strnlen(p, kMaxPathLen);
        if (n == 0 || n >= kMaxPathLen) continue;
        if (!origopen_path_is_safe(p, n)) continue;  // never honourable -> never stored
        usable++;
        arena_bytes += n + 1;
    }
    if (usable == 0) {
        if (err && errlen) err[0] = '\0';
        return true;
    }
    const size_t cap = next_pow2(usable * 2);  // <= 50% load factor
    const size_t table_bytes = cap * sizeof(Slot);
    unsigned char* block = static_cast<unsigned char*>(calloc(1, table_bytes + arena_bytes));
    if (!block) return fail("out_of_memory");
    slots_ = reinterpret_cast<Slot*>(block);
    arena_ = reinterpret_cast<char*>(block + table_bytes);
    cap_ = cap;
    bytes_ = table_bytes + arena_bytes;

    size_t arena_used = 0;
    for (size_t i = 0; i < count; ++i) {
        const char* p = entries[i].path;
        if (!p) continue;
        const size_t n = strnlen(p, kMaxPathLen);
        if (n == 0 || n >= kMaxPathLen) continue;
        if (!origopen_path_is_safe(p, n)) continue;
        const uint64_t h = origopen_hash_path(p, n);
        size_t idx = static_cast<size_t>(h) & (cap_ - 1);
        bool replaced = false;
        while (true) {
            Slot& s = slots_[idx];
            if (s.hash == 0 && s.len == 0) break;  // free
            if (s.hash == h && s.len == n && memcmp(arena_ + s.path_off, p, n) == 0) {
                // Duplicate path: the last line wins, exactly like the ledger.
                s.state = static_cast<uint8_t>(entries[i].state);
                replaced = true;
                break;
            }
            idx = (idx + 1) & (cap_ - 1);
        }
        if (replaced) continue;
        Slot& s = slots_[idx];
        s.hash = h;
        s.len = static_cast<uint32_t>(n);
        s.path_off = static_cast<uint32_t>(arena_used);
        s.state = static_cast<uint8_t>(entries[i].state);
        memcpy(arena_ + arena_used, p, n);
        arena_[arena_used + n] = '\0';
        arena_used += n + 1;
        ++count_;
    }
    if (err && errlen) err[0] = '\0';
    return true;
}

bool Snapshot::build_from_ledger(const mgs::slim::LedgerIndex& index, char* err, size_t errlen) {
    reset();
    const std::vector<mgs::slim::LedgerEntry>& all = index.entries();
    if (all.empty()) {
        if (err && errlen) err[0] = '\0';
        return true;
    }
    if (all.size() > kMaxSnapshotEntries) {
        if (err && errlen) snprintf(err, errlen, "too_many_entries");
        return false;
    }
    std::vector<SnapshotEntry> view;
    view.reserve(all.size());
    for (const mgs::slim::LedgerEntry& e : all) {
        // The index already holds the effective (last) line per path; nothing
        // here writes back to the ledger or to localFlag.
        view.push_back(SnapshotEntry{e.orig_path.c_str(), map_slim_state(e.state)});
    }
    return build(view.data(), view.size(), err, errlen);
}

SnapshotState origopen_snapshot_probe(const Snapshot* snap, const char* path, size_t len) noexcept {
    if (!snap) return SnapshotState::Empty;
    return snap->probe(path, len);
}

// ---------------------------------------------------------------------------
// Hit log

HitLog::HitLog() = default;

void HitLog::configure(int max_records, int rate_ms) {
    if (max_records < 1) max_records = 1;
    if (max_records > static_cast<int>(kMaxHitRecords)) max_records = kMaxHitRecords;
    if (rate_ms < 0) rate_ms = 0;
    max_records_ = max_records;
    rate_ms_ = rate_ms;
}

bool HitLog::record(const HitRecord& record, int64_t now_ms) {
    if (rate_ms_ > 0 && last_ms_ != 0 && now_ms - last_ms_ < rate_ms_) {
        ++dropped_;
        return false;
    }
    if (count_ >= max_records_) {
        ++dropped_;
        return false;
    }
    last_ms_ = now_ms;
    records_[count_] = record;
    records_[count_].ts = now_ms;
    ++count_;
    return true;
}

void HitLog::reset() {
    count_ = 0;
    dropped_ = 0;
    last_ms_ = 0;
    for (size_t i = 0; i < kMaxHitRecords; ++i) records_[i] = HitRecord{};
}

size_t HitLog::format(const HitRecord& record, char* out, size_t cap) const {
    if (!out || cap == 0) return 0;
    const int n = snprintf(out, cap,
                           "p31_hit sym=%s hash=%016llx len=%u caller_off=0x%llx caller=0x%llx "
                           "ts=%lld",
                           record.symbol ? record.symbol : "open",
                           static_cast<unsigned long long>(record.hash),
                           static_cast<unsigned>(record.len),
                           static_cast<unsigned long long>(record.caller_off),
                           static_cast<unsigned long long>(record.caller),
                           static_cast<long long>(record.ts));
    if (n < 0) {
        out[0] = '\0';
        return 0;
    }
    return static_cast<size_t>(n) < cap ? static_cast<size_t>(n) : cap - 1;
}

// ---------------------------------------------------------------------------
// Pull queue

PullQueue::PullQueue() = default;

bool PullQueue::init(int capacity) {
    if (capacity < 1) capacity = 1;
    if (capacity > kMaxPullQueue) capacity = kMaxPullQueue;
    ring_.assign(static_cast<size_t>(capacity), QueueEntry{});
    cap_ = static_cast<uint32_t>(capacity);
    head_ = 0;
    tail_ = 0;
    pushed_.store(0, std::memory_order_relaxed);
    popped_.store(0, std::memory_order_relaxed);
    dropped_.store(0, std::memory_order_relaxed);
    deduped_.store(0, std::memory_order_relaxed);
    return true;
}

void PullQueue::reset() {
    head_ = 0;
    tail_ = 0;
    ring_.clear();
    cap_ = 0;
}

bool PullQueue::empty() const { return cap_ == 0 || head_ == tail_; }

size_t PullQueue::size() const {
    return head_ >= tail_ ? static_cast<size_t>(head_ - tail_) : 0;
}

bool PullQueue::push(const char* path, size_t len, uint64_t hash) {
    if (!path || cap_ == 0 || len >= kMaxQueuedPath) return false;
    // The open path can run on several gallery threads, so the producer side is
    // serialised with a spin lock. Only a SLIMMED hit ever gets here.
    while (lock_.test_and_set(std::memory_order_acquire)) {
    }
    struct Unlock {
        std::atomic_flag* f;
        ~Unlock() { f->clear(std::memory_order_release); }
    } unlock{&lock_};

    if (head_ - tail_ >= cap_) {
        dropped_.fetch_add(1, std::memory_order_relaxed);
        return false;
    }
    // Same file already in flight: one pull is enough, and dedupe keeps a burst
    // of opens (list thumbnail + detail view) from filling the queue.
    for (uint32_t i = tail_; i != head_; ++i) {
        const QueueEntry& e = ring_[i % cap_];
        if (e.hash == hash && e.len == len && memcmp(e.path, path, len) == 0) {
            deduped_.fetch_add(1, std::memory_order_relaxed);
            return false;
        }
    }
    QueueEntry& e = ring_[head_ % cap_];
    e.hash = hash;
    e.len = static_cast<uint32_t>(len);
    memcpy(e.path, path, len);
    e.path[len] = '\0';
    ++head_;
    pushed_.fetch_add(1, std::memory_order_relaxed);
    return true;
}

bool PullQueue::pop(QueueEntry* out) {
    if (!out || cap_ == 0) return false;
    while (lock_.test_and_set(std::memory_order_acquire)) {
    }
    struct Unlock {
        std::atomic_flag* f;
        ~Unlock() { f->clear(std::memory_order_release); }
    } unlock{&lock_};
    if (head_ == tail_) return false;
    *out = ring_[tail_ % cap_];
    ++tail_;
    popped_.fetch_add(1, std::memory_order_relaxed);
    return true;
}

// ---------------------------------------------------------------------------
// Runtime

const char* action_name(Action action) {
    switch (action) {
        case Action::PassThrough: return "pass";
        case Action::Vetoed: return "vetoed";
        case Action::NotWhitelisted: return "not_whitelisted";
        case Action::Unregistered: return "unregistered";
        case Action::NotSlimmed: return "not_slimmed";
        case Action::DryRunHit: return "dry_hit";
        case Action::Enqueued: return "enqueued";
        case Action::PulledSync: return "pulled";
        case Action::PullFailed: return "pull_failed";
        case Action::QueueFull: return "queue_full";
    }
    return "unknown";
}

std::string Counters::format() const {
    char buf[384];
    snprintf(buf, sizeof(buf),
             "p31 calls=%llu whitelisted=%llu hits=%llu slimmed=%llu dry_hits=%llu enqueued=%llu "
             "pulled=%llu pull_failed=%llu queue_full=%llu unregistered=%llu pass=%llu vetoed=%llu",
             static_cast<unsigned long long>(calls.load(std::memory_order_relaxed)),
             static_cast<unsigned long long>(whitelisted.load(std::memory_order_relaxed)),
             static_cast<unsigned long long>(hits.load(std::memory_order_relaxed)),
             static_cast<unsigned long long>(slimmed.load(std::memory_order_relaxed)),
             static_cast<unsigned long long>(dry_hits.load(std::memory_order_relaxed)),
             static_cast<unsigned long long>(enqueued.load(std::memory_order_relaxed)),
             static_cast<unsigned long long>(pulled_sync.load(std::memory_order_relaxed)),
             static_cast<unsigned long long>(pull_failed.load(std::memory_order_relaxed)),
             static_cast<unsigned long long>(queue_full.load(std::memory_order_relaxed)),
             static_cast<unsigned long long>(unregistered.load(std::memory_order_relaxed)),
             static_cast<unsigned long long>(pass_through.load(std::memory_order_relaxed)),
             static_cast<unsigned long long>(vetoed.load(std::memory_order_relaxed)));
    return std::string(buf);
}

void Counters::reset() {
    calls.store(0);
    whitelisted.store(0);
    hits.store(0);
    slimmed.store(0);
    dry_hits.store(0);
    enqueued.store(0);
    pulled_sync.store(0);
    pull_failed.store(0);
    queue_full.store(0);
    pass_through.store(0);
    vetoed.store(0);
    unregistered.store(0);
}

namespace {

Runtime*& runtime_slot() {
    static Runtime* rt = nullptr;
    return rt;
}

Counters& default_counters() {
    static Counters counters;
    return counters;
}

// Bounded length for the open path. A path that does not fit is not ours.
size_t bounded_len(const char* path) noexcept {
    if (!path) return 0;
    const size_t n = strnlen(path, kMaxPathLen);
    return n;
}

Action dispatch_common(Runtime* rt, const char* path, size_t len, uintptr_t caller,
                       const char* symbol) noexcept {
    if (rt == nullptr) return Action::Vetoed;
    Counters* c = rt->counters;
    if (c) c->calls.fetch_add(1, std::memory_order_relaxed);
    if (rt->gate == Gate::Off) {
        if (c) c->vetoed.fetch_add(1, std::memory_order_relaxed);
        return Action::Vetoed;
    }
    if (path == nullptr || len == 0 || len >= kMaxPathLen) {
        if (c) c->pass_through.fetch_add(1, std::memory_order_relaxed);
        return Action::PassThrough;
    }
    if (!origopen_path_is_safe(path, len) ||
        !origopen_path_prefix_match(path, len, default_prefix_set())) {
        if (c) c->pass_through.fetch_add(1, std::memory_order_relaxed);
        return Action::NotWhitelisted;
    }
    if (c) c->whitelisted.fetch_add(1, std::memory_order_relaxed);

    const SnapshotState state = origopen_snapshot_probe(rt->snapshot, path, len);
    if (state == SnapshotState::Empty) {
        // 100% pass-through: an unregistered path is not ours to touch.
        if (c) c->unregistered.fetch_add(1, std::memory_order_relaxed);
        return Action::Unregistered;
    }
    if (state != SnapshotState::Slimmed) {
        // RESTORED: the full original is already on disk. FAILED: nothing was
        // replaced, so the local file is the original too. Neither needs us.
        if (c) c->pass_through.fetch_add(1, std::memory_order_relaxed);
        return Action::NotSlimmed;
    }
    if (c) c->slimmed.fetch_add(1, std::memory_order_relaxed);
    if (c) c->hits.fetch_add(1, std::memory_order_relaxed);

    const uint64_t hash = origopen_hash_path(path, len);
    const int64_t now = rt->now_ms ? rt->now_ms() : origopen_now_ms();

    if (rt->cfg.dry_run) {
        // Read-only evidence: hash + caller, no behaviour change at all.
        if (rt->hits) {
            HitRecord rec;
            rec.hash = hash;
            rec.caller = caller;
            rec.caller_off = (rt->module_base != 0 && caller > rt->module_base)
                                     ? static_cast<uint64_t>(caller - rt->module_base)
                                     : 0;
            rec.len = static_cast<uint32_t>(len);
            rec.ts = now;
            rec.symbol = symbol;
            rt->hits->record(rec, now);
        }
        if (c) c->dry_hits.fetch_add(1, std::memory_order_relaxed);
        return Action::DryRunHit;
    }

    if (rt->cfg.pull_sync) {
        if (rt->pull && rt->pull(rt->pull_ctx, path, len)) {
            if (c) c->pulled_sync.fetch_add(1, std::memory_order_relaxed);
            return Action::PulledSync;
        }
        if (c) c->pull_failed.fetch_add(1, std::memory_order_relaxed);
        return Action::PullFailed;  // fail-open: the original open still runs
    }

    if (rt->queue == nullptr) {
        if (c) c->pull_failed.fetch_add(1, std::memory_order_relaxed);
        return Action::PullFailed;
    }
    if (!rt->queue->push(path, len, hash)) {
        if (c) c->queue_full.fetch_add(1, std::memory_order_relaxed);
        return Action::QueueFull;  // fail-open
    }
    if (c) c->enqueued.fetch_add(1, std::memory_order_relaxed);
    return Action::Enqueued;
}

}  // namespace

Action origopen_dispatch(Runtime* rt, const char* path, size_t len, uintptr_t caller) noexcept {
    return dispatch_common(rt, path, len, caller, "open");
}

Runtime* origopen_runtime() { return runtime_slot(); }

void origopen_set_runtime(Runtime* rt) {
    runtime_slot() = rt;
    if (rt != nullptr && rt->counters == nullptr) rt->counters = &default_counters();
}

int64_t origopen_now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

// ---------------------------------------------------------------------------
// extern "C" entry points and the naked stubs

extern "C" {

MGS_P31_HIDDEN void* mgs_p31_backup_open = nullptr;
MGS_P31_HIDDEN void* mgs_p31_backup_openat = nullptr;

int origopen_on_open(const char* path, uintptr_t caller) noexcept {
    Runtime* rt = origopen_runtime();
    if (rt == nullptr) return 0;
    dispatch_common(rt, path, bounded_len(path), caller, "open");
    return 0;  // only ever used for its side effects; x0 is restored by the stub
}

int origopen_on_openat(int dirfd, const char* path, uintptr_t caller) noexcept {
    Runtime* rt = origopen_runtime();
    if (rt == nullptr) return 0;
    // A relative path with a real dirfd would need getcwd/readlink of the fd,
    // which is not a hot-path-safe operation. Only AT_FDCWD paths are ours;
    // everything else is passed through untouched.
    static const int kAtFdCwd = -100;
    if (dirfd == kAtFdCwd) {
        dispatch_common(rt, path, bounded_len(path), caller, "openat");
    }
    return 0;
}

}  // extern "C"

#if defined(__aarch64__)

// Both stubs use the device-verified 224-byte frame from event_watcher.cpp
// (x0-x7 at 0..63, x8 at 64, x29 at 72, x30 at 80, x18 at 88, q0-q7 at 96..223).
// The caller's return address is loaded from the frame *after* the frame is
// written, so the bl into the dispatcher cannot be mistaken for it. Every
// register is restored before the tail branch, so the original open sees exactly
// the arguments the gallery passed, and its own ret returns to the gallery.
extern "C" __attribute__((naked, noinline, used)) MGS_P31_HIDDEN void mgs_p31_open_proxy(void) {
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
            "ldr x1, [sp, #80]\n"
            "bl origopen_on_open\n"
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
            "adrp x16, mgs_p31_backup_open\n"
            "add x16, x16, :lo12:mgs_p31_backup_open\n"
            "ldr x16, [x16]\n"
            "cbz x16, 99f\n"
            "br x16\n"
            "99:\n"
            "ret\n");
}

extern "C" __attribute__((naked, noinline, used)) MGS_P31_HIDDEN void mgs_p31_openat_proxy(void) {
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
            "ldr x2, [sp, #80]\n"
            "bl origopen_on_openat\n"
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
            "adrp x16, mgs_p31_backup_openat\n"
            "add x16, x16, :lo12:mgs_p31_backup_openat\n"
            "ldr x16, [x16]\n"
            "cbz x16, 99f\n"
            "br x16\n"
            "99:\n"
            "ret\n");
}

#endif  // __aarch64__

// ---------------------------------------------------------------------------
// Install

InstallReport origopen_install(const InstallOps& ops) {
    InstallReport rep;
    char* out = rep.detail;
    size_t cap = sizeof(rep.detail);
    size_t used = 0;
    auto note = [&](const char* fmt, ...) {
        if (used >= cap) return;
        va_list ap;
        va_start(ap, fmt);
        const int n = vsnprintf(out + used, cap - used, fmt, ap);
        va_end(ap);
        if (n > 0) {
            used += static_cast<size_t>(n);
            if (used > cap) used = cap;
        }
    };

    if (!ops.reader || !ops.table || !ops.proxy || ops.base == 0) {
        rep.failed = 2;
        note("bad_ops");
        return rep;
    }
    got::ElfDynamic dyn;
    got::GotStatus st = got::GotStatus::Ok;
    if (!got::got_parse_dynamic(ops.reader, ops.reader_ctx, ops.base, &dyn, &st)) {
        rep.failed = 2;
        note("dyn=%s", got::got_status_name(st));
        return rep;
    }

    static const char* const kSymbols[2] = {"open", "openat"};
    for (int i = 0; i < 2; ++i) {
        const char* sym = kSymbols[i];
        got::RelaPltSlot slot;
        if (!got::got_find_slot(ops.reader, ops.reader_ctx, dyn, sym, &slot, &st)) {
            ++rep.failed;
            note(" %s=%s", sym, got::got_status_name(st));
            continue;
        }
        ++rep.resolved;
        if (slot.slot_addr == 0) {
            ++rep.failed;
            note(" %s=slot_missing", sym);
            continue;
        }
        if (!slot.readable) {
            ++rep.failed;
            note(" %s=slot_unreadable", sym);
            continue;
        }
        if (ops.is_executable && !ops.is_executable(ops.exec_ctx, slot.current)) {
            // The slot still holds the lazy-binding stub (or something that is
            // not code). Tail-calling it from the proxy would be undefined, so
            // this slot is refused instead of hooked.
            ++rep.failed;
            note(" %s=slot_not_resolved", sym);
            continue;
        }
        void* proxy = ops.proxy(sym);
        if (!proxy) {
            ++rep.failed;
            note(" %s=no_proxy", sym);
            continue;
        }
        uintptr_t original = 0;
        const got::InstallOutcome outcome =
                ops.table->install(sym, reinterpret_cast<void*>(slot.slot_addr), proxy,
                                   ops.dry_run, &original, &st, &slot.current);
        if (outcome == got::InstallOutcome::Installed) {
            ++rep.installed;
            if (strcmp(sym, "open") == 0) {
                rep.open_ok = true;
                mgs_p31_backup_open = reinterpret_cast<void*>(original);
            } else {
                rep.openat_ok = true;
                mgs_p31_backup_openat = reinterpret_cast<void*>(original);
            }
            note(" %s=on@0x%llx", sym, static_cast<unsigned long long>(slot.slot_addr));
        } else if (outcome == got::InstallOutcome::DryRun) {
            ++rep.dry_run;
            if (strcmp(sym, "open") == 0) {
                rep.open_ok = true;
            } else {
                rep.openat_ok = true;
            }
            note(" %s=would@0x%llx", sym, static_cast<unsigned long long>(slot.slot_addr));
        } else {
            ++rep.failed;
            note(" %s=%s", sym, got::got_outcome_name(outcome));
        }
    }
    return rep;
}

std::string origopen_status_line(const Runtime& rt) {
    char buf[320];
    snprintf(buf, sizeof(buf), "p31_open gate=%s enabled=%d dry_run=%d snapshot=%u queue=%u hits=%u",
             gate_name(rt.gate), rt.cfg.enabled ? 1 : 0, rt.cfg.dry_run ? 1 : 0,
             rt.snapshot ? static_cast<unsigned>(rt.snapshot->size()) : 0u,
             rt.queue ? static_cast<unsigned>(rt.queue->size()) : 0u,
             rt.hits ? static_cast<unsigned>(rt.hits->count()) : 0u);
    return std::string(buf);
}

// ---------------------------------------------------------------------------
// Device glue

#if !defined(_WIN32)

bool origopen_open_hit_sink(const char* data_dir, HitFileSink* sink, char* err, size_t errlen) {
    if (!data_dir || !sink) return false;
    char path[512];
    const int n = snprintf(path, sizeof(path), "%s/p31_hits.log", data_dir);
    if (n <= 0 || static_cast<size_t>(n) >= sizeof(path)) {
        if (err && errlen) snprintf(err, errlen, "path_too_long");
        return false;
    }
    const int fd = ::open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0) {
        if (err && errlen) snprintf(err, errlen, "open_failed");
        return false;
    }
    sink->fd = fd;
    sink->bytes = 0;
    return true;
}

void origopen_close_hit_sink(HitFileSink* sink) {
    if (!sink) return;
    if (sink->fd >= 0) ::close(sink->fd);
    sink->fd = -1;
}

void origopen_file_sink(void* ctx, const char* line, size_t len) {
    HitFileSink* sink = static_cast<HitFileSink*>(ctx);
    if (!sink || sink->fd < 0 || !line || len == 0) return;
    if (sink->bytes + len > sink->max_bytes) return;  // capped: evidence, not a log firehose
    // write(2) directly: no allocation, no stdio buffer, safe from any thread.
    const ssize_t n = ::write(sink->fd, line, len);
    if (n > 0) sink->bytes += static_cast<uint64_t>(n);
}

PullWorker::~PullWorker() { stop(); }

bool PullWorker::start(Runtime* rt, int idle_ms) {
    if (rt == nullptr || rt->queue == nullptr) return false;
    if (running_.load(std::memory_order_acquire)) return false;
    rt_ = rt;
    idle_ms_ = idle_ms < 10 ? 10 : idle_ms;
    stop_.store(false, std::memory_order_release);
    running_.store(true, std::memory_order_release);
    thread_ = new (std::nothrow) std::thread(&PullWorker::loop, this);
    if (thread_ == nullptr) {
        running_.store(false, std::memory_order_release);
        return false;
    }
    return true;
}

void PullWorker::stop() {
    if (thread_ == nullptr) {
        running_.store(false, std::memory_order_release);
        return;
    }
    stop_.store(true, std::memory_order_release);
    static_cast<std::thread*>(thread_)->join();
    delete static_cast<std::thread*>(thread_);
    thread_ = nullptr;
    running_.store(false, std::memory_order_release);
}

void PullWorker::loop() {
    while (!stop_.load(std::memory_order_acquire)) {
        QueueEntry entry;
        if (rt_ != nullptr && rt_->queue != nullptr && rt_->queue->pop(&entry)) {
            if (rt_->pull != nullptr) {
                rt_->pull(rt_->pull_ctx, entry.path, entry.len);
            }
            continue;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(idle_ms_));
    }
}

#endif  // !_WIN32

}  // namespace mgs::origopen
