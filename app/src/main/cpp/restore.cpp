// M6 restore engine (see restore.h for the safety model).
#include "restore.h"

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <string>

#include <fcntl.h>
#include <sys/stat.h>

#ifndef _WIN32
#include <sys/statvfs.h>
#include <unistd.h>
#else
#include <windows.h>
#endif

#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif

#include "guard.h"
#include "preview_cloud.h"

namespace mgs {
namespace {

std::string trim_copy(const std::string& text) {
    size_t begin = 0;
    size_t end = text.size();
    while (begin < end && (text[begin] == ' ' || text[begin] == '\t' || text[begin] == '\r' ||
                           text[begin] == '\n')) {
        ++begin;
    }
    while (end > begin && (text[end - 1] == ' ' || text[end - 1] == '\t' || text[end - 1] == '\r' ||
                           text[end - 1] == '\n')) {
        --end;
    }
    return text.substr(begin, end - begin);
}

bool ieq_local(const std::string& name, const char* local) {
    const size_t colon = name.find(':');
    const std::string local_name = colon == std::string::npos ? name : name.substr(colon + 1);
    const size_t want = strlen(local);
    if (local_name.size() != want) return false;
    for (size_t i = 0; i < want; ++i) {
        char a = local_name[i];
        char b = local[i];
        if (a >= 'A' && a <= 'Z') a = static_cast<char>(a - 'A' + 'a');
        if (b >= 'A' && b <= 'Z') b = static_cast<char>(b - 'A' + 'a');
        if (a != b) return false;
    }
    return true;
}

struct Tag {
    std::string name;
    size_t begin = 0;
    size_t end = 0;
    bool closing = false;
    bool self_closing = false;
};

// Minimal XML tag scanner: enough for multistatus responses, tolerant of any
// namespace prefix, comments, processing instructions and CDATA.
bool next_tag(const std::string& xml, size_t* pos, Tag* out) {
    while (*pos < xml.size()) {
        const size_t lt = xml.find('<', *pos);
        if (lt == std::string::npos) {
            *pos = xml.size();
            return false;
        }
        if (xml.compare(lt, 4, "<!--") == 0) {
            const size_t e = xml.find("-->", lt);
            *pos = e == std::string::npos ? xml.size() : e + 3;
            continue;
        }
        if (xml.compare(lt, 2, "<?") == 0) {
            const size_t e = xml.find("?>", lt);
            *pos = e == std::string::npos ? xml.size() : e + 2;
            continue;
        }
        if (xml.compare(lt, 9, "<![CDATA[") == 0) {
            const size_t e = xml.find("]]>", lt);
            *pos = e == std::string::npos ? xml.size() : e + 3;
            continue;
        }
        size_t i = lt + 1;
        bool closing = false;
        if (i < xml.size() && xml[i] == '/') {
            closing = true;
            ++i;
        }
        const size_t name_begin = i;
        while (i < xml.size() && xml[i] != '>' && xml[i] != '/' && xml[i] != ' ' && xml[i] != '\t' &&
               xml[i] != '\r' && xml[i] != '\n') {
            ++i;
        }
        const std::string name = xml.substr(name_begin, i - name_begin);
        const size_t gt = xml.find('>', i);
        if (gt == std::string::npos) {
            *pos = xml.size();
            return false;
        }
        out->name = name;
        out->begin = lt;
        out->end = gt + 1;
        out->closing = closing;
        out->self_closing = gt > 0 && xml[gt - 1] == '/';
        *pos = gt + 1;
        return true;
    }
    return false;
}

std::string decode_entities(const std::string& text) {
    std::string out;
    out.reserve(text.size());
    for (size_t i = 0; i < text.size(); ++i) {
        if (text[i] != '&') {
            out.push_back(text[i]);
            continue;
        }
        const size_t semi = text.find(';', i + 1);
        if (semi == std::string::npos || semi - i > 10) {
            out.push_back(text[i]);
            continue;
        }
        const std::string entity = text.substr(i + 1, semi - i - 1);
        if (entity == "amp") out.push_back('&');
        else if (entity == "lt") out.push_back('<');
        else if (entity == "gt") out.push_back('>');
        else if (entity == "quot") out.push_back('"');
        else if (entity == "apos") out.push_back('\'');
        else if (entity.size() > 1 && entity[0] == '#') {
            const bool hex = entity[1] == 'x' || entity[1] == 'X';
            long value = 0;
            bool valid = true;
            for (size_t k = hex ? 2 : 1; k < entity.size(); ++k) {
                const char c = entity[k];
                int digit = -1;
                if (c >= '0' && c <= '9') digit = c - '0';
                else if (hex && c >= 'a' && c <= 'f') digit = c - 'a' + 10;
                else if (hex && c >= 'A' && c <= 'F') digit = c - 'A' + 10;
                if (digit < 0) { valid = false; break; }
                value = value * (hex ? 16 : 10) + digit;
                if (value > 0x10FFFF) { valid = false; break; }
            }
            if (valid && value > 0 && value < 0x80) out.push_back(static_cast<char>(value));
            else { out.push_back(text[i]); continue; }
        } else {
            out.push_back(text[i]);
            continue;
        }
        i = semi;
    }
    return out;
}

std::vector<std::string> find_elements(const std::string& xml, const char* local) {
    std::vector<std::string> out;
    size_t pos = 0;
    Tag tag;
    while (next_tag(xml, &pos, &tag)) {
        if (tag.closing || !ieq_local(tag.name, local)) continue;
        if (tag.self_closing) {
            out.emplace_back();
            continue;
        }
        const size_t content_begin = pos;
        size_t scan = pos;
        Tag inner;
        size_t content_end = xml.size();
        bool closed = false;
        while (next_tag(xml, &scan, &inner)) {
            if (inner.closing && ieq_local(inner.name, local)) {
                content_end = inner.begin;
                closed = true;
                break;
            }
        }
        if (!closed) break;
        out.push_back(xml.substr(content_begin, content_end - content_begin));
        pos = scan;
    }
    return out;
}

bool has_element(const std::string& xml, const char* local) {
    size_t pos = 0;
    Tag tag;
    while (next_tag(xml, &pos, &tag)) {
        if (!tag.closing && ieq_local(tag.name, local)) return true;
    }
    return false;
}

bool parse_decimal(const std::string& text, int64_t* out) {
    const std::string value = trim_copy(text);
    if (value.empty() || value.size() > 18) return false;
    int64_t result = 0;
    for (char c : value) {
        if (c < '0' || c > '9') return false;
        result = result * 10 + (c - '0');
    }
    *out = result;
    return true;
}

std::string lower_copy(const std::string& text) {
    std::string out = text;
    for (char& c : out) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return out;
}

bool starts_with(const std::string& text, const char* prefix) {
    const size_t n = strlen(prefix);
    return text.size() >= n && text.compare(0, n, prefix) == 0;
}

// 5xx, 429, timeouts and transport hiccups are worth retrying; auth/4xx and
// integrity failures are not.
// Restore-facing names for the GET redirect outcomes. "insecure" is the only one
// with its own log tag (restore_redirect_reject); loop/too_many are ordinary
// terminal failures. The target host is always masked before it reaches a log.
std::string redirect_failure_reason(const std::string& code) {
    if (code == "RedirectLoop") return "loop";
    if (code == "TooManyRedirects") return "too_many";
    if (code == "CrossHostRedirect") return "cross_host";
    return code;
}

std::string redirect_host_suffix(const std::string& host) {
    if (host.empty()) return std::string();
    return " redirect_host=" + dav::mask_host(host);
}

bool retryable_code(const std::string& code) {
    const std::string c = lower_copy(code);
    if (starts_with(c, "http_5") || c == "http_429") return true;
    if (c == "timeout" || c == "connectfailed" || c == "resolvefailed" || c == "recvfailed" ||
        c == "sendfailed" || c == "tlshandshake" || c == "connect_failed" ||
        c == "resolve_failed" || c == "recv_failed" || c == "send_failed") {
        return true;
    }
    return false;
}

// JSON string literal with the escaping the ledger needs (media names can
// contain quotes, backslashes and control bytes).
std::string json_quote(const std::string& text) {
    std::string out = "\"";
    out.reserve(text.size() + 8);
    for (unsigned char c : text) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += static_cast<char>(c);
                }
        }
    }
    out += '"';
    return out;
}

bool json_string_field(const std::string& line, const char* key, std::string* out) {
    const std::string needle = std::string("\"") + key + "\"";
    size_t pos = line.find(needle);
    if (pos == std::string::npos) return false;
    pos = line.find(':', pos + needle.size());
    if (pos == std::string::npos) return false;
    ++pos;
    while (pos < line.size() && (line[pos] == ' ' || line[pos] == '\t')) ++pos;
    if (pos >= line.size() || line[pos] != '"') return false;
    ++pos;
    std::string value;
    while (pos < line.size()) {
        const char c = line[pos++];
        if (c == '"') {
            *out = value;
            return true;
        }
        if (c != '\\') {
            value.push_back(c);
            continue;
        }
        if (pos >= line.size()) return false;
        const char esc = line[pos++];
        switch (esc) {
            case '"': value.push_back('"'); break;
            case '\\': value.push_back('\\'); break;
            case '/': value.push_back('/'); break;
            case 'b': value.push_back('\b'); break;
            case 'f': value.push_back('\f'); break;
            case 'n': value.push_back('\n'); break;
            case 'r': value.push_back('\r'); break;
            case 't': value.push_back('\t'); break;
            case 'u':
                if (pos + 4 > line.size()) return false;
                pos += 4;
                value.push_back('?');
                break;
            default:
                return false;
        }
    }
    return false;
}

}  // namespace

int64_t restore_retry_delay_ms(int retry) {
    switch (retry) {
        case 1: return 30LL * 1000;
        case 2: return 2LL * 60 * 1000;
        case 3: return 10LL * 60 * 1000;
        default: return 0;
    }
}

bool restore_rel_safe(const std::string& rel) {
    if (rel.empty() || rel.size() > 4096) return false;
    if (rel.front() == '/' || rel.back() == '/') return false;
    for (unsigned char c : rel) {
        if (c < 0x20 || c == 0x7f) return false;
        if (c == '\\') return false;
    }
    size_t start = 0;
    for (;;) {
        const size_t slash = rel.find('/', start);
        const std::string part =
                rel.substr(start, slash == std::string::npos ? std::string::npos : slash - start);
        if (part.empty() || part == "." || part == "..") return false;
        if (slash == std::string::npos) break;
        start = slash + 1;
    }
    return true;
}

bool restore_is_hidden_rel(const std::string& rel) {
    if (rel.empty()) return false;
    size_t start = 0;
    for (;;) {
        const size_t slash = rel.find('/', start);
        const size_t end = slash == std::string::npos ? rel.size() : slash;
        const size_t len = end > start ? end - start : 0;
        if (len > 0 && rel[start] == '.') {
            // "." and ".." are path-safety problems (restore_rel_safe rejects
            // them as bad_path), not hidden names: they keep that branch.
            const bool dot = len == 1;
            const bool dotdot = len == 2 && rel[start + 1] == '.';
            if (!dot && !dotdot) return true;
        }
        if (slash == std::string::npos) break;
        start = slash + 1;
    }
    return false;
}

bool restore_local_path(const std::string& root, const std::string& rel, std::string* out) {
    if (!out || root.empty() || !restore_rel_safe(rel)) return false;
    std::string base = root;
    while (base.size() > 1 && base.back() == '/') base.pop_back();
    *out = base + "/" + rel;
    return true;
}

bool restore_album_rel(const std::string& rel) {
    static const char* const kAlbums[] = {"DCIM", "Pictures", "Movies"};
    for (const char* album : kAlbums) {
        const size_t n = strlen(album);
        if (rel.size() > n && rel.compare(0, n, album) == 0 && rel[n] == '/') return true;
    }
    return false;
}

bool restore_landing_path(const std::string& mirror_root, const std::string& album_root,
                          const std::string& rel, bool album_allowed, std::string* out,
                          RestoreLanding* landing) {
    if (!out) return false;
    const bool album = album_allowed && restore_album_rel(rel);
    const std::string& root = album ? album_root : mirror_root;
    if (root.empty() || !restore_rel_safe(rel)) return false;
    std::string base = root;
    while (base.size() > 1 && base.back() == '/') base.pop_back();
    *out = base + "/" + rel;
    if (landing) *landing = album ? RestoreLanding::Album : RestoreLanding::Mirror;
    return true;
}

const char* restore_landing_name(RestoreLanding landing) {
    switch (landing) {
        case RestoreLanding::Test: return "test";
        case RestoreLanding::Mirror: return "mirror";
        case RestoreLanding::Album: return "album";
    }
    return "test";
}

RestoreLanding restore_landing_mode(const GuardState& guard) {
    // restore_test is the safe mode: the mirror only, whatever restore.mode
    // says. Only restore_dcim may honour restore.mode=album.
    if (guard.mode == Mode::RestoreDcim) return guard.restore_landing;
    return RestoreLanding::Test;
}

bool restore_album_mapping(const GuardState& guard) {
    return guard.mode == Mode::RestoreDcim && guard.restore_landing == RestoreLanding::Album &&
           guard.restore_album_allowed;
}

std::string restore_local_root(const GuardState& guard, const std::string& storage_root) {
    std::string base = storage_root;
    while (base.size() > 1 && base.back() == '/') base.pop_back();
    if (guard.mode == Mode::RestoreTest || guard.mode == Mode::RestoreDcim) {
        // OS4 t1: hidden mirror root. A visible "MiGallerySync" folder under DCIM
        // made MIUI's scanner publish a second album of duplicates; a dot dir is
        // skipped by the scanner while staying a normal, user-visible-in-adb
        // fallback for conflicts.
        return base + "/DCIM/.mgs-mirror";
    }
    return {};
}

bool restore_start_allowed(const GuardState& guard) {
    if (guard.mode != Mode::RestoreTest && guard.mode != Mode::RestoreDcim) return false;
    if (!guard.config_valid || guard.safe_lock || guard.crash_flag) return false;
    if (!guard.restore_enabled) return false;
    // Album landing is a two-key decision: restore.mode=album asks for it and
    // restore.allow_album permits it. Asking without permitting stops the run
    // instead of silently falling back to the mirror.
    if (restore_landing_mode(guard) == RestoreLanding::Album && !guard.restore_album_allowed) {
        return false;
    }
    return true;
}

std::string restore_path_hash(const std::string& rel) {
    if (rel.empty()) return {};
    return dav::Sha256::hex_of(rel.data(), rel.size()).substr(0, 8);
}

bool parse_restore_entries(const std::string& xml, const std::string& base_path,
                           std::vector<RestoreEntry>* out, std::string* err) {
    if (!out) {
        if (err) *err = "no output";
        return false;
    }
    out->clear();
    std::string base = base_path;
    while (base.size() > 1 && base.back() == '/') base.pop_back();
    if (base.empty() || base.front() != '/') {
        if (err) *err = "bad base path";
        return false;
    }
    int responses = 0;
    size_t pos = 0;
    Tag tag;
    while (next_tag(xml, &pos, &tag)) {
        if (tag.closing || !ieq_local(tag.name, "response")) continue;
        const size_t block_begin = pos;
        size_t scan = pos;
        Tag inner;
        size_t block_end = xml.size();
        while (next_tag(xml, &scan, &inner)) {
            if (inner.closing && ieq_local(inner.name, "response")) {
                block_end = inner.begin;
                break;
            }
        }
        const std::string block = xml.substr(block_begin, block_end - block_begin);
        pos = scan;
        ++responses;
        const std::vector<std::string> hrefs = find_elements(block, "href");
        if (hrefs.empty()) continue;
        const std::string href = decode_entities(trim_copy(hrefs.front()));
        std::string norm = dav::href_path(href);
        while (norm.size() > 1 && norm.back() == '/') norm.pop_back();
        if (norm == base) continue;  // the collection itself
        if (norm.size() <= base.size() || norm.compare(0, base.size(), base) != 0 ||
            norm[base.size()] != '/') {
            continue;
        }
        RestoreEntry entry;
        entry.rel = norm.substr(base.size() + 1);
        entry.collection = has_element(block, "collection");
        if (!entry.collection) {
            const std::vector<std::string> lengths = find_elements(block, "getcontentlength");
            if (!lengths.empty()) {
                int64_t size = 0;
                if (parse_decimal(lengths.front(), &size)) entry.size = size;
            }
            const std::vector<std::string> etags = find_elements(block, "getetag");
            if (!etags.empty()) entry.etag = decode_entities(trim_copy(etags.front()));
            const std::vector<std::string> modified = find_elements(block, "getlastmodified");
            if (!modified.empty()) entry.last_modified = decode_entities(trim_copy(modified.front()));
        }
        out->push_back(std::move(entry));
    }
    if (responses == 0) {
        if (err) *err = "no response element";
        return false;
    }
    return true;
}

// ---------------------------------------------------------------------------
// Journal digests

bool JournalHash::load(const std::string& data_dir) {
    entries_.clear();
    if (data_dir.empty()) return false;
    const std::string path = data_dir + "/journal.log";
    FILE* file = fopen(path.c_str(), "rb");
    if (!file) return false;
    char buffer[8192];
    std::string pending;
    int lines = 0;
    while (fgets(buffer, sizeof(buffer), file) && lines < 500000) {
        std::string line(buffer);
        if (!line.empty() && line.back() == '\n') line.pop_back();
        if (line.empty()) continue;
        ++lines;
        std::string rel;
        std::string sha;
        if (json_string_field(line, "path", &rel) && json_string_field(line, "sha256", &sha) &&
            !rel.empty() && !sha.empty()) {
            entries_.emplace_back(std::move(rel), std::move(sha));
        }
    }
    fclose(file);
    return true;
}

bool JournalHash::lookup(const std::string& rel, std::string* sha) const {
    if (!sha) return false;
    for (auto it = entries_.rbegin(); it != entries_.rend(); ++it) {
        if (it->first == rel) {
            *sha = it->second;
            return true;
        }
    }
    return false;
}

// ---------------------------------------------------------------------------
// Production remote side over mgs::dav (HTTP and HTTPS).

namespace {

class DavRestore : public RestoreDav {
  public:
    DavRestore(dav::Options options, std::string user, std::string pass)
        : options_(std::move(options)), user_(std::move(user)), pass_(std::move(pass)) {}

    bool list(const dav::Url& url_in, std::string* xml, std::string* code) override {
        const dav::Url url = with_auth(url_in);
        dav::Options options = options_;
        options.max_body_bytes = 8 * 1024 * 1024;
        const dav::Result result = dav::propfind_list(url, 1, options);
        if (result.error != dav::Error::Ok) {
            *code = dav::error_name(result.error);
            return false;
        }
        if (result.status < 200 || result.status >= 300) {
            *code = "http_" + std::to_string(result.status);
            return false;
        }
        *xml = result.body;
        return true;
    }

    bool download(const dav::Url& url_in, int fd, int64_t* written, std::string* sha256,
                  RestoreDownloadError* err) override {
        const dav::Url url = with_auth(url_in);
        const dav::Result result = dav::get_to_fd(url, fd, options_, kRestoreMaxFileBytes);
        *written = result.bytes_read;
        *sha256 = result.sha256_hex;
        err->redirect_host = result.redirect_host;
        err->redirects = result.redirects;
        err->auth_stripped = result.auth_stripped;
        err->back_to_origin = result.back_to_origin;
        if (result.error != dav::Error::Ok) {
            err->code = dav::error_name(result.error);
            return false;
        }
        if (result.status < 200 || result.status >= 300) {
            err->code = "http_" + std::to_string(result.status);
            return false;
        }
        return true;
    }

  private:
    dav::Url with_auth(dav::Url url) const {
        if (!user_.empty() || !pass_.empty()) {
            url.user = user_;
            url.pass = pass_;
            url.has_userinfo = true;
        }
        return url;
    }

    dav::Options options_;
    std::string user_;
    std::string pass_;
};

}  // namespace

RestoreDav* make_restore_dav(const dav::Options& options, const std::string& user,
                             const std::string& pass) {
    return new DavRestore(options, user, pass);
}

// ---------------------------------------------------------------------------
// Production local side (POSIX). The host test build uses a fake filesystem.

#ifndef _WIN32
namespace {

class PosixRestoreFs : public RestoreFs {
  public:
    bool exists(const std::string& path) override {
        struct stat st {};
        return lstat(path.c_str(), &st) == 0;
    }

    bool is_symlink(const std::string& path) override {
        struct stat st {};
        return lstat(path.c_str(), &st) == 0 && S_ISLNK(st.st_mode);
    }

    bool stat_file(const std::string& path, int64_t* size, int64_t* mtime) override {
        struct stat st {};
        if (lstat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) return false;
        if (size) *size = static_cast<int64_t>(st.st_size);
        if (mtime) *mtime = static_cast<int64_t>(st.st_mtime);
        return true;
    }

    bool mkdir_p(const std::string& path, std::string* err) override {
        if (path.empty()) {
            if (err) *err = "empty path";
            return false;
        }
        std::string cur = path.front() == '/' ? "/" : "";
        size_t i = path.front() == '/' ? 1 : 0;
        for (;;) {
            const size_t slash = path.find('/', i);
            const std::string comp =
                    path.substr(i, slash == std::string::npos ? std::string::npos : slash - i);
            if (!comp.empty()) {
                if (!cur.empty() && cur.back() != '/') cur += '/';
                cur += comp;
                struct stat st {};
                if (lstat(cur.c_str(), &st) == 0) {
                    if (!S_ISDIR(st.st_mode)) {
                        if (err) *err = "not a directory";
                        return false;
                    }
                } else if (mkdir(cur.c_str(), 0700) != 0 && errno != EEXIST) {
                    if (err) *err = strerror(errno);
                    return false;
                }
            }
            if (slash == std::string::npos) break;
            i = slash + 1;
        }
        return true;
    }

    int open_part(const std::string& path, std::string* err) override {
        const int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
        if (fd < 0 && err) *err = strerror(errno);
        return fd;
    }

    bool write_all(int fd, const void* data, size_t len) override {
        const char* bytes = static_cast<const char*>(data);
        size_t off = 0;
        while (off < len) {
            const ssize_t n = ::write(fd, bytes + off, len - off);
            if (n <= 0) return false;
            off += static_cast<size_t>(n);
        }
        return true;
    }

    bool fsync(int fd) override { return ::fsync(fd) == 0; }

    void close_fd(int fd) override {
        if (fd >= 0) ::close(fd);
    }

    bool rename_no_clobber(const std::string& from, const std::string& to) override {
        struct stat st {};
        if (lstat(to.c_str(), &st) == 0) return false;
        return ::rename(from.c_str(), to.c_str()) == 0;
    }

    bool truncate_fd(int fd) override {
        return ftruncate(fd, 0) == 0 && lseek(fd, 0, SEEK_SET) == 0;
    }

    bool unlink(const std::string& path) override { return ::unlink(path.c_str()) == 0; }

    bool free_bytes(const std::string& path, int64_t* out) override {
        if (!out) return false;
        std::string probe = path;
        struct statvfs vfs {};
        for (;;) {
            if (!probe.empty() && statvfs(probe.c_str(), &vfs) == 0) break;
            const size_t slash = probe.rfind('/');
            if (slash == std::string::npos) return false;
            probe = slash == 0 ? "/" : probe.substr(0, slash);
            if (probe == "/") {
                if (statvfs("/", &vfs) != 0) return false;
                break;
            }
        }
        *out = static_cast<int64_t>(vfs.f_bavail) * static_cast<int64_t>(vfs.f_frsize);
        return true;
    }

    bool append_line(const std::string& path, const std::string& line) override {
        if (line.empty()) return true;
        const int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
        if (fd < 0) return false;
        size_t off = 0;
        bool ok = true;
        while (off < line.size()) {
            const ssize_t n = ::write(fd, line.data() + off, line.size() - off);
            if (n <= 0) {
                ok = false;
                break;
            }
            off += static_cast<size_t>(n);
        }
        ::close(fd);
        return ok;
    }
};

class PosixRestoreSleeper : public RestoreSleeper {
  public:
    void sleep_ms(int64_t ms) override {
        if (ms <= 0) return;
        struct timespec ts {};
        ts.tv_sec = static_cast<time_t>(ms / 1000);
        ts.tv_nsec = static_cast<long>((ms % 1000) * 1000000);
        while (nanosleep(&ts, &ts) != 0 && errno == EINTR) {
        }
    }
};

}  // namespace

RestoreFs* posix_restore_fs() { return new PosixRestoreFs(); }
RestoreSleeper* system_restore_sleeper() { return new PosixRestoreSleeper(); }
#else
RestoreFs* posix_restore_fs() { return nullptr; }

namespace {
class WinRestoreSleeper : public RestoreSleeper {
  public:
    void sleep_ms(int64_t ms) override {
        if (ms > 0) Sleep(static_cast<DWORD>(ms));
    }
};
}  // namespace

RestoreSleeper* system_restore_sleeper() { return new WinRestoreSleeper(); }
#endif

// ---------------------------------------------------------------------------
// Engine

RestoreEngine::RestoreEngine(RestoreConfig config, RestoreDav* dav, RestoreFs* fs,
                             JournalHash* journal, RestoreSleeper* sleeper,
                             RestoreMetaHook* meta_hook)
    : config_(std::move(config)),
      dav_(dav),
      fs_(fs),
      journal_(journal),
      sleeper_(sleeper),
      meta_hook_(meta_hook) {
    dav::Url base;
    std::string err;
    base_ok_ = dav::parse_url(config_.base_url, &base, &err);
    if (base_ok_) base_ = std::move(base);
    config_.remote_root = dav::normalize_root(config_.remote_root);
    // P0.5: the default hook reads <data_dir>/meta_snapshot.json itself and is
    // inert when restore write-back is off.
    meta_default_.set_data_dir(config_.data_dir);
}

void RestoreEngine::set_log(std::function<void(const std::string&)> log) {
    log_ = std::move(log);
}

void RestoreEngine::log(const std::string& line) {
    if (log_) log_(line);
    if (!config_.data_dir.empty()) {
        engine_log(config_.data_dir.c_str(), "%s", line.c_str());
    }
}

bool RestoreEngine::make_url(const std::string& rel, dav::Url* out, std::string* err) const {
    if (!out) return false;
    if (!base_ok_) {
        if (err) *err = "bad base url";
        return false;
    }
    std::string path = config_.remote_root;
    if (!rel.empty()) {
        if (!restore_rel_safe(rel)) {
            if (err) *err = "unsafe rel";
            return false;
        }
        if (path.back() == '/') path.pop_back();
        path += "/" + rel;
    }
    // Keep any path prefix the base URL already carries (e.g. https://h/dav).
    const std::string prefix = dav::normalize_root(base_.path);
    if (prefix != "/") path = prefix + path;
    dav::Url url = base_;
    url.path = dav::encode_path(path);
    url.query.clear();
    *out = std::move(url);
    return true;
}

bool RestoreEngine::safe_lock_present() {
    return fs_ && fs_->exists(config_.data_dir + "/SAFE_LOCK");
}

bool RestoreEngine::parents_safe(const std::string& root, const std::string& rel) {
    if (root.empty() || !restore_rel_safe(rel)) return false;
    if (fs_->is_symlink(root)) return false;
    std::string path = root;
    size_t start = 0;
    for (;;) {
        const size_t slash = rel.find('/', start);
        if (slash == std::string::npos) break;
        path += "/" + rel.substr(start, slash - start);
        if (fs_->is_symlink(path)) return false;
        start = slash + 1;
    }
    return true;
}

bool RestoreEngine::list_with_retries(const dav::Url& url, std::string* xml, std::string* code) {
    for (int attempt = 0;; ++attempt) {
        std::string err_code;
        if (dav_->list(url, xml, &err_code)) return true;
        *code = err_code.empty() ? "unknown" : err_code;
        if (!retryable_code(*code) || attempt >= kRestoreRetries) return false;
        sleeper_->sleep_ms(restore_retry_delay_ms(attempt + 1));
    }
}

bool RestoreEngine::download_with_retries(const dav::Url& url, int fd, int64_t* written,
                                          std::string* sha, RestoreDownloadError* err) {
    for (int attempt = 0;; ++attempt) {
        if (attempt > 0 && !fs_->truncate_fd(fd)) {
            err->code = "local_io";
            return false;
        }
        int64_t bytes = 0;
        std::string digest;
        RestoreDownloadError attempt_error;
        if (dav_->download(url, fd, &bytes, &digest, &attempt_error)) {
            *written = bytes;
            *sha = digest;
            *err = attempt_error;  // redirect accounting of the successful chain
            return true;
        }
        *err = attempt_error;
        if (err->code.empty()) err->code = "unknown";
        if (!retryable_code(err->code) || attempt >= kRestoreRetries) return false;
        sleeper_->sleep_ms(restore_retry_delay_ms(attempt + 1));
    }
}

bool RestoreEngine::enumerate(std::vector<Target>* out, RestoreStats* stats,
                              std::atomic<bool>* cancel) {
    struct Dir {
        std::string rel;
        int depth = 0;
    };
    std::vector<Dir> stack;
    stack.push_back({"", 0});
    int files = 0;
    while (!stack.empty()) {
        if (cancel && cancel->load()) {
            stats->stopped = true;
            return false;
        }
        const Dir dir = stack.back();
        stack.pop_back();
        dav::Url url;
        std::string err;
        if (!make_url(dir.rel, &url, &err)) {
            ++stats->failed;
            log("restore_fail reason=" + err);
            continue;
        }
        std::string xml;
        std::string code;
        if (!list_with_retries(url, &xml, &code)) {
            ++stats->failed;
            log("restore_enum_fail depth=" + std::to_string(dir.depth) + " reason=" + code);
            continue;
        }
        // The collection path exactly as requested (decoded): hrefs in the
        // multistatus are absolute URL paths, so this is the only prefix that
        // works when the base URL itself carries a path (".../dav").
        const std::string base_path = dav::percent_decode(url.path);
        std::vector<RestoreEntry> entries;
        std::string parse_err;
        if (!parse_restore_entries(xml, base_path, &entries, &parse_err)) {
            ++stats->failed;
            log("restore_enum_fail depth=" + std::to_string(dir.depth) + " reason=" + parse_err);
            continue;
        }
        for (const RestoreEntry& entry : entries) {
            // parse_restore_entries reports paths relative to the collection it
            // was given, so re-root them at remote_root for the local mapping.
            const std::string rel =
                    dir.rel.empty() ? entry.rel : dir.rel + "/" + entry.rel;
            // F4: .mgs-previews and every other dot-prefixed entry are
            // infrastructure, not media. Skipping them here (and only here)
            // never touches preview_only's direct GET of the cloud preview.
            if (restore_is_hidden_rel(rel)) {
                log("restore_enum_skip path_hash=" + restore_path_hash(rel) + " reason=hidden");
                continue;
            }
            if (entry.collection) {
                if (dir.depth + 1 > kRestoreMaxDepth) {
                    stats->depth_limit = true;
                    continue;
                }
                if (!restore_rel_safe(rel)) {
                    ++stats->failed;
                    log("restore_fail path_hash=" + restore_path_hash(entry.rel) + " reason=bad_path");
                    continue;
                }
                stack.push_back({rel, dir.depth + 1});
                continue;
            }
            if (files >= kRestoreMaxRemoteFiles) {
                stats->file_limit = true;
                break;
            }
            if (!restore_rel_safe(rel)) {
                ++stats->failed;
                log("restore_fail path_hash=" + restore_path_hash(rel) + " reason=bad_path");
                continue;
            }
            Target target;
            target.rel = rel;
            target.size = entry.size;
            out->push_back(std::move(target));
            ++files;
        }
        if (files >= kRestoreMaxRemoteFiles) {
            stats->file_limit = true;
            break;
        }
    }
    stats->listed = static_cast<int>(out->size());
    return true;
}

bool RestoreEngine::plan_one(const Target& target, const std::string& album_root, Plan* plan,
                             RestoreStats* stats) {
    const std::string hash = restore_path_hash(target.rel);
    plan->target = target;
    if (!restore_landing_path(config_.local_root, album_root, target.rel, config_.album_allowed,
                              &plan->local, &plan->landing)) {
        ++stats->failed;
        log("restore_fail path_hash=" + hash + " reason=bad_path");
        return false;
    }
    plan->root = plan->landing == RestoreLanding::Album ? album_root : config_.local_root;
    if (!parents_safe(plan->root, target.rel)) {
        ++stats->failed;
        log("restore_fail path_hash=" + hash + " reason=symlink_parent");
        return false;
    }
    int64_t size = -1;
    int64_t mtime = 0;
    if (!fs_->stat_file(plan->local, &size, &mtime)) return true;  // absent: write it
    plan->local_size = size;
    plan->local_mtime = mtime;
    if (target.size >= 0 && size == target.size) {
        // Same length: treat it as the same photo and never touch it. A journal
        // digest, when present, is recorded in the ledger as the confirmation
        // the contract allows.
        plan->skip = true;
        plan->reason = "exists_same_size";
        return true;
    }
    // An existing target with a different length (or a remote length we cannot
    // compare) is a conflict. The existing file is never replaced.
    plan->conflict = true;
    plan->reason = "size_mismatch";
    if (plan->landing != RestoreLanding::Album) {
        plan->skip = true;  // the mirror slot itself is occupied
        return true;
    }
    // The album slot holds another file: keep it, and land the remote copy in
    // the mirror instead (without overwriting anything there either).
    std::string mirror_local;
    RestoreLanding mirror_landing = RestoreLanding::Mirror;
    if (!restore_landing_path(config_.local_root, album_root, target.rel, false, &mirror_local,
                              &mirror_landing)) {
        plan->skip = true;
        return true;
    }
    if (!parents_safe(config_.local_root, target.rel)) {
        ++stats->failed;
        log("restore_fail path_hash=" + hash + " reason=symlink_parent");
        return false;
    }
    plan->local = mirror_local;
    plan->landing = mirror_landing;
    plan->root = config_.local_root;
    int64_t mirror_size = -1;
    int64_t mirror_mtime = 0;
    if (fs_->stat_file(mirror_local, &mirror_size, &mirror_mtime)) {
        plan->skip = true;
        plan->local_size = mirror_size;
        plan->local_mtime = mirror_mtime;
        plan->reason = (target.size >= 0 && mirror_size == target.size) ? "conflict_mirror_exists"
                                                                       : "conflict_mirror_differs";
        return true;
    }
    plan->local_size = -1;
    plan->local_mtime = 0;
    return true;  // write the mirror copy, conflict stays set
}

void RestoreEngine::record(const Plan& plan, const char* action, const char* conflict, int64_t size,
                           const std::string& sha, int64_t mtime, const std::string& reason) {
    if (!fs_ || config_.data_dir.empty()) return;
    std::string line = "{\"ts\":";
    line += std::to_string(static_cast<int64_t>(time(nullptr)));
    line += ",\"remote_rel\":" + json_quote(plan.target.rel);
    line += ",\"local_path\":" + json_quote(plan.local);
    line += ",\"size\":" + std::to_string(size);
    line += ",\"sha256\":" + json_quote(sha);
    line += ",\"mtime\":" + std::to_string(mtime);
    line += ",\"action\":" + json_quote(action);
    line += ",\"conflict\":" + json_quote(conflict);
    line += ",\"reason\":" + json_quote(reason);
    line += ",\"landing\":" + json_quote(restore_landing_name(plan.landing));
    line += ",\"dry_run\":";
    line += config_.dry_run ? "true" : "false";
    line += "}\n";
    if (!fs_->append_line(config_.data_dir + "/restore_ledger.jsonl", line) && !ledger_failed_) {
        ledger_failed_ = true;
        log("restore_ledger_fail path=restore_ledger.jsonl");
    }
}

bool RestoreEngine::restore_one(const Plan& plan, RestoreStats* stats, std::atomic<bool>* cancel) {
    const std::string hash = restore_path_hash(plan.target.rel);
    if (config_.dry_run) {
        // Dry run: the landing is decided and recorded, nothing is created and
        // no byte is downloaded.
        ++stats->planned;
        if (plan.conflict) ++stats->conflicts;
        log("restore_plan path_hash=" + hash + " landing=" + restore_landing_name(plan.landing) +
            " size=" + std::to_string(plan.target.size) + (plan.conflict ? " conflict=1" : ""));
        record(plan, "plan", plan.conflict ? "size_mismatch" : "", plan.target.size, "", 0,
               plan.reason);
        return true;
    }
    const size_t slash = plan.local.rfind('/');
    const std::string parent = slash == std::string::npos ? std::string() : plan.local.substr(0, slash);
    std::string err;
    if (parent.empty() || !fs_->mkdir_p(parent, &err)) {
        ++stats->failed;
        log("restore_fail path_hash=" + hash + " reason=mkdir_failed");
        record(plan, "failed", "", plan.target.size, "", 0, "mkdir_failed");
        return false;
    }
    // P2.9: when this device mirrored the 2560px preview of an already slimmed
    // original, land that instead of downloading the original again. The caller
    // injects the mirror only for restore.preview_only runs (a full restore must
    // never silently end up with a preview), and every failure falls through to
    // the normal download below.
    if (mirror_ != nullptr) {
        preview::PreviewMirrorRequest request;
        request.rel = plan.target.rel;
        request.local_abs = plan.local;
        request.orig_size = plan.target.size > 0 ? plan.target.size : 0;
        request.orig_mtime = plan.local_mtime > 0 ? plan.local_mtime : 0;
        request.now_s = static_cast<int64_t>(time(nullptr));
        preview::PreviewMirrorResult mirrored;
        const preview::PreviewMirror::Outcome outcome = mirror_->land(request, &mirrored);
        if (outcome == preview::PreviewMirror::Outcome::Landed) {
            ++stats->restored;
            stats->bytes += mirrored.preview_size;
            if (plan.conflict) ++stats->conflicts;
            RestoreItem item;
            item.path = plan.local;
            item.path_hash = hash;
            item.size = mirrored.preview_size;
            item.at = request.now_s;
            stats->items.insert(stats->items.begin(), item);
            if (stats->items.size() > kRestoreMaxStatusPaths) {
                stats->items.resize(kRestoreMaxStatusPaths);
            }
            log("restore_preview path_hash=" + hash +
                " size=" + std::to_string(mirrored.preview_size) +
                " landing=" + restore_landing_name(plan.landing));
            record(plan, "write", plan.conflict ? "size_mismatch" : "", mirrored.preview_size,
                   mirrored.preview_sha256, request.orig_mtime, "preview_mirror");
            return true;
        }
        log("restore_preview_miss path_hash=" + hash + " reason=" +
            (outcome == preview::PreviewMirror::Outcome::Missing
                 ? std::string("missing")
                 : (mirrored.reason.empty() ? std::string("mirror") : mirrored.reason)));
    }
    const std::string part = plan.local + ".part-" + config_.part_tag;
    // A .part file is always ours: a stale one from an interrupted run is
    // removed before the exclusive create. The final name is never touched.
    if (fs_->exists(part)) fs_->unlink(part);
    const int fd = fs_->open_part(part, &err);
    if (fd < 0) {
        ++stats->failed;
        log("restore_fail path_hash=" + hash + " reason=part_open");
        record(plan, "failed", "", plan.target.size, "", 0, "part_open");
        return false;
    }
    dav::Url url;
    if (!make_url(plan.target.rel, &url, &err)) {
        fs_->close_fd(fd);
        fs_->unlink(part);
        ++stats->failed;
        log("restore_fail path_hash=" + hash + " reason=bad_url");
        record(plan, "failed", "", plan.target.size, "", 0, "bad_url");
        return false;
    }
    int64_t written = 0;
    std::string sha;
    RestoreDownloadError derr;
    if (!download_with_retries(url, fd, &written, &sha, &derr)) {
        fs_->close_fd(fd);
        fs_->unlink(part);
        ++stats->failed;
        if (derr.code == "InsecureRedirect") {
            // The server answered with a redirect to a plain-http host: refuse
            // instead of leaking the Basic header or the signed query.
            log("restore_redirect_reject path_hash=" + hash + " reason=insecure" +
                redirect_host_suffix(derr.redirect_host));
        } else {
            log("restore_fail path_hash=" + hash + " reason=" + redirect_failure_reason(derr.code) +
                redirect_host_suffix(derr.redirect_host));
        }
        record(plan, "failed", "", written, sha, 0, redirect_failure_reason(derr.code));
        return false;
    }
    if (derr.redirects > 0) {
        // Signed cross-host redirects are followed unauthenticated; the log says
        // so even when the chain came back to the origin host.
        log("restore_redirect path_hash=" + hash + " hops=" + std::to_string(derr.redirects) +
            " auth=" + (derr.auth_stripped ? "stripped" : "kept") +
            " back_to_origin=" + (derr.back_to_origin ? "1" : "0") +
            redirect_host_suffix(derr.redirect_host));
    }
    if (!fs_->fsync(fd)) {
        fs_->close_fd(fd);
        fs_->unlink(part);
        ++stats->failed;
        log("restore_fail path_hash=" + hash + " reason=fsync_failed");
        record(plan, "failed", "", written, sha, 0, "fsync_failed");
        return false;
    }
    fs_->close_fd(fd);
    if (plan.target.size >= 0 && written != plan.target.size) {
        fs_->unlink(part);
        ++stats->failed;
        log("restore_fail path_hash=" + hash + " reason=size_mismatch");
        record(plan, "failed", "", written, sha, 0, "size_mismatch");
        return false;
    }
    std::string expected_sha;
    if (journal_ && journal_->lookup(plan.target.rel, &expected_sha) && !expected_sha.empty() &&
        !sha.empty() && lower_copy(expected_sha) != lower_copy(sha)) {
        fs_->unlink(part);
        ++stats->failed;
        log("restore_fail path_hash=" + hash + " reason=hash_mismatch");
        record(plan, "failed", "", written, sha, 0, "hash_mismatch");
        return false;
    }
    if (cancel && cancel->load()) {
        fs_->unlink(part);
        ++stats->failed;
        log("restore_fail path_hash=" + hash + " reason=cancelled");
        record(plan, "failed", "", written, sha, 0, "cancelled");
        return false;
    }
    int64_t raced_size = -1;
    int64_t raced_mtime = 0;
    if (fs_->stat_file(plan.local, &raced_size, &raced_mtime) || fs_->is_symlink(plan.local)) {
        fs_->unlink(part);
        ++stats->skipped;
        log("restore_skip path_hash=" + hash + " reason=exists_race");
        record(plan, "skip", "", raced_size >= 0 ? raced_size : plan.target.size, "", raced_mtime,
               "exists_race");
        return false;
    }
    if (!fs_->rename_no_clobber(part, plan.local)) {
        fs_->unlink(part);
        ++stats->skipped;
        log("restore_skip path_hash=" + hash + " reason=exists_race");
        record(plan, "skip", "", raced_size >= 0 ? raced_size : plan.target.size, "", raced_mtime,
               "exists_race");
        return false;
    }
    // A metadata retry never downloads the original again, nor does it run
    // on an existing file, a preview mirror hit or a dry run.
    if (!config_.dry_run && config_.apply_metadata) {
        std::string local_sha = sha;
        for (int attempt = 0; ; ++attempt) {
            if (config_.apply_metadata(plan.target.rel, plan.local, written, sha, &local_sha)) break;
            if (attempt >= kRestoreRetries || (cancel && cancel->load())) {
                ++stats->failed;
                log("restore_fail path_hash=" + hash + " reason=meta_restore_failed");
                record(plan, "failed", "", written, sha, 0, "meta_restore_failed");
                return false;
            }
            sleeper_->sleep_ms(restore_retry_delay_ms(attempt + 1));
        }
    }
    if (!config_.dry_run) {
        RestoreMetaHook* hook = meta_hook_ != nullptr ? meta_hook_ : &meta_default_;
        hook->on_landed(plan.local, plan.target.rel, sha);
    }
    ++stats->restored;
    stats->bytes += written;
    if (plan.conflict) ++stats->conflicts;
    int64_t final_size = written;
    int64_t final_mtime = 0;
    if (!fs_->stat_file(plan.local, &final_size, &final_mtime)) final_size = written;
    RestoreItem item;
    item.path = plan.local;
    item.path_hash = hash;
    item.size = final_size;
    item.at = static_cast<int64_t>(time(nullptr));
    stats->items.insert(stats->items.begin(), item);
    if (stats->items.size() > kRestoreMaxStatusPaths) {
        stats->items.resize(kRestoreMaxStatusPaths);
    }
    log("restore_ok path_hash=" + hash + " size=" + std::to_string(written) + " landing=" +
        restore_landing_name(plan.landing) +
        (plan.conflict ? " conflict=size_mismatch" : ""));
    record(plan, "write", plan.conflict ? "size_mismatch" : "", final_size, sha, final_mtime,
           plan.reason);
    return true;
}
RestoreStats RestoreEngine::run(std::atomic<bool>* cancel) {
    RestoreStats stats;
    stats.dry_run = config_.dry_run;
    if (!dav_ || !fs_ || !sleeper_) {
        stats.err = "engine not wired";
        return stats;
    }
    if (config_.local_root.empty()) {
        stats.err = "no local root";
        return stats;
    }
    if (!base_ok_) {
        stats.err = "bad base url";
        log("restore_fail reason=bad_base_url");
        return stats;
    }
    if (fs_->is_symlink(config_.local_root)) {
        stats.err = "symlink root";
        log("restore_fail reason=symlink_root");
        return stats;
    }
    std::string album_root = config_.album_root.empty() ? config_.storage_root : config_.album_root;
    while (album_root.size() > 1 && album_root.back() == '/') album_root.pop_back();
    if (config_.album_allowed) {
        // A missing, relative or "/" album root would spread restored files
        // over the whole filesystem: refuse instead.
        if (album_root.empty() || album_root == "/" || album_root.front() != '/') {
            stats.err = "bad album root";
            log("restore_fail reason=bad_album_root");
            return stats;
        }
        if (fs_->is_symlink(album_root)) {
            stats.err = "symlink album root";
            log("restore_fail reason=symlink_album_root");
            return stats;
        }
    }
    std::vector<Target> found;
    if (!enumerate(&found, &stats, cancel)) {
        if (stats.stopped) log("restore_stop reason=cancel");
        log("restore_done listed=0 restored=0 skipped=0 failed=" + std::to_string(stats.failed) +
            " bytes=0 stopped=1");
        return stats;
    }
    std::vector<Plan> plans;
    int writes = 0;
    int known_conflicts = 0;
    int64_t expected_mirror = 0;
    int64_t expected_album = 0;
    for (const Target& target : found) {
        if (cancel && cancel->load()) {
            stats.stopped = true;
            break;
        }
        Plan plan;
        if (!plan_one(target, album_root, &plan, &stats)) continue;
        if (!plan.skip) {
            // restore.max_files bounds the number of files this run may write;
            // skips and conflicts are still judged and recorded.
            if (!config_.dry_run && config_.max_files > 0 && writes >= config_.max_files) break;
            if (plan.target.size > 0) {
                if (plan.landing == RestoreLanding::Album) {
                    expected_album += plan.target.size;
                } else {
                    expected_mirror += plan.target.size;
                }
            }
            ++writes;
        }
        if (plan.conflict) ++known_conflicts;
        plans.push_back(std::move(plan));
    }
    if (!config_.dry_run) {
        struct SpaceCheck {
            const char* root_name;
            const std::string* root;
            int64_t expected;
        };
        const SpaceCheck checks[2] = {
                {"mirror", &config_.local_root, expected_mirror},
                {"album", &album_root, expected_album},
        };
        for (const SpaceCheck& check : checks) {
            if (check.expected <= 0) continue;
            int64_t free_bytes = 0;
            if (!fs_->free_bytes(*check.root, &free_bytes)) continue;
            const int64_t need = check.expected + check.expected / 5 + kRestoreSpaceSlackBytes;
            if (free_bytes < need) {
                stats.nospace = true;
                log("restore_nospace free=" + std::to_string(free_bytes) +
                    " need=" + std::to_string(need) + " root=" + check.root_name);
                log("restore_done listed=" + std::to_string(stats.listed) +
                    " restored=0 skipped=0 failed=" + std::to_string(stats.failed) +
                    " bytes=0 nospace=1");
                return stats;
            }
        }
    }
    log("restore_start mode=" + std::string(restore_landing_name(config_.landing)) +
        " files=" + std::to_string(writes) + " max_files=" + std::to_string(config_.max_files) +
        " max_bytes=" + std::to_string(config_.max_bytes) +
        " dry_run=" + (config_.dry_run ? "1" : "0") +
        " album=" + (config_.album_allowed ? "1" : "0") +
        " conflicts=" + std::to_string(known_conflicts));
    for (const Plan& plan : plans) {
        if (cancel && cancel->load()) {
            stats.stopped = true;
            log("restore_stop reason=cancel");
            break;
        }
        if (safe_lock_present()) {
            stats.stopped = true;
            log("restore_stop reason=safe_lock");
            break;
        }
        if (plan.skip) {
            ++stats.skipped;
            const std::string hash = restore_path_hash(plan.target.rel);
            if (plan.conflict) {
                ++stats.conflicts;
                log("restore_conflict path_hash=" + hash +
                    " landing=" + restore_landing_name(plan.landing) + " reason=" + plan.reason);
            } else {
                log("restore_skip path_hash=" + hash +
                    " landing=" + restore_landing_name(plan.landing) + " reason=" + plan.reason);
            }
            // A journal digest confirms the local file we restored/uploaded
            // earlier; it is recorded but never used to overwrite anything.
            std::string journal_sha;
            if (journal_) journal_->lookup(plan.target.rel, &journal_sha);
            record(plan, plan.conflict ? "conflict" : "skip",
                   plan.conflict ? plan.reason.c_str() : "",
                   plan.target.size >= 0 ? plan.target.size : plan.local_size, journal_sha,
                   plan.local_mtime, plan.reason);
            continue;
        }
        if (config_.max_files > 0 && stats.restored + stats.planned >= config_.max_files) break;
        if (config_.max_bytes > 0 && stats.bytes >= config_.max_bytes) break;
        restore_one(plan, &stats, cancel);
    }
    log("restore_done listed=" + std::to_string(stats.listed) +
        " restored=" + std::to_string(stats.restored) +
        " skipped=" + std::to_string(stats.skipped) + " failed=" + std::to_string(stats.failed) +
        " bytes=" + std::to_string(stats.bytes) +
        " conflicts=" + std::to_string(stats.conflicts) +
        " planned=" + std::to_string(stats.planned) +
        " stopped=" + (stats.stopped ? "1" : "0") +
        " dry_run=" + (stats.dry_run ? "1" : "0"));
    return stats;
}
}  // namespace mgs
