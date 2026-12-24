// P0.5 sidecar metadata snapshot (see meta_snapshot.h).
#include "meta_snapshot.h"

#include <algorithm>
#include <cctype>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <mutex>

#include <fcntl.h>
#include <sys/stat.h>

#ifndef _WIN32
#include <dlfcn.h>
#include <unistd.h>
#else
#include <io.h>
#include <windows.h>
#endif

#include "dav.h"
#include "exif_writer.h"
#include "json_lite.h"

// sqlite3_open_v2 flags / results we need, without a sqlite3.h dependency.
#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif
#ifndef O_BINARY
#define O_BINARY 0
#endif

#ifndef SQLITE_OPEN_READONLY
#define SQLITE_OPEN_READONLY 0x00000001
#endif
#ifndef SQLITE_OK
#define SQLITE_OK 0
#define SQLITE_ROW 100
#define SQLITE_DONE 101
#define SQLITE_INTEGER 1
#define SQLITE_FLOAT 2
#define SQLITE_TEXT 3
#define SQLITE_BLOB 4
#define SQLITE_NULL 5
#endif

namespace mgs {
namespace {

using BindDestructor = void (*)(void*);
// SQLITE_TRANSIENT: sqlite copies the bound bytes, so the std::string can die.
BindDestructor transient_destructor() {
    return reinterpret_cast<BindDestructor>(
        reinterpret_cast<void*>(static_cast<intptr_t>(-1)));
}

constexpr size_t kMaxConfigBytes = 256 * 1024;
constexpr size_t kMaxLedgerBytes = 64u * 1024u * 1024u;
constexpr int kProbeBusyTimeoutMs = 2000;

int64_t now_seconds() { return static_cast<int64_t>(std::time(nullptr)); }

void set_reason(std::string* reason, const std::string& text) {
    if (reason) *reason = text;
}

bool read_all(int fd, std::string* out, size_t max_bytes) {
    out->clear();
    char chunk[64 * 1024];
    for (;;) {
        const ssize_t n = ::read(fd, chunk, sizeof(chunk));
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return true;
        out->append(chunk, static_cast<size_t>(n));
        if (out->size() > max_bytes) return false;
    }
}

bool write_all(int fd, const void* data, size_t len) {
    const char* bytes = static_cast<const char*>(data);
    size_t off = 0;
    while (off < len) {
        const ssize_t n = ::write(fd, bytes + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        off += static_cast<size_t>(n);
    }
    return true;
}

void sync_fd(int fd) {
#ifndef _WIN32
    ::fsync(fd);
#else
    _commit(fd);
#endif
}

std::string lower_ascii(std::string text) {
    for (char& c : text) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return text;
}

std::string trim_ascii(const std::string& text) {
    size_t begin = 0;
    size_t end = text.size();
    while (begin < end && (text[begin] == ' ' || text[begin] == '\t' || text[begin] == '\r' ||
                           text[begin] == '\n')) {
        ++begin;
    }
    while (end > begin && (text[end - 1] == ' ' || text[end - 1] == '\t' || text[end - 1] == '\r' ||
                           text[end - 1] == '\n')) {
        --end;
    }
    return text.substr(begin, end - begin);
}

// One "num/den" (or plain "num") component of a rational angle.
bool parse_angle_component(const std::string& text, double* value) {
    const std::string trimmed = trim_ascii(text);
    if (trimmed.empty()) return false;
    const size_t slash = trimmed.find('/');
    if (slash == std::string::npos) {
        char* end = nullptr;
        const double parsed = std::strtod(trimmed.c_str(), &end);
        if (end == nullptr || *end != '\0') return false;
        *value = parsed;
        return true;
    }
    if (trimmed.find('/', slash + 1) != std::string::npos) return false;
    const std::string numerator = trim_ascii(trimmed.substr(0, slash));
    const std::string denominator = trim_ascii(trimmed.substr(slash + 1));
    if (numerator.empty() || denominator.empty()) return false;
    char* end = nullptr;
    const double num = std::strtod(numerator.c_str(), &end);
    if (end == nullptr || *end != '\0') return false;
    end = nullptr;
    const double den = std::strtod(denominator.c_str(), &end);
    if (end == nullptr || *end != '\0') return false;
    if (den == 0.0) return false;
    *value = num / den;
    return true;
}

bool parse_gps_angle(const std::string& text, double* degrees) {
    if (degrees == nullptr) return false;
    const std::string trimmed = trim_ascii(text);
    if (trimmed.empty()) return false;
    // The standard build stores plain decimal degrees.
    {
        char* end = nullptr;
        const double parsed = std::strtod(trimmed.c_str(), &end);
        if (end != nullptr && *end == '\0') {
            *degrees = parsed;
            return true;
        }
    }
    // MIUI stores "degrees/den, minutes/den, seconds/den" (1..3 components).
    std::vector<std::string> parts;
    size_t start = 0;
    for (;;) {
        const size_t comma = trimmed.find(',', start);
        parts.push_back(trim_ascii(trimmed.substr(
            start, comma == std::string::npos ? std::string::npos : comma - start)));
        if (comma == std::string::npos) break;
        start = comma + 1;
        if (parts.size() >= 3) return false;  // a fourth component is malformed
    }
    if (parts.empty() || parts.size() > 3) return false;
    double values[3] = {0.0, 0.0, 0.0};
    for (size_t i = 0; i < parts.size(); ++i) {
        if (!parse_angle_component(parts[i], &values[i])) return false;
    }
    if (values[1] < 0.0 || values[2] < 0.0) return false;
    if (values[1] >= 60.0 || values[2] >= 60.0) return false;
    const bool negative = values[0] < 0.0;
    double magnitude = negative ? -values[0] : values[0];
    magnitude += values[1] / 60.0 + values[2] / 3600.0;
    *degrees = negative ? -magnitude : magnitude;
    return true;
}

// --- tiny JSON writing helpers (the ledger is a flat object per line) -----

void json_escape_into(const std::string& text, std::string* out) {
    out->push_back('"');
    for (unsigned char c : text) {
        switch (c) {
            case '"': out->append("\\\""); break;
            case '\\': out->append("\\\\"); break;
            case '\n': out->append("\\n"); break;
            case '\r': out->append("\\r"); break;
            case '\t': out->append("\\t"); break;
            default:
                if (c < 0x20) {
                    char buf[8] = {};
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out->append(buf);
                } else {
                    out->push_back(static_cast<char>(c));
                }
        }
    }
    out->push_back('"');
}

void json_key_string(std::string* out, const char* key, const std::string& value, bool first) {
    if (!first) out->push_back(',');
    json_escape_into(key, out);
    out->push_back(':');
    json_escape_into(value, out);
}

void json_key_int(std::string* out, const char* key, int64_t value, bool first) {
    if (!first) out->push_back(',');
    json_escape_into(key, out);
    out->push_back(':');
    out->append(std::to_string(static_cast<long long>(value)));
}

void json_key_double(std::string* out, const char* key, double value, bool first) {
    if (!first) out->push_back(',');
    json_escape_into(key, out);
    out->push_back(':');
    char buf[64] = {};
    std::snprintf(buf, sizeof(buf), "%.6f", value);
    out->append(buf);
}

void json_key_bool(std::string* out, const char* key, bool value, bool first) {
    if (!first) out->push_back(',');
    json_escape_into(key, out);
    out->push_back(':');
    out->append(value ? "true" : "false");
}

// --- run-time sqlite loading ---------------------------------------------

#ifdef _WIN32
void* load_module(const char* name) { return reinterpret_cast<void*>(::LoadLibraryA(name)); }
void* module_symbol(void* module, const char* name) {
    if (module == nullptr) return nullptr;
    return reinterpret_cast<void*>(
        ::GetProcAddress(static_cast<HMODULE>(module), name));
}
void* global_symbol(const char* name) {
    // Symbols already linked into this process (e.g. libsqlite3 statically in
    // the host test binary) come first.
    void* symbol = module_symbol(reinterpret_cast<void*>(::GetModuleHandleA(nullptr)), name);
    if (symbol != nullptr) return symbol;
    return module_symbol(
        reinterpret_cast<void*>(::GetModuleHandleA("sqlite3.dll")), name);
}
void close_module(void* module) {
    if (module != nullptr) ::FreeLibrary(static_cast<HMODULE>(module));
}
#else
void* load_module(const char* name) { return ::dlopen(name, RTLD_NOW | RTLD_LOCAL); }
void* module_symbol(void* module, const char* name) {
    if (module == nullptr) return nullptr;
    return ::dlsym(module, name);
}
void* global_symbol(const char* name) { return ::dlsym(RTLD_DEFAULT, name); }
void close_module(void* module) {
    if (module != nullptr) ::dlclose(module);
}
#endif

std::vector<std::string> sqlite_module_candidates() {
    std::vector<std::string> names;
    const char* env = std::getenv("MGS_SQLITE_DLL");
    if (env != nullptr && env[0] != '\0') names.emplace_back(env);
#ifdef _WIN32
    names.emplace_back("sqlite3.dll");
#else
    // The gallery process already has libmisqlite3.so mapped; dlopen then only
    // bumps its refcount and dlsym resolves the same symbols the app uses.
    names.emplace_back("libmisqlite3.so");
    names.emplace_back("libsqlite.so");
    names.emplace_back("libsqlite3.so");
#endif
    return names;
}

bool bind_accepted(MetaSqliteApi* api, void* module) {
    struct Symbol {
        const char* name;
        void** slot;
    };
    Symbol symbols[] = {
        {"sqlite3_open_v2", reinterpret_cast<void**>(&api->open_v2)},
        {"sqlite3_close", reinterpret_cast<void**>(&api->close)},
        {"sqlite3_errmsg", reinterpret_cast<void**>(&api->errmsg)},
        {"sqlite3_prepare_v2", reinterpret_cast<void**>(&api->prepare_v2)},
        {"sqlite3_step", reinterpret_cast<void**>(&api->step)},
        {"sqlite3_finalize", reinterpret_cast<void**>(&api->finalize)},
        {"sqlite3_column_count", reinterpret_cast<void**>(&api->column_count)},
        {"sqlite3_column_name", reinterpret_cast<void**>(&api->column_name)},
        {"sqlite3_column_type", reinterpret_cast<void**>(&api->column_type)},
        {"sqlite3_column_int64", reinterpret_cast<void**>(&api->column_int64)},
        {"sqlite3_column_double", reinterpret_cast<void**>(&api->column_double)},
        {"sqlite3_column_text", reinterpret_cast<void**>(&api->column_text)},
        {"sqlite3_column_blob", reinterpret_cast<void**>(&api->column_blob)},
        {"sqlite3_column_bytes", reinterpret_cast<void**>(&api->column_bytes)},
        {"sqlite3_bind_text", reinterpret_cast<void**>(&api->bind_text)},
        {"sqlite3_bind_int64", reinterpret_cast<void**>(&api->bind_int64)},
        {"sqlite3_busy_timeout", reinterpret_cast<void**>(&api->busy_timeout)},
        {"sqlite3_exec", reinterpret_cast<void**>(&api->exec)},
    };
    for (const Symbol& symbol : symbols) {
        void* address = module_symbol(module, symbol.name);
        if (address == nullptr) address = global_symbol(symbol.name);
        if (address == nullptr) return false;
        *symbol.slot = address;
    }
    return true;
}

// Runs one read-only statement and hands back the text of every cell.
bool query_text_rows(const MetaSqliteApi& api, void* db, const std::string& sql,
                     std::vector<std::vector<std::string>>* rows, std::string* reason) {
    rows->clear();
    void* stmt = nullptr;
    if (api.prepare_v2(db, sql.c_str(), -1, &stmt, nullptr) != SQLITE_OK || stmt == nullptr) {
        set_reason(reason, api.errmsg ? std::string(api.errmsg(db)) : "prepare");
        if (stmt != nullptr) api.finalize(stmt);
        return false;
    }
    const int columns = api.column_count(stmt);
    for (;;) {
        const int rc = api.step(stmt);
        if (rc == SQLITE_ROW) {
            std::vector<std::string> row;
            for (int i = 0; i < columns; ++i) {
                const unsigned char* text = api.column_text(stmt, i);
                row.emplace_back(text == nullptr ? "" : reinterpret_cast<const char*>(text));
            }
            rows->push_back(std::move(row));
            continue;
        }
        if (rc == SQLITE_DONE) break;
        set_reason(reason, api.errmsg ? std::string(api.errmsg(db)) : "step");
        api.finalize(stmt);
        return false;
    }
    api.finalize(stmt);
    return true;
}

std::string quote_ident(const std::string& name) { return "\"" + name + "\""; }

// Picks the first present column from a candidate list.
std::string pick_column(const MetaDbSchema& schema, std::initializer_list<const char*> names) {
    for (const char* name : names) {
        for (const std::string& column : schema.columns) {
            if (lower_ascii(column) == lower_ascii(name)) return column;
        }
    }
    return std::string();
}

bool looks_like_date_text(const std::string& text) {
    if (text.size() < 10) return false;
    return std::isdigit(static_cast<unsigned char>(text[0])) != 0 &&
           std::isdigit(static_cast<unsigned char>(text[1])) != 0;
}

// cloud date columns are seconds, milliseconds or "YYYY-MM-DD HH:MM:SS".
bool parse_db_time(const std::string& text, int64_t* out) {
    if (text.empty()) return false;
    char* end = nullptr;
    const long long raw = std::strtoll(text.c_str(), &end, 10);
    if (end != nullptr && *end == '\0' && raw > 0) {
        const int64_t value = static_cast<int64_t>(raw);
        if (value > 100000000000LL) {  // milliseconds
            *out = value / 1000;
            return true;
        }
        if (value > 1000000000LL && value < 5000000000LL) {  // 2001..2128 seconds
            *out = value;
            return true;
        }
        return false;
    }
    if (looks_like_date_text(text)) {
        return exif_parse_datetime(text, out);
    }
    return false;
}

// Reads one column into a string, whichever storage class it uses.
std::string cell_text(const MetaSqliteApi& api, void* stmt, int column) {
    const unsigned char* text = api.column_text(stmt, column);
    return text == nullptr ? std::string() : std::string(reinterpret_cast<const char*>(text));
}

}  // namespace

bool meta_parse_gps_angle(const std::string& text, double* degrees) {
    return parse_gps_angle(text, degrees);
}

bool meta_sqlite_load(MetaSqliteApi* api, std::string* reason) {
    if (api == nullptr) return false;
    *api = MetaSqliteApi{};
    for (const std::string& name : sqlite_module_candidates()) {
        void* module = load_module(name.c_str());
        if (module == nullptr) continue;
        if (bind_accepted(api, module)) {
            api->module = module;
            api->ready = true;
            if (reason) reason->clear();
            return true;
        }
        close_module(module);
        *api = MetaSqliteApi{};
    }
    // Last chance: symbols already linked into this process (a host test binary
    // may link sqlite statically; the gallery links libmisqlite3.so).
    if (bind_accepted(api, nullptr)) {
        api->module = nullptr;
        api->ready = true;
        if (reason) reason->clear();
        return true;
    }
    set_reason(reason, "sqlite_unavailable");
    return false;
}

const MetaSqliteApi* meta_sqlite_default(std::string* reason) {
    static std::mutex mutex;
    static MetaSqliteApi api;
    static bool tried = false;
    std::lock_guard<std::mutex> lock(mutex);
    if (!tried) {
        std::string why;
        api.ready = meta_sqlite_load(&api, &why);
        tried = true;
    }
    if (!api.ready) {
        set_reason(reason, "sqlite_unavailable");
        return nullptr;
    }
    return &api;
}

// ---------------------------------------------------------------------------
// Options

MetaOptions meta_options_parse(const std::string& json_text, const std::string& data_dir) {
    MetaOptions options;
    json::Value root;
    char err[128] = {};
    if (!json::parse(json_text.data(), json_text.size(), &root, err, sizeof(err)) ||
        !root.is_object()) {
        options.ledger_path = meta_ledger_path_for(data_dir, options);
        return options;
    }
    auto get_bool = [](const json::Value* value, bool* out) {
        if (value == nullptr) return;
        if (value->is_bool()) {
            *out = value->boolean;
        } else if (value->is_number()) {
            *out = value->number != 0.0;
        }
    };
    auto get_string = [](const json::Value* value, std::string* out) {
        if (value != nullptr && value->is_string() && !value->str.empty()) *out = value->str;
    };
    get_bool(root.find("enabled"), &options.enabled);
    get_bool(root.find("restore_enabled"), &options.restore_enabled);
    get_bool(root.find("write_exif"), &options.write_exif);
    get_bool(root.find("set_mtime"), &options.set_mtime);
    get_string(root.find("db_path"), &options.db_path);
    get_string(root.find("ledger_path"), &options.ledger_path);
    get_string(root.find("storage_root"), &options.storage_root);
    if (const json::Value* restore = root.find("restore");
        restore != nullptr && restore->is_object()) {
        get_bool(restore->find("enabled"), &options.restore_enabled);
        get_bool(restore->find("write_exif"), &options.write_exif);
        get_bool(restore->find("set_mtime"), &options.set_mtime);
    }
    if (const json::Value* capture = root.find("capture");
        capture != nullptr && capture->is_object()) {
        get_bool(capture->find("enabled"), &options.enabled);
    }
    options.ledger_path = meta_ledger_path_for(data_dir, options);
    return options;
}

MetaOptions meta_options_from_data_dir(const std::string& data_dir) {
    MetaOptions options;
    if (data_dir.empty()) {
        options.ledger_path = meta_ledger_path_for(data_dir, options);
        return options;
    }
    const std::string path = data_dir + "/" + kMetaConfigName;
    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
    if (fd < 0) {
        options.ledger_path = meta_ledger_path_for(data_dir, options);
        return options;
    }
    std::string text;
    const bool ok = read_all(fd, &text, kMaxConfigBytes);
    ::close(fd);
    if (!ok) return meta_options_parse(std::string(), data_dir);
    return meta_options_parse(text, data_dir);
}

std::string meta_ledger_path_for(const std::string& data_dir, const MetaOptions& options) {
    if (!options.ledger_path.empty()) return options.ledger_path;
    if (data_dir.empty()) return std::string(kMetaLedgerName);
    return data_dir + "/" + kMetaLedgerName;
}

// ---------------------------------------------------------------------------
// Paths

std::string meta_rel_path(const std::string& abs_path, const std::string& storage_root) {
    if (abs_path.empty()) return std::string();
    std::string root = storage_root;
    while (!root.empty() && root.back() == '/') root.pop_back();
    if (!root.empty() && abs_path.size() > root.size() + 1 &&
        abs_path.compare(0, root.size(), root) == 0 && abs_path[root.size()] == '/') {
        return abs_path.substr(root.size() + 1);
    }
    const char* kSdcard = "/sdcard/";
    const size_t sdcard_len = std::strlen(kSdcard);
    if (abs_path.compare(0, sdcard_len, kSdcard) == 0) {
        return abs_path.substr(sdcard_len);
    }
    return std::string();
}

std::vector<std::string> meta_path_forms(const std::string& abs_path,
                                         const std::string& storage_root) {
    std::vector<std::string> forms;
    auto push_unique = [&forms](const std::string& value) {
        if (value.empty()) return;
        for (const std::string& existing : forms) {
            if (existing == value) return;
        }
        forms.push_back(value);
    };
    push_unique(abs_path);
    push_unique(meta_rel_path(abs_path, storage_root));
    // MIUI stores either the /storage/emulated/0 or the /sdcard alias.
    const char* kPrimary = "/storage/emulated/0/";
    const size_t primary_len = std::strlen(kPrimary);
    if (abs_path.compare(0, primary_len, kPrimary) == 0) {
        const std::string rel = abs_path.substr(primary_len);
        push_unique("/sdcard/" + rel);
        push_unique("/storage/self/primary/" + rel);
        push_unique("/mnt/user/0/primary/" + rel);
        push_unique("/mnt/user/0/emulated/0/" + rel);
    }
    std::string root = storage_root;
    while (!root.empty() && root.back() == '/') root.pop_back();
    if (!root.empty() && !abs_path.empty() && abs_path != root) {
        push_unique(root + "/" + meta_rel_path(abs_path, storage_root));
    }
    return forms;
}

// ---------------------------------------------------------------------------
// Schema probe (PRAGMA table_info, then whitelist by name)

bool meta_db_probe(const MetaSqliteApi& api, const std::string& db_path, MetaDbSchema* schema,
                   std::string* reason) {
    if (schema == nullptr) return false;
    *schema = MetaDbSchema{};
    if (!api.ready) {
        set_reason(reason, "sqlite_unavailable");
        return false;
    }
    if (db_path.empty()) {
        set_reason(reason, "no_db");
        return false;
    }
    void* db = nullptr;
    if (api.open_v2(db_path.c_str(), &db, SQLITE_OPEN_READONLY, nullptr) != 0 || db == nullptr) {
        if (db != nullptr && api.close != nullptr) api.close(db);
        set_reason(reason, "no_db");
        return false;
    }
    if (api.busy_timeout != nullptr) api.busy_timeout(db, kProbeBusyTimeoutMs);
    std::vector<std::vector<std::string>> rows;
    std::string why;
    const bool queried = query_text_rows(api, db, "PRAGMA table_info(cloud)", &rows, &why);
    api.close(db);
    if (!queried) {
        set_reason(reason, "no_table");
        return false;
    }
    for (const std::vector<std::string>& row : rows) {
        if (row.size() >= 2) schema->columns.push_back(row[1]);
    }
    if (schema->columns.empty()) {
        set_reason(reason, "no_table");
        return false;
    }
    schema->table_present = true;
    schema->media_id = pick_column(*schema, {"_id"});
    schema->server_id = pick_column(*schema, {"serverId", "server_id"});
    schema->album_id = pick_column(*schema, {"albumId", "album_id"});
    schema->local_flag = pick_column(*schema, {"localFlag", "local_flag"});
    schema->sha1 = pick_column(*schema, {"sha1"});
    schema->date_modified = pick_column(*schema, {"dateModified", "date_modified"});
    schema->is_favorite = pick_column(*schema, {"isFavorite", "is_favorite"});
    schema->description = pick_column(*schema, {"description"});
    schema->path = pick_column(*schema, {"localFile", "relativePath", "path", "localPath"});
    schema->date_taken = pick_column(*schema, {"exifDateTime", "dateTaken", "date_taken"});
    schema->gps_lat = pick_column(*schema, {"exifGPSLatitude", "gpsLatitude", "latitude"});
    schema->gps_lon = pick_column(*schema, {"exifGPSLongitude", "gpsLongitude", "longitude"});
    schema->orientation = pick_column(*schema, {"exifOrientation", "orientation"});
    schema->make = pick_column(*schema, {"exifMake", "make"});
    schema->model = pick_column(*schema, {"exifModel", "model"});
    schema->size = pick_column(*schema, {"size"});
    if (schema->path.empty()) {
        set_reason(reason, "no_path_column");
        return false;
    }
    return true;
}
bool meta_snapshot_lookup_db(const MetaSqliteApi& api, const MetaOptions& options,
                             const std::string& abs_path, MetaSnapshot* out,
                             std::string* reason) {
    if (out == nullptr) return false;
    MetaDbSchema schema;
    std::string why;
    if (!meta_db_probe(api, options.db_path, &schema, &why)) {
        set_reason(reason, why);
        return false;
    }
    const std::vector<std::string> forms = meta_path_forms(abs_path, options.storage_root);
    if (forms.empty()) {
        set_reason(reason, "no_path");
        return false;
    }
    std::vector<std::string> names;
    auto add = [&names](const std::string& name) {
        if (!name.empty()) names.push_back(name);
    };
    add(schema.media_id);
    add(schema.server_id);
    add(schema.album_id);
    add(schema.local_flag);
    add(schema.is_favorite);
    add(schema.description);
    add(schema.date_taken);
    add(schema.gps_lat);
    add(schema.gps_lon);
    add(schema.orientation);
    add(schema.make);
    add(schema.model);
    add(schema.size);
    add(schema.sha1);
    std::string sql = "SELECT ";
    for (size_t i = 0; i < names.size(); ++i) {
        if (i != 0) sql.push_back(',');
        sql += quote_ident(names[i]);
    }
    sql += " FROM cloud WHERE " + quote_ident(schema.path) + " = ? LIMIT 1";

    void* db = nullptr;
    if (api.open_v2(options.db_path.c_str(), &db, SQLITE_OPEN_READONLY, nullptr) != 0 ||
        db == nullptr) {
        if (db != nullptr && api.close != nullptr) api.close(db);
        set_reason(reason, "no_db");
        return false;
    }
    if (api.busy_timeout != nullptr) api.busy_timeout(db, kProbeBusyTimeoutMs);

    bool found = false;
    std::string query_error;
    for (const std::string& form : forms) {
        void* stmt = nullptr;
        if (api.prepare_v2(db, sql.c_str(), -1, &stmt, nullptr) != SQLITE_OK || stmt == nullptr) {
            if (stmt != nullptr) api.finalize(stmt);
            query_error = api.errmsg ? std::string(api.errmsg(db)) : "prepare";
            break;
        }
        api.bind_text(stmt, 1, form.c_str(), -1, transient_destructor());
        const int rc = api.step(stmt);
        if (rc == SQLITE_ROW) {
            found = true;
            MetaSnapshot snap;
            bool abnormal = false;
            auto index_of = [&names](const std::string& column) -> int {
                if (column.empty()) return -1;
                for (size_t i = 0; i < names.size(); ++i) {
                    if (names[i] == column) return static_cast<int>(i);
                }
                return -1;
            };
            auto read_text = [&](const std::string& column) -> std::string {
                const int index = index_of(column);
                if (index < 0) return std::string();
                if (api.column_type(stmt, index) == 5) return std::string();
                return cell_text(api, stmt, index);
            };
            auto read_int = [&](const std::string& column, int64_t* value) -> bool {
                const int index = index_of(column);
                if (index < 0) return false;
                const int type = api.column_type(stmt, index);
                if (type == SQLITE_INTEGER) {
                    *value = api.column_int64(stmt, index);
                    return true;
                }
                if (type == SQLITE_TEXT || type == 2 || type == 3) {
                    const std::string text = cell_text(api, stmt, index);
                    char* end = nullptr;
                    const long long parsed = std::strtoll(text.c_str(), &end, 10);
                    if (end != nullptr && *end == '\0' && !text.empty()) {
                        *value = static_cast<int64_t>(parsed);
                        return true;
                    }
                }
                abnormal = true;
                return false;
            };
            // GPS columns carry either REAL degrees or MIUI's rational DMS text.
            // A value we cannot read only costs us that field: the rest of the
            // row (date, orientation, ids) is still usable, so it must not mark
            // the whole row type_abnormal.
            auto read_angle = [&](const std::string& column, double* value) -> bool {
                const int index = index_of(column);
                if (index < 0) return false;
                const int type = api.column_type(stmt, index);
                if (type == 5) return false;  // NULL: no value, nothing abnormal
                if (type == 2) {
                    *value = api.column_double(stmt, index);
                    return true;
                }
                if (type == SQLITE_INTEGER) {
                    *value = static_cast<double>(api.column_int64(stmt, index));
                    return true;
                }
                if (type == 3) {
                    return meta_parse_gps_angle(cell_text(api, stmt, index), value);
                }
                return false;
            };

            snap.media_id = read_text(schema.media_id);
            snap.server_id = read_text(schema.server_id);
            snap.album_id = read_text(schema.album_id);
            snap.description = read_text(schema.description);
            snap.make = read_text(schema.make);
            snap.model = read_text(schema.model);
            int64_t number = 0;
            if (read_int(schema.local_flag, &number)) {
                snap.local_flag = static_cast<int>(number);
            }
            if (read_int(schema.is_favorite, &number)) {
                snap.is_favorite = number != 0 ? 1 : 0;
            }
            if (read_int(schema.size, &number) && number > 0) {
                snap.size = number;
            }
            if (read_int(schema.orientation, &number) && number >= 1 && number <= 8) {
                snap.orientation = static_cast<int>(number);
            }
            const int date_index = index_of(schema.date_taken);
            if (date_index >= 0) {
                const int type = api.column_type(stmt, date_index);
                if (type == SQLITE_INTEGER) {
                    int64_t value = api.column_int64(stmt, date_index);
                    if (value > 100000000000LL) value /= 1000;  // milliseconds
                    if (value > 1000000000LL && value < 5000000000LL) snap.date_taken = value;
                } else if (type == 3) {
                    int64_t value = 0;
                    if (parse_db_time(cell_text(api, stmt, date_index), &value)) {
                        snap.date_taken = value;
                    } else {
                        abnormal = true;
                    }
                } else if (type != 5) {
                    abnormal = true;
                }
            }
            double lat = 0.0;
            double lon = 0.0;
            const bool have_lat = read_angle(schema.gps_lat, &lat);
            const bool have_lon = read_angle(schema.gps_lon, &lon);
            if (have_lat && have_lon && lat >= -90.0 && lat <= 90.0 && lon >= -180.0 &&
                lon <= 180.0 && !(lat == 0.0 && lon == 0.0)) {
                snap.has_gps = true;
                snap.gps_lat = lat;
                snap.gps_lon = lon;
            }
            snap.path = abs_path;
            snap.rel_path = meta_rel_path(abs_path, options.storage_root);
            snap.snapshot_ver = kMetaSnapshotVersion;
            snap.db_state = abnormal ? "type_abnormal" : "ok";
            *out = snap;
            api.finalize(stmt);
            break;
        }
        api.finalize(stmt);
        if (rc != SQLITE_DONE) {
            query_error = api.errmsg ? std::string(api.errmsg(db)) : "step";
            break;
        }
    }
    api.close(db);
    if (found) {
        if (reason) reason->clear();
        return true;
    }
    set_reason(reason, query_error.empty() ? "not_found" : query_error);
    return false;
}

// ---------------------------------------------------------------------------
// Ledger JSON

std::string meta_snapshot_json(const MetaSnapshot& snapshot) {
    std::string out = "{";
    json_key_int(&out, "snapshot_ver", snapshot.snapshot_ver, true);
    json_key_string(&out, "kind", snapshot.kind.empty() ? std::string("upload") : snapshot.kind,
                    false);
    json_key_string(&out, "path", snapshot.path, false);
    json_key_string(&out, "rel_path", snapshot.rel_path, false);
    json_key_int(&out, "size", snapshot.size, false);
    json_key_int(&out, "mtime", snapshot.mtime, false);
    json_key_string(&out, "orig_sha256", snapshot.orig_sha256, false);
    json_key_string(&out, "media_id", snapshot.media_id, false);
    json_key_string(&out, "server_id", snapshot.server_id, false);
    json_key_string(&out, "album_id", snapshot.album_id, false);
    json_key_int(&out, "local_flag", snapshot.local_flag, false);
    json_key_int(&out, "is_favorite", snapshot.is_favorite, false);
    json_key_int(&out, "date_taken", snapshot.date_taken, false);
    json_key_string(&out, "description", snapshot.description, false);
    json_key_string(&out, "make", snapshot.make, false);
    json_key_string(&out, "model", snapshot.model, false);
    json_key_int(&out, "orientation", snapshot.orientation, false);
    json_key_bool(&out, "has_gps", snapshot.has_gps, false);
    json_key_double(&out, "gps_lat", snapshot.gps_lat, false);
    json_key_double(&out, "gps_lon", snapshot.gps_lon, false);
    json_key_int(&out, "ts", snapshot.ts, false);
    json_key_string(&out, "source", snapshot.source, false);
    json_key_string(&out, "db_state", snapshot.db_state, false);
    json_key_string(&out, "exif_sha256", snapshot.exif_sha256, false);
    out.push_back('}');
    return out;
}

// Flat-object JSON reader: keys are strings, values are strings, numbers or
// booleans. The ledger is only ever written by meta_snapshot_json, and unknown
// keys are ignored so a newer writer stays readable.
bool meta_snapshot_parse(const std::string& line, MetaSnapshot* out) {
    if (out == nullptr) return false;
    MetaSnapshot snap;
    const size_t size = line.size();
    size_t pos = 0;
    auto skip_ws = [&]() {
        while (pos < size && (line[pos] == ' ' || line[pos] == '\t' || line[pos] == '\r' ||
                              line[pos] == '\n')) {
            ++pos;
        }
    };
    auto read_string = [&](std::string* text) -> bool {
        if (pos >= size || line[pos] != '"') return false;
        ++pos;
        text->clear();
        while (pos < size) {
            const char c = line[pos++];
            if (c == '"') return true;
            if (c != '\\') {
                text->push_back(c);
                continue;
            }
            if (pos >= size) return false;
            const char esc = line[pos++];
            switch (esc) {
                case '"': text->push_back('"'); break;
                case '\\': text->push_back('\\'); break;
                case '/': text->push_back('/'); break;
                case 'b': text->push_back('\b'); break;
                case 'f': text->push_back('\f'); break;
                case 'n': text->push_back('\n'); break;
                case 'r': text->push_back('\r'); break;
                case 't': text->push_back('\t'); break;
                case 'u': {
                    if (pos + 4 > size) return false;
                    unsigned code = 0;
                    for (int i = 0; i < 4; ++i) {
                        const char hex = line[pos++];
                        code <<= 4;
                        if (hex >= '0' && hex <= '9') {
                            code |= static_cast<unsigned>(hex - '0');
                        } else if (hex >= 'a' && hex <= 'f') {
                            code |= static_cast<unsigned>(hex - 'a' + 10);
                        } else if (hex >= 'A' && hex <= 'F') {
                            code |= static_cast<unsigned>(hex - 'A' + 10);
                        } else {
                            return false;
                        }
                    }
                    if (code < 0x80) {
                        text->push_back(static_cast<char>(code));
                    } else if (code < 0x800) {
                        text->push_back(static_cast<char>(0xC0 | (code >> 6)));
                        text->push_back(static_cast<char>(0x80 | (code & 0x3F)));
                    } else {
                        text->push_back(static_cast<char>(0xE0 | (code >> 12)));
                        text->push_back(static_cast<char>(0x80 | ((code >> 6) & 0x3F)));
                        text->push_back(static_cast<char>(0x80 | (code & 0x3F)));
                    }
                    break;
                }
                default:
                    return false;
            }
        }
        return false;
    };
    auto read_token = [&](std::string* token) -> bool {
        const size_t start = pos;
        while (pos < size && line[pos] != ',' && line[pos] != '}') ++pos;
        size_t end = pos;
        while (end > start && (line[end - 1] == ' ' || line[end - 1] == '\t' ||
                               line[end - 1] == '\r' || line[end - 1] == '\n')) {
            --end;
        }
        token->assign(line, start, end - start);
        return !token->empty();
    };
    skip_ws();
    if (pos >= size || line[pos] != '{') return false;
    ++pos;
    for (;;) {
        skip_ws();
        if (pos < size && line[pos] == '}') {
            ++pos;
            break;
        }
        std::string key;
        if (!read_string(&key)) return false;
        skip_ws();
        if (pos >= size || line[pos] != ':') return false;
        ++pos;
        skip_ws();
        const bool quoted = pos < size && line[pos] == '"';
        std::string text;
        std::string token;
        if (quoted) {
            if (!read_string(&text)) return false;
        } else if (!read_token(&token)) {
            return false;
        }
        auto number_of = [&token](int64_t* value) -> bool {
            char* end = nullptr;
            const long long parsed = std::strtoll(token.c_str(), &end, 10);
            if (end == nullptr || *end != '\0' || token.empty()) return false;
            *value = static_cast<int64_t>(parsed);
            return true;
        };
        auto double_of = [&token](double* value) -> bool {
            char* end = nullptr;
            const double parsed = std::strtod(token.c_str(), &end);
            if (end == nullptr || *end != '\0' || token.empty()) return false;
            *value = parsed;
            return true;
        };
        int64_t number = 0;
        if (key == "path") {
            snap.path = text;
        } else if (key == "rel_path") {
            snap.rel_path = text;
        } else if (key == "kind") {
            snap.kind = text;
        } else if (key == "orig_sha256") {
            snap.orig_sha256 = text;
        } else if (key == "media_id") {
            snap.media_id = text;
        } else if (key == "server_id") {
            snap.server_id = text;
        } else if (key == "album_id") {
            snap.album_id = text;
        } else if (key == "description") {
            snap.description = text;
        } else if (key == "make") {
            snap.make = text;
        } else if (key == "model") {
            snap.model = text;
        } else if (key == "source") {
            snap.source = text;
        } else if (key == "db_state") {
            snap.db_state = text;
        } else if (key == "exif_sha256") {
            snap.exif_sha256 = text;
        } else if (key == "snapshot_ver") {
            if (number_of(&number)) snap.snapshot_ver = static_cast<int>(number);
        } else if (key == "size") {
            if (number_of(&number)) snap.size = number;
        } else if (key == "mtime") {
            if (number_of(&number)) snap.mtime = number;
        } else if (key == "local_flag") {
            if (number_of(&number)) snap.local_flag = static_cast<int>(number);
        } else if (key == "is_favorite") {
            if (number_of(&number)) snap.is_favorite = static_cast<int>(number);
        } else if (key == "date_taken") {
            if (number_of(&number)) snap.date_taken = number;
        } else if (key == "orientation") {
            if (number_of(&number)) snap.orientation = static_cast<int>(number);
        } else if (key == "ts") {
            if (number_of(&number)) snap.ts = number;
        } else if (key == "has_gps") {
            snap.has_gps = token == "true";
        } else if (key == "gps_lat") {
            double value = 0.0;
            if (double_of(&value)) snap.gps_lat = value;
        } else if (key == "gps_lon") {
            double value = 0.0;
            if (double_of(&value)) snap.gps_lon = value;
        }
        skip_ws();
        if (pos < size && line[pos] == ',') {
            ++pos;
            continue;
        }
        if (pos < size && line[pos] == '}') {
            ++pos;
            break;
        }
        return false;
    }
    *out = snap;
    return true;
}
MetaLedger::~MetaLedger() { close(); }

bool MetaLedger::open(const std::string& path, std::string* err) {
    close();
    path_ = path;
    fd_ = ::open(path.c_str(), O_RDWR | O_APPEND | O_CREAT | O_CLOEXEC | O_BINARY, 0600);
    if (fd_ < 0) {
        set_reason(err, "open");
        return false;
    }
#ifndef _WIN32
    fchmod(fd_, 0600);
#endif
    std::string text;
    if (!read_all(fd_, &text, kMaxLedgerBytes)) {
        set_reason(err, "read");
        close();
        return false;
    }
    size_t start = 0;
    while (start < text.size()) {
        const size_t newline = text.find('\n', start);
        if (newline == std::string::npos) {
            // A crash can leave a partial last line; drop it so the next append
            // starts on a clean line. Complete lines are never touched.
            truncated_bytes_ = text.size() - start;
#ifndef _WIN32
            if (ftruncate(fd_, static_cast<off_t>(start)) != 0) {
                set_reason(err, "truncate");
                close();
                return false;
            }
#else
            if (_chsize_s(fd_, static_cast<__int64>(start)) != 0) {
                set_reason(err, "truncate");
                close();
                return false;
            }
#endif
            break;
        }
        replay_line(text.substr(start, newline - start));
        start = newline + 1;
    }
    return true;
}

bool MetaLedger::replay_line(const std::string& line) {
    if (line.empty()) return false;
    MetaSnapshot snapshot;
    if (!meta_snapshot_parse(line, &snapshot)) {
        ++corrupt_;
        return false;
    }
    if (snapshot.kind.empty()) snapshot.kind = "upload";
    ++records_;
    snapshots_.push_back(std::move(snapshot));
    return true;
}

void MetaLedger::close() {
    if (fd_ >= 0) {
        if (unsynced_ > 0) sync_fd(fd_);
        ::close(fd_);
        fd_ = -1;
    }
    unsynced_ = 0;
}

bool MetaLedger::append(const MetaSnapshot& snapshot, std::string* err) {
    if (fd_ < 0) {
        set_reason(err, "closed");
        return false;
    }
    const std::string line = meta_snapshot_json(snapshot) + "\n";
    if (!write_all(fd_, line.data(), line.size())) {
        set_reason(err, "write");
        return false;
    }
    MetaSnapshot stored = snapshot;
    if (stored.kind.empty()) stored.kind = "upload";
    ++records_;
    snapshots_.push_back(std::move(stored));
    ++unsynced_;
    if (sync_every_ > 0 && unsynced_ >= sync_every_) {
        sync_fd(fd_);
        unsynced_ = 0;
    }
    return true;
}

bool MetaLedger::lookup(const std::string& abs_path, const std::string& rel_path,
                        MetaSnapshot* out) const {
    if (out == nullptr) return false;
    auto matches = [&](const MetaSnapshot& snapshot) {
        if (!abs_path.empty() && snapshot.path == abs_path) return true;
        if (rel_path.empty()) return false;
        if (snapshot.rel_path == rel_path) return true;
        if (snapshot.path.size() > rel_path.size() + 1) {
            const size_t offset = snapshot.path.size() - rel_path.size();
            if (snapshot.path.compare(offset, rel_path.size(), rel_path) == 0 &&
                snapshot.path[offset - 1] == '/') {
                return true;
            }
        }
        return false;
    };
    for (auto it = snapshots_.rbegin(); it != snapshots_.rend(); ++it) {
        if (it->kind != "upload") continue;
        if (!matches(*it)) continue;
        *out = *it;
        return true;
    }
    for (auto it = snapshots_.rbegin(); it != snapshots_.rend(); ++it) {
        if (!matches(*it)) continue;
        *out = *it;
        return true;
    }
    return false;
}

// ---------------------------------------------------------------------------
// Capture

bool meta_sha256_file(const std::string& path, std::string* hex, std::string* reason) {
    if (hex == nullptr) return false;
    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
    if (fd < 0) {
        set_reason(reason, "io");
        return false;
    }
    dav::Sha256 hasher;
    char chunk[64 * 1024];
    for (;;) {
        const ssize_t n = ::read(fd, chunk, sizeof(chunk));
        if (n < 0) {
            if (errno == EINTR) continue;
            ::close(fd);
            set_reason(reason, "io");
            return false;
        }
        if (n == 0) break;
        hasher.update(chunk, static_cast<size_t>(n));
    }
    ::close(fd);
    *hex = hasher.hex();
    return true;
}

std::string meta_dedupe_key(const MetaSnapshot& snapshot) { return snapshot.orig_sha256; }

bool meta_snapshot_capture(const MetaSqliteApi* api, const MetaOptions& options,
                           const MetaCaptureRequest& request, MetaLedger* ledger,
                           MetaSnapshot* out, std::string* reason) {
    if (!options.enabled) {
        set_reason(reason, "disabled");
        return false;
    }
    if (request.abs_path.empty()) {
        set_reason(reason, "no_path");
        return false;
    }
    MetaSnapshot snap;
    snap.path = request.abs_path;
    snap.rel_path = request.rel_path.empty()
                        ? meta_rel_path(request.abs_path, options.storage_root)
                        : request.rel_path;
    snap.ts = request.ts > 0 ? request.ts : now_seconds();
    int64_t size = request.size;
    int64_t mtime = request.mtime;
    int64_t stat_size = 0;
    int64_t stat_mtime = 0;
    if (exif_stat_file(request.abs_path, &stat_size, &stat_mtime)) {
        size = stat_size;
        mtime = stat_mtime;
    }
    snap.size = size > 0 ? size : 0;
    snap.mtime = mtime;
    snap.orig_sha256 = request.sha256;
    if (snap.orig_sha256.empty()) {
        std::string why;
        if (!meta_sha256_file(request.abs_path, &snap.orig_sha256, &why)) {
            snap.orig_sha256.clear();
        }
    }

    bool have_exif = false;
    if (exif_jpeg_name(request.abs_path)) {
        ExifFields fields;
        std::string why;
        if (exif_read_fields(request.abs_path, &fields, &why)) {
            have_exif = true;
            if (fields.has_date_taken) snap.date_taken = fields.date_taken;
            if (fields.has_make) snap.make = fields.make;
            if (fields.has_model) snap.model = fields.model;
            if (fields.has_orientation) snap.orientation = fields.orientation;
            if (fields.has_gps) {
                snap.has_gps = true;
                snap.gps_lat = fields.gps_lat;
                snap.gps_lon = fields.gps_lon;
            }
        }
    }

    bool have_db = false;
    if (api != nullptr && api->ready) {
        MetaSnapshot row;
        std::string why;
        if (meta_snapshot_lookup_db(*api, options, request.abs_path, &row, &why)) {
            have_db = true;
            if (!row.media_id.empty()) snap.media_id = row.media_id;
            if (!row.server_id.empty()) snap.server_id = row.server_id;
            if (!row.album_id.empty()) snap.album_id = row.album_id;
            if (row.local_flag >= 0) snap.local_flag = row.local_flag;
            if (row.is_favorite >= 0) snap.is_favorite = row.is_favorite;
            if (!row.description.empty()) snap.description = row.description;
            if (row.date_taken > 0) snap.date_taken = row.date_taken;
            if (row.orientation > 0) snap.orientation = row.orientation;
            if (row.has_gps) {
                snap.has_gps = true;
                snap.gps_lat = row.gps_lat;
                snap.gps_lon = row.gps_lon;
            }
            if (!row.make.empty()) snap.make = row.make;
            if (!row.model.empty()) snap.model = row.model;
            // Local size/mtime always come from the file we uploaded: the cloud
            // "size" is the server asset size and must not mask the local one.
            if (snap.size <= 0 && row.size > 0) snap.size = row.size;
            snap.db_state = row.db_state.empty() ? std::string("ok") : row.db_state;
        } else {
            snap.db_state = why.empty() ? std::string("not_found") : why;
        }
    } else {
        snap.db_state = "sqlite_unavailable";
    }

    if (have_db && have_exif) {
        snap.source = "db+exif";
    } else if (have_db) {
        snap.source = "db";
    } else if (have_exif) {
        snap.source = "exif";
    } else {
        snap.source = "none";
    }
    snap.kind = "upload";

    if (ledger == nullptr) {
        set_reason(reason, "no_ledger");
        return false;
    }
    std::string write_error;
    if (!ledger->append(snap, &write_error)) {
        set_reason(reason, "ledger:" + write_error);
        return false;
    }
    if (out != nullptr) *out = snap;
    if (snap.db_state != "ok") {
        set_reason(reason, "meta_snapshot_miss:" + snap.db_state);
    } else if (reason != nullptr) {
        reason->clear();
    }
    return true;
}
// ---------------------------------------------------------------------------
// Restore

bool meta_restore_apply(const MetaOptions& options, const std::string& abs_path,
                        const std::string& rel_path, const std::string& downloaded_sha256,
                        MetaLedger* ledger, MetaRestoreOutcome* out) {
    if (out == nullptr) return false;
    MetaRestoreOutcome result;
    if (!options.restore_enabled) {
        result.reason = "disabled";
        *out = result;
        return false;
    }
    if (abs_path.empty()) {
        result.reason = "no_path";
        *out = result;
        return false;
    }
    const std::string rel =
        rel_path.empty() ? meta_rel_path(abs_path, options.storage_root) : rel_path;
    MetaSnapshot snapshot;
    if (ledger == nullptr || !ledger->lookup(abs_path, rel, &snapshot)) {
        result.reason = "no_snapshot";
        *out = result;
        return false;
    }
    result.snapshot_found = true;
    result.orig_sha256 = snapshot.orig_sha256;
    if (!downloaded_sha256.empty() && !snapshot.orig_sha256.empty()) {
        result.sha_matches = lower_ascii(downloaded_sha256) == lower_ascii(snapshot.orig_sha256);
    }
    result.is_jpeg = exif_is_jpeg(abs_path);

    ExifFields fields;
    if (snapshot.date_taken > 0) {
        fields.has_date_taken = true;
        fields.date_taken = snapshot.date_taken;
    }
    if (snapshot.has_gps) {
        fields.has_gps = true;
        fields.gps_lat = snapshot.gps_lat;
        fields.gps_lon = snapshot.gps_lon;
    }
    if (snapshot.orientation >= 1 && snapshot.orientation <= 8) {
        fields.has_orientation = true;
        fields.orientation = snapshot.orientation;
    }
    if (!snapshot.make.empty()) {
        fields.has_make = true;
        fields.make = snapshot.make;
    }
    if (!snapshot.model.empty()) {
        fields.has_model = true;
        fields.model = snapshot.model;
    }
    const bool have_fields = fields.has_date_taken || fields.has_gps || fields.has_orientation ||
                             fields.has_make || fields.has_model;

    if (!result.is_jpeg) {
        result.reason = "not_jpeg";
    } else if (options.write_exif && have_fields) {
        std::string why;
        if (exif_write_fields(abs_path, fields, &why)) {
            result.exif_written = true;
        } else {
            result.reason = "exif:" + (why.empty() ? std::string("failed") : why);
        }
    }
    if (options.set_mtime && snapshot.mtime > 0) {
        std::string why;
        if (exif_set_mtime(abs_path, snapshot.mtime, &why)) {
            result.mtime_set = true;
        } else if (result.reason.empty()) {
            result.reason = "mtime:" + why;
        }
    }
    result.applied = result.exif_written || result.mtime_set;
    if (result.exif_written) {
        std::string why;
        if (!meta_sha256_file(abs_path, &result.new_sha256, &why)) result.new_sha256.clear();
    }
    if (ledger != nullptr && result.applied) {
        // Record the rewritten digest, but keep orig_sha256 as the upload dedupe
        // key so a later rescan does not see a different file identity.
        MetaSnapshot line = snapshot;
        line.kind = "exif";
        line.exif_sha256 = result.new_sha256;
        line.orig_sha256 = snapshot.orig_sha256;
        line.ts = now_seconds();
        std::string why;
        if (!ledger->append(line, &why) && result.reason.empty()) {
            result.reason = "ledger:" + why;
        }
    }
    *out = result;
    return result.applied;
}

// ---------------------------------------------------------------------------
// Production restore hook

void MetaRestoreHook::set_data_dir(const std::string& data_dir) {
    std::lock_guard<std::mutex> lock(mu_);
    data_dir_ = data_dir;
    options_ = meta_options_from_data_dir(data_dir);
    ledger_.close();
    ready_ = false;
}

void MetaRestoreHook::ensure_ready() {
    if (ready_) return;
    ready_ = true;
    if (!options_.restore_enabled) return;
    std::string err;
    if (!ledger_.open(options_.ledger_path, &err)) {
        options_.restore_enabled = false;
    }
}

void MetaRestoreHook::on_landed(const std::string& abs_path, const std::string& rel_path,
                                const std::string& sha256) {
    std::lock_guard<std::mutex> lock(mu_);
    ensure_ready();
    if (!options_.restore_enabled) return;
    ++attempted_;
    MetaRestoreOutcome outcome;
    meta_restore_apply(options_, abs_path, rel_path, sha256, &ledger_, &outcome);
    if (outcome.applied) ++applied_;
    last_ = outcome;
}

MetaRestoreOutcome MetaRestoreHook::last() const {
    std::lock_guard<std::mutex> lock(mu_);
    return last_;
}

size_t MetaRestoreHook::applied() const {
    std::lock_guard<std::mutex> lock(mu_);
    return applied_;
}

size_t MetaRestoreHook::attempted() const {
    std::lock_guard<std::mutex> lock(mu_);
    return attempted_;
}

}  // namespace mgs



