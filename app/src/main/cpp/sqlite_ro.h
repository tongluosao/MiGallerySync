// Read-only, short-lived SQLite queries against the gallery databases.
//
// The gallery process already has libsqlite mapped (the system libsqlite.so,
// per P0.0 S1 = 3.50.6), so the engine resolves it with dlopen and runs one
// SELECT per query on a connection opened with SQLITE_OPEN_READONLY and closed
// immediately - no long snapshot, no transaction, no ATTACH, no PRAGMA write.
// Nothing in this module can modify a gallery database.
//
// The host build has no dlopen: sqlite_ro_query() reports unsupported and the
// host tests exercise the query builders and row parsers instead (see
// trash_watcher and the p1ac host test).
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace mgs {

struct SqliteCell {
    std::string text;
    bool null = true;
};

using SqliteRow = std::vector<SqliteCell>;
// Return false to stop iterating (for example a row cap reached by the caller).
using SqliteRowFn = bool (*)(void* ctx, const SqliteRow& row);

struct SqliteResult {
    bool ok = false;
    int rows = 0;
    int rc = 0;
    std::string error;  // short: "open_failed", "prepare_failed", ...
};

// Opens path READONLY, runs one statement, closes. The caller's SQL carries
// the LIMIT so a huge table cannot be pulled in.
SqliteResult sqlite_ro_query(const char* path, const char* sql, SqliteRowFn fn, void* ctx);

// Same, with one text parameter bound to the single '?' placeholder. Used so a
// delete-record path is never concatenated into SQL.
SqliteResult sqlite_ro_query_bound(const char* path, const char* sql, const char* text_param,
                                   SqliteRowFn fn, void* ctx);

// Cell accessors: NULL/empty/non-numeric become 0 / false.
int64_t sqlite_cell_int(const SqliteCell& cell);
bool sqlite_cell_bool(const SqliteCell& cell);

// True for a database file that the gallery itself has open
// (/data/data/com.miui.gallery/databases/... and the /data/user[_de]/0 aliases).
// Such a file must never be opened by this module: the gallery's libmisqlite3
// and our libsqlite.so do not share wal-index locks, and two implementations
// mmapping the same -shm is what produced the H4 BUS_ADRERR crash. Only the
// private copy under <data_dir>/ro_snap/ may be queried.
bool sqlite_ro_path_is_live_db(const char* path);

// False on the host build (no libsqlite); the device reports the library name
// actually loaded, or "" when unavailable.
bool sqlite_ro_available();
const char* sqlite_ro_lib();

}  // namespace mgs
