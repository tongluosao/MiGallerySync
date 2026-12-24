#include "preview_guard.h"

#include <algorithm>
#include <chrono>
#include <cstdlib>
#include <cstring>
#include <limits>

#include "meta_snapshot.h"
#include "sqlite_ro.h"

namespace mgs::preview {
namespace {

constexpr const char* kMiCloudDbPath =
        "/data/data/com.miui.gallery/databases/gallery.db";
constexpr const char* kLocalColumn = "localFile";
constexpr const char* kThumbColumn = "thumbnailFile";

bool under_nine_tenths(int64_t disk_size, int64_t cloud_size) {
    if (disk_size <= 0 || cloud_size <= 0) return false;
    // disk_size < cloud_size * 9 / 10, without overflowing on absurd values.
    if (disk_size >= cloud_size) return false;
    return disk_size < (cloud_size / 10) * 9 + ((cloud_size % 10) * 9 + 9) / 10;
}

int64_t mono_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

// A thumbnail-only match wins over even an exact original-size match.
// Otherwise retaining the largest size implements the "any row" threshold.
void prefer_row(MiCloudRow* best, const MiCloudRow& row) {
    if (!best->found || (row.local_file.empty() && !row.thumbnail_file.empty()) ||
        row.cloud_size > best->cloud_size) *best = row;
}
struct LookupCtx {
    bool found = false;
    MiCloudRow row;
    std::string matched_column;
};

bool mi_row_cb(void* ctx, const SqliteRow& row) {
    auto* out = static_cast<LookupCtx*>(ctx);
    if (row.size() < 3) return false;
    MiCloudRow candidate;
    if (!mi_cloud_row_parse(row[0].text, row[1].text, row[2].text, out->matched_column,
                            &candidate)) return true;
    out->found = true;
    prefer_row(&out->row, candidate);
    return !out->row.local_file.empty() || out->row.thumbnail_file.empty();
}

}  // namespace

bool preview_rel_safe(const std::string& rel) {
    if (rel.empty() || rel.size() > 4096) return false;
    if (rel.front() == '/' || rel.back() == '/') return false;
    size_t begin = 0;
    while (begin <= rel.size()) {
        const size_t slash = rel.find('/', begin);
        const size_t end = slash == std::string::npos ? rel.size() : slash;
        if (end == begin) return false;  // "//" or an empty component
        const std::string part = rel.substr(begin, end - begin);
        if (part == "." || part == "..") return false;
        for (const char c : part) {
            const unsigned char u = static_cast<unsigned char>(c);
            if (c == '\\' || u < 0x20 || u == 0x7f) return false;
        }
        if (slash == std::string::npos) break;
        begin = slash + 1;
    }
    return true;
}

std::string preview_rel(const std::string& rel) {
    if (!preview_rel_safe(rel)) return std::string();
    return std::string(kPreviewDirName) + "/" + rel;
}

bool preview_rel_is_hidden(const std::string& rel) {
    const std::string prefix = std::string(kPreviewDirName) + "/";
    return rel.compare(0, prefix.size(), prefix) == 0;
}

std::string mi_cloud_sql(const std::string& column) {
    const std::string col = column == kThumbColumn ? kThumbColumn : kLocalColumn;
    return std::string("SELECT size,") + kLocalColumn + "," + kThumbColumn + " FROM cloud WHERE " +
           col + " = ?";
}

bool mi_cloud_row_parse(const std::string& size_text, const std::string& local_file,
                        const std::string& thumbnail_file, const std::string& matched_column,
                        MiCloudRow* out) {
    if (out == nullptr) return false;
    MiCloudRow row;
    row.found = true;
    row.local_file = local_file;
    row.thumbnail_file = thumbnail_file;
    row.matched_thumbnail = matched_column == kThumbColumn;
    if (!size_text.empty()) {
        char* end = nullptr;
        const long long value = std::strtoll(size_text.c_str(), &end, 10);
        if (end != size_text.c_str() && value > 0) row.cloud_size = static_cast<int64_t>(value);
    }
    *out = row;
    return true;
}

bool mi_native_preview(const MiCloudRow& row, int64_t disk_size) {
    if (!row.found) return false;
    if (under_nine_tenths(disk_size, row.cloud_size)) return true;
    // Gallery moved the local representation to the preview: the row carries this
    // path as thumbnailFile only and has no localFile at all.
    if (row.local_file.empty() && !row.thumbnail_file.empty()) return true;
    return false;
}

SnapshotMiCloudDb::SnapshotMiCloudDb(std::string data_dir, std::string source_db) {
    cache_.dir = snapshot_dir_for(data_dir);
    cache_.source_db = source_db.empty() ? std::string(kMiCloudDbPath) : std::move(source_db);
    policy_.max_age_ms = 5000;
}

bool SnapshotMiCloudDb::lookup(const std::string& abs_path, const std::string& storage_root,
                               MiCloudRow* out, std::string* why) {
    if (out == nullptr) {
        if (why) *why = "bad_args";
        return false;
    }
    *out = MiCloudRow{};
    const std::vector<std::string> forms = meta_path_forms(abs_path, storage_root);
    if (forms.empty()) {
        if (why) *why = "no_path";
        return false;
    }
    std::lock_guard<std::mutex> lock(mu_);
    for (const std::string& form : forms) {
        for (const char* column : {kLocalColumn, kThumbColumn}) {
            LookupCtx ctx;
            ctx.matched_column = column;
            const std::string sql = mi_cloud_sql(column);
            const SnapshotQueryResult result =
                    snapshot_query(&cache_, sql.c_str(), form.c_str(), mi_row_cb, &ctx, mono_ms(),
                                   policy_);
            if (!result.ok) {
                last_error_ = result.error.empty() ? "snapshot" : result.error;
                if (why) *why = last_error_;
                return false;
            }
            if (ctx.found) {
                prefer_row(out, ctx.row);
                if (out->local_file.empty() && !out->thumbnail_file.empty()) {
                    last_error_.clear();
                    return true;
                }
            }
        }
    }
    last_error_.clear();
    return true;
}

std::string SnapshotMiCloudDb::last_error() const {
    std::lock_guard<std::mutex> lock(mu_);
    return last_error_;
}

MiPreviewGuard::MiPreviewGuard(bool enabled, MiCloudDb* db, std::string storage_root)
    : enabled_(enabled), db_(db), storage_root_(std::move(storage_root)) {}

const char* MiPreviewGuard::check(const std::string& abs_path, int64_t disk_size) {
    if (!enabled_ || db_ == nullptr || abs_path.empty() || disk_size <= 0) return "";
    MiCloudRow row;
    std::string why;
    const bool ok = db_->lookup(abs_path, storage_root_, &row, &why);
    std::lock_guard<std::mutex> lock(mu_);
    ++checks_;
    if (!ok) {
        ++misses_;
        last_error_ = why.empty() ? "lookup" : why;
        // Fail-open: an unreadable row cannot prove anything, so the upload keeps
        // its normal path (and the P2.8 ledger guard still applies).
        return "";
    }
    if (!row.found) {
        ++misses_;
        last_error_.clear();
        return "";
    }
    last_error_.clear();
    if (!mi_native_preview(row, disk_size)) return "";
    ++skips_;
    return "mi_native_preview";
}

int MiPreviewGuard::checks() const {
    std::lock_guard<std::mutex> lock(mu_);
    return checks_;
}

int MiPreviewGuard::skips() const {
    std::lock_guard<std::mutex> lock(mu_);
    return skips_;
}

int MiPreviewGuard::misses() const {
    std::lock_guard<std::mutex> lock(mu_);
    return misses_;
}

std::string MiPreviewGuard::last_error() const {
    std::lock_guard<std::mutex> lock(mu_);
    return last_error_;
}

}  // namespace mgs::preview
