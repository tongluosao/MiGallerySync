// P0.5 EXIF writer (see exif_writer.h).
#include "exif_writer.h"

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <initializer_list>
#include <utility>
#include <vector>

#include <fcntl.h>
#include <sys/stat.h>

#ifndef _WIN32
#include <unistd.h>
#else
#include <io.h>
#include <process.h>
#include <sys/utime.h>
#include <windows.h>
#endif

#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif
#ifndef O_BINARY
#define O_BINARY 0
#endif

namespace mgs {
namespace {

constexpr size_t kMaxApp1Payload = 65533;  // 2-byte length minus itself
constexpr size_t kMaxTiffBytes = 65527;    // APP1 payload minus "Exif\0\0"
constexpr size_t kMaxTagValue = 1u << 20;  // one tag value, plenty for EXIF
constexpr int kMaxSegments = 1024;

// EXIF tags used here.
constexpr uint16_t kTagMake = 0x010F;
constexpr uint16_t kTagModel = 0x0110;
constexpr uint16_t kTagOrientation = 0x0112;
constexpr uint16_t kTagDateTime = 0x0132;
constexpr uint16_t kTagExifIfd = 0x8769;
constexpr uint16_t kTagGpsIfd = 0x8825;
constexpr uint16_t kTagDateTimeOriginal = 0x9003;
constexpr uint16_t kTagDateTimeDigitized = 0x9004;
constexpr uint16_t kTagInteropIfd = 0xA005;
constexpr uint16_t kTagGpsVersion = 0x0000;
constexpr uint16_t kTagGpsLatRef = 0x0001;
constexpr uint16_t kTagGpsLat = 0x0002;
constexpr uint16_t kTagGpsLonRef = 0x0003;
constexpr uint16_t kTagGpsLon = 0x0004;
constexpr uint16_t kTagThumbOffset = 0x0201;
constexpr uint16_t kTagThumbLength = 0x0202;

void set_reason(std::string* reason, const char* text) {
    if (reason) *reason = text;
}

bool read_exact(int fd, void* dst, size_t len) {
    char* out = static_cast<char*>(dst);
    size_t off = 0;
    while (off < len) {
        const ssize_t n = ::read(fd, out + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        off += static_cast<size_t>(n);
    }
    return true;
}

bool write_all(int fd, const void* data, size_t len) {
    const char* bytes = static_cast<const char*>(data);
    size_t off = 0;
    while (off < len) {
        const ssize_t n = ::write(fd, bytes + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        off += static_cast<size_t>(n);
    }
    return true;
}

// Copies len bytes from in to out (SOS payload).
bool skip_copy(int in, int out, size_t len) {
    unsigned char chunk[16 * 1024];
    while (len > 0) {
        const size_t take = len < sizeof(chunk) ? len : sizeof(chunk);
        if (!read_exact(in, chunk, take)) return false;
        if (!write_all(out, chunk, take)) return false;
        len -= take;
    }
    return true;
}

uint16_t rd16(const unsigned char* p, bool be) {
    return be ? static_cast<uint16_t>((p[0] << 8) | p[1])
              : static_cast<uint16_t>((p[1] << 8) | p[0]);
}

uint32_t rd32(const unsigned char* p, bool be) {
    if (be) {
        return (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) |
               (static_cast<uint32_t>(p[2]) << 8) | static_cast<uint32_t>(p[3]);
    }
    return (static_cast<uint32_t>(p[3]) << 24) | (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[1]) << 8) | static_cast<uint32_t>(p[0]);
}

void put16(unsigned char* p, uint16_t v, bool be) {
    if (be) {
        p[0] = static_cast<unsigned char>(v >> 8);
        p[1] = static_cast<unsigned char>(v & 0xFF);
    } else {
        p[0] = static_cast<unsigned char>(v & 0xFF);
        p[1] = static_cast<unsigned char>(v >> 8);
    }
}

void put32(unsigned char* p, uint32_t v, bool be) {
    if (be) {
        p[0] = static_cast<unsigned char>(v >> 24);
        p[1] = static_cast<unsigned char>((v >> 16) & 0xFF);
        p[2] = static_cast<unsigned char>((v >> 8) & 0xFF);
        p[3] = static_cast<unsigned char>(v & 0xFF);
    } else {
        p[3] = static_cast<unsigned char>(v >> 24);
        p[2] = static_cast<unsigned char>((v >> 16) & 0xFF);
        p[1] = static_cast<unsigned char>((v >> 8) & 0xFF);
        p[0] = static_cast<unsigned char>(v & 0xFF);
    }
}

uint32_t type_size(uint16_t type) {
    switch (type) {
        case 1:  // BYTE
        case 2:  // ASCII
        case 6:  // SBYTE
        case 7:  // UNDEFINED
            return 1;
        case 3:  // SHORT
        case 8:  // SSHORT
            return 2;
        case 4:   // LONG
        case 9:   // SLONG
        case 11:  // FLOAT
            return 4;
        case 5:   // RATIONAL
        case 10:  // SRATIONAL
        case 12:  // DOUBLE
            return 8;
        default:
            return 0;
    }
}
// ---------------------------------------------------------------------------
// JPEG segment scanning: metadata segments before the first SOS, no seeks.

struct ScanOutcome {
    bool found = false;
    std::vector<unsigned char> exif_tiff;  // TIFF bytes (after "Exif\0\0")
    bool saw_sos = false;
};

bool scan_exif_segment(int fd, ScanOutcome* out, std::string* reason) {
    unsigned char head[2];
    if (!read_exact(fd, head, 2)) {
        set_reason(reason, "io");
        return false;
    }
    if (head[0] != 0xFF || head[1] != 0xD8) {
        set_reason(reason, "not_jpeg");
        return false;
    }
    for (int seg = 0; seg < kMaxSegments; ++seg) {
        unsigned char marker = 0;
        if (!read_exact(fd, &marker, 1)) {
            set_reason(reason, "io");
            return false;
        }
        if (marker != 0xFF) {
            set_reason(reason, "bad_jpeg");
            return false;
        }
        unsigned char code = 0;
        for (;;) {
            if (!read_exact(fd, &code, 1)) {
                set_reason(reason, "io");
                return false;
            }
            if (code != 0xFF) break;  // 0xFF is a fill byte
        }
        if (code == 0xD9) return true;  // EOI
        if (code == 0xDA) {             // SOS: metadata ends here
            out->saw_sos = true;
            return true;
        }
        if (code == 0x01 || (code >= 0xD0 && code <= 0xD7)) continue;  // no payload
        unsigned char len_bytes[2];
        if (!read_exact(fd, len_bytes, 2)) {
            set_reason(reason, "io");
            return false;
        }
        const size_t len = (static_cast<size_t>(len_bytes[0]) << 8) | len_bytes[1];
        if (len < 2) {
            set_reason(reason, "bad_jpeg");
            return false;
        }
        const size_t payload = len - 2;
        if (payload == 0) continue;
        if (payload > kMaxApp1Payload) {
            // A length field beyond the segment limit cannot be ours: stop
            // scanning metadata instead of reading the image data as segments.
            return true;
        }
        std::vector<unsigned char> buf(payload);
        if (!read_exact(fd, buf.data(), payload)) {
            set_reason(reason, "io");
            return false;
        }
        if (code == 0xE1 && !out->found && payload >= 6 && buf[0] == 'E' && buf[1] == 'x' &&
            buf[2] == 'i' && buf[3] == 'f' && buf[4] == 0 && buf[5] == 0) {
            out->found = true;
            out->exif_tiff.assign(buf.begin() + 6, buf.end());
        }
    }
    return true;
}

// ---------------------------------------------------------------------------
// TIFF IFD parsing

struct TiffEntry {
    uint16_t tag = 0;
    uint16_t type = 0;
    uint32_t count = 0;
    std::vector<unsigned char> data;  // exactly count * type_size bytes
};

bool parse_ifd(const std::vector<unsigned char>& tiff, uint32_t off, bool be,
               std::vector<TiffEntry>* out, uint32_t* next) {
    if (out == nullptr) return false;
    if (off < 8 || static_cast<uint64_t>(off) + 2 > tiff.size()) return false;
    const uint16_t count = rd16(&tiff[off], be);
    if (count > 4096) return false;
    uint64_t pos = static_cast<uint64_t>(off) + 2;
    if (pos + static_cast<uint64_t>(count) * 12 + 4 > tiff.size()) return false;
    for (uint16_t i = 0; i < count; ++i, pos += 12) {
        TiffEntry entry;
        entry.tag = rd16(&tiff[pos], be);
        entry.type = rd16(&tiff[pos + 2], be);
        entry.count = rd32(&tiff[pos + 4], be);
        const uint32_t unit = type_size(entry.type);
        if (unit == 0) return false;
        const uint64_t total = static_cast<uint64_t>(unit) * entry.count;
        if (total > kMaxTagValue) return false;
        if (total <= 4) {
            entry.data.assign(tiff.begin() + static_cast<std::ptrdiff_t>(pos + 8),
                              tiff.begin() + static_cast<std::ptrdiff_t>(pos + 8 + total));
        } else {
            const uint32_t data_off = rd32(&tiff[pos + 8], be);
            if (static_cast<uint64_t>(data_off) + total > tiff.size()) return false;
            entry.data.assign(tiff.begin() + data_off,
                              tiff.begin() + static_cast<std::ptrdiff_t>(data_off + total));
        }
        out->push_back(std::move(entry));
    }
    if (next) *next = rd32(&tiff[pos], be);
    return true;
}

struct ParsedExif {
    bool be = false;
    std::vector<TiffEntry> ifd0;
    std::vector<TiffEntry> exif;
    std::vector<TiffEntry> gps;
    std::vector<TiffEntry> ifd1;
    std::vector<unsigned char> thumb;
};

bool parse_exif(const std::vector<unsigned char>& tiff, ParsedExif* out) {
    if (tiff.size() < 8) return false;
    bool be = false;
    if (tiff[0] == 'I' && tiff[1] == 'I') {
        be = false;
    } else if (tiff[0] == 'M' && tiff[1] == 'M') {
        be = true;
    } else {
        return false;
    }
    if (rd16(&tiff[2], be) != 42) return false;
    uint32_t next = 0;
    if (!parse_ifd(tiff, rd32(&tiff[4], be), be, &out->ifd0, &next)) return false;
    uint32_t ignored_next = 0;
    for (const TiffEntry& entry : out->ifd0) {
        if (entry.tag == kTagExifIfd && entry.data.size() >= 4) {
            if (!parse_ifd(tiff, rd32(entry.data.data(), be), be, &out->exif, &ignored_next)) {
                return false;
            }
        } else if (entry.tag == kTagGpsIfd && entry.data.size() >= 4) {
            if (!parse_ifd(tiff, rd32(entry.data.data(), be), be, &out->gps, &ignored_next)) {
                return false;
            }
        }
    }
    if (next != 0) {
        std::vector<TiffEntry> chain;
        if (!parse_ifd(tiff, next, be, &chain, &ignored_next)) return false;
        bool looks_gps = false;
        for (const TiffEntry& e : chain) {
            if (e.tag >= 0x0001 && e.tag <= 0x001F) { looks_gps = true; break; }
        }
        if (looks_gps && out->gps.empty()) {
            out->gps = std::move(chain);
        } else {
            out->ifd1 = std::move(chain);
        }
    }
    uint32_t thumb_off = 0;
    uint32_t thumb_len = 0;
    for (const TiffEntry& entry : out->ifd1) {
        if (entry.tag == kTagThumbOffset && entry.data.size() >= 4) {
            thumb_off = rd32(entry.data.data(), be);
        } else if (entry.tag == kTagThumbLength && entry.data.size() >= 4) {
            thumb_len = rd32(entry.data.data(), be);
        }
    }
    if (thumb_off != 0 && thumb_len > 0 &&
        static_cast<uint64_t>(thumb_off) + thumb_len <= tiff.size()) {
        out->thumb.assign(tiff.begin() + thumb_off,
                          tiff.begin() + static_cast<std::ptrdiff_t>(thumb_off + thumb_len));
    }
    out->be = be;
    return true;
}
// ---------------------------------------------------------------------------
// Field extraction

std::string ascii_from(const std::vector<unsigned char>& data) {
    std::string text;
    text.reserve(data.size());
    for (unsigned char c : data) {
        if (c == 0) break;
        text.push_back(static_cast<char>(c));
    }
    return text;
}

bool rational_triplet(const std::vector<unsigned char>& data, bool be, double* value) {
    if (data.size() < 24) return false;
    double parts[3] = {0, 0, 0};
    for (int i = 0; i < 3; ++i) {
        const uint32_t num = rd32(&data[static_cast<size_t>(i) * 8], be);
        const uint32_t den = rd32(&data[static_cast<size_t>(i) * 8 + 4], be);
        if (den == 0) return false;
        parts[i] = static_cast<double>(num) / static_cast<double>(den);
    }
    *value = parts[0] + parts[1] / 60.0 + parts[2] / 3600.0;
    return true;
}

void fields_from_parsed(const ParsedExif& parsed, ExifFields* fields) {
    for (const TiffEntry& entry : parsed.ifd0) {
        switch (entry.tag) {
            case kTagOrientation:
                if (entry.type == 3 && entry.data.size() >= 2) {
                    const int value = rd16(entry.data.data(), parsed.be);
                    if (value >= 1 && value <= 8) {
                        fields->has_orientation = true;
                        fields->orientation = value;
                    }
                }
                break;
            case kTagMake:
                if (entry.type == 2) {
                    fields->make = ascii_from(entry.data);
                    fields->has_make = !fields->make.empty();
                }
                break;
            case kTagModel:
                if (entry.type == 2) {
                    fields->model = ascii_from(entry.data);
                    fields->has_model = !fields->model.empty();
                }
                break;
            case kTagDateTime:
                if (entry.type == 2) {
                    int64_t seconds = 0;
                    if (exif_parse_datetime(ascii_from(entry.data), &seconds)) {
                        fields->has_date_modified = true;
                        fields->date_modified = seconds;
                    }
                }
                break;
            default:
                break;
        }
    }
    for (const TiffEntry& entry : parsed.exif) {
        if (entry.tag == kTagDateTimeOriginal && entry.type == 2) {
            int64_t seconds = 0;
            if (exif_parse_datetime(ascii_from(entry.data), &seconds)) {
                fields->has_date_taken = true;
                fields->date_taken = seconds;
            }
        }
    }
    double lat_value = 0.0;
    double lon_value = 0.0;
    char lat_ref = 0;
    char lon_ref = 0;
    bool have_lat = false;
    bool have_lon = false;
    for (const TiffEntry& entry : parsed.gps) {
        switch (entry.tag) {
            case kTagGpsLatRef:
                if (entry.type == 2 && !entry.data.empty()) {
                    lat_ref = static_cast<char>(entry.data[0]);
                }
                break;
            case kTagGpsLonRef:
                if (entry.type == 2 && !entry.data.empty()) {
                    lon_ref = static_cast<char>(entry.data[0]);
                }
                break;
            case kTagGpsLat:
                have_lat = entry.type == 5 && rational_triplet(entry.data, parsed.be, &lat_value);
                break;
            case kTagGpsLon:
                have_lon = entry.type == 5 && rational_triplet(entry.data, parsed.be, &lon_value);
                break;
            default:
                break;
        }
    }
    if (have_lat && have_lon) {
        const double lat = lat_ref == 'S' ? -lat_value : lat_value;
        const double lon = lon_ref == 'W' ? -lon_value : lon_value;
        if (lat >= -90.0 && lat <= 90.0 && lon >= -180.0 && lon <= 180.0 &&
            !(lat == 0.0 && lon == 0.0)) {
            fields->has_gps = true;
            fields->gps_lat = lat;
            fields->gps_lon = lon;
        }
    }
}

// ---------------------------------------------------------------------------
// TIFF building

struct OutEntry {
    uint16_t tag = 0;
    uint16_t type = 0;
    uint32_t count = 0;
    std::vector<unsigned char> data;
    uint32_t data_off = 0;
};

OutEntry make_entry(uint16_t tag, uint16_t type, std::vector<unsigned char> data) {
    OutEntry entry;
    entry.tag = tag;
    entry.type = type;
    const uint32_t unit = type_size(type);
    entry.data = std::move(data);
    entry.count = unit == 0 ? 0 : static_cast<uint32_t>(entry.data.size() / unit);
    return entry;
}

void drop_tags(std::vector<TiffEntry>* list, std::initializer_list<uint16_t> tags) {
    if (list == nullptr) return;
    list->erase(std::remove_if(list->begin(), list->end(),
                               [&tags](const TiffEntry& entry) {
                                   for (uint16_t tag : tags) {
                                       if (entry.tag == tag) return true;
                                   }
                                   return false;
                               }),
                list->end());
}

void drop_out_tags(std::vector<OutEntry>* list, std::initializer_list<uint16_t> tags) {
    if (list == nullptr) return;
    list->erase(std::remove_if(list->begin(), list->end(),
                               [&tags](const OutEntry& entry) {
                                   for (uint16_t tag : tags) {
                                       if (entry.tag == tag) return true;
                                   }
                                   return false;
                               }),
                list->end());
}

bool validate_gps(double lat, double lon) {
    return lat >= -90.0 && lat <= 90.0 && lon >= -180.0 && lon <= 180.0 &&
           !(lat == 0.0 && lon == 0.0);
}

std::vector<unsigned char> gps_rationals(double value, bool be) {
    const double abs_value = value < 0 ? -value : value;
    uint32_t degrees = static_cast<uint32_t>(abs_value);
    const double rest = (abs_value - degrees) * 60.0;
    uint32_t minutes = static_cast<uint32_t>(rest);
    double seconds = (rest - minutes) * 60.0;
    if (seconds < 0) seconds = 0;
    // 1/10000 second is more precision than any consumer needs and keeps the
    // unsigned 32-bit numerator small.
    uint32_t sec_num = static_cast<uint32_t>(seconds * 10000.0 + 0.5);
    const uint32_t max_sec = 60u * 10000u;
    if (sec_num > max_sec) sec_num = max_sec;
    std::vector<unsigned char> out(24, 0);
    put32(&out[0], degrees, be);
    put32(&out[4], 1, be);
    put32(&out[8], minutes, be);
    put32(&out[12], 1, be);
    put32(&out[16], sec_num, be);
    put32(&out[20], 10000, be);
    return out;
}

uint32_t ifd_bytes(size_t entries) { return static_cast<uint32_t>(2 + entries * 12 + 4); }
bool serialize_tiff(bool be, std::vector<OutEntry> ifd0, std::vector<OutEntry> exif_ifd,
                    std::vector<OutEntry> gps_ifd, std::vector<OutEntry> ifd1,
                    const std::vector<unsigned char>& thumb, std::vector<unsigned char>* out,
                    std::string* reason) {
    auto by_tag = [](const OutEntry& a, const OutEntry& b) { return a.tag < b.tag; };
    std::sort(ifd0.begin(), ifd0.end(), by_tag);
    std::sort(exif_ifd.begin(), exif_ifd.end(), by_tag);
    std::sort(gps_ifd.begin(), gps_ifd.end(), by_tag);
    std::sort(ifd1.begin(), ifd1.end(), by_tag);

    // Sub-IFD pointers are added last so the counts include them.
    if (!exif_ifd.empty()) {
        ifd0.push_back(make_entry(kTagExifIfd, 4, std::vector<unsigned char>(4, 0)));
    }
    if (!gps_ifd.empty()) {
        ifd0.push_back(make_entry(kTagGpsIfd, 4, std::vector<unsigned char>(4, 0)));
    }
    std::sort(ifd0.begin(), ifd0.end(), by_tag);

    if (!thumb.empty()) {
        drop_out_tags(&ifd1, {kTagThumbOffset, kTagThumbLength});
        ifd1.push_back(make_entry(kTagThumbOffset, 4, std::vector<unsigned char>(4, 0)));
        std::vector<unsigned char> len_bytes(4, 0);
        put32(len_bytes.data(), static_cast<uint32_t>(thumb.size()), be);
        ifd1.push_back(make_entry(kTagThumbLength, 4, len_bytes));
        std::sort(ifd1.begin(), ifd1.end(), by_tag);
    } else {
        drop_out_tags(&ifd1, {kTagThumbOffset, kTagThumbLength});
        ifd1.clear();
    }

    const uint32_t ifd0_off = 8;
    const uint32_t exif_off = ifd0_off + ifd_bytes(ifd0.size());
    const uint32_t gps_off = exif_off + ifd_bytes(exif_ifd.size());
    const uint32_t ifd1_off = gps_off + ifd_bytes(gps_ifd.size());
    uint64_t cursor = static_cast<uint64_t>(ifd1_off) + (ifd1.empty() ? 0 : ifd_bytes(ifd1.size()));

    // Allocate external value offsets in entry order (the layout is sequential).
    auto allocate = [&](std::vector<OutEntry>* list) {
        for (OutEntry& entry : *list) {
            if (entry.tag == kTagExifIfd || entry.tag == kTagGpsIfd) continue;
            if (entry.tag == kTagThumbOffset) continue;
            if (entry.data.size() > 4) {
                cursor = (cursor + 3) & ~static_cast<uint64_t>(3);
                entry.data_off = static_cast<uint32_t>(cursor);
                cursor += entry.data.size();
            }
        }
    };
    allocate(&ifd0);
    allocate(&exif_ifd);
    allocate(&gps_ifd);
    allocate(&ifd1);
    uint32_t thumb_off = 0;
    if (!thumb.empty()) {
        cursor = (cursor + 3) & ~static_cast<uint64_t>(3);
        thumb_off = static_cast<uint32_t>(cursor);
        cursor += thumb.size();
    }
    if (cursor > kMaxTiffBytes) {
        set_reason(reason, "exif_too_large");
        return false;
    }

    std::vector<unsigned char> buf(static_cast<size_t>(cursor), 0);
    if (be) {
        buf[0] = 'M';
        buf[1] = 'M';
    } else {
        buf[0] = 'I';
        buf[1] = 'I';
    }
    put16(&buf[2], 42, be);
    put32(&buf[4], ifd0_off, be);

    auto write_ifd = [&](uint32_t off, std::vector<OutEntry>& list, uint32_t next_off) {
        put16(&buf[off], static_cast<uint16_t>(list.size()), be);
        size_t pos = off + 2;
        for (OutEntry& entry : list) {
            put16(&buf[pos], entry.tag, be);
            put16(&buf[pos + 2], entry.type, be);
            put32(&buf[pos + 4], entry.count, be);
            if (entry.tag == kTagExifIfd) {
                put32(&buf[pos + 8], exif_off, be);
            } else if (entry.tag == kTagGpsIfd) {
                put32(&buf[pos + 8], gps_off, be);
            } else if (entry.tag == kTagThumbOffset) {
                put32(&buf[pos + 8], thumb_off, be);
            } else if (entry.data.size() <= 4) {
                if (!entry.data.empty()) {
                    std::memcpy(&buf[pos + 8], entry.data.data(), entry.data.size());
                }
            } else {
                put32(&buf[pos + 8], entry.data_off, be);
            }
            pos += 12;
        }
        put32(&buf[pos], next_off, be);
    };
    write_ifd(ifd0_off, ifd0, ifd1.empty() ? 0 : ifd1_off);
    write_ifd(exif_off, exif_ifd, 0);
    write_ifd(gps_off, gps_ifd, 0);
    if (!ifd1.empty()) write_ifd(ifd1_off, ifd1, 0);

    auto copy_values = [&](std::vector<OutEntry>& list) {
        for (OutEntry& entry : list) {
            if (entry.data.size() > 4 && entry.data_off != 0) {
                std::memcpy(&buf[entry.data_off], entry.data.data(), entry.data.size());
            }
        }
    };
    copy_values(ifd0);
    copy_values(exif_ifd);
    copy_values(gps_ifd);
    copy_values(ifd1);
    if (!thumb.empty()) {
        std::memcpy(&buf[thumb_off], thumb.data(), thumb.size());
    }
    *out = std::move(buf);
    return true;
}

bool build_payload(const ParsedExif* base, const ExifFields& fields,
                   std::vector<unsigned char>* payload, std::string* reason) {
    const bool be = base != nullptr && base->be;
    std::vector<TiffEntry> base_ifd0;
    std::vector<TiffEntry> base_exif;
    std::vector<TiffEntry> base_gps;
    if (base != nullptr) {
        base_ifd0 = base->ifd0;
        base_exif = base->exif;
        base_gps = base->gps;
        drop_tags(&base_ifd0, {kTagExifIfd, kTagGpsIfd, kTagOrientation, kTagMake, kTagModel,
                               kTagDateTime});
        drop_tags(&base_exif, {kTagDateTimeOriginal, kTagInteropIfd});
        drop_tags(&base_gps,
                  {kTagGpsVersion, kTagGpsLatRef, kTagGpsLat, kTagGpsLonRef, kTagGpsLon});
    }

    std::vector<OutEntry> out_ifd0;
    std::vector<OutEntry> out_exif;
    std::vector<OutEntry> out_gps;
    for (const TiffEntry& entry : base_ifd0) {
        out_ifd0.push_back(make_entry(entry.tag, entry.type, entry.data));
    }
    for (const TiffEntry& entry : base_exif) {
        out_exif.push_back(make_entry(entry.tag, entry.type, entry.data));
    }
    for (const TiffEntry& entry : base_gps) {
        out_gps.push_back(make_entry(entry.tag, entry.type, entry.data));
    }

    if (fields.has_orientation) {
        if (fields.orientation < 1 || fields.orientation > 8) {
            set_reason(reason, "bad_exif");
            return false;
        }
        std::vector<unsigned char> value(2, 0);
        put16(value.data(), static_cast<uint16_t>(fields.orientation), be);
        out_ifd0.push_back(make_entry(kTagOrientation, 3, value));
    }
    auto add_ascii = [&](std::vector<OutEntry>* list, uint16_t tag, const std::string& text) {
        std::vector<unsigned char> value(text.begin(), text.end());
        value.push_back(0);
        drop_out_tags(list, {tag});
        list->push_back(make_entry(tag, 2, value));
    };
    if (fields.has_make) add_ascii(&out_ifd0, kTagMake, fields.make);
    if (fields.has_model) add_ascii(&out_ifd0, kTagModel, fields.model);
    if (fields.has_date_modified) {
        add_ascii(&out_ifd0, kTagDateTime, exif_format_datetime(fields.date_modified));
    }
    if (fields.has_date_taken) {
        add_ascii(&out_exif, kTagDateTimeOriginal, exif_format_datetime(fields.date_taken));
        add_ascii(&out_exif, kTagDateTimeDigitized, exif_format_datetime(fields.date_taken));
    }
    if (!out_exif.empty()) {
        bool has_version = false;
        for (const OutEntry& entry : out_exif) {
            if (entry.tag == 0x9000) has_version = true;
        }
        if (!has_version) {
            out_exif.push_back(
                make_entry(0x9000, 7, std::vector<unsigned char>{'0', '2', '3', '1'}));
        }
    }
    if (fields.has_gps) {
        if (!validate_gps(fields.gps_lat, fields.gps_lon)) {
            set_reason(reason, "bad_exif");
            return false;
        }
        out_gps.push_back(make_entry(kTagGpsVersion, 1, std::vector<unsigned char>{2, 3, 0, 0}));
        const char lat_ref = fields.gps_lat < 0 ? 'S' : 'N';
        const char lon_ref = fields.gps_lon < 0 ? 'W' : 'E';
        out_gps.push_back(make_entry(kTagGpsLatRef, 2,
                                     std::vector<unsigned char>{
                                         static_cast<unsigned char>(lat_ref), 0}));
        out_gps.push_back(make_entry(kTagGpsLonRef, 2,
                                     std::vector<unsigned char>{
                                         static_cast<unsigned char>(lon_ref), 0}));
        out_gps.push_back(make_entry(kTagGpsLat, 5, gps_rationals(fields.gps_lat, be)));
        out_gps.push_back(make_entry(kTagGpsLon, 5, gps_rationals(fields.gps_lon, be)));
    }

    std::vector<unsigned char> tiff;
    std::vector<unsigned char> thumb;
    if (base != nullptr) thumb = base->thumb;
    if (!serialize_tiff(be, std::move(out_ifd0), std::move(out_exif), std::move(out_gps), {},
                        thumb, &tiff, reason)) {
        return false;
    }
    payload->clear();
    const char exif_header[6] = {'E', 'x', 'i', 'f', 0, 0};
    payload->insert(payload->end(), exif_header, exif_header + 6);
    payload->insert(payload->end(), tiff.begin(), tiff.end());
    return true;
}

bool any_field(const ExifFields& fields) {
    return fields.has_date_taken || fields.has_gps || fields.has_orientation || fields.has_make ||
           fields.has_model || fields.has_date_modified;
}
// One JPEG metadata set: the EXIF APP1 payload plus every ICC APP2 payload.
struct MetadataSegments {
    bool have_exif = false;
    std::vector<unsigned char> exif;              // APP1 payload incl "Exif\0\0"
    std::vector<std::vector<unsigned char>> icc;  // APP2 payloads incl "ICC_PROFILE\0"
};

bool is_exif_payload(const std::vector<unsigned char>& buf) {
    return buf.size() >= 6 && buf[0] == 'E' && buf[1] == 'x' && buf[2] == 'i' && buf[3] == 'f' &&
           buf[4] == 0 && buf[5] == 0;
}

bool is_icc_payload(const std::vector<unsigned char>& buf) {
    static const unsigned char kIcc[12] = {'I', 'C', 'C', '_', 'P', 'R', 'O',
                                           'F', 'I', 'L', 'E', 0};
    return buf.size() >= 12 && std::memcmp(buf.data(), kIcc, 12) == 0;
}

// Copies src to dst, replacing (or inserting) the metadata segments in meta and
// keeping every other segment of src - APP0/JFIF, XMP, DQT/DHT/SOF, SOS and the
// entropy-coded stream - byte for byte. The preview's pixels are untouched.
bool copy_jpeg_with_metadata(const std::string& src_path, const std::string& dst_path,
                             const MetadataSegments& meta, size_t* icc_written,
                             std::string* reason) {
    const int in = ::open(src_path.c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
    if (in < 0) {
        set_reason(reason, "io");
        return false;
    }
    const int out =
        ::open(dst_path.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_BINARY, 0600);
    if (out < 0) {
        ::close(in);
        set_reason(reason, "io");
        return false;
    }
    struct stat src_st {};
    if (fstat(in, &src_st) == 0) {
#ifndef _WIN32
        fchmod(out, src_st.st_mode & 07777);
#endif
    }
    bool ok = true;
    bool emitted = false;
    size_t icc_count = 0;
    auto emit_segment = [&](unsigned char marker, const std::vector<unsigned char>& payload) {
        if (!ok) return;
        if (payload.size() + 2 > 65535) {
            ok = false;
            set_reason(reason, "exif_too_large");
            return;
        }
        unsigned char segment[4];
        segment[0] = 0xFF;
        segment[1] = marker;
        const size_t len = payload.size() + 2;
        segment[2] = static_cast<unsigned char>(len >> 8);
        segment[3] = static_cast<unsigned char>(len & 0xFF);
        if (!write_all(out, segment, 4) ||
            (!payload.empty() && !write_all(out, payload.data(), payload.size()))) {
            ok = false;
        }
    };
    auto emit_exif = [&]() {
        if (emitted) return;
        emitted = true;
        if (meta.have_exif) emit_segment(0xE1, meta.exif);
        for (const std::vector<unsigned char>& icc : meta.icc) {
            emit_segment(0xE2, icc);
            ++icc_count;
        }
    };
    unsigned char head[2];
    if (!read_exact(in, head, 2) || head[0] != 0xFF || head[1] != 0xD8) {
        ok = false;
        set_reason(reason, "not_jpeg");
    }
    if (ok && !write_all(out, head, 2)) ok = false;
    for (int seg = 0; ok && seg < kMaxSegments; ++seg) {
        unsigned char marker = 0;
        if (!read_exact(in, &marker, 1)) break;  // truncated tail: stop cleanly
        if (marker != 0xFF) {
            ok = false;
            set_reason(reason, "bad_jpeg");
            break;
        }
        unsigned char code = 0;
        for (;;) {
            if (!read_exact(in, &code, 1)) {
                ok = false;
                set_reason(reason, "io");
                break;
            }
            if (code != 0xFF) break;
        }
        if (!ok) break;
        if (code == 0xD9) {
            emit_exif();
            const unsigned char tail[2] = {0xFF, 0xD9};
            if (!write_all(out, tail, 2)) ok = false;
            break;
        }
        if (code == 0x01 || (code >= 0xD0 && code <= 0xD7)) {
            const unsigned char pair[2] = {0xFF, code};
            if (!write_all(out, pair, 2)) ok = false;
            continue;
        }
        unsigned char lb[2];
        if (!read_exact(in, lb, 2)) {
            ok = false;
            set_reason(reason, "io");
            break;
        }
        if (code == 0xDA) {  // SOS: the EXIF segment belongs before image data
            emit_exif();
            const unsigned char pair[2] = {0xFF, code};
            if (!write_all(out, pair, 2) || !write_all(out, lb, 2)) ok = false;
            const size_t len = (static_cast<size_t>(lb[0]) << 8) | lb[1];
            if (ok && len >= 2 && !skip_copy(in, out, len - 2)) ok = false;
            unsigned char chunk[64 * 1024];
            while (ok) {
                const ssize_t n = ::read(in, chunk, sizeof(chunk));
                if (n < 0) {
                    if (errno == EINTR) continue;
                    ok = false;
                    break;
                }
                if (n == 0) break;
                if (!write_all(out, chunk, static_cast<size_t>(n))) {
                    ok = false;
                    break;
                }
            }
            break;
        }
        const size_t len = (static_cast<size_t>(lb[0]) << 8) | lb[1];
        if (len < 2) {
            ok = false;
            set_reason(reason, "bad_jpeg");
            break;
        }
        const size_t payload = len - 2;
        if (payload > kMaxApp1Payload) {
            ok = false;
            set_reason(reason, "bad_jpeg");
            break;
        }
        std::vector<unsigned char> buf(payload);
        if (payload > 0 && !read_exact(in, buf.data(), payload)) {
            ok = false;
            set_reason(reason, "io");
            break;
        }
        // t16 F7: only replace the source EXIF/ICC segments when replacement
        // bytes are actually supplied. With an empty meta.icc, the source APP2
        // ICC sequence must pass through byte-for-byte (same rule as Java
        // JpegExifWriter: "ICC 等段字节保持不变"); skipping it loses the profile.
        if ((code == 0xE1 && is_exif_payload(buf)) ||
            (code == 0xE2 && is_icc_payload(buf) && !meta.icc.empty())) {
            emit_exif();
            continue;
        }
        if (!emitted && code != 0xE0) {
            // Insert right after SOI (or after APP0/JFIF when present).
            emit_exif();
        }
        const unsigned char pair[2] = {0xFF, code};
        if (!write_all(out, pair, 2) || !write_all(out, lb, 2) ||
            (payload > 0 && !write_all(out, buf.data(), payload))) {
            ok = false;
            break;
        }
        if (code == 0xE0 && !emitted) emit_exif();
    }
    if (!emitted && ok) emit_exif();
    if (icc_written) *icc_written = icc_count;
#ifndef _WIN32
    if (ok && ::fsync(out) != 0) ok = false;
#else
    if (ok && _commit(out) != 0) ok = false;
#endif
    ::close(in);
    if (::close(out) != 0) ok = false;
    if (!ok) {
        ::unlink(dst_path.c_str());
        if (reason && reason->empty()) set_reason(reason, "io");
        return false;
    }
    return true;
}

bool copy_jpeg_with_exif(const std::string& src_path, const std::string& dst_path,
                         const std::vector<unsigned char>& exif_payload, std::string* reason) {
    MetadataSegments meta;
    meta.have_exif = true;
    meta.exif = exif_payload;
    return copy_jpeg_with_metadata(src_path, dst_path, meta, nullptr, reason);
}

// Reads the EXIF APP1 + ICC APP2 segments out of a JPEG, stopping cleanly at the
// entropy-coded stream. A non-JPEG fails with reason "not_jpeg".
bool collect_metadata_segments(const std::string& path, MetadataSegments* out,
                               std::string* reason) {
    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
    if (fd < 0) {
        set_reason(reason, "io");
        return false;
    }
    unsigned char head[2];
    if (!read_exact(fd, head, 2) || head[0] != 0xFF || head[1] != 0xD8) {
        ::close(fd);
        set_reason(reason, "not_jpeg");
        return false;
    }
    bool ok = true;
    for (int seg = 0; ok && seg < kMaxSegments; ++seg) {
        unsigned char marker = 0;
        if (!read_exact(fd, &marker, 1)) break;  // truncated tail: nothing left to read
        if (marker != 0xFF) {
            ok = false;
            set_reason(reason, "bad_jpeg");
            break;
        }
        unsigned char code = 0;
        for (;;) {
            if (!read_exact(fd, &code, 1)) {
                ok = false;
                set_reason(reason, "io");
                break;
            }
            if (code != 0xFF) break;
        }
        if (!ok) break;
        if (code == 0xD9 || code == 0xDA) break;
        if (code == 0x01 || (code >= 0xD0 && code <= 0xD7)) continue;
        unsigned char lb[2];
        if (!read_exact(fd, lb, 2)) {
            ok = false;
            set_reason(reason, "io");
            break;
        }
        const size_t len = (static_cast<size_t>(lb[0]) << 8) | lb[1];
        if (len < 2) {
            ok = false;
            set_reason(reason, "bad_jpeg");
            break;
        }
        const size_t payload = len - 2;
        if (payload > kMaxApp1Payload) {
            ok = false;
            set_reason(reason, "bad_jpeg");
            break;
        }
        std::vector<unsigned char> buf(payload);
        if (payload > 0 && !read_exact(fd, buf.data(), payload)) {
            ok = false;
            set_reason(reason, "io");
            break;
        }
        if (code == 0xE1 && is_exif_payload(buf)) {
            if (!out->have_exif) {
                out->have_exif = true;
                out->exif = std::move(buf);
            }
        } else if (code == 0xE2 && is_icc_payload(buf)) {
            if (out->icc.size() < 16) out->icc.push_back(std::move(buf));
        }
    }
    ::close(fd);
    return ok;
}

}  // namespace

bool exif_is_jpeg_bytes(const void* data, size_t len) {
    if (data == nullptr || len < 2) return false;
    const unsigned char* bytes = static_cast<const unsigned char*>(data);
    return bytes[0] == 0xFF && bytes[1] == 0xD8;
}

bool exif_is_jpeg(const std::string& path) {
    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
    if (fd < 0) return false;
    unsigned char head[2] = {};
    const bool ok = read_exact(fd, head, 2) && exif_is_jpeg_bytes(head, 2);
    ::close(fd);
    return ok;
}

bool exif_jpeg_name(const std::string& path) {
    const size_t dot = path.rfind('.');
    if (dot == std::string::npos) return false;
    std::string ext = path.substr(dot + 1);
    for (char& c : ext) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return ext == "jpg" || ext == "jpeg" || ext == "jpe";
}

bool exif_stat_file(const std::string& path, int64_t* size, int64_t* mtime) {
    struct stat st {};
    if (stat(path.c_str(), &st) != 0) return false;
    if (!S_ISREG(st.st_mode)) return false;
    if (size) *size = static_cast<int64_t>(st.st_size);
    if (mtime) *mtime = static_cast<int64_t>(st.st_mtime);
    return true;
}
bool exif_read_fields(const std::string& path, ExifFields* out, std::string* reason) {
    if (out == nullptr) {
        set_reason(reason, "io");
        return false;
    }
    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
    if (fd < 0) {
        set_reason(reason, "io");
        return false;
    }
    ScanOutcome scan;
    const bool scanned = scan_exif_segment(fd, &scan, reason);
    ::close(fd);
    if (!scanned) return false;
    if (!scan.found) {
        set_reason(reason, "no_exif");
        return false;
    }
    ParsedExif parsed;
    if (!parse_exif(scan.exif_tiff, &parsed)) {
        set_reason(reason, "bad_exif");
        return false;
    }
    fields_from_parsed(parsed, out);
    return true;
}

bool exif_write_fields(const std::string& path, const ExifFields& fields, std::string* reason) {
    if (!any_field(fields)) {
        set_reason(reason, "nothing");
        return true;
    }
    if (!exif_jpeg_name(path)) {
        set_reason(reason, "not_jpeg");
        return false;
    }
    // First pass: locate the existing EXIF APP1 (if any) and rebuild its TIFF.
    ScanOutcome scan;
    {
        const int in = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
        if (in < 0) {
            set_reason(reason, "io");
            return false;
        }
        std::string scan_reason;
        const bool scanned = scan_exif_segment(in, &scan, &scan_reason);
        ::close(in);
        if (!scanned) {
            set_reason(reason, scan_reason.empty() ? "io" : scan_reason.c_str());
            return false;
        }
    }
    ParsedExif parsed;
    const bool have_base = scan.found && parse_exif(scan.exif_tiff, &parsed);
    if (scan.found && !have_base) {
        // Rebuilding a file whose EXIF we cannot parse would drop the user's
        // metadata: leave the file alone instead.
        set_reason(reason, "bad_exif");
        return false;
    }
    std::vector<unsigned char> payload;
    if (!build_payload(have_base ? &parsed : nullptr, fields, &payload, reason)) return false;
#ifdef _WIN32
    const long pid = static_cast<long>(_getpid());
#else
    const long pid = static_cast<long>(getpid());
#endif
    const std::string tmp = path + ".exif-" + std::to_string(pid);
    ::unlink(tmp.c_str());
    if (!copy_jpeg_with_exif(path, tmp, payload, reason)) {
        ::unlink(tmp.c_str());
        if (reason && reason->empty()) set_reason(reason, "io");
        return false;
    }
#ifdef _WIN32
    if (!MoveFileExA(tmp.c_str(), path.c_str(), MOVEFILE_REPLACE_EXISTING)) {
        ::unlink(tmp.c_str());
        set_reason(reason, "rename");
        return false;
    }
#else
    if (::rename(tmp.c_str(), path.c_str()) != 0) {
        ::unlink(tmp.c_str());
        set_reason(reason, "rename");
        return false;
    }
#endif
    if (reason) reason->clear();
    return true;
}

bool exif_set_mtime_ms(const std::string& path, int64_t unix_ms, std::string* reason) {
    if (unix_ms <= 0 || unix_ms > 253402300799999LL) {
        set_reason(reason, "invalid_time");
        return false;
    }
#ifdef _WIN32
    HANDLE file = CreateFileA(path.c_str(), FILE_WRITE_ATTRIBUTES, FILE_SHARE_READ | FILE_SHARE_WRITE,
                              nullptr, OPEN_EXISTING, FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
    if (file != INVALID_HANDLE_VALUE) {
        ULARGE_INTEGER ticks;
        ticks.QuadPart = (unix_ms + 11644473600000LL) * 10000ULL;
        FILETIME mt{ticks.LowPart, ticks.HighPart};
        const BOOL ok = SetFileTime(file, nullptr, nullptr, &mt);
        CloseHandle(file);
        if (ok) return true;
    }
#else
    struct timespec times[2] = {};
    times[0].tv_nsec = UTIME_OMIT;
    times[1].tv_sec = static_cast<time_t>(unix_ms / 1000);
    times[1].tv_nsec = static_cast<long>((unix_ms % 1000) * 1000000);
    if (utimensat(AT_FDCWD, path.c_str(), times, AT_SYMLINK_NOFOLLOW) == 0) return true;
#endif
    set_reason(reason, "io");
    return false;
}

bool exif_set_mtime(const std::string& path, int64_t unix_seconds, std::string* reason) {
#ifdef _WIN32
    struct __utimbuf64 times {};
    times.actime = static_cast<__time64_t>(unix_seconds);
    times.modtime = static_cast<__time64_t>(unix_seconds);
    if (_utime64(path.c_str(), &times) != 0) {
        set_reason(reason, "io");
        return false;
    }
#else
    struct timespec times[2] = {};
    times[0].tv_sec = static_cast<time_t>(unix_seconds);
    times[1].tv_sec = static_cast<time_t>(unix_seconds);
    if (utimensat(AT_FDCWD, path.c_str(), times, AT_SYMLINK_NOFOLLOW) != 0) {
        set_reason(reason, "io");
        return false;
    }
#endif
    return true;
}

bool exif_copy_metadata(const std::string& from, const std::string& to_path, int* icc_segments,
                        std::string* reason) {
    if (icc_segments) *icc_segments = 0;
    if (!exif_jpeg_name(to_path) && !exif_is_jpeg(to_path)) {
        set_reason(reason, "not_jpeg");
        return false;
    }
    MetadataSegments meta;
    std::string why;
    if (!collect_metadata_segments(from, &meta, &why)) {
        set_reason(reason, why.empty() ? "io" : why.c_str());
        return false;
    }
    if (!meta.have_exif && meta.icc.empty()) {
        set_reason(reason, "no_metadata");
        return false;
    }
#ifdef _WIN32
    const long pid = static_cast<long>(_getpid());
#else
    const long pid = static_cast<long>(getpid());
#endif
    const std::string tmp = to_path + ".mgs-md-" + std::to_string(pid);
    ::unlink(tmp.c_str());
    size_t icc = 0;
    if (!copy_jpeg_with_metadata(to_path, tmp, meta, &icc, reason)) {
        ::unlink(tmp.c_str());
        if (reason && reason->empty()) set_reason(reason, "io");
        return false;
    }
#ifdef _WIN32
    if (!MoveFileExA(tmp.c_str(), to_path.c_str(), MOVEFILE_REPLACE_EXISTING)) {
        ::unlink(tmp.c_str());
        set_reason(reason, "rename");
        return false;
    }
#else
    if (::rename(tmp.c_str(), to_path.c_str()) != 0) {
        ::unlink(tmp.c_str());
        set_reason(reason, "rename");
        return false;
    }
#endif
    if (icc_segments) *icc_segments = static_cast<int>(icc);
    if (reason) reason->clear();
    return true;
}

std::string exif_format_datetime(int64_t unix_seconds) {
    const time_t stamp = static_cast<time_t>(unix_seconds);
    struct tm parts {};
#ifdef _WIN32
    localtime_s(&parts, &stamp);
#else
    localtime_r(&stamp, &parts);
#endif
    char buf[32] = {};
    std::snprintf(buf, sizeof(buf), "%04d:%02d:%02d %02d:%02d:%02d", parts.tm_year + 1900,
                  parts.tm_mon + 1, parts.tm_mday, parts.tm_hour, parts.tm_min, parts.tm_sec);
    return std::string(buf);
}

bool exif_parse_datetime(const std::string& text, int64_t* unix_seconds) {
    if (text.size() < 19 || unix_seconds == nullptr) return false;
    int year = 0;
    int month = 0;
    int day = 0;
    int hour = 0;
    int minute = 0;
    int second = 0;
    if (std::sscanf(text.c_str(), "%4d:%2d:%2d %2d:%2d:%2d", &year, &month, &day, &hour, &minute,
                    &second) != 6) {
        return false;
    }
    if (year < 1970 || year > 2200 || month < 1 || month > 12 || day < 1 || day > 31 || hour < 0 ||
        hour > 23 || minute < 0 || minute > 59 || second < 0 || second > 60) {
        return false;
    }
    struct tm parts {};
    parts.tm_year = year - 1900;
    parts.tm_mon = month - 1;
    parts.tm_mday = day;
    parts.tm_hour = hour;
    parts.tm_min = minute;
    parts.tm_sec = second;
    parts.tm_isdst = -1;
    const time_t stamp = std::mktime(&parts);
    if (stamp == static_cast<time_t>(-1)) return false;
    *unix_seconds = static_cast<int64_t>(stamp);
    return true;
}

// ---------------------------------------------------------------------------
// mgs-meta/2: broad EXIF whitelist read/write (all whitelisted IFD0/ExifIFD/
// GPS tags). Tags are addressed by their schema key (see §4.4).

struct WlTag {
    const char* key;
    uint16_t tag;
    uint8_t ifd;   // 0 ifd0, 1 exif, 2 gps
    uint8_t kind;  // 0 ascii, 1 short/u16, 2 rational, 3 srational, 4 undefined, 5 long, 6 ascii-or-undef
};

const WlTag kWhite[] = {
    {"make", 0x010F, 0, 0}, {"model", 0x0110, 0, 0}, {"software", 0x0131, 0, 0},
    {"dateTime", 0x0132, 0, 0}, {"artist", 0x013B, 0, 0}, {"imageDescription", 0x010E, 0, 0},
    {"copyright", 0x8298, 0, 0},
    {"orientation", 0x0112, 0, 1}, {"xResolution", 0x011A, 0, 2}, {"yResolution", 0x011B, 0, 2},
    {"resolutionUnit", 0x0128, 0, 1},
    {"dateTimeOriginal", 0x9003, 1, 0}, {"dateTimeDigitized", 0x9004, 1, 0},
    {"offsetTime", 0x9010, 1, 0}, {"offsetTimeOriginal", 0x9011, 1, 0},
    {"offsetTimeDigitized", 0x9012, 1, 0}, {"subsecTime", 0x9290, 1, 0},
    {"subsecTimeOriginal", 0x9291, 1, 0}, {"subsecTimeDigitized", 0x9292, 1, 0},
    {"exposureTime", 0x829A, 1, 2}, {"fNumber", 0x829D, 1, 2}, {"iso", 0x8827, 1, 1},
    {"exposureProgram", 0x8822, 1, 1}, {"exposureBias", 0x9204, 1, 3},
    {"meteringMode", 0x9207, 1, 1}, {"focalLength", 0x920A, 1, 2},
    {"focalLength35", 0xA405, 1, 1}, {"flash", 0x9209, 1, 1}, {"whiteBalance", 0xA403, 1, 1},
    {"lightSource", 0x9208, 1, 1}, {"lensMake", 0xA433, 1, 0}, {"lensModel", 0xA434, 1, 0},
    {"lensSpecification", 0xA432, 1, 2}, {"userComment", 0x9286, 1, 6},
    // GPS IFD whitelist 0x0001..0x001F (0x0000 version included below).
};

std::string fraction_from_rational(const std::vector<unsigned char>& data, bool be, bool sign, uint16_t tag) {
    if (data.size() < 8) return std::string();
    uint32_t num = rd32(data.data(), be);
    uint32_t den = rd32(data.data() + 4, be);
    if (den == 0) return std::string();
    char buf[64];
    if (sign) {
        int32_t snum = static_cast<int32_t>(num);
        int32_t sden = static_cast<int32_t>(den);
        if (tag == 0x9204) {
            std::snprintf(buf, sizeof(buf), "%g", static_cast<double>(snum) / static_cast<double>(sden));
            return std::string(buf);
        }
        std::snprintf(buf, sizeof(buf), "%d/%d", snum, sden);
        return std::string(buf);
    }
    if (tag == 0x829D || tag == 0x920A) {
        std::snprintf(buf, sizeof(buf), "%g", static_cast<double>(num) / static_cast<double>(den));
        return std::string(buf);
    }
    if (den == 1) {
        std::snprintf(buf, sizeof(buf), "%u", num);
        return std::string(buf);
    }
    std::snprintf(buf, sizeof(buf), "%u/%u", num, den);
    return std::string(buf);
}

std::string exif_value_to_text_impl(const std::vector<unsigned char>& data, uint16_t type,
                                    bool be, uint16_t tag) {
    switch (type) {
        case 2:  // ASCII
            return ascii_from(data);
        case 3: {  // SHORT
            if (data.size() < 2) return std::string();
            char buf[16];
            std::snprintf(buf, sizeof(buf), "%u", static_cast<unsigned>(rd16(data.data(), be)));
            return std::string(buf);
        }
        case 4: {  // LONG
            if (data.size() < 4) return std::string();
            char buf[16];
            std::snprintf(buf, sizeof(buf), "%u", rd32(data.data(), be));
            return std::string(buf);
        }
        case 5:  // RATIONAL
            return fraction_from_rational(data, be, false, tag);
        case 10:  // SRATIONAL
            return fraction_from_rational(data, be, true, tag);
        case 7: {  // UNDEFINED (userComment: "ASCII\0\0\0..." prefix)
            std::string text;
            size_t off = 0;
            if (tag == 0x9286 && data.size() >= 8 && std::memcmp(data.data(), "ASCII", 5) == 0) {
                off = 8;
            }
            for (size_t i = off; i < data.size() && data[i] != 0; ++i) {
                text.push_back(static_cast<char>(data[i]));
            }
            return text;
        }
        default:
            return std::string();
    }
}

std::string wl_value(const TiffEntry& entry, bool be) {
    return exif_value_to_text_impl(entry.data, entry.type, be, entry.tag);
}

struct GpsWl {
    const char* name;
    uint16_t tag;
    uint8_t kind;  // 0 text, 1 shortish ASCII/bytes, 2 rational->string or number-as-text
};
const GpsWl kGpsWhite[] = {
    {"version", 0x0000, 0}, {"lat", 0x0002, 2}, {"lon", 0x0004, 2}, {"alt", 0x0006, 2},
    {"timestamp", 0x0007, 0}, {"satellites", 0x0008, 0}, {"status", 0x0009, 0},
    {"measureMode", 0x000A, 0}, {"dop", 0x000B, 2}, {"speed", 0x000C, 2},
    {"track", 0x000D, 2}, {"imgDirection", 0x0010, 2}, {"mapDatum", 0x0012, 0},
    {"destLat", 0x0013, 2}, {"destLon", 0x0015, 2}, {"destBearing", 0x0017, 2},
    {"destDistance", 0x0019, 2}, {"processingMethod", 0x001B, 0}, {"areaInformation", 0x001C, 0},
    {"datestamp", 0x001D, 0}, {"hPositioningError", 0x001F, 2},
};
std::string gps_number_text(const std::vector<unsigned char>& data, uint16_t type, bool be) {
    if (type == 5 && data.size() >= 8) {
        uint32_t num = rd32(data.data(), be);
        uint32_t den = rd32(data.data() + 4, be);
        if (den == 0) return std::string();
        char buf[64];
        if (den == 1) std::snprintf(buf, sizeof(buf), "%u", num);
        else std::snprintf(buf, sizeof(buf), "%u/%u", num, den);
        return std::string(buf);
    }
    if (type == 3 && data.size() >= 2) {
        char buf[16];
        std::snprintf(buf, sizeof(buf), "%u", static_cast<unsigned>(rd16(data.data(), be)));
        return std::string(buf);
    }
    return exif_value_to_text_impl(data, type, be, 0);
}

// Convert a whitelisted value's text into TIFF raw bytes. kind: 0 ASCII,
// 1 SHORT, 2 RATIONAL, 3 SRATIONAL, 4 UNDEFINED, 5 LONG, 6 ASCII/UNDEFINED
// (UserComment uses UNDEFINED with the ASCII prefix).
namespace {

// Parse a strict decimal ("1.8", "6.86", "-0.3") or integer-style decimal text
// into a reduced rational. Shared by the EXIF whitelist writer and the active
// exif_text_to_raw RATIONAL/SRATIONAL paths (Java/§4.4 emit decimal text for
// fNumber/focalLength/exposureBias). Rejects exponent/whitespace/signs other
// than a single leading '-' (only when allow_negative), multiple dots, empty
// parts, division-by-zero text, and values that do not fit the 32-bit
// numerator/denominator domain of TIFF RATIONAL/SRATIONAL. Never returns a
// zero denominator. Negative numerators are bounded to INT32_MAX magnitude.
bool parse_decimal_rational(const std::string& text, bool allow_negative, int64_t* out_num,
                            uint64_t* out_den) {
    if (text.empty() || out_num == nullptr || out_den == nullptr) return false;
    size_t pos = 0;
    bool negative = false;
    if (text[0] == '-') {
        if (!allow_negative) return false;
        negative = true;
        pos = 1;
    }
    if (pos >= text.size()) return false;
    const size_t dot = text.find('.', pos);
    if (dot != std::string::npos && text.find('.', dot + 1) != std::string::npos) return false;
    const std::string int_part =
        dot == std::string::npos ? text.substr(pos) : text.substr(pos, dot - pos);
    std::string frac_part = dot == std::string::npos ? std::string() : text.substr(dot + 1);
    if (int_part.empty()) return false;
    if (dot != std::string::npos && frac_part.empty()) return false;
    for (char c : int_part) {
        if (c < '0' || c > '9') return false;
    }
    for (char c : frac_part) {
        if (c < '0' || c > '9') return false;
    }
    while (!frac_part.empty() && frac_part.back() == '0') frac_part.pop_back();
    uint64_t num = 0;
    for (char c : int_part) {
        const uint64_t d = static_cast<uint64_t>(c - '0');
        if (num > (0xFFFFFFFFULL - d) / 10ULL) return false;
        num = num * 10ULL + d;
    }
    uint64_t den = 1;
    for (char c : frac_part) {
        const uint64_t d = static_cast<uint64_t>(c - '0');
        if (num > (0xFFFFFFFFULL - d) / 10ULL) return false;
        if (den > 0xFFFFFFFFULL / 10ULL) return false;
        num = num * 10ULL + d;
        den *= 10ULL;
    }
    if (num == 0) {
        *out_num = 0;
        *out_den = 1;
        return true;
    }
    uint64_t a = num;
    uint64_t b = den;
    while (b != 0) {
        const uint64_t t = a % b;
        a = b;
        b = t;
    }
    num /= a;
    den /= a;
    if (negative) {
        if (num > 2147483647ULL) return false;
        *out_num = -static_cast<int64_t>(num);
    } else {
        *out_num = static_cast<int64_t>(num);
    }
    *out_den = den;
    return true;
}

// Strict signed integer for SRATIONAL ("-3", "-3/10"); rejects whitespace,
// trailing junk, non-digits and anything outside +/-2147483647. Keeps
// sscanf("%lld") from silently truncating text such as "-0.3" or "3/4x".
bool parse_srational_integer(const std::string& s, int64_t* out) {
    if (s.empty() || out == nullptr) return false;
    size_t pos = 0;
    bool negative = false;
    if (s[0] == '-') {
        negative = true;
        pos = 1;
    }
    if (pos >= s.size()) return false;
    uint64_t v = 0;
    for (size_t i = pos; i < s.size(); ++i) {
        const char c = s[i];
        if (c < '0' || c > '9') return false;
        v = v * 10ULL + static_cast<uint64_t>(c - '0');
        if (v > 2147483647ULL) return false;
    }
    *out = negative ? -static_cast<int64_t>(v) : static_cast<int64_t>(v);
    return true;
}

}  // namespace

[[maybe_unused]] bool wl_value_to_entry(uint16_t tag, uint8_t kind, const std::string& text,
                                        bool be, TiffEntry* out, std::string* reason) {
    std::vector<unsigned char> data;
    uint16_t type = 0;
    if (kind == 0) {
        data.assign(text.begin(), text.end());
        data.push_back(0);
        type = 2;
    } else if (kind == 6) {
        if (tag == 0x9286) {
            static const unsigned char kAscii[8] = {'A', 'S', 'C', 'I', 'I', 0, 0, 0};
            data.assign(kAscii, kAscii + 8);
            data.insert(data.end(), text.begin(), text.end());
            data.push_back(0);
            type = 7;
        } else {
            data.assign(text.begin(), text.end());
            data.push_back(0);
            type = 2;
        }
    } else if (kind == 4) {
        data.assign(text.begin(), text.end());
        data.push_back(0);
        type = 7;
    } else if (kind == 1) {
        if (text.empty()) { set_reason(reason, "bad_value"); return false; }
        for (char ch : text) {
            if (ch < '0' || ch > '9') { set_reason(reason, "bad_value"); return false; }
        }
        unsigned long v = std::strtoul(text.c_str(), nullptr, 10);
        if (v > 65535UL) { set_reason(reason, "bad_value"); return false; }
        data.assign(2, 0);
        put16(data.data(), static_cast<uint16_t>(v), be);
        type = 3;
    } else if (kind == 2) {
        if (text.find('/') == std::string::npos && text.find('.') != std::string::npos) {
            // Decimal rational text ("2.8", "6.86"): exact decimal scaling to a
            // reduced fraction (same helper as exif_text_to_raw).
            int64_t snum = 0;
            uint64_t den = 1;
            if (!parse_decimal_rational(text, false, &snum, &den) || snum < 0 ||
                static_cast<uint64_t>(snum) > 0xFFFFFFFFULL || den == 0 || den > 0xFFFFFFFFULL) {
                set_reason(reason, "bad_value");
                return false;
            }
            data.assign(8, 0);
            put32(data.data(), static_cast<uint32_t>(snum), be);
            put32(data.data() + 4, static_cast<uint32_t>(den), be);
            type = 5;
            out->tag = tag; out->type = type; out->count = 1; out->data = std::move(data);
            return true;
        }
        const size_t slash = text.find('/');
        const std::string ns = slash == std::string::npos ? text : text.substr(0, slash);
        const std::string ds = slash == std::string::npos ? "1" : text.substr(slash + 1);
        if (ns.empty() || ds.empty()) { set_reason(reason, "bad_value"); return false; }
        for (char ch : ns) if (ch < '0' || ch > '9') { set_reason(reason, "bad_value"); return false; }
        for (char ch : ds) if (ch < '0' || ch > '9') { set_reason(reason, "bad_value"); return false; }
        unsigned long num = std::strtoul(ns.c_str(), nullptr, 10);
        unsigned long den = std::strtoul(ds.c_str(), nullptr, 10);
        if (num > 0xFFFFFFFFUL || den == 0 || den > 0xFFFFFFFFUL) {
            set_reason(reason, "bad_value");
            return false;
        }
        data.assign(8, 0);
        put32(data.data(), static_cast<uint32_t>(num), be);
        put32(data.data() + 4, static_cast<uint32_t>(den), be);
        type = 5;
    } else if (kind == 3) {
        int64_t snum = 0;
        int64_t sden = 1;
        if (text.find('/') == std::string::npos && text.find('.') != std::string::npos) {
            uint64_t den = 1;
            if (!parse_decimal_rational(text, true, &snum, &den) || den == 0 || den > 2147483647ULL) {
                set_reason(reason, "bad_value");
                return false;
            }
            sden = static_cast<int64_t>(den);
        } else {
            const size_t slash = text.find('/');
            if (slash == std::string::npos) {
                if (!parse_srational_integer(text, &snum)) {
                    set_reason(reason, "bad_value");
                    return false;
                }
            } else if (text.find('/', slash + 1) != std::string::npos ||
                       !parse_srational_integer(text.substr(0, slash), &snum) ||
                       !parse_srational_integer(text.substr(slash + 1), &sden)) {
                set_reason(reason, "bad_value");
                return false;
            }
        }
        if (sden <= 0 || sden > 2147483647LL || snum < -2147483647LL || snum > 2147483647LL) {
            set_reason(reason, "bad_value");
            return false;
        }
        data.assign(8, 0);
        put32(data.data(), static_cast<uint32_t>(static_cast<int32_t>(snum)), be);
        put32(data.data() + 4, static_cast<uint32_t>(static_cast<int32_t>(sden)), be);
        type = 10;
    } else if (kind == 5) {
        if (text.empty()) { set_reason(reason, "bad_value"); return false; }
        for (char ch : text) if (ch < '0' || ch > '9') { set_reason(reason, "bad_value"); return false; }
        unsigned long v = std::strtoul(text.c_str(), nullptr, 10);
        data.assign(4, 0);
        put32(data.data(), static_cast<uint32_t>(v), be);
        type = 4;
    } else {
        set_reason(reason, "bad_value");
        return false;
    }
    out->tag = tag;
    out->type = type;
    out->count = static_cast<uint32_t>(data.size());
    out->data = std::move(data);
    return true;
}

namespace {

}  // namespace

std::string exif_value_to_text(const std::vector<unsigned char>& data, uint16_t type, bool be,
                               uint16_t tag) {
    return exif_value_to_text_impl(data, type, be, tag);
}

namespace {
bool all_digits(const std::string& s) {
    if (s.empty()) return false;
    for (char c : s) {
        if (c < '0' || c > '9') return false;
    }
    return true;
}
}  // namespace

bool exif_text_to_raw(uint16_t tag, uint8_t kind, const std::string& text, bool be,
                      std::vector<unsigned char>* data, uint16_t* type, std::string* reason) {
    data->clear();
    if (kind == 0) {  // ASCII
        data->assign(text.begin(), text.end());
        data->push_back(0);
        *type = 2;
        return true;
    }
    if (kind == 6) {  // ASCII for text tags, UNDEFINED for UserComment (0x9286)
        if (tag == 0x9286) {
            *type = 7;
            data->assign({'A', 'S', 'C', 'I', 'I', 0, 0, 0});
            data->insert(data->end(), text.begin(), text.end());
            data->push_back(0);
        } else {
            *type = 2;
            data->assign(text.begin(), text.end());
            data->push_back(0);
        }
        return true;
    }
    if (kind == 1) {  // SHORT: digits only, 0..65535
        if (text.empty()) return false;
        for (char c : text) {
            if (c < '0' || c > '9') return false;
        }
        errno = 0;
        unsigned long v = std::strtoul(text.c_str(), nullptr, 10);
        if (errno != 0 || v > 65535UL) return false;
        data->assign(2, 0);
        put16(data->data(), static_cast<uint16_t>(v), be);
        *type = 3;
        return true;
    }
    if (kind == 2) {  // RATIONAL
        if (text.find('/') == std::string::npos && text.find('.') != std::string::npos) {
            // Java/spec write decimal text (e.g. fNumber "1.8", focalLength
            // "6.86"); convert exactly to a reduced RATIONAL. Negative,
            // exponent, nan/inf and out-of-range values fail closed.
            int64_t snum = 0;
            uint64_t den = 1;
            if (!parse_decimal_rational(text, false, &snum, &den) || snum < 0 ||
                static_cast<uint64_t>(snum) > 0xFFFFFFFFULL || den == 0 || den > 0xFFFFFFFFULL) {
                if (reason) *reason = "bad_value";
                return false;
            }
            data->assign(8, 0);
            put32(data->data(), static_cast<uint32_t>(snum), be);
            put32(data->data() + 4, static_cast<uint32_t>(den), be);
            *type = 5;
            return true;
        }
        const size_t slash = text.find('/');
        const std::string num_s = slash == std::string::npos ? text : text.substr(0, slash);
        const std::string den_s = slash == std::string::npos ? "1" : text.substr(slash + 1);
        if (!all_digits(num_s) || !all_digits(den_s)) {
            if (reason) *reason = "bad_value";
            return false;
        }
        errno = 0;
        unsigned long num = std::strtoul(num_s.c_str(), nullptr, 10);
        unsigned long den = std::strtoul(den_s.c_str(), nullptr, 10);
        if (errno != 0 || num > 0xFFFFFFFFUL || den == 0 || den > 0xFFFFFFFFUL) {
            if (reason) *reason = "bad_value";
            return false;
        }
        data->assign(8, 0);
        put32(data->data(), static_cast<uint32_t>(num), be);
        put32(data->data() + 4, static_cast<uint32_t>(den), be);
        *type = 5;
        return true;
    }
    if (kind == 3) {  // SRATIONAL
        if (text.find('/') == std::string::npos && text.find('.') != std::string::npos) {
            // Negative decimals (e.g. exposureBias "-0.3") keep their sign.
            int64_t snum = 0;
            uint64_t den = 1;
            if (!parse_decimal_rational(text, true, &snum, &den) || den == 0 || den > 2147483647ULL ||
                snum < -2147483647LL || snum > 2147483647LL) {
                if (reason) *reason = "bad_value";
                return false;
            }
            data->assign(8, 0);
            put32(data->data(), static_cast<uint32_t>(static_cast<int32_t>(snum)), be);
            put32(data->data() + 4, static_cast<uint32_t>(static_cast<int32_t>(den)), be);
            *type = 10;
            return true;
        }
        int64_t snum = 0;
        int64_t sden = 1;
        const size_t slash = text.find('/');
        if (slash == std::string::npos) {
            if (!parse_srational_integer(text, &snum)) {
                if (reason) *reason = "bad_value";
                return false;
            }
        } else {
            if (text.find('/', slash + 1) != std::string::npos ||
                !parse_srational_integer(text.substr(0, slash), &snum) ||
                !parse_srational_integer(text.substr(slash + 1), &sden)) {
                if (reason) *reason = "bad_value";
                return false;
            }
        }
        if (sden <= 0 || sden > 2147483647LL || snum < -2147483647LL || snum > 2147483647LL) {
            if (reason) *reason = "bad_value";
            return false;
        }
        data->assign(8, 0);
        put32(data->data(), static_cast<uint32_t>(static_cast<int32_t>(snum)), be);
        put32(data->data() + 4, static_cast<uint32_t>(static_cast<int32_t>(sden)), be);
        *type = 10;
        return true;
    }
    if (kind == 4) {  // UNDEFINED free text
        data->assign(text.begin(), text.end());
        data->push_back(0);
        *type = 7;
        return true;
    }
    if (kind == 5) {  // LONG
        if (text.empty()) return false;
        for (char c : text) {
            if (c < '0' || c > '9') return false;
        }
        errno = 0;
        unsigned long v = std::strtoul(text.c_str(), nullptr, 10);
        if (errno != 0) return false;
        data->assign(4, 0);
        put32(data->data(), static_cast<uint32_t>(v), be);
        *type = 4;
        return true;
    }
    if (reason) *reason = "bad_value";
    return false;
}

namespace {
bool whitelist_from_tiff(const std::vector<unsigned char>& tiff, ExifWhitelistMeta* out,
                         std::string* reason) {
    ParsedExif parsed;
    if (!parse_exif(tiff, &parsed)) {
        set_reason(reason, "bad_exif");
        return false;
    }
    const std::vector<TiffEntry>* lists[3] = {&parsed.ifd0, &parsed.exif, &parsed.gps};
    for (const WlTag& w : kWhite) {
        for (const TiffEntry& entry : *lists[w.ifd]) {
            if (entry.tag != w.tag) continue;
            std::string value = wl_value(entry, parsed.be);
            if (value.empty()) continue;
            // userComment/imageDescription cap at 1024, others 512.
            size_t cap = (std::string(w.key) == "userComment" ||
                          std::string(w.key) == "imageDescription") ? 1024 : 512;
            if (value.size() > cap) value.resize(cap);
            out->tags[std::string(w.key)] = value;
            break;
        }
    }
    // GPS whitelist: lat/lon become decimal degrees (signed by ref); the other
    // named entries carry their text/number form.
    double lat_v = 0, lon_v = 0;
    bool have_lat = false, have_lon = false;
    char lat_ref = 'N', lon_ref = 'E';
    for (const TiffEntry& entry : parsed.gps) {
        if (entry.tag == 0x0001 && entry.type == 2 && !entry.data.empty())
            lat_ref = static_cast<char>(entry.data[0]);
        if (entry.tag == 0x0003 && entry.type == 2 && !entry.data.empty())
            lon_ref = static_cast<char>(entry.data[0]);
        if (entry.tag == 0x0002)
            have_lat = entry.type == 5 && rational_triplet(entry.data, parsed.be, &lat_v);
        if (entry.tag == 0x0004)
            have_lon = entry.type == 5 && rational_triplet(entry.data, parsed.be, &lon_v);
    }
    for (const GpsWl& w : kGpsWhite) {
        if (w.tag == 0x0002 || w.tag == 0x0004) continue;
        for (const TiffEntry& entry : parsed.gps) {
            if (entry.tag != w.tag) continue;
            std::string value = w.kind == 2 ? gps_number_text(entry.data, entry.type, parsed.be)
                                            : wl_value(entry, parsed.be);
            if (!value.empty()) {
                if (value.size() > 512) value.resize(512);
                out->tags[std::string("gps:") + w.name] = value;
            }
            break;
        }
    }
    if (have_lat && have_lon) {
        const double lat = lat_ref == 'S' ? -lat_v : lat_v;
        const double lon = lon_ref == 'W' ? -lon_v : lon_v;
        if (lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180 && !(lat == 0 && lon == 0)) {
            char a[64], b[64];
            std::snprintf(a, sizeof(a), "%.7g", lat);
            std::snprintf(b, sizeof(b), "%.7g", lon);
            out->tags["gps:lat"] = a;
            out->tags["gps:lon"] = b;
        }
    }
    return true;
}
}  // namespace

bool exif_read_whitelist_bytes(const std::vector<unsigned char>& tiff, ExifWhitelistMeta* out,
                               std::string* reason) {
    if (out == nullptr) {
        set_reason(reason, "io");
        return false;
    }
    if (tiff.size() < 8) {
        set_reason(reason, "bad_exif");
        return false;
    }
    return whitelist_from_tiff(tiff, out, reason);
}

bool exif_read_whitelist_payload(const std::vector<unsigned char>& payload, ExifWhitelistMeta* out,
                                 std::string* reason) {
    if (out == nullptr) {
        set_reason(reason, "io");
        return false;
    }
    std::vector<unsigned char> tiff;
    if (payload.size() >= 6 && std::memcmp(payload.data(), "Exif\0", 6) == 0) {
        tiff.assign(payload.begin() + 6, payload.end());
    } else {
        tiff = payload;
    }
    if (tiff.size() < 8) {
        set_reason(reason, "bad_exif");
        return false;
    }
    return whitelist_from_tiff(tiff, out, reason);
}

bool exif_read_whitelist(const std::string& path, ExifWhitelistMeta* out, std::string* reason) {
    if (out == nullptr) {
        set_reason(reason, "io");
        return false;
    }
    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
    if (fd < 0) {
        set_reason(reason, "io");
        return false;
    }
    ScanOutcome scan;
    const bool scanned = scan_exif_segment(fd, &scan, reason);
    ::close(fd);
    if (!scanned) return false;
    if (!scan.found) {
        set_reason(reason, "no_exif");
        return false;
    }
    return whitelist_from_tiff(scan.exif_tiff, out, reason);
}

bool exif_write_whitelist(const std::string& path, const std::map<std::string, std::string>& tags,
                          std::string* reason) {
    if (tags.empty()) {
        set_reason(reason, "nothing");
        return true;
    }
    if (!exif_jpeg_name(path)) {
        set_reason(reason, "not_jpeg");
        return false;
    }
    ScanOutcome scan;
    {
        const int in = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
        if (in < 0) {
            set_reason(reason, "io");
            return false;
        }
        std::string why;
        if (!scan_exif_segment(in, &scan, &why)) {
            ::close(in);
            set_reason(reason, why.empty() ? "io" : why.c_str());
            return false;
        }
        ::close(in);
    }
    ParsedExif parsed;
    const bool have_base = scan.found && parse_exif(scan.exif_tiff, &parsed);
    if (scan.found && !have_base) {
        set_reason(reason, "bad_exif");
        return false;
    }
    const bool be = have_base ? parsed.be : true;
    std::vector<OutEntry> out_ifd0, out_exif, out_gps;
    if (have_base) {
        for (const TiffEntry& entry : parsed.ifd0)
            out_ifd0.push_back(make_entry(entry.tag, entry.type, entry.data));
        for (const TiffEntry& entry : parsed.exif)
            out_exif.push_back(make_entry(entry.tag, entry.type, entry.data));
        for (const TiffEntry& entry : parsed.gps)
            out_gps.push_back(make_entry(entry.tag, entry.type, entry.data));
    }
    // Current whitelist snapshot from the parsed TIFF (text form).
    ExifWhitelistMeta current;
    double cur_lat = 0, cur_lon = 0;
    bool cur_have_lat = false, cur_have_lon = false;
    if (have_base) {
        const std::vector<TiffEntry>* lists[3] = {&parsed.ifd0, &parsed.exif, &parsed.gps};
        for (const WlTag& w : kWhite) {
            for (const TiffEntry& entry : *lists[w.ifd]) {
                if (entry.tag != w.tag) continue;
                std::string v = wl_value(entry, parsed.be);
                if (!v.empty()) current.tags[std::string(w.key)] = v;
                break;
            }
        }
        for (const GpsWl& w : kGpsWhite) {
            for (const TiffEntry& entry : parsed.gps) {
                if (entry.tag != w.tag) continue;
                std::string v = w.kind == 2 ? gps_number_text(entry.data, entry.type, parsed.be)
                                            : wl_value(entry, parsed.be);
                if (!v.empty()) current.tags[std::string("gps:") + w.name] = v;
                break;
            }
        }
        double lat_v = 0, lon_v = 0;
        for (const TiffEntry& entry : parsed.gps) {
            if (entry.tag == 0x0002 && entry.type == 5)
                cur_have_lat = rational_triplet(entry.data, parsed.be, &lat_v);
            if (entry.tag == 0x0004 && entry.type == 5)
                cur_have_lon = rational_triplet(entry.data, parsed.be, &lon_v);
        }
        cur_lat = lat_v;
        cur_lon = lon_v;
    }
    // Changed whitelist tags (non-GPS).
    std::vector<std::pair<const WlTag*, std::string>> pending;
    for (const WlTag& w : kWhite) {
        if (w.ifd == 2) continue;
        auto it = tags.find(w.key);
        if (it == tags.end()) continue;
        auto cur = current.tags.find(w.key);
        if (cur != current.tags.end()) {
            if (cur->second == it->second) continue;
            // Numeric-equivalent values are not a change.
            if (w.kind >= 1 && w.kind <= 3) {
                char* e1 = nullptr;
                char* e2 = nullptr;
                double a = std::strtod(cur->second.c_str(), &e1);
                double b = std::strtod(it->second.c_str(), &e2);
                if (e1 && *e1 == 0 && e2 && *e2 == 0 && a == b) continue;
            }
        }
        pending.emplace_back(&w, it->second);
    }
    // GPS extras (alt, speed, ...) changed vs current.
    struct GpsPending {
        const GpsWl* w;
        std::string value;
    };
    std::vector<GpsPending> gps_pending;
    for (const GpsWl& w : kGpsWhite) {
        if (w.tag == 0x0002 || w.tag == 0x0004) continue;
        auto it = tags.find(std::string("gps:") + w.name);
        if (it == tags.end()) continue;
        auto cur = current.tags.find(it->first);
        if (cur != current.tags.end()) {
            if (cur->second == it->second) continue;
            char* e1 = nullptr;
            char* e2 = nullptr;
            double a = std::strtod(cur->second.c_str(), &e1);
            double b = std::strtod(it->second.c_str(), &e2);
            if (e1 && *e1 == 0 && e2 && *e2 == 0 && a == b) continue;
        }
        gps_pending.push_back({&w, it->second});
    }
    bool lat_changed = false, lon_changed = false;
    double lat = 0, lon = 0;
    {
        auto itl = tags.find("gps:lat");
        if (itl != tags.end()) {
            if (std::sscanf(itl->second.c_str(), "%lf", &lat) != 1 || lat < -90.0 || lat > 90.0) {
                set_reason(reason, "bad_value");
                return false;
            }
            lat_changed = !(cur_have_lat && std::fabs(lat - cur_lat) < 1e-5);
        }
        auto itn = tags.find("gps:lon");
        if (itn != tags.end()) {
            if (std::sscanf(itn->second.c_str(), "%lf", &lon) != 1 || lon < -180.0 || lon > 180.0) {
                set_reason(reason, "bad_value");
                return false;
            }
            lon_changed = !(cur_have_lon && std::fabs(lon - cur_lon) < 1e-5);
        }
        if (lat_changed != lon_changed) {
            set_reason(reason, "bad_value");
            return false;
        }
    }
    if (pending.empty() && gps_pending.empty() && !lat_changed) {
        set_reason(reason, "nothing");
        return true;
    }
    auto put_ascii = [&](std::vector<OutEntry>* list, uint16_t tag, const std::string& text) {
        std::vector<unsigned char> value(text.begin(), text.end());
        value.push_back(0);
        drop_out_tags(list, {tag});
        list->push_back(make_entry(tag, 2, value));
    };
    for (const auto& pw : pending) {
        const WlTag* hit = pw.first;
        std::vector<OutEntry>* list =
                hit->ifd == 0 ? &out_ifd0 : (hit->ifd == 1 ? &out_exif : &out_gps);
        if (hit->kind == 0) {
            put_ascii(list, hit->tag, pw.second);
        } else if (hit->kind == 6) {
            std::vector<unsigned char> data;
            uint16_t type = 0;
            std::string why;
            if (!exif_text_to_raw(hit->tag, 6, pw.second, be, &data, &type, &why)) {
                set_reason(reason, why.empty() ? "bad_value" : why.c_str());
                return false;
            }
            drop_out_tags(list, {hit->tag});
            list->push_back(make_entry(hit->tag, type, data));
        } else if (hit->tag == 0xA432) {  // lensSpecification: RATIONAL[4]
            std::vector<unsigned char> data;
            size_t start = 0;
            int parts = 0;
            while (start <= pw.second.size()) {
                const size_t sp = pw.second.find(' ', start);
                const std::string tok = pw.second.substr(start, sp == std::string::npos
                                                                     ? std::string::npos
                                                                     : sp - start);
                if (!tok.empty()) {
                    std::vector<unsigned char> one;
                    uint16_t t = 0;
                    std::string why;
                    if (!exif_text_to_raw(0x829A, 2, tok, be, &one, &t, &why)) {
                        set_reason(reason, why.empty() ? "bad_value" : why.c_str());
                        return false;
                    }
                    data.insert(data.end(), one.begin(), one.end());
                    ++parts;
                }
                if (sp == std::string::npos) break;
                start = sp + 1;
            }
            if (parts == 0) { set_reason(reason, "bad_value"); return false; }
            drop_out_tags(list, {hit->tag});
            list->push_back(make_entry(hit->tag, 5, data));
        } else if (hit->kind == 1 || hit->kind == 2 || hit->kind == 3) {
            std::vector<unsigned char> data;
            uint16_t type = 0;
            std::string why;
            if (!exif_text_to_raw(hit->tag, hit->kind, pw.second, be, &data, &type, &why)) {
                set_reason(reason, why.empty() ? "bad_value" : why.c_str());
                return false;
            }
            drop_out_tags(list, {hit->tag});
            list->push_back(make_entry(hit->tag, type, data));
        }
    }
    // GPS extras (alt, speed, ...) mapped by name from the schema whitelist.
    for (const GpsPending& gp : gps_pending) {
        const GpsWl* w = gp.w;
        std::vector<unsigned char> data;
        uint16_t type = 0;
        if (w->kind == 0) {
            data.assign(gp.value.begin(), gp.value.end());
            data.push_back(0);
            type = 2;
        } else if (w->tag == 0x000D || w->tag == 0x0010 || w->tag == 0x0017 || w->tag == 0x0019) {
            // track/imgDirection/destBearing/destDistance: RATIONAL
            if (!exif_text_to_raw(0x829A, 2, gp.value, be, &data, &type, nullptr)) {
                set_reason(reason, "bad_value");
                return false;
            }
        } else {
            // alt/speed/dop/destLat/destLon/hPositioningError: RATIONAL, but a
            // numeric value without '/' is stored as a single rational.
            std::string v = gp.value;
            if (v.find('/') == std::string::npos) {
                double dv = 0;
                char* endp = nullptr;
                dv = std::strtod(v.c_str(), &endp);
                if (endp && *endp == 0) {
                    char buf[64];
                    std::snprintf(buf, sizeof(buf), "%.6f", std::fabs(dv));
                    // Represent as num/den integer ratio scaled by 1e6.
                    std::string frac(buf);
                    const size_t dot = frac.find('.');
                    const int digits = dot == std::string::npos ? 0 : static_cast<int>(frac.size() - dot - 1);
                    int64_t scale = 1;
                    for (int i = 0; i < digits; ++i) scale *= 10;
                    std::string digits_only = frac;
                    if (dot != std::string::npos) digits_only.erase(dot, 1);
                    long long num = std::atoll(digits_only.c_str());
                    if (dv < 0) num = -num;
                    char rb[96];
                    std::snprintf(rb, sizeof(rb), "%lld/%lld", num, static_cast<long long>(scale));
                    v = rb;
                }
            }
            if (!exif_text_to_raw(0x829A, 2, v, be, &data, &type, nullptr)) {
                set_reason(reason, "bad_value");
                return false;
            }
        }
        drop_out_tags(&out_gps, {w->tag});
        out_gps.push_back(make_entry(w->tag, type, data));
    }
    if (lat_changed) {
        if (!validate_gps(lat, lon)) { set_reason(reason, "bad_value"); return false; }
        drop_out_tags(&out_gps, {kTagGpsLatRef, kTagGpsLat, kTagGpsLonRef, kTagGpsLon});
        out_gps.push_back(make_entry(kTagGpsLatRef, 2,
                                     std::vector<unsigned char>{
                                         static_cast<unsigned char>(lat < 0 ? 'S' : 'N'), 0}));
        out_gps.push_back(make_entry(kTagGpsLonRef, 2,
                                     std::vector<unsigned char>{
                                         static_cast<unsigned char>(lon < 0 ? 'W' : 'E'), 0}));
        out_gps.push_back(make_entry(kTagGpsLat, 5, gps_rationals(lat, be)));
        out_gps.push_back(make_entry(kTagGpsLon, 5, gps_rationals(lon, be)));
    }
    std::vector<unsigned char> tiff;
    std::vector<unsigned char> thumb = have_base ? parsed.thumb : std::vector<unsigned char>{};
    if (!serialize_tiff(be, std::move(out_ifd0), std::move(out_exif), std::move(out_gps), {}, thumb,
                        &tiff, reason)) {
        return false;
    }
    std::vector<unsigned char> payload;
    const char hdr[6] = {'E', 'x', 'i', 'f', 0, 0};
    payload.insert(payload.end(), hdr, hdr + 6);
    payload.insert(payload.end(), tiff.begin(), tiff.end());
#ifdef _WIN32
    const long pid = static_cast<long>(_getpid());
#else
    const long pid = static_cast<long>(getpid());
#endif
    const std::string tmp = path + ".mgs-metadata-tmp-" + std::to_string(pid);
    ::unlink(tmp.c_str());
    if (!copy_jpeg_with_exif(path, tmp, payload, reason)) {
        ::unlink(tmp.c_str());
        if (reason && reason->empty()) set_reason(reason, "io");
        return false;
    }
#ifdef _WIN32
    if (!MoveFileExA(tmp.c_str(), path.c_str(), MOVEFILE_REPLACE_EXISTING)) {
        ::unlink(tmp.c_str());
        set_reason(reason, "rename");
        return false;
    }
#else
    if (::rename(tmp.c_str(), path.c_str()) != 0) {
        ::unlink(tmp.c_str());
        set_reason(reason, "rename");
        return false;
    }
#endif
    if (reason) reason->clear();
    return true;
}

}  // namespace mgs
