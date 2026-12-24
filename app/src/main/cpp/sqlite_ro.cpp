#include "sqlite_ro.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>

#if !defined(_WIN32)
#include <dlfcn.h>
#endif

namespace mgs {
namespace {

#if !defined(_WIN32)
// Opaque sqlite handles: the declarations live in the system library.
struct sqlite3;
struct sqlite3_stmt;

constexpr int kSqliteOk = 0;
constexpr int kSqliteRow = 100;
constexpr int kSqliteDone = 101;
constexpr int kSqliteNull = 5;
constexpr int kSqliteOpenReadonly = 0x00000001;

struct SqliteApi {
    void* handle = nullptr;
    int (*open_v2)(const char*, sqlite3**, int, const char*) = nullptr;
    int (*prepare_v2)(sqlite3*, const char*, int, sqlite3_stmt**, const char**) = nullptr;
    int (*bind_text)(sqlite3_stmt*, int, const char*, int, void (*)(void*)) = nullptr;
    int (*step)(sqlite3_stmt*) = nullptr;
    int (*column_count)(sqlite3_stmt*) = nullptr;
    int (*column_type)(sqlite3_stmt*, int) = nullptr;
    const unsigned char* (*column_text)(sqlite3_stmt*, int) = nullptr;
    int (*column_bytes)(sqlite3_stmt*, int) = nullptr;
    long long (*column_int64)(sqlite3_stmt*, int) = nullptr;
    int (*finalize)(sqlite3_stmt*) = nullptr;
    int (*close)(sqlite3*) = nullptr;
    const char* (*errmsg)(sqlite3*) = nullptr;
};

const char* const kLibCandidates[] = {"libsqlite.so", "libsqlite3.so", "libsqlite.so.0"};

SqliteApi g_api;
char g_lib[32] = {};

template <typename T>
void resolve(void* handle, const char* name, T* out) {
    *out = reinterpret_cast<T>(dlsym(handle, name));
}

bool resolve_api() {
    for (const char* name : kLibCandidates) {
        void* handle = dlopen(name, RTLD_NOW | RTLD_LOCAL);
        if (!handle) continue;
        SqliteApi api;
        api.handle = handle;
        resolve(handle, "sqlite3_open_v2", &api.open_v2);
        resolve(handle, "sqlite3_prepare_v2", &api.prepare_v2);
        resolve(handle, "sqlite3_bind_text", &api.bind_text);
        resolve(handle, "sqlite3_step", &api.step);
        resolve(handle, "sqlite3_column_count", &api.column_count);
        resolve(handle, "sqlite3_column_type", &api.column_type);
        resolve(handle, "sqlite3_column_text", &api.column_text);
        resolve(handle, "sqlite3_column_bytes", &api.column_bytes);
        resolve(handle, "sqlite3_column_int64", &api.column_int64);
        resolve(handle, "sqlite3_finalize", &api.finalize);
        resolve(handle, "sqlite3_close", &api.close);
        resolve(handle, "sqlite3_errmsg", &api.errmsg);
        if (!api.open_v2 || !api.prepare_v2 || !api.step || !api.column_count ||
            !api.column_text || !api.column_bytes || !api.finalize || !api.close) {
            dlclose(handle);
            continue;
        }
        g_api = api;
        std::snprintf(g_lib, sizeof(g_lib), "%s", name);
        return true;
    }
    return false;
}

// Both gallery watchers can start together. Publish the complete table once.
bool load_api() {
    static const bool ready = resolve_api();
    return ready;
}
#endif

}  // namespace

namespace {

// Shared implementation; a non-null param is bound to the single '?'.
SqliteResult run_query(const char* path, const char* sql, const char* param, SqliteRowFn fn,
                       void* ctx) {
    SqliteResult result;
    // The live-database refusal is pure path logic and must run before any
    // platform branch: on the host it is the only way to prove that no code
    // path can ever hand the gallery's own WAL database to SQLite.
    if (!path || !*path || !sql || !*sql) {
        result.error = "bad_args";
        return result;
    }
    if (sqlite_ro_path_is_live_db(path)) {
        result.error = "live_db_forbidden";
        return result;
    }
#if !defined(_WIN32)
    if (!load_api()) {
        result.error = "sqlite_unavailable";
        return result;
    }
    sqlite3* db = nullptr;
    int rc = g_api.open_v2(path, &db, kSqliteOpenReadonly, nullptr);
    if (rc != kSqliteOk || !db) {
        result.rc = rc;
        result.error = "open_failed";
        if (db) g_api.close(db);
        return result;
    }
    sqlite3_stmt* stmt = nullptr;
    rc = g_api.prepare_v2(db, sql, -1, &stmt, nullptr);
    if (rc != kSqliteOk || !stmt) {
        result.rc = rc;
        result.error = "prepare_failed";
        if (stmt) g_api.finalize(stmt);
        g_api.close(db);
        return result;
    }
    if (param && g_api.bind_text) {
        rc = g_api.bind_text(stmt, 1, param, -1, nullptr);
        if (rc != kSqliteOk) {
            result.rc = rc;
            result.error = "bind_failed";
            g_api.finalize(stmt);
            g_api.close(db);
            return result;
        }
    }
    const int columns = g_api.column_count(stmt);
    bool stopped = false;
    while ((rc = g_api.step(stmt)) == kSqliteRow) {
        SqliteRow row;
        row.reserve(static_cast<size_t>(columns > 0 ? columns : 0));
        for (int i = 0; i < columns; ++i) {
            SqliteCell cell;
            const bool is_null = g_api.column_type && g_api.column_type(stmt, i) == kSqliteNull;
            if (!is_null) {
                const unsigned char* text = g_api.column_text(stmt, i);
                const int bytes = g_api.column_bytes(stmt, i);
                if (text && bytes > 0) {
                    cell.text.assign(reinterpret_cast<const char*>(text), static_cast<size_t>(bytes));
                    cell.null = false;
                }
            }
            row.push_back(std::move(cell));
        }
        if (fn && !fn(ctx, row)) {
            stopped = true;
            break;
        }
        ++result.rows;
    }
    if (!stopped && rc != kSqliteDone) {
        result.rc = rc;
        result.error = "step_failed";
    }
    g_api.finalize(stmt);
    g_api.close(db);
    result.ok = result.error.empty();
    return result;
#else
    (void)path;
    (void)sql;
    (void)param;
    (void)fn;
    (void)ctx;
    result.error = "unsupported_on_host";
    return result;
#endif
}

}  // namespace

SqliteResult sqlite_ro_query(const char* path, const char* sql, SqliteRowFn fn, void* ctx) {
    return run_query(path, sql, nullptr, fn, ctx);
}

SqliteResult sqlite_ro_query_bound(const char* path, const char* sql, const char* text_param,
                                   SqliteRowFn fn, void* ctx) {
    return run_query(path, sql, text_param, fn, ctx);
}

int64_t sqlite_cell_int(const SqliteCell& cell) {
    if (cell.null || cell.text.empty()) return 0;
    char* end = nullptr;
    const long long value = std::strtoll(cell.text.c_str(), &end, 10);
    if (end == cell.text.c_str()) return 0;
    return static_cast<int64_t>(value);
}

bool sqlite_cell_bool(const SqliteCell& cell) {
    if (cell.null || cell.text.empty()) return false;
    if (cell.text == "0") return false;
    return true;
}

bool sqlite_ro_path_is_live_db(const char* path) {
    if (!path || !*path) return false;
    static const char* const kPrefixes[] = {
            "/data/data/com.miui.gallery/databases/",
            "/data/user/0/com.miui.gallery/databases/",
            "/data/user_de/0/com.miui.gallery/databases/",
    };
    for (const char* prefix : kPrefixes) {
        const size_t n = std::strlen(prefix);
        if (std::strncmp(path, prefix, n) == 0) return true;
    }
    return false;
}

bool sqlite_ro_available() {
#if !defined(_WIN32)
    return load_api();
#else
    return false;
#endif
}

const char* sqlite_ro_lib() {
#if !defined(_WIN32)
    return load_api() ? g_lib : "";
#else
    return "";
#endif
}

}  // namespace mgs
