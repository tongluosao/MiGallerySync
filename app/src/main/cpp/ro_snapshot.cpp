#include "ro_snapshot.h"

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <string>

#if defined(_WIN32)
#include <direct.h>
#include <sys/stat.h>
#else
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>
#endif

namespace mgs {
namespace {

bool starts_with(const std::string& text, const char* prefix) {
    const size_t n = std::strlen(prefix);
    return text.size() >= n && text.compare(0, n, prefix) == 0;
}

std::string basename_of(const std::string& path) {
    const size_t slash = path.find_last_of('/');
    return slash == std::string::npos ? path : path.substr(slash + 1);
}

bool ensure_dir(const std::string& dir) {
    if (dir.empty()) return false;
#if defined(_WIN32)
    const int rc = _mkdir(dir.c_str());
#else
    const int rc = mkdir(dir.c_str(), 0700);
#endif
    if (rc == 0) return true;
    return errno == EEXIST;
}

void chmod_private(const std::string& path) {
#if !defined(_WIN32)
    chmod(path.c_str(), 0600);
#else
    (void)path;
#endif
}

bool file_size(const std::string& path, uint64_t* size, int64_t* mtime, long* nsec) {
    struct stat st {};
    if (stat(path.c_str(), &st) != 0) return false;
    if (!S_ISREG(st.st_mode)) return false;
    if (size) *size = static_cast<uint64_t>(st.st_size);
    if (mtime) *mtime = static_cast<int64_t>(st.st_mtime);
    if (nsec) {
#if defined(_WIN32)
        *nsec = 0;
#else
        *nsec = static_cast<long>(st.st_mtim.tv_nsec);
#endif
    }
    return true;
}

bool copy_file(const std::string& src, const std::string& dst, uint64_t max_bytes,
               uint64_t* copied, std::string* error) {
    if (copied) *copied = 0;
    FILE* in = std::fopen(src.c_str(), "rb");
    if (!in) {
        if (error) *error = "copy_failed";
        return false;
    }
    FILE* out = std::fopen(dst.c_str(), "wb");
    if (!out) {
        std::fclose(in);
        if (error) *error = "copy_failed";
        return false;
    }
    std::string buffer(256 * 1024, '\0');
    uint64_t total = 0;
    bool ok = true;
    for (;;) {
        const size_t got = std::fread(&buffer[0], 1, buffer.size(), in);
        if (got > 0) {
            total += got;
            if (total > max_bytes) {
                ok = false;
                if (error) *error = "too_large";
                break;
            }
            if (std::fwrite(buffer.data(), 1, got, out) != got) {
                ok = false;
                if (error) *error = "copy_failed";
                break;
            }
        }
        if (got < buffer.size()) {
            if (std::ferror(in)) {
                ok = false;
                if (error) *error = "copy_failed";
            }
            break;
        }
    }
    std::fclose(out);
    std::fclose(in);
    if (!ok) {
        std::remove(dst.c_str());
        return false;
    }
    chmod_private(dst);
    if (copied) *copied = total;
    return true;
}

// Copies (or drops) the -wal next to an existing database copy. Used both by a
// full copy and by a wal-only refresh, which is the common case: WAL appends
// change the -wal while the 25 MB main file stays untouched until checkpoint.
bool copy_wal_into(SnapshotState* state, const std::string& source_db,
                   const SnapshotPolicy& policy) {
    const std::string source_wal = source_db + "-wal";
    uint64_t wal_size = 0;
    if (!file_size(source_wal, &wal_size, nullptr, nullptr)) {
        std::remove(state->wal_path.c_str());
        state->has_wal = false;
        state->wal_bytes = 0;
        return true;
    }
    uint64_t copied = 0;
    std::string error;
    if (!copy_file(source_wal, state->wal_path, policy.max_wal_bytes, &copied, &error)) {
        // A -wal we cannot copy is not fatal: the database copy alone is a
        // consistent snapshot as of the last checkpoint.
        std::remove(state->wal_path.c_str());
        state->has_wal = false;
        state->wal_bytes = 0;
        return false;
    }
    state->has_wal = true;
    state->wal_bytes = copied;
    return true;
}

std::string one_signature(const std::string& path) {
    uint64_t size = 0;
    int64_t mtime = 0;
    long nsec = 0;
    if (!file_size(path, &size, &mtime, &nsec)) return "-";
    char buffer[96] = {};
    std::snprintf(buffer, sizeof(buffer), "%llu:%lld.%ld",
                  static_cast<unsigned long long>(size), static_cast<long long>(mtime), nsec);
    return buffer;
}

}  // namespace

std::string snapshot_dir_for(const std::string& data_dir) {
    if (data_dir.empty()) return "ro_snap";
    std::string dir = data_dir;
    while (dir.size() > 1 && dir.back() == '/') dir.pop_back();
    dir += "/ro_snap";
    return dir;
}

std::string snapshot_basename(const std::string& source_db) {
    const std::string base = basename_of(source_db);
    if (base.empty()) return "snapshot.db";
    return base + ".snap";
}

std::string snapshot_path_for(const std::string& dir, const std::string& source_db) {
    if (dir.empty()) return snapshot_basename(source_db);
    return dir + "/" + snapshot_basename(source_db);
}

std::string snapshot_wal_path_for(const std::string& snap_db) { return snap_db + "-wal"; }

bool snapshot_path_forbidden(const std::string& path) {
    // Our own private copies never live under the gallery's databases dir, so
    // a prefix check is enough.
    return sqlite_ro_path_is_live_db(path.c_str());
}

bool snapshot_path_is_private(const std::string& path, const std::string& dir) {
    if (path.empty() || dir.empty()) return false;
    std::string prefix = dir;
    while (prefix.size() > 1 && prefix.back() == '/') prefix.pop_back();
    prefix += "/";
    return starts_with(path, prefix.c_str());
}

std::string snapshot_source_signature(const std::string& source_db) {
    std::string signature = one_signature(source_db);
    signature += "|";
    signature += one_signature(source_db + "-wal");
    return signature;
}

SnapshotState snapshot_copy(const std::string& dir, const std::string& source_db,
                            const SnapshotPolicy& policy, bool copy_wal) {
    SnapshotState state;
    if (dir.empty() || source_db.empty()) {
        state.error = "bad_args";
        return state;
    }
    // Copying the live file is safe (plain read(2) on the file, no mmap of the
    // shared -shm). Querying it is what crashed the gallery, and that is what
    // snapshot_query() and sqlite_ro refuse to do.
    uint64_t db_size = 0;
    if (!file_size(source_db, &db_size, nullptr, nullptr)) {
        state.error = "source_missing";
        return state;
    }
    if (!ensure_dir(dir)) {
        state.error = "no_dir";
        return state;
    }
    state.db_path = snapshot_path_for(dir, source_db);
    state.wal_path = snapshot_wal_path_for(state.db_path);
    // A previous copy's -shm/-journal must never be reused.
    std::remove((state.db_path + "-shm").c_str());
    std::remove((state.db_path + "-journal").c_str());

    std::string error;
    uint64_t copied = 0;
    if (!copy_file(source_db, state.db_path, policy.max_db_bytes, &copied, &error)) {
        state.error = error.empty() ? "copy_failed" : error;
        state.db_bytes = copied;
        return state;
    }
    state.db_bytes = copied;

    if (copy_wal) {
        state.wal_copied = copy_wal_into(&state, source_db, policy);
    } else {
        std::remove(state.wal_path.c_str());
        state.has_wal = false;
        state.wal_bytes = 0;
    }
    state.ok = true;
    state.db_copied = true;
    state.copied = true;
    return state;
}

const SnapshotState& SnapshotCache::refresh(int64_t now_ms, const SnapshotPolicy& policy,
                                            bool force) {
    if (source_db.empty()) {
        state = SnapshotState();
        state.error = "bad_args";
        return state;
    }
    const std::string db_sig = one_signature(source_db);
    const std::string wal_sig = one_signature(source_db + "-wal");
    const bool have_copy =
            state.ok && !state.db_path.empty() && file_size(state.db_path, nullptr, nullptr, nullptr);
    const bool db_unchanged = have_copy && db_sig == db_signature;
    const bool fresh_enough = state.ok && refreshed_ms > 0 && now_ms >= refreshed_ms &&
                              (now_ms - refreshed_ms) < policy.max_age_ms;
    if (!force && fresh_enough && db_unchanged && wal_sig == wal_signature) {
        // Served from the existing copy, nothing rewritten.
        state.copied = false;
        state.db_copied = false;
        state.wal_copied = false;
        return state;
    }
    if (!force && fresh_enough && db_unchanged) {
        // WAL-only refresh: the 25 MB main file did not change (no checkpoint),
        // only its -wal grew, so copy the few MB of new frames and keep the db.
        state.db_copied = false;
        state.wal_copied = copy_wal_into(&state, source_db, policy);
        state.copied = state.wal_copied;
        state.ok = true;
    } else {
        state = snapshot_copy(dir, source_db, policy, true);
        state.wal_copied = state.has_wal;
    }
    refreshed_ms = now_ms;
    db_signature = state.ok ? db_sig : std::string();
    wal_signature = state.ok ? wal_sig : std::string();
    signature = state.ok ? db_sig + "|" + wal_sig : std::string();
    return state;
}

const SnapshotState& SnapshotCache::retry_without_wal(int64_t now_ms, const SnapshotPolicy& policy) {
    state = snapshot_copy(dir, source_db, policy, false);
    refreshed_ms = now_ms;
    db_signature = one_signature(source_db);
    // Force the next regular refresh to pick the -wal up again.
    wal_signature.clear();
    signature.clear();
    return state;
}

void SnapshotCache::remove_files() {
    if (!state.db_path.empty()) {
        std::remove(state.db_path.c_str());
        std::remove((state.db_path + "-wal").c_str());
        std::remove((state.db_path + "-shm").c_str());
        std::remove((state.db_path + "-journal").c_str());
    }
    state = SnapshotState();
    signature.clear();
    db_signature.clear();
    wal_signature.clear();
    refreshed_ms = 0;
}

void SnapshotCache::invalidate() {
    signature.clear();
    db_signature.clear();
    wal_signature.clear();
    refreshed_ms = 0;
}

SnapshotQueryResult snapshot_query(SnapshotCache* cache, const char* sql, const char* param,
                                   SqliteRowFn fn, void* ctx, int64_t now_ms,
                                   const SnapshotPolicy& policy) {
    SnapshotQueryResult out;
    if (!cache || !sql || !*sql) {
        out.error = "bad_args";
        return out;
    }
    const SnapshotState& state = cache->refresh(now_ms, policy);
    if (!state.ok) {
        out.error = "snapshot_unavailable:" + state.error;
        return out;
    }
    if (!snapshot_path_is_private(state.db_path, cache->dir)) {
        out.error = "snapshot_not_private";
        return out;
    }
    SqliteResult result = param ? sqlite_ro_query_bound(state.db_path.c_str(), sql, param, fn, ctx)
                                : sqlite_ro_query(state.db_path.c_str(), sql, fn, ctx);
    if (!result.ok && (result.rc == 11 || result.rc == 26)) {  // SQLITE_CORRUPT / NOTADB
        // The copy itself was torn (the gallery checkpointed while we read it):
        // retry once, either without the -wal or with a fresh full copy.
        const SnapshotState* retried = nullptr;
        if (state.has_wal) {
            retried = &cache->retry_without_wal(now_ms, policy);
            out.retried_without_wal = true;
        } else {
            retried = &cache->refresh(now_ms, policy, /*force=*/true);
            out.retried_full_copy = true;
        }
        if (retried->ok) {
            result = param ? sqlite_ro_query_bound(retried->db_path.c_str(), sql, param, fn, ctx)
                           : sqlite_ro_query(retried->db_path.c_str(), sql, fn, ctx);
        }
    }
    out.ok = result.ok;
    out.rc = result.rc;
    out.rows = result.rows;
    out.error = result.error;
    return out;
}

}  // namespace mgs
