// P2.8 native slim engine (see docs/OS-PARITY-PLAN.md P2.8).
//
// The engine never re-implements Mi Gallery's own Rust slim (H2 stays intact):
// it only optimises the module's *uploaded* originals, in place, after the
// remote WebDAV copy was verified, and it records every replacement in an
// append-only ledger so the upload queue can never push the small preview back
// over the cloud original.
//
// Safety model:
//   * candidacy needs an uploaded original whose remote copy matches (PROPFIND
//     Depth:0 size, plus the digest when the server exposes one) - a photo that
//     was never uploaded, or whose cloud copy diverged, is skipped; HEAD alone is
//     not used because it cannot report a size (see slim_remote_size);
//   * the preview's pixels come from a SlimPreviewMaker seam (this code runs
//     inside the gallery process and must not touch JNI, so it has no codec of
//     its own); the engine transplants the original's EXIF and ICC profiles
//     itself and verifies DateTimeOriginal/GPS/Orientation survived;
//   * the replacement goes through a staging file + fsync + atomic rename, so an
//     interrupted run leaves the original readable;
//   * dry-run touches nothing at all: no staging file, no ledger line;
//   * the ledger (slim_ledger.jsonl) is the only state: queue.cpp consults it by
//     path, preview and size, and skips the preview instead of uploading it.
#pragma once

#include <atomic>
#include <cstdint>
#include <string>
#include <vector>

#include "slim_ledger.h"

namespace mgs {
namespace slim {

constexpr int64_t kSlimDefaultMinBytes = 4LL * 1024 * 1024;  // 4 MiB
constexpr int kSlimDefaultMinAgeDays = 7;
constexpr int kSlimDefaultMaxFiles = 50;
constexpr int64_t kSlimDefaultMaxBytes = 256LL * 1024 * 1024;
constexpr int kSlimDefaultPreviewMaxEdge = 2560;
constexpr int kSlimDefaultPreviewQuality = 84;
constexpr int64_t kSlimMinPreviewBytes = 8 * 1024;   // a preview below this is junk
constexpr int kSlimMaxPreviewEdge = 4096;
constexpr int kSlimMinReclaimPercent = 10;          // must actually shrink the file
constexpr int64_t kSlimMinFreeBytes = 32LL * 1024 * 1024;
constexpr int kSlimMaxDepth = 8;
constexpr size_t kSlimMaxStatusItems = 40;
constexpr size_t kSlimMaxAlbumPrefixes = 32;

struct SlimConfig {
    std::string data_dir;
    std::string storage_root;  // absolute media root (the upload root)
    std::string base_url;
    std::string remote_root;
    bool enabled = false;
    bool dry_run = false;
    int min_age_days = kSlimDefaultMinAgeDays;
    int64_t min_bytes = kSlimDefaultMinBytes;
    // Absolute album prefixes (usually storage_root + "/DCIM/Camera"); empty
    // means every album under storage_root unless scope_empty is set (the
    // album picker selected nothing, so slim must not widen to the whole root).
    std::vector<std::string> albums;
    bool scope_empty = false;
    int max_files = kSlimDefaultMaxFiles;
    int64_t max_bytes = kSlimDefaultMaxBytes;
    int preview_max_edge = kSlimDefaultPreviewMaxEdge;
    int preview_quality = kSlimDefaultPreviewQuality;
    // P2.9: mirror the freshly made preview to <root>/.mgs-previews/<rel>. On by
    // default; a failed mirror is a warning, never a slim failure.
    bool upload_preview = true;
};

// Pixel encoder seam. The module App stages a metadata-complete preview next to
// the original and this seam adopts it; host tests inject a deterministic maker,
// so every safety path is exercised without a device codec.
class SlimPreviewMaker {
  public:
    virtual ~SlimPreviewMaker() = default;
    // Writes a preview of src_path (a full original) to dst_path (a fresh path in
    // the same directory). Returns false with a short reason on failure.
    virtual bool make(const std::string& src_path, const std::string& dst_path, int max_edge,
                      int quality, std::string* reason) = 0;
    // Cheap preflight used by the real (non-dry-run) walk so a candidate whose
    // preview is not staged does not pay PROPFIND + full-original SHA-256 only
    // to be rejected by make(). Staged makers return false for photos this
    // batch did not prepare; real encoders keep the default true.
    virtual bool available(const std::string& src_path, std::string* reason) {
        (void)src_path;
        if (reason != nullptr) reason->clear();
        return true;
    }
};

struct SlimRemoteInfo {
    bool exists = false;
    int64_t size = 0;
    // Hex digest when the server exposes one (ETag/digest), empty otherwise.
    std::string sha256;
};

// Remote side of the check: HEAD for verification, GET for a full original.
class SlimRemote {
  public:
    virtual ~SlimRemote() = default;
    virtual bool head(const std::string& rel_path, SlimRemoteInfo* info, std::string* reason) = 0;
    // Required before a real replacement if head() has no current digest.
    virtual bool original_digest(const std::string&, int64_t, std::string*, std::string*) {
        return false;
    }
    // Downloads rel_path to dst_path (a fresh path), returning the byte count and
    // the digest the engine must compare against the ledger.
    virtual bool get(const std::string& rel_path, const std::string& dst_path, int64_t* written,
                     std::string* sha256, std::string* reason) = 0;
    // P2.9 cloud preview mirror. Both have defaults so a remote that only knows
    // originals (and every existing fake) keeps compiling and behaving as before.
    // put_preview uploads a finished preview to <root>/.mgs-previews/<rel>.
    virtual bool put_preview(const std::string& rel_path, const std::string& local_path,
                             int64_t size, std::string* reason) {
        (void)rel_path;
        (void)local_path;
        (void)size;
        if (reason != nullptr) *reason = "preview_unsupported";
        return false;
    }
    // get_preview downloads that preview; missing=true means "not mirrored yet".
    virtual bool get_preview(const std::string& rel_path, const std::string& dst_path, bool* missing,
                             int64_t* written, std::string* sha256, std::string* reason) {
        (void)rel_path;
        (void)dst_path;
        if (missing != nullptr) *missing = false;
        if (written != nullptr) *written = 0;
        if (sha256 != nullptr) sha256->clear();
        if (reason != nullptr) *reason = "preview_unsupported";
        return false;
    }
};

struct SlimItemView {
    std::string path_hash;  // 8 hex chars; the path itself never leaves the device
    std::string state;      // planned|slimmed|skipped|failed|restored|preview_restored
    int64_t orig_size = 0;
    int64_t preview_size = 0;
    int64_t saved = 0;
    std::string reason;
    int64_t updated_at = 0;
};

struct SlimStats {
    bool enabled = false;
    bool dry_run = false;
    std::string state = "idle";  // idle|running|done|cancelled|failed|disabled
    int scanned = 0;
    int candidates = 0;
    int planned = 0;
    int slimmed = 0;
    int skipped = 0;
    int failed = 0;
    int restored = 0;
    // P2.9 cloud preview mirror: uploaded previews, failed mirror PUTs (warnings)
    // and restores that landed straight from the cloud preview instead of the
    // original.
    int preview_uploaded = 0;
    int preview_failed = 0;
    int preview_mirrored = 0;
    std::string preview_warn;
    int64_t bytes_before = 0;
    int64_t bytes_after = 0;
    int64_t reclaimed = 0;
    int64_t updated_at = 0;
    std::string err;
    std::vector<SlimItemView> items;
};

std::string slim_status_json(const SlimStats& stats);
// FNV-1a over the absolute path, 8 lower-case hex chars.
std::string slim_path_hash(const std::string& path);

// Remote size of an already-uploaded original. DAV:getcontentlength from a
// PROPFIND Depth:0 answer is authoritative; dav::head_request never fills
// Result::content_length (dav.h documents it as propfind-only), so a server that
// omits the property is asked for its HEAD Content-Length header instead.
// Returns -1 when neither reports a usable size: the caller must fail closed
// rather than treat the file as "matches".
int64_t slim_remote_size(int64_t propfind_content_length, const std::string& head_content_length);

// What a WebDAV status means for the "is this original uploaded?" question.
// dav::request() reports every non-2xx as Error::HttpStatus, so the caller must
// classify the status itself: a 404 is an ordinary "not uploaded" skip, not a
// failure (a missing original is the common case on a fresh install).
enum class RemoteStatus { Usable, Missing, Error };
RemoteStatus classify_remote_status(int status);

// One optimisation pass over storage_root (or the album whitelist).
SlimStats slim_run(const SlimConfig& config, SlimRemote* remote, SlimPreviewMaker* maker,
                   std::atomic<bool>* cancel, int64_t now_s);

// Full-original restore of one already-slimmed path (downloads the cloud copy,
// verifies orig_sha256, renames it into place). Also used by restore.cpp.
bool slim_restore_original(const SlimConfig& config, SlimRemote* remote,
                           const std::string& abs_path, int64_t now_s, std::string* err);
// Same for every slimmed entry under an album prefix.
int slim_restore_album(const SlimConfig& config, SlimRemote* remote,
                       const std::string& album_prefix, std::atomic<bool>* cancel, int64_t now_s,
                       SlimStats* stats);

// Reverse slim at landing time (restore.preview_only): the caller has just
// downloaded and SHA-verified the cloud original at abs_path; this replaces that
// file in place with the HD preview (EXIF/ICC/date preserved, ledger SLIMMED with
// reason preview_restore) so a restore costs a preview, not the original. Returns
// true only when the file was actually replaced; reason is a short code.
bool slim_preview_restore(const SlimConfig& config, SlimPreviewMaker* maker,
                          const std::string& abs_path, const std::string& rel, int64_t now_s,
                          LedgerEntry* out, std::string* reason, const std::string& expected_sha = {});

// Reverse slim: land only the lightweight preview at the original path (EXIF and
// directory preserved) and keep the entry marked SLIMMED, for every slimmed
// entry whose local file is gone (fresh install / restore path).
SlimStats slim_restore_previews(const SlimConfig& config, SlimRemote* remote,
                                SlimPreviewMaker* maker, std::atomic<bool>* cancel, int64_t now_s,
                                const std::string& album_prefix);

}  // namespace slim
}  // namespace mgs
