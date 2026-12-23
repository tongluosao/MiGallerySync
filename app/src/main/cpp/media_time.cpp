#include "media_time.h"

#include <cctype>
#include <cerrno>
#include <cstring>
#include <ctime>
#include <sys/stat.h>

#include "exif_writer.h"

namespace mgs {
namespace media_time {
namespace {

int digits(const std::string& s, size_t pos, size_t n) {
    if (pos + n > s.size()) return -1;
    int v = 0;
    for (size_t i = 0; i < n; ++i) {
        const unsigned char c = static_cast<unsigned char>(s[pos + i]);
        if (!std::isdigit(c)) return -1;
        v = v * 10 + (c - '0');
    }
    return v;
}

bool is_sep(char c) {
    return c == '-' || c == '_';
}

bool is_digit_at(const std::string& s, size_t pos) {
    return pos < s.size() && std::isdigit(static_cast<unsigned char>(s[pos]));
}

int64_t make_local_time(int year, int mon, int day, int hour, int min, int sec) {
    if (year < 1990 || year > 2100) return 0;
    if (mon < 1 || mon > 12 || day < 1 || day > 31) return 0;
    if (hour < 0 || hour > 23 || min < 0 || min > 59 || sec < 0 || sec > 59) return 0;
    if (mon == 2) {
        const bool leap = (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0);
        if (day > (leap ? 29 : 28)) return 0;
    } else if (mon == 4 || mon == 6 || mon == 9 || mon == 11) {
        if (day > 30) return 0;
    } else if (day > 31) {
        return 0;
    }
    struct tm tm {};
    tm.tm_year = year - 1900;
    tm.tm_mon = mon - 1;
    tm.tm_mday = day;
    tm.tm_hour = hour;
    tm.tm_min = min;
    tm.tm_sec = sec;
    tm.tm_isdst = -1;
    errno = 0;
    const time_t t = std::mktime(&tm);
    if (t == static_cast<time_t>(-1)) return 0;
    // Reject times normalized across DST gaps.
    if (tm.tm_year != year - 1900 || tm.tm_mon != mon - 1 || tm.tm_mday != day ||
        tm.tm_hour != hour || tm.tm_min != min || tm.tm_sec != sec) {
        return 0;
    }
    return static_cast<int64_t>(t);
}

}  // namespace

namespace {
bool wall_valid(int year, int mon, int day, int hour, int min, int sec) {
    // Same validity as make_local_time: calendar-valid and not inside a DST
    // gap (mktime round-trip rejection), preserving legacy parse_name_time.
    return make_local_time(year, mon, day, hour, min, sec) > 0;
}
void set_wall(NameTime* out, int year, int mon, int day, int hour, int min, int sec) {
    *out = NameTime{};
    out->epoch_ms = false;
    out->year = year;
    out->month = mon;
    out->day = day;
    out->hour = hour;
    out->minute = min;
    out->second = sec;
}
void set_epoch(NameTime* out, int64_t ms) {
    *out = NameTime{};
    out->epoch_ms = true;
    out->value_ms = ms;
}
}  // namespace

bool parse_name_time_fields(const std::string& file_name, NameTime* out) {
    if (out == nullptr) return false;
    *out = NameTime{};
    const std::string& s = file_name;
    const size_t n = s.size();
    // Pattern A: YYYY-MM-DD-HH-MM-SS (also with '_' separators).
    for (size_t i = 0; i + 19 <= n; ++i) {
        if (i > 0 && is_digit_at(s, i - 1)) continue;
        if (is_digit_at(s, i + 19)) continue;
        if (!is_sep(s[i + 4]) || !is_sep(s[i + 7]) || !is_sep(s[i + 10]) ||
            !is_sep(s[i + 13]) || !is_sep(s[i + 16])) {
            continue;
        }
        const int y = digits(s, i, 4);
        const int mo = digits(s, i + 5, 2);
        const int d = digits(s, i + 8, 2);
        const int h = digits(s, i + 11, 2);
        const int mi = digits(s, i + 14, 2);
        const int sec = digits(s, i + 17, 2);
        if (wall_valid(y, mo, d, h, mi, sec)) {
            set_wall(out, y, mo, d, h, mi, sec);
            return true;
        }
    }
    // Pattern A2: non-padded stamp such as MakeS-2019-9-27-21-58-26-281.jpg.
    for (size_t i = 0; i + 12 <= n; ++i) {
        if (i > 0 && is_digit_at(s, i - 1)) continue;
        if (digits(s, i, 4) < 0 || !is_sep(s[i + 4])) continue;
        size_t pos = i + 5;
        int vals[5] = {0, 0, 0, 0, 0};
        bool ok = true;
        for (int k = 0; k < 5 && ok; ++k) {
            const size_t st = pos;
            while (pos < n && pos - st < 2 && std::isdigit(static_cast<unsigned char>(s[pos]))) ++pos;
            if (pos == st) {
                ok = false;
                break;
            }
            vals[k] = digits(s, st, pos - st);
            if (k < 4) {
                if (pos >= n || !is_sep(s[pos])) {
                    ok = false;
                    break;
                }
                ++pos;
            }
        }
        if (!ok || (pos < n && is_digit_at(s, pos))) continue;
        const int y = digits(s, i, 4);
        if (wall_valid(y, vals[0], vals[1], vals[2], vals[3], vals[4])) {
            set_wall(out, y, vals[0], vals[1], vals[2], vals[3], vals[4]);
            return true;
        }
    }
    // Pattern B: YYYYMMDD_HHMMSS (also '-'); accept a trailing 3-digit millisecond.
    for (size_t i = 0; i + 15 <= n; ++i) {
        if (i > 0 && is_digit_at(s, i - 1)) continue;
        if (s[i + 8] != '_' && s[i + 8] != '-') continue;
        size_t end = i + 15;
        if (is_digit_at(s, end)) {
            // Optional milliseconds: exactly three more digits.
            if (!is_digit_at(s, end + 1) || !is_digit_at(s, end + 2) || is_digit_at(s, end + 3)) continue;
            end += 3;
        }
        const int y = digits(s, i, 4);
        const int mo = digits(s, i + 4, 2);
        const int d = digits(s, i + 6, 2);
        const int h = digits(s, i + 9, 2);
        const int mi = digits(s, i + 11, 2);
        const int sec = digits(s, i + 13, 2);
        if (wall_valid(y, mo, d, h, mi, sec)) {
            set_wall(out, y, mo, d, h, mi, sec);
            return true;
        }
    }
    // Pattern C: Screenshot_2019_1019_120832.jpg (YYYY_MMDD_HHMMSS).
    for (size_t i = 0; i + 16 <= n; ++i) {
        if (i > 0 && is_digit_at(s, i - 1)) continue;
        if (is_digit_at(s, i + 16)) continue;
        if (s[i + 4] != '_' || s[i + 9] != '_') continue;
        const int y = digits(s, i, 4);
        const int mo = digits(s, i + 5, 2);
        const int d = digits(s, i + 7, 2);
        const int h = digits(s, i + 10, 2);
        const int mi = digits(s, i + 12, 2);
        const int sec = digits(s, i + 14, 2);
        if (wall_valid(y, mo, d, h, mi, sec)) {
            set_wall(out, y, mo, d, h, mi, sec);
            return true;
        }
    }
    // Pattern D: Unix epoch cache/export names (wx_camera_<13-digit ms>,
    // mmexport<13-digit ms>, tb_image_share_<13-digit ms>, UmeTrip_<...>,
    // Pictures/bili/<13-digit ms>, pure <13-digit>.x). Only the whole stem
    // (up to the first '.') may be an epoch, or an alphabetic-only prefix
    // followed by 13 digits; hashed names such as bilibili's 40-hex shas must
    // never be interpreted as timestamps (a 10-digit slice once produced 2085).
    constexpr int64_t kEpochMin = 946684800LL;    // 2000-01-01T00:00:00Z
    constexpr int64_t kEpochMax = 4102444800LL;   // 2100-01-01T00:00:00Z
    const size_t last_slash = s.find_last_of('/');
    const std::string file = last_slash == std::string::npos ? s : s.substr(last_slash + 1);
    const size_t dot = file.find('.');
    const std::string stem = dot == std::string::npos ? file : file.substr(0, dot);
    auto all_digits = [](const std::string& t, size_t start, size_t count) {
        for (size_t k = 0; k < count; ++k) {
            if (!std::isdigit(static_cast<unsigned char>(t[start + k]))) return false;
        }
        return true;
    };
    auto digit_value = [](const std::string& t, size_t start, size_t count) {
        int64_t value = 0;
        for (size_t k = 0; k < count; ++k) value = value * 10 + (t[start + k] - '0');
        return value;
    };
    if (stem.size() == 13 && all_digits(stem, 0, 13)) {
        const int64_t ms = digit_value(stem, 0, 13);
        const int64_t t = ms / 1000;
        if (t >= kEpochMin && t < kEpochMax) {
            set_epoch(out, ms);
            return true;
        }
    } else if (stem.size() == 10 && all_digits(stem, 0, 10)) {
        const int64_t t = digit_value(stem, 0, 10);
        if (t >= kEpochMin && t < kEpochMax) {
            set_epoch(out, t * 1000LL);
            return true;
        }
    } else if (stem.size() > 13 && stem.size() <= 48 &&
               all_digits(stem, stem.size() - 13, 13)) {
        bool prefix_ok = true;
        const size_t prefix_len = stem.size() - 13;
        for (size_t k = 0; k < prefix_len; ++k) {
            const unsigned char c = static_cast<unsigned char>(stem[k]);
            if (!std::isalpha(c) && c != '_' && c != '-') {
                prefix_ok = false;
                break;
            }
        }
        if (prefix_ok) {
            const int64_t ms = digit_value(stem, prefix_len, 13);
            const int64_t t = ms / 1000;
            if (t >= kEpochMin && t < kEpochMax) {
                set_epoch(out, ms);
                return true;
            }
        }
    }
    return false;
}

int64_t parse_name_time(const std::string& file_name) {
    NameTime nt;
    if (!parse_name_time_fields(file_name, &nt)) return 0;
    if (nt.epoch_ms) return nt.value_ms / 1000;
    return make_local_time(nt.year, nt.month, nt.day, nt.hour, nt.minute, nt.second);
}

int64_t infer_capture_time(const std::string& abs_path) {
    if (abs_path.empty()) return 0;
    int64_t result = 0;
    // JPEG EXIF first: DateTimeOriginal (or DateTime fallback).
    if (exif_is_jpeg(abs_path)) {
        ExifFields fields;
        std::string why;
        if (exif_read_fields(abs_path, &fields, &why)) {
            if (fields.has_date_taken && fields.date_taken > 0) result = fields.date_taken;
            else if (fields.has_date_modified && fields.date_modified > 0) result = fields.date_modified;
        }
    }
    if (result <= 0) {
        const size_t slash = abs_path.find_last_of('/');
        const std::string base = slash == std::string::npos ? abs_path : abs_path.substr(slash + 1);
        result = parse_name_time(base);
    }
    // A time in the future is corrupt metadata (or a mis-parsed hash); never
    // stamp files with it.
    if (result > static_cast<int64_t>(std::time(nullptr)) + 86400) return 0;
    return result;
}

bool normalize_mtime(const std::string& abs_path) {
    struct stat st {};
    if (::stat(abs_path.c_str(), &st) != 0) return false;
    const int64_t now = static_cast<int64_t>(std::time(nullptr));
    int64_t target = infer_capture_time(abs_path);
    if (target <= 0 || target > now + 86400) {
        // Repair an mtime corrupted by an older parser; leaving media at 2085
        // is worse than falling back to the current import time.
        if (static_cast<int64_t>(st.st_mtime) > now + 86400) target = now;
        else return false;
    }
    if (static_cast<int64_t>(st.st_mtime) == target) return false;
    std::string why;
    return exif_set_mtime(abs_path, target, &why);
}

}  // namespace media_time
}  // namespace mgs
