// mgs-meta/2 sidecar: schema v2 encode/parse (strict), path rules, state file,
// and small HTTP helpers shared by the upload queue, the backfill worker and
// the download restore path. Authoritative definition: metadata-v2-spec.md §4.
#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <map>
#include <string>
#include <vector>

#include "guard.h"
#include "json_lite.h"
#include "meta_snapshot.h"

namespace mgs::meta_v2 {

constexpr size_t kMaxMetaBytes = 32768;
constexpr size_t kMaxV1Bytes = 2048;
constexpr int64_t kMinMs = 946684800000LL;    // 2000-01-01T00:00:00Z
constexpr int64_t kMaxMs = 4102444800000LL;   // 2100-01-01T00:00:00Z (exclusive)
constexpr size_t kEmbeddedMaxBytes = 16 * 1024;

// True when ms falls in the plausible range [kMinMs, kMaxMs) and is not in the
// future beyond now+86400s.
bool plausible_ms(int64_t ms, int64_t now_ms);
bool in_ms_range(int64_t ms);

// --- schema value types -----------------------------------------------------
struct ExifData {
    std::map<std::string, std::string> values;  // schema key -> value (all strings/numbers stringified)
    bool empty() const { return values.empty(); }
};

struct GpsData {
    bool has_lat = false;
    bool has_lon = false;
    double lat = 0, lon = 0;
    std::map<std::string, std::string> extra;  // remaining gps.* keys (alt, speed,...)
    bool empty() const { return !has_lat && !has_lon && extra.empty(); }
};

struct Embedded {
    bool has_exif = false;
    ExifData exif;
    GpsData gps;
    bool xmp_present = false;
    bool has_xmp_sha = false;
    std::string xmp_sha256;
    bool icc_present = false;
    bool has_icc_sha = false;
    std::string icc_sha256;
    bool has_icc_profile = false;
    std::string icc_profile;
    bool has_mp4 = false;
    std::map<std::string, std::string> mp4;  // numeric values stringified; timestamps as ISO strings
    bool empty() const {
        return !has_exif && exif.empty() && gps.empty() && !xmp_present && !has_xmp_sha &&
               !icc_present && !has_icc_sha && !has_icc_profile && !has_mp4;
    }
};

struct Media {
    bool has_width = false;
    int64_t width = 0;
    bool has_height = false;
    int64_t height = 0;
    bool has_duration = false;
    int64_t duration_ms = 0;
    bool has_rot = false;
    int rot = 0;
    bool has_orientation = false;
    int orientation = 0;
    bool has_format = false;
    std::string format;
    bool has_video = false;
    bool video = false;
    bool empty() const {
        return !has_width && !has_height && !has_duration && !has_rot && !has_orientation &&
               !has_format && !has_video;
    }
};

struct Gallery {
    bool has_media_id = false;
    int64_t media_id = 0;
    bool has_server_id = false;
    std::string server_id;
    bool has_album_id = false;
    int64_t album_id = 0;
    bool has_album_name = false;
    std::string album_name;
    bool has_description = false;
    std::string description;
    bool has_is_favorite = false;
    bool is_favorite = false;
    bool has_date_taken_ms = false;
    int64_t date_taken_ms = 0;
    bool has_mixed_date_time_ms = false;
    int64_t mixed_date_time_ms = 0;
    bool has_width = false;
    int64_t width = 0;
    bool has_height = false;
    int64_t height = 0;
    bool has_local_flag = false;
    int64_t local_flag = 0;
    bool empty() const {
        return !has_media_id && !has_server_id && !has_album_id && !has_album_name &&
               !has_description && !has_is_favorite && !has_date_taken_ms && !has_mixed_date_time_ms &&
               !has_width && !has_height && !has_local_flag;
    }
};

struct Generator {
    std::string backend = "native";
    std::string version = "1.0";
};

struct MetaV2 {
    int schema = 0;  // 1 or 2
    int64_t length = -1;
    bool has_sha = false;
    std::string sha256;
    bool has_kind = false;
    bool has_mtime_source = false;
    bool has_taken_source = false;
    std::string kind;  // image / video
    bool has_mtime_ms = false;
    int64_t mtime_ms = 0;
    std::string mtime_source;
    bool has_taken_ms = false;
    int64_t taken_ms = 0;
    std::string taken_source;
    bool has_taken_local = false;
    std::string taken_local;
    bool has_tz = false;
    int tz_offset_minutes = 0;
    Media media;
    Embedded embedded;
    Gallery gallery;
    Generator generator;
    bool has_written_at_ms = false;
    int64_t written_at_ms = 0;
    bool has_previous_schema = false;
    std::string previous_schema;
    // v1 semantics
    bool has_video = false;
    bool video = false;
};

// Encode v2 to the canonical single-line UTF-8 JSON (LF-terminated, <=32768).
// Fails with reason "invalid_too_large" when the body exceeds the limit, or
// "bad_field" if required fields are missing/out of range.
bool encode(const MetaV2& meta, std::string* out, std::string* reason);

// Strict parse. Accepts schema "mgs-meta/2" (strict) and "mgs-meta/1"
// (compat, max 2048 bytes). Returns false with reason ("bad_json", "bad_schema",
// "bad_field", "invalid_size", "invalid_too_large").
bool parse(const std::string& body, MetaV2* out, std::string* reason);

// Thread-local flag set by the download restore path when the sidecar supplied
// mtimeMs; readers (SlimPreviewHook/preview worker) must not normalize mtime then.
bool mtime_restored_flag();
void set_mtime_restored_flag(bool v);

// Parse a json::Value for v2/v1 (shared helper, no file I/O).
bool parse_value(const json::Value& root, MetaV2* out, std::string* reason);

// --- path / kind helpers ----------------------------------------------------
bool valid_rel(const std::string& rel);
bool kind_for_rel(const std::string& rel, std::string* kind, std::string* format);
std::string ext_lower(const std::string& rel);
std::string path_hash(const std::string& rel);  // sha256(rel)[:8]
std::string join_rel(const std::string& root, const std::string& rel);  // root + '/' + rel

// --- state file (data_dir/metadata_v2_state.json) ---------------------------
struct PendingWrite {
    std::string rel;
    std::string sha256;
    bool has_sha = false;
    bool has_kind = false;
    bool has_mtime_source = false;
    bool has_taken_source = false;
    int64_t length = 0;
    int64_t since = 0;
};
struct State {
    int version = 2;
    std::string target;
    std::string cursor;
    std::vector<std::string> done;  // "rel|sha"
    std::map<std::string, std::string> failed;  // rel -> reason
    int64_t last_run_ms = 0;
    std::vector<PendingWrite> pending;
};
bool load_state(const std::string& data_dir, State* out);
bool save_state(const std::string& data_dir, const State& state);
void state_done_add(State* state, const std::string& rel, const std::string& sha);
bool state_done_has(const State* state, const std::string& rel, const std::string& sha);
void state_add_pending(State* state, const std::string& rel, const std::string& sha, int64_t length,
                       int64_t since);
void state_remove_pending(State* state, const std::string& rel, const std::string& sha);

// --- logging ---------------------------------------------------------------
// Structured lines: never an absolute path or credential.
void log_event(const std::string& data_dir, const std::string& line);

// --- stats (shared process-wide counters for /status) -----------------------
struct Stats {
    std::atomic<int64_t> v2_written{0};
    std::atomic<int64_t> v1_upgraded{0};
    std::atomic<int64_t> write_failed{0};
    std::atomic<int64_t> read_failed{0};
    std::atomic<int64_t> invalid{0};
    std::atomic<int64_t> backfill_runs{0};
    std::atomic<int64_t> backfill_done{0};
    std::atomic<int64_t> backfill_failed{0};
    std::atomic<int64_t> last_backfill_ms{0};
};
Stats& stats();
std::string stats_json(int64_t pending_writes);

// --- time helpers (see metadata-v2-spec.md §4.7) --------------------------
int64_t now_ms();
std::string format_iso_utc(int64_t ms);
// Render ms at a fixed offset from UTC (offset 0 = renderUTC); used for
// takenLocal of MP4 / v1 upgrades and as the primitive for renderLocal.
std::string format_local_wall(int64_t ms, int tz_offset_minutes);
// Strict EXIF OffsetTime* parse: exactly ±HH:MM, HH 00..14, HH=14 => MM=00,
// total [-840, 840]. "Z", "+0800" and spaces are invalid (§4.7.2).
bool parse_offset_minutes(const std::string& text, int* minutes);
bool parse_iso_utc_seconds(const std::string& text, int64_t* ms);
// Device timezone D (process local timezone unless a test override is set).
bool device_offset_at(int64_t utc_ms, int* minutes);
bool render_local_wall(int64_t ms, std::string* out);
// Parse "YYYY:MM:DD HH:MM:SS" (EXIF) or "YYYY-MM-DD HH:MM:SS" strictly to the
// normalized dash form (§4.7.1); trailing NUL/spaces are trimmed.
bool parse_wall_clock(const std::string& raw, std::string* out_dash);
// §4.7.6 wallToEpoch: interpret the wall clock in device timezone D with DST
// overlap (earlier UTC) / gap (fail-closed) handling. Returns false = invalid.
bool wall_to_epoch(const std::string& wall_dash, int64_t* taken_ms, int* tz_minutes);
// Test seam: override D. fn(utc_ms, &ok) returns offset minutes (ok=false =
// no valid offset). An empty function restores the system timezone.
void set_device_offset_override(std::function<int(int64_t, bool*)> fn);

// Compute takenMs per §4.7 from EXIF/local filename/gallery/mp4 (provider).
struct TakenEvidence {
    bool has_taken = false;
    int64_t taken_ms = 0;
    std::string taken_source;
    bool has_taken_local = false;
    std::string taken_local;
    bool has_tz = false;
    int tz_offset_minutes = 0;
};

// Extract media/embedded/taken from a local file (JPEG EXIF, HEIC EXIF,
// MP4 box parse, PNG text chunks, XMP/ICC digests). Best effort; missing data
// left absent. Never fails the caller.
void probe_local_file(const std::string& abs_path, const std::string& rel,
                      const MetaSnapshot* snap, Media* media, Embedded* embedded,
                      TakenEvidence* taken, int64_t now_ms);

// Read the embedded metadata only (for restore and backfill completeness).
void probe_embedded(const std::string& abs_path, Media* media, Embedded* embedded);

// Read EXIF/GPS and media dims from a JPEG/HEIC file; also returns ICC/XMP
// digests and XMP presence. Best effort.
bool probe_jpeg_embedded(const std::string& abs_path, Media* media, Embedded* embedded);

// MP4/MOV/3GP box parse (embedded.mp4 + video dims/duration/rot).
bool probe_mp4(const std::string& abs_path, Embedded* embedded, Media* media);

// Minimal PNG metadata (tEXt/iTXt/zTXt XMP, eXIf, iCCP, dimensions).
bool probe_png(const std::string& abs_path, Media* media, Embedded* embedded);

// Dimensions from container headers (best effort) for other formats.
bool probe_dimensions(const std::string& abs_path, const std::string& format, Media* media);

// Heuristic "is the sidecar complete" for backfill idempotency: when the local
// file can supply embedded metadata (JPEG/HEIC/MP4/PNG) the sidecar must carry
// the corresponding embedded section; always needs length/sha256/kind.
bool sidecar_complete(const MetaV2& meta, const Embedded& local_probe);

// generator.version source (t16 F6): mgs_native injects the app versionName;
// default "1.0" when no version is available (unit tests keep the default).
std::string generator_version();
void set_generator_version(const std::string& version);

// Build a v2 sidecar for an upload/backfill from local file + already-known
// length/sha256/mtime. base_snapshot optional (gallery). baseline optional v1
// time fields (for upgrade). generator backend "native". Returns false with
// reason (e.g. "bad_field" unknown kind).
bool build_for_local(const std::string& abs_path, const std::string& rel, int64_t length,
                     const std::string& sha256, int64_t mtime_ms,
                     const MetaSnapshot* snap, const MetaV2* baseline, MetaV2* out,
                     std::string* reason);

// Merge a v1 baseline's time fields into out (taken/mtime/tz) preserving them.
void merge_baseline(const MetaV2& baseline, MetaV2* out);

// Parse .mgs-hashes sidecar: "mgs-hash/1 <sha> <len>" or "mgs-hash/2 ...". Returns
// full-file sha256 and length when trustworthy for the given expected length.
bool parse_hash_sidecar(const std::string& body, std::string* sha256, int64_t* length);

// Read an existing sidecar body and parse it.
struct ReadResult {
    bool ok = false;
    bool missing = false;
    std::string reason;  // not_found, http_<s>, timeout, too_large, bad_json, bad_schema, bad_field, invalid_size
    MetaV2 meta;
};
ReadResult parse_sidecar_body(const std::string& body);

}  // namespace mgs::meta_v2
