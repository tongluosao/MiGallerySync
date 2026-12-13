#include "elf_dynsym.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace mgs {
namespace {

constexpr uint32_t kShtDynsym = 11;
constexpr uint16_t kShnUndef = 0;
constexpr uint8_t kSttSection = 3;
constexpr uint8_t kSttFile = 4;
constexpr size_t kMaxSections = 4096;
constexpr size_t kMinSymEntsize = 24;

#pragma pack(push, 1)
struct Ehdr {
    unsigned char ident[16];
    uint16_t type;
    uint16_t machine;
    uint32_t version;
    uint64_t entry;
    uint64_t phoff;
    uint64_t shoff;
    uint32_t flags;
    uint16_t ehsize;
    uint16_t phentsize;
    uint16_t phnum;
    uint16_t shentsize;
    uint16_t shnum;
    uint16_t shstrndx;
};

struct Shdr {
    uint32_t name;
    uint32_t type;
    uint64_t flags;
    uint64_t addr;
    uint64_t offset;
    uint64_t size;
    uint32_t link;
    uint32_t info;
    uint64_t addralign;
    uint64_t entsize;
};

struct Sym {
    uint32_t name;
    uint8_t info;
    uint8_t other;
    uint16_t shndx;
    uint64_t value;
    uint64_t size;
};
#pragma pack(pop)

static_assert(sizeof(Ehdr) == 64, "ELF64 header layout");
static_assert(sizeof(Shdr) == 64, "ELF64 section header layout");
static_assert(sizeof(Sym) == 24, "ELF64 symbol layout");

class Reader {
public:
    ~Reader() { close(); }

    bool open(const char* path, char* err, size_t errlen) {
        f_ = fopen(path, "rb");
        if (!f_) {
            set_err(err, errlen, "open failed");
            return false;
        }
        if (fseek(f_, 0, SEEK_END) != 0) {
            set_err(err, errlen, "seek failed");
            return false;
        }
        long end = ftell(f_);
        if (end < 0) {
            set_err(err, errlen, "tell failed");
            return false;
        }
        size_ = static_cast<uint64_t>(end);
        return true;
    }

    void close() {
        if (f_) {
            fclose(f_);
            f_ = nullptr;
        }
    }

    uint64_t size() const { return size_; }

    bool read(uint64_t off, void* dst, size_t len, char* err, size_t errlen) {
        if (off > size_ || len > size_ - off) {
            set_err(err, errlen, "range outside file");
            return false;
        }
        if (fseek(f_, static_cast<long>(off), SEEK_SET) != 0) {
            set_err(err, errlen, "seek failed");
            return false;
        }
        return fread(dst, 1, len, f_) == len;
    }

private:
    static void set_err(char* err, size_t errlen, const char* msg) {
        if (err && errlen) snprintf(err, errlen, "%s", msg);
    }
    FILE* f_ = nullptr;
    uint64_t size_ = 0;
};

struct Layout {
    Ehdr eh {};
    Shdr dynsym {};
    Shdr dynstr {};
    uint64_t sym_count = 0;
};

bool load_layout(const char* path, Layout* out, char* err, size_t errlen) {
    Reader r;
    if (!r.open(path, err, errlen)) return false;
    if (!r.read(0, &out->eh, sizeof(out->eh), err, errlen)) return false;

    const unsigned char* id = out->eh.ident;
    if (id[0] != 0x7f || id[1] != 'E' || id[2] != 'L' || id[3] != 'F') {
        if (err && errlen) snprintf(err, errlen, "not an ELF file");
        return false;
    }
    if (id[4] != 2 || id[5] != 1) {  // ELFCLASS64, ELFDATA2LSB
        if (err && errlen) snprintf(err, errlen, "not ELF64 little endian");
        return false;
    }
    if (out->eh.shoff == 0 || out->eh.shnum == 0 || out->eh.shentsize < sizeof(Shdr)) {
        if (err && errlen) snprintf(err, errlen, "no section headers");
        return false;
    }
    if (out->eh.shnum > kMaxSections) {
        if (err && errlen) snprintf(err, errlen, "too many sections");
        return false;
    }
    uint64_t table_bytes = static_cast<uint64_t>(out->eh.shnum) * out->eh.shentsize;
    if (out->eh.shoff > r.size() || table_bytes > r.size() - out->eh.shoff) {
        if (err && errlen) snprintf(err, errlen, "section table outside file");
        return false;
    }

    Shdr* sh = static_cast<Shdr*>(calloc(out->eh.shnum, sizeof(Shdr)));
    if (!sh) {
        if (err && errlen) snprintf(err, errlen, "out of memory");
        return false;
    }
    bool ok = true;
    for (uint16_t i = 0; i < out->eh.shnum && ok; ++i) {
        uint64_t off = out->eh.shoff + static_cast<uint64_t>(i) * out->eh.shentsize;
        ok = r.read(off, &sh[i], sizeof(Shdr), err, errlen);
    }

    bool have_sym = false;
    for (uint16_t i = 0; i < out->eh.shnum; ++i) {
        if (sh[i].type != kShtDynsym) continue;
        if (sh[i].link >= out->eh.shnum) {
            ok = false;
            if (err && errlen) snprintf(err, errlen, "dynsym link out of range");
            break;
        }
        out->dynsym = sh[i];
        out->dynstr = sh[sh[i].link];
        if (out->dynstr.type != 3 /* SHT_STRTAB */) {
            ok = false;
            if (err && errlen) snprintf(err, errlen, "dynstr is not a string table");
            break;
        }
        if (out->dynstr.offset > r.size() || out->dynstr.size > r.size() - out->dynstr.offset ||
            out->dynsym.offset > r.size() || out->dynsym.size > r.size() - out->dynsym.offset) {
            ok = false;
            if (err && errlen) snprintf(err, errlen, "dynsym/dynstr outside file");
            break;
        }
        uint64_t ent = sh[i].entsize ? sh[i].entsize : sizeof(Sym);
        if (ent < kMinSymEntsize) {
            ok = false;
            if (err && errlen) snprintf(err, errlen, "bad dynsym entry size");
            break;
        }
        out->sym_count = sh[i].size / ent;
        have_sym = true;
        break;
    }
    free(sh);
    if (!ok) return false;
    if (!have_sym) {
        if (err && errlen) snprintf(err, errlen, "no .dynsym section");
        return false;
    }
    return true;
}

// Walks exported symbols. Visitor receives a NUL-terminated name and its entry.
template <typename Fn>
bool visit(const char* path, Fn&& fn, char* err, size_t errlen) {
    Layout layout;
    if (!load_layout(path, &layout, err, errlen)) return false;

    Reader r;
    if (!r.open(path, err, errlen)) return false;

    const uint64_t ent = layout.dynsym.entsize ? layout.dynsym.entsize : sizeof(Sym);
    if (layout.sym_count > 65536) layout.sym_count = 65536;  // sanity cap

    char name[512];
    for (uint64_t i = 0; i < layout.sym_count; ++i) {
        Sym sym {};
        uint64_t off = layout.dynsym.offset + i * ent;
        if (!r.read(off, &sym, sizeof(sym), err, errlen)) return false;
        if (sym.shndx == kShnUndef) continue;
        const uint8_t type = sym.info & 0xf;
        if (type == kSttSection || type == kSttFile) continue;
        if (sym.name == 0 || sym.name >= layout.dynstr.size) continue;

        size_t want = 0;
        size_t max = layout.dynstr.size - sym.name;
        if (max > sizeof(name) - 1) max = sizeof(name) - 1;
        if (!r.read(layout.dynstr.offset + sym.name, name, max, err, errlen)) return false;
        name[max] = 0;
        want = strnlen(name, max);
        if (want == 0) continue;
        fn(name, sym);
    }
    return true;
}

}  // namespace

bool dynsym_find(const char* path, const char* const* names, size_t count,
                 ElfSymInfo* out, char* err, size_t errlen) {
    if (!path || !names || !out) {
        if (err && errlen) snprintf(err, errlen, "bad arguments");
        return false;
    }
    for (size_t i = 0; i < count; ++i) out[i] = ElfSymInfo {};
    bool parsed = visit(
        path,
        [&](const char* name, const Sym& sym) {
            for (size_t i = 0; i < count; ++i) {
                if (out[i].value == 0 && strcmp(name, names[i]) == 0) {
                    out[i].value = sym.value;
                    out[i].size = sym.size;
                }
            }
        },
        err, errlen);
    return parsed;
}

size_t dynsym_match(const char* path, const char* needle, char* names,
                    size_t name_stride, ElfSymInfo* out, size_t max,
                    char* err, size_t errlen) {
    if (!path || !needle || !*needle || !names || !out || !max || name_stride == 0) {
        if (err && errlen) snprintf(err, errlen, "bad arguments");
        return 0;
    }
    size_t found = 0;
    bool parsed = visit(
        path,
        [&](const char* name, const Sym& sym) {
            if (found >= max) return;
            if (!strstr(name, needle)) return;
            char* dst = names + found * name_stride;
            snprintf(dst, name_stride, "%s", name);
            out[found].value = sym.value;
            out[found].size = sym.size;
            ++found;
        },
        err, errlen);
    if (!parsed) return 0;
    return found;
}

}  // namespace mgs
