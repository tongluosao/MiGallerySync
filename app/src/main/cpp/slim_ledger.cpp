// P2.8 slim ledger (see slim_ledger.h).
#include "slim_ledger.h"

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstring>

#include <fcntl.h>
#include <sys/stat.h>

#ifndef _WIN32
#include <unistd.h>
#else
#include <io.h>
#include <process.h>
#endif

#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif
#ifndef O_BINARY
#define O_BINARY 0
#endif

#include "json_lite.h"

namespace mgs {
namespace slim {
namespace {

void json_quote(std::string& out, const std::string& text) {
    out += '"';
    for (const char raw : text) {
        const unsigned char c = static_cast<unsigned char>(raw);
        switch (c) {
            case '"':
                out += "\\\"";
                break;
            case '\\':
                out += "\\\\";
                break;
            case '\n':
                out += "\\n";
                break;
            case '\r':
                out += "\\r";
                break;
            case '\t':
                out += "\\t";
                break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += static_cast<char>(c);
                }
                break;
        }
    }
    out += '"';
}

void append_key(std::string& out, const char* key, const std::string& value) {
    if (value.empty()) return;
    out += ",\"";
    out += key;
    out += "\":";
    json_quote(out, value);
}

void append_key_i64(std::string& out, const char* key, int64_t value) {
    if (value <= 0) return;
    out += ",\"";
    out += key;
    out += "\":";
    out += std::to_string(value);
}

void set_reason(std::string* reason, const char* text) {
    if (reason) *reason = text;
}

bool json_string(const json::Value* obj, const char* key, std::string* out) {
    if (obj == nullptr || out == nullptr) return false;
    const json::Value* value = obj->find(key);
    if (value == nullptr || !value->is_string()) return false;
    *out = value->str;
    return true;
}

bool json_i64(const json::Value* obj, const char* key, int64_t* out) {
    if (obj == nullptr || out == nullptr) return false;
    const json::Value* value = obj->find(key);
    if (value == nullptr || !value->is_number()) return false;
    *out = static_cast<int64_t>(value->number);
    return true;
}

}  // namespace

const char* slim_state_name(SlimState state) {
    switch (state) {
        case SlimState::Slimmed:
            return "SLIMMED";
        case SlimState::Restored:
            return "RESTORED";
        case SlimState::Failed:
            return "FAILED";
    }
    return "SLIMMED";
}

SlimState slim_state_from_name(const std::string& name, SlimState fallback) {
    if (name == "SLIMMED") return SlimState::Slimmed;
    if (name == "RESTORED") return SlimState::Restored;
    if (name == "FAILED") return SlimState::Failed;
    return fallback;
}

std::string ledger_line(const LedgerEntry& entry) {
    std::string out = "{\"state\":";
    json_quote(out, slim_state_name(entry.state));
    append_key(out, "orig_path", entry.orig_path);
    append_key(out, "orig_sha256", entry.orig_sha256);
    append_key_i64(out, "orig_size", entry.orig_size);
    append_key_i64(out, "orig_mtime", entry.orig_mtime);
    append_key(out, "remote_rel", entry.remote_rel);
    append_key(out, "preview_sha256", entry.preview_sha256);
    append_key_i64(out, "preview_size", entry.preview_size);
    append_key_i64(out, "ts", entry.ts);
    append_key(out, "reason", entry.reason);
    out += "}\n";
    return out;
}

bool ledger_parse_line(const std::string& text, LedgerEntry* out, std::string* reason) {
    if (out == nullptr) {
        set_reason(reason, "no_out");
        return false;
    }
    // Trim trailing CR/LF and spaces: a file that was edited by hand on Windows
    // must still parse.
    size_t end = text.size();
    while (end > 0 && (text[end - 1] == '\n' || text[end - 1] == '\r' || text[end - 1] == ' ' ||
                       text[end - 1] == '\t')) {
        --end;
    }
    if (end < 2) {
        set_reason(reason, "empty");
        return false;
    }
    json::Value root;
    char err[96] = {};
    if (!json::parse(text.c_str(), end, &root, err, sizeof(err)) || !root.is_object()) {
        set_reason(reason, "bad_json");
        return false;
    }
    LedgerEntry entry;
    std::string state_name;
    if (!json_string(&root, "state", &state_name)) {
        // state is mandatory: an entry without it cannot be interpreted safely.
        set_reason(reason, "no_state");
        return false;
    }
    entry.state = slim_state_from_name(state_name, SlimState::Slimmed);
    if (!json_string(&root, "orig_path", &entry.orig_path) || entry.orig_path.empty()) {
        set_reason(reason, "no_path");
        return false;
    }
    json_string(&root, "orig_sha256", &entry.orig_sha256);
    json_i64(&root, "orig_size", &entry.orig_size);
    json_i64(&root, "orig_mtime", &entry.orig_mtime);
    json_string(&root, "remote_rel", &entry.remote_rel);
    json_string(&root, "preview_sha256", &entry.preview_sha256);
    json_i64(&root, "preview_size", &entry.preview_size);
    json_i64(&root, "ts", &entry.ts);
    json_string(&root, "reason", &entry.reason);
    *out = std::move(entry);
    return true;
}

bool ledger_append(const std::string& data_dir, const LedgerEntry& entry, std::string* err) {
    if (data_dir.empty()) {
        set_reason(err, "no_dir");
        return false;
    }
    if (entry.orig_path.empty()) {
        set_reason(err, "no_path");
        return false;
    }
    const std::string path = data_dir + "/" + kSlimLedgerName;
    const int fd = ::open(path.c_str(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC | O_BINARY, 0600);
    if (fd < 0) {
        set_reason(err, "open");
        return false;
    }
    const std::string line = ledger_line(entry);
    size_t off = 0;
    bool ok = true;
    while (off < line.size()) {
        const ssize_t n = ::write(fd, line.data() + off, line.size() - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            ok = false;
            break;
        }
        off += static_cast<size_t>(n);
    }
#ifdef _WIN32
    if (ok && _commit(fd) != 0) ok = false;
#else
    if (ok && ::fsync(fd) != 0) ok = false;
#endif
    if (::close(fd) != 0) ok = false;
    if (!ok) {
        set_reason(err, "write");
        return false;
    }
    return true;
}

void LedgerIndex::clear() {
    entries_.clear();
    by_path_.clear();
    by_rel_.clear();
}

bool LedgerIndex::load(const std::string& data_dir, std::string* err) {
    clear();
    if (data_dir.empty()) {
        set_reason(err, "no_dir");
        return false;
    }
    const std::string path = data_dir + "/" + kSlimLedgerName;
    struct stat st {};
    if (stat(path.c_str(), &st) != 0) {
        // Missing ledger is the normal first-run state, not an error.
        return true;
    }
    if (!S_ISREG(st.st_mode)) {
        set_reason(err, "not_file");
        return false;
    }
    if (static_cast<uint64_t>(st.st_size) > kSlimLedgerMaxBytes) {
        set_reason(err, "too_large");
        return false;
    }
    FILE* fp = std::fopen(path.c_str(), "rb");
    if (fp == nullptr) {
        set_reason(err, "open");
        return false;
    }
    std::string line;
    char buf[1024];
    bool ok = true;
    size_t bad = 0;
    while (ok) {
        const size_t n = std::fread(buf, 1, sizeof(buf), fp);
        if (n > 0) {
            for (size_t i = 0; i < n; ++i) {
                const char c = buf[i];
                if (c == '\n') {
                    LedgerEntry entry;
                    std::string why;
                    if (ledger_parse_line(line, &entry, &why)) {
                        // Last line for a path wins; keep the original order for
                        // /status by replacing the stored vector slot.
                        auto it = by_path_.find(entry.orig_path);
                        if (it != by_path_.end()) {
                            entries_[it->second] = entry;
                        } else if (entries_.size() < kSlimLedgerMaxEntries) {
                            by_path_[entry.orig_path] = entries_.size();
                            entries_.push_back(entry);
                        }
                        if (!entry.remote_rel.empty()) {
                            by_rel_[entry.remote_rel] = by_path_[entry.orig_path];
                        }
                    } else if (!line.empty()) {
                        ++bad;
                    }
                    line.clear();
                } else if (line.size() < kSlimLedgerMaxLineBytes) {
                    line += c;
                }
            }
        }
        if (n < sizeof(buf)) break;
    }
    std::fclose(fp);
    // A trailing line without a newline still counts (hand-edited file).
    if (!line.empty()) {
        LedgerEntry entry;
        std::string why;
        if (ledger_parse_line(line, &entry, &why)) {
            auto it = by_path_.find(entry.orig_path);
            if (it != by_path_.end()) {
                entries_[it->second] = entry;
            } else if (entries_.size() < kSlimLedgerMaxEntries) {
                by_path_[entry.orig_path] = entries_.size();
                entries_.push_back(entry);
            }
            if (!entry.remote_rel.empty()) by_rel_[entry.remote_rel] = by_path_[entry.orig_path];
        } else {
            ++bad;
        }
    }
    if (bad > 0 && err != nullptr) {
        // Skipped lines are reported but never fatal: a truncated tail after a
        // power loss must not disable the ledger.
        *err = "skipped:" + std::to_string(bad);
    }
    return true;
}

const LedgerEntry* LedgerIndex::find_path(const std::string& abs_path) const {
    const auto it = by_path_.find(abs_path);
    if (it == by_path_.end()) return nullptr;
    return &entries_[it->second];
}

const LedgerEntry* LedgerIndex::find_rel(const std::string& remote_rel) const {
    const auto it = by_rel_.find(remote_rel);
    if (it == by_rel_.end()) return nullptr;
    return &entries_[it->second];
}

int LedgerIndex::slimmed_count() const {
    int count = 0;
    for (const LedgerEntry& entry : entries_) {
        if (entry.state == SlimState::Slimmed) ++count;
    }
    return count;
}

int LedgerIndex::restored_count() const {
    int count = 0;
    for (const LedgerEntry& entry : entries_) {
        if (entry.state == SlimState::Restored) ++count;
    }
    return count;
}

int64_t LedgerIndex::reclaimed_bytes() const {
    int64_t total = 0;
    for (const LedgerEntry& entry : entries_) {
        if (entry.state != SlimState::Slimmed) continue;
        if (entry.orig_size <= 0 || entry.preview_size <= 0) continue;
        if (entry.orig_size <= entry.preview_size) continue;
        total += entry.orig_size - entry.preview_size;
    }
    return total;
}

UploadDecision upload_decision(const LedgerIndex& index, const std::string& abs_path,
                               int64_t local_size, const std::string& local_sha256) {
    const LedgerEntry* entry = index.find_path(abs_path);
    if (entry == nullptr) return UploadDecision::Allow;
    if (entry->state == SlimState::Restored) return UploadDecision::Allow;
    if (entry->state == SlimState::Failed) {
        // A failed attempt never replaced the file, so the original may still be
        // there; anything that is not the recorded original size fails closed.
        if (entry->orig_size <= 0 || local_size == entry->orig_size) return UploadDecision::Allow;
        return UploadDecision::SkipUnknown;
    }
    if (entry->preview_size > 0 && local_size == entry->preview_size) {
        if (!local_sha256.empty() && !entry->preview_sha256.empty() &&
            local_sha256 != entry->preview_sha256) {
            return UploadDecision::SkipHash;
        }
        return UploadDecision::SkipPreview;
    }
    if (entry->orig_size > 0 && local_size == entry->orig_size) return UploadDecision::Allow;
    return UploadDecision::SkipUnknown;
}

const char* upload_reason(UploadDecision decision) {
    switch (decision) {
        case UploadDecision::Allow:
            return "";
        case UploadDecision::SkipPreview:
            return "slim_preview";
        case UploadDecision::SkipHash:
            return "slim_preview_hash";
        case UploadDecision::SkipUnknown:
            return "slim_size_unknown";
    }
    return "slim_size_unknown";
}

}  // namespace slim
}  // namespace mgs
