// P0.5 sidecar metadata snapshot (read-only gallery.db) + restore-time EXIF.
//
// The gallery's cloud table is the authority for "when was this taken / which
// album / favourite / cloud id", and OS4 cannot write it. P0.5 therefore:
//   * opens /data/data/com.miui.gallery/databases/gallery.db with a short-lived
//     SQLITE_OPEN_READONLY connection and looks the row up by local path;
//   * appends one snapshot line per uploaded file to an append-only ledger
//     (<data_dir>/meta_snapshot.jsonl, 0600) carrying path/size/mtime/
//     orig_sha256/media_id/server_id/album_id/local_flag/is_favorite/date_taken/
//     description/snapshot_ver;
//   * on restore, writes the snapshot back into the JPEG (DateTimeOriginal /
//     GPS / Orientation, plus Make/Model) and sets the file mtime, so the album
//     derives the date and place from the file itself.
//
// Hard rules:
//   * the DB is opened READONLY and only ever queried: this module contains no
//     INSERT/UPDATE/PRAGMA write and never opens the file for writing. A
//     missing DB, table or column is a "meta_snapshot_miss" - it never blocks
//     an upload and never escalates to a write;
//   * columns are probed (PRAGMA table_info) and whitelisted by name, never
//     addressed by ordinal, so a schema change degrades to a miss;
//   * writing EXIF changes the file digest, so the digest of the bytes as
//     uploaded (orig_sha256) stays the upload dedupe key in the ledger;
//   * everything is off by default: meta_options_from_data_dir() only enables
//     capture (meta_snapshot.enabled) or restore (meta_snapshot.restore.enabled)
//     when <data_dir>/meta_snapshot.json asks for it.
//
// SQLite itself is loaded at run time (dlopen/LoadLibrary): the gallery process
// already has libmisqlite3.so, the NDK does not ship sqlite, and libmgsnative
// must keep its NEEDED list unchanged.
#pragma once

#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace mgs {

constexpr int kMetaSnapshotVersion = 1;
constexpr const char* kMetaLedgerName = "meta_snapshot.jsonl";
constexpr const char* kMetaConfigName = "meta_snapshot.json";
constexpr const char* kMetaDefaultDbPath = "/data/data/com.miui.gallery/databases/gallery.db";
constexpr const char* kMetaDefaultStorageRoot = "/storage/emulated/0";

// One sidecar snapshot. -1 / 0 / "" mean "the DB did not provide it"; they are
// recorded as such instead of being invented.
struct MetaSnapshot {
    int snapshot_ver = kMetaSnapshotVersion;
    std::string path;      // device-local absolute path at capture time
    std::string rel_path;  // path below the storage root, when known
    int64_t size = 0;
    int64_t mtime = 0;
    std::string orig_sha256;  // SHA-256 of the uploaded bytes (dedupe key)
    std::string media_id;     // cloud._id
    std::string server_id;    // cloud.serverId
    std::string album_id;     // cloud.albumId
    int local_flag = -1;      // cloud.localFlag
    int is_favorite = -1;     // cloud.isFavorite (0/1)
    int64_t date_taken = 0;   // unix seconds (EXIF DateTimeOriginal)
    std::string description;
    std::string make;
    std::string model;
    int orientation = 0;  // EXIF 1..8, 0 = unset
    bool has_gps = false;
    double gps_lat = 0.0;
    double gps_lon = 0.0;
    int64_t ts = 0;            // capture time (unix seconds)
    std::string source;        // "db" / "exif" / "db+exif" / "none"
    std::string db_state;      // "ok" or the miss reason
    std::string kind;          // "upload" (capture) or "exif" (restore rewrite)
    std::string exif_sha256;   // digest after an EXIF rewrite, "exif" lines only
};

// One ledger line (no trailing newline) and its parser. Unknown keys are
// ignored so a newer writer stays readable by an older reader.
std::string meta_snapshot_json(const MetaSnapshot& snapshot);
bool meta_snapshot_parse(const std::string& line, MetaSnapshot* out);

// ---------------------------------------------------------------------------
// SQLite loaded at run time (no link dependency on libsqlite)

struct MetaSqliteApi {
    void* module = nullptr;
    bool ready = false;
    int (*open_v2)(const char*, void**, int, const char*) = nullptr;
    int (*close)(void*) = nullptr;
    const char* (*errmsg)(void*) = nullptr;
    int (*prepare_v2)(void*, const char*, int, void**, const char**) = nullptr;
    int (*step)(void*) = nullptr;
    int (*finalize)(void*) = nullptr;
    int (*column_count)(void*) = nullptr;
    const char* (*column_name)(void*, int) = nullptr;
    int (*column_type)(void*, int) = nullptr;
    int64_t (*column_int64)(void*, int) = nullptr;
    double (*column_double)(void*, int) = nullptr;
    const unsigned char* (*column_text)(void*, int) = nullptr;
    const void* (*column_blob)(void*, int) = nullptr;
    int (*column_bytes)(void*, int) = nullptr;
    int (*bind_text)(void*, int, const char*, int, void (*)(void*)) = nullptr;
    int (*bind_int64)(void*, int, int64_t) = nullptr;
    int (*busy_timeout)(void*, int) = nullptr;
    int (*exec)(void*, const char*, int (*)(void*, int, char**, char**), void*, char**) = nullptr;
};

// Resolves the sqlite3 entry points. Tries, in order: the symbols already
// loaded in this process (the gallery's own libmisqlite3.so), then the usual
// module names ("libmisqlite3.so", "libsqlite.so"; on host tests "$MGS_SQLITE_DLL"
// or "sqlite3.dll"). Never writes and never creates a database.
bool meta_sqlite_load(MetaSqliteApi* api, std::string* reason);
// Process-wide instance (loaded once). nullptr when sqlite is unavailable.
const MetaSqliteApi* meta_sqlite_default(std::string* reason);

// ---------------------------------------------------------------------------
// Read-only cloud-row lookup

// The probed schema: the whitelisted column names that actually exist.
struct MetaDbSchema {
    bool table_present = false;
    std::vector<std::string> columns;  // every column of cloud, in DB order
    std::string media_id;              // -> "_id"
    std::string server_id;             // -> "serverId"
    std::string album_id;              // -> "albumId"
    std::string local_flag;            // -> "localFlag"
    std::string sha1;                  // -> "sha1"
    std::string date_modified;         // -> "dateModified"
    std::string is_favorite;           // -> "isFavorite"
    std::string description;           // -> "description"
    std::string path;                  // -> "localFile" / "relativePath"
    std::string date_taken;            // -> "exifDateTime" / "dateTaken"
    std::string gps_lat;               // -> "exifGPSLatitude" / "gpsLatitude"
    std::string gps_lon;               // -> "exifGPSLongitude" / "gpsLongitude"
    std::string orientation;           // -> "exifOrientation" / "orientation"
    std::string make;                  // -> "exifMake" / "make"
    std::string model;                 // -> "exifModel" / "model"
    std::string size;                  // -> "size"
};

// Probes PRAGMA table_info(cloud) with a short read-only connection. A missing
// DB, missing table or unreadable schema returns false with a miss reason.
bool meta_db_probe(const MetaSqliteApi& api, const std::string& db_path, MetaDbSchema* schema,
                   std::string* reason);

struct MetaOptions {
    bool enabled = false;          // capture snapshots after a successful upload
    bool restore_enabled = false;  // apply snapshots after a restore landing
    bool write_exif = true;        // JPEG EXIF write-back on restore
    bool set_mtime = true;         // file mtime write-back on restore
    std::string db_path = kMetaDefaultDbPath;
    std::string ledger_path;  // "" -> <data_dir>/meta_snapshot.jsonl
    std::string storage_root = kMetaDefaultStorageRoot;
};

// Reads <data_dir>/meta_snapshot.json (bounds-checked, never throws). A missing
// file keeps everything disabled.
MetaOptions meta_options_from_data_dir(const std::string& data_dir);
// Same, from JSON text (host tests).
MetaOptions meta_options_parse(const std::string& json_text, const std::string& data_dir);
// Default ledger path for a data_dir.
std::string meta_ledger_path_for(const std::string& data_dir, const MetaOptions& options);

// The absolute and storage-relative forms of a path, used for the lookup (the
// cloud table stores either form depending on the gallery version).
std::vector<std::string> meta_path_forms(const std::string& abs_path,
                                         const std::string& storage_root);
// Strips storage_root / "/sdcard" from an absolute path; returns "" when the
// path is not below the root.
std::string meta_rel_path(const std::string& abs_path, const std::string& storage_root);

// Parses one GPS angle as stored by the gallery: either plain decimal degrees
// ("31.2304") or MIUI's rational DMS list ("29/1, 48/1, 478548000/10000000").
// Fractions with a zero denominator, out-of-range minutes/seconds and junk all
// return false so the caller can skip just that field.
bool meta_parse_gps_angle(const std::string& text, double* degrees);

// Looks one row up by path. False with a miss reason ("no_db", "no_table",
// "no_path_column", "not_found", "type_abnormal", "sqlite_unavailable") when
// nothing usable was found; the caller records meta_snapshot_miss and carries
// on. Never writes.
bool meta_snapshot_lookup_db(const MetaSqliteApi& api, const MetaOptions& options,
                             const std::string& abs_path, MetaSnapshot* out, std::string* reason);

// ---------------------------------------------------------------------------
// Append-only ledger

class MetaLedger {
  public:
    MetaLedger() = default;
    ~MetaLedger();
    MetaLedger(const MetaLedger&) = delete;
    MetaLedger& operator=(const MetaLedger&) = delete;

    // Opens/creates the ledger 0600, replays every complete line and truncates
    // a trailing partial line (never a complete one).
    bool open(const std::string& path, std::string* err);
    void close();
    bool is_open() const { return fd_ >= 0; }

    // Appends one snapshot line. fsync runs every sync_every lines (0 = never).
    bool append(const MetaSnapshot& snapshot, std::string* err);

    // Last snapshot recorded for the path (absolute or storage-relative).
    bool lookup(const std::string& abs_path, const std::string& rel_path,
                MetaSnapshot* out) const;

    size_t size() const { return records_; }
    size_t corrupt_lines() const { return corrupt_; }
    uint64_t truncated_bytes() const { return truncated_bytes_; }
    const std::string& path() const { return path_; }
    void set_sync_every(int count) { sync_every_ = count; }

  private:
    bool replay_line(const std::string& line);

    std::string path_;
    int fd_ = -1;
    size_t records_ = 0;
    size_t corrupt_ = 0;
    uint64_t truncated_bytes_ = 0;
    int sync_every_ = 16;
    int unsynced_ = 0;
    std::vector<MetaSnapshot> snapshots_;  // replay order; last wins on lookup
};

// ---------------------------------------------------------------------------
// Capture (upload side)

struct MetaCaptureRequest {
    std::string abs_path;  // device-local file the queue uploaded
    std::string rel_path;  // path below storage_root
    int64_t size = 0;      // from the queue; 0 = stat
    int64_t mtime = 0;     // from the queue; 0 = stat
    std::string sha256;    // digest of the uploaded bytes (may be empty)
    int64_t ts = 0;        // capture time; 0 = now
};

// Stats the file, reads the cloud row (when sqlite/the DB is available) and the
// local JPEG's EXIF, then appends exactly one ledger line. A DB miss still
// appends the file-level record (so N uploads always give N lines) and reports
// reason "meta_snapshot_miss:<detail>"; a write failure reports "ledger:<err>".
bool meta_snapshot_capture(const MetaSqliteApi* api, const MetaOptions& options,
                           const MetaCaptureRequest& request, MetaLedger* ledger,
                           MetaSnapshot* out, std::string* reason);

// ---------------------------------------------------------------------------
// Restore (EXIF write-back)

struct MetaRestoreOutcome {
    bool snapshot_found = false;
    bool applied = false;      // at least the mtime or the EXIF was written
    bool exif_written = false;
    bool mtime_set = false;
    bool is_jpeg = false;
    bool sha_matches = false;  // downloaded digest == snapshot orig_sha256
    std::string orig_sha256;   // dedupe key (kept in the ledger across the rewrite)
    std::string new_sha256;    // digest after the EXIF rewrite
    std::string reason;        // "" / "no_snapshot" / "not_jpeg" / "exif:<detail>" ...
};

// Applies the ledger snapshot for the path to a landed file: writes
// DateTimeOriginal/GPS/Orientation/Make/Model and sets the mtime, then appends
// an "exif" ledger line with both digests. Fail-open: a missing snapshot or a
// failed EXIF write leaves the restored file in place and is reported, never
// treated as a restore failure.
bool meta_restore_apply(const MetaOptions& options, const std::string& abs_path,
                        const std::string& rel_path, const std::string& downloaded_sha256,
                        MetaLedger* ledger, MetaRestoreOutcome* out);

// SHA-256 of a file (lower-case hex); false when unreadable.
bool meta_sha256_file(const std::string& path, std::string* hex, std::string* reason);

// Upload dedupe key for a path: the ledger's orig_sha256 when a snapshot exists
// (writing EXIF later must not change it), "" when unknown.
std::string meta_dedupe_key(const MetaSnapshot& snapshot);

// ---------------------------------------------------------------------------
// Restore hook (RestoreEngine calls this after a file landed)

struct RestoreMetaHook {
    virtual ~RestoreMetaHook() = default;
    virtual void on_landed(const std::string& abs_path, const std::string& rel_path,
                           const std::string& sha256) = 0;
};

// Production hook: reads <data_dir>/meta_snapshot.json, opens the ledger on
// first use and applies the snapshot to every landed file. Fail-open: nothing
// here can fail a restore, and a disabled config makes on_landed a no-op.
class MetaRestoreHook : public RestoreMetaHook {
  public:
    MetaRestoreHook() = default;

    void set_data_dir(const std::string& data_dir);
    void on_landed(const std::string& abs_path, const std::string& rel_path,
                   const std::string& sha256) override;

    // Snapshot of the last decision (diagnostics/status).
    MetaRestoreOutcome last() const;
    size_t applied() const;
    size_t attempted() const;

  private:
    void ensure_ready();

    mutable std::mutex mu_;
    std::string data_dir_;
    MetaOptions options_;
    MetaLedger ledger_;
    bool ready_ = false;
    size_t attempted_ = 0;
    size_t applied_ = 0;
    MetaRestoreOutcome last_;
};

}  // namespace mgs
