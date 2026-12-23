#include "scanner.h"

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <thread>
#include <utility>

#include <dirent.h>
#include <sys/stat.h>

#include "journal.h"

#ifdef _WIN32
#define MGS_LSTAT stat
#else
#define MGS_LSTAT lstat
#endif

namespace mgs {
namespace {

constexpr const char* kDefaultRoots[] = {"DCIM", "Pictures", "Movies"};
constexpr const char* kDefaultExcludes[] = {".thumbnails", ".pending", "recycle", "MIUI/Gallery/cloud"};
constexpr const char* kMediaExtensions[] = {"jpg", "jpeg", "png", "heic", "heif", "webp", "dng", "bmp",
                                            "gif", "mp4",  "mov", "3gp",  "mkv",  "avi",  "webm"};

std::string join(const std::string& base, const std::string& name) {
    if (base.empty()) return name;
    if (base.back() == '/') return base + name;
    return base + "/" + name;
}

std::string basename_of(const std::string& path) {
    size_t slash = path.rfind('/');
    return slash == std::string::npos ? path : path.substr(slash + 1);
}

std::string lowercase(std::string text) {
    for (char& c : text) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return text;
}

bool ends_with(const std::string& text, const char* suffix) {
    size_t n = strlen(suffix);
    return text.size() >= n && text.compare(text.size() - n, n, suffix) == 0;
}

class PosixFsOps final : public FsOps {
  public:
    bool list_dir(const std::string& abs, std::vector<std::string>* names, std::string* err) override {
        DIR* dir = opendir(abs.c_str());
        if (!dir) {
            if (err) *err = strerror(errno);
            return false;
        }
        struct dirent* entry;
        while ((entry = readdir(dir)) != nullptr) {
            const char* name = entry->d_name;
            if (strcmp(name, ".") == 0 || strcmp(name, "..") == 0) continue;
            names->emplace_back(name);
        }
        closedir(dir);
        return true;
    }

    PathStat stat_path(const std::string& abs) override {
        struct stat st {};
        if (MGS_LSTAT(abs.c_str(), &st) != 0) return PathStat {};
        PathStat out;
        out.size = static_cast<int64_t>(st.st_size);
        out.mtime = static_cast<int64_t>(st.st_mtime);
        out.revision = FileRevision::from(st);
        if (S_ISDIR(st.st_mode)) {
            out.kind = PathStat::Kind::Dir;
        } else if (S_ISREG(st.st_mode)) {
            out.kind = PathStat::Kind::File;
        } else {
            out.kind = PathStat::Kind::Other;  // symlink, socket, fifo, device
        }
        return out;
    }

    void sleep_ms(int64_t ms) override {
        if (ms <= 0) return;
        std::this_thread::sleep_for(std::chrono::milliseconds(ms));
    }

    int64_t mono_ms() override {
        return std::chrono::duration_cast<std::chrono::milliseconds>(
                       std::chrono::steady_clock::now().time_since_epoch())
                .count();
    }
};

PosixFsOps g_posix_fs;

}  // namespace

FsOps* posix_fs_ops() { return &g_posix_fs; }

bool Scanner::has_media_extension(const std::string& name) {
    if (ends_with(lowercase(name), ".part")) return false;
    size_t dot = name.rfind('.');
    if (dot == std::string::npos || dot + 1 >= name.size()) return false;
    std::string ext = lowercase(name.substr(dot + 1));
    for (const char* allowed : kMediaExtensions) {
        if (ext == allowed) return true;
    }
    return false;
}

Scanner::Scanner(FsOps* fs, ScanConfig config, Journal* journal)
    : fs_(fs), config_(std::move(config)), journal_(journal) {
    apply_defaults();
}

void Scanner::apply_defaults() {
    if (config_.storage_root.empty()) config_.storage_root = "/storage/emulated/0";
    while (!config_.storage_root.empty() && config_.storage_root.back() == '/') {
        config_.storage_root.pop_back();
    }
    if (config_.roots.empty() && !config_.roots_explicit) {
        for (const char* dir : kDefaultRoots) {
            config_.roots.push_back(join(config_.storage_root, dir));
        }
    }
    if (config_.excludes.empty()) {
        for (const char* dir : kDefaultExcludes) config_.excludes.emplace_back(dir);
    }
    // Normalize once: strip leading/trailing slashes and drop empty entries.
    std::vector<std::string> normalized;
    for (const std::string& raw : config_.excludes) {
        std::string entry = raw;
        while (!entry.empty() && entry.front() == '/') entry.erase(entry.begin());
        while (!entry.empty() && entry.back() == '/') entry.pop_back();
        if (!entry.empty()) normalized.push_back(std::move(entry));
    }
    config_.excludes = std::move(normalized);
    if (config_.stability_ms < 0) config_.stability_ms = 0;
    if (config_.budget_ms <= 0) config_.budget_ms = 10 * 60 * 1000;
    if (config_.max_new_files <= 0) config_.max_new_files = 5000;
    if (config_.max_depth <= 0) config_.max_depth = 32;
}

bool Scanner::over_budget(int64_t started_ms) const {
    return fs_->mono_ms() - started_ms >= config_.budget_ms;
}

bool Scanner::excluded(const std::string& rel) const {
    for (const std::string& entry : config_.excludes) {
        if (rel == entry) return true;
        if (rel.size() > entry.size() && rel.compare(0, entry.size(), entry) == 0 &&
            rel[entry.size()] == '/') {
            return true;
        }
        // A bare component ("recycle") matches that directory name at any depth.
        if (entry.find('/') == std::string::npos && basename_of(rel) == entry) return true;
    }
    return false;
}

void Scanner::walk(const std::string& abs, const std::string& rel, int depth, int64_t started_ms,
                   ScanStats* stats, std::atomic<bool>* cancel, std::vector<Candidate>* out) {
    if (cancel && cancel->load()) {
        stats->cancelled = true;
        return;
    }
    if (over_budget(started_ms)) {
        stats->budget_hit = true;
        return;
    }
    std::vector<std::string> names;
    std::string err;
    if (!fs_->list_dir(abs, &names, &err)) {
        ++stats->errors;
        return;
    }
    std::sort(names.begin(), names.end());
    for (const std::string& name : names) {
        if (cancel && cancel->load()) {
            stats->cancelled = true;
            return;
        }
        if (over_budget(started_ms)) {
            stats->budget_hit = true;
            return;
        }
        if (name.empty() || name[0] == '.') {
            ++stats->skipped_excluded;  // hidden entries are never scanned
            continue;
        }
        const std::string child_abs = join(abs, name);
        const std::string child_rel = join(rel, name);
        const PathStat st = fs_->stat_path(child_abs);
        if (st.kind == PathStat::Kind::Dir) {
            if (depth >= config_.max_depth || excluded(child_rel)) {
                ++stats->skipped_excluded;
                continue;
            }
            ++stats->dirs;
            walk(child_abs, child_rel, depth + 1, started_ms, stats, cancel, out);
            if (stats->cancelled || stats->budget_hit) return;
        } else if (st.kind == PathStat::Kind::File) {
            ++stats->files;
            if (!has_media_extension(name)) {
                ++stats->skipped_ext;
                continue;
            }
            if (st.size <= 0) {
                ++stats->skipped_zero;
                continue;
            }
            if (config_.max_file_bytes > 0 && st.size > config_.max_file_bytes) {
                ++stats->skipped_excluded;
                continue;
            }
            ++stats->candidates;
            // Filter before max_new_files: otherwise a large library can keep
            // returning the same first page forever.
            if (config_.skip_local && config_.skip_local(child_abs, st.size, st.mtime)) {
                ++stats->skipped_origin;
                continue;
            }
            if (config_.camera_quiet_ms > 0 && camera_capture(child_rel)) {
                const auto now = std::chrono::duration_cast<std::chrono::milliseconds>(
                        std::chrono::system_clock::now().time_since_epoch()).count();
                const auto delay = capture_delay_ms(now,
                        st.mtime * 1000 + st.revision.modified_ns / 1000000,
                        st.revision.changed_s * 1000 + st.revision.changed_ns / 1000000,
                        config_.camera_quiet_ms);
                if (delay > 0) {
                    ++stats->skipped_unstable;
                    if (!stats->revisit_ms || delay < stats->revisit_ms) stats->revisit_ms = delay;
                    continue;
                }
            }
            if (config_.known && config_.known(child_rel, st.size, st.mtime)) {
                ++stats->skipped_dup;
                continue;
            }
            Candidate candidate;
            candidate.abs = child_abs;
            candidate.rel = child_rel;
            candidate.size = st.size;
            candidate.mtime = st.mtime;
            candidate.revision = st.revision;
            out->push_back(std::move(candidate));
            if (static_cast<int>(out->size()) >= config_.max_new_files) {
                stats->budget_hit = true;
                return;
            }
        }
    }
}

ScanStats Scanner::run(std::atomic<bool>* cancel) {
    ScanStats stats;
    const int64_t started = fs_->mono_ms();
    std::vector<Candidate> candidates;
    for (const std::string& root : config_.roots) {
        if (cancel && cancel->load()) {
            stats.cancelled = true;
            break;
        }
        if (over_budget(started)) {
            stats.budget_hit = true;
            break;
        }
        const PathStat st = fs_->stat_path(root);
        if (st.kind != PathStat::Kind::Dir) {
            ++stats.errors;
            continue;
        }
        std::string rel_base;
        const std::string& storage = config_.storage_root;
        if (root.size() > storage.size() && root.compare(0, storage.size(), storage) == 0 &&
            root[storage.size()] == '/') {
            rel_base = root.substr(storage.size() + 1);
        } else {
            size_t first = 0;
            while (first < root.size() && root[first] == '/') ++first;
            rel_base = root.substr(first);
        }
        ++stats.dirs;
        walk(root, rel_base, 0, started, &stats, cancel, &candidates);
        if (stats.cancelled || stats.budget_hit) break;
    }

    if (!stats.cancelled && !candidates.empty()) {
        int64_t remaining = config_.budget_ms - (fs_->mono_ms() - started);
        if (remaining <= 0) {
            stats.budget_hit = true;
        } else {
            const int64_t wait = std::min(config_.stability_ms, remaining);
            if (wait < config_.stability_ms) stats.budget_hit = true;
            fs_->sleep_ms(wait);
        }
    }

    const int64_t now_s = static_cast<int64_t>(time(nullptr));
    for (const Candidate& candidate : candidates) {
        if (cancel && cancel->load()) {
            stats.cancelled = true;
            break;
        }
        if (over_budget(started)) {
            stats.budget_hit = true;
            break;
        }
        const PathStat st = fs_->stat_path(candidate.abs);
        if (st.kind != PathStat::Kind::File || st.size <= 0 || st.size != candidate.size ||
            st.mtime != candidate.mtime || st.revision != candidate.revision) {
            if (config_.camera_quiet_ms > 0 && !stats.revisit_ms) stats.revisit_ms = 2000;
            ++stats.skipped_unstable;
            continue;
        }
        const bool seen = journal_ && journal_->seen(candidate.rel, st.size, st.mtime);
        if (config_.known ? config_.known(candidate.rel, st.size, st.mtime) : seen) {
            ++stats.skipped_dup;
            continue;
        }
        if (config_.enqueue && !config_.enqueue(candidate.rel, st.size, st.mtime)) {
            ++stats.errors;
            continue;
        }
        // Keep journal.log as a discovery index for restore/trash readers.
        // Legacy add-only rows are admitted above without duplicating the log.
        if (journal_ && !seen) {
            std::string err;
            if (!journal_->append_add(candidate.rel, st.size, st.mtime, now_s, &err)) {
                ++stats.errors;
                continue;
            }
            if (config_.on_queued) config_.on_queued(candidate.rel, st.size, st.mtime);
        }
        ++stats.queued;
    }
    return stats;
}

}  // namespace mgs
