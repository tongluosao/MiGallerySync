// P2.8 slim ledger (slim_ledger.jsonl).
//
// One append-only JSONL file in the engine data dir, created 0600, one line per
// state change. The engine never rewrites or truncates it: a later line for the
// same orig_path wins when the index is replayed. That is what makes the two
// dangerous directions safe:
//   * an upload of a small preview would overwrite the cloud original, so the
//     queue asks this ledger first (see upload_decision());
//   * a later restore (full original or preview-only) appends a new state
//     instead of editing history.
#pragma once

#include <cstdint>
#include <map>
#include <string>
#include <vector>

namespace mgs::slim {

constexpr const char* kSlimLedgerName = "slim_ledger.jsonl";

// A single ledger line is bounded: anything larger is a corrupt/hostile file and
// is skipped (the ledger is diagnostics + safety index, never a data channel).
constexpr size_t kSlimLedgerMaxLineBytes = 8192;
constexpr size_t kSlimLedgerMaxBytes = 4u * 1024u * 1024u;
constexpr size_t kSlimLedgerMaxEntries = 20000;

enum class SlimState {
    Slimmed,   // local bytes at orig_path are the preview
    Restored,  // local bytes at orig_path are the full original again
    Failed,    // an attempt failed and nothing was replaced
};

const char* slim_state_name(SlimState state);          // "SLIMMED" / "RESTORED" / "FAILED"
SlimState slim_state_from_name(const std::string& name, SlimState fallback);

struct LedgerEntry {
    std::string orig_path;    // absolute media path
    std::string orig_sha256;  // SHA-256 of the uploaded original bytes
    int64_t orig_size = 0;
    int64_t orig_mtime = 0;  // device mtime of the original (restored on revert)
    std::string remote_rel;  // path relative to the WebDAV root
    std::string preview_sha256;
    int64_t preview_size = 0;
    SlimState state = SlimState::Slimmed;
    int64_t ts = 0;
    std::string reason;
};

// One JSON object plus '\n'. Empty fields are omitted, never written as null.
std::string ledger_line(const LedgerEntry& entry);

// Parses one line (trailing whitespace/newline allowed). Unknown keys are
// ignored so a future field never makes an older binary reject the line.
bool ledger_parse_line(const std::string& text, LedgerEntry* out, std::string* reason);

// Appends one line with O_APPEND + O_CREAT (0600) and fsyncs it. A missing
// data_dir, a failed write or a full disk all fail loudly.
bool ledger_append(const std::string& data_dir, const LedgerEntry& entry, std::string* err);

// Effective view: the last accepted line per orig_path (and per remote_rel).
class LedgerIndex {
  public:
    bool load(const std::string& data_dir, std::string* err = nullptr);
    void clear();
    bool empty() const { return entries_.empty(); }
    size_t size() const { return entries_.size(); }
    const LedgerEntry* find_path(const std::string& abs_path) const;
    const LedgerEntry* find_rel(const std::string& remote_rel) const;
    const std::vector<LedgerEntry>& entries() const { return entries_; }
    int slimmed_count() const;
    int restored_count() const;
    // orig_size - preview_size over every SLIMMED entry (never negative).
    int64_t reclaimed_bytes() const;

  private:
    // Insertion order is kept for /status output; the maps point at entries_.
    std::vector<LedgerEntry> entries_;
    std::map<std::string, size_t> by_path_;
    std::map<std::string, size_t> by_rel_;
};

// The upload guard: may the queue push the local bytes at abs_path?
//
//   * no entry / RESTORED          -> Allow
//   * SLIMMED and size==preview    -> SkipPreview (a digest mismatch also skips)
//   * SLIMMED and size==orig       -> Allow (the original is back on disk)
//   * anything else                -> SkipUnknown (fail closed)
enum class UploadDecision { Allow, SkipPreview, SkipHash, SkipUnknown };

UploadDecision upload_decision(const LedgerIndex& index, const std::string& abs_path,
                               int64_t local_size, const std::string& local_sha256);

// Short reason token for the queue journal: "slim_preview", "slim_preview_hash",
// "slim_size_unknown" ("" for Allow).
const char* upload_reason(UploadDecision decision);

}  // namespace mgs::slim
