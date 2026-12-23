// P2.8 native slim engine (see slim_engine.h).
#include "slim_engine.h"

#include "heif_exif.h"

#include <algorithm>
#include <cerrno>
#include <climits>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>

#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>

#ifndef _WIN32
#include <sys/statvfs.h>
#include <unistd.h>
#else
#include <io.h>
#include <process.h>
#include <windows.h>
#endif

#ifndef O_BINARY
#define O_BINARY 0
#endif
#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif

#include "exif_writer.h"
#include "meta_snapshot.h"
#include "slim_ledger.h"

namespace mgs {
namespace slim {
namespace {

constexpr int64_t kSecondsPerDay = 86400;
constexpr size_t kExifProbeBytes = 256 * 1024;

void set_reason(std::string* reason, const char* text) {
    if (reason) *reason = text;
}

void set_reason(std::string* reason, const std::string& text) {
    if (reason) *reason = text;
}

bool starts_with(const std::string& text, const std::string& prefix) {
    return text.size() >= prefix.size() && text.compare(0, prefix.size(), prefix) == 0;
}

std::string trim_slashes(std::string path) {
    while (!path.empty() && path.back() == '/') path.pop_back();
    return path;
}

std::string join_path(const std::string& dir, const std::string& name) {
    if (dir.empty()) return name;
    if (dir.back() == '/') return dir + name;
    return dir + "/" + name;
}

// Absolute media paths only: no relative segments, no doubled slashes, no
// trailing slash. The engine never writes outside storage_root (checked again
// against the root before every replace).
bool path_is_safe_abs(const std::string& path) {
    if (path.size() < 2 || path[0] != '/') {
#ifdef _WIN32
        // Host tests run on Windows: a drive-letter absolute path ("C:/...") is
        // accepted so the same code paths can be exercised without a device.
        const bool drive = path.size() >= 3 &&
                           ((path[0] >= 'A' && path[0] <= 'Z') || (path[0] >= 'a' && path[0] <= 'z')) &&
                           path[1] == ':' && path[2] == '/';
        if (!drive) return false;
#else
        return false;
#endif
    }
    if (path.back() == '/') return false;
    if (path.find("/../") != std::string::npos) return false;
    if (path.size() >= 3 && path.compare(path.size() - 3, 3, "/..") == 0) return false;
    if (path.find("//") != std::string::npos) return false;
    return true;
}

std::string file_ext(const std::string& name) {
    const size_t dot = name.rfind('.');
    if (dot == std::string::npos || dot + 1 >= name.size()) return std::string();
    std::string ext = name.substr(dot + 1);
    for (char& c : ext) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return ext;
}

// First phase covers still photos in JPEG/HEIC only: PNG (lossless, usually
// screenshots), RAW/DNG (an editor needs every byte) and video are never
// candidates.
bool ext_is_jpeg(const std::string& name) {
    const std::string ext = file_ext(name);
    return ext == "jpg" || ext == "jpeg";
}

bool ext_is_heic(const std::string& name) {
    const std::string ext = file_ext(name);
    return ext == "heic" || ext == "heif";
}

bool ext_is_photo(const std::string& name) { return ext_is_jpeg(name) || ext_is_heic(name); }

// Staging/scratch names this engine (or the app encoder) creates must never be
// mistaken for a user photo.
bool is_staging_name(const std::string& name) {
    if (name.empty() || name[0] == '.') return true;
    return name.find(".mgs-") != std::string::npos || name.find(".part-") != std::string::npos ||
           name.find(".exif-") != std::string::npos || name.find(".tmp") != std::string::npos;
}

bool stat_regular(const std::string& path, int64_t* size, int64_t* mtime) {
    struct stat st {};
#ifdef _WIN32
    if (::stat(path.c_str(), &st) != 0) return false;
#else
    if (::lstat(path.c_str(), &st) != 0) return false;
#endif
    if (!S_ISREG(st.st_mode)) return false;
    if (size) *size = static_cast<int64_t>(st.st_size);
    if (mtime) *mtime = static_cast<int64_t>(st.st_mtime);
    return true;
}

bool file_exists(const std::string& path) {
    int64_t size = 0;
    return stat_regular(path, &size, nullptr);
}

bool file_sha256(const std::string& path, std::string* hex) {
    std::string why;
    return meta_sha256_file(path, hex, &why);
}

bool still_matches(const std::string& path, int64_t size, const std::string& sha) {
    int64_t current = 0;
    std::string actual;
    return sha.size() == 64 && stat_regular(path, &current, nullptr) &&
           current == size && file_sha256(path, &actual) && actual == sha;
}

// An existing file may only be replaced if it is still the registered preview.
// A missing destination is allowed when restoring to a fresh device.
bool can_restore_over(const LedgerEntry& entry) {
    struct stat st {};
#ifdef _WIN32
    if (::stat(entry.orig_path.c_str(), &st) != 0) return errno == ENOENT;
#else
    if (::lstat(entry.orig_path.c_str(), &st) != 0) return errno == ENOENT;
#endif
    return still_matches(entry.orig_path, entry.preview_size, entry.preview_sha256);
}

bool fsync_path(const std::string& path) {
#ifdef _WIN32
    // _commit() rejects a read-only handle, so Windows opens the staging file
    // read/write (the engine created it, mode 0600/0644).
    const int fd = ::open(path.c_str(), O_RDWR | O_CLOEXEC | O_BINARY);
#else
    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
#endif
    if (fd < 0) return false;
    bool ok = true;
#ifdef _WIN32
    if (_commit(fd) != 0) ok = false;
#else
    if (::fsync(fd) != 0) ok = false;
#endif
    ::close(fd);
    return ok;
}

bool unlink_if_exists(const std::string& path) {
    if (::unlink(path.c_str()) == 0) return true;
    return errno == ENOENT;
}

bool atomic_replace(const std::string& from, const std::string& to) {
#ifdef _WIN32
    return MoveFileExA(from.c_str(), to.c_str(), MOVEFILE_REPLACE_EXISTING) != 0;
#else
    return ::rename(from.c_str(), to.c_str()) == 0;
#endif
}

int64_t free_bytes(const std::string& path) {
#ifdef _WIN32
    ULARGE_INTEGER avail = {};
    if (!GetDiskFreeSpaceExA(path.c_str(), &avail, nullptr, nullptr)) return -1;
    return static_cast<int64_t>(avail.QuadPart);
#else
    struct statvfs vfs {};
    if (statvfs(path.c_str(), &vfs) != 0) return -1;
    return static_cast<int64_t>(vfs.f_bavail) * static_cast<int64_t>(vfs.f_frsize);
#endif
}

std::string rel_of(const std::string& root, const std::string& abs) {
    const std::string base = trim_slashes(root);
    if (base.empty()) return std::string();
    if (!starts_with(abs, base + "/")) return std::string();
    return abs.substr(base.size() + 1);
}

// Absolute media paths start with '/' on a device; host tests also use a
// drive-letter path so the same code runs under _WIN32.
bool is_abs_path(const std::string& path) {
    if (!path.empty() && path[0] == '/') return true;
#ifdef _WIN32
    return path.size() >= 3 && path[1] == ':' && path[2] == '/';
#else
    return false;
#endif
}

// Album whitelist entries may be absolute or relative to storage_root.
bool under_albums(const SlimConfig& config, const std::string& abs) {
    // 相册选择页一个都没勾：scope_empty 必须挡住，不能把空列表当成"全部"。
    if (config.albums.empty()) return !config.scope_empty;
    for (const std::string& album : config.albums) {
        if (album.empty()) continue;
        std::string prefix = trim_slashes(album);
        if (prefix.empty()) continue;
        if (!is_abs_path(prefix)) prefix = trim_slashes(config.storage_root) + "/" + prefix;
        if (abs == prefix || starts_with(abs, prefix + "/")) return true;
    }
    return false;
}

bool read_head(const std::string& path, std::vector<unsigned char>* out, size_t want) {
    out->clear();
    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
    if (fd < 0) return false;
    std::vector<unsigned char> buf(want);
    size_t off = 0;
    while (off < want) {
        const ssize_t n = ::read(fd, buf.data() + off, want - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            ::close(fd);
            return false;
        }
        if (n == 0) break;
        off += static_cast<size_t>(n);
    }
    ::close(fd);
    buf.resize(off);
    *out = std::move(buf);
    return true;
}

bool is_heic_head(const std::vector<unsigned char>& head) {
    if (head.size() < 12) return false;
    if (std::memcmp(head.data() + 4, "ftyp", 4) != 0) return false;
    static const char* const kBrands[] = {"heic", "heix", "hevc", "hevx", "mif1", "msf1"};
    for (const char* brand : kBrands) {
        if (std::memcmp(head.data() + 8, brand, 4) == 0) return true;
    }
    return false;
}

bool contains_bytes(const std::vector<unsigned char>& haystack, const char* needle, size_t len) {
    if (len == 0 || haystack.size() < len) return false;
    return std::search(haystack.begin(), haystack.end(), needle, needle + len) != haystack.end();
}

// JPEG previews: transplant EXIF + ICC from the original, then prove that the
// facts a viewer cares about survived.
bool verify_jpeg_metadata(const std::string& orig, const std::string& preview,
                          std::string* reason) {
    int icc = 0;
    std::string why;
    if (!exif_copy_metadata(orig, preview, &icc, &why)) {
        // A screenshot with neither EXIF nor ICC has no metadata to preserve;
        // the copy is a no-op, not a failure.
        if (why == "no_metadata") return true;
        set_reason(reason, why.empty() ? "meta_copy" : why.c_str());
        return false;
    }
    ExifFields before;
    ExifFields after;
    std::string e1;
    std::string e2;
    if (!exif_read_fields(orig, &before, &e1)) {
        // A JPEG without EXIF (ICC-only screenshots are common) has no date /
        // orientation / GPS facts to compare; exif_copy_metadata already
        // preserved its ICC. A malformed EXIF is still rejected.
        if (e1 == "no_exif") return true;
        set_reason(reason, "orig_exif");
        return false;
    }
    if (!exif_read_fields(preview, &after, &e2)) {
        set_reason(reason, "preview_exif");
        return false;
    }
    if (before.has_date_taken != after.has_date_taken ||
        (before.has_date_taken && before.date_taken != after.date_taken)) {
        set_reason(reason, "exif_date");
        return false;
    }
    if (before.has_orientation &&
        (!after.has_orientation || before.orientation != after.orientation)) {
        set_reason(reason, "exif_orientation");
        return false;
    }
    if (before.has_gps) {
        if (!after.has_gps) {
            set_reason(reason, "exif_gps");
            return false;
        }
        if (std::fabs(before.gps_lat - after.gps_lat) > 1e-4 ||
            std::fabs(before.gps_lon - after.gps_lon) > 1e-4) {
            set_reason(reason, "exif_gps");
            return false;
        }
    }
    return true;
}

// HEIC previews: the container has to stay HEIC and keep an Exif box when the
// original had one. The maker (module App encoder) owns those bytes; a preview
// that lost the box is rejected rather than landed.
bool verify_heic_metadata(const std::string& orig, const std::string& preview,
                          std::string* reason) {
    std::vector<unsigned char> orig_head;
    std::vector<unsigned char> prev_head;
    if (!read_head(orig, &orig_head, kExifProbeBytes) ||
        !read_head(preview, &prev_head, kExifProbeBytes)) {
        set_reason(reason, "preview_io");
        return false;
    }
    if (!is_heic_head(orig_head)) {
        set_reason(reason, "orig_container");
        return false;
    }
    if (!is_heic_head(prev_head)) {
        set_reason(reason, "preview_container");
        return false;
    }
    const bool orig_has_exif = mgs::heif::has_exif(orig) || contains_bytes(orig_head, "Exif\0\0", 6);
    const bool prev_has_exif = mgs::heif::has_exif(preview) || contains_bytes(prev_head, "Exif\0\0", 6);
    if (orig_has_exif && !prev_has_exif) {
        set_reason(reason, "heic_exif");
        return false;
    }
    return true;
}

// kind_path decides the container (its extension is the media name the user
// sees); meta_src is where EXIF/ICC are read from (normally the same file, but a
// restore verifies against the freshly downloaded staging copy).
bool verify_preview_metadata(const std::string& kind_path, const std::string& meta_src,
                             const std::string& preview, std::string* reason) {
    if (ext_is_jpeg(kind_path)) return verify_jpeg_metadata(meta_src, preview, reason);
    return verify_heic_metadata(meta_src, preview, reason);
}

struct ItemOutcome {
    enum class Kind { Planned, Slimmed, Skipped, Failed };
    Kind kind = Kind::Skipped;
    int64_t preview_size = 0;
    // P2.9 cloud preview mirror outcome (only meaningful for Kind::Slimmed).
    bool preview_uploaded = false;
    bool preview_failed = false;
    std::string preview_warn;
    std::string reason;
};

// One candidate: remote identity check, preview generation, metadata transplant,
// ledger line, atomic in-place replace. Dry-run stops right after the remote
// check, so it creates no file and appends no ledger line.
ItemOutcome slim_one(const SlimConfig& config, const std::string& abs, int64_t size, int64_t mtime,
                     SlimRemote* remote, SlimPreviewMaker* maker, int64_t now_s) {
    ItemOutcome out;
    const std::string rel = rel_of(config.storage_root, abs);
    if (rel.empty()) {
        out.reason = "outside_root";
        return out;
    }
    SlimRemoteInfo info;
    std::string why;
    if (!remote->head(rel, &info, &why)) {
        out.kind = ItemOutcome::Kind::Failed;
        out.reason = why.empty() ? "remote_head" : why;
        return out;
    }
    if (!info.exists) {
        out.reason = "remote_missing";
        return out;
    }
    if (info.size < 0) {
        // Fail closed: an unverifiable remote size is not a match.
        out.reason = "remote_size_unknown";
        return out;
    }
    if (info.size != size) {
        out.reason = "remote_size";
        return out;
    }
    std::string orig_sha;
    if (!file_sha256(abs, &orig_sha)) {
        out.kind = ItemOutcome::Kind::Failed;
        out.reason = "hash_io";
        return out;
    }
    if (info.sha256.empty() && !config.dry_run &&
        !remote->original_digest(rel, size, &info.sha256, &why)) {
        out.kind = ItemOutcome::Kind::Failed;
        out.reason = "remote_unverified";
        return out;
    }
    if ((!info.sha256.empty() || !config.dry_run) && info.sha256 != orig_sha) {
        out.reason = "remote_hash";
        return out;
    }
    if (config.dry_run) {
        out.kind = ItemOutcome::Kind::Planned;
        out.reason = "dry_run";
        return out;
    }
    const int64_t free = free_bytes(config.storage_root);
    if (free >= 0 && free < size + kSlimMinFreeBytes) {
        out.reason = "no_space";
        return out;
    }
    const std::string staging = abs + ".mgs-preview";
    unlink_if_exists(staging);
    if (!maker->make(abs, staging, config.preview_max_edge, config.preview_quality, &why)) {
        unlink_if_exists(staging);
        out.kind = ItemOutcome::Kind::Failed;
        out.reason = why.empty() ? "encode" : why;
        return out;
    }
    int64_t preview_size = 0;
    if (!stat_regular(staging, &preview_size, nullptr)) {
        unlink_if_exists(staging);
        out.kind = ItemOutcome::Kind::Failed;
        out.reason = "preview_missing";
        return out;
    }
    if (preview_size < kSlimMinPreviewBytes) {
        unlink_if_exists(staging);
        out.reason = "preview_too_small";
        return out;
    }
    if (preview_size * 100 >= size * (100 - kSlimMinReclaimPercent)) {
        unlink_if_exists(staging);
        out.reason = "preview_too_big";
        return out;
    }
    if (!verify_preview_metadata(abs, abs, staging, &why)) {
        unlink_if_exists(staging);
        out.kind = ItemOutcome::Kind::Failed;
        out.reason = why.empty() ? "metadata" : why;
        return out;
    }
    // The metadata transplant rewrites the staging file (EXIF/ICC segments are
    // re-emitted), so the size is re-read and re-checked against the bounds.
    if (!stat_regular(staging, &preview_size, nullptr)) {
        unlink_if_exists(staging);
        out.kind = ItemOutcome::Kind::Failed;
        out.reason = "preview_missing";
        return out;
    }
    if (preview_size < kSlimMinPreviewBytes) {
        unlink_if_exists(staging);
        out.reason = "preview_too_small";
        return out;
    }
    if (preview_size * 100 >= size * (100 - kSlimMinReclaimPercent)) {
        unlink_if_exists(staging);
        out.reason = "preview_too_big";
        return out;
    }
    std::string preview_sha;
    if (!file_sha256(staging, &preview_sha) || !fsync_path(staging)) {
        unlink_if_exists(staging);
        out.kind = ItemOutcome::Kind::Failed;
        out.reason = "preview_io";
        return out;
    }
    if (!still_matches(abs, size, orig_sha)) {
        unlink_if_exists(staging);
        out.reason = "original_changed";
        return out;
    }
    LedgerEntry entry;
    entry.orig_path = abs;
    entry.orig_sha256 = orig_sha;
    entry.orig_size = size;
    entry.orig_mtime = mtime;
    entry.remote_rel = rel;
    entry.preview_sha256 = preview_sha;
    entry.preview_size = preview_size;
    entry.state = SlimState::Slimmed;
    entry.ts = now_s;
    entry.reason = "slim";
    // Ledger first: a crash between these two steps must leave the guard armed
    // (fail closed), never an unguarded small file.
    std::string ledger_err;
    if (!ledger_append(config.data_dir, entry, &ledger_err)) {
        unlink_if_exists(staging);
        out.kind = ItemOutcome::Kind::Failed;
        out.reason = ledger_err.empty() ? "ledger" : ledger_err;
        return out;
    }
    if (!still_matches(abs, size, orig_sha) || !atomic_replace(staging, abs)) {
        unlink_if_exists(staging);
        entry.state = SlimState::Restored;
        entry.reason = "replace_failed";
        std::string ignored;
        ledger_append(config.data_dir, entry, &ignored);
        out.kind = ItemOutcome::Kind::Failed;
        out.reason = "rename";
        return out;
    }
    std::string ignored;
    exif_set_mtime(abs, mtime, &ignored);
    if (config.upload_preview && preview_size > 0) {
        // P2.9: the same bytes also go to <root>/.mgs-previews/<rel>, so a new
        // phone can land a preview instead of pulling the original. A mirror
        // failure costs traffic later but nothing now: warn, never fail the slim.
        std::string put_why;
        if (remote->put_preview(rel, abs, preview_size, &put_why)) {
            out.preview_uploaded = true;
        } else {
            out.preview_failed = true;
            out.preview_warn = put_why.empty() ? "preview_put" : put_why;
        }
    }
    out.kind = ItemOutcome::Kind::Slimmed;
    out.preview_size = preview_size;
    out.reason = "slim";
    return out;
}

struct Walk {
    const SlimConfig* config = nullptr;
    SlimRemote* remote = nullptr;
    SlimPreviewMaker* maker = nullptr;
    std::atomic<bool>* cancel = nullptr;
    int64_t now_s = 0;
    SlimStats stats;
    int files_seen = 0;
    bool stopped = false;
    std::string err;
};

void add_item(Walk* walk, const std::string& abs, ItemOutcome::Kind kind, int64_t orig_size,
              int64_t preview_size, const std::string& reason, int64_t now_s) {
    SlimItemView view;
    view.path_hash = slim_path_hash(abs);
    switch (kind) {
        case ItemOutcome::Kind::Planned:
            view.state = "planned";
            break;
        case ItemOutcome::Kind::Slimmed:
            view.state = "slimmed";
            break;
        case ItemOutcome::Kind::Skipped:
            view.state = "skipped";
            break;
        case ItemOutcome::Kind::Failed:
            view.state = "failed";
            break;
    }
    view.orig_size = orig_size;
    view.preview_size = preview_size;
    view.saved = preview_size > 0 && preview_size < orig_size ? orig_size - preview_size : 0;
    view.reason = reason;
    view.updated_at = now_s;
    if (walk->stats.items.size() < kSlimMaxStatusItems) walk->stats.items.push_back(view);
}

void walk_dir(Walk* walk, const std::string& dir, int depth) {
    if (walk->stopped) return;
    if (depth > kSlimMaxDepth) return;
    DIR* handle = ::opendir(dir.c_str());
    if (handle == nullptr) return;
    const SlimConfig& config = *walk->config;
    struct dirent* entry = nullptr;
    while ((entry = ::readdir(handle)) != nullptr) {
        if (walk->stopped) break;
        const std::string name = entry->d_name;
        if (name == "." || name == "..") continue;
        const std::string child = join_path(dir, name);
        struct stat st {};
#if defined(_WIN32)
        if (::stat(child.c_str(), &st) != 0) continue;
#else
        if (::lstat(child.c_str(), &st) != 0) continue;
        if (S_ISLNK(st.st_mode)) continue;
#endif
        if (S_ISDIR(st.st_mode)) {
            walk_dir(walk, child, depth + 1);
            continue;
        }
        if (!S_ISREG(st.st_mode)) continue;
        if (is_staging_name(name)) continue;
        if (!ext_is_photo(name)) continue;
        if (!under_albums(config, child)) continue;
        walk->stats.scanned += 1;
        const int64_t size = static_cast<int64_t>(st.st_size);
        const int64_t mtime = static_cast<int64_t>(st.st_mtime);
        if (size < config.min_bytes) continue;
        if (config.min_age_days > 0 && walk->now_s - mtime < config.min_age_days * kSecondsPerDay) {
            continue;
        }
        // max_files=0 means unlimited (same convention as max_bytes and restore/upload
        // caps): without the >0 guard the very first candidate stops the walk.
        if (config.max_files > 0 && walk->files_seen >= config.max_files) {
            walk->stopped = true;
            break;
        }
        if (config.max_bytes > 0 && walk->stats.bytes_before >= config.max_bytes) {
            walk->stopped = true;
            break;
        }
        if (walk->cancel != nullptr && walk->cancel->load()) {
            walk->stopped = true;
            break;
        }
        // Real runs only adopt previews the App has staged; check that cheaply
        // before remote PROPFIND and full-original SHA-256. Otherwise every
        // unstaged photo in the album pays two expensive checks just to fail
        // with no_staged_preview. Dry-run plans without touching the maker.
        if (!config.dry_run && walk->maker != nullptr &&
            !walk->maker->available(child, nullptr)) {
            continue;
        }
        walk->stats.candidates += 1;
        const ItemOutcome outcome =
            slim_one(config, child, size, mtime, walk->remote, walk->maker, walk->now_s);
        switch (outcome.kind) {
            case ItemOutcome::Kind::Planned:
                walk->files_seen += 1;
                walk->stats.planned += 1;
                walk->stats.bytes_before += size;
                walk->stats.bytes_after += size;
                add_item(walk, child, outcome.kind, size, 0, outcome.reason, walk->now_s);
                break;
            case ItemOutcome::Kind::Slimmed:
                walk->files_seen += 1;
                walk->stats.slimmed += 1;
                walk->stats.bytes_before += size;
                walk->stats.bytes_after += outcome.preview_size;
                walk->stats.reclaimed += size - outcome.preview_size;
                if (outcome.preview_uploaded) walk->stats.preview_uploaded += 1;
                if (outcome.preview_failed) {
                    walk->stats.preview_failed += 1;
                    walk->stats.preview_warn = outcome.preview_warn;
                }
                add_item(walk, child, outcome.kind, size, outcome.preview_size, outcome.reason,
                         walk->now_s);
                break;
            case ItemOutcome::Kind::Skipped:
                walk->stats.skipped += 1;
                add_item(walk, child, outcome.kind, size, 0, outcome.reason, walk->now_s);
                break;
            case ItemOutcome::Kind::Failed:
                walk->stats.failed += 1;
                add_item(walk, child, outcome.kind, size, 0, outcome.reason, walk->now_s);
                break;
        }
    }
    ::closedir(handle);
}

void append_json_string(std::string* out, const std::string& text) {
    out->push_back('"');
    for (const char raw : text) {
        const unsigned char c = static_cast<unsigned char>(raw);
        switch (c) {
            case '"':
                out->append("\\\"");
                break;
            case '\\':
                out->append("\\\\");
                break;
            case '\n':
                out->append("\\n");
                break;
            case '\r':
                out->append("\\r");
                break;
            case '\t':
                out->append("\\t");
                break;
            default:
                if (c < 0x20) {
                    char buf[8] = {};
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out->append(buf);
                } else {
                    out->push_back(raw);
                }
                break;
        }
    }
    out->push_back('"');
}

void append_key(std::string* out, const char* key) {
    if (!out->empty() && out->back() != '{') out->push_back(',');
    append_json_string(out, key);
    out->push_back(':');
}

std::string trim_ns(std::string path) {
    while (!path.empty() && path.back() == '/') path.pop_back();
    return path;
}

// Downloads the full original for one slimmed entry and verifies it against the
// ledger before anything is replaced.
bool fetch_verified(const SlimConfig& config, SlimRemote* remote, const LedgerEntry& entry,
                    const std::string& tmp, int64_t* written, std::string* sha,
                    std::string* reason) {
    std::string why;
    if (!remote->get(entry.remote_rel, tmp, written, sha, &why)) {
        *reason = why.empty() ? "remote_get" : why;
        return false;
    }
    if (entry.orig_size > 0 && *written != entry.orig_size) {
        unlink_if_exists(tmp);
        set_reason(reason, "size");
        return false;
    }
    if (!entry.orig_sha256.empty()) {
        std::string got;
        if (!file_sha256(tmp, &got)) {
            unlink_if_exists(tmp);
            set_reason(reason, "hash_io");
            return false;
        }
        if (got != entry.orig_sha256) {
            unlink_if_exists(tmp);
            set_reason(reason, "sha");
            return false;
        }
    }
    (void)config;
    return true;
}

// Full original restore (preview_only=false) or reverse slim (preview_only=true:
// land only the preview and keep the entry SLIMMED).
bool restore_entry(const SlimConfig& config, SlimRemote* remote, SlimPreviewMaker* maker,
                   const LedgerEntry& entry, int64_t now_s, bool preview_only,
                   std::string* reason, bool* used_mirror = nullptr) {
    if (used_mirror != nullptr) *used_mirror = false;
    const std::string root = trim_ns(config.storage_root);
    if (!path_is_safe_abs(entry.orig_path) || !starts_with(entry.orig_path, root + "/")) {
        set_reason(reason, "outside_root");
        return false;
    }
    if (entry.remote_rel.empty()) {
        set_reason(reason, "no_rel");
        return false;
    }
    const std::string& abs = entry.orig_path;
    if (!can_restore_over(entry)) {
        set_reason(reason, "local_changed");
        return false;
    }
    if (preview_only) {
        // P2.9: the device that tightened this original mirrored its preview, so
        // land that instead of the original. This is where the traffic saving
        // actually happens: one GET of the preview instead of a GET of the
        // original plus a local re-encode. A missing preview (404), a failed GET
        // or a digest that does not match the ledger falls through to the
        // original path below, so an older device that never mirrored anything
        // keeps working unchanged.
        const std::string mirror = abs + ".mgs-preview-mirror";
        unlink_if_exists(mirror);
        bool missing = false;
        int64_t got = 0;
        std::string got_sha;
        std::string mirror_why;
        const bool fetched =
            remote->get_preview(entry.remote_rel, mirror, &missing, &got, &got_sha, &mirror_why);
        if (fetched) {
            const bool size_ok = entry.preview_size <= 0 || got == entry.preview_size;
            const bool sha_ok = entry.preview_sha256.empty() || got_sha == entry.preview_sha256;
            if (size_ok && sha_ok && got >= kSlimMinPreviewBytes && fsync_path(mirror)) {
                LedgerEntry done = entry;
                done.preview_sha256 = got_sha;
                done.preview_size = got;
                done.state = SlimState::Slimmed;
                done.ts = now_s;
                done.reason = "preview_mirror";
                std::string ledger_err;
                if (!ledger_append(config.data_dir, done, &ledger_err)) {
                    unlink_if_exists(mirror);
                    set_reason(reason, ledger_err.empty() ? "ledger" : ledger_err.c_str());
                    return false;
                }
                if (!can_restore_over(entry) || !atomic_replace(mirror, abs)) {
                    unlink_if_exists(mirror);
                    LedgerEntry undo = entry;
                    undo.state = SlimState::Restored;
                    undo.reason = "preview_mirror_replace_failed";
                    undo.ts = now_s;
                    std::string ignored;
                    ledger_append(config.data_dir, undo, &ignored);
                    set_reason(reason, "rename");
                    return false;
                }
                std::string ignored;
                exif_set_mtime(abs, entry.orig_mtime > 0 ? entry.orig_mtime : now_s, &ignored);
                if (used_mirror != nullptr) *used_mirror = true;
                return true;
            }
            unlink_if_exists(mirror);
        } else {
            unlink_if_exists(mirror);
        }
    }
    const std::string tmp = abs + ".mgs-restore";
    unlink_if_exists(tmp);
    int64_t written = 0;
    std::string sha;
    std::string why;
    if (!fetch_verified(config, remote, entry, tmp, &written, &sha, &why)) {
        set_reason(reason, why.empty() ? "remote_get" : why.c_str());
        return false;
    }
    if (!preview_only) {
        if (!fsync_path(tmp) || !can_restore_over(entry) || !atomic_replace(tmp, abs)) {
            unlink_if_exists(tmp);
            set_reason(reason, "rename");
            return false;
        }
        std::string ignored;
        if (entry.orig_mtime > 0) exif_set_mtime(abs, entry.orig_mtime, &ignored);
        LedgerEntry done = entry;
        done.orig_sha256 = sha.empty() ? entry.orig_sha256 : sha;
        done.state = SlimState::Restored;
        done.ts = now_s;
        done.reason = "restore_original";
        std::string ledger_err;
        if (!ledger_append(config.data_dir, done, &ledger_err)) {
            set_reason(reason, ledger_err.empty() ? "ledger" : ledger_err.c_str());
            return false;
        }
        return true;
    }
    const std::string staging = abs + ".mgs-preview";
    unlink_if_exists(staging);
    if (!maker->make(tmp, staging, config.preview_max_edge, config.preview_quality, &why)) {
        unlink_if_exists(tmp);
        unlink_if_exists(staging);
        set_reason(reason, why.empty() ? "encode" : why.c_str());
        return false;
    }
    int64_t preview_size = 0;
    if (!stat_regular(staging, &preview_size, nullptr) || preview_size < kSlimMinPreviewBytes) {
        unlink_if_exists(tmp);
        unlink_if_exists(staging);
        set_reason(reason, "preview_missing");
        return false;
    }
    if (!verify_preview_metadata(abs, tmp, staging, &why)) {
        unlink_if_exists(tmp);
        unlink_if_exists(staging);
        set_reason(reason, why.empty() ? "metadata" : why.c_str());
        return false;
    }
    // Metadata transplant rewrote the staging file: re-read its real size.
    if (!stat_regular(staging, &preview_size, nullptr) || preview_size < kSlimMinPreviewBytes) {
        unlink_if_exists(tmp);
        unlink_if_exists(staging);
        set_reason(reason, "preview_missing");
        return false;
    }
    std::string preview_sha;
    if (!file_sha256(staging, &preview_sha) || !fsync_path(staging)) {
        unlink_if_exists(tmp);
        unlink_if_exists(staging);
        set_reason(reason, "preview_io");
        return false;
    }
    LedgerEntry slimmed = entry;
    slimmed.orig_sha256 = sha.empty() ? entry.orig_sha256 : sha;
    slimmed.preview_sha256 = preview_sha;
    slimmed.preview_size = preview_size;
    slimmed.state = SlimState::Slimmed;
    slimmed.ts = now_s;
    slimmed.reason = "preview_restore";
    std::string ledger_err;
    if (!ledger_append(config.data_dir, slimmed, &ledger_err)) {
        unlink_if_exists(tmp);
        unlink_if_exists(staging);
        set_reason(reason, ledger_err.empty() ? "ledger" : ledger_err.c_str());
        return false;
    }
    if (!can_restore_over(entry) || !atomic_replace(staging, abs)) {
        unlink_if_exists(tmp);
        unlink_if_exists(staging);
        set_reason(reason, "rename");
        return false;
    }
    std::string ignored;
    exif_set_mtime(abs, entry.orig_mtime > 0 ? entry.orig_mtime : now_s, &ignored);
    if (!unlink_if_exists(tmp)) {
        // The download cache is a convenience; a leftover is not a failure.
    }
    return true;
}

}  // namespace

std::string slim_path_hash(const std::string& path) {
    uint64_t hash = 1469598103934665603ULL;
    for (const char c : path) {
        hash ^= static_cast<unsigned char>(c);
        hash *= 1099511628211ULL;
    }
    char buf[9] = {};
    std::snprintf(buf, sizeof(buf), "%08x", static_cast<unsigned>(hash >> 32));
    return std::string(buf);
}

int64_t slim_remote_size(int64_t propfind_content_length, const std::string& head_content_length) {
    if (propfind_content_length >= 0) return propfind_content_length;
    // A 207 without DAV:getcontentlength (non-DAV backend or an odd zero-byte
    // resource): accept the HEAD Content-Length header when it is well formed.
    size_t begin = 0;
    while (begin < head_content_length.size() &&
           (head_content_length[begin] == ' ' || head_content_length[begin] == '\t')) {
        ++begin;
    }
    if (begin >= head_content_length.size()) return -1;
    errno = 0;
    char* end = nullptr;
    const long long value = std::strtoll(head_content_length.c_str() + begin, &end, 10);
    if (end == head_content_length.c_str() + begin || errno == ERANGE || value < 0) return -1;
    while (*end == ' ' || *end == '\t' || *end == '\r' || *end == '\n') ++end;
    if (*end != '\0') return -1;
    return static_cast<int64_t>(value);
}

RemoteStatus classify_remote_status(int status) {
    if (status == 404 || status == 410) return RemoteStatus::Missing;
    if (status < 200 || status >= 300) return RemoteStatus::Error;
    return RemoteStatus::Usable;
}

std::string slim_status_json(const SlimStats& stats) {
    std::string out = "{";
    append_key(&out, "enabled");
    out.append(stats.enabled ? "true" : "false");
    append_key(&out, "dry_run");
    out.append(stats.dry_run ? "true" : "false");
    append_key(&out, "state");
    append_json_string(&out, stats.state);
    append_key(&out, "scanned");
    out.append(std::to_string(stats.scanned));
    append_key(&out, "candidates");
    out.append(std::to_string(stats.candidates));
    append_key(&out, "planned");
    out.append(std::to_string(stats.planned));
    append_key(&out, "slimmed");
    out.append(std::to_string(stats.slimmed));
    append_key(&out, "skipped");
    out.append(std::to_string(stats.skipped));
    append_key(&out, "failed");
    out.append(std::to_string(stats.failed));
    append_key(&out, "restored");
    out.append(std::to_string(stats.restored));
    append_key(&out, "preview_uploaded");
    out.append(std::to_string(stats.preview_uploaded));
    append_key(&out, "preview_failed");
    out.append(std::to_string(stats.preview_failed));
    append_key(&out, "preview_mirrored");
    out.append(std::to_string(stats.preview_mirrored));
    append_key(&out, "bytes_before");
    out.append(std::to_string(stats.bytes_before));
    append_key(&out, "bytes_after");
    out.append(std::to_string(stats.bytes_after));
    append_key(&out, "reclaimed");
    out.append(std::to_string(stats.reclaimed));
    append_key(&out, "updated_at");
    out.append(std::to_string(stats.updated_at));
    if (!stats.err.empty()) {
        append_key(&out, "err");
        append_json_string(&out, stats.err);
    }
    if (!stats.preview_warn.empty()) {
        append_key(&out, "preview_warn");
        append_json_string(&out, stats.preview_warn);
    }
    append_key(&out, "items");
    out.push_back('[');
    bool first = true;
    for (const SlimItemView& item : stats.items) {
        if (!first) out.push_back(',');
        first = false;
        out.push_back('{');
        append_key(&out, "path_hash");
        append_json_string(&out, item.path_hash);
        append_key(&out, "state");
        append_json_string(&out, item.state);
        append_key(&out, "orig_size");
        out.append(std::to_string(item.orig_size));
        append_key(&out, "preview_size");
        out.append(std::to_string(item.preview_size));
        append_key(&out, "saved");
        out.append(std::to_string(item.saved));
        append_key(&out, "reason");
        append_json_string(&out, item.reason);
        append_key(&out, "updated_at");
        out.append(std::to_string(item.updated_at));
        out.push_back('}');
    }
    out.push_back(']');
    out.push_back('}');
    return out;
}

SlimStats slim_run(const SlimConfig& config, SlimRemote* remote, SlimPreviewMaker* maker,
                   std::atomic<bool>* cancel, int64_t now_s) {
    SlimStats stats;
    stats.enabled = config.enabled;
    stats.dry_run = config.dry_run;
    stats.updated_at = now_s > 0 ? now_s : static_cast<int64_t>(std::time(nullptr));
    if (!config.enabled) {
        stats.state = "disabled";
        return stats;
    }
    if (config.storage_root.empty() || config.base_url.empty() || config.data_dir.empty() ||
        remote == nullptr || maker == nullptr) {
        stats.state = "failed";
        stats.err = "not_configured";
        return stats;
    }
    if (config.scope_empty) {
        stats.state = "done";
        return stats;
    }
    LedgerIndex index;
    std::string ledger_err;
    if (!index.load(config.data_dir, &ledger_err)) {
        stats.state = "failed";
        stats.err = ledger_err.empty() ? "ledger" : ledger_err;
        return stats;
    }
    Walk walk;
    walk.config = &config;
    walk.remote = remote;
    walk.maker = maker;
    walk.cancel = cancel;
    walk.now_s = stats.updated_at;
    walk.stats = stats;
    if (config.albums.empty()) {
        walk_dir(&walk, trim_slashes(config.storage_root), 0);
    } else {
        for (const std::string& album : config.albums) {
            std::string prefix = trim_slashes(album);
            if (prefix.empty()) continue;
            if (!is_abs_path(prefix)) prefix = trim_slashes(config.storage_root) + "/" + prefix;
            walk_dir(&walk, prefix, 0);
        }
    }
    SlimStats done = walk.stats;
    done.enabled = config.enabled;
    done.dry_run = config.dry_run;
    done.updated_at = stats.updated_at;
    if (cancel != nullptr && cancel->load()) {
        done.state = "cancelled";
    } else {
        done.state = "done";
    }
    (void)index;
    return done;
}

bool slim_restore_original(const SlimConfig& config, SlimRemote* remote,
                           const std::string& abs_path, int64_t now_s, std::string* err) {
    if (!config.enabled) {
        set_reason(err, "disabled");
        return false;
    }
    if (remote == nullptr || config.storage_root.empty() || config.data_dir.empty()) {
        set_reason(err, "not_configured");
        return false;
    }
    if (!path_is_safe_abs(abs_path) ||
        !starts_with(abs_path, trim_slashes(config.storage_root) + "/")) {
        set_reason(err, "outside_root");
        return false;
    }
    LedgerIndex index;
    std::string ledger_err;
    if (!index.load(config.data_dir, &ledger_err)) {
        set_reason(err, ledger_err.empty() ? "ledger" : ledger_err.c_str());
        return false;
    }
    const LedgerEntry* entry = index.find_path(abs_path);
    if (entry == nullptr) {
        set_reason(err, "not_in_ledger");
        return false;
    }
    if (entry->state != SlimState::Slimmed) {
        set_reason(err, "not_slimmed");
        return false;
    }
    return restore_entry(config, remote, nullptr, *entry,
                         now_s > 0 ? now_s : static_cast<int64_t>(std::time(nullptr)), false, err);
}

int slim_restore_album(const SlimConfig& config, SlimRemote* remote,
                       const std::string& album_prefix, std::atomic<bool>* cancel, int64_t now_s,
                       SlimStats* stats) {
    if (stats == nullptr) return 0;
    stats->enabled = config.enabled;
    stats->dry_run = config.dry_run;
    stats->updated_at = now_s > 0 ? now_s : static_cast<int64_t>(std::time(nullptr));
    if (!config.enabled) {
        stats->state = "disabled";
        return 0;
    }
    LedgerIndex index;
    std::string ledger_err;
    if (!index.load(config.data_dir, &ledger_err)) {
        stats->state = "failed";
        stats->err = ledger_err.empty() ? "ledger" : ledger_err;
        return 0;
    }
    std::string prefix = trim_slashes(album_prefix);
    if (!prefix.empty() && !is_abs_path(prefix)) {
        prefix = trim_slashes(config.storage_root) + "/" + prefix;
    }
    int restored = 0;
    int attempted = 0;
    for (const LedgerEntry& entry : index.entries()) {
        if (entry.state != SlimState::Slimmed) continue;
        if (!prefix.empty() && entry.orig_path != prefix && !starts_with(entry.orig_path, prefix + "/")) {
            continue;
        }
        if (config.max_files > 0 && attempted >= config.max_files) break;
        if (cancel != nullptr && cancel->load()) {
            stats->state = "cancelled";
            break;
        }
        attempted += 1;
        std::string why;
        if (restore_entry(config, remote, nullptr, entry, stats->updated_at, false, &why)) {
            restored += 1;
            stats->restored += 1;
            stats->bytes_before += entry.orig_size;
            stats->bytes_after += entry.orig_size;
        } else {
            stats->failed += 1;
            if (stats->items.size() < kSlimMaxStatusItems) {
                SlimItemView view;
                view.path_hash = slim_path_hash(entry.orig_path);
                view.state = "failed";
                view.orig_size = entry.orig_size;
                view.reason = why;
                view.updated_at = stats->updated_at;
                stats->items.push_back(view);
            }
        }
    }
    if (stats->state != "cancelled") stats->state = "done";
    return restored;
}

// Reverse slim at landing time (restore.preview_only). The uploaded original has
// just been downloaded and SHA-verified by the restore/download engine, so the
// remote is not contacted again: the local full-size file is replaced in place
// with the HD preview, metadata transplanted, ledger marked SLIMMED. The ledger
// line is written before the rename so a crash can only leave the guard armed.
bool slim_preview_restore(const SlimConfig& config, SlimPreviewMaker* maker,
                          const std::string& abs_path, const std::string& rel, int64_t now_s,
                          LedgerEntry* out, std::string* reason, const std::string& expected_sha) {
    if (!config.enabled) {
        set_reason(reason, "disabled");
        return false;
    }
    if (config.dry_run) {
        set_reason(reason, "dry_run");
        return false;
    }
    if (maker == nullptr || config.data_dir.empty() || config.storage_root.empty()) {
        set_reason(reason, "not_configured");
        return false;
    }
    if (!is_abs_path(abs_path)) {
        set_reason(reason, "bad_path");
        return false;
    }
    if (!ext_is_photo(abs_path)) {
        set_reason(reason, "ext");
        return false;
    }
    if (!under_albums(config, abs_path)) {
        set_reason(reason, "album");
        return false;
    }
    int64_t size = 0;
    int64_t mtime = 0;
    if (!stat_regular(abs_path, &size, &mtime)) {
        set_reason(reason, "missing");
        return false;
    }
    // Already a preview (or a tiny file): a second pass would only recompress it.
    if (size < kSlimMinPreviewBytes * 2) {
        set_reason(reason, "small");
        return false;
    }
    std::string rel_path = rel.empty() ? rel_of(config.storage_root, abs_path) : rel;
    if (rel_path.empty()) {
        set_reason(reason, "outside_root");
        return false;
    }
    std::string orig_sha;
    if (!file_sha256(abs_path, &orig_sha)) {
        set_reason(reason, "hash_io");
        return false;
    }
    if (!expected_sha.empty() && orig_sha != expected_sha) {
        set_reason(reason, "original_changed");
        return false;
    }
    const int64_t free = free_bytes(config.storage_root);
    if (free >= 0 && free < kSlimMinFreeBytes) {
        set_reason(reason, "no_space");
        return false;
    }
    const std::string staging = abs_path + ".mgs-preview";
    unlink_if_exists(staging);
    std::string why;
    if (!maker->make(abs_path, staging, config.preview_max_edge, config.preview_quality, &why)) {
        unlink_if_exists(staging);
        set_reason(reason, why.empty() ? "encode" : why);
        return false;
    }
    int64_t preview_size = 0;
    if (!stat_regular(staging, &preview_size, nullptr)) {
        unlink_if_exists(staging);
        set_reason(reason, "preview_missing");
        return false;
    }
    if (preview_size < kSlimMinPreviewBytes) {
        unlink_if_exists(staging);
        set_reason(reason, "preview_too_small");
        return false;
    }
    if (preview_size * 100 >= size * (100 - kSlimMinReclaimPercent)) {
        unlink_if_exists(staging);
        set_reason(reason, "preview_too_big");
        return false;
    }
    if (!verify_preview_metadata(abs_path, abs_path, staging, &why)) {
        unlink_if_exists(staging);
        set_reason(reason, why.empty() ? "metadata" : why);
        return false;
    }
    // The metadata transplant rewrites the staging file: re-read the size.
    if (!stat_regular(staging, &preview_size, nullptr)) {
        unlink_if_exists(staging);
        set_reason(reason, "preview_missing");
        return false;
    }
    if (preview_size < kSlimMinPreviewBytes ||
        preview_size * 100 >= size * (100 - kSlimMinReclaimPercent)) {
        unlink_if_exists(staging);
        set_reason(reason, "preview_size");
        return false;
    }
    std::string preview_sha;
    if (!file_sha256(staging, &preview_sha) || !fsync_path(staging)) {
        unlink_if_exists(staging);
        set_reason(reason, "preview_io");
        return false;
    }
    if (!still_matches(abs_path, size, orig_sha)) {
        unlink_if_exists(staging);
        set_reason(reason, "original_changed");
        return false;
    }
    LedgerEntry entry;
    entry.orig_path = abs_path;
    entry.orig_sha256 = orig_sha;
    entry.orig_size = size;
    entry.orig_mtime = mtime;
    entry.remote_rel = rel_path;
    entry.preview_sha256 = preview_sha;
    entry.preview_size = preview_size;
    entry.state = SlimState::Slimmed;
    entry.ts = now_s > 0 ? now_s : static_cast<int64_t>(std::time(nullptr));
    entry.reason = "preview_restore";
    std::string ledger_err;
    if (!ledger_append(config.data_dir, entry, &ledger_err)) {
        unlink_if_exists(staging);
        set_reason(reason, ledger_err.empty() ? "ledger" : ledger_err);
        return false;
    }
    if (!still_matches(abs_path, size, orig_sha) || !atomic_replace(staging, abs_path)) {
        unlink_if_exists(staging);
        entry.state = SlimState::Restored;
        entry.reason = "replace_failed";
        std::string ignored;
        ledger_append(config.data_dir, entry, &ignored);
        set_reason(reason, "rename");
        return false;
    }
    std::string ignored;
    exif_set_mtime(abs_path, mtime, &ignored);
    if (out != nullptr) *out = entry;
    set_reason(reason, "");
    return true;
}

SlimStats slim_restore_previews(const SlimConfig& config, SlimRemote* remote,
                                SlimPreviewMaker* maker, std::atomic<bool>* cancel, int64_t now_s,
                                const std::string& album_prefix) {
    SlimStats stats;
    stats.enabled = config.enabled;
    stats.dry_run = config.dry_run;
    stats.updated_at = now_s > 0 ? now_s : static_cast<int64_t>(std::time(nullptr));
    if (!config.enabled) {
        stats.state = "disabled";
        return stats;
    }
    if (remote == nullptr || maker == nullptr || config.storage_root.empty() ||
        config.data_dir.empty()) {
        stats.state = "failed";
        stats.err = "not_configured";
        return stats;
    }
    LedgerIndex index;
    std::string ledger_err;
    if (!index.load(config.data_dir, &ledger_err)) {
        stats.state = "failed";
        stats.err = ledger_err.empty() ? "ledger" : ledger_err;
        return stats;
    }
    std::string prefix = trim_ns(album_prefix);
    if (!prefix.empty() && !is_abs_path(prefix)) {
        prefix = trim_ns(config.storage_root) + "/" + prefix;
    }
    int attempted = 0;
    for (const LedgerEntry& entry : index.entries()) {
        if (entry.state != SlimState::Slimmed) continue;
        if (!prefix.empty() && entry.orig_path != prefix &&
            !starts_with(entry.orig_path, prefix + "/")) {
            continue;
        }
        if (config.max_files > 0 && attempted >= config.max_files) break;
        if (cancel != nullptr && cancel->load()) {
            stats.state = "cancelled";
            break;
        }
        stats.scanned += 1;
        if (file_exists(entry.orig_path)) {
            stats.skipped += 1;
            continue;
        }
        attempted += 1;
        stats.candidates += 1;
        std::string why;
        bool mirrored = false;
        if (restore_entry(config, remote, maker, entry, stats.updated_at, true, &why, &mirrored)) {
            stats.restored += 1;
            if (mirrored) stats.preview_mirrored += 1;
            stats.bytes_before += entry.orig_size;
            stats.bytes_after += entry.preview_size;
            stats.reclaimed += entry.orig_size > entry.preview_size
                                   ? entry.orig_size - entry.preview_size
                                   : 0;
            if (stats.items.size() < kSlimMaxStatusItems) {
                SlimItemView view;
                view.path_hash = slim_path_hash(entry.orig_path);
                view.state = "preview_restored";
                view.orig_size = entry.orig_size;
                view.preview_size = entry.preview_size;
                view.saved = entry.orig_size > entry.preview_size
                                 ? entry.orig_size - entry.preview_size
                                 : 0;
                view.reason = mirrored ? "preview_mirror" : "preview_restore";
                view.updated_at = stats.updated_at;
                stats.items.push_back(view);
            }
        } else {
            stats.failed += 1;
            if (stats.items.size() < kSlimMaxStatusItems) {
                SlimItemView view;
                view.path_hash = slim_path_hash(entry.orig_path);
                view.state = "failed";
                view.orig_size = entry.orig_size;
                view.reason = why;
                view.updated_at = stats.updated_at;
                stats.items.push_back(view);
            }
        }
    }
    if (stats.state != "cancelled") stats.state = "done";
    return stats;
}

}  // namespace slim
}  // namespace mgs
