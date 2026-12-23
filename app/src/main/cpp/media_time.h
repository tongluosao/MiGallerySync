#pragma once

#include <cstdint>
#include <string>

namespace mgs {
namespace media_time {

// Infers the capture time (unix seconds, local time zone) from EXIF for JPEG
// files, or from common camera/screenshot file name patterns. Returns 0 when
// no reliable time can be determined.
int64_t infer_capture_time(const std::string& abs_path);

// Parses YYYY-MM-DD-HH-MM-SS / YYYYMMDD_HHMMSS style stamps out of a file name.
// Returns 0 when absent or invalid.
int64_t parse_name_time(const std::string& file_name);

// Raw result of the filename-time whitelist parser (same order as
// parse_name_time). Wall-clock stamps leave epoch_ms=false and fill the wall
// fields (device timezone interpretation is up to the caller, §4.7.4);
// 13-digit epoch-ms names (and legacy 10-digit epoch-seconds names, converted
// to ms) return epoch_ms=true with the absolute value in value_ms.
struct NameTime {
    bool epoch_ms = false;
    int64_t value_ms = 0;
    int year = 0;
    int month = 0;
    int day = 0;
    int hour = 0;
    int minute = 0;
    int second = 0;
};
bool parse_name_time_fields(const std::string& file_name, NameTime* out);

// Moves the file's atime/mtime to the inferred capture time when one exists
// and differs from the current mtime. MediaStore uses mtime as datetaken for
// files without EXIF DateTimeOriginal, and shows download time otherwise.
// Returns true when the mtime was changed.
bool normalize_mtime(const std::string& abs_path);

}  // namespace media_time
}  // namespace mgs
