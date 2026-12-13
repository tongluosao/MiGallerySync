// P2.9 upload-side guard: never push Xiaomi's own slim preview to WebDAV.
//
// OS4 Gallery can replace a local photo with its low-resolution preview while
// the cloud row still describes the full original. Uploading those bytes would
// overwrite the cloud original with a thumbnail, which is unrecoverable, so the
// upload queue asks this module before every PUT.
//
// The decision is made from the *gallery* database and only ever from a private
// snapshot copy of it (see ro_snapshot.h): the live gallery.db is opened by
// libmisqlite3 inside the gallery process and mmapping it from a second SQLite
// implementation is what produced the H4 BUS_ADRERR crash. Nothing in this
// module writes: the SQL is a single SELECT, executed with
// SQLITE_OPEN_READONLY against <data_dir>/ro_snap/gallery.db.snap.
//
// Fail-open by design: a missing DB, a schema change or an unreadable row means
// "cannot prove it is a preview", which keeps the upload. Only a proven mismatch
// (or a row that only carries the file as thumbnailFile) skips it.
#pragma once

#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#include "ro_snapshot.h"

namespace mgs::preview {

// Hidden cloud directory that carries the 2560px HD previews (P2.9).
constexpr const char* kPreviewDirName = ".mgs-previews";

// True for a relative path that may be joined below a root: non-empty, no
// leading '/', no "."/".." component, no backslash, no control byte, no
// trailing '/'.
bool preview_rel_safe(const std::string& rel);

// "DCIM/Camera/a.jpg" -> ".mgs-previews/DCIM/Camera/a.jpg"; "" for an unsafe rel.
std::string preview_rel(const std::string& rel);

// True when rel already lives inside the hidden preview directory.
bool preview_rel_is_hidden(const std::string& rel);

// ---------------------------------------------------------------------------
// Mi native slim preview detection

// One cloud row as far as the upload guard needs it.
struct MiCloudRow {
    bool found = false;
    int64_t cloud_size = 0;          // cloud.size; 0 when the column was NULL/absent
    std::string local_file;          // cloud.localFile ("" when the row has none)
    std::string thumbnail_file;      // cloud.thumbnailFile
    bool matched_thumbnail = false;  // the row was found through thumbnailFile
};

// The one SELECT this module ever runs. column is "localFile" or
// "thumbnailFile"; the caller binds the path form to the single placeholder.
// A schema that lacks the column makes the statement fail, which the caller
// treats as a miss (fail-open).
std::string mi_cloud_sql(const std::string& column);

// Parses the first row of mi_cloud_sql(): size, localFile, thumbnailFile.
// A NULL cell is an empty string; an unparsable size leaves cloud_size at 0.
bool mi_cloud_row_parse(const std::string& size_text, const std::string& local_file,
                        const std::string& thumbnail_file, const std::string& matched_column,
                        MiCloudRow* out);

// The rule. True only when the local bytes are provably Xiaomi's slim preview:
//   * cloud.size > 0 and the local file is under 90% of it - a real original is
//     never 10% smaller than the asset the server holds; or
//   * the row only carries this path as thumbnailFile while localFile is empty,
//     i.e. Gallery moved the local representation to the preview.
// A row miss, an unknown (0) cloud size or disk_size <= 0 never blocks an upload.
bool mi_native_preview(const MiCloudRow& row, int64_t disk_size);

// ---------------------------------------------------------------------------
// Lookup seam

// Injectable read-only lookup so the host tests drive every branch without a
// device database. lookup() fills out; a "no such row" answer is still true.
class MiCloudDb {
  public:
    virtual ~MiCloudDb() = default;
    virtual bool lookup(const std::string& abs_path, const std::string& storage_root,
                        MiCloudRow* out, std::string* why) = 0;
};

// Production lookup: a private snapshot of gallery.db (ro_snapshot.h), queried
// by localFile and then by thumbnailFile for each path form the gallery stores.
class SnapshotMiCloudDb final : public MiCloudDb {
  public:
    // source_db defaults to the gallery cloud database.
    SnapshotMiCloudDb(std::string data_dir, std::string source_db = std::string());
    bool lookup(const std::string& abs_path, const std::string& storage_root, MiCloudRow* out,
                std::string* why) override;

    const std::string& snapshot_path() const { return cache_.state.db_path; }
    std::string last_error() const;

  private:
    mutable std::mutex mu_;
    SnapshotCache cache_;
    SnapshotPolicy policy_;
    std::string last_error_;
};

// The queue-facing guard: enabled flag + seam + counters.
class MiPreviewGuard {
  public:
    MiPreviewGuard(bool enabled, MiCloudDb* db, std::string storage_root);

    bool enabled() const { return enabled_; }
    // "" when the upload may proceed, "mi_native_preview" when it must be
    // skipped. Never throws and never writes.
    const char* check(const std::string& abs_path, int64_t disk_size);

    int checks() const;
    int skips() const;
    int misses() const;
    std::string last_error() const;

  private:
    const bool enabled_;
    MiCloudDb* const db_;
    const std::string storage_root_;
    mutable std::mutex mu_;
    int checks_ = 0;
    int skips_ = 0;
    int misses_ = 0;
    std::string last_error_;
};

}  // namespace mgs::preview
