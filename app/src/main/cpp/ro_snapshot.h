// Private snapshot copies of the gallery databases.
//
// Root cause of the H4 SIGBUS (phase2 t3, BUS_ADRERR in both the gallery and
// this module): the gallery uses its own SQLite build (libmisqlite3.so) while
// this module dlopens the system libsqlite.so. Two independent SQLite
// implementations opening the same live WAL database in one process do not
// share the wal-index locks; each mmaps and mutates the same -shm file, so the
// pages one side relies on are torn away under the other. The gallery died
// 2-8s after startup whenever P1a/P1c opened gallery.db / gallery_sub.db.
//
// The fix is physical isolation: never open the live database. Copy the
// database file - plus its -wal when present, never the -shm - into
// <data_dir>/ro_snap/ and query that private copy. The copy has its own -shm
// (created by our own connection inside a directory we own), so the gallery's
// wal-index is never touched.
//
// The copy is tolerant of a WAL that is being appended while we read it: WAL
// frames carry checksums, so a torn tail is simply ignored by SQLite. A copy
// that still fails to open (SQLITE_CORRUPT / SQLITE_NOTADB, e.g. a torn main
// page during checkpoint) is retried once without the -wal, which leaves a
// valid "as of the last checkpoint" snapshot.
#pragma once

#include <cstdint>
#include <string>

#include "sqlite_ro.h"

namespace mgs {

// <data_dir>/ro_snap
std::string snapshot_dir_for(const std::string& data_dir);

// "gallery.db" -> "gallery.db.snap" (a plain basename, never a path).
std::string snapshot_basename(const std::string& source_db);

// <dir>/<basename>.snap and <dir>/<basename>.snap-wal (SQLite expects the
// "-wal" suffix right after the database file name).
std::string snapshot_path_for(const std::string& dir, const std::string& source_db);
std::string snapshot_wal_path_for(const std::string& snap_db);

// True for a database that the gallery itself has open (the live files this
// module must never touch). The device paths are stable; the check is pure so
// the host tests can assert the refusal without sqlite.
bool snapshot_path_forbidden(const std::string& path);

// True when path lives inside dir (the private snapshot directory).
bool snapshot_path_is_private(const std::string& path, const std::string& dir);

struct SnapshotPolicy {
    // A copy larger than this is refused instead of filling the data dir; the
    // gallery DB is ~40 MB on H4, so 128 MB is a safety bound, not a limit in
    // normal operation.
    uint64_t max_db_bytes = 128ull << 20;
    uint64_t max_wal_bytes = 64ull << 20;
    // Even when the source signature is unchanged, refresh at least this often
    // so a coarse mtime cannot pin a stale copy.
    int64_t max_age_ms = 2000;
};

struct SnapshotState {
    bool ok = false;
    std::string db_path;   // private copy to query
    std::string wal_path;  // private copy of the -wal (may not exist)
    bool has_wal = false;
    bool copied = false;     // true when this refresh rewrote the db and/or the wal
    bool db_copied = false;  // true when this refresh rewrote the database copy
    bool wal_copied = false; // true when this refresh rewrote the wal copy
    uint64_t db_bytes = 0;
    uint64_t wal_bytes = 0;
    std::string error;     // source_missing / too_large / copy_failed / no_dir
};

// Copies source_db (+ -wal when present) into dir. Never copies -shm or
// -journal. Returns ok=false with an error string on failure; callers must not
// fall back to the live database.
SnapshotState snapshot_copy(const std::string& dir, const std::string& source_db,
                            const SnapshotPolicy& policy, bool copy_wal = true);

// Signature of the source (size + mtime of db and wal); used to skip a copy
// when nothing changed.
std::string snapshot_source_signature(const std::string& source_db);

// Owns one snapshot of one source database and refreshes it on demand.
struct SnapshotCache {
    std::string dir;
    std::string source_db;
    std::string signature;      // db|wal signature of the copy on disk
    std::string db_signature;   // signature of the main file when it was copied
    std::string wal_signature;  // signature of the wal when it was copied
    int64_t refreshed_ms = 0;
    SnapshotState state;

    // Re-copies when the signature changed, the copy is older than
    // policy.max_age_ms, or force is set. Returns the current state.
    const SnapshotState& refresh(int64_t now_ms, const SnapshotPolicy& policy, bool force = false);

    // Drops the -wal copy and re-copies the database only (torn-WAL retry).
    const SnapshotState& retry_without_wal(int64_t now_ms, const SnapshotPolicy& policy);

    // Removes the copied files (db, wal, and any stray -shm/-journal).
    void remove_files();

    void invalidate();
};

struct SnapshotQueryResult {
    bool ok = false;
    bool retried_without_wal = false;
    bool retried_full_copy = false;  // torn db copy: re-copied and queried again
    int rc = 0;
    int rows = 0;
    std::string error;  // "live_db_forbidden" / "snapshot_unavailable:..." / sqlite error
};

// Refreshes cache and runs one read-only query against the private copy. When
// the copy is unusable (corrupt/notadb) it retries once without the -wal.
// Never touches the live database.
SnapshotQueryResult snapshot_query(SnapshotCache* cache, const char* sql, const char* param,
                                   SqliteRowFn fn, void* ctx, int64_t now_ms,
                                   const SnapshotPolicy& policy);

}  // namespace mgs
