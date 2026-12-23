// M1 read-only media scanner.
//
// Walks the configured roots with opendir/readdir/lstat only: media content is
// never opened, hashed or written. Candidate files are collected in a first
// pass, then re-stated after a stability delay; only files whose size and
// mtime did not move are handed to the journal.
#pragma once

#include "capture_guard.h"
#include <atomic>
#include <cstdint>
#include <functional>
#include <string>
#include <vector>

namespace mgs {

struct PathStat {
    enum class Kind { Missing, Dir, File, Other };
    Kind kind = Kind::Missing;
    int64_t size = 0;
    int64_t mtime = 0;
    FileRevision revision{};
};

// Filesystem access used by the scanner. The interface exists so host tests can
// replace the clock/sleep and mutate a file between the two stat passes.
class FsOps {
  public:
    virtual ~FsOps() = default;
    // Directory entry names, excluding "." and "..". False + err on failure.
    virtual bool list_dir(const std::string& abs, std::vector<std::string>* names, std::string* err) = 0;
    // lstat semantics: a symlink reports Kind::Other and is never followed.
    virtual PathStat stat_path(const std::string& abs) = 0;
    virtual void sleep_ms(int64_t ms) = 0;
    virtual int64_t mono_ms() = 0;  // monotonic clock, milliseconds
};

// Production implementation (opendir/readdir/lstat, steady_clock, sleep_for).
FsOps* posix_fs_ops();

struct ScanConfig {
    // Journal paths are relative to this root (the storage root).
    std::string storage_root = "/storage/emulated/0";
    // Absolute scan roots. Empty means DCIM/Pictures/Movies under storage_root,
    // unless roots_explicit is true: then an empty list means "scan nothing"
    // (the album picker saved an explicit empty selection).
    std::vector<std::string> roots;
    bool roots_explicit = false;
    // Relative directory paths ("MIUI/Gallery/cloud") or bare component names
    // (".thumbnails", "recycle"). Empty means the default exclusion list.
    std::vector<std::string> excludes;
    int64_t stability_ms = 2000;
    int64_t camera_quiet_ms = 0;
    int64_t budget_ms = 10 * 60 * 1000;
    // Upper bound per run; a full 13k-item library still fits one pass.
    int max_new_files = 20000;
    int max_depth = 32;
    int64_t max_file_bytes = 0;
    // Optional M3 hook: called after a journal add record was written, with the
    // relative path and the stable size/mtime. Empty by default (no behaviour
    // change for M1/dry runs).
    std::function<void(const std::string& rel, int64_t size, int64_t mtime)> on_queued;
    // Upload scans use queue state, never a discovery record, as proof of admission.
    using Admission = std::function<bool(const std::string&, int64_t, int64_t)>;
    Admission known;
    Admission enqueue;
    // Optional origin exclusion: called before the candidate limit and
    // the journal lookup/add. True means "already handled by this module
    // (downloaded/restored/slimmed bytes)": count skipped_origin and stop.
    // Must not perform writes or change queue/journal state.
    std::function<bool(const std::string& abs, int64_t size, int64_t mtime)> skip_local;
};

struct ScanStats {
    int64_t revisit_ms = 0;
    int dirs = 0;             // directories visited (including roots)
    int files = 0;            // regular files seen
    int candidates = 0;       // files that passed the first-pass filters
    int queued = 0;           // add records appended to the journal
    int skipped_ext = 0;      // extension not in the media list (or *.part)
    int skipped_zero = 0;     // zero-byte file
    int skipped_unstable = 0; // size/mtime changed between the two stats
    int skipped_dup = 0;      // already in the journal (path+size+mtime)
    int skipped_excluded = 0; // hidden name or excluded directory
    int skipped_origin = 0;   // origin::skip_local matched (module-downloaded/slim)
    int errors = 0;           // unreadable directory, journal write failure
    bool budget_hit = false;  // stopped at budget_ms / max_new_files
    bool cancelled = false;   // stopped because the cancel flag was set
};

class Journal;

class Scanner {
  public:
    // journal may be null (dry run); nothing is written in that case.
    Scanner(FsOps* fs, ScanConfig config, Journal* journal);
    ScanStats run(std::atomic<bool>* cancel);
    // Config after defaults are applied; valid for the lifetime of the scanner.
    const ScanConfig& effective_config() const { return config_; }
    static bool has_media_extension(const std::string& name);

  private:
    struct Candidate {
        std::string abs;
        std::string rel;
        int64_t size = 0;
        int64_t mtime = 0;
        FileRevision revision{};
    };

    void walk(const std::string& abs, const std::string& rel, int depth, int64_t started_ms,
              ScanStats* stats, std::atomic<bool>* cancel, std::vector<Candidate>* out);
    bool excluded(const std::string& rel) const;
    bool over_budget(int64_t started_ms) const;
    void apply_defaults();

    FsOps* fs_;
    ScanConfig config_;
    Journal* journal_;
};

}  // namespace mgs
