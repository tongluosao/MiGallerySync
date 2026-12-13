// Append-only journal for scan results (M1).
//
// One JSON object per line. The file is created 0600 and only ever appended to;
// on open the existing records are replayed and a trailing partial line or the
// first corrupt record is truncated away so later appends stay parseable.
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <unordered_set>

namespace mgs {

// Escapes a UTF-8 string for a JSON string literal (quotes, backslashes and
// control characters only; multi-byte UTF-8 passes through unchanged).
std::string journal_escape(const std::string& text);

class Journal {
  public:
    Journal() = default;
    ~Journal();
    Journal(const Journal&) = delete;
    Journal& operator=(const Journal&) = delete;

    // Opens (creating when needed) the journal and replays complete records.
    // Returns false and sets err when the file cannot be opened.
    bool open(const std::string& path, std::string* err);
    void close();

    // True when an add record for the same (path,size,mtime) was already
    // recorded (or appended by this process).
    bool seen(const std::string& rel_path, int64_t size, int64_t mtime) const;

    // Appends one add record. fsync runs every sync_every records (0 = never).
    bool append_add(const std::string& rel_path, int64_t size, int64_t mtime, int64_t ts,
                    std::string* err);

    size_t record_count() const { return records_; }
    uint64_t truncated_bytes() const { return truncated_bytes_; }
    const std::string& path() const { return path_; }
    void set_sync_every(int count) { sync_every_ = count; }

  private:
    bool replay(const std::string& line);
    bool write_all(const char* data, size_t len, std::string* err);
    static uint64_t key_hash(const std::string& rel_path, int64_t size, int64_t mtime);

    std::string path_;
    int fd_ = -1;
    size_t records_ = 0;
    uint64_t truncated_bytes_ = 0;
    int sync_every_ = 32;
    int unsynced_ = 0;
    std::unordered_set<uint64_t> seen_;
};

}  // namespace mgs
