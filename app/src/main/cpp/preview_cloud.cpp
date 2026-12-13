// Cloud .mgs-previews mirror (P2.9): see preview_cloud.h for the contract.
#include "preview_cloud.h"

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <string>

#include <fcntl.h>
#include <sys/stat.h>
#ifndef _WIN32
#include <unistd.h>
#else
#include <io.h>
#endif

#ifndef O_BINARY
#define O_BINARY 0
#endif
#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif

#include "exif_writer.h"
#include "meta_snapshot.h"
#include "preview_guard.h"
#include "slim_ledger.h"

namespace mgs::preview {
namespace {

// A 2560px HEIC preview stays far below this; anything bigger is not a preview
// and must never overwrite a restore target.
constexpr int64_t kMaxPreviewBytes = 64LL * 1024 * 1024;

void set_reason(std::string* reason, const std::string& text) {
    if (reason != nullptr) *reason = text;
}

std::string parent_path_of(const std::string& path) {
    std::string trimmed = path;
    while (trimmed.size() > 1 && trimmed.back() == '/') trimmed.pop_back();
    const size_t slash = trimmed.find_last_of('/');
    if (slash == std::string::npos || slash == 0) return "/";
    return trimmed.substr(0, slash);
}

bool stat_regular(const std::string& path, int64_t* size, int64_t* mtime) {
    struct stat st {};
    if (stat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) return false;
    if (size != nullptr) *size = static_cast<int64_t>(st.st_size);
    if (mtime != nullptr) *mtime = static_cast<int64_t>(st.st_mtime);
    return true;
}

bool fsync_path(const std::string& path) {
#ifdef _WIN32
    // _commit() rejects a read-only handle; the staging file is ours, so open it
    // read/write (same rule as slim_engine.cpp).
    const int fd = ::open(path.c_str(), O_RDWR | O_CLOEXEC | O_BINARY);
#else
    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
#endif
    if (fd < 0) return false;
#ifdef _WIN32
    const bool ok = ::_commit(fd) == 0;
#else
    const bool ok = ::fsync(fd) == 0;
#endif
    ::close(fd);
    return ok;
}

void unlink_if_exists(const std::string& path) {
    if (!path.empty()) ::unlink(path.c_str());
}

}  // namespace

bool preview_url(const DavMirrorOptions& options, const std::string& rel, dav::Url* out,
                 std::string* err) {
    if (out == nullptr) {
        set_reason(err, "bad_url");
        return false;
    }
    if (!preview_rel_safe(rel)) {
        set_reason(err, "bad_rel");
        return false;
    }
    if (options.base_url.empty()) {
        set_reason(err, "bad_url");
        return false;
    }
    std::string joined = options.base_url;
    while (!joined.empty() && joined.back() == '/') joined.pop_back();
    std::string root = options.remote_root;
    if (!root.empty() && root[0] != '/') root.insert(0, "/");
    while (root.size() > 1 && root.back() == '/') root.pop_back();
    joined += root;
    joined += "/";
    joined += kPreviewDirName;
    joined += "/";
    joined += dav::encode_path(rel);
    std::string why;
    if (!dav::parse_url(joined, out, &why)) {
        set_reason(err, why.empty() ? "bad_url" : why);
        return false;
    }
    if (!options.user.empty()) {
        out->has_userinfo = true;
        out->user = options.user;
        out->pass = options.pass;
    }
    return true;
}

bool put_preview(const DavMirrorOptions& options, const std::string& rel,
                 const std::string& local_path, int64_t size, std::string* reason) {
    if (local_path.empty()) {
        set_reason(reason, "bad_path");
        return false;
    }
    if (size <= 0) {
        set_reason(reason, "empty");
        return false;
    }
    dav::Url url;
    if (!preview_url(options, rel, &url, reason)) return false;
    // <root>/.mgs-previews/<dirs> may not exist yet: MKCOL the parent chain first,
    // otherwise WebDAV answers 409 Conflict for the PUT.
    dav::Url parent = url;
    parent.path = parent_path_of(url.path);
    parent.query.clear();
    const dav::Result ensured = dav::ensure_collection_path(parent, options.dav_options);
    if (ensured.error != dav::Error::Ok) {
        set_reason(reason, std::string("mkcol_") + dav::error_name(ensured.error));
        return false;
    }
    const int fd = ::open(local_path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        set_reason(reason, "io");
        return false;
    }
    dav::Result put = dav::put_file(url, fd, size, options.dav_options);
    ::close(fd);
    // dav reports every non-2xx as Error::HttpStatus, so the status is the only
    // signal that says "your parent collection is missing".
    if (put.status == 404 || put.status == 409) {
        // RFC 4918 §9.7.1 again, one level deeper: the MKCOL above can be a
        // no-op on a server that answers 405 for an existing collection, and a
        // collection can disappear between the MKCOL and the PUT. Rebuild the
        // parent chain once and retry with a freshly opened descriptor (the
        // previous one is positioned at EOF after the failed body send).
        const dav::Result again = dav::ensure_collection_path(parent, options.dav_options);
        if (again.error == dav::Error::Ok) {
            const int retry_fd = ::open(local_path.c_str(), O_RDONLY | O_CLOEXEC);
            if (retry_fd >= 0) {
                put = dav::put_file(url, retry_fd, size, options.dav_options);
                ::close(retry_fd);
            }
        }
    }
    if (put.error != dav::Error::Ok || put.status < 200 || put.status >= 300) {
        // Keep the HTTP status whenever the server answered at all: "http_409"
        // is diagnosable, "HttpStatus" is not.
        if (put.status != 0) {
            set_reason(reason, "http_" + std::to_string(put.status));
        } else {
            set_reason(reason, put.error != dav::Error::Ok
                                       ? std::string(dav::error_name(put.error))
                                       : "http_0");
        }
        return false;
    }
    return true;
}

bool get_preview(const DavMirrorOptions& options, const std::string& rel,
                 const std::string& dst_path, bool* missing, int64_t* written,
                 std::string* sha256, std::string* reason) {
    if (missing != nullptr) *missing = false;
    if (dst_path.empty()) {
        set_reason(reason, "bad_path");
        return false;
    }
    dav::Url url;
    if (!preview_url(options, rel, &url, reason)) return false;
    const int fd = ::open(dst_path.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (fd < 0) {
        set_reason(reason, "io");
        return false;
    }
    const dav::Result result = dav::get_to_fd(url, fd, options.dav_options, kMaxPreviewBytes);
    ::close(fd);
    if (result.error != dav::Error::Ok || result.status < 200 || result.status >= 300) {
        unlink_if_exists(dst_path);
        if (result.status == 404 || result.status == 410) {
            if (missing != nullptr) *missing = true;
            set_reason(reason, "missing");
            return false;
        }
        set_reason(reason, result.error != dav::Error::Ok
                               ? std::string(dav::error_name(result.error))
                               : ("http_" + std::to_string(result.status)));
        return false;
    }
    int64_t size = 0;
    if (!stat_regular(dst_path, &size, nullptr) || size <= 0) {
        unlink_if_exists(dst_path);
        set_reason(reason, "empty");
        return false;
    }
    std::string hex;
    std::string why;
    if (!meta_sha256_file(dst_path, &hex, &why)) {
        unlink_if_exists(dst_path);
        set_reason(reason, "hash_io");
        return false;
    }
    if (written != nullptr) *written = size;
    if (sha256 != nullptr) *sha256 = hex;
    return true;
}

DavPreviewMirror::DavPreviewMirror(DavMirrorOptions options, std::string data_dir)
    : options_(std::move(options)), data_dir_(std::move(data_dir)) {}

PreviewMirror::Outcome DavPreviewMirror::land(const PreviewMirrorRequest& request,
                                              PreviewMirrorResult* out) {
    if (out != nullptr) *out = PreviewMirrorResult{};
    auto fail = [&](Outcome kind, const std::string& reason) {
        if (out != nullptr) out->reason = reason;
        return kind;
    };
    if (request.local_abs.empty() || !preview_rel_safe(request.rel)) {
        return fail(Outcome::Error, "bad_request");
    }
    // Never overwrite bytes the caller thinks are missing: the download paths only
    // call land() for a path that is not on disk yet.
    if (stat_regular(request.local_abs, nullptr, nullptr)) return fail(Outcome::Error, "dest_exists");
    const std::string staging = request.local_abs + ".mgs-preview-part-" + options_.part_tag;
    unlink_if_exists(staging);
    bool missing = false;
    int64_t written = 0;
    std::string sha;
    std::string why;
    if (!get_preview(options_, request.rel, staging, &missing, &written, &sha, &why)) {
        unlink_if_exists(staging);
        if (missing) return fail(Outcome::Missing, why.empty() ? "missing" : why);
        return fail(Outcome::Error, why.empty() ? "get_failed" : why);
    }
    // When this device tightened the original it already recorded the expected
    // preview digest: a cloud preview that does not match it is not ours.
    slim::LedgerIndex index;
    std::string ledger_err;
    const slim::LedgerEntry* entry = nullptr;
    if (index.load(data_dir_, &ledger_err)) {
        entry = index.find_rel(request.rel);
        if (entry == nullptr) entry = index.find_path(request.local_abs);
    }
    int64_t expect_size = 0;
    std::string expect_sha;
    if (entry != nullptr && entry->state == slim::SlimState::Slimmed) {
        expect_size = entry->preview_size;
        expect_sha = entry->preview_sha256;
    }
    if (expect_size > 0 && written != expect_size) {
        unlink_if_exists(staging);
        return fail(Outcome::Error, "size_mismatch");
    }
    if (!expect_sha.empty() && sha != expect_sha) {
        unlink_if_exists(staging);
        return fail(Outcome::Error, "sha_mismatch");
    }
    slim::LedgerEntry record;
    record.orig_path = request.local_abs;
    record.orig_sha256 = entry != nullptr ? entry->orig_sha256 : std::string();
    record.orig_size = request.orig_size > 0 ? request.orig_size
                                             : (entry != nullptr ? entry->orig_size : 0);
    record.orig_mtime = request.orig_mtime > 0 ? request.orig_mtime
                                               : (entry != nullptr ? entry->orig_mtime : 0);
    record.remote_rel = request.rel;
    record.preview_sha256 = sha;
    record.preview_size = written;
    record.state = slim::SlimState::Slimmed;
    record.ts = request.now_s > 0 ? request.now_s : (entry != nullptr ? entry->ts : 0);
    record.reason = "preview_mirror";
    std::string append_err;
    if (!slim::ledger_append(data_dir_, record, &append_err)) {
        unlink_if_exists(staging);
        return fail(Outcome::Error, append_err.empty() ? "ledger" : ("ledger_" + append_err));
    }
    const bool synced = fsync_path(staging);
    const bool renamed = synced && std::rename(staging.c_str(), request.local_abs.c_str()) == 0;
    if (!synced || !renamed) {
        unlink_if_exists(staging);
        // The ledger says SLIMMED but no file landed: release the path again so the
        // upload guard never blocks a real upload behind a preview that vanished.
        slim::LedgerEntry undo = record;
        undo.state = slim::SlimState::Restored;
        undo.reason = "preview_land_failed";
        std::string ignored;
        slim::ledger_append(data_dir_, undo, &ignored);
        return fail(Outcome::Error, synced ? "rename_failed" : "fsync_failed");
    }
    if (record.orig_mtime > 0) {
        std::string exif_why;
        exif_set_mtime(request.local_abs, record.orig_mtime, &exif_why);
    }
    if (out != nullptr) {
        out->preview_size = written;
        out->preview_sha256 = sha;
        out->reason = "preview_mirror";
    }
    return Outcome::Landed;
}

}  // namespace mgs::preview
