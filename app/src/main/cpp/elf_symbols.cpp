#include "elf_symbols.h"

#include <elf.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cstdio>
#include <cstring>
#include <vector>

#ifndef O_BINARY
#define O_BINARY 0
#endif

extern "C" {
#include "xz_config.h"
#include "xz.h"
}

namespace mgs {
namespace {

constexpr size_t kMaxUncompressed = 64u * 1024 * 1024;

void set_err(char* err, size_t err_len, const char* msg) {
    if (err && err_len) snprintf(err, err_len, "%s", msg);
}

bool read_file(const char* path, std::vector<uint8_t>* out, char* err, size_t err_len) {
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_BINARY);
    if (fd < 0) { set_err(err, err_len, "open failed"); return false; }
    struct stat st {};
    if (fstat(fd, &st) != 0 || st.st_size <= 0 || st.st_size > 256 * 1024 * 1024) {
        close(fd);
        set_err(err, err_len, "fstat failed");
        return false;
    }
    out->resize(static_cast<size_t>(st.st_size));
    size_t off = 0;
    while (off < out->size()) {
        ssize_t n = read(fd, out->data() + off, out->size() - off);
        if (n <= 0) break;
        off += static_cast<size_t>(n);
    }
    close(fd);
    if (off != out->size()) { set_err(err, err_len, "short read"); return false; }
    return true;
}

uint32_t xz_dict_size(const uint8_t* in, size_t size) {
    // .xz stream header is 12 bytes; block header follows.
    if (size < 12 + 4) return 8u * 1024 * 1024;
    size_t pos = 12;
    uint8_t header_byte = in[pos];
    size_t block_header = (static_cast<size_t>(header_byte) + 1) * 4;
    if (pos + block_header > size) return 8u * 1024 * 1024;
    uint8_t flags = in[pos + 1];
    size_t filters = (flags & 0x03u) + 1;
    size_t p = pos + 2;
    size_t end = pos + block_header;
    for (size_t i = 0; i < filters && p + 2 <= end; ++i) {
        uint8_t id = in[p++];
        uint8_t props_size = in[p++];
        if (p + props_size > end) break;
        if (id == 0x21 && props_size == 1) {
            uint8_t d = in[p];
            unsigned shift = static_cast<unsigned>(d / 2) + 11;
            if (shift >= 32) return 8u * 1024 * 1024;
            uint64_t dict = (2u | (d & 1u)) << shift;
            if (dict > 512u * 1024 * 1024) return 8u * 1024 * 1024;
            return static_cast<uint32_t>(dict);
        }
        p += props_size;
    }
    return 8u * 1024 * 1024;
}

void ensure_crc_tables() {
    // xz-embedded keeps its CRC tables in RAM; build them once before any
    // checksum verification (xz_dec_init() does not initialize them).
    static const bool ready = [] {
        xz_crc32_init();
        xz_crc64_init();
        return true;
    }();
    (void)ready;
}

bool xz_decompress(const uint8_t* in, size_t in_size, std::vector<uint8_t>* out) {
    ensure_crc_tables();
    uint32_t dict = xz_dict_size(in, in_size);
    xz_dec* dec = xz_dec_init(XZ_PREALLOC, dict);
    if (!dec) return false;
    out->clear();
    std::vector<uint8_t> chunk(256 * 1024);
    xz_buf buf {};
    buf.in = in;
    buf.in_pos = 0;
    buf.in_size = in_size;
    bool ok = false;
    for (;;) {
        buf.out = chunk.data();
        buf.out_pos = 0;
        buf.out_size = chunk.size();
        xz_ret ret = xz_dec_run(dec, &buf);
        if (buf.out_pos) out->insert(out->end(), chunk.data(), chunk.data() + buf.out_pos);
        if (out->size() > kMaxUncompressed) break;
        if (ret == XZ_STREAM_END) { ok = true; break; }
        if (ret != XZ_OK && ret != XZ_BUF_ERROR) break;
        if (ret == XZ_BUF_ERROR && buf.out_pos != chunk.size()) break;
        if (buf.in_pos == buf.in_size && buf.out_pos != chunk.size()) break;
    }
    xz_dec_end(dec);
    return ok;
}

struct Section {
    uint64_t offset;
    uint64_t size;
    uint32_t name;
};

bool parse_sections(const std::vector<uint8_t>& elf, std::vector<Section>* sections,
                    uint64_t* shstr_off, uint64_t* shstr_size) {
    if (elf.size() < sizeof(Elf64_Ehdr)) return false;
    Elf64_Ehdr eh {};
    memcpy(&eh, elf.data(), sizeof(eh));
    if (memcmp(eh.e_ident, ELFMAG, SELFMAG) != 0 || eh.e_ident[EI_CLASS] != ELFCLASS64) return false;
    if (eh.e_shentsize != sizeof(Elf64_Shdr) || eh.e_shnum == 0) return false;
    if (eh.e_shoff > elf.size() || elf.size() - eh.e_shoff < static_cast<size_t>(eh.e_shnum) * sizeof(Elf64_Shdr)) return false;
    sections->resize(eh.e_shnum);
    for (size_t i = 0; i < eh.e_shnum; ++i) {
        Elf64_Shdr sh {};
        memcpy(&sh, elf.data() + eh.e_shoff + i * sizeof(Elf64_Shdr), sizeof(sh));
        (*sections)[i] = {sh.sh_offset, sh.sh_size, sh.sh_name};
    }
    if (eh.e_shstrndx >= eh.e_shnum) return false;
    const Section& str = (*sections)[eh.e_shstrndx];
    if (str.offset > elf.size() || elf.size() - str.offset < str.size) return false;
    *shstr_off = str.offset;
    *shstr_size = str.size;
    return true;
}

bool section_by_name(const std::vector<uint8_t>& elf, const std::vector<Section>& sections,
                     uint64_t shstr_off, uint64_t shstr_size, const char* name,
                     const uint8_t** data, size_t* size) {
    for (const Section& s : sections) {
        if (s.name >= shstr_size) continue;
        const char* n = reinterpret_cast<const char*>(elf.data() + shstr_off + s.name);
        if (strcmp(n, name) != 0) continue;
        if (s.offset > elf.size() || elf.size() - s.offset < s.size) return false;
        *data = elf.data() + s.offset;
        *size = static_cast<size_t>(s.size);
        return true;
    }
    return false;
}

}  // namespace

bool resolve_mini_debug_symbols(const char* path, uint64_t bias,
                                const char* const* symbols, size_t symbol_count,
                                uintptr_t* addresses, uint64_t* symbol_sizes,
                                char* err, size_t err_len) {
    if (!symbols || !addresses || symbol_count == 0) return false;
    for (size_t i = 0; i < symbol_count; ++i) {
        addresses[i] = 0;
        if (symbol_sizes) symbol_sizes[i] = 0;
    }
    std::vector<uint8_t> elf;
    if (!read_file(path, &elf, err, err_len)) return false;

    std::vector<Section> sections;
    uint64_t shstr_off = 0, shstr_size = 0;
    if (!parse_sections(elf, &sections, &shstr_off, &shstr_size)) {
        set_err(err, err_len, "bad outer ELF");
        return false;
    }
    const uint8_t* debug_data = nullptr;
    size_t debug_size = 0;
    if (!section_by_name(elf, sections, shstr_off, shstr_size, ".gnu_debugdata", &debug_data, &debug_size)) {
        set_err(err, err_len, "no .gnu_debugdata");
        return false;
    }
    std::vector<uint8_t> mini;
    if (!xz_decompress(debug_data, debug_size, &mini)) {
        set_err(err, err_len, "xz decode failed");
        return false;
    }
    std::vector<Section> msections;
    uint64_t mstr_off = 0, mstr_size = 0;
    if (!parse_sections(mini, &msections, &mstr_off, &mstr_size)) {
        set_err(err, err_len, "bad mini ELF");
        return false;
    }
    Elf64_Ehdr mini_eh {};
    if (mini.size() < sizeof(mini_eh)) { set_err(err, err_len, "bad mini ELF"); return false; }
    memcpy(&mini_eh, mini.data(), sizeof(mini_eh));
    size_t found = 0;
    for (size_t i = 0; i < msections.size(); ++i) {
        Elf64_Shdr sh {};
        // Re-read the section header to get sh_type/sh_link; parse_sections only kept basics.
        const Elf64_Ehdr& eh = mini_eh;
        memcpy(&sh, mini.data() + eh.e_shoff + i * sizeof(Elf64_Shdr), sizeof(sh));
        if (sh.sh_type != SHT_SYMTAB) continue;
        if (sh.sh_link >= msections.size()) continue;
        const Section& str = msections[sh.sh_link];
        if (str.offset > mini.size() || mini.size() - str.offset < str.size) continue;
        if (sh.sh_offset > mini.size() || mini.size() - sh.sh_offset < sh.sh_size) continue;
        const size_t count = sh.sh_size / sizeof(Elf64_Sym);
        for (size_t j = 0; j < count; ++j) {
            Elf64_Sym sym {};
            memcpy(&sym, mini.data() + sh.sh_offset + j * sizeof(Elf64_Sym), sizeof(sym));
            if (sym.st_name == 0 || sym.st_name >= str.size) continue;
            const char* name = reinterpret_cast<const char*>(mini.data() + str.offset + sym.st_name);
            for (size_t k = 0; k < symbol_count; ++k) {
                if (addresses[k] != 0 || strcmp(name, symbols[k]) != 0) continue;
                addresses[k] = static_cast<uintptr_t>(bias + sym.st_value);
                if (symbol_sizes) symbol_sizes[k] = sym.st_size;
                ++found;
            }
        }
    }
    if (found == 0) {
        set_err(err, err_len, "symbols not found");
        return false;
    }
    return true;
}

bool resolve_mini_debug_symbol(const char* path, uint64_t bias, const char* symbol,
                               uintptr_t* address, uint64_t* symbol_size,
                               char* err, size_t err_len) {
    if (!symbol) return false;
    const char* symbols[1] = {symbol};
    uintptr_t addresses[1] = {0};
    uint64_t sizes[1] = {0};
    if (!resolve_mini_debug_symbols(path, bias, symbols, 1, addresses, sizes, err, err_len)) return false;
    if (address) *address = addresses[0];
    if (symbol_size) *symbol_size = sizes[0];
    return addresses[0] != 0;
}

}  // namespace mgs

extern "C" {
// Keep a C-visible wrapper for easier testing from native_init.
int mgs_resolve_symbol_c(const char* path, uint64_t bias, const char* symbol,
                         uintptr_t* address, uint64_t* symbol_size,
                         char* err, size_t err_len) {
    return mgs::resolve_mini_debug_symbol(path, bias, symbol, address, symbol_size, err, err_len) ? 1 : 0;
}
}
