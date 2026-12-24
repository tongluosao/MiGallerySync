// mgs-meta/2 remote backfill engine. See meta_backfill.h and
// metadata-v2-spec.md §8/§9.
#include "meta_backfill.h"
#include "dav_verify.h"

#include "json_lite.h"
#include "meta_snapshot.h"
#include "origin_ledger.h"
#include "restore.h"
#include "sidecar_v2.h"

#include <algorithm>
#include <chrono>
#include <cstring>
#include <deque>
#include <set>

#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#include <sys/stat.h>
#else
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

namespace mgs::meta_v2 {

namespace {

constexpr int kMaxDepth = 4;
constexpr size_t kMaxTreeItems = 60000;
constexpr size_t kMaxMetaRead = kMaxMetaBytes;
constexpr size_t kMaxHashRead = 4096;
constexpr int kMaxFilesCap = 100000;

bool is_hex64(const std::string& s) {
    if (s.size() != 64) return false;
    for (char c : s) {
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
    }
    return true;
}

bool remove_file(const std::string& path) {
    if (path.empty()) return false;
#ifdef _WIN32
    return ::remove(path.c_str()) == 0;
#else
    return ::unlink(path.c_str()) == 0;
#endif
}

std::string base_path_of(const dav::Url& base) {
    std::string prefix = dav::normalize_root(base.path);
    return prefix;
}

std::string trim_slashes(std::string s) {
    while (s.size() > 1 && s.back() == '/') s.pop_back();
    return s;
}

// "<base>/<root>" with exactly one slash between the pieces.
std::string join_base_root(const std::string& base, const std::string& root) {
    std::string b = trim_slashes(base);
    if (b == "/") b.clear();
    std::string r = root;
    if (r.empty() || r.front() != '/') r = "/" + r;
    r = trim_slashes(r);
    return b + r;
}

// Parse a PROPFIND Depth:1 response into entries relative to collection_path
// (decoded, no trailing slash). Each entry carries rel, is_collection.
struct ListEntry {
    std::string rel;
    bool is_collection = false;
};

bool parse_list_entries(const std::string& xml, const std::string& collection_path,
                        std::vector<ListEntry>* out) {
    if (!out) return false;
    out->clear();
    const std::string base = trim_slashes(collection_path);
    std::string lower = xml;
    for (char& ch : lower) ch = static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
    size_t pos = 0;
    int responses = 0;
    while (pos < lower.size()) {
        size_t open = lower.find("<", pos);
        if (open == std::string::npos) break;
        // Match any namespace prefix: <[prefix:]response ...>
        size_t name_start = open + 1;
        if (name_start < lower.size() && lower[name_start] == '/') {
            pos = name_start + 1;
            continue;
        }
        size_t name_end = name_start;
        while (name_end < lower.size() && ((lower[name_end] >= 'a' && lower[name_end] <= 'z') ||
                                           lower[name_end] == ':' || lower[name_end] == '_' ||
                                           (lower[name_end] >= '0' && lower[name_end] <= '9'))) {
            ++name_end;
        }
        const std::string qname = lower.substr(name_start, name_end - name_start);
        const std::string local = qname.substr(qname.find(':') == std::string::npos ? 0 : qname.find(':') + 1);
        const size_t tag_end = lower.find('>', name_end);
        if (tag_end == std::string::npos) break;
        const bool self_closing = tag_end > 0 && lower[tag_end - 1] == '/';
        if (local != "response" || self_closing) {
            pos = tag_end + 1;
            continue;
        }
        // Find the matching </...response> (no nesting of response elements).
        const std::string close_q = "</" + qname;
        size_t close = lower.find(close_q, tag_end + 1);
        if (close == std::string::npos) close = lower.size();
        const std::string block = xml.substr(tag_end + 1, close - (tag_end + 1));
        const std::string lblock = lower.substr(tag_end + 1, close - (tag_end + 1));
        pos = close + 1;
        ++responses;
        // href = first <...:href>
        std::string href;
        {
            size_t h = 0;
            while ((h = lblock.find("href>", h)) != std::string::npos) {
                const size_t hname = lblock.rfind('<', h);
                if (hname == std::string::npos) break;
                const size_t gt = lblock.find('>', h);
                if (gt == std::string::npos) break;
                const size_t hclose = lblock.find("</", gt);
                if (hclose == std::string::npos) break;
                href = block.substr(gt + 1, hclose - gt - 1);
                break;
            }
        }
        if (href.empty()) continue;
        // XML entities: &amp; &lt; &gt; &quot; &apos; and numeric.
        std::string dh;
        for (size_t i = 0; i < href.size();) {
            if (href[i] == '&') {
                size_t semi = href.find(';', i);
                if (semi != std::string::npos && semi - i <= 10) {
                    const std::string ent = href.substr(i + 1, semi - i - 1);
                    if (ent == "amp") { dh.push_back('&'); i = semi + 1; continue; }
                    if (ent == "lt") { dh.push_back('<'); i = semi + 1; continue; }
                    if (ent == "gt") { dh.push_back('>'); i = semi + 1; continue; }
                    if (ent == "quot") { dh.push_back('"'); i = semi + 1; continue; }
                    if (ent == "apos") { dh.push_back('\''); i = semi + 1; continue; }
                    if (!ent.empty() && ent[0] == '#') {
                        unsigned long code = 0;
                        try {
                            code = (ent.size() > 1 && (ent[1] == 'x' || ent[1] == 'X'))
                                       ? std::stoul(ent.substr(2), nullptr, 16)
                                       : std::stoul(ent.substr(1));
                        } catch (...) {
                            code = 0;
                        }
                        if (code >= 0x20 && code < 0x80) {
                            dh.push_back(static_cast<char>(code));
                            i = semi + 1;
                            continue;
                        }
                    }
                }
            }
            dh.push_back(href[i]);
            ++i;
        }
        std::string norm = dav::href_path(dh);
        const bool trailing_slash = norm.size() > 1 && norm.back() == '/';
        norm = trim_slashes(norm);
        if (norm == base) continue;  // the collection itself
        std::string rel;
        if (base == "/") {
            if (norm.size() < 2 || norm[0] != '/') continue;
            rel = norm.substr(1);
        } else {
            if (norm.size() <= base.size() || norm.compare(0, base.size(), base) != 0) continue;
            if (norm[base.size()] != '/') continue;
            rel = norm.substr(base.size() + 1);
        }
        if (rel.empty()) continue;
        ListEntry e;
        e.rel = rel;
        // <resourcetype><collection/></resourcetype> or trailing slash.
        bool coll = trailing_slash;
        size_t rt = lblock.find("resourcetype");
        if (rt != std::string::npos) {
            size_t rt_end = lblock.find("</", rt);
            if (rt_end != std::string::npos) {
                const size_t rt_close = lblock.find(">", rt_end + 2);
                // handle </a:resourcetype>
                const size_t local_close = lblock.find("resourcetype>", rt_end);
                (void)rt_close;
                if (local_close != std::string::npos &&
                    lblock.find("collection", rt) < local_close) {
                    coll = true;
                }
            }
        }
        e.is_collection = coll;
        out->push_back(std::move(e));
    }
    return responses > 0;
}

bool path_has_dot_component(const std::string& rel) {
    size_t start = 0;
    while (start <= rel.size()) {
        size_t slash = rel.find('/', start);
        const std::string comp = rel.substr(start, slash == std::string::npos ? std::string::npos : slash - start);
        if (!comp.empty() && comp[0] == '.') return true;
        if (slash == std::string::npos) break;
        start = slash + 1;
    }
    return false;
}

}  // namespace

// ---------------------------------------------------------------------------
// Gate

bool MetaBackfill::gate_ok(const GuardState& guard) { return skip_reason(guard).empty(); }

std::string MetaBackfill::skip_reason(const GuardState& guard) {
    if (!guard.config_valid) return "config_invalid";
    if (guard.safe_lock || guard.crash_flag) return "sentinel";
    if (!guard.meta_enabled) return "meta_disabled";
    if (!guard.meta_backfill_enabled) return "backfill_disabled";
    if (guard.mode == Mode::ReadOnly) return "read_only";
    if (guard.webdav_url.empty()) return "no_url";
    dav::Url url;
    std::string err;
    if (!dav::parse_url(guard.webdav_url, &url, &err)) return "invalid_url";
    if (url.scheme != "http" && url.scheme != "https") return "invalid_url";
    if (url.host.empty()) return "invalid_url";
    return std::string();
}

MetaBackfill::MetaBackfill(BackfillConfig config, std::function<void(const std::string&)> log)
    : config_(std::move(config)), log_(std::move(log)) {
    config_.remote_root = dav::normalize_root(config_.remote_root);
    if (config_.remote_root.empty()) config_.remote_root = "/MiGallerySync";
    if (config_.interval_ms < 60000) config_.interval_ms = 60000;
    if (config_.interval_ms > 86400000) config_.interval_ms = 86400000;
    if (config_.max_files < 0) config_.max_files = 0;
    if (config_.max_files > kMaxFilesCap) config_.max_files = kMaxFilesCap;
    if (config_.throttle_ms < 0) config_.throttle_ms = 0;
    if (config_.throttle_ms > 10000) config_.throttle_ms = 10000;
    // Dedicated connection options: never share the upload/download slots.
    config_.dav_options.connect_timeout_ms = 15000;
    config_.dav_options.io_timeout_ms = 30000;
    config_.dav_options.metadata_timeout_ms = 30000;
    config_.dav_options.transfer_timeout_ms = 120000;
    config_.dav_options.max_body_bytes = 64 * 1024;
    config_.dav_options.keepalive = true;
    config_.dav_options.cancel = nullptr;
}

MetaBackfill::~MetaBackfill() { stop(); }

void MetaBackfill::set_clock(std::function<int64_t()> clock_ms) { clock_ = std::move(clock_ms); }
void MetaBackfill::set_sleeper(std::function<void(int64_t)> sleeper_ms) { sleeper_ = std::move(sleeper_ms); }

bool MetaBackfill::parse_base() {
    std::lock_guard<std::mutex> lock(base_mu_);
    base_ok_ = false;
    base_err_.clear();
    if (config_.base_url.empty()) {
        base_err_ = "no_url";
        return false;
    }
    dav::Url url;
    std::string err;
    if (!dav::parse_url(config_.base_url, &url, &err)) {
        base_err_ = "bad_url";
        return false;
    }
    // Credentials may live in the URL userinfo or in the separate fields.
    if (!url.has_userinfo && !config_.user.empty()) {
        url.user = config_.user;
        url.pass = config_.pass;
        url.has_userinfo = true;
    }
    base_ = std::move(url);
    base_ok_ = true;
    return true;
}

int64_t MetaBackfill::now_ms() const {
    if (clock_) return clock_();
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

void MetaBackfill::sleep_ms(int64_t ms) {
    if (ms <= 0) return;
    if (sleeper_) {
        sleeper_(ms);
        return;
    }
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(ms);
    for (;;) {
        if (cancelled()) return;
        std::unique_lock<std::mutex> lock(mu_);
        const auto now = std::chrono::steady_clock::now();
        if (now >= deadline) return;
        cv_.wait_for(lock, std::min<std::chrono::steady_clock::duration>(
                               deadline - now, std::chrono::milliseconds(50)));
    }
}

bool MetaBackfill::cancelled() const { return stop_ || cancel_.load(); }

void MetaBackfill::log(const std::string& line) {
    std::lock_guard<std::mutex> lock(log_mu_);
    if (!config_.data_dir.empty()) engine_log(config_.data_dir.c_str(), "%s", line.c_str());
    if (log_) log_(line);
}

// ---------------------------------------------------------------------------
// URLs / options

dav::Url MetaBackfill::url_for(const std::string& rel) const {
    std::lock_guard<std::mutex> lock(base_mu_);
    dav::Url url = base_;
    if (url.path.empty() || url.path[0] != '/') url.path = "/" + url.path;
    std::string path = join_base_root(base_path_of(base_), config_.remote_root);
    if (!rel.empty()) path += "/" + rel;
    url.path = dav::encode_path(path);
    url.query.clear();
    return url;
}

dav::Url MetaBackfill::meta_url(const std::string& rel, const std::string& dir) const {
    std::lock_guard<std::mutex> lock(base_mu_);
    dav::Url url = base_;
    if (url.path.empty() || url.path[0] != '/') url.path = "/" + url.path;
    std::string path = join_base_root(base_path_of(base_), config_.remote_root) + "/.mgs-meta";
    if (!dir.empty()) path += "/" + dir;
    if (!rel.empty()) path += "/" + rel + ".mgs-meta.json";
    url.path = dav::encode_path(path);
    url.query.clear();
    return url;
}

dav::Url MetaBackfill::hash_url(const std::string& rel) const {
    std::lock_guard<std::mutex> lock(base_mu_);
    dav::Url url = base_;
    if (url.path.empty() || url.path[0] != '/') url.path = "/" + url.path;
    std::string path = join_base_root(base_path_of(base_), config_.remote_root) + "/.mgs-hashes/" + rel + ".sha256";
    url.path = dav::encode_path(path);
    url.query.clear();
    return url;
}

dav::Options MetaBackfill::options_for(bool transfer) const {
    dav::Options o = config_.dav_options;
    o.cancel = nullptr;
    if (transfer) {
        o.max_body_bytes = 0;  // streaming reads to fd; not buffered
    } else {
        o.max_body_bytes = 64 * 1024;
    }
    return o;
}

// ---------------------------------------------------------------------------
// Remote enumeration

bool MetaBackfill::enumerate_remote(RemoteTree* tree) {
    if (!tree) return false;
    tree->media.clear();
    tree->sidecars.clear();
    if (cancelled()) return false;
    const dav::Url root_url = url_for(std::string());
    dav::Result res = dav::propfind_list(root_url, 1, options_for(false));
    if (res.error != dav::Error::Ok || res.status < 200 || res.status >= 300) {
        log("event=meta_backfill_enum_fail depth=0 error=" + std::string(dav::error_name(res.error)) +
            " status=" + std::to_string(res.status));
        return false;
    }
    std::vector<ListEntry> root_entries;
    const std::string root_collection = dav::href_path(root_url.path);
    if (!parse_list_entries(res.body, root_collection, &root_entries)) {
        log("event=meta_backfill_enum_fail depth=0 error=bad_xml");
        return false;
    }
    bool have_meta_dir = false;
    for (const ListEntry& le : root_entries) {
        if (cancelled()) break;
        if (le.rel == ".mgs-meta" && le.is_collection) {
            have_meta_dir = true;
            continue;
        }
        if (le.is_collection) {
            if (tree->media.size() + tree->sidecars.size() >= kMaxTreeItems) continue;
            enumerate_dir(le.rel, 1, tree);
            continue;
        }
        if (path_has_dot_component(le.rel)) continue;
        if (tree->media.size() + tree->sidecars.size() >= kMaxTreeItems) continue;
        Entry e;
        e.rel = le.rel;
        tree->media.push_back(std::move(e));
    }
    if (have_meta_dir) {
        // Walk the hidden sidecar collection: <root>/.mgs-meta mirrors the
        // media directories and stores <rel>.mgs-meta.json.
        std::deque<std::pair<std::string, int>> pending;
        pending.push_back({std::string(), 0});
        while (!pending.empty() && !cancelled()) {
            const auto dir = pending.front().first;
            const int depth = pending.front().second;
            pending.pop_front();
            const dav::Url u = meta_url(std::string(), dir);
            dav::Result r = dav::propfind_list(u, 1, options_for(false));
            if (r.error != dav::Error::Ok || r.status < 200 || r.status >= 300) continue;
            std::vector<ListEntry> entries;
            if (!parse_list_entries(r.body, dav::href_path(u.path), &entries)) continue;
            for (const ListEntry& le : entries) {
                if (le.is_collection) {
                    if (depth < kMaxDepth) pending.push_back({dir.empty() ? le.rel : dir + "/" + le.rel, depth + 1});
                    continue;
                }
                std::string key = le.rel;
                const std::string suffix = ".mgs-meta.json";
                if (key.size() > suffix.size() && key.compare(key.size() - suffix.size(), suffix.size(), suffix) == 0) {
                    key = key.substr(0, key.size() - suffix.size());
                }
                const std::string full = dir.empty() ? key : dir + "/" + key;
                tree->sidecars.push_back(full);
            }
        }
    }
    return true;
}

bool MetaBackfill::enumerate_dir(const std::string& rel_dir, int depth, RemoteTree* tree) {
    if (!tree || depth > kMaxDepth) return false;
    if (cancelled()) return false;
    const dav::Url url = url_for(rel_dir);
    dav::Result res = dav::propfind_list(url, 1, options_for(false));
    if (res.error != dav::Error::Ok || res.status < 200 || res.status >= 300) {
        log("event=meta_backfill_enum_fail depth=" + std::to_string(depth));
        return false;
    }
    std::vector<ListEntry> entries;
    if (!parse_list_entries(res.body, dav::href_path(url.path), &entries)) return false;
    for (const ListEntry& le : entries) {
        if (cancelled()) return false;
        const std::string rel = rel_dir + "/" + le.rel;
        if (le.is_collection) {
            if (depth < kMaxDepth) enumerate_dir(rel, depth + 1, tree);
            continue;
        }
        if (path_has_dot_component(rel)) continue;
        if (tree->media.size() + tree->sidecars.size() >= kMaxTreeItems) return true;
        Entry e;
        e.rel = rel;
        tree->media.push_back(std::move(e));
    }
    return true;
}

// ---------------------------------------------------------------------------
// HTTP helpers

MetaBackfill::Fetch MetaBackfill::fetch_meta(const std::string& rel) {
    Fetch f;
    const dav::Url url = meta_url(rel);
    dav::Request req;
    req.method = "GET";
    req.sidecar_get = true;
    req.url = url;
    dav::Result res = dav::request(req, options_for(false));
    if (res.error == dav::Error::HttpStatus) {
        if (res.status == 404) {
            f.missing = true;
            f.reason = "not_found";
            return f;
        }
        f.reason = "http_" + std::to_string(res.status);
        return f;
    }
    if (res.error != dav::Error::Ok) {
        if (res.error == dav::Error::BodyTooLarge) {
            // F26: an oversized sidecar is invalid content (same contract as
            // Java readRaw and parse_sidecar_body), not a transient read error.
            f.invalid = true;
            f.reason = "invalid_size";
        } else if (res.error == dav::Error::Timeout) {
            f.reason = "timeout";
        } else if (res.error == dav::Error::Cancelled) {
            f.reason = "cancelled";
        } else {
            f.reason = dav::error_name(res.error);
        }
        return f;
    }
    if (res.status == 404) {
        f.missing = true;
        f.reason = "not_found";
        return f;
    }
    if (res.status != 200) {
        f.reason = "http_" + std::to_string(res.status);
        return f;
    }
    if (res.body.size() > kMaxMetaRead) {
        // F26: >32768 bytes is invalid_size (invalid), never a read failure.
        f.invalid = true;
        f.reason = "invalid_size";
        return f;
    }
    f.ok = true;
    f.body = std::move(res.body);
    return f;
}

MetaBackfill::Fetch MetaBackfill::fetch_hash_sidecar(const std::string& rel) {
    Fetch f;
    const dav::Url url = hash_url(rel);
    dav::Request req;
    req.method = "GET";
    req.sidecar_get = true;
    req.url = url;
    dav::Result res = dav::request(req, options_for(false));
    if (res.error == dav::Error::HttpStatus) {
        if (res.status == 404) {
            f.missing = true;
            f.reason = "not_found";
            return f;
        }
        f.reason = "http_" + std::to_string(res.status);
        return f;
    }
    if (res.error != dav::Error::Ok) {
        f.reason = res.error == dav::Error::Timeout ? "timeout" : dav::error_name(res.error);
        return f;
    }
    if (res.status == 404) {
        f.missing = true;
        f.reason = "not_found";
        return f;
    }
    if (res.status != 200) {
        f.reason = "http_" + std::to_string(res.status);
        return f;
    }
    if (res.body.size() > kMaxHashRead) {
        f.reason = "too_large";
        return f;
    }
    f.ok = true;
    f.body = std::move(res.body);
    return f;
}

bool MetaBackfill::propfind_size(const std::string& rel, int64_t* size, std::string* reason) {
    const dav::Url url = url_for(rel);
    dav::Result res = dav::propfind_resource(url, options_for(false));
    if (res.error == dav::Error::HttpStatus) {
        if (reason) *reason = res.status == 404 ? "not_found" : "http_" + std::to_string(res.status);
        return false;
    }
    if (res.error != dav::Error::Ok) {
        if (reason) *reason = res.error == dav::Error::Timeout ? "timeout" : dav::error_name(res.error);
        return false;
    }
    if (res.status >= 200 && res.status < 300 && res.content_length >= 0) {
        if (size) *size = res.content_length;
        return true;
    }
    if (reason) *reason = "http_" + std::to_string(res.status);
    return false;
}

bool MetaBackfill::remote_sha256(const std::string& rel, int64_t size, std::string* sha,
                                 std::string* reason, bool* cancelled_out) {
    if (cancelled_out) *cancelled_out = false;
    std::string why;
    const bool ok = dav::read_original_digest(url_for(rel), options_for(true), size, sha, &why);
    if (!ok && cancelled_out) *cancelled_out = why == "Cancelled" || why == "cancelled";
    if (!ok && reason) *reason = why;
    return ok;
}

// ---------------------------------------------------------------------------
// Local resolution

bool MetaBackfill::local_exists(const std::string& rel, std::string* abs, int64_t* size,
                                 int64_t* mtime_ms) const {
    if (!valid_rel(rel)) return false;
    auto try_path = [&](const std::string& path) -> bool {
#ifdef _WIN32
        struct _stat64 st {};
        if (::_stat64(path.c_str(), &st) != 0 || !(st.st_mode & _S_IFREG)) return false;
        if (abs) *abs = path;
        if (size) *size = static_cast<int64_t>(st.st_size);
        if (mtime_ms) *mtime_ms = static_cast<int64_t>(st.st_mtime) * 1000;
#else
        struct stat st {};
        if (::lstat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) return false;
        if (abs) *abs = path;
        if (size) *size = static_cast<int64_t>(st.st_size);
        if (mtime_ms) *mtime_ms = static_cast<int64_t>(st.st_mtime) * 1000;
#endif
        return true;
    };
    std::vector<std::string> roots;
    if (!config_.storage_root.empty()) roots.push_back(config_.storage_root);
    for (const auto& d : config_.scan_dirs) {
        if (!d.empty()) roots.push_back(d);
    }
    for (const auto& root : roots) {
        std::string base = root;
        while (base.size() > 1 && base.back() == '/') base.pop_back();
        if (try_path(base + "/" + rel)) return true;
    }
    // Downloaded-origin ledger: absolute paths; accept one whose suffix is "/rel".
    origin::Index index;
    if (origin::load_downloaded(config_.data_dir, &index)) {
        const std::string suffix = "/" + rel;
        for (const auto& kv : index) {
            const std::string& p = kv.first;
            if (p.size() <= suffix.size()) continue;
            if (p.compare(p.size() - suffix.size(), suffix.size(), suffix) != 0) continue;
            if (try_path(p)) return true;
        }
    }
    return false;
}

// ---------------------------------------------------------------------------
// Per-entry algorithm (§8.2)

std::string MetaBackfill::write_sidecar(const std::string& rel, const std::string& body,
                                        bool* upgraded, std::string* reason) {
    // PUT the sidecar under <root>/.mgs-meta/<rel>.mgs-meta.json, creating the
    // parent collections (MKCOL 405/3xx = already there) first. A failed MKCOL
    // still tries the direct PUT (putWithDirFallback semantics).
    const dav::Url url = meta_url(rel);
    dav::Options o = options_for(false);
    (void)dav::ensure_sidecar_parent(url, o);
    dav::Request req;
    req.method = "PUT";
    req.url = url;
    req.body = body.data();
    req.body_len = body.size();
    req.headers.push_back({"Content-Type", "application/json"});
    dav::Result res = dav::request(req, o);
    if (res.error != dav::Error::Ok) {
        if (reason) *reason = res.error == dav::Error::Timeout ? "timeout" : dav::error_name(res.error);
        return std::string();
    }
    if (res.status < 200 || res.status >= 300) {
        if (reason) *reason = "http_" + std::to_string(res.status);
        return std::string();
    }
    // Verify the stored sidecar by PROPFIND on the sidecar URL itself (not the
    // original), per §7.1 "after PUT PROPFIND size==generated bytes".
    int64_t stored = -1;
    {
        dav::Result pr = dav::propfind_resource(url, o);
        if (pr.error != dav::Error::Ok || pr.status < 200 || pr.status >= 300 || pr.content_length < 0) {
            if (reason) *reason = pr.error == dav::Error::HttpStatus ? ("http_" + std::to_string(pr.status))
                                                                    : std::string("verify_failed");
            return std::string();
        }
        stored = pr.content_length;
    }
    if (stored != static_cast<int64_t>(body.size())) {
        if (reason) *reason = "verify_length";
        return std::string();
    }
    const Fetch stored_body = fetch_meta(rel);
    if (!stored_body.ok || stored_body.body != body) {
        if (reason) *reason = "verify_content";
        return {};
    }
    (void)upgraded;
    return std::string("ok");
}

static bool media_matches(const Media& stored, const Media& current) {
    if (current.has_width && current.has_height &&
        (!stored.has_width || !stored.has_height || stored.width != current.width ||
         stored.height != current.height)) return false;
    return !current.video || !current.has_rot || (stored.has_rot && stored.rot == current.rot);
}

MetaBackfill::Action MetaBackfill::process_entry(const std::string& rel, std::string* detail,
                                                  bool* upgraded_out, std::string* written_sha) {
    if (upgraded_out) *upgraded_out = false;
    if (written_sha) written_sha->clear();
    // Done key rel|sha256 is checked first (local stat + sha only, zero remote
    // requests): an already-backfilled (rel, sha) pair costs nothing but the
    // local hash even when the remote tree is re-walked.
    std::string local;
    int64_t local_size = 0, local_mtime_ms = 0;
    const bool have_local = local_exists(rel, &local, &local_size, &local_mtime_ms);
    std::string local_sha;
    if (have_local && meta_sha256_file(local, &local_sha, nullptr) && is_hex64(local_sha)) {
        State state;
        load_state(config_.data_dir, &state);
        if (state_done_has(&state, rel, local_sha)) {
            if (detail) *detail = "skip_idempotent";
            return Action::Done;
        }
    }
    int64_t remote_size = -1;
    {
        std::string preason;
        if (!propfind_size(rel, &remote_size, &preason)) {
            if (detail) *detail = preason.empty() ? "propfind_failed" : preason;
            return Action::Missing;
        }
    }
    if (!have_local) {
        if (detail) *detail = "no_local_original";
        return Action::NoLocal;
    }
    if (local_size != remote_size) {
        if (detail) *detail = "mismatch_length";
        return Action::MismatchLength;
    }
    if (!is_hex64(local_sha) || !meta_sha256_file(local, &local_sha, nullptr)) {
        if (detail) *detail = "io";
        return Action::Error;
    }
    std::string remote_sha;
    bool have_remote_sha = false;
    {
        Fetch hf = fetch_hash_sidecar(rel);
        if (hf.ok) {
            std::string hs;
            int64_t hlen = -1;
            if (parse_hash_sidecar(hf.body, &hs, &hlen) && is_hex64(hs) && hlen == remote_size) {
                remote_sha = hs;
                have_remote_sha = true;
            }
        }
    }
    const bool used_hash_cache = have_remote_sha;
    if (!have_remote_sha) {
        bool was_cancelled = false;
        std::string rreason;
        std::string full_sha;
        if (!remote_sha256(rel, remote_size, &full_sha, &rreason, &was_cancelled)) {
            if (was_cancelled) {
                if (detail) *detail = "cancelled";
                return Action::Cancelled;
            }
            if (detail) *detail = rreason.empty() ? "sha_read_failed" : rreason;
            return Action::Error;
        }
        remote_sha = full_sha;
        have_remote_sha = is_hex64(remote_sha);
    }
    if (!have_remote_sha || remote_sha != local_sha) {
        if (detail) *detail = "mismatch_sha256";
        return Action::MismatchSha;
    }
    Fetch sf = fetch_meta(rel);
    if (!sf.ok && !sf.missing) {
        if (detail) *detail = sf.reason.empty() ? "read_failed" : sf.reason;
        // F26: oversized sidecar (BodyTooLarge or body > kMaxMetaRead) is
        // invalid content -> meta_invalid, 0 PUT, existing bytes untouched.
        return sf.invalid ? Action::Invalid : Action::Error;
    }
    const bool no_sidecar = sf.missing;
    ReadResult rr;
    bool sidecar_v1 = false;
    if (!no_sidecar) {
        rr = parse_sidecar_body(sf.body);
        if (!rr.ok) {
            if (detail) *detail = rr.reason.empty() ? "bad_json" : rr.reason;
            return Action::Invalid;
        }
        sidecar_v1 = rr.meta.schema == 1;
        std::string existing_sha = rr.meta.has_sha ? rr.meta.sha256 : std::string();
        if (rr.meta.schema == 2) {
            if (rr.meta.length == remote_size && rr.meta.sha256 == local_sha) {
                Media media;
                Embedded embedded;
                probe_local_file(local, rel, nullptr, &media, &embedded, nullptr, now_ms());
                if (sidecar_complete(rr.meta, embedded) && media_matches(rr.meta.media, media)) {
                    if (detail) *detail = "skip_idempotent";
                    return Action::Done;
                }
                // Complete-incomplete v2 with a matching binding: regenerate
                // from local + baseline (preserve taken).
            } else if (!existing_sha.empty() && existing_sha != local_sha) {
                if (detail) *detail = "meta_conflict";
                return Action::Conflict;
            } else if (rr.meta.length != remote_size) {
                // v2 bound to different bytes (length) -> stale/conflict: never overwrite.
                if (detail) *detail = "meta_stale";
                return Action::ConflictStale;
            }
        } else {
            // v1 sidecar: upgrade only when its sha is absent/equal and its
            // length matches the remote bytes (the remote original we just
            // proved equals local).
            if (!existing_sha.empty() && existing_sha != local_sha) {
                if (detail) *detail = "meta_conflict";
                return Action::Conflict;
            }
            if (rr.meta.length != remote_size) {
                if (detail) *detail = "meta_stale";
                return Action::ConflictStale;
            }
        }
    }
    // Generate v2 from local + (v1/v2 baseline when present; taken preserved).
    MetaV2 meta;
    std::string reason;
    const MetaV2* baseline = no_sidecar ? nullptr : &rr.meta;
    if (!build_for_local(local, rel, remote_size, local_sha, local_mtime_ms, nullptr, baseline, &meta,
                         &reason)) {
        if (detail) *detail = reason.empty() ? "bad_field" : reason;
        return Action::Invalid;
    }
    if (sidecar_v1) meta.previous_schema = "mgs-meta/1";
    std::string body;
    if (!encode(meta, &body, &reason)) {
        if (detail) *detail = reason.empty() ? "invalid_too_large" : reason;
        return Action::Invalid;
    }
    std::string wreason;
    // A hash sidecar may still describe a different, same-sized object.
    if (used_hash_cache && !remote_sha256(rel, remote_size, &remote_sha, &wreason, nullptr)) {
        if (detail) *detail = "sha_read_failed";
        return Action::Error;
    }
    std::string latest;
    if (remote_sha != local_sha || !meta_sha256_file(local, &latest, nullptr) || latest != local_sha) {
        if (detail) *detail = "mismatch_sha256";
        return Action::MismatchSha;
    }
    const std::string wrote = write_sidecar(rel, body, &sidecar_v1, &wreason);
    if (wrote.empty()) {
        if (detail) *detail = wreason.empty() ? "write_failed" : wreason;
        return Action::Error;
    }
    if (detail) *detail = sidecar_v1 ? "upgraded" : "written";
    if (upgraded_out) *upgraded_out = sidecar_v1;
    if (written_sha) *written_sha = local_sha;
    return Action::Ok;
}

// ---------------------------------------------------------------------------
// §9 pendingMetaWrites (upload sidecar writes that failed earlier)

void MetaBackfill::process_pending(State* state, int* writes, bool* mutated) {
    if (!state || state->pending.empty()) return;
    std::vector<PendingWrite> snapshot = state->pending;
    for (const PendingWrite& p : snapshot) {
        if (cancelled()) return;
        if (!p.rel.empty() && state->failed.find(p.rel) != state->failed.end()) continue;
        if (!valid_rel(p.rel) || !is_hex64(p.sha256)) continue;
        if (state_done_has(state, p.rel, p.sha256)) {
            state_remove_pending(state, p.rel, p.sha256);
            if (mutated) *mutated = true;
            continue;
        }
        std::string abs;
        int64_t lsz = 0, lmt = 0;
        if (!local_exists(p.rel, &abs, &lsz, &lmt) || lsz != p.length) continue;
        // bytesVerified: local file must still hash to the uploaded sha.
        std::string lsha;
        if (!meta_sha256_file(abs, &lsha, nullptr) || lsha != p.sha256) continue;
        int64_t remote_size = -1;
        std::string preason;
        if (!propfind_size(p.rel, &remote_size, &preason) || remote_size != lsz) continue;
        // t16 F2 / §8.3 / §9: same remote-original SHA gate as process_entry.
        // Never write a sidecar unless remote bytes are proven equal to local.
        std::string remote_sha;
        bool have_remote_sha = false;
        {
            Fetch hf = fetch_hash_sidecar(p.rel);
            if (hf.ok) {
                std::string hs;
                int64_t hlen = -1;
                if (parse_hash_sidecar(hf.body, &hs, &hlen) && is_hex64(hs) && hlen == remote_size) {
                    remote_sha = hs;
                    have_remote_sha = true;
                }
            }
        }
        const bool used_hash_cache = have_remote_sha;
        if (!have_remote_sha) {
            bool was_cancelled = false;
            std::string rreason;
            std::string full_sha;
            if (!remote_sha256(p.rel, remote_size, &full_sha, &rreason, &was_cancelled)) {
                if (was_cancelled) return;
                continue;
            }
            remote_sha = full_sha;
            have_remote_sha = is_hex64(remote_sha);
        }
        if (!have_remote_sha || remote_sha != lsha) continue;
        Media media;
        Embedded embedded;
        probe_local_file(abs, p.rel, nullptr, &media, &embedded, nullptr, now_ms());
        // Existing sidecar handling: parse failures/unknown schemas and any
        // different v1/v2 binding are never overwritten. Only a missing
        // sidecar, a same-binding incomplete v2, or a same-binding v1 upgrade
        // may proceed. All other cases keep the pending entry for later.
        MetaV2 baseline;
        bool have_baseline = false;
        bool upgrading_v1 = false;
        Fetch sf = fetch_meta(p.rel);
        if (!sf.ok && !sf.missing) continue;
        if (sf.ok) {
            ReadResult rr = parse_sidecar_body(sf.body);
            if (!rr.ok) continue;
            if (rr.meta.schema == 2) {
                if (rr.meta.length != lsz || rr.meta.sha256 != lsha) continue;
                if (sidecar_complete(rr.meta, embedded) && media_matches(rr.meta.media, media)) {
                    state_remove_pending(state, p.rel, p.sha256);
                    if (mutated) *mutated = true;
                    continue;
                }
                baseline = rr.meta;
                have_baseline = true;
            } else {
                const std::string existing_sha = rr.meta.has_sha ? rr.meta.sha256 : std::string();
                if ((!existing_sha.empty() && existing_sha != lsha) || rr.meta.length != lsz) continue;
                baseline = rr.meta;
                have_baseline = true;
                upgrading_v1 = true;
            }
        }
        MetaV2 meta;
        std::string reason;
        if (!build_for_local(abs, p.rel, lsz, lsha, lmt, nullptr, have_baseline ? &baseline : nullptr,
                             &meta, &reason))
            continue;
        if (upgrading_v1) meta.previous_schema = "mgs-meta/1";
        std::string body;
        if (!encode(meta, &body, &reason)) continue;
        std::string wreason;
        if (used_hash_cache && !remote_sha256(p.rel, remote_size, &remote_sha, &wreason, nullptr)) continue;
        std::string latest;
        if (remote_sha != lsha || !meta_sha256_file(abs, &latest, nullptr) || latest != lsha) continue;
        if (write_sidecar(p.rel, body, nullptr, &wreason).empty()) continue;
        state_done_add(state, p.rel, lsha);
        state_remove_pending(state, p.rel, p.sha256);
        state->failed.erase(p.rel);
        if (writes) ++(*writes);
        if (upgrading_v1) stats().v1_upgraded++;
        else stats().v2_written++;
        stats().backfill_done++;
        if (mutated) *mutated = true;
        log("event=pending_meta_write rel_hash=" + path_hash(p.rel) +
            (upgrading_v1 ? " result=upgraded previous=mgs-meta/1" : " result=written"));
    }
}

// ---------------------------------------------------------------------------
// Entry point

int MetaBackfill::run_pass() {
    if (!parse_base()) {
        log("event=meta_backfill_skip reason=" + (base_err_.empty() ? std::string("no_url") : base_err_));
        return 0;
    }
    bool expected = false;
    if (!pass_active_.compare_exchange_strong(expected, true)) return 0;
    struct GuardActive {
        std::atomic<bool>& flag;
        ~GuardActive() { flag.store(false); }
    } guard_active{pass_active_};

    stats().backfill_runs++;
    State state;
    load_state(config_.data_dir, &state);

    int writes = 0;
    int failed_count = 0;
    bool mutated = false;
    // §9: upload-side sidecar failures queued in pendingMetaWrites are retried
    // first, before the remote enumeration, so they never wait for a full walk
    // and always log pending_meta_write on success.
    if (!cancelled()) process_pending(&state, &writes, &mutated);

    RemoteTree tree;
    const bool ok = enumerate_remote(&tree);
    if (!ok) log("event=meta_backfill_enum_fail");

    int processed = 0;
    int64_t last_save = now_ms();
    for (const Entry& e : tree.media) {
        if (cancelled()) {
            state.cursor = e.rel;
            mutated = true;
            break;
        }
        if (config_.max_files > 0 && processed >= config_.max_files) break;
        if (!valid_rel(e.rel) || path_has_dot_component(e.rel)) continue;
        if (!kind_for_rel(e.rel, nullptr, nullptr)) continue;  // unknown ext: no sidecar
        ++processed;
        std::string detail;
        bool upgraded = false;
        std::string written_sha;
        Action a = process_entry(e.rel, &detail, &upgraded, &written_sha);
        const std::string rh = path_hash(e.rel);
        switch (a) {
            case Action::Ok:
                ++writes;
                state_done_add(&state, e.rel, written_sha);
                state.failed.erase(e.rel);
                state_remove_pending(&state, e.rel, written_sha);
                mutated = true;
                stats().backfill_done++;
                if (upgraded) stats().v1_upgraded++;
                else stats().v2_written++;
                log("event=meta_v2_written rel_hash=" + rh + " source=backfill action=" +
                    (detail.empty() ? std::string("written") : detail));
                break;
            case Action::Done:
                if (detail == "skip_idempotent") {
                    // Record the done key if we can compute the local sha again cheaply.
                    std::string abs, lsha;
                    int64_t lsz = 0, lmt = 0;
                    if (local_exists(e.rel, &abs, &lsz, &lmt) && meta_sha256_file(abs, &lsha, nullptr) &&
                        is_hex64(lsha)) {
                        state_done_add(&state, e.rel, lsha);
                        state.failed.erase(e.rel);
                        mutated = true;
                    }
                }
                log("event=meta_write_skipped rel_hash=" + rh + " reason=existing_complete");
                break;
            case Action::Missing:
                ++failed_count;
                state.failed[e.rel] = detail.empty() ? "orphan_sidecar" : detail;
                log("event=meta_backfill_skip rel_hash=" + rh + " reason=" +
                    (detail.empty() ? std::string("orphan_sidecar") : detail));
                break;
            case Action::Invalid:
                ++failed_count;
                state.failed[e.rel] = detail.empty() ? "invalid" : detail;
                stats().invalid++;
                log("event=meta_invalid rel_hash=" + rh + " reason=" +
                    (detail.empty() ? std::string("invalid") : detail));
                break;
            case Action::Conflict:
                ++failed_count;
                state.failed[e.rel] = "meta_conflict";
                log("event=meta_conflict rel_hash=" + rh + " reason=meta_conflict");
                break;
            case Action::ConflictStale:
                ++failed_count;
                state.failed[e.rel] = "meta_stale";
                log("event=meta_stale rel_hash=" + rh + " reason=meta_stale");
                break;
            case Action::NoLocal:
                ++failed_count;
                state.failed[e.rel] = "no_local_original";
                log("event=meta_backfill_skip rel_hash=" + rh + " reason=no_local_original");
                break;
            case Action::MismatchLength:
                ++failed_count;
                state.failed[e.rel] = "mismatch_length";
                log("event=meta_backfill_skip rel_hash=" + rh + " reason=mismatch_length");
                break;
            case Action::MismatchSha:
                ++failed_count;
                state.failed[e.rel] = "mismatch_sha256";
                log("event=meta_backfill_skip rel_hash=" + rh + " reason=mismatch_sha256");
                break;
            case Action::Cancelled:
                state.cursor = e.rel;
                mutated = true;
                break;
            case Action::Error:
                ++failed_count;
                state.failed[e.rel] = detail.empty() ? "io" : detail;
                log("event=meta_write_failed rel_hash=" + rh + " reason=" +
                    (detail.empty() ? std::string("io") : detail));
                break;
        }
        if (mutated || failed_count > 0) {
            const int64_t now = now_ms();
            if ((processed % 50) == 0 || now - last_save >= 5000) {
                save_state(config_.data_dir, state);
                last_save = now;
            }
        }
        if (a == Action::Cancelled) break;
        if (config_.throttle_ms > 0) sleep_ms(config_.throttle_ms);
    }
    if (!cancelled() && state.cursor.size() == 0) {
        // Natural completion clears the cursor; a cancelled pass keeps it.
    } else if (!cancelled()) {
        state.cursor.clear();
        mutated = true;
    }

    state.last_run_ms = now_ms();
    save_state(config_.data_dir, state);
    stats().last_backfill_ms = now_ms();
    log("event=meta_backfill_done written=" + std::to_string(writes) + " failed=" +
        std::to_string(failed_count) + " items=" + std::to_string(processed) +
        (cancelled() ? " cancelled=1" : ""));
    return writes;
}

// ---------------------------------------------------------------------------
// Thread

bool MetaBackfill::running() const {
    std::lock_guard<std::mutex> lock(mu_);
    return started_ && !stop_;
}

bool MetaBackfill::pass_active() const { return pass_active_.load(); }

bool MetaBackfill::start() {
    std::lock_guard<std::mutex> lock(mu_);
    if (started_ && !stop_) return true;
    stop_ = false;
    trigger_ = false;
    cancel_.store(false);
    const int64_t delay = config_.first_delay_ms > 0 ? config_.first_delay_ms : 0;
    next_run_ms_ = now_ms() + delay;
    if (thread_.joinable()) thread_.join();
    thread_ = std::thread([this]() { thread_main(); });
    started_ = true;
    return true;
}

void MetaBackfill::stop() {
    {
        std::lock_guard<std::mutex> lock(mu_);
        if (!started_) return;
        stop_ = true;
        cv_.notify_all();
    }
    cancel_.store(true);
    if (thread_.joinable()) thread_.join();
    std::lock_guard<std::mutex> lock(mu_);
    started_ = false;
}

void MetaBackfill::trigger_now() {
    std::lock_guard<std::mutex> lock(mu_);
    trigger_ = true;
    cv_.notify_all();
}

void MetaBackfill::request_cancel() { cancel_.store(true); }

void MetaBackfill::thread_main() {
    for (;;) {
        {
            std::unique_lock<std::mutex> lock(mu_);
            for (;;) {
                if (stop_) return;
                if (trigger_) {
                    trigger_ = false;
                    break;
                }
                const int64_t now = now_ms();
                if (now >= next_run_ms_) break;
                cv_.wait_for(lock, std::chrono::milliseconds(200));
            }
            next_run_ms_ = now_ms() + config_.interval_ms;
        }
        cancel_.store(false);
        run_pass();
        if (stop_) return;
    }
}

}  // namespace mgs::meta_v2
