// M6 v2 restore: pull files back from WebDAV and land them without ever
// overwriting anything.
//
// Safety model, in order of importance:
//   * off by default: with restore.enabled=false (or no restore section) the
//     engine is never constructed, so it sends no request, creates no
//     directory and writes no file;
//   * dry run by default: restore.dry_run=true (the default) only decides the
//     landing path and appends it to restore_ledger.jsonl; nothing is created
//     on the media volumes;
//   * two possible landings, one rule: a relative path under DCIM/, Pictures/
//     or Movies/ goes back to <storage>/<rel> only when the operator asked for
//     restore.mode=album AND restore.allow_album=true; every other path (and
//     every path in test/mirror mode) goes to the HIDDEN
//     <storage>/DCIM/.mgs-mirror/<rel> (never a visible DCIM/MiGallerySync, which
//     the MIUI scanner would publish as a second album of duplicates);
//   * never overwrite: an existing target with the same size is skipped, an
//     existing target with a different size is a conflict - the album copy is
//     left untouched and the mirror copy is written instead (or skipped when
//     that one exists too). restore.overwrite is ignored;
//   * every byte is verified: Content-Length when advertised, SHA-256 against
//     the journal when a digest exists for the relative path;
//   * a partial download only ever exists as <name>.part-<pid> and is removed
//     on every failure path;
//   * restore_ledger.jsonl (0600, append-only) explains every landing decision
//     (remote_rel, local_path, size, sha256, mtime, action, conflict).
//
// Everything is dependency-injected (RestoreDav / RestoreFs / JournalHash /
// RestoreSleeper) so host tests drive every branch without a socket, a real
// filesystem or a real clock.
#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <string>
#include <utility>
#include <vector>

#include "dav.h"
#include "guard.h"
#include "meta_snapshot.h"

namespace mgs {

namespace preview {
class PreviewMirror;
}

// Contract limits.
constexpr int kRestoreMaxDepth = 16;
constexpr int kRestoreMaxRemoteFiles = 2000;
constexpr int64_t kRestoreMaxFileBytes = 2LL * 1024 * 1024 * 1024;  // 2 GiB
constexpr int64_t kRestoreSpaceSlackBytes = 64LL * 1024 * 1024;     // 64 MiB
constexpr int kRestoreRetries = 3;
// /status reports at most this many restored paths per run; the App only needs
// the recent ones to call MediaScannerConnection.
constexpr size_t kRestoreMaxStatusPaths = 32;

// 1 -> 30 s, 2 -> 2 min, 3 -> 10 min (0 for out-of-range input).
int64_t restore_retry_delay_ms(int retry);

// One entry of a Depth:1 multistatus response.
struct RestoreEntry {
    std::string rel;   // decoded path relative to the requested collection
    int64_t size = -1; // DAV:getcontentlength, -1 when absent
    bool collection = false;
    // t15: validators used to notice a remote change without downloading the
    // resource again (ETag preferred, Last-Modified fallback). Empty when the
    // server did not send the property.
    std::string etag;
    std::string last_modified;
};

// Parses every <response> of a Depth:1 multistatus for the collection
// base_path (decoded, e.g. "/MiGallerySync/DCIM"). Entries outside base_path,
// the collection itself and unparsable responses are dropped. Never throws.
bool parse_restore_entries(const std::string& xml, const std::string& base_path,
                           std::vector<RestoreEntry>* out, std::string* err);

// True when rel is safe to join below a root: non-empty, relative, no "."/".."
// component, no backslash, no NUL/CR/LF or other control byte, no trailing '/'.
bool restore_rel_safe(const std::string& rel);

// F4: true when any '/'-separated component of rel is a dot-prefixed name. This
// is the hidden-entry rule for remote enumeration: .mgs-previews (P2.9 cloud
// previews), .mgs-hashes/.mgs-meta sidecars and OS droppings such as .DS_Store
// are never media, so RestoreEngine::enumerate and DownloadQueue::enumerate
// skip them - a hidden collection is never descended into and a hidden file is
// never queued. The special "." and ".." components are not hidden names: they
// stay on restore_rel_safe()'s bad_path branch. Only enumeration is filtered:
// preview_only's direct GET of <root>/.mgs-previews/<rel> does not consult this
// function and keeps working.
bool restore_is_hidden_rel(const std::string& rel);

// root + "/" + rel after restore_rel_safe. False for an unsafe rel or root.
bool restore_local_path(const std::string& root, const std::string& rel, std::string* out);

// True when rel is a relative path below one of the three album directories
// that may be mapped back to primary storage: DCIM/, Pictures/, Movies/.
// The check is on whole components ("DCIMx/" and "DCIM" are not album paths).
bool restore_album_rel(const std::string& rel);

// Decides where rel lands and returns the joined absolute path.
//   album_allowed && restore_album_rel(rel) -> album_root/<rel>, landing=Album
//   otherwise                               -> mirror_root/<rel>, landing=Mirror
// False for an unsafe rel or an empty root. Callers pass mirror_root=the mirror
// directory (<storage>/DCIM/.mgs-mirror) and album_root=<storage>.
bool restore_landing_path(const std::string& mirror_root, const std::string& album_root,
                          const std::string& rel, bool album_allowed, std::string* out,
                          RestoreLanding* landing);

// "test" | "mirror" | "album" (log/ledger spelling of a landing).
const char* restore_landing_name(RestoreLanding landing);

// Landing the guard's configuration asks for. Mode::RestoreTest always yields
// Test (the mirror only), whatever restore.mode says; Mode::RestoreDcim honours
// restore.mode. Any other mode yields Test.
RestoreLanding restore_landing_mode(const GuardState& guard);

// True only when the run may write below the album root: Mode::RestoreDcim,
// restore.mode=album (or the legacy "dcim") and restore.allow_album=true.
bool restore_album_mapping(const GuardState& guard);

// Mirror root for a restore mode: <storage>/DCIM/.mgs-mirror. "" when the
// guard's mode is not a restore mode. Album landings are derived per file by
// restore_landing_path(); this root is always the mirror.
std::string restore_local_root(const GuardState& guard, const std::string& storage_root);

// True only when the guard allows a restore run: a restore mode, a valid
// config, no SAFE_LOCK/CRASH, restore.enabled=true and, when the effective
// landing is Album, restore.allow_album=true.
bool restore_start_allowed(const GuardState& guard);

// Short, log-safe identifier for a relative path (SHA-256 prefix, 8 hex).
std::string restore_path_hash(const std::string& rel);

// One locally written file, surfaced through /status so the App can index it
// with MediaScannerConnection.scanFile().
struct RestoreItem {
    std::string path;       // device-local absolute path
    std::string path_hash;  // SHA-256(remote rel) first 8 hex
    int64_t size = 0;
    int64_t at = 0;         // unix seconds
};

struct RestoreConfig {
    std::string data_dir;
    std::string storage_root = "/storage/emulated/0";
    std::string base_url;                  // "https://host[:port]" (no trailing '/')
    std::string remote_root = "/MiGallerySync";
    std::string local_root;                // mirror root, resolved by restore_local_root()
    std::string album_root;                // "" -> storage_root
    RestoreLanding landing = RestoreLanding::Test;  // configured intent (logs/ledger)
    bool album_allowed = false;            // may write below album_root
    bool dry_run = false;                  // decide + ledger only, no media writes
    int max_files = 50;                    // 0 = unlimited
    int64_t max_bytes = 0;                 // 0 = unlimited
    std::string part_tag = "0";            // ".part-<pid>" suffix
    dav::Options dav_options;
    // Optional remote metadata pass for a newly verified original. The mutable
    // local digest survives metadata-only retries after a partial EXIF rewrite.
    using ApplyMetadata = std::function<bool(const std::string& rel, const std::string& local,
                                             int64_t size, const std::string& raw_sha,
                                             std::string* local_sha)>;
    ApplyMetadata apply_metadata;
};

struct RestoreStats {
    int listed = 0;    // files found remotely
    int restored = 0;
    int skipped = 0;   // already present (same size) or lost a rename race
    int conflicts = 0; // existing target with a different size, never overwritten
    int planned = 0;   // dry_run landings recorded, no bytes written
    int failed = 0;
    int64_t bytes = 0; // body bytes written for restored files
    bool stopped = false;   // SAFE_LOCK appeared or the cancel flag was set
    bool nospace = false;   // not enough free space, nothing was downloaded
    bool depth_limit = false;
    bool file_limit = false;
    bool dry_run = false;
    std::string err;        // first fatal configuration/transport problem
    // Most recent first, at most kRestoreMaxStatusPaths entries.
    std::vector<RestoreItem> items;
};

// Why a download failed, in log-safe terms. code is a short token such as
// "timeout", "http_403", "InsecureRedirect", "RedirectLoop", "TooManyRedirects"
// or "CrossHostRedirect"; redirect_host is the raw host of the last cross-host
// hop ("" when the failure was not redirect related) and must be masked with
// dav::mask_host() before logging.
struct RestoreDownloadError {
    std::string code;
    std::string redirect_host;
    int redirects = 0;
    bool auth_stripped = false;
    bool back_to_origin = false;
};

// Remote side (injectable for host tests).
class RestoreDav {
  public:
    virtual ~RestoreDav() = default;
    // PROPFIND Depth:1 on the collection. False with a short code ("timeout",
    // "http_500", "bad_response") when the listing failed.
    virtual bool list(const dav::Url& url, std::string* xml, std::string* code) = 0;
    // GET the resource into fd (opened by the caller). False with a short code
    // and, for redirect failures, the target host that was refused or followed.
    virtual bool download(const dav::Url& url, int fd, int64_t* written, std::string* sha256,
                          RestoreDownloadError* err) = 0;
};
RestoreDav* make_restore_dav(const dav::Options& options, const std::string& user,
                             const std::string& pass);

// Local side (injectable for host tests). Implementations must never follow a
// symlink, truncate an existing file or create the final name directly.
class RestoreFs {
  public:
    virtual ~RestoreFs() = default;
    virtual bool exists(const std::string& path) = 0;      // lstat success
    virtual bool is_symlink(const std::string& path) = 0;  // lstat S_ISLNK
    // Size and mtime (unix seconds) of an existing regular file; false when the
    // path is missing, a symlink or not a regular file.
    virtual bool stat_file(const std::string& path, int64_t* size, int64_t* mtime) = 0;
    virtual bool mkdir_p(const std::string& path, std::string* err) = 0;  // 0700
    virtual int open_part(const std::string& path, std::string* err) = 0;  // O_EXCL
    virtual bool write_all(int fd, const void* data, size_t len) = 0;
    virtual bool fsync(int fd) = 0;
    virtual void close_fd(int fd) = 0;
    // rename() but refuses to replace an existing target (lstat first).
    virtual bool rename_no_clobber(const std::string& from, const std::string& to) = 0;
    // Truncates to 0 and rewinds, so a retried download starts clean.
    virtual bool truncate_fd(int fd) = 0;
    virtual bool unlink(const std::string& path) = 0;
    virtual bool free_bytes(const std::string& path, int64_t* out) = 0;
    // Appends one already-terminated line to path (O_APPEND|O_CREAT|O_CLOEXEC,
    // 0600). Used for restore_ledger.jsonl only.
    virtual bool append_line(const std::string& path, const std::string& line) = 0;
};
RestoreFs* posix_restore_fs();

// Journal digests (M1 journal v1 has no sha256 field; the lookup simply misses
// then, and a later journal format that adds "sha256" is picked up here).
class JournalHash {
  public:
    // Reads <data_dir>/journal.log once. A missing/unreadable file is not an
    // error: lookup() then misses and the length check alone is used.
    bool load(const std::string& data_dir);
    bool lookup(const std::string& rel, std::string* sha) const;
    size_t size() const { return entries_.size(); }

  private:
    std::vector<std::pair<std::string, std::string>> entries_;
};

struct RestoreSleeper {
    virtual ~RestoreSleeper() = default;
    virtual void sleep_ms(int64_t ms) = 0;
};
RestoreSleeper* system_restore_sleeper();

class RestoreEngine {
  public:
    // meta_hook == nullptr installs the default P0.5 hook, which stays inert
    // until <data_dir>/meta_snapshot.json enables restore write-back.
    RestoreEngine(RestoreConfig config, RestoreDav* dav, RestoreFs* fs, JournalHash* journal,
                  RestoreSleeper* sleeper, RestoreMetaHook* meta_hook = nullptr);
    RestoreStats run(std::atomic<bool>* cancel);
    void set_log(std::function<void(const std::string&)> log);
    // P2.9: land the cloud preview (<root>/.mgs-previews/<rel>) instead of the
    // original when one is mirrored. The caller injects this only for
    // restore.preview_only runs; nullptr (the default) keeps the plain download.
    void set_preview_mirror(preview::PreviewMirror* mirror) { mirror_ = mirror; }

  private:
    struct Target {
        std::string rel;
        int64_t size = -1;
    };
    // Where one remote file would land and what the landing decision is.
    struct Plan {
        Target target;
        std::string local;
        RestoreLanding landing = RestoreLanding::Mirror;
        std::string root;          // root the local path was joined below
        bool skip = false;         // decided without downloading
        bool conflict = false;     // an existing target has a different size
        std::string reason;        // skip/conflict reason for log + ledger
        int64_t local_size = -1;   // size of the existing target, -1 when absent
        int64_t local_mtime = 0;
    };
    bool make_url(const std::string& rel, dav::Url* out, std::string* err) const;
    bool enumerate(std::vector<Target>* out, RestoreStats* stats, std::atomic<bool>* cancel);
    bool plan_one(const Target& target, const std::string& album_root, Plan* plan,
                  RestoreStats* stats);
    bool restore_one(const Plan& plan, RestoreStats* stats, std::atomic<bool>* cancel);
    bool parents_safe(const std::string& root, const std::string& rel);
    bool safe_lock_present();
    bool list_with_retries(const dav::Url& url, std::string* xml, std::string* code);
    bool download_with_retries(const dav::Url& url, int fd, int64_t* written, std::string* sha,
                               RestoreDownloadError* err);
    void record(const Plan& plan, const char* action, const char* conflict, int64_t size,
                const std::string& sha, int64_t mtime, const std::string& reason);
    void log(const std::string& line);

    RestoreConfig config_;
    RestoreDav* dav_ = nullptr;
    RestoreFs* fs_ = nullptr;
    JournalHash* journal_ = nullptr;
    RestoreSleeper* sleeper_ = nullptr;
    std::function<void(const std::string&)> log_;
    dav::Url base_;
    bool base_ok_ = false;
    bool ledger_failed_ = false;  // restore_ledger_fail is logged once
    // P0.5: EXIF/mtime write-back after a landing. An injected hook wins; the
    // default one reads its own config and never fails a restore.
    RestoreMetaHook* meta_hook_ = nullptr;
    MetaRestoreHook meta_default_;
    // P2.9 cloud preview mirror (borrowed, may be null).
    preview::PreviewMirror* mirror_ = nullptr;
};

}  // namespace mgs
