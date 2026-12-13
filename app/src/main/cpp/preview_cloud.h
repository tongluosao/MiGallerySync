// Cloud .mgs-previews mirror: the two-way traffic saver of P2.9.
//
// The slim engine turns an original into a 2560px preview on the device. With
// slim.upload_preview the same bytes also live under <root>/.mgs-previews/<rel>
// on the WebDAV server, so a new phone that only wants previews can GET them
// directly instead of pulling the original and re-encoding it locally.
//
// Everything here is plain WebDAV: MKCOL the hidden parent collection, PUT the
// preview, GET it back. A missing preview (404) is a normal Miss, never an
// error: the caller falls back to the original image path.
#ifndef MGSNATIVE_PREVIEW_CLOUD_H
#define MGSNATIVE_PREVIEW_CLOUD_H

#include <cstdint>
#include <string>

#include "dav.h"

namespace mgs::preview {

// One WebDAV endpoint plus the hidden collection root used for previews.
struct DavMirrorOptions {
    dav::Options dav_options;
    std::string base_url;     // http://host:port
    std::string remote_root;  // remote folder below base_url, "" or "/x/y"
    std::string user;
    std::string pass;
    std::string part_tag = "0";  // staging suffix: ".mgs-preview-part-<tag>"
};

// <base>/<root>/.mgs-previews/<rel>. False when rel is unsafe or the base is bad.
bool preview_url(const DavMirrorOptions& options, const std::string& rel, dav::Url* out,
                 std::string* err);

// PUT one preview to <root>/.mgs-previews/<rel>, creating parents with MKCOL.
// Never throws; a failure only means "the mirror is stale", so callers log it.
bool put_preview(const DavMirrorOptions& options, const std::string& rel,
                 const std::string& local_path, int64_t size, std::string* reason);

// GET <root>/.mgs-previews/<rel> into dst_path. missing=true on 404/410, which is
// the ordinary "not mirrored yet" case.
bool get_preview(const DavMirrorOptions& options, const std::string& rel,
                 const std::string& dst_path, bool* missing, int64_t* written,
                 std::string* sha256, std::string* reason);

// One "land the cloud preview here" request.
struct PreviewMirrorRequest {
    std::string rel;        // remote relative path, used as the ledger remote_rel
    std::string local_abs;  // destination path on this device
    int64_t orig_size = 0;  // original size when known, else 0
    int64_t orig_mtime = 0; // restored mtime, else 0
    int64_t now_s = 0;
};

struct PreviewMirrorResult {
    int64_t preview_size = 0;
    std::string preview_sha256;
    std::string reason;
};

// A preview mirror answers one question: can this path be materialised straight
// from the cloud preview instead of downloading the original?
class PreviewMirror {
  public:
    enum class Outcome {
        Landed,   // preview is on disk, ledger updated, bytes saved
        Missing,  // no cloud preview for this rel: fall back to the original
        Error,    // mirror attempt failed: fall back to the original
    };
    virtual ~PreviewMirror() = default;
    virtual Outcome land(const PreviewMirrorRequest& request, PreviewMirrorResult* out) = 0;
};

// Downloads the cloud preview into local_abs via a staging file, verifies it
// against the local slim ledger when an entry exists, records it as Slimmed and
// only then renames it into place.
class DavPreviewMirror final : public PreviewMirror {
  public:
    DavPreviewMirror(DavMirrorOptions options, std::string data_dir);
    Outcome land(const PreviewMirrorRequest& request, PreviewMirrorResult* out) override;

  private:
    DavMirrorOptions options_;
    std::string data_dir_;
};

}  // namespace mgs::preview

#endif  // MGSNATIVE_PREVIEW_CLOUD_H
