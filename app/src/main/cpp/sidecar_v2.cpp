// mgs-meta/2 sidecar implementation: encode, strict parse, embedded probes,
// state file and small helpers (see sidecar_v2.h, metadata-v2-spec.md §4/§5).
#include "sidecar_v2.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <functional>
#include <mutex>
#include <fcntl.h>
#include <sys/stat.h>

#include "dav.h"
#include "exif_writer.h"
#include "heif_exif.h"
#include "media_time.h"

#ifdef _WIN32
#include <io.h>
#include <process.h>
#include <direct.h>
#else
#include <unistd.h>
#endif

#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif
#ifndef O_BINARY
#define O_BINARY 0
#endif

namespace mgs::meta_v2 {
namespace {

thread_local bool g_mtime_restored = false;
std::mutex g_generator_mu;
std::string g_generator_version = "1.0";

// ICC tag entries contain big-endian offsets, not inline strings. Only
// expose the bounded ASCII description; other types retain the ICC digest.
std::string icc_description(const std::string& profile) {
    auto u32 = [&](size_t i) -> size_t {
        const auto* p = reinterpret_cast<const unsigned char*>(profile.data() + i);
        return (size_t(p[0]) << 24) | (size_t(p[1]) << 16) | (size_t(p[2]) << 8) | p[3];
    };
    if (profile.size() < 132 || profile.compare(36, 4, "acsp") != 0) return {};
    const size_t size = u32(0), count = u32(128);
    if (size < 132 || size > profile.size() || count > 1024 || count > (size - 132) / 12)
        return {};
    const size_t table_end = 132 + count * 12;
    for (size_t i = 132; i < table_end; i += 12) {
        if (profile.compare(i, 4, "desc") != 0) continue;
        const size_t offset = u32(i + 4), length = u32(i + 8);
        if (offset < table_end || offset > size || length < 12 || length > size - offset ||
            profile.compare(offset, 4, "desc") != 0) return {};
        const size_t n = u32(offset + 8);
        if (!n || n > length - 12) return {};
        std::string text;
        for (size_t k = 0; k < n && text.size() < 64; ++k) {
            const unsigned char c = profile[offset + 12 + k];
            if (!c) break;
            if (c < 32 || c > 126) return {};
            if (!text.empty() || c != ' ') text.push_back(static_cast<char>(c));
        }
        while (!text.empty() && text.back() == ' ') text.pop_back();
        return text;
    }
    return {};
}

// ---- JSON writer -------------------------------------------------------
void append_escaped(std::string* out, const std::string& s) {
    out->push_back('"');
    for (unsigned char c : s) {
        if (c == '"') {
            out->append("\\\"");
        } else if (c == '\\') {
            out->append("\\\\");
        } else if (c < 0x20) {
            char buf[8];
            std::snprintf(buf, sizeof(buf), "\\u%04x", c);
            out->append(buf);
        } else {
            out->push_back(static_cast<char>(c));
        }
    }
    out->push_back('"');
}

struct Jw {
    std::string* o;
    int depth = 0;
    bool first = true;
    explicit Jw(std::string* out) : o(out) {}
    void sep() {
        if (!first) o->push_back(',');
        first = false;
    }
    void begin_object() {
        sep();
        o->push_back('{');
        first = true;
        ++depth;
    }
    void end_object() {
        o->push_back('}');
        first = false;
        --depth;
    }
    void begin_array() {
        sep();
        o->push_back('[');
        first = true;
        ++depth;
    }
    void end_array() {
        o->push_back(']');
        first = false;
        --depth;
    }
    void key(const char* k) {
        sep();
        append_escaped(o, k);
        o->push_back(':');
        first = true;
    }
    void str_val(const std::string& v) { append_escaped(o, v); first = false; }
    void raw_value(const std::string& v) { o->append(v); first = false; }
    void str(const char* k, const std::string& v) {
        key(k);
        append_escaped(o, v);
        first = false;
    }
    void num(const char* k, int64_t v) {
        key(k);
        o->append(std::to_string(v));
        first = false;
    }
    void boolean(const char* k, bool v) {
        key(k);
        o->append(v ? "true" : "false");
        first = false;
    }
    void ms_string(const char* k, int64_t v) {
        key(k);
        append_escaped(o, std::to_string(v));
        first = false;
    }
    void dbl(const char* k, double v) {
        key(k);
        char buf[64];
        // 10 significant digits: matches the number->text conversion used when
        // parsing sidecars (%.10g) and keeps GPS coordinates/EXIF rationals
        // lossless enough for an exact Java round-trip (plain %g truncates
        // 121.4737 to 121.474).
        std::snprintf(buf, sizeof(buf), "%.10g", v);
        o->append(buf);
        first = false;
    }
};

// ---- JSON reader helpers ----------------------------------------------
bool get_bool(const json::Value& o, const char* k, bool* out, bool required, std::string* reason) {
    const json::Value* v = o.find(k);
    if (!v) {
        if (required) {
            if (reason) *reason = "bad_field";
            return false;
        }
        return true;
    }
    if (v->type != json::Value::Type::Bool) {
        if (reason) *reason = "bad_field";
        return false;
    }
    *out = v->boolean;
    return true;
}

bool get_int_range(const json::Value& o, const char* k, int64_t lo, int64_t hi, bool* has, int64_t* out,
                   bool required, std::string* reason) {
    const json::Value* v = o.find(k);
    if (!v) {
        if (required) {
            if (reason) *reason = "bad_field";
            return false;
        }
        return true;
    }
    if (v->type != json::Value::Type::Number) {
        if (reason) *reason = "bad_field";
        return false;
    }
    const double d = v->number;
    if (!std::isfinite(d) || d != std::floor(d) || d < static_cast<double>(lo) || d > static_cast<double>(hi)) {
        if (reason) *reason = "bad_field";
        return false;
    }
    if (has) *has = true;
    if (out) *out = static_cast<int64_t>(d);
    return true;
}

// ms fields accept a decimal string or an integer number < 2^53.
bool get_ms(const json::Value& o, const char* k, bool* has, int64_t* out, std::string* reason) {
    const json::Value* v = o.find(k);
    if (!v || v->type == json::Value::Type::Null) return true;
    if (v->type == json::Value::Type::String) {
        const std::string& s = v->str;
        if (s.empty() || s.size() > 20) {
            if (reason) *reason = "bad_field";
            return false;
        }
        for (char c : s) {
            if (c < '0' || c > '9') {
                if (reason) *reason = "bad_field";
                return false;
            }
        }
        errno = 0;
        char* endp = nullptr;
        long long val = std::strtoll(s.c_str(), &endp, 10);
        if (errno != 0 || !endp || *endp != 0 || val <= 0) {
            if (reason) *reason = "bad_field";
            return false;
        }
        *has = true;
        *out = static_cast<int64_t>(val);
        return true;
    }
    if (v->type == json::Value::Type::Number) {
        const double d = v->number;
        if (!std::isfinite(d) || d != std::floor(d) || d < 0 || d >= 9007199254740992.0) {
            if (reason) *reason = "bad_field";
            return false;
        }
        *has = true;
        *out = static_cast<int64_t>(d);
        return true;
    }
    if (reason) *reason = "bad_field";
    return false;
}

bool get_str(const json::Value& o, const char* k, bool* has, std::string* out, size_t cap, bool required,
             std::string* reason) {
    const json::Value* v = o.find(k);
    if (!v || v->type == json::Value::Type::Null) {
        if (required) {
            if (reason) *reason = "bad_field";
            return false;
        }
        return true;
    }
    if (v->type != json::Value::Type::String || v->str.size() > cap) {
        if (reason) *reason = "bad_field";
        return false;
    }
    if (has) *has = true;
    if (out) *out = v->str;
    return true;
}

bool is_hex64(const std::string& s) {
    if (s.size() != 64) return false;
    for (char c : s) {
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
    }
    return true;
}

bool is_ascii(const std::string& s) {
    for (unsigned char c : s) {
        if (c >= 0x80 || c < 0x20) return false;
    }
    return true;
}

bool valid_taken_local(const std::string& s) {
    // "YYYY-MM-DD HH:MM:SS", years 1970..2200
    if (s.size() != 19) return false;
    if (s[4] != '-' || s[7] != '-' || s[10] != ' ' || s[13] != ':' || s[16] != ':') return false;
    for (size_t i = 0; i < s.size(); ++i) {
        if (i == 4 || i == 7 || i == 10 || i == 13 || i == 16) continue;
        if (s[i] < '0' || s[i] > '9') return false;
    }
    int y = std::atoi(s.substr(0, 4).c_str());
    int mo = std::atoi(s.substr(5, 2).c_str());
    int d = std::atoi(s.substr(8, 2).c_str());
    int h = std::atoi(s.substr(11, 2).c_str());
    int mi = std::atoi(s.substr(14, 2).c_str());
    int sec = std::atoi(s.substr(17, 2).c_str());
    if (y < 1970 || y > 2200) return false;
    if (mo < 1 || mo > 12 || d < 1 || d > 31 || h > 23 || mi > 59 || sec > 60) return false;
    return true;
}

const char* kMtimeSources[] = {"fs", "exif", "filename", "sidecar", "registry"};
const char* kTakenSources[] = {"exif", "mp4", "filename", "sidecar", "registry", "cloud-row", "unknown",
                               "gallery"};
const char* kFormats[] = {"jpeg", "heic", "png",  "webp", "gif",  "bmp",   "avif", "dng",
                          "mp4",  "quicktime", "3gp", "mkv", "webm", "avi", "mpeg"};

bool in_list(const char* const* list, size_t n, const std::string& v) {
    for (size_t i = 0; i < n; ++i)
        if (v == list[i]) return true;
    return false;
}

bool is_iso_z(const std::string& s) {
    return s.size() == 20 && s[4] == '-' && s[7] == '-' && s[10] == 'T' && s[13] == ':' && s[16] == ':' &&
           s[19] == 'Z';
}

bool parse_media(const json::Value& o, Media* m, std::string* reason) {
    if (o.type != json::Value::Type::Object) {
        if (reason) *reason = "bad_field";
        return false;
    }
    if (!get_int_range(o, "width", 1, 1000000, &m->has_width, &m->width, false, reason)) return false;
    if (!get_int_range(o, "height", 1, 1000000, &m->has_height, &m->height, false, reason)) return false;
    if (!get_int_range(o, "durationMs", 0, 9007199254740991LL, &m->has_duration, &m->duration_ms, false, reason))
        return false;
    int64_t rot = 0;
    bool has_rot = false;
    if (!get_int_range(o, "rot", 0, 270, &has_rot, &rot, false, reason)) return false;
    if (has_rot) {
        if (rot != 0 && rot != 90 && rot != 180 && rot != 270) {
            if (reason) *reason = "bad_field";
            return false;
        }
        m->has_rot = true;
        m->rot = static_cast<int>(rot);
    }
    int64_t ori = 0;
    bool has_ori = false;
    if (!get_int_range(o, "orientation", 1, 8, &has_ori, &ori, false, reason)) return false;
    if (has_ori) {
        m->has_orientation = true;
        m->orientation = static_cast<int>(ori);
    }
    std::string fmt;
    if (!get_str(o, "format", &m->has_format, &fmt, 16, false, reason)) return false;
    if (m->has_format) {
        if (!in_list(kFormats, sizeof(kFormats) / sizeof(kFormats[0]), fmt)) {
            if (reason) *reason = "bad_field";
            return false;
        }
        m->format = fmt;
    }
    if (!get_bool(o, "video", &m->video, false, reason)) return false;
    if (o.find("video")) m->has_video = true;
    return true;
}

bool is_gps_number_key(const std::string& k) {
    static const char* const keys[] = {"lat",      "lon",          "alt",         "speed",
                                       "track",    "imgDirection", "dop",         "measureMode",
                                       "hPositioningError", "destLat", "destLon",    "destBearing",
                                       "destDistance"};
    for (const char* n : keys)
        if (k == n) return true;
    return false;
}

bool is_gps_string_key(const std::string& k) {
    static const char* const keys[] = {"timestamp",       "datestamp",       "processingMethod",
                                       "version",         "mapDatum",        "satellites",
                                       "status",          "latRef",          "lonRef",
                                       "altRef",          "speedRef",        "trackRef",
                                       "imgDirectionRef", "destLatRef",      "destLonRef",
                                       "destBearingRef",  "destDistanceRef", "areaInformation"};
    for (const char* n : keys)
        if (k == n) return true;
    return false;
}

// Numeric text from the schema: plain decimal or the rational text form
// ("num/den") produced by the C++ EXIF probe.
bool parse_number_text(const std::string& text, double* out) {
    if (text.empty() || out == nullptr) return false;
    const size_t slash = text.find('/');
    char* end = nullptr;
    errno = 0;
    if (slash != std::string::npos) {
        if (text.find('/', slash + 1) != std::string::npos) return false;
        const std::string a = text.substr(0, slash);
        const std::string b = text.substr(slash + 1);
        if (a.empty() || b.empty()) return false;
        const double num = std::strtod(a.c_str(), &end);
        if (end == a.c_str() || *end != '\0' || !std::isfinite(num)) return false;
        const double den = std::strtod(b.c_str(), &end);
        if (end == b.c_str() || *end != '\0' || !std::isfinite(den) || den == 0.0) return false;
        const double v = num / den;
        if (!std::isfinite(v)) return false;
        *out = v;
        return true;
    }
    const double v = std::strtod(text.c_str(), &end);
    if (end == text.c_str() || *end != '\0' || !std::isfinite(v)) return false;
    *out = v;
    return true;
}

bool gps_equal(const GpsData& a, const GpsData& b) {
    if (a.has_lat != b.has_lat || a.has_lon != b.has_lon) return false;
    if (a.has_lat && a.lat != b.lat) return false;
    if (a.has_lon && a.lon != b.lon) return false;
    if (a.extra.size() != b.extra.size()) return false;
    for (const auto& kv : a.extra) {
        auto it = b.extra.find(kv.first);
        if (it == b.extra.end()) return false;
        if (is_gps_number_key(kv.first)) {
            double da = 0, db = 0;
            if (!parse_number_text(kv.second, &da) || !parse_number_text(it->second, &db) || da != db)
                return false;
        } else if (kv.second != it->second) {
            return false;
        }
    }
    return true;
}

bool parse_gps_object(const json::Value& o, GpsData* g, std::string* reason) {
    auto bad = [&]() {
        if (reason) *reason = "bad_field";
        return false;
    };
    if (o.type != json::Value::Type::Object) return bad();
    for (const auto& kv : o.object) {
        if (kv.first == "lat" || kv.first == "lon") {
            if (kv.second.type != json::Value::Type::Number || !std::isfinite(kv.second.number))
                return bad();
            const double limit = kv.first == "lat" ? 90.0 : 180.0;
            if (kv.second.number < -limit || kv.second.number > limit) return bad();
            if (kv.first == "lat") {
                g->has_lat = true;
                g->lat = kv.second.number;
            } else {
                g->has_lon = true;
                g->lon = kv.second.number;
            }
        } else if (is_gps_number_key(kv.first)) {
            if (kv.second.type == json::Value::Type::Null) continue;
            std::string val;
            if (kv.second.type == json::Value::Type::Number) {
                if (!std::isfinite(kv.second.number)) return bad();
                char buf[64];
                std::snprintf(buf, sizeof(buf), "%.10g", kv.second.number);
                val = buf;
            } else if (kv.second.type == json::Value::Type::String) {
                double d = 0;
                if (kv.second.str.size() > 512 || !parse_number_text(kv.second.str, &d)) return bad();
                val = kv.second.str;
            } else {
                return bad();
            }
            g->extra[kv.first] = val;
        } else if (is_gps_string_key(kv.first)) {
            if (kv.second.type == json::Value::Type::Null) continue;
            if (kv.second.type != json::Value::Type::String || kv.second.str.size() > 512) return bad();
            g->extra[kv.first] = kv.second.str;
        } else {
            // Outside the §4.4 GPS whitelist: reject so bad input never becomes restorable.
            return bad();
        }
    }
    return true;
}

bool parse_embedded(const json::Value& o, Embedded* e, std::string* reason) {
    if (o.type != json::Value::Type::Object) {
        if (reason) *reason = "bad_field";
        return false;
    }
    bool nested_gps_seen = false;
    if (const json::Value* ex = o.find("exif")) {
        if (ex->type != json::Value::Type::Object) {
            if (reason) *reason = "bad_field";
            return false;
        }
        e->has_exif = true;
        for (const auto& kv : ex->object) {
            if (kv.first == "gps") {
                if (!parse_gps_object(kv.second, &e->gps, reason)) return false;
                nested_gps_seen = true;
                continue;
            }
            if (kv.second.type == json::Value::Type::Null) continue;
            size_t cap = (kv.first == "userComment" || kv.first == "imageDescription") ? 1024 : 512;
            std::string val;
            if (kv.second.type == json::Value::Type::String) {
                if (kv.second.str.size() > cap) {
                    if (reason) *reason = "bad_field";
                    return false;
                }
                val = kv.second.str;
            } else if (kv.second.type == json::Value::Type::Number) {
                char buf[64];
                std::snprintf(buf, sizeof(buf), "%.10g", kv.second.number);
                val = buf;
            } else {
                if (reason) *reason = "bad_field";
                return false;
            }
            e->exif.values[kv.first] = val;
        }
    }
    // §4.4: GPS lives INSIDE embedded.exif ("embedded.exif.gps"), matching
    // Java MetaV2 and the shared vectors. A legacy top-level "embedded.gps"
    // is read only when the nested object is absent; when both are present
    // they must be semantically equal or the sidecar is rejected as ambiguous.
    if (const json::Value* gp = o.find("gps")) {
        GpsData legacy;
        if (!parse_gps_object(*gp, &legacy, reason)) return false;
        if (nested_gps_seen) {
            if (!gps_equal(e->gps, legacy)) {
                if (reason) *reason = "bad_field";
                return false;
            }
        } else {
            e->gps = legacy;
        }
    }
    if (!get_bool(o, "xmpPresent", &e->xmp_present, false, reason)) return false;
    std::string tmp;
    {
        bool has = false;
        if (!get_str(o, "xmpSha256", &has, &tmp, 64, false, reason)) return false;
        if (has) {
            if (!is_hex64(tmp)) {
                if (reason) *reason = "bad_field";
                return false;
            }
            e->has_xmp_sha = true;
            e->xmp_sha256 = tmp;
        }
    }
    if (!get_bool(o, "iccPresent", &e->icc_present, false, reason)) return false;
    {
        bool has = false;
        if (!get_str(o, "iccSha256", &has, &tmp, 64, false, reason)) return false;
        if (has) {
            if (!is_hex64(tmp)) {
                if (reason) *reason = "bad_field";
                return false;
            }
            e->has_icc_sha = true;
            e->icc_sha256 = tmp;
        }
    }
    if (!get_str(o, "iccProfile", &e->has_icc_profile, &e->icc_profile, 64, false, reason)) return false;
    if (const json::Value* mp = o.find("mp4")) {
        if (mp->type != json::Value::Type::Object) {
            if (reason) *reason = "bad_field";
            return false;
        }
        e->has_mp4 = true;
        for (const auto& kv : mp->object) {
            if (kv.second.type == json::Value::Type::String) {
                size_t cap = 512;
                if (kv.second.str.size() > cap) {
                    if (reason) *reason = "bad_field";
                    return false;
                }
                if ((kv.first == "creationTime" || kv.first == "modificationTime") &&
                    !is_iso_z(kv.second.str)) {
                    if (reason) *reason = "bad_field";
                    return false;
                }
                e->mp4[kv.first] = kv.second.str;
            } else if (kv.second.type == json::Value::Type::Number) {
                char buf[64];
                std::snprintf(buf, sizeof(buf), "%.10g", kv.second.number);
                e->mp4[kv.first] = buf;
            } else if (kv.second.type != json::Value::Type::Null) {
                if (reason) *reason = "bad_field";
                return false;
            }
        }
    }
    return true;
}

bool parse_gallery(const json::Value& o, Gallery* g, std::string* reason) {
    if (o.type != json::Value::Type::Object) {
        if (reason) *reason = "bad_field";
        return false;
    }
    if (!get_int_range(o, "mediaId", 0, 9007199254740991LL, &g->has_media_id, &g->media_id, false, reason))
        return false;
    if (!get_str(o, "serverId", &g->has_server_id, &g->server_id, 128, false, reason)) return false;
    if (!get_int_range(o, "albumId", 0, 9007199254740991LL, &g->has_album_id, &g->album_id, false, reason))
        return false;
    if (!get_str(o, "albumName", &g->has_album_name, &g->album_name, 256, false, reason)) return false;
    if (!get_str(o, "description", &g->has_description, &g->description, 2048, false, reason)) return false;
    if (!get_bool(o, "isFavorite", &g->is_favorite, false, reason)) return false;
    if (o.find("isFavorite")) g->has_is_favorite = true;
    if (!get_ms(o, "dateTakenMs", &g->has_date_taken_ms, &g->date_taken_ms, reason)) return false;
    if (!get_ms(o, "mixedDateTimeMs", &g->has_mixed_date_time_ms, &g->mixed_date_time_ms, reason)) return false;
    if (!get_int_range(o, "width", 0, 1000000, &g->has_width, &g->width, false, reason)) return false;
    if (!get_int_range(o, "height", 0, 1000000, &g->has_height, &g->height, false, reason)) return false;
    if (!get_int_range(o, "localFlag", -9007199254740991LL, 9007199254740991LL, &g->has_local_flag,
                       &g->local_flag, false, reason))
        return false;
    return true;
}

}  // namespace

bool mtime_restored_flag() { return g_mtime_restored; }
void set_mtime_restored_flag(bool v) { g_mtime_restored = v; }

bool in_ms_range(int64_t ms) { return ms >= kMinMs && ms < kMaxMs; }

bool plausible_ms(int64_t ms, int64_t now) {
    if (!in_ms_range(ms)) return false;
    if (now > 0 && ms > now + 86400000LL) return false;
    return true;
}

int64_t now_ms() {
    // std::chrono::system_clock (not timespec_get: the Android NDK clang does
    // not declare timespec_get in C++20 mode even though host g++ does).
    using namespace std::chrono;
    return static_cast<int64_t>(
        duration_cast<milliseconds>(system_clock::now().time_since_epoch()).count());
}

std::string format_iso_utc(int64_t ms) {
    const time_t secs = static_cast<time_t>(ms / 1000);
    struct tm tmv;
#ifdef _WIN32
    gmtime_s(&tmv, &secs);
#else
    gmtime_r(&secs, &tmv);
#endif
    char buf[32];
    std::snprintf(buf, sizeof(buf), "%04d-%02d-%02dT%02d:%02d:%02dZ", tmv.tm_year + 1900, tmv.tm_mon + 1,
                  tmv.tm_mday, tmv.tm_hour, tmv.tm_min, tmv.tm_sec);
    return buf;
}

std::string format_local_wall(int64_t ms, int tz_offset_minutes) {
    const time_t secs = static_cast<time_t>(ms / 1000) + static_cast<time_t>(tz_offset_minutes) * 60;
    struct tm tmv;
#ifdef _WIN32
    gmtime_s(&tmv, &secs);
#else
    gmtime_r(&secs, &tmv);
#endif
    char buf[32];
    std::snprintf(buf, sizeof(buf), "%04d-%02d-%02d %02d:%02d:%02d", tmv.tm_year + 1900, tmv.tm_mon + 1,
                  tmv.tm_mday, tmv.tm_hour, tmv.tm_min, tmv.tm_sec);
    return buf;
}

bool parse_offset_minutes(const std::string& text, int* minutes) {
    // Strict EXIF OffsetTime* syntax: exactly "+HH:MM" / "-HH:MM". Hours
    // 00..14, minutes 00..59, HH=14 requires MM=00, total [-840, 840].
    // "Z", "+0800", spaces and 15:00 are invalid (§4.7.2 fail-closed).
    if (text.size() != 6) return false;
    if (text[0] != '+' && text[0] != '-') return false;
    if (text[3] != ':') return false;
    for (size_t i = 1; i < 6; ++i) {
        if (i == 3) continue;
        if (text[i] < '0' || text[i] > '9') return false;
    }
    const int hh = (text[1] - '0') * 10 + (text[2] - '0');
    const int mm = (text[4] - '0') * 10 + (text[5] - '0');
    if (hh > 14 || mm > 59) return false;
    if (hh == 14 && mm != 0) return false;
    int v = hh * 60 + mm;
    if (text[0] == '-') v = -v;
    if (minutes) *minutes = v;
    return true;
}

namespace {
std::mutex g_tz_override_mu;
std::function<int(int64_t, bool*)> g_tz_override;

int64_t floor_div_1000(int64_t ms) { return ms >= 0 ? ms / 1000 : -((-ms + 999) / 1000); }

bool utc_seconds_from_fields(int y, int mo, int d, int h, int mi, int s, int64_t* out) {
    struct tm tmv;
    std::memset(&tmv, 0, sizeof(tmv));
    tmv.tm_year = y - 1900;
    tmv.tm_mon = mo - 1;
    tmv.tm_mday = d;
    tmv.tm_hour = h;
    tmv.tm_min = mi;
    tmv.tm_sec = s;
#ifdef _WIN32
    const time_t t = _mkgmtime(&tmv);
#else
    const time_t t = timegm(&tmv);
#endif
    if (t == static_cast<time_t>(-1)) return false;
    *out = static_cast<int64_t>(t);
    return true;
}

bool system_offset_at(int64_t utc_ms, int* minutes) {
    const int64_t secs = floor_div_1000(utc_ms);
    const time_t tt = static_cast<time_t>(secs);
    struct tm local;
    std::memset(&local, 0, sizeof(local));
#ifdef _WIN32
    if (localtime_s(&local, &tt) != 0) return false;
#else
    if (localtime_r(&tt, &local) == nullptr) return false;
#endif
    int64_t wall_sec = 0;
    if (!utc_seconds_from_fields(local.tm_year + 1900, local.tm_mon + 1, local.tm_mday, local.tm_hour,
                                 local.tm_min, local.tm_sec, &wall_sec)) {
        return false;
    }
    const int64_t off = (wall_sec - secs) / 60;
    if (off < -840 || off > 840) return false;
    if (minutes) *minutes = static_cast<int>(off);
    return true;
}
}  // namespace

bool device_offset_at(int64_t utc_ms, int* minutes) {
    {
        std::lock_guard<std::mutex> lock(g_tz_override_mu);
        if (g_tz_override) {
            bool ok = false;
            const int v = g_tz_override(utc_ms, &ok);
            if (!ok || v < -840 || v > 840) return false;
            if (minutes) *minutes = v;
            return true;
        }
    }
    return system_offset_at(utc_ms, minutes);
}

void set_device_offset_override(std::function<int(int64_t, bool*)> fn) {
    std::lock_guard<std::mutex> lock(g_tz_override_mu);
    g_tz_override = std::move(fn);
}

bool render_local_wall(int64_t ms, std::string* out) {
    int off = 0;
    if (!device_offset_at(ms, &off)) return false;
    if (out) *out = format_local_wall(ms, off);
    return true;
}

bool parse_wall_clock(const std::string& raw, std::string* out_dash) {
    // EXIF "YYYY:MM:DD HH:MM:SS" or "YYYY-MM-DD HH:MM:SS"; trim trailing
    // NUL/space (EXIF pads with NUL); strict calendar validation.
    size_t n = raw.size();
    while (n > 0 && (raw[n - 1] == '\0' || raw[n - 1] == ' ')) --n;
    if (n != 19) return false;
    const std::string s = raw.substr(0, n);
    const bool colon_date = s[4] == ':' && s[7] == ':';
    const bool dash_date = s[4] == '-' && s[7] == '-';
    if (!colon_date && !dash_date) return false;
    if (s[10] != ' ' || s[13] != ':' || s[16] != ':') return false;
    for (size_t i = 0; i < 19; ++i) {
        if (i == 4 || i == 7 || i == 10 || i == 13 || i == 16) continue;
        if (s[i] < '0' || s[i] > '9') return false;
    }
    const int y = std::atoi(s.substr(0, 4).c_str());
    const int mo = std::atoi(s.substr(5, 2).c_str());
    const int d = std::atoi(s.substr(8, 2).c_str());
    const int h = std::atoi(s.substr(11, 2).c_str());
    const int mi = std::atoi(s.substr(14, 2).c_str());
    const int sec = std::atoi(s.substr(17, 2).c_str());
    if (y < 1970 || y > 2200) return false;
    if (mo < 1 || mo > 12 || h > 23 || mi > 59 || sec > 59) return false;
    static const int kDays[] = {31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
    const bool leap = (y % 4 == 0 && y % 100 != 0) || (y % 400 == 0);
    const int max_day = (mo == 2 && leap) ? 29 : kDays[mo - 1];
    if (d < 1 || d > max_day) return false;
    std::string dash = s;
    dash[4] = '-';
    dash[7] = '-';
    if (out_dash) *out_dash = dash;
    return true;
}

bool wall_to_epoch(const std::string& wall_dash, int64_t* taken_ms, int* tz_minutes) {
    std::string norm;
    if (!parse_wall_clock(wall_dash, &norm)) return false;
    int64_t wall_utc_sec = 0;
    if (!utc_seconds_from_fields(std::atoi(norm.substr(0, 4).c_str()), std::atoi(norm.substr(5, 2).c_str()),
                                 std::atoi(norm.substr(8, 2).c_str()), std::atoi(norm.substr(11, 2).c_str()),
                                 std::atoi(norm.substr(14, 2).c_str()), std::atoi(norm.substr(17, 2).c_str()),
                                 &wall_utc_sec)) {
        return false;
    }
    const int64_t wm = wall_utc_sec * 1000LL;
    int offsets[128];
    int count = 0;
    auto add_offset = [&](int o) {
        for (int i = 0; i < count; ++i) {
            if (offsets[i] == o) return;
        }
        if (count < 128) offsets[count++] = o;
    };
    for (int k = -48; k <= 48; ++k) {
        int o = 0;
        if (device_offset_at(wm + static_cast<int64_t>(k) * 3600000LL, &o)) add_offset(o);
    }
    {
        int o = 0;
        if (device_offset_at(wm, &o)) add_offset(o);
    }
    int valid = 0;
    int64_t best_t = 0;
    int best_o = 0;
    for (int i = 0; i < count; ++i) {
        const int64_t t = wm - static_cast<int64_t>(offsets[i]) * 60000LL;
        int off_at_t = 0;
        if (!device_offset_at(t, &off_at_t)) continue;
        if (off_at_t != offsets[i]) continue;
        if (format_local_wall(t, offsets[i]) != norm) continue;
        ++valid;
        if (valid == 1 || t < best_t) {
            best_t = t;
            best_o = offsets[i];
        }
        if (valid > 2) break;
    }
    if (valid < 1 || valid > 2) return false;
    if (taken_ms) *taken_ms = best_t;
    if (tz_minutes) *tz_minutes = best_o;
    return true;
}

bool parse_iso_utc_seconds(const std::string& text, int64_t* ms) {
    // "YYYY-MM-DDTHH:MM:SSZ"
    if (text.size() != 20 || text[4] != '-' || text[7] != '-' || text[10] != 'T' || text[13] != ':' ||
        text[16] != ':' || text[19] != 'Z') {
        return false;
    }
    int y = std::atoi(text.substr(0, 4).c_str());
    int mo = std::atoi(text.substr(5, 2).c_str());
    int d = std::atoi(text.substr(8, 2).c_str());
    int h = std::atoi(text.substr(11, 2).c_str());
    int mi = std::atoi(text.substr(14, 2).c_str());
    int s = std::atoi(text.substr(17, 2).c_str());
    if (mo < 1 || mo > 12 || d < 1 || d > 31 || h > 23 || mi > 59 || s > 60) return false;
    struct tm tmv;
    std::memset(&tmv, 0, sizeof(tmv));
    tmv.tm_year = y - 1900;
    tmv.tm_mon = mo - 1;
    tmv.tm_mday = d;
    tmv.tm_hour = h;
    tmv.tm_min = mi;
    tmv.tm_sec = s;
#ifdef _WIN32
    const time_t t = _mkgmtime(&tmv);
#else
    const time_t t = timegm(&tmv);
#endif
    if (t == static_cast<time_t>(-1)) return false;
    *ms = static_cast<int64_t>(t) * 1000LL;
    return true;
}

// ---- encode -----------------------------------------------------------
void write_embedded_value(Jw& w, const Embedded& e) {
    w.begin_object();
    if (e.has_exif || !e.exif.values.empty() || !e.gps.empty()) {
        w.key("exif");
        w.begin_object();
        for (const auto& kv : e.exif.values) {
            if (kv.first == "gps") continue;  // GPS is always the nested object below.
            if (kv.first == "xResolution" || kv.first == "yResolution") {
                double d = 0;
                // §4.4 RATIONAL; Java MetaV2 requires a JSON number here.
                if (parse_number_text(kv.second, &d)) {
                    w.dbl(kv.first.c_str(), d);
                    continue;
                }
            }
            w.str(kv.first.c_str(), kv.second);
        }
        if (!e.gps.empty()) {
            // §4.4 / Java / shared vectors: GPS is nested inside exif.
            // The legacy top-level embedded.gps is never written.
            w.key("gps");
            w.begin_object();
            if (e.gps.has_lat) w.dbl("lat", e.gps.lat);
            if (e.gps.has_lon) w.dbl("lon", e.gps.lon);
            for (const auto& kv : e.gps.extra) {
                if (is_gps_number_key(kv.first)) {
                    double d = 0;
                    if (parse_number_text(kv.second, &d)) w.dbl(kv.first.c_str(), d);
                } else if (is_gps_string_key(kv.first)) {
                    w.str(kv.first.c_str(), kv.second);
                }
            }
            w.end_object();
        }
        w.end_object();
    }
    if (e.xmp_present) w.boolean("xmpPresent", true);
    if (e.has_xmp_sha) w.str("xmpSha256", e.xmp_sha256);
    if (e.icc_present) w.boolean("iccPresent", true);
    if (e.has_icc_sha) w.str("iccSha256", e.icc_sha256);
    if (e.has_icc_profile) w.str("iccProfile", e.icc_profile);
    if (e.has_mp4) {
        w.key("mp4");
        w.begin_object();
        for (const auto& kv : e.mp4) w.str(kv.first.c_str(), kv.second);
        w.end_object();
    }
    w.end_object();
}

bool encode(const MetaV2& m, std::string* out, std::string* reason) {
    auto bad = [&](const char* r) {
        if (reason) *reason = r;
        return false;
    };
    if (m.schema != 2) return bad("bad_schema");
    if (m.length < 0) return bad("bad_field");
    if (!is_hex64(m.sha256)) return bad("bad_field");
    if (m.kind != "image" && m.kind != "video") return bad("bad_field");
    // §4.2: mtimeMs is optional. When present it must be plausible and have a
    // recognized source; absent mtime is emitted/parsed without inventing now.
    if (m.has_mtime_ms) {
        if (!plausible_ms(m.mtime_ms, 0)) return bad("bad_field");
        if (!in_list(kMtimeSources, sizeof(kMtimeSources) / sizeof(kMtimeSources[0]), m.mtime_source))
            return bad("bad_field");
    }
    if (m.has_taken_ms) {
        if (!in_ms_range(m.taken_ms)) return bad("bad_field");
        if (!in_list(kTakenSources, sizeof(kTakenSources) / sizeof(kTakenSources[0]), m.taken_source))
            return bad("bad_field");
    }
    if (m.has_taken_local && !valid_taken_local(m.taken_local)) return bad("bad_field");
    if (m.has_tz && (m.tz_offset_minutes < -840 || m.tz_offset_minutes > 840)) return bad("bad_field");
    if (m.has_written_at_ms && m.written_at_ms <= 0) return bad("bad_field");
    if (m.generator.backend != "java" && m.generator.backend != "native") return bad("bad_field");
    if (m.generator.version.empty() || m.generator.version.size() > 64 || !is_ascii(m.generator.version))
        return bad("bad_field");

    std::string o;
    o.reserve(1024);
    Jw w(&o);
    w.begin_object();
    w.str("schema", "mgs-meta/2");
    w.num("length", m.length);
    w.str("sha256", m.sha256);
    w.str("kind", m.kind);
    if (m.has_mtime_ms) {
        w.ms_string("mtimeMs", m.mtime_ms);
        w.str("mtimeSource", m.mtime_source);
    }
    if (m.has_taken_ms) {
        w.ms_string("takenMs", m.taken_ms);
        w.str("takenSource", m.taken_source);
    }
    if (m.has_taken_local) w.str("takenLocal", m.taken_local);
    if (m.has_tz) w.num("tzOffsetMinutes", m.tz_offset_minutes);
    if (!m.media.empty()) {
        w.key("media");
        w.begin_object();
        if (m.media.has_width) w.num("width", m.media.width);
        if (m.media.has_height) w.num("height", m.media.height);
        if (m.media.has_duration) w.num("durationMs", m.media.duration_ms);
        if (m.media.has_rot) w.num("rot", m.media.rot);
        if (m.media.has_orientation) w.num("orientation", m.media.orientation);
        if (m.media.has_format) w.str("format", m.media.format);
        // §4.3: media.video is always derived from kind (image=false, video=true),
        // never from the raw media.video flag (which could coincidentally match).
        if (m.media.has_video) w.boolean("video", m.kind == "video");
        w.end_object();
    }
    if (!m.embedded.empty()) {
        std::string embedded_json;
        {
            Jw ew(&embedded_json);
            write_embedded_value(ew, m.embedded);
        }
        // t16 F5: direct serialized embedded object length (value only), not a
        // sentinel search through a re-encoded tiny sidecar. >16KiB is bad_field.
        if (embedded_json.size() > kEmbeddedMaxBytes) return bad("bad_field");
        w.key("embedded");
        w.raw_value(embedded_json);
    }
    if (!m.gallery.empty()) {
        w.key("gallery");
        w.begin_object();
        if (m.gallery.has_media_id) w.num("mediaId", m.gallery.media_id);
        if (m.gallery.has_server_id) w.str("serverId", m.gallery.server_id);
        if (m.gallery.has_album_id) w.num("albumId", m.gallery.album_id);
        if (m.gallery.has_album_name) w.str("albumName", m.gallery.album_name);
        if (m.gallery.has_description) w.str("description", m.gallery.description);
        if (m.gallery.has_is_favorite) w.boolean("isFavorite", m.gallery.is_favorite);
        if (m.gallery.has_date_taken_ms) w.ms_string("dateTakenMs", m.gallery.date_taken_ms);
        if (m.gallery.has_mixed_date_time_ms) w.ms_string("mixedDateTimeMs", m.gallery.mixed_date_time_ms);
        if (m.gallery.has_width) w.num("width", m.gallery.width);
        if (m.gallery.has_height) w.num("height", m.gallery.height);
        if (m.gallery.has_local_flag) w.num("localFlag", m.gallery.local_flag);
        w.end_object();
    }
    w.key("generator");
    w.begin_object();
    w.str("backend", m.generator.backend);
    w.str("version", m.generator.version);
    w.end_object();
    w.ms_string("writtenAtMs", m.has_written_at_ms ? m.written_at_ms : now_ms());
    if (m.has_previous_schema) w.str("previousSchema", m.previous_schema);
    w.end_object();
    o.push_back('\n');
    if (o.size() > kMaxMetaBytes) return bad("invalid_too_large");
    *out = std::move(o);
    return true;
}

// ---- parse ------------------------------------------------------------
bool parse_value(const json::Value& root, MetaV2* out, std::string* reason) {
    auto bad = [&](const char* r) {
        if (reason) *reason = r;
        return false;
    };
    if (root.type != json::Value::Type::Object) return bad("bad_json");
    const json::Value* sv = root.find("schema");
    if (!sv) return bad("bad_schema");
    if (sv->type != json::Value::Type::String) return bad("bad_schema");
    if (sv->str != "mgs-meta/2" && sv->str != "mgs-meta/1") return bad("bad_schema");
    const bool v2 = sv->str == "mgs-meta/2";

    MetaV2 m;
    m.schema = v2 ? 2 : 1;
    bool has_len = false;
    if (!get_int_range(root, "length", 0, 9007199254740991LL, &has_len, &m.length, v2, reason)) return false;
    if (!has_len) m.length = -1;
    if (!get_str(root, "sha256", &m.has_sha, &m.sha256, 64, false, reason)) return false;
    if (m.has_sha && !is_hex64(m.sha256)) return bad("bad_field");
    if (v2) {
        if (!m.has_sha) return bad("bad_field");
        if (!get_str(root, "kind", &m.has_kind, &m.kind, 8, true, reason)) return false;
        if (m.kind != "image" && m.kind != "video") return bad("bad_field");
    }
    if (!get_ms(root, "mtimeMs", &m.has_mtime_ms, &m.mtime_ms, reason)) return false;
    if (v2 && m.has_mtime_ms && !in_ms_range(m.mtime_ms)) return bad("bad_field");
    if (!get_str(root, "mtimeSource", &m.has_mtime_source, &m.mtime_source, 16, false, reason)) return false;
    if (m.has_mtime_source &&
        !in_list(kMtimeSources, sizeof(kMtimeSources) / sizeof(kMtimeSources[0]), m.mtime_source))
        return bad("bad_field");
    if (!get_ms(root, "takenMs", &m.has_taken_ms, &m.taken_ms, reason)) return false;
    if (v2 && m.has_taken_ms && !in_ms_range(m.taken_ms)) return bad("bad_field");
    if (!get_str(root, "takenSource", &m.has_taken_source, &m.taken_source, 16, false, reason)) return false;
    if (m.has_taken_source &&
        !in_list(kTakenSources, sizeof(kTakenSources) / sizeof(kTakenSources[0]), m.taken_source))
        return bad("bad_field");
    if (!get_str(root, "takenLocal", &m.has_taken_local, &m.taken_local, 19, false, reason)) return false;
    if (m.has_taken_local && !valid_taken_local(m.taken_local)) return bad("bad_field");
    int64_t tz = 0;
    bool has_tz = false;
    if (!get_int_range(root, "tzOffsetMinutes", -840, 840, &has_tz, &tz, false, reason)) return false;
    if (has_tz) {
        m.has_tz = true;
        m.tz_offset_minutes = static_cast<int>(tz);
    }
    if (const json::Value* med = root.find("media")) {
        if (!parse_media(*med, &m.media, reason)) return false;
    }
    if (const json::Value* emb = root.find("embedded")) {
        if (!parse_embedded(*emb, &m.embedded, reason)) return false;
        // t16 F5: compute the embedded object's own serialized length directly.
        // The old sentinel search (,\"gallery\":) never matched because C++
        // MetaV2 leaves gallery absent, so >16KiB embedded escaped validation.
        std::string embedded_json;
        {
            Jw ew(&embedded_json);
            write_embedded_value(ew, m.embedded);
        }
        if (embedded_json.size() > kEmbeddedMaxBytes) return bad("bad_field");
    }
    if (const json::Value* gal = root.find("gallery")) {
        if (!parse_gallery(*gal, &m.gallery, reason)) return false;
    }
    if (const json::Value* gen = root.find("generator")) {
        if (gen->type != json::Value::Type::Object) return bad("bad_field");
        std::string backend, version;
        if (!get_str(*gen, "backend", nullptr, &backend, 16, true, reason)) return false;
        if (!get_str(*gen, "version", nullptr, &version, 64, true, reason)) return false;
        if (backend != "java" && backend != "native") return bad("bad_field");
        if (version.empty() || !is_ascii(version)) return bad("bad_field");
        m.generator.backend = backend;
        m.generator.version = version;
    } else if (v2) {
        return bad("bad_field");
    }
    if (!get_ms(root, "writtenAtMs", &m.has_written_at_ms, &m.written_at_ms, reason)) return false;
    if (v2 && !m.has_written_at_ms) return bad("bad_field");
    if (!get_str(root, "previousSchema", &m.has_previous_schema, &m.previous_schema, 16, false, reason))
        return false;
    if (m.has_previous_schema && m.previous_schema != "mgs-meta/1") return bad("bad_field");
    // v1: video flag
    if (!v2) {
        bool video = false;
        if (!get_bool(root, "video", &video, false, reason)) return false;
        m.has_video = root.find("video") != nullptr;
        m.video = video;
        if (m.kind.empty()) m.kind = video ? "video" : "image";
        if (m.has_video) {
            m.media.has_video = true;
            m.media.video = video;
        }
    }
    *out = std::move(m);
    return true;
}

bool parse(const std::string& body, MetaV2* out, std::string* reason) {
    auto bad = [&](const char* r) {
        if (reason) *reason = r;
        return false;
    };
    if (body.empty() || body.size() > kMaxMetaBytes) return bad("invalid_size");
    json::Value root;
    char err[128];
    if (!json::parse(body.c_str(), body.size(), &root, err, sizeof(err))) return bad("bad_json");
    if (root.type == json::Value::Type::Object) {
        const json::Value* sv = root.find("schema");
        if (sv && sv->type == json::Value::Type::String && sv->str == "mgs-meta/1" && body.size() > kMaxV1Bytes) {
            return bad("invalid_size");
        }
    }
    return parse_value(root, out, reason);
}

// ---- path / kind helpers ---------------------------------------------
std::string ext_lower(const std::string& rel) {
    const size_t slash = rel.find_last_of('/');
    const std::string base = slash == std::string::npos ? rel : rel.substr(slash + 1);
    const size_t dot = base.find_last_of('.');
    if (dot == std::string::npos) return std::string();
    std::string e = base.substr(dot + 1);
    for (char& c : e)
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    return e;
}

bool kind_for_rel(const std::string& rel, std::string* kind, std::string* format) {
    const std::string e = ext_lower(rel);
    std::string f;
    if (e == "jpg" || e == "jpeg") f = "jpeg";
    else if (e == "heic" || e == "heif") f = "heic";
    else if (e == "png") f = "png";
    else if (e == "webp") f = "webp";
    else if (e == "gif") f = "gif";
    else if (e == "bmp") f = "bmp";
    else if (e == "avif") f = "avif";
    else if (e == "dng") f = "dng";
    else if (e == "mp4" || e == "m4v") f = "mp4";
    else if (e == "mov") f = "quicktime";
    else if (e == "3gp" || e == "3g2") f = "3gp";
    else if (e == "mkv") f = "mkv";
    else if (e == "webm") f = "webm";
    else if (e == "avi") f = "avi";
    else if (e == "mpg" || e == "mpeg") f = "mpeg";
    else return false;
    const bool video = (f == "mp4" || f == "quicktime" || f == "3gp" || f == "mkv" || f == "webm" || f == "avi" ||
                        f == "mpeg");
    if (kind) *kind = video ? "video" : "image";
    if (format) *format = f;
    return true;
}

bool valid_rel(const std::string& rel) {
    if (rel.empty() || rel.size() > 1024) return false;
    if (rel.front() == '/' || rel.back() == '/') return false;
    if (rel.find('\\') != std::string::npos) return false;
    size_t start = 0;
    while (start <= rel.size()) {
        const size_t slash = rel.find('/', start);
        const std::string comp = rel.substr(start, slash == std::string::npos ? std::string::npos : slash - start);
        if (comp.empty() || comp == "." || comp == "..") return false;
        for (unsigned char c : comp) {
            if (c < 0x20 || c == 0x7F) return false;
        }
        if (slash == std::string::npos) break;
        start = slash + 1;
    }
    return true;
}

std::string path_hash(const std::string& rel) {
    const std::string h = dav::Sha256::hex_of(reinterpret_cast<const unsigned char*>(rel.data()), rel.size());
    return h.substr(0, 8);
}

std::string join_rel(const std::string& root, const std::string& rel) {
    std::string r = root;
    while (!r.empty() && r.back() == '/') r.pop_back();
    if (rel.empty()) return r;
    return r + "/" + rel;
}

// ---- state ------------------------------------------------------------
namespace {
std::string state_path(const std::string& data_dir) { return join_rel(data_dir, "metadata_v2_state.json"); }
std::string json_escape(const std::string& s) {
    std::string o;
    append_escaped(&o, s);
    return o;
}
}  // namespace

bool load_state(const std::string& data_dir, State* out) {
    *out = State{};
    std::string body;
    {
        const int fd = ::open(state_path(data_dir).c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
        if (fd < 0) return false;
        char buf[65536];
        int n;
        while ((n = ::read(fd, buf, sizeof(buf))) > 0) {
            if (body.size() + n > 8 * 1024 * 1024) break;
            body.append(buf, n);
        }
        ::close(fd);
    }
    json::Value root;
    char err[128];
    if (!json::parse(body.c_str(), body.size(), &root, err, sizeof(err)) || root.type != json::Value::Type::Object) return false;
    const json::Value* v = root.find("version");
    if (v && v->type == json::Value::Type::Number) out->version = static_cast<int>(v->number);
    if ((v = root.find("target")) && v->type == json::Value::Type::String) out->target = v->str;
    if ((v = root.find("cursor")) && v->type == json::Value::Type::String) out->cursor = v->str;
    if ((v = root.find("lastRunMs")) && v->type == json::Value::Type::Number)
        out->last_run_ms = static_cast<int64_t>(v->number);
    // Earlier passes could mark EXIF-bearing JPEGs done without SOF dimensions.
    const auto* revision = root.find("mediaCheck");
    const bool current = revision && revision->type == json::Value::Type::Number && revision->number == 1;
    if (!current) out->cursor.clear();
    if (current && (v = root.find("done")) && v->type == json::Value::Type::Array) {
        for (const json::Value& e : v->array) {
            if (e.type == json::Value::Type::String && e.str.size() <= 256) out->done.push_back(e.str);
        }
    }
    if ((v = root.find("failed")) && v->type == json::Value::Type::Object) {
        for (const auto& kv : v->object) {
            if (kv.second.type == json::Value::Type::String) out->failed[kv.first] = kv.second.str;
        }
    }
    if ((v = root.find("pendingMetaWrites")) && v->type == json::Value::Type::Array) {
        for (const json::Value& e : v->array) {
            if (e.type != json::Value::Type::Object) continue;
            PendingWrite p;
            const json::Value* f = e.find("rel");
            if (!f || f->type != json::Value::Type::String) continue;
            p.rel = f->str;
            if ((f = e.find("sha256")) && f->type == json::Value::Type::String) p.sha256 = f->str;
            if ((f = e.find("length")) && f->type == json::Value::Type::Number) p.length = static_cast<int64_t>(f->number);
            if ((f = e.find("since")) && f->type == json::Value::Type::Number) p.since = static_cast<int64_t>(f->number);
            out->pending.push_back(p);
        }
    }
    return true;
}

bool save_state(const std::string& data_dir, const State& st) {
    std::string o;
    o.reserve(4096);
    o.append("{\"version\":2,\"target\":");
    o.append(json_escape(st.target));
    o.append(",\"cursor\":");
    o.append(json_escape(st.cursor));
    o.append(",\"mediaCheck\":1,\"done\":[");
    const size_t done_n = std::min<size_t>(st.done.size(), 5000);
    for (size_t i = st.done.size() - done_n; i < st.done.size(); ++i) {
        if (i > st.done.size() - done_n) o.push_back(',');
        o.append(json_escape(st.done[i]));
    }
    o.append("],\"failed\":{");
    bool first = true;
    for (const auto& kv : st.failed) {
        if (!first) o.push_back(',');
        first = false;
        o.append(json_escape(kv.first));
        o.push_back(':');
        o.append(json_escape(kv.second));
    }
    o.append("},\"lastRunMs\":");
    o.append(std::to_string(st.last_run_ms));
    o.append(",\"pendingMetaWrites\":[");
    const size_t pend_n = std::min<size_t>(st.pending.size(), 10000);
    for (size_t i = st.pending.size() - pend_n; i < st.pending.size(); ++i) {
        if (i > st.pending.size() - pend_n) o.push_back(',');
        const PendingWrite& p = st.pending[i];
        o.append("{\"rel\":");
        o.append(json_escape(p.rel));
        o.append(",\"sha256\":");
        o.append(json_escape(p.sha256));
        o.append(",\"length\":");
        o.append(std::to_string(p.length));
        o.append(",\"since\":");
        o.append(std::to_string(p.since));
        o.push_back('}');
    }
    o.append("]}");
    const std::string path = state_path(data_dir);
    const std::string tmp = path + ".tmp-" + std::to_string(static_cast<long long>(::getpid()));
    const int fd = ::open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC | O_BINARY, 0600);
    if (fd < 0) return false;
#ifndef _WIN32
    fchmod(fd, 0600);
#endif
    const char* p = o.data();
    size_t left = o.size();
    bool ok = true;
    while (left > 0) {
        const int n = ::write(fd, p, static_cast<unsigned int>(left));
        if (n <= 0) {
            ok = false;
            break;
        }
        p += n;
        left -= static_cast<size_t>(n);
    }
#ifndef _WIN32
    if (ok) ok = ::fsync(fd) == 0;
#endif
    ::close(fd);
    if (!ok) {
        ::unlink(tmp.c_str());
        return false;
    }
#ifdef _WIN32
    ::unlink(path.c_str());
#endif
    if (::rename(tmp.c_str(), path.c_str()) != 0) {
        ::unlink(tmp.c_str());
        return false;
    }
    return true;
}

void state_done_add(State* state, const std::string& rel, const std::string& sha) {
    const std::string key = rel + "|" + sha;
    for (size_t i = 0; i < state->done.size(); ++i) {
        if (state->done[i] == key) {
            state->done.erase(state->done.begin() + i);
            break;
        }
    }
    state->done.push_back(key);
    if (state->done.size() > 5000) state->done.erase(state->done.begin(), state->done.begin() + (state->done.size() - 5000));
    state->failed.erase(rel);
}

bool state_done_has(const State* state, const std::string& rel, const std::string& sha) {
    const std::string key = rel + "|" + sha;
    for (const std::string& d : state->done)
        if (d == key) return true;
    return false;
}

void state_add_pending(State* state, const std::string& rel, const std::string& sha, int64_t length,
                       int64_t since) {
    for (PendingWrite& p : state->pending) {
        if (p.rel == rel && p.sha256 == sha) {
            p.length = length;
            p.since = since;
            return;
        }
    }
    PendingWrite pw; pw.rel = rel; pw.sha256 = sha; pw.length = length; pw.since = since; state->pending.push_back(pw);
    if (state->pending.size() > 10000)
        state->pending.erase(state->pending.begin(), state->pending.begin() + (state->pending.size() - 10000));
}

void state_remove_pending(State* state, const std::string& rel, const std::string& sha) {
    for (size_t i = 0; i < state->pending.size(); ++i) {
        if (state->pending[i].rel == rel && state->pending[i].sha256 == sha) {
            state->pending.erase(state->pending.begin() + i);
            return;
        }
    }
}

void log_event(const std::string& data_dir, const std::string& line) {
    engine_log(data_dir.c_str(), "%s", line.c_str());
}

Stats& stats() {
    static Stats s;
    return s;
}

std::string stats_json(int64_t pending_writes) {
    Stats& s = stats();
    std::string o = "{";
    o += "\"v2_written\":" + std::to_string(s.v2_written.load());
    o += ",\"v1_upgraded\":" + std::to_string(s.v1_upgraded.load());
    o += ",\"write_failed\":" + std::to_string(s.write_failed.load());
    o += ",\"read_failed\":" + std::to_string(s.read_failed.load());
    o += ",\"invalid\":" + std::to_string(s.invalid.load());
    o += ",\"backfill_runs\":" + std::to_string(s.backfill_runs.load());
    o += ",\"backfill_done\":" + std::to_string(s.backfill_done.load());
    o += ",\"backfill_failed\":" + std::to_string(s.backfill_failed.load());
    o += ",\"last_backfill_ms\":" + std::to_string(s.last_backfill_ms.load());
    o += ",\"pending_writes\":" + std::to_string(pending_writes);
    o += "}";
    return o;
}

// ---- embedded probes -------------------------------------------------
namespace {

void parse_exif_tags_to_embedded(const ExifWhitelistMeta& wl, Embedded* e, Media* media) {
    e->has_exif = true;
    for (const auto& kv : wl.tags) {
        if (kv.first == "gps:lat" || kv.first == "gps:lon") continue;
        if (kv.first.rfind("gps:", 0) == 0) {
            e->gps.extra[kv.first.substr(4)] = kv.second;
            continue;
        }
        if (kv.first == "orientation" && media) {
            int v = std::atoi(kv.second.c_str());
            if (v >= 1 && v <= 8) {
                media->has_orientation = true;
                media->orientation = v;
            }
        }
        e->exif.values[kv.first] = kv.second;
    }
    double lat = 0, lon = 0;
    auto il = wl.tags.find("gps:lat");
    auto in = wl.tags.find("gps:lon");
    if (il != wl.tags.end() && in != wl.tags.end() &&
        std::sscanf(il->second.c_str(), "%lf", &lat) == 1 && std::sscanf(in->second.c_str(), "%lf", &lon) == 1 &&
        lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180) {
        e->gps.has_lat = true;
        e->gps.has_lon = true;
        e->gps.lat = lat;
        e->gps.lon = lon;
    }
}

bool read_file_header(const std::string& path, std::vector<unsigned char>* out, size_t max_bytes) {
    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
    if (fd < 0) return false;
    out->clear();
    unsigned char buf[65536];
    while (out->size() < max_bytes) {
        const size_t want = std::min<size_t>(sizeof(buf), max_bytes - out->size());
        const int n = ::read(fd, buf, static_cast<unsigned int>(want));
        if (n <= 0) break;
        out->insert(out->end(), buf, buf + n);
    }
    ::close(fd);
    return !out->empty();
}

bool read_file_exact(const std::string& path, int64_t offset, size_t len, std::vector<unsigned char>* out) {
    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
    if (fd < 0) return false;
    out->assign(len, 0);
    size_t got = 0;
    while (got < len) {
        ::lseek(fd, static_cast<long>(offset + static_cast<int64_t>(got)), SEEK_SET); const int n = static_cast<int>(::read(fd, out->data() + got, static_cast<unsigned int>(len - got)));
        if (n <= 0) break;
        got += static_cast<size_t>(n);
    }
    ::close(fd);
    out->resize(got);
    return got == len;
}

int64_t file_size_of(const std::string& path) {
    struct stat st;
    if (::stat(path.c_str(), &st) != 0) return -1;
    return static_cast<int64_t>(st.st_size);
}

std::string sha256_hex(const unsigned char* data, size_t len) {
    return dav::Sha256::hex_of(data, len);
}

// JPEG: scan segments for dimensions, XMP, ICC, EXIF.
bool probe_jpeg(const std::string& path, Media* media, Embedded* embedded, ExifWhitelistMeta* wl_out) {
    std::vector<unsigned char> data;
    const int64_t fsize = file_size_of(path);
    if (fsize <= 4) return false;
    const size_t cap = static_cast<size_t>(std::min<int64_t>(fsize, 4 * 1024 * 1024));
    if (!read_file_header(path, &data, cap)) return false;
    if (data.size() < 4 || data[0] != 0xFF || data[1] != 0xD8) return false;
    bool saw_sof = false, xmp_seen = false, icc_seen = false;
    std::string icc;
    size_t pos = 2;
    while (pos + 4 <= data.size()) {
        if (data[pos] != 0xFF) break;
        const unsigned char marker = data[pos + 1];
        if (marker == 0xD9 || marker == 0xDA) break;
        if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
            pos += 2;
            continue;
        }
        const size_t seg_len = (static_cast<size_t>(data[pos + 2]) << 8) | data[pos + 3];
        if (seg_len < 2 || pos + 2 + seg_len > data.size()) break;
        const unsigned char* seg = data.data() + pos + 4;
        const size_t pay = seg_len - 2;
        if (marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
            if (pay >= 5 && !saw_sof) {
                const int h = (static_cast<int>(seg[1]) << 8) | seg[2];
                const int w = (static_cast<int>(seg[3]) << 8) | seg[4];
                if (w > 0 && h > 0) {
                    media->has_width = true;
                    media->width = w;
                    media->has_height = true;
                    media->height = h;
                }
                saw_sof = true;
            }
        }
        if (marker == 0xE1 && pay > 29 && std::memcmp(seg, "http://ns.adobe.com/xap/1.0/", 29) == 0) {
            const unsigned char* pkt = seg + 29;
            const size_t pkt_len = pay - 29;
            // XMP packet: hash the packet (including the xpacket PI).
            embedded->xmp_present = true;
            embedded->has_xmp_sha = true;
            embedded->xmp_sha256 = sha256_hex(pkt, pkt_len);
            (void)xmp_seen;
        }
        if (marker == 0xE2 && pay > 14 && std::memcmp(seg, "ICC_PROFILE", 11) == 0) {
            icc.append(reinterpret_cast<const char*>(seg + 14), pay - 14);
            icc_seen = true;
        }
        pos += 2 + seg_len;
    }
    if (icc_seen && !icc.empty()) {
        embedded->icc_present = true;
        embedded->has_icc_sha = true;
        embedded->icc_sha256 = sha256_hex(reinterpret_cast<const unsigned char*>(icc.data()), icc.size());
        const std::string desc = icc_description(icc);
        if (!desc.empty()) {
            embedded->has_icc_profile = true;
            embedded->icc_profile = desc;
        }
    }
    if (wl_out) {
        ExifWhitelistMeta wl;
        std::string why;
        const bool okr = exif_read_whitelist(path, &wl, &why);
        if (okr && !wl.tags.empty()) {
            *wl_out = wl;
        }
    }
    return saw_sof || icc_seen || embedded->xmp_present || (wl_out && !wl_out->tags.empty());
}

[[maybe_unused]] const unsigned char* find_pattern(const std::vector<unsigned char>& data, const char* pat, size_t plen,
                                  size_t from) {
    if (data.size() < plen) return nullptr;
    for (size_t i = from; i + plen <= data.size(); ++i) {
        if (std::memcmp(data.data() + i, pat, plen) == 0) return data.data() + i;
    }
    return nullptr;
}

// PNG: IHDR dims, XMP text chunks (iTXt), eXIf chunk, iCCP presence.
void probe_png_impl(const std::string& path, Media* media, Embedded* embedded) {
    std::vector<unsigned char> data;
    const int64_t fsize = file_size_of(path);
    if (fsize < 33) return;
    const size_t cap = static_cast<size_t>(std::min<int64_t>(fsize, 4 * 1024 * 1024));
    if (!read_file_header(path, &data, cap)) return;
    static const unsigned char kSig[8] = {0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    if (data.size() < 33 || std::memcmp(data.data(), kSig, 8) != 0) return;
    size_t pos = 8;
    bool have_xmp = false;
    while (pos + 12 <= data.size()) {
        const uint32_t len = (static_cast<uint32_t>(data[pos]) << 24) | (static_cast<uint32_t>(data[pos + 1]) << 16) |
                             (static_cast<uint32_t>(data[pos + 2]) << 8) | data[pos + 3];
        const char* type = reinterpret_cast<const char*>(data.data() + pos + 4);
        const size_t body = pos + 8;
        if (body + len + 4 > data.size()) break;
        if (std::memcmp(type, "IHDR", 4) == 0 && len >= 8) {
            const uint32_t w = (static_cast<uint32_t>(data[body]) << 24) | (static_cast<uint32_t>(data[body + 1]) << 16) |
                               (static_cast<uint32_t>(data[body + 2]) << 8) | data[body + 3];
            const uint32_t h = (static_cast<uint32_t>(data[body + 4]) << 24) | (static_cast<uint32_t>(data[body + 5]) << 16) |
                               (static_cast<uint32_t>(data[body + 6]) << 8) | data[body + 7];
            if (w > 0 && h > 0) {
                media->has_width = true;
                media->width = w;
                media->has_height = true;
                media->height = h;
            }
        } else if (std::memcmp(type, "iTXt", 4) == 0 && len > 22) {
            // keyword\0 compressionFlag compressionMethod languageTag\0 translated\0 text
            const char* kw = reinterpret_cast<const char*>(data.data() + body);
            if (std::memcmp(kw, "XML:com.adobe.xmp", 17) == 0) {
                const unsigned char* p = data.data() + body;
                size_t q = body + 18;
                if (q + 2 <= body + len + 4) {
                    const unsigned char comp_flag = p[q - body];
                    q += 2;
                    // skip language tag\0 and translated keyword\0
                    while (q < body + len && p[q - body] != 0) ++q;
                    ++q;
                    while (q < body + len && p[q - body] != 0) ++q;
                    ++q;
                    if (comp_flag == 0 && q <= body + len) {
                        embedded->xmp_present = true;
                        embedded->has_xmp_sha = true;
                        embedded->xmp_sha256 = sha256_hex(data.data() + q, body + len - q);
                        have_xmp = true;
                    }
                }
            }
        } else if (std::memcmp(type, "eXIf", 4) == 0 && len >= 8) {
            ExifWhitelistMeta wl;
            std::string why;
            std::vector<unsigned char> tiff(data.begin() + static_cast<long>(body),
                                            data.begin() + static_cast<long>(body + len));
            if (exif_read_whitelist_bytes(tiff, &wl, &why) && !wl.tags.empty()) {
                parse_exif_tags_to_embedded(wl, embedded, media);
            }
        } else if (std::memcmp(type, "iCCP", 4) == 0) {
            embedded->icc_present = true;
        }
        pos = body + len + 4;
        if (std::memcmp(type, "IEND", 4) == 0) break;
    }
    (void)have_xmp;
}

// Simple dimensions for GIF/BMP/WebP.
void probe_dims_other(const std::string& path, const std::string& format, Media* media) {
    std::vector<unsigned char> data;
    if (!read_file_header(path, &data, 64)) return;
    if (format == "gif" && data.size() >= 10 && std::memcmp(data.data(), "GIF8", 4) == 0) {
        media->has_width = true;
        media->width = data[6] | (data[7] << 8);
        media->has_height = true;
        media->height = data[8] | (data[9] << 8);
    } else if (format == "bmp" && data.size() >= 26 && data[0] == 'B' && data[1] == 'M') {
        const int32_t w = static_cast<int32_t>(data[18] | (data[19] << 8) | (data[20] << 16) | (data[21] << 24));
        const int32_t h = static_cast<int32_t>(data[22] | (data[23] << 8) | (data[24] << 16) | (data[25] << 24));
        if (w > 0) {
            media->has_width = true;
            media->width = w;
        }
        if (h != 0) {
            media->has_height = true;
            media->height = h < 0 ? -static_cast<int64_t>(h) : h;
        }
    } else if (format == "webp" && data.size() >= 30) {
        if (std::memcmp(data.data() + 12, "VP8X", 4) == 0) {
            media->has_width = true;
            media->width = 1 + (data[24] | (data[25] << 8) | (data[26] << 16));
            media->has_height = true;
            media->height = 1 + (data[27] | (data[28] << 8) | (data[29] << 16));
        } else if (std::memcmp(data.data() + 12, "VP8 ", 4) == 0 && data.size() >= 30) {
            media->has_width = true;
            media->width = (data[26] | (data[27] << 8)) & 0x3FFF;
            media->has_height = true;
            media->height = (data[28] | (data[29] << 8)) & 0x3FFF;
        } else if (std::memcmp(data.data() + 12, "VP8L", 4) == 0 && data.size() >= 25) {
            const uint32_t bits = data[21] | (data[22] << 8) | (data[23] << 16) | (data[24] << 24);
            media->has_width = true;
            media->width = (bits & 0x3FFF) + 1;
            media->has_height = true;
            media->height = ((bits >> 14) & 0x3FFF) + 1;
        }
    }
}

}  // namespace

bool probe_jpeg_embedded(const std::string& abs_path, Media* media, Embedded* embedded) {
    ExifWhitelistMeta wl;
    const bool any = probe_jpeg(abs_path, media, embedded, &wl);
    if (!media->has_format) { media->has_format = true; media->format = "jpeg"; }
    if (!wl.tags.empty()) parse_exif_tags_to_embedded(wl, embedded, media);
    return any;
}

bool probe_png(const std::string& abs_path, Media* media, Embedded* embedded) {
    probe_png_impl(abs_path, media, embedded);
    return true;
}

bool probe_dimensions(const std::string& abs_path, const std::string& format, Media* media) {
    probe_dims_other(abs_path, format, media);
    return media->has_width || media->has_height;
}

// ---- MP4 box parser (port of Java Mp4Info.java) -------------------------
namespace {

struct Box {
    uint64_t size = 0;
    uint64_t body = 0;  // offset of body
    uint64_t end = 0;
    std::string type;
};

bool read_u32_at(const std::string& path, uint64_t off, uint32_t* v) {
    std::vector<unsigned char> b;
    if (!read_file_exact(path, static_cast<int64_t>(off), 4, &b)) return false;
    *v = (static_cast<uint32_t>(b[0]) << 24) | (static_cast<uint32_t>(b[1]) << 16) |
         (static_cast<uint32_t>(b[2]) << 8) | b[3];
    return true;
}

bool read_u64_at(const std::string& path, uint64_t off, uint64_t* v) {
    uint32_t hi = 0, lo = 0;
    if (!read_u32_at(path, off, &hi) || !read_u32_at(path, off + 4, &lo)) return false;
    *v = (static_cast<uint64_t>(hi) << 32) | lo;
    return true;
}
[[maybe_unused]] bool read_u16_at(const std::string& path, uint64_t off, uint16_t* v) {
    std::vector<unsigned char> b;
    if (!read_file_exact(path, static_cast<int64_t>(off), 2, &b)) return false;
    *v = static_cast<uint16_t>((b[0] << 8) | b[1]);
    return true;
}

bool read_bytes(const std::string& path, uint64_t off, uint64_t len, std::vector<unsigned char>* out) {
    if (len > 16 * 1024 * 1024) return false;
    return read_file_exact(path, static_cast<int64_t>(off), static_cast<size_t>(len), out);
}

bool next_box(const std::string& path, uint64_t pos, uint64_t limit, Box* box, uint64_t* next_pos) {
    if (pos + 8 > limit) return false;
    uint32_t size32 = 0;
    if (!read_u32_at(path, pos, &size32)) return false;
    std::vector<unsigned char> t;
    if (!read_bytes(path, pos + 4, 4, &t) || t.size() < 4) return false;
    box->type.assign(t.begin(), t.end());
    uint64_t size = size32;
    uint64_t hdr = 8;
    if (size32 == 1) {
        if (pos + 16 > limit) return false;
        if (!read_u64_at(path, pos + 8, &size)) return false;
        hdr = 16;
    } else if (size32 == 0) {
        size = limit - pos;
    }
    if (size < hdr || pos + size > limit) return false;
    box->size = size;
    box->body = pos + hdr;
    box->end = pos + size;
    *next_pos = pos + size;
    return true;
}

struct Mp4Meta {
    uint32_t timescale = 0;
    uint64_t duration = 0;
    int64_t creation_time = 0;
    int64_t modification_time = 0;
    bool has_mvhd = false;
    int width = 0, height = 0;
    int rotation = -1;
    bool is_video = false;
    std::string language;
    std::map<std::string, std::string> tags;  // schema key -> text
    bool has_tag_box = false;
};

void parse_mvhd(const std::string& path, const Box& b, Mp4Meta* m) {
    std::vector<unsigned char> data;
    if (!read_bytes(path, b.body, b.end - b.body, &data) || data.size() < 24) return;
    const unsigned char version = data[0];
    auto u32 = [&](size_t o) -> uint32_t {
        return o + 4 <= data.size() ? (static_cast<uint32_t>(data[o]) << 24) | (static_cast<uint32_t>(data[o + 1]) << 16) |
                                              (static_cast<uint32_t>(data[o + 2]) << 8) | data[o + 3]
                                    : 0;
    };
    if (version == 1 && data.size() >= 40) {
        uint64_t ct = 0, mt = 0;
        for (int i = 0; i < 8; ++i) ct = (ct << 8) | data[4 + i];
        for (int i = 0; i < 8; ++i) mt = (mt << 8) | data[12 + i];
        m->creation_time = static_cast<int64_t>(ct);
        m->modification_time = static_cast<int64_t>(mt);
        m->timescale = u32(20);
        m->duration = (static_cast<uint64_t>(u32(24)) << 32) | u32(28);
    } else {
        m->creation_time = static_cast<int64_t>(u32(4));
        m->modification_time = static_cast<int64_t>(u32(8));
        m->timescale = u32(12);
        m->duration = u32(16);
    }
    m->has_mvhd = true;
}

void parse_tkhd(const std::string& path, const Box& b, Mp4Meta* m) {
    std::vector<unsigned char> data;
    if (!read_bytes(path, b.body, b.end - b.body, &data) || data.size() < 40) return;
    const unsigned char version = data[0];
    if (version > 1) return;
    // Version 1 widens creation, modification and duration by four bytes each.
    const size_t matrix_off = version == 1 ? 52 : 40;
    const size_t width_off = matrix_off + 36;
    if (width_off + 8 > data.size()) return;
    auto i32 = [&](size_t o) -> int32_t {
        return static_cast<int32_t>((static_cast<uint32_t>(data[o]) << 24) | (static_cast<uint32_t>(data[o + 1]) << 16) |
                                    (static_cast<uint32_t>(data[o + 2]) << 8) | data[o + 3]);
    };
    // Signed 16.16 display matrix, clockwise degrees. Translation is irrelevant.
    const int32_t a = i32(matrix_off), b1 = i32(matrix_off + 4);
    const int32_t c = i32(matrix_off + 12), d = i32(matrix_off + 16);
    if (a > 0 && !b1 && !c && d > 0) m->rotation = 0;
    else if (!a && b1 > 0 && c < 0 && !d) m->rotation = 90;
    else if (a < 0 && !b1 && !c && d < 0) m->rotation = 180;
    else if (!a && b1 < 0 && c > 0 && !d) m->rotation = 270;
    else m->rotation = -1; // Do not label a mirrored or non-orthogonal transform.
    const uint32_t w = (static_cast<uint32_t>(data[width_off]) << 24) | (static_cast<uint32_t>(data[width_off + 1]) << 16) |
                       (static_cast<uint32_t>(data[width_off + 2]) << 8) | data[width_off + 3];
    const uint32_t h = (static_cast<uint32_t>(data[width_off + 4]) << 24) | (static_cast<uint32_t>(data[width_off + 5]) << 16) |
                       (static_cast<uint32_t>(data[width_off + 6]) << 8) | data[width_off + 7];
    m->width = static_cast<int>(w >> 16);
    m->height = static_cast<int>(h >> 16);
}

void parse_mdhd_lang(const std::string& path, const Box& b, Mp4Meta* m) {
    std::vector<unsigned char> data;
    if (!read_bytes(path, b.body, b.end - b.body, &data) || data.size() < 24) return;
    const unsigned char version = data[0];
    const size_t lang_off = version == 1 ? 4 + 8 + 8 + 4 + 8 : 4 + 4 + 4 + 4 + 4;
    if (lang_off + 2 > data.size()) return;
    const uint16_t packed = static_cast<uint16_t>((data[lang_off] << 8) | data[lang_off + 1]);
    if (packed == 0 || (packed & 0x8000)) return;
    const char c1 = static_cast<char>(((packed >> 10) & 0x1F) + 0x60);
    const char c2 = static_cast<char>(((packed >> 5) & 0x1F) + 0x60);
    const char c3 = static_cast<char>((packed & 0x1F) + 0x60);
    if (c1 >= 'a' && c1 <= 'z' && c2 >= 'a' && c2 <= 'z' && c3 >= 'a' && c3 <= 'z') {
        m->language.assign(1, c1);
        m->language.push_back(c2);
        m->language.push_back(c3);
    }
}

std::string text_key_for(const std::string& t) {
    // type bytes may be UTF-8 "©nam" or Latin-1 0xA9 'n' 'a' 'm'
    std::string k = t;
    if (k.size() == 4 && static_cast<unsigned char>(k[0]) == 0xA9) k = std::string("\xC2\xA9") + k.substr(1);
    if (k == "\xC2\xA9" "nam") return "title";
    if (k == "\xC2\xA9" "ART") return "artist";
    if (k == "\xC2\xA9" "cmt") return "comment";
    if (k == "\xC2\xA9" "day") return "date";
    if (k == "\xC2\xA9" "too") return "encoder";
    if (k == "\xC2\xA9" "alb") return "album";
    if (k == "\xC2\xA9" "xyz") return "location";
    return std::string();
}

void parse_ilst(const std::string& path, uint64_t pos, uint64_t end, Mp4Meta* m) {
    uint64_t p = pos;
    int guard = 0;
    while (p < end && guard++ < 256) {
        Box item;
        uint64_t next = 0;
        if (!next_box(path, p, end, &item, &next)) break;
        const std::string key = text_key_for(item.type);
        if (!key.empty()) {
            uint64_t q = item.body;
            int g2 = 0;
            while (q < item.end && g2++ < 8) {
                Box data;
                uint64_t n2 = 0;
                if (!next_box(path, q, item.end, &data, &n2)) break;
                if (data.type == "data" && data.end - data.body > 8) {
                    const uint64_t tlen = data.end - data.body - 8;
                    if (tlen <= 1024) {
                        std::vector<unsigned char> tb;
                        if (read_bytes(path, data.body + 8, tlen, &tb) && !tb.empty()) {
                            std::string text(tb.begin(), tb.end());
                            while (!text.empty() && (text.back() == '\0' || text.back() == ' ')) text.pop_back();
                            if (text.size() > 512) text.resize(512);
                            if (!text.empty() && m->tags.find(key) == m->tags.end()) m->tags[key] = text;
                        }
                    }
                }
                q = n2;
            }
        }
        p = next;
    }
}

void parse_meta_box(const std::string& path, const Box& meta, Mp4Meta* m) {
    // ISO meta is a FullBox (4 byte version/flags): children start at body+4.
    // QuickTime-style files may put children directly at body; probe to tell.
    uint64_t p = meta.body;
    Box probe;
    uint64_t next = 0;
    bool direct = (p + 8 <= meta.end && next_box(path, p, meta.end, &probe, &next) &&
                   (probe.type == "ilst" || probe.type == "hdlr" || probe.type == "keys"));
    if (!direct && p + 4 <= meta.end) p += 4;
    int guard = 0;
    while (p < meta.end && guard++ < 64) {
        Box c;
        uint64_t n = 0;
        if (!next_box(path, p, meta.end, &c, &n)) break;
        if (c.type == "ilst") parse_ilst(path, c.body, c.end, m);
        p = n;
    }
}

void parse_udta(const std::string& path, const Box& udta, Mp4Meta* m) {
    uint64_t p = udta.body;
    int guard = 0;
    while (p < udta.end && guard++ < 128) {
        Box c;
        uint64_t n = 0;
        if (!next_box(path, p, udta.end, &c, &n)) break;
        if (c.type == "meta") { parse_meta_box(path, c, m); p = n; continue; }
        const std::string key = text_key_for(c.type);
        if (!key.empty()) {
            const uint64_t len = c.end - c.body;
            if (len > 0 && len <= 1024) {
                std::vector<unsigned char> tb;
                if (read_bytes(path, c.body, len, &tb)) {
                    std::string text(tb.begin(), tb.end());
                    while (!text.empty() && (text.back() == '\0' || text.back() == ' ')) text.pop_back();
                    if (text.size() > 512) text.resize(512);
                    if (!text.empty() && m->tags.find(key) == m->tags.end()) m->tags[key] = text;
                }
            }
        } else if (c.type == "meta") {
            parse_meta_box(path, c, m);
        }
        p = n;
    }
}

void parse_trak(const std::string& path, const Box& trak, Mp4Meta* m) {
    Mp4Meta track;
    uint64_t p = trak.body;
    int guard = 0;
    while (p < trak.end && guard++ < 64) {
        Box c;
        uint64_t n = 0;
        if (!next_box(path, p, trak.end, &c, &n)) break;
        if (c.type == "tkhd") parse_tkhd(path, c, &track);
        if (c.type == "mdia") {
            uint64_t q = c.body;
            int g2 = 0;
            while (q < c.end && g2++ < 16) {
                Box d;
                uint64_t n2 = 0;
                if (!next_box(path, q, c.end, &d, &n2)) break;
                if (d.type == "hdlr") {
                    std::vector<unsigned char> hb;
                    if (read_bytes(path, d.body, d.end - d.body, &hb) && hb.size() >= 12) {
                        const std::string handler(hb.begin() + 8, hb.begin() + 12);
                        if (handler == "vide") track.is_video = true;
                    }
                }
                if (d.type == "mdhd") parse_mdhd_lang(path, d, &track);
                q = n2;
            }
        }
        p = n;
    }
    // Only video tracks contribute geometry. A later audio track commonly
    // has zero dimensions and an identity matrix.
    if (track.is_video && (!m->is_video || m->width <= 0 || m->height <= 0)) {
        m->is_video = true;
        m->width = track.width;
        m->height = track.height;
        m->rotation = track.rotation;
        m->language = track.language;
    }
}

}  // namespace

bool probe_mp4(const std::string& abs_path, Embedded* embedded, Media* media) {
    const int64_t fsize = file_size_of(abs_path);
    if (fsize < 16) return false;
    Mp4Meta m;
    bool moov_found = false;
    uint64_t pos = 0;
    const uint64_t limit = static_cast<uint64_t>(fsize);
    int guard = 0;
    while (pos < limit && guard++ < 2048) {
        Box b;
        uint64_t next = 0;
        if (!next_box(abs_path, pos, limit, &b, &next)) break;
        if (b.type == "moov") {
            moov_found = true;
            // cap moov traversal at 32 MiB
            const uint64_t moov_end = std::min<uint64_t>(b.end, b.body + (32ULL << 20));
            uint64_t p = b.body;
            int g = 0;
            while (p < moov_end && g++ < 512) {
                Box c;
                uint64_t n = 0;
                if (!next_box(abs_path, p, b.end, &c, &n)) break;
                if (c.type == "mvhd") parse_mvhd(abs_path, c, &m);
                else if (c.type == "trak") parse_trak(abs_path, c, &m);
                else if (c.type == "udta") parse_udta(abs_path, c, &m);
                else if (c.type == "meta") parse_meta_box(abs_path, c, &m);
                p = n;
            }
            break;
        }
        pos = next;
    }
    if (!moov_found) return false;
    if (m.tags.empty() && !m.has_mvhd) return false;
    if (embedded) {
        embedded->has_mp4 = true;
        if (m.has_mvhd) {
            const int64_t epoch = 2082844800LL;  // 1904-01-01 -> 1970-01-01 seconds
            if (m.creation_time > 0) {
                embedded->mp4["creationTime"] = format_iso_utc((m.creation_time - epoch) * 1000);
            }
            if (m.modification_time > 0) {
                embedded->mp4["modificationTime"] = format_iso_utc((m.modification_time - epoch) * 1000);
            }
            embedded->mp4["timescale"] = std::to_string(m.timescale);
            if (m.timescale > 0) {
                embedded->mp4["durationMs"] =
                    std::to_string((m.duration * 1000ULL) / static_cast<uint64_t>(m.timescale));
            }
        }
        if (!m.language.empty()) embedded->mp4["language"] = m.language;
        if (m.is_video && m.width > 0 && m.height > 0) {
            embedded->mp4["videoWidth"] = std::to_string(m.width);
            embedded->mp4["videoHeight"] = std::to_string(m.height);
        }
        if (m.is_video && m.rotation >= 0) embedded->mp4["rot"] = std::to_string(m.rotation);
        for (const auto& kv : m.tags) embedded->mp4[kv.first] = kv.second;
    }
    if (media && m.is_video) {
        if (m.width > 0) {
            media->has_width = true;
            media->width = m.width;
        }
        if (m.height > 0) {
            media->has_height = true;
            media->height = m.height;
        }
        if (m.rotation >= 0) {
            media->has_rot = true;
            media->rot = m.rotation;
        }
        if (m.timescale > 0) {
            media->has_duration = true;
            media->duration_ms = static_cast<int64_t>((m.duration * 1000ULL) / static_cast<uint64_t>(m.timescale));
        }
        media->has_video = true;
        media->video = true;
    }
    if (media && m.is_video && !media->has_format) {
        media->has_format = true;
        media->format = "mp4";
    }
    return true;
}

void probe_embedded(const std::string& abs_path, Media* media, Embedded* embedded) {
    const std::string e = ext_lower(abs_path);
    if (e == "jpg" || e == "jpeg") {
        probe_jpeg_embedded(abs_path, media, embedded);
        if (!media->has_format) { media->has_format = true; media->format = "jpeg"; }
    } else if (e == "png") {
        probe_png(abs_path, media, embedded);
        if (!media->has_format) { media->has_format = true; media->format = "png"; }
    } else if (e == "heic" || e == "heif") {
        // HEIF EXIF payload: "Exif\0\0"+TIFF, read-only.
        std::vector<unsigned char> exif;
        std::string why;
        if (heif::read_exif(abs_path, &exif, &why) == heif::ExifStatus::Present && !exif.empty()) {
            ExifWhitelistMeta wl;
            std::string r;
            if (exif_read_whitelist_payload(exif, &wl, &r) && !wl.tags.empty()) {
                parse_exif_tags_to_embedded(wl, embedded, media);
            }
        }
        {
            // XMP/ICC presence in HEIF would need item parsing; leave absent.
        }
    } else if (e == "mp4" || e == "mov" || e == "m4v" || e == "3gp" || e == "3g2") {
        probe_mp4(abs_path, embedded, media);
    } else {
        probe_dims_other(abs_path, e == "gif" ? "gif" : (e == "bmp" ? "bmp" : (e == "webp" ? "webp" : "")), media);
    }
}

namespace {
constexpr int64_t kInvalidWallMs = INT64_MIN;

int64_t wall_clock_utc_ms(const std::string& wall_dash) {
    int64_t sec = 0;
    if (!utc_seconds_from_fields(std::atoi(wall_dash.substr(0, 4).c_str()), std::atoi(wall_dash.substr(5, 2).c_str()),
                                 std::atoi(wall_dash.substr(8, 2).c_str()), std::atoi(wall_dash.substr(11, 2).c_str()),
                                 std::atoi(wall_dash.substr(14, 2).c_str()), std::atoi(wall_dash.substr(17, 2).c_str()),
                                 &sec)) {
        return kInvalidWallMs;
    }
    return sec * 1000LL;
}

}  // namespace

void probe_local_file(const std::string& abs_path, const std::string& rel, const MetaSnapshot* snap, Media* media,
                      Embedded* embedded, TakenEvidence* taken, int64_t now) {
    // Callers that only need embedded evidence (backfill completeness/restore)
    // pass null for media/taken. Never return early: that silently skipped the
    // probe and made sidecar_complete/MetaBackfill treat any sidecar as
    // complete (caught by the t16 F4 regression). Use local sinks for nulls.
    Media media_sink;
    Embedded embedded_sink;
    TakenEvidence taken_sink;
    if (media == nullptr) media = &media_sink;
    if (embedded == nullptr) embedded = &embedded_sink;
    if (taken == nullptr) taken = &taken_sink;
    const std::string kind = [&]() {
        std::string k;
        kind_for_rel(rel.empty() ? abs_path : rel, &k, nullptr);
        return k;
    }();
    (void)kind;
    std::string fmt;
    kind_for_rel(rel.empty() ? abs_path : rel, nullptr, &fmt);
    if (!fmt.empty()) {
        media->has_format = true;
        media->format = fmt;
    }
    probe_embedded(abs_path, media, embedded);
    if (!media->has_format) {
        const std::string e = ext_lower(abs_path);
        std::string f2;
        if (e == "jpg" || e == "jpeg") f2 = "jpeg";
        else if (e == "heic" || e == "heif") f2 = "heic";
        else if (e == "png") f2 = "png";
        else if (e == "webp") f2 = "webp";
        else if (e == "gif") f2 = "gif";
        else if (e == "bmp") f2 = "bmp";
        else if (e == "avif") f2 = "avif";
        else if (e == "dng") f2 = "dng";
        if (!f2.empty()) { media->has_format = true; media->format = f2; }
    }

    // Taken priority (§4.7): EXIF -> MP4 -> filename -> gallery snapshot.
    // EXIF: date tags DateTimeOriginal/DateTimeDigitized/DateTime in order; the
    // OffsetTime* tag is paired with the selected date tag (no cross-group
    // borrowing). A strict-parse wall clock is required.
    const std::pair<const char*, const char*> kExifPairs[] = {
        {"dateTimeOriginal", "offsetTimeOriginal"},
        {"dateTimeDigitized", "offsetTimeDigitized"},
        {"dateTime", "offsetTime"},
    };
    for (const auto& pair : kExifPairs) {
        auto dIt = embedded->exif.values.find(pair.first);
        if (dIt == embedded->exif.values.end()) continue;
        std::string wall;
        if (!parse_wall_clock(dIt->second, &wall)) continue;  // try the next date tag
        auto oIt = embedded->exif.values.find(pair.second);
        const std::string off_text = (oIt != embedded->exif.values.end()) ? oIt->second : std::string();
        if (!off_text.empty()) {
            int tzmin = 0;
            if (!parse_offset_minutes(off_text, &tzmin)) break;  // fail-closed -> MP4
            const int64_t wall_ms = wall_clock_utc_ms(wall);
            if (wall_ms == kInvalidWallMs) break;
            const int64_t t = wall_ms - static_cast<int64_t>(tzmin) * 60000LL;
            if (plausible_ms(t, now)) {
                taken->has_taken = true;
                taken->taken_ms = t;
                taken->taken_source = "exif";
                taken->has_taken_local = true;
                taken->taken_local = wall;
                taken->has_tz = true;
                taken->tz_offset_minutes = tzmin;
            }
            break;  // selected date tag decided; invalid -> MP4
        }
        // No paired Offset: interpret the wall clock in device timezone D and
        // record D's offset at that instant in tzOffsetMinutes (§4.7.2).
        int64_t t = 0;
        int tzmin = 0;
        if (wall_to_epoch(wall, &t, &tzmin) && plausible_ms(t, now)) {
            taken->has_taken = true;
            taken->taken_ms = t;
            taken->taken_source = "exif";
            taken->has_taken_local = true;
            taken->taken_local = wall;
            taken->has_tz = true;
            taken->tz_offset_minutes = tzmin;
        }
        break;
    }
    // Priority 2: MP4 creation time (UTC elapsed; tzOffsetMinutes=0 explicit,
    // takenLocal rendered in UTC).
    if (!taken->has_taken && embedded->has_mp4) {
        auto c = embedded->mp4.find("creationTime");
        int64_t ms = 0;
        if (c != embedded->mp4.end() && parse_iso_utc_seconds(c->second, &ms) && plausible_ms(ms, now)) {
            taken->has_taken = true;
            taken->taken_ms = ms;
            taken->taken_source = "mp4";
            taken->has_taken_local = true;
            taken->taken_local = format_local_wall(ms, 0);
            taken->has_tz = true;
            taken->tz_offset_minutes = 0;
        }
    }
    // Priority 3: filename (§4.7.4). Wall-clock stamps are interpreted in
    // device timezone D; 13-digit epoch-ms names are absolute; takenLocal is
    // rendered in D; tzOffsetMinutes is never written for filenames.
    if (!taken->has_taken) {
        const size_t slash = abs_path.find_last_of("/\\");
        const std::string base = slash == std::string::npos ? abs_path : abs_path.substr(slash + 1);
        mgs::media_time::NameTime nt;
        if (mgs::media_time::parse_name_time_fields(base, &nt)) {
            int64_t ms = 0;
            bool have = false;
            if (nt.epoch_ms) {
                ms = nt.value_ms;
                have = true;
            } else {
                char buf[32];
                std::snprintf(buf, sizeof(buf), "%04d-%02d-%02d %02d:%02d:%02d", nt.year, nt.month, nt.day,
                              nt.hour, nt.minute, nt.second);
                int64_t w = 0;
                int tzmin = 0;
                if (wall_to_epoch(buf, &w, &tzmin)) {
                    ms = w;
                    have = true;
                }
            }
            if (have && plausible_ms(ms, now)) {
                taken->has_taken = true;
                taken->taken_ms = ms;
                taken->taken_source = "filename";
                std::string local;
                if (render_local_wall(ms, &local)) {
                    taken->has_taken_local = true;
                    taken->taken_local = local;
                }
            }
        }
    }
    // Priority 4: gallery snapshot date_taken (epoch seconds): absolute value
    // as-is, takenLocal rendered in device timezone D, no tzOffsetMinutes.
    if (!taken->has_taken && snap != nullptr && snap->date_taken > 0) {
        const int64_t ms = snap->date_taken * 1000LL;
        if (plausible_ms(ms, now)) {
            taken->has_taken = true;
            taken->taken_ms = ms;
            taken->taken_source = "gallery";
            std::string local;
            if (render_local_wall(ms, &local)) {
                taken->has_taken_local = true;
                taken->taken_local = local;
            }
        }
    }
}

namespace {
// §4.7.7: an existing sidecar takenMs is an absolute value and is never
// re-derived; preserve its takenLocal/tz. A v1 upgrade with a valid tz gains
// takenLocal = renderUTC(takenMs + tz*60000); a v1 without tz gets neither.
void apply_baseline_taken(const MetaV2& base, MetaV2* out) {
    if (out == nullptr) return;
    if (!base.has_taken_ms || !in_ms_range(base.taken_ms)) return;
    out->has_taken_ms = true;
    out->taken_ms = base.taken_ms;
    out->taken_source = base.taken_source.empty() ? "sidecar" : base.taken_source;
    out->has_taken_local = false;
    out->has_tz = false;
    if (base.has_taken_local && valid_taken_local(base.taken_local)) {
        out->has_taken_local = true;
        out->taken_local = base.taken_local;
    }
    if (base.has_tz && base.tz_offset_minutes >= -840 && base.tz_offset_minutes <= 840) {
        out->has_tz = true;
        out->tz_offset_minutes = base.tz_offset_minutes;
        if (!out->has_taken_local && base.schema == 1) {
            out->taken_local = format_local_wall(base.taken_ms, base.tz_offset_minutes);
            out->has_taken_local = true;
        }
    }
}
}  // namespace

std::string generator_version() {
    std::lock_guard<std::mutex> lock(g_generator_mu);
    return g_generator_version;
}

void set_generator_version(const std::string& version) {
    std::string v = version;
    bool ok = !v.empty() && v.size() <= 64;
    for (unsigned char c : v) {
        if (c < 0x20 || c > 0x7e) {
            ok = false;
            break;
        }
    }
    if (!ok) v = "1.0";
    std::lock_guard<std::mutex> lock(g_generator_mu);
    g_generator_version = v;
}

void merge_baseline(const MetaV2& base, MetaV2* out) {
    if (!out) return;
    if (!out->has_taken_ms) apply_baseline_taken(base, out);
    if (!out->has_mtime_ms && base.has_mtime_ms && plausible_ms(base.mtime_ms, 0)) {
        out->has_mtime_ms = true;
        out->mtime_ms = base.mtime_ms;
        out->mtime_source = base.mtime_source.empty() ? "sidecar" : base.mtime_source;
    }
}

bool sidecar_complete(const MetaV2& m, const Embedded& local) {
    if (m.schema != 2) return false;
    if (m.length < 0 || m.sha256.size() != 64 || (m.kind != "image" && m.kind != "video")) return false;
    // t16 F4: require every embedded field the local probe can read, across
    // JPEG/HEIC (EXIF), MP4 (container tags) and PNG/JPEG (XMP/ICC). mtime is
    // optional per §4.2, so an absent mtime alone does not make a sidecar
    // incomplete. Missing/divergent fields trigger a same-binding regenerate.
    if (local.has_mp4 && !m.embedded.has_mp4) return false;
    if (local.has_exif && !m.embedded.has_exif) return false;
    if (local.xmp_present && !m.embedded.xmp_present) return false;
    if (local.has_xmp_sha &&
        (!m.embedded.has_xmp_sha || m.embedded.xmp_sha256 != local.xmp_sha256))
        return false;
    if (local.icc_present && !m.embedded.icc_present) return false;
    if (local.has_icc_sha && (!m.embedded.has_icc_sha || m.embedded.icc_sha256 != local.icc_sha256))
        return false;
    if (local.has_icc_profile &&
        (!m.embedded.has_icc_profile || m.embedded.icc_profile != local.icc_profile))
        return false;
    return true;
}

bool build_for_local(const std::string& abs_path, const std::string& rel, int64_t length,
                     const std::string& sha256, int64_t mtime_ms, const MetaSnapshot* snap,
                     const MetaV2* baseline, MetaV2* out, std::string* reason) {
    std::string kind, format;
    if (!kind_for_rel(rel, &kind, &format)) {
        if (reason) *reason = "bad_field";
        return false;
    }
    if (!is_hex64(sha256) || length < 0) {
        if (reason) *reason = "bad_field";
        return false;
    }
    MetaV2 m;
    m.schema = 2;
    m.length = length;
    m.sha256 = sha256;
    m.kind = kind;
    const int64_t now = now_ms();
    // t16 F3: an implausible/missing filesystem mtime leaves mtimeMs absent
    // (§4.2 optional). Never substitute now (import/upload time) as `fs`.
    if (plausible_ms(mtime_ms, now)) {
        m.has_mtime_ms = true;
        m.mtime_ms = mtime_ms;
        m.mtime_source = "fs";
    }
    m.media.has_format = true;
    m.media.format = format;
    m.media.has_video = true;
    m.media.video = kind == "video";
    TakenEvidence taken;
    probe_local_file(abs_path, rel, snap, &m.media, &m.embedded, &taken, now);
    if (taken.has_taken) {
        m.has_taken_ms = true;
        m.taken_ms = taken.taken_ms;
        m.taken_source = taken.taken_source;
    }
    if (taken.has_taken_local) {
        m.has_taken_local = true;
        m.taken_local = taken.taken_local;
    }
    if (taken.has_tz) {
        m.has_tz = true;
        m.tz_offset_minutes = taken.tz_offset_minutes;
    }
    if (baseline) {
        // §5.4 / §4.7.7: the existing sidecar takenMs is an absolute value and
        // outranks the freshly derived EXIF/MP4/filename/gallery value; never
        // re-derive it or its takenLocal/tz from the local file or device zone.
        if (baseline->has_taken_ms && in_ms_range(baseline->taken_ms)) {
            apply_baseline_taken(*baseline, &m);
        }
        // §5.3 / §5.4: the sidecar's existing mtimeMs is an absolute value; on a
        // v1 upgrade or v2 regeneration it outranks the local file's mtime (same
        // rule as Java MetaRestore.mergeV1Baseline).
        if (baseline->has_mtime_ms && plausible_ms(baseline->mtime_ms, 0)) {
            m.has_mtime_ms = true;
            m.mtime_ms = baseline->mtime_ms;
            m.mtime_source = baseline->mtime_source.empty() ? "sidecar" : baseline->mtime_source;
        }
        merge_baseline(*baseline, &m);
    }
    if (m.has_mtime_ms && m.mtime_source.empty()) m.mtime_source = "fs";
    if (snap) {
        // gallery object is Java-only (H4 readonly); C++ leaves it absent.
    }
    m.generator.backend = "native";
    m.generator.version = generator_version();
    m.has_written_at_ms = true;
    m.written_at_ms = now;
    if (baseline && baseline->schema == 1) {
        m.has_previous_schema = true;
        m.previous_schema = "mgs-meta/1";
    }
    *out = std::move(m);
    return true;
}

bool parse_hash_sidecar(const std::string& body, std::string* sha256, int64_t* length) {
    // Only the first non-empty line is meaningful; reject extra non-empty lines.
    std::vector<std::string> lines;
    size_t start = 0;
    while (start <= body.size()) {
        const size_t nl = body.find('\n', start);
        std::string line = body.substr(start, nl == std::string::npos ? std::string::npos : nl - start);
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (!line.empty()) lines.push_back(line);
        if (nl == std::string::npos) break;
        start = nl + 1;
    }
    if (lines.size() != 1) return false;
    std::vector<std::string> tok;
    {
        const std::string& l = lines[0];
        size_t s = 0;
        while (s <= l.size()) {
            const size_t sp = l.find(' ', s);
            tok.push_back(l.substr(s, sp == std::string::npos ? std::string::npos : sp - s));
            if (sp == std::string::npos) break;
            s = sp + 1;
        }
    }
    if (tok.size() < 3) return false;
    if (tok[0] != "mgs-hash/1" && tok[0] != "mgs-hash/2") return false;
    if (!is_hex64(tok[1])) return false;
    auto parse_u = [](const std::string& s, int64_t* v) -> bool {
        if (s.empty() || s.size() > 19) return false;
        for (char c : s)
            if (c < '0' || c > '9') return false;
        *v = std::atoll(s.c_str());
        return true;
    };
    int64_t len = 0;
    if (!parse_u(tok[2], &len)) return false;
    if (tok[0] == "mgs-hash/1") {
        if (tok.size() != 3) return false;
    } else {
        if (tok.size() != 7) return false;
        int64_t hlen = 0, hlen2 = 0, tlen = 0, tlen2 = 0;
        if (!is_hex64(tok[3]) || !parse_u(tok[4], &hlen) || !is_hex64(tok[5]) || !parse_u(tok[6], &tlen)) return false;
        (void)hlen2;
        (void)tlen2;
        if (hlen + tlen > len) return false;
    }
    if (sha256) *sha256 = tok[1];
    if (length) *length = len;
    return true;
}

ReadResult parse_sidecar_body(const std::string& body) {
    ReadResult r;
    std::string reason;
    if (body.empty() || body.size() > kMaxMetaBytes) {
        r.reason = "invalid_size";
        return r;
    }
    if (parse(body, &r.meta, &reason)) {
        r.ok = true;
        return r;
    }
    r.reason = reason;
    return r;
}

}  // namespace mgs::meta_v2
