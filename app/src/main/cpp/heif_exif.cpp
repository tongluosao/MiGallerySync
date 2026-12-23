#include "heif_exif.h"

#include <algorithm>
#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <sys/stat.h>
#ifndef _WIN32
#include <unistd.h>
#else
#include <io.h>
#endif

#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif
#ifndef O_BINARY
#define O_BINARY 0
#endif

namespace mgs::heif {
namespace {

constexpr uint64_t kMaxMetaBytes = 8ull << 20;
constexpr uint64_t kMaxExifBytes = 4ull << 20;
constexpr int kMaxBoxes = 512;
constexpr int kMaxItems = 4096;
constexpr int kMaxExtents = 64;

struct Cursor {
    const uint8_t* p = nullptr;
    size_t n = 0;
    size_t off = 0;
    bool need(size_t k) const { return k <= n - off; }
    uint8_t u8() {
        if (!need(1)) return 0;
        return p[off++];
    }
    uint16_t u16() {
        if (!need(2)) return 0;
        const uint16_t v = static_cast<uint16_t>((p[off] << 8) | p[off + 1]);
        off += 2;
        return v;
    }
    uint32_t u32() {
        if (!need(4)) return 0;
        const uint32_t v = (static_cast<uint32_t>(p[off]) << 24) |
                           (static_cast<uint32_t>(p[off + 1]) << 16) |
                           (static_cast<uint32_t>(p[off + 2]) << 8) |
                           static_cast<uint32_t>(p[off + 3]);
        off += 4;
        return v;
    }
    uint64_t u64() {
        const uint64_t hi = u32();
        const uint64_t lo = u32();
        return (hi << 32) | lo;
    }
    uint64_t uint_n(int bytes) {
        if (bytes <= 0 || bytes > 8) return 0;
        uint64_t v = 0;
        for (int i = 0; i < bytes; ++i) {
            if (!need(1)) return 0;
            v = (v << 8) | p[off++];
        }
        return v;
    }
};

struct Box {
    uint32_t type = 0;
    size_t start = 0;  // offset of the box header in the buffer
    size_t payload = 0;
    size_t end = 0;
};

uint32_t fourcc(const char* s) {
    return (static_cast<uint32_t>(static_cast<uint8_t>(s[0])) << 24) |
           (static_cast<uint32_t>(static_cast<uint8_t>(s[1])) << 16) |
           (static_cast<uint32_t>(static_cast<uint8_t>(s[2])) << 8) |
           static_cast<uint32_t>(static_cast<uint8_t>(s[3]));
}

// Walks boxes inside [begin, end). Stops at the first malformed box.
Box next_box(const uint8_t* data, size_t end, size_t* pos) {
    Box b;
    size_t p = *pos;
    if (p + 8 > end) { *pos = end; return b; }
    const uint64_t size32 = (static_cast<uint64_t>(data[p]) << 24) |
                            (static_cast<uint64_t>(data[p + 1]) << 16) |
                            (static_cast<uint64_t>(data[p + 2]) << 8) |
                            static_cast<uint64_t>(data[p + 3]);
    b.type = fourcc(reinterpret_cast<const char*>(data + p + 4));
    size_t hdr = 8;
    uint64_t size = size32;
    if (size32 == 1) {
        if (p + 16 > end) { *pos = end; return b; }
        size = (static_cast<uint64_t>(data[p + 8]) << 56) |
               (static_cast<uint64_t>(data[p + 9]) << 48) |
               (static_cast<uint64_t>(data[p + 10]) << 40) |
               (static_cast<uint64_t>(data[p + 11]) << 32) |
               (static_cast<uint64_t>(data[p + 12]) << 24) |
               (static_cast<uint64_t>(data[p + 13]) << 16) |
               (static_cast<uint64_t>(data[p + 14]) << 8) |
               static_cast<uint64_t>(data[p + 15]);
        hdr = 16;
    } else if (size32 == 0) {
        size = end - p;
    }
    if (size < hdr || size > end - p) { *pos = end; return b; }
    b.start = p;
    b.payload = p + hdr;
    b.end = p + static_cast<size_t>(size);
    *pos = b.end;
    return b;
}

bool read_at(int fd, uint64_t off, uint64_t len, std::vector<uint8_t>* out) {
    out->clear();
    if (len == 0 || len > kMaxExifBytes) return false;
    out->assign(static_cast<size_t>(len), 0);
    size_t got = 0;
    while (got < out->size()) {
        #ifdef _WIN32
        if (::_lseeki64(fd, static_cast<long long>(off + got), SEEK_SET) < 0) return false;
        const ssize_t n = ::_read(fd, out->data() + got, static_cast<unsigned int>(std::min<size_t>(out->size() - got, 1u << 20)));
#else
        const ssize_t n = ::pread(fd, out->data() + got, out->size() - got,
                                  static_cast<off_t>(off + got));
#endif
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        got += static_cast<size_t>(n);
    }
    return true;
}

bool find_top_box(int fd, uint64_t file_size, uint32_t want, Box* out,
                  std::vector<uint8_t>* scratch, std::string* reason) {
    uint64_t off = 0;
    for (int i = 0; i < kMaxBoxes && off + 8 <= file_size; ++i) {
        std::vector<uint8_t> head;
        if (!read_at(fd, off, std::min<uint64_t>(16, file_size - off), &head)) {
            if (reason) *reason = "read_box";
            return false;
        }
        if (head.size() < 8) break;
        const uint64_t size32 = (static_cast<uint64_t>(head[0]) << 24) |
                                (static_cast<uint64_t>(head[1]) << 16) |
                                (static_cast<uint64_t>(head[2]) << 8) |
                                static_cast<uint64_t>(head[3]);
        const uint32_t type = fourcc(reinterpret_cast<const char*>(head.data() + 4));
        uint64_t size = size32;
        size_t hdr = 8;
        if (size32 == 1) {
            if (head.size() < 16) break;
            size = 0;
            for (int k = 8; k < 16; ++k) size = (size << 8) | head[k];
            hdr = 16;
        } else if (size32 == 0) {
            size = file_size - off;
        }
        if (size < hdr || size > file_size - off) {
            if (reason) *reason = "box_size";
            return false;
        }
        if (type == want) {
            if (size > kMaxMetaBytes) {
                if (reason) *reason = "meta_too_large";
                return false;
            }
            out->type = type;
            out->start = static_cast<size_t>(off);
            out->payload = hdr;
            out->end = static_cast<size_t>(size);
            if (!read_at(fd, off + hdr, size - hdr, scratch)) {
                if (reason) *reason = "read_box";
                return false;
            }
            return true;
        }
        off += size;
    }
    return false;
}

struct ItemInfo {
    uint32_t id = 0;
    uint32_t type = 0;
    bool exif = false;
    bool parsed = false;
};

bool parse_iinf(const std::vector<uint8_t>& buf, std::vector<ItemInfo>* items) {
    if (buf.size() < 8) return false;
    const uint32_t type = fourcc(reinterpret_cast<const char*>(buf.data() + 4));
    if (type != fourcc("iinf")) return false;
    Cursor c{buf.data(), buf.size(), 8};
    const uint8_t version = c.u8();
    (void)c.u8();
    (void)c.u8();
    (void)c.u8();
    if (!c.need(2)) return false;
    const uint32_t count = version == 0 ? c.u16() : c.u32();
    if (count > kMaxItems) return false;
    size_t pos = c.off;
    while (pos + 8 <= buf.size()) {
        size_t p = pos;
        const Box b = next_box(buf.data(), buf.size(), &p);
        if (b.type == 0 || b.end <= pos) break;
        // next_box needs pos at box start.
        pos = b.end;
        if (b.type != fourcc("infe")) continue;
        if (b.end - b.payload < 8) continue;
        Cursor ic{buf.data(), b.end, b.payload};
        const uint8_t ver = ic.u8();
        (void)ic.u8();
        (void)ic.u8();
        (void)ic.u8();
        ItemInfo info;
        if (ver >= 2) {
            if (!ic.need(4)) continue;
            info.id = ver == 2 ? ic.u16() : ic.u32();
            (void)ic.u16();  // item_protection_index
            if (!ic.need(4)) continue;
            info.type = ic.u32();
            info.exif = info.type == fourcc("Exif");
        } else {
            if (!ic.need(2)) continue;
            info.id = ic.u16();
            // item_name is a NUL-terminated string; old writers use "Exif".
            const size_t s = ic.off;
            size_t e = s;
            while (e < ic.n && buf[e] != 0) ++e;
            if (e - s == 4 && std::memcmp(buf.data() + s, "Exif", 4) == 0) info.exif = true;
        }
        info.parsed = true;
        if (info.exif) items->push_back(info);
        else if (items->size() < kMaxItems) items->push_back(ItemInfo{info.id, info.type, false, true});
    }
    return true;
}

struct Extent {
    uint64_t offset = 0;
    uint64_t length = 0;
};

struct IlocItem {
    uint32_t id = 0;
    int construction = 0;
    uint64_t base = 0;
    std::vector<Extent> extents;
};

bool parse_iloc(const std::vector<uint8_t>& buf, std::vector<IlocItem>* out,
                uint64_t* idat_extent) {
    if (buf.size() < 12) return false;
    if (fourcc(reinterpret_cast<const char*>(buf.data() + 4)) != fourcc("iloc")) return false;
    Cursor c{buf.data(), buf.size(), 8};
    const uint8_t version = c.u8();
    (void)c.u8();
    (void)c.u8();
    (void)c.u8();
    if (c.off + 2 > c.n) return false;
    const uint8_t b0 = c.u8();
    const uint8_t b1 = c.u8();
    const int offset_size = (b0 >> 4) & 0xf;
    const int length_size = b0 & 0xf;
    const int base_size = (b1 >> 4) & 0xf;
    const int index_size = (b1 & 0xf);
    if (offset_size > 8 || length_size > 8 || base_size > 8 || index_size > 8) return false;
    const uint32_t count = version < 2 ? c.u16() : c.u32();
    if (count > kMaxItems) return false;
    for (uint32_t i = 0; i < count; ++i) {
        if (!c.need(4)) return false;
        IlocItem item;
        if (version < 2) {
            item.id = c.u16();
        } else {
            if (!c.need(4)) return false;
            item.id = c.u32();
        }
        if (version == 1 || version == 2) {
            if (!c.need(2)) return false;
            item.construction = c.u16() & 0xf;
        }
        if (!c.need(2)) return false;
        (void)c.u16();  // data_reference_index
        item.base = c.uint_n(base_size);
        if (c.off + 2 > c.n) return false;
        const uint16_t extent_count = c.u16();
        if (extent_count > kMaxExtents) return false;
        for (uint16_t k = 0; k < extent_count; ++k) {
            if ((version == 1 || version == 2) && item.construction == 2) {
                (void)c.uint_n(index_size);
            }
            const uint64_t off = c.uint_n(offset_size);
            const uint64_t len = c.uint_n(length_size);
            if (k == 0 && item.construction == 1 && item.extents.empty() && len == 0) {
                // no-op
            }
            item.extents.push_back(Extent{off, len});
        }
        out->push_back(item);
    }
    if (idat_extent) *idat_extent = 0;
    return true;
}

bool tiff_magic(const uint8_t* p, size_t n) {
    if (n < 8) return false;
    if ((p[0] == 'I' && p[1] == 'I' && p[2] == 42 && p[3] == 0) ||
        (p[0] == 'M' && p[1] == 'M' && p[2] == 0 && p[3] == 42)) {
        return true;
    }
    return false;
}

}  // namespace

ExifStatus read_exif(const std::string& path, std::vector<uint8_t>* out,
                     std::string* reason) {
    if (out) out->clear();
    if (reason) reason->clear();
    if (path.empty() || out == nullptr) {
        if (reason) *reason = "args";
        return ExifStatus::Error;
    }
    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_BINARY);
    if (fd < 0) {
        if (reason) *reason = "open";
        return ExifStatus::Error;
    }
    struct stat st {};
    if (::fstat(fd, &st) != 0 || st.st_size < 16) {
        ::close(fd);
        if (reason) *reason = "stat";
        return ExifStatus::Error;
    }
    const uint64_t file_size = static_cast<uint64_t>(st.st_size);
    std::vector<uint8_t> meta;
    Box meta_box;
    if (!find_top_box(fd, file_size, fourcc("meta"), &meta_box, &meta, reason)) {
        ::close(fd);
        if (reason && reason->empty()) *reason = "no_meta";
        return ExifStatus::Error;
    }
    // meta is a FullBox: 4 bytes version/flags precede its children.
    if (meta.size() < 4) {
        ::close(fd);
        if (reason) *reason = "meta_short";
        return ExifStatus::Error;
    }
    const uint64_t meta_data_file_off = static_cast<uint64_t>(meta_box.start) + meta_box.payload;
    uint64_t idat_data_file_off = 0;
    bool have_idat = false;
    std::vector<uint8_t> iinf_buf;
    std::vector<uint8_t> iloc_buf;
    {
        size_t pos = 4;
        while (pos + 8 <= meta.size()) {
            size_t p = pos;
            const Box b = next_box(meta.data(), meta.size(), &p);
            if (b.type == 0 || b.end <= pos) break;
            pos = b.end;
            if (b.type == fourcc("iinf")) {
                iinf_buf.assign(meta.begin() + b.start, meta.begin() + b.end);
            } else if (b.type == fourcc("iloc")) {
                iloc_buf.assign(meta.begin() + b.start, meta.begin() + b.end);
            } else if (b.type == fourcc("idat")) {
                idat_data_file_off = meta_data_file_off + b.payload;
                have_idat = true;
            }
        }
    }
    if (iinf_buf.empty() || iloc_buf.empty()) {
        ::close(fd);
        return ExifStatus::Absent;
    }
    std::vector<ItemInfo> infos;
    if (!parse_iinf(iinf_buf, &infos)) {
        ::close(fd);
        if (reason) *reason = "iinf";
        return ExifStatus::Error;
    }
    uint32_t exif_id = 0;
    for (const ItemInfo& it : infos) {
        if (it.exif && it.id != 0) {
            exif_id = it.id;
            break;
        }
    }
    if (exif_id == 0) {
        ::close(fd);
        return ExifStatus::Absent;
    }
    std::vector<IlocItem> items;
    if (!parse_iloc(iloc_buf, &items, nullptr)) {
        ::close(fd);
        if (reason) *reason = "iloc";
        return ExifStatus::Error;
    }
    const IlocItem* found = nullptr;
    for (const IlocItem& it : items) {
        if (it.id == exif_id) {
            found = &it;
            break;
        }
    }
    if (found == nullptr || found->extents.empty()) {
        ::close(fd);
        if (reason) *reason = "exif_item_missing";
        return ExifStatus::Error;
    }
    std::vector<uint8_t> payload;
    for (const Extent& e : found->extents) {
        if (e.length == 0) continue;
        if (payload.size() + e.length > kMaxExifBytes) {
            ::close(fd);
            if (reason) *reason = "exif_too_large";
            return ExifStatus::Error;
        }
        uint64_t abs_off = 0;
        if (found->construction == 0) {
            abs_off = found->base + e.offset;
        } else if (found->construction == 1 && have_idat) {
            abs_off = idat_data_file_off + found->base + e.offset;
        } else {
            ::close(fd);
            if (reason) *reason = "construction";
            return ExifStatus::Error;
        }
        if (abs_off > file_size || e.length > file_size - abs_off) {
            ::close(fd);
            if (reason) *reason = "extent_bounds";
            return ExifStatus::Error;
        }
        std::vector<uint8_t> part;
        if (!read_at(fd, abs_off, e.length, &part)) {
            ::close(fd);
            if (reason) *reason = "extent_read";
            return ExifStatus::Error;
        }
        payload.insert(payload.end(), part.begin(), part.end());
    }
    ::close(fd);
    if (payload.size() < 12) {
        if (reason) *reason = "exif_short";
        return ExifStatus::Error;
    }
    const uint32_t tiff_off = (static_cast<uint32_t>(payload[0]) << 24) |
                              (static_cast<uint32_t>(payload[1]) << 16) |
                              (static_cast<uint32_t>(payload[2]) << 8) |
                              static_cast<uint32_t>(payload[3]);
    size_t tiff_pos = static_cast<size_t>(-1);
    if (static_cast<uint64_t>(4) + tiff_off + 8 <= payload.size() &&
        tiff_magic(payload.data() + 4 + tiff_off, payload.size() - (4 + tiff_off))) {
        tiff_pos = 4 + tiff_off;
    } else {
        // Some cameras store "Exif\0\0" + TIFF without the 4-byte offset.
        for (size_t i = 0; i + 14 <= payload.size(); ++i) {
            if (std::memcmp(payload.data() + i, "Exif\0\0", 6) == 0 &&
                tiff_magic(payload.data() + i + 6, payload.size() - (i + 6))) {
                tiff_pos = i + 6;
                break;
            }
        }
    }
    if (tiff_pos == static_cast<size_t>(-1)) {
        if (reason) *reason = "tiff";
        return ExifStatus::Error;
    }
    static const uint8_t kHeader[6] = {'E', 'x', 'i', 'f', 0, 0};
    out->insert(out->end(), kHeader, kHeader + sizeof(kHeader));
    out->insert(out->end(), payload.begin() + tiff_pos, payload.end());
    return ExifStatus::Present;
}

bool has_exif(const std::string& path) {
    std::vector<uint8_t> out;
    return read_exif(path, &out, nullptr) == ExifStatus::Present;
}

}  // namespace mgs::heif