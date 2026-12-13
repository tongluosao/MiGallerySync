// P0.5 EXIF writer (see exif_writer.h).
#include "exif_writer.h"

#include <algorithm>
#include <cerrno>
#include <cstdio>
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
        if (!parse_ifd(tiff, next, be, &out->ifd1, &ignored_next)) return false;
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
        if ((code == 0xE1 && is_exif_payload(buf)) || (code == 0xE2 && is_icc_payload(buf))) {
            // The transplanted metadata replaces the source's own segments.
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

}  // namespace mgs




