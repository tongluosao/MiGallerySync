// P0.5 EXIF writer: read and rewrite the few JPEG EXIF facts the sidecar
// snapshot restores (DateTimeOriginal / GPS / Orientation, plus Make/Model and
// DateTime), without a third-party dependency.
//
// Safety model:
//   * the JPEG is rewritten through <path>.exif-<pid> and renamed over the
//     target only after every byte was written and fsync'ed, so an interrupted
//     run leaves the original untouched;
//   * a file whose EXIF we cannot parse is left exactly as it is
//     (exif_write_fields returns false with reason "bad_exif") - never rebuilt
//     from scratch on top of unknown data;
//   * every other JPEG segment (APP0/JFIF, APP2/ICC, XMP APP1, DQT/DHT/SOF,
//     SOS and the entropy-coded stream) is copied verbatim;
//   * IFD0/ExifIFD/GPS IFD1 entries that P0.5 does not set are preserved with
//     their original raw values (including the IFD1 embedded thumbnail), so a
//     restored photo keeps lens/exposure/etc.;
//   * non-JPEG media is never touched: the caller keeps its mtime only.
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>

namespace mgs {

// The EXIF facts a snapshot carries. has_* = false means "do not touch".
struct ExifFields {
    bool has_date_taken = false;
    int64_t date_taken = 0;  // unix seconds, rendered as local time
    bool has_gps = false;
    double gps_lat = 0.0;  // -90..90 (N positive)
    double gps_lon = 0.0;  // -180..180 (E positive)
    bool has_orientation = false;
    int orientation = 0;  // EXIF 1..8
    bool has_make = false;
    std::string make;
    bool has_model = false;
    std::string model;
    bool has_date_modified = false;  // IFD0 DateTime (0x0132)
    int64_t date_modified = 0;
};

// True when path names a file that starts with the SOI marker (FFD8).
bool exif_is_jpeg(const std::string& path);
// Same test on a memory buffer.
bool exif_is_jpeg_bytes(const void* data, size_t len);
// True when the lower-case extension is .jpg/.jpeg (no filesystem access).
bool exif_jpeg_name(const std::string& path);

// Reads the P0.5 tags. Missing tags leave the matching has_* flag false and do
// not fail; a missing/unreadable/malformed file fails with a short reason
// ("io", "not_jpeg", "bad_exif", "no_exif").
bool exif_read_fields(const std::string& path, ExifFields* out, std::string* reason);

// Writes the provided fields into the JPEG at path. False with a short reason
// ("io", "not_jpeg", "bad_jpeg", "bad_exif", "exif_too_large", "rename") and
// the original file left untouched. When none of the fields is set this is a
// no-op that returns true with reason "nothing".
bool exif_write_fields(const std::string& path, const ExifFields& fields, std::string* reason);

// Copies the metadata segments of the JPEG at `from` into the JPEG at
// `to_path`: the first EXIF APP1 segment is transplanted verbatim (every tag,
// not just the P0.5 ones) and every APP2 ICC_PROFILE segment is carried over,
// replacing whatever `to_path` had. Other segments of `to_path` (APP0/JFIF,
// XMP, DQT/DHT/SOF, SOS and the entropy stream) are kept byte for byte, so the
// preview's pixels are never touched. Written through
// "<to_path>.mgs-md-<pid>" + fsync + rename: an interruption leaves `to_path`
// intact. Non-JPEG input (HEIC/PNG) fails with reason "not_jpeg" — those
// containers keep metadata in boxes, not in JPEG segments.
// *icc_segments (optional) receives the number of ICC segments copied.
bool exif_copy_metadata(const std::string& from, const std::string& to_path, int* icc_segments,
                        std::string* reason);

// Sets the file mtime to unix_seconds (no symlink following on POSIX).
bool exif_set_mtime(const std::string& path, int64_t unix_seconds, std::string* reason);

// Stat helpers used by the snapshot/restore path (size + mtime seconds).
bool exif_stat_file(const std::string& path, int64_t* size, int64_t* mtime);

// "YYYY:MM:DD HH:MM:SS" in local time (19 chars, no terminator).
std::string exif_format_datetime(int64_t unix_seconds);
// Inverse of exif_format_datetime; accepts the 19-char form (mktime, local).
bool exif_parse_datetime(const std::string& text, int64_t* unix_seconds);

}  // namespace mgs
