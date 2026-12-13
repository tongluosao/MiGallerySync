// P3.0 GOT slot hook infrastructure. See got_hook.h for the design notes
// (why PT_DYNAMIC, why mprotect, why the read-back verification).
#include "got_hook.h"

#include <cstdio>
#include <cstring>
#include <string>

#if !defined(_WIN32)
#include <sys/mman.h>
#include <unistd.h>
#endif

namespace mgs::got {

static_assert(sizeof(elf64::Ehdr) == 64, "Elf64_Ehdr layout");
static_assert(sizeof(elf64::Phdr) == 56, "Elf64_Phdr layout");
static_assert(sizeof(elf64::Dyn) == 16, "Elf64_Dyn layout");
static_assert(sizeof(elf64::Rela) == 24, "Elf64_Rela layout");
static_assert(sizeof(elf64::Sym) == 24, "Elf64_Sym layout");

namespace {

// Bounded object read through the injected reader.
template <typename T>
bool read_obj(MapsByteReader reader, void* ctx, uintptr_t addr, T* out) {
    if (!reader || !out || addr == 0) return false;
    return reader(ctx, addr, reinterpret_cast<unsigned char*>(out), sizeof(T));
}

bool read_u32(MapsByteReader reader, void* ctx, uintptr_t addr, uint32_t* out) {
    if (!reader || !out || addr == 0) return false;
    return reader(ctx, addr, reinterpret_cast<unsigned char*>(out), sizeof(uint32_t));
}

// Reads a NUL-terminated name at addr, at most cap-1 bytes, clamped to limit
// bytes (the remaining .dynstr size). Always NUL-terminates out.
bool read_name(MapsByteReader reader, void* ctx, uintptr_t addr, size_t limit, char* out,
               size_t cap) {
    if (!reader || !out || cap == 0) return false;
    out[0] = '\0';
    size_t want = cap - 1;
    if (limit < want) want = limit;
    if (want == 0) return false;
    unsigned char buf[kMaxSymbolLen];
    if (want > sizeof(buf)) want = sizeof(buf);
    if (!reader(ctx, addr, buf, want)) return false;
    size_t i = 0;
    for (; i < want; ++i) {
        out[i] = static_cast<char>(buf[i]);
        if (buf[i] == 0) return true;
    }
    out[want] = '\0';
    return true;
}

// Reads the 8-byte pointer stored at a slot address through the injected
// reader. Never dereferences the address itself.
bool slot_read(MapsByteReader reader, void* ctx, uintptr_t addr, uintptr_t* out) {
    if (!reader || !out || addr == 0) return false;
    if (addr % sizeof(uintptr_t) != 0) return false;
    unsigned char buf[sizeof(uintptr_t)] = {};
    if (!reader(ctx, addr, buf, sizeof(buf))) return false;
    memcpy(out, buf, sizeof(buf));
    return true;
}

// Reads the st_name of a .dynsym entry and the name it points at.
bool read_sym_name(MapsByteReader reader, void* ctx, const ElfDynamic& dyn, uint32_t sym_index,
                   char* out, size_t cap) {
    if (dyn.dynsym_count != 0 && sym_index >= dyn.dynsym_count) return false;
    const uintptr_t sym_addr = dyn.symtab + static_cast<uintptr_t>(sym_index) * dyn.syment;
    uint32_t st_name = 0;
    if (!read_u32(reader, ctx, sym_addr, &st_name)) return false;
    if (st_name == 0 || st_name >= dyn.strsz) return false;
    return read_name(reader, ctx, dyn.strtab + st_name, static_cast<size_t>(dyn.strsz - st_name),
                     out, cap);
}

}  // namespace

// ---------------------------------------------------------------------------
// Status / outcome names

const char* got_status_name(GotStatus status) {
    switch (status) {
        case GotStatus::Ok: return "ok";
        case GotStatus::BadElf: return "bad_elf";
        case GotStatus::NoDynamic: return "no_dynamic";
        case GotStatus::NoJmprel: return "no_jmprel";
        case GotStatus::NoSymtab: return "no_symtab";
        case GotStatus::ReaderFailed: return "reader_failed";
        case GotStatus::BadReloc: return "bad_reloc";
        case GotStatus::SymbolNotFound: return "symbol_not_found";
        case GotStatus::SlotMissing: return "slot_missing";
        case GotStatus::TableFull: return "table_full";
        case GotStatus::AlreadyInstalled: return "already_installed";
        case GotStatus::NotInstalled: return "not_installed";
        case GotStatus::ProtectFailed: return "protect_failed";
        case GotStatus::WriteFailed: return "write_failed";
        case GotStatus::VerifyFailed: return "verify_failed";
        case GotStatus::BadArgument: return "bad_argument";
    }
    return "unknown";
}

const char* got_outcome_name(InstallOutcome outcome) {
    switch (outcome) {
        case InstallOutcome::Installed: return "installed";
        case InstallOutcome::DryRun: return "dry_run";
        case InstallOutcome::SlotMissing: return "slot_missing";
        case InstallOutcome::AlreadyInstalled: return "already_installed";
        case InstallOutcome::TableFull: return "table_full";
        case InstallOutcome::ProtectFailed: return "protect_failed";
        case InstallOutcome::WriteFailed: return "write_failed";
        case InstallOutcome::VerifyFailed: return "verify_failed";
        case InstallOutcome::BadArgument: return "bad_argument";
    }
    return "unknown";
}

// ---------------------------------------------------------------------------
// Parse

uintptr_t rel_addr(uintptr_t base, uint64_t v) {
    if (base == 0) return static_cast<uintptr_t>(v);
    // The linker rewrites DT_* pointers in place, so on a mapped image they are
    // already absolute and larger than the base. A link-relative value is always
    // smaller than the (high) load address on arm64.
    if (v >= static_cast<uint64_t>(base)) return static_cast<uintptr_t>(v);
    return base + static_cast<uintptr_t>(v);
}

bool got_parse_dynamic(MapsByteReader reader, void* ctx, uintptr_t base, ElfDynamic* out,
                       GotStatus* status) {
    auto fail = [&](GotStatus s) {
        if (status) *status = s;
        return false;
    };
    if (!reader || base == 0 || !out) return fail(GotStatus::BadArgument);
    *out = ElfDynamic{};
    out->base = base;
    out->syment = kSymEntSize;

    elf64::Ehdr eh{};
    if (!read_obj(reader, ctx, base, &eh)) return fail(GotStatus::ReaderFailed);
    if (eh.e_ident[0] != 0x7f || eh.e_ident[1] != 'E' || eh.e_ident[2] != 'L' ||
        eh.e_ident[3] != 'F') {
        return fail(GotStatus::BadElf);
    }
    if (eh.e_ident[4] != kElfClass64) return fail(GotStatus::BadElf);
    if (eh.e_machine != kElfMachineAArch64) return fail(GotStatus::BadElf);
    if (eh.e_phoff == 0 || eh.e_phnum == 0 || eh.e_phentsize < sizeof(elf64::Phdr) ||
        eh.e_phnum > 256) {
        return fail(GotStatus::BadElf);
    }
    out->phnum = eh.e_phnum;

    uintptr_t dyn_addr = 0;
    uint64_t dyn_size = 0;
    for (uint16_t i = 0; i < eh.e_phnum; ++i) {
        const uintptr_t at =
                base + static_cast<uintptr_t>(eh.e_phoff) + static_cast<uintptr_t>(i) * eh.e_phentsize;
        elf64::Phdr ph{};
        if (!read_obj(reader, ctx, at, &ph)) return fail(GotStatus::ReaderFailed);
        if (ph.p_type == kPtDynamic) {
            dyn_addr = base + static_cast<uintptr_t>(ph.p_vaddr);
            dyn_size = ph.p_filesz;
            break;
        }
    }
    if (dyn_addr == 0 || dyn_size < sizeof(elf64::Dyn)) return fail(GotStatus::NoDynamic);
    out->dyn_addr = dyn_addr;
    out->dyn_size = dyn_size;

    uint64_t strtab = 0, strsz = 0, symtab = 0, syment = 0, jmprel = 0, pltrelsz = 0;
    uint64_t pltrel = 0, rela = 0, relasz = 0, relaent = 0, pltgot = 0;
    size_t entries = static_cast<size_t>(dyn_size / sizeof(elf64::Dyn));
    if (entries > 128) entries = 128;
    for (size_t i = 0; i < entries; ++i) {
        elf64::Dyn d{};
        if (!read_obj(reader, ctx, dyn_addr + static_cast<uintptr_t>(i) * sizeof(elf64::Dyn), &d)) {
            return fail(GotStatus::ReaderFailed);
        }
        if (d.d_tag == 0) break;  // DT_NULL
        switch (d.d_tag) {
            case 5: strtab = d.d_val; break;    // DT_STRTAB
            case 10: strsz = d.d_val; break;    // DT_STRSZ
            case 6: symtab = d.d_val; break;    // DT_SYMTAB
            case 11: syment = d.d_val; break;   // DT_SYMENT
            case 23: jmprel = d.d_val; break;   // DT_JMPREL
            case 2: pltrelsz = d.d_val; break;  // DT_PLTRELSZ
            case 20: pltrel = d.d_val; break;   // DT_PLTREL
            case 7: rela = d.d_val; break;      // DT_RELA
            case 8: relasz = d.d_val; break;    // DT_RELASZ
            case 9: relaent = d.d_val; break;   // DT_RELAENT
            case 3: pltgot = d.d_val; break;    // DT_PLTGOT
            default: break;
        }
    }
    if (strtab == 0 || strsz == 0 || symtab == 0) return fail(GotStatus::NoSymtab);
    if (jmprel == 0 || pltrelsz == 0) return fail(GotStatus::NoJmprel);
    if (pltrel != 7) return fail(GotStatus::NoJmprel);      // DT_RELA only
    if (pltrelsz % kRelaEntSize != 0) return fail(GotStatus::NoJmprel);

    out->strtab = rel_addr(base, strtab);
    out->strsz = strsz;
    out->symtab = rel_addr(base, symtab);
    out->syment = syment != 0 ? syment : kSymEntSize;
    out->jmprel = rel_addr(base, jmprel);
    out->pltrelsz = pltrelsz;
    out->pltrel = pltrel;
    out->rela = rela != 0 ? rel_addr(base, rela) : 0;
    out->relasz = relasz;
    out->relaent = relaent != 0 ? relaent : kRelaEntSize;
    out->pltgot = pltgot != 0 ? rel_addr(base, pltgot) : 0;

    if (out->syment < sizeof(elf64::Sym)) return fail(GotStatus::NoSymtab);
    if (out->symtab > out->strtab) return fail(GotStatus::NoSymtab);
    const uint64_t span = static_cast<uint64_t>(out->strtab) - static_cast<uint64_t>(out->symtab);
    if (span % out->syment != 0) return fail(GotStatus::NoSymtab);
    const uint64_t count = span / out->syment;
    if (count == 0 || count > 200000) return fail(GotStatus::NoSymtab);
    out->dynsym_count = static_cast<uint32_t>(count);
    if (status) *status = GotStatus::Ok;
    return true;
}

namespace {

bool find_section(const unsigned char* image, size_t size, const elf64::Ehdr& eh, const char* want,
                  uint64_t* off, uint64_t* sec_size, uint64_t* addr = nullptr) {
    if (eh.e_shoff == 0 || eh.e_shnum == 0 || eh.e_shentsize < 64) return false;
    const uint64_t shnum = eh.e_shnum;
    if (eh.e_shoff + shnum * eh.e_shentsize > size) return false;
    // Section header string table.
    if (eh.e_shstrndx >= shnum) return false;
    auto shdr = [&](uint64_t i, unsigned char* out) {
        memcpy(out, image + eh.e_shoff + i * eh.e_shentsize, 64);
    };
    unsigned char sh[64];
    shdr(eh.e_shstrndx, sh);
    uint64_t str_off = 0, str_size = 0;
    memcpy(&str_off, sh + 24, 8);
    memcpy(&str_size, sh + 32, 8);
    if (str_off + str_size > size) return false;
    for (uint64_t i = 0; i < shnum; ++i) {
        shdr(i, sh);
        uint32_t sh_name = 0;
        memcpy(&sh_name, sh, 4);
        if (sh_name >= str_size) continue;
        const char* nm = reinterpret_cast<const char*>(image + str_off + sh_name);
        const size_t max = static_cast<size_t>(str_size - sh_name);
        if (strnlen(nm, max) >= max) continue;
        if (strcmp(nm, want) != 0) continue;
        memcpy(off, sh + 24, 8);
        memcpy(sec_size, sh + 32, 8);
        if (addr) memcpy(addr, sh + 16, 8);  // sh_addr: for .got.plt this is the vaddr
        return true;
    }
    return false;
}

}  // namespace

bool got_parse_sections(const unsigned char* image, size_t size, ElfSections* out,
                        GotStatus* status) {
    auto fail = [&](GotStatus s) {
        if (status) *status = s;
        return false;
    };
    if (!image || size < sizeof(elf64::Ehdr) || !out) return fail(GotStatus::BadArgument);
    *out = ElfSections{};
    elf64::Ehdr eh{};
    memcpy(&eh, image, sizeof(eh));
    if (eh.e_ident[0] != 0x7f || eh.e_ident[1] != 'E' || eh.e_ident[2] != 'L' ||
        eh.e_ident[3] != 'F' || eh.e_ident[4] != kElfClass64 ||
        eh.e_machine != kElfMachineAArch64) {
        return fail(GotStatus::BadElf);
    }
    uint64_t off = 0, sec = 0;
    if (!find_section(image, size, eh, ".rela.plt", &off, &sec)) return fail(GotStatus::NoJmprel);
    out->rela_plt_off = off;
    out->rela_plt_size = sec;
    if (!find_section(image, size, eh, ".dynsym", &off, &sec)) return fail(GotStatus::NoSymtab);
    out->dynsym_off = off;
    out->dynsym_size = sec;
    if (!find_section(image, size, eh, ".dynstr", &off, &sec)) return fail(GotStatus::NoSymtab);
    out->dynstr_off = off;
    out->dynstr_size = sec;
    uint64_t vaddr = 0;
    if (find_section(image, size, eh, ".got.plt", &off, &sec, &vaddr)) {
        // sh_addr, not sh_offset: on gallery they differ by 0x8000, and callers
        // compare this against runtime slot addresses (base + r_offset).
        out->got_plt_addr = vaddr;
        out->got_plt_size = sec;
    }
    if (out->rela_plt_size % kRelaEntSize != 0) return fail(GotStatus::BadReloc);
    if (status) *status = GotStatus::Ok;
    return true;
}

namespace {

bool file_sym_name(const unsigned char* image, size_t size, const ElfSections& sec, uint32_t index,
                   char* out, size_t cap) {
    out[0] = '\0';
    const uint64_t at = sec.dynsym_off + static_cast<uint64_t>(index) * kSymEntSize;
    if (at + kSymEntSize > size || sec.dynsym_off + sec.dynsym_size > size) return false;
    uint32_t st_name = 0;
    memcpy(&st_name, image + at, 4);
    if (st_name == 0 || st_name >= sec.dynstr_size) return false;
    const char* nm = reinterpret_cast<const char*>(image + sec.dynstr_off + st_name);
    const size_t max = static_cast<size_t>(sec.dynstr_size - st_name);
    const size_t n = strnlen(nm, max);
    if (n >= max || n >= cap) return false;
    memcpy(out, nm, n);
    out[n] = '\0';
    return true;
}

}  // namespace

bool got_find_slot_in_file(const unsigned char* image, size_t size, const char* symbol,
                           RelaPltSlot* out, GotStatus* status) {
    auto fail = [&](GotStatus s) {
        if (status) *status = s;
        return false;
    };
    if (!image || !symbol || !out) return fail(GotStatus::BadArgument);
    ElfSections sec;
    GotStatus st = GotStatus::Ok;
    if (!got_parse_sections(image, size, &sec, &st)) return fail(st);
    const uint64_t count = sec.rela_plt_size / kRelaEntSize;
    for (uint64_t i = 0; i < count; ++i) {
        const uint64_t at = sec.rela_plt_off + i * kRelaEntSize;
        if (at + kRelaEntSize > size) return fail(GotStatus::ReaderFailed);
        elf64::Rela r{};
        memcpy(&r, image + at, sizeof(r));
        if (static_cast<uint32_t>(r.r_info & 0xffffffffu) != kRelaAarch64JumpSlot) continue;
        char nm[kMaxSymbolLen];
        if (!file_sym_name(image, size, sec, static_cast<uint32_t>(r.r_info >> 32), nm, sizeof(nm))) {
            continue;
        }
        if (strcmp(nm, symbol) != 0) continue;
        *out = RelaPltSlot{};
        out->index = static_cast<uint32_t>(i);
        out->r_offset = r.r_offset;
        out->r_type = static_cast<uint32_t>(r.r_info & 0xffffffffu);
        out->sym_index = static_cast<uint32_t>(r.r_info >> 32);
        out->slot_addr = sec.base + static_cast<uintptr_t>(r.r_offset);
        memcpy(out->symbol, nm, strlen(nm) + 1);
        if (status) *status = GotStatus::Ok;
        return true;
    }
    return fail(GotStatus::SymbolNotFound);
}

bool got_dynsym_find_in_file(const unsigned char* image, size_t size, const char* symbol,
                             uint64_t* value, uint64_t* sym_size, unsigned char* info,
                             GotStatus* status) {
    auto fail = [&](GotStatus s) {
        if (status) *status = s;
        return false;
    };
    if (!image || !symbol) return fail(GotStatus::BadArgument);
    ElfSections sec;
    GotStatus st = GotStatus::Ok;
    if (!got_parse_sections(image, size, &sec, &st)) return fail(st);
    const uint64_t count = sec.dynsym_size / kSymEntSize;
    for (uint64_t i = 0; i < count; ++i) {
        char nm[kMaxSymbolLen];
        if (!file_sym_name(image, size, sec, static_cast<uint32_t>(i), nm, sizeof(nm))) continue;
        if (strcmp(nm, symbol) != 0) continue;
        elf64::Sym s{};
        memcpy(&s, image + sec.dynsym_off + i * kSymEntSize, sizeof(s));
        if (value) *value = s.st_value;
        if (sym_size) *sym_size = s.st_size;
        if (info) *info = s.st_info;
        if (status) *status = GotStatus::Ok;
        return true;
    }
    return fail(GotStatus::SymbolNotFound);
}

// ---------------------------------------------------------------------------
// Slot lookups on the mapped image

size_t got_enumerate_slots(MapsByteReader reader, void* ctx, const ElfDynamic& dyn,
                           RelaPltSlot* out, size_t cap, size_t* total_jump_slots,
                           GotStatus* status) {
    if (total_jump_slots) *total_jump_slots = 0;
    if (!reader || !out || cap == 0) {
        if (status) *status = GotStatus::BadArgument;
        return 0;
    }
    const uint64_t count = dyn.pltrelsz / kRelaEntSize;
    size_t stored = 0;
    size_t jump = 0;
    for (uint64_t i = 0; i < count; ++i) {
        elf64::Rela r{};
        if (!read_obj(reader, ctx, dyn.jmprel + static_cast<uintptr_t>(i) * kRelaEntSize, &r)) {
            if (status) *status = GotStatus::ReaderFailed;
            return stored;
        }
        if (static_cast<uint32_t>(r.r_info & 0xffffffffu) != kRelaAarch64JumpSlot) continue;
        ++jump;
        if (stored >= cap) continue;  // keep counting, but do not overrun the caller's buffer
        char nm[kMaxSymbolLen];
        if (!read_sym_name(reader, ctx, dyn, static_cast<uint32_t>(r.r_info >> 32), nm, sizeof(nm))) {
            continue;  // a name we cannot read is a slot we must not touch
        }
        RelaPltSlot& s = out[stored];
        s = RelaPltSlot{};
        s.index = static_cast<uint32_t>(i);
        s.r_offset = r.r_offset;
        s.r_type = static_cast<uint32_t>(r.r_info & 0xffffffffu);
        s.sym_index = static_cast<uint32_t>(r.r_info >> 32);
        s.slot_addr = rel_addr(dyn.base, r.r_offset);
        memcpy(s.symbol, nm, strlen(nm) + 1);
        // The slot value is read through the injected reader, never by
        // dereferencing slot_addr: on the host the "image" is a byte buffer, so
        // slot_addr is only a virtual address the reader may or may not resolve.
        uintptr_t cur = 0;
        if (slot_read(reader, ctx, s.slot_addr, &cur)) {
            s.current = cur;
            s.readable = true;
        }
        ++stored;
    }
    if (total_jump_slots) *total_jump_slots = jump;
    if (status) *status = GotStatus::Ok;
    return stored;
}

bool got_find_slot(MapsByteReader reader, void* ctx, const ElfDynamic& dyn, const char* symbol,
                   RelaPltSlot* out, GotStatus* status) {
    auto fail = [&](GotStatus s) {
        if (status) *status = s;
        return false;
    };
    if (!reader || !symbol || !out) return fail(GotStatus::BadArgument);
    const uint64_t count = dyn.pltrelsz / kRelaEntSize;
    for (uint64_t i = 0; i < count; ++i) {
        elf64::Rela r{};
        if (!read_obj(reader, ctx, dyn.jmprel + static_cast<uintptr_t>(i) * kRelaEntSize, &r)) {
            return fail(GotStatus::ReaderFailed);
        }
        if (static_cast<uint32_t>(r.r_info & 0xffffffffu) != kRelaAarch64JumpSlot) continue;
        char nm[kMaxSymbolLen];
        if (!read_sym_name(reader, ctx, dyn, static_cast<uint32_t>(r.r_info >> 32), nm, sizeof(nm))) {
            continue;
        }
        if (strcmp(nm, symbol) != 0) continue;
        *out = RelaPltSlot{};
        out->index = static_cast<uint32_t>(i);
        out->r_offset = r.r_offset;
        out->r_type = static_cast<uint32_t>(r.r_info & 0xffffffffu);
        out->sym_index = static_cast<uint32_t>(r.r_info >> 32);
        out->slot_addr = rel_addr(dyn.base, r.r_offset);
        memcpy(out->symbol, nm, strlen(nm) + 1);
        uintptr_t cur = 0;
        if (slot_read(reader, ctx, out->slot_addr, &cur)) {
            out->current = cur;
            out->readable = true;
        }
        if (status) *status = GotStatus::Ok;
        return true;
    }
    return fail(GotStatus::SymbolNotFound);
}

bool got_dynsym_find(MapsByteReader reader, void* ctx, const ElfDynamic& dyn, const char* symbol,
                     uint64_t* value, uint64_t* sym_size, unsigned char* info, GotStatus* status) {
    auto fail = [&](GotStatus s) {
        if (status) *status = s;
        return false;
    };
    if (!reader || !symbol) return fail(GotStatus::BadArgument);
    for (uint32_t i = 0; i < dyn.dynsym_count; ++i) {
        char nm[kMaxSymbolLen];
        if (!read_sym_name(reader, ctx, dyn, i, nm, sizeof(nm))) continue;
        if (strcmp(nm, symbol) != 0) continue;
        elf64::Sym s{};
        if (!read_obj(reader, ctx, dyn.symtab + static_cast<uintptr_t>(i) * dyn.syment, &s)) {
            return fail(GotStatus::ReaderFailed);
        }
        if (value) *value = s.st_value;
        if (sym_size) *sym_size = s.st_size;
        if (info) *info = s.st_info;
        if (status) *status = GotStatus::Ok;
        return true;
    }
    return fail(GotStatus::SymbolNotFound);
}

// ---------------------------------------------------------------------------
// Patch / restore

uintptr_t got_page_size() {
#if !defined(_WIN32)
    static std::atomic<uintptr_t> cached{0};
    uintptr_t v = cached.load(std::memory_order_relaxed);
    if (v == 0) {
        long ps = 4096;
#if defined(_SC_PAGESIZE)
        ps = sysconf(_SC_PAGESIZE);
#endif
        if (ps <= 0) ps = 4096;
        v = static_cast<uintptr_t>(ps);
        cached.store(v, std::memory_order_relaxed);
    }
    return v;
#else
    return 4096;
#endif
}

void got_page_bounds(uintptr_t addr, size_t len, uintptr_t* lo, uintptr_t* hi) {
    const uintptr_t ps = got_page_size();
    const uintptr_t first = addr - (addr % ps);
    uintptr_t last = addr + (len == 0 ? 1 : len);
    if (last < addr) last = addr + 1;  // wrap-safe
    const uintptr_t end = (last % ps == 0) ? last : last - (last % ps) + ps;
    if (lo) *lo = first;
    if (hi) *hi = end;
}

bool got_read_pointer(void* slot, uintptr_t* out) {
    if (!slot || !out) return false;
    if (reinterpret_cast<uintptr_t>(slot) % alignof(void*) != 0) return false;
    *out = __atomic_load_n(reinterpret_cast<uintptr_t*>(slot), __ATOMIC_ACQUIRE);
    return true;
}

PatchResult got_patch_pointer(const ProtectOps& ops, void* slot, void* value) {
    PatchResult r;
    if (!slot || !value || !ops.make_writable || !ops.restore) {
        r.status = GotStatus::BadArgument;
        return r;
    }
    if (reinterpret_cast<uintptr_t>(slot) % alignof(void*) != 0) {
        r.status = GotStatus::BadArgument;
        return r;
    }
    uintptr_t* p = reinterpret_cast<uintptr_t*>(slot);
    r.before = __atomic_load_n(p, __ATOMIC_ACQUIRE);
    if (r.before == reinterpret_cast<uintptr_t>(value)) {
        // Already the value we want: nothing to do, and no protection churn.
        r.after = r.before;
        r.status = GotStatus::Ok;
        return r;
    }
    if (!ops.make_writable(ops.ctx, slot, sizeof(void*))) {
        r.status = GotStatus::ProtectFailed;
        return r;
    }
    __atomic_store_n(p, reinterpret_cast<uintptr_t>(value), __ATOMIC_SEQ_CST);
    r.wrote = true;
#if defined(__aarch64__)
    __builtin___clear_cache(reinterpret_cast<char*>(slot),
                            reinterpret_cast<char*>(slot) + sizeof(void*));
#endif
    if (!ops.restore(ops.ctx, slot, sizeof(void*))) r.restore_failed = true;
    r.after = __atomic_load_n(p, __ATOMIC_ACQUIRE);
    if (r.after != reinterpret_cast<uintptr_t>(value)) {
        r.status = GotStatus::VerifyFailed;
        return r;
    }
    r.status = GotStatus::Ok;
    return r;
}

// ---------------------------------------------------------------------------
// Table

const ManagedSlot* GotTable::find(const char* symbol) const {
    if (!symbol) return nullptr;
    for (size_t i = 0; i < count_; ++i) {
        if (strcmp(slots_[i].symbol, symbol) == 0) return &slots_[i];
    }
    return nullptr;
}

size_t GotTable::installed_count() const {
    size_t n = 0;
    for (size_t i = 0; i < count_; ++i) {
        if (slots_[i].installed) ++n;
    }
    return n;
}

InstallOutcome GotTable::install(const char* symbol, void* slot, void* replacement, bool dry_run,
                                 uintptr_t* original_out, GotStatus* status,
                                 const uintptr_t* known_current) {
    auto set = [&](GotStatus s) {
        if (status) *status = s;
        return s;
    };
    if (!symbol || symbol[0] == '\0' || strlen(symbol) >= kMaxSymbolLen || !slot || !replacement) {
        set(GotStatus::BadArgument);
        return InstallOutcome::BadArgument;
    }
    if (find(symbol)) {
        set(GotStatus::AlreadyInstalled);
        return InstallOutcome::AlreadyInstalled;
    }
    if (count_ >= kMaxSlots) {
        set(GotStatus::TableFull);
        return InstallOutcome::TableFull;
    }
    if (!dry_run && (!ops_.make_writable || !ops_.restore)) {
        set(GotStatus::ProtectFailed);
        return InstallOutcome::ProtectFailed;
    }

    ManagedSlot& s = slots_[count_];
    s = ManagedSlot{};
    memcpy(s.symbol, symbol, strlen(symbol) + 1);
    s.slot = slot;
    s.replacement = reinterpret_cast<uintptr_t>(replacement);
    s.dry_run = dry_run;

    if (dry_run) {
        // Read-only mode: resolve and record what would be written. The slot
        // value is read so the caller can see the original pointer.
        uintptr_t cur = 0;
        const bool ok = known_current != nullptr ? (cur = *known_current, true)
                                                : got_read_pointer(slot, &cur);
        s.original = cur;
        s.planned = true;
        s.installed = false;
        ++count_;
        if (original_out) *original_out = cur;
        set(ok ? GotStatus::Ok : GotStatus::ReaderFailed);
        return InstallOutcome::DryRun;
    }

    const PatchResult pr = got_patch_pointer(ops_, slot, replacement);
    if (pr.status != GotStatus::Ok) {
        set(pr.status);
        switch (pr.status) {
            case GotStatus::ProtectFailed: return InstallOutcome::ProtectFailed;
            case GotStatus::BadArgument: return InstallOutcome::BadArgument;
            case GotStatus::VerifyFailed: return InstallOutcome::VerifyFailed;
            default: return InstallOutcome::WriteFailed;
        }
    }
    s.original = pr.before;
    s.planned = true;
    s.installed = true;
    ++count_;
    if (original_out) *original_out = pr.before;
    set(GotStatus::Ok);
    return InstallOutcome::Installed;
}

namespace {

void erase_slot(ManagedSlot* slots, size_t* count, size_t index) {
    for (size_t i = index; i + 1 < *count; ++i) slots[i] = slots[i + 1];
    if (*count > 0) {
        slots[*count - 1] = ManagedSlot{};
        --(*count);
    }
}

}  // namespace

GotStatus GotTable::uninstall(const char* symbol) {
    if (!symbol) return GotStatus::BadArgument;
    for (size_t i = 0; i < count_; ++i) {
        if (strcmp(slots_[i].symbol, symbol) != 0) continue;
        if (!slots_[i].installed) {
            erase_slot(slots_, &count_, i);  // a dry-run/planned entry is just forgotten
            return GotStatus::Ok;
        }
        const PatchResult pr =
                got_patch_pointer(ops_, slots_[i].slot, reinterpret_cast<void*>(slots_[i].original));
        if (pr.status != GotStatus::Ok) return pr.status;
        if (pr.after != slots_[i].original) return GotStatus::VerifyFailed;
        erase_slot(slots_, &count_, i);
        return GotStatus::Ok;
    }
    return GotStatus::NotInstalled;
}

size_t GotTable::uninstall_all() {
    size_t restored = 0;
    for (size_t i = count_; i > 0; --i) {
        ManagedSlot& s = slots_[i - 1];
        if (!s.installed) continue;
        const PatchResult pr = got_patch_pointer(ops_, s.slot, reinterpret_cast<void*>(s.original));
        if (pr.status == GotStatus::Ok && pr.after == s.original) {
            s.installed = false;
            ++restored;
        }
    }
    count_ = 0;
    for (size_t i = 0; i < kMaxSlots; ++i) slots_[i] = ManagedSlot{};
    return restored;
}

void GotTable::clear() {
    count_ = 0;
    for (size_t i = 0; i < kMaxSlots; ++i) slots_[i] = ManagedSlot{};
}

std::string GotTable::summary() const {
    char buf[192];
    snprintf(buf, sizeof(buf), "p3_got slots=%u installed=%u planned=%u dry_run=%d",
             static_cast<unsigned>(count_), static_cast<unsigned>(installed_count()),
             static_cast<unsigned>(count_ - installed_count()),
             count_ != 0 && slots_[count_ - 1].dry_run ? 1 : 0);
    return std::string(buf);
}

// ---------------------------------------------------------------------------
// Device glue

#if !defined(_WIN32)

namespace {

bool device_make_writable(void* ctx, void* addr, size_t len) {
    DeviceProtectCtx* c = static_cast<DeviceProtectCtx*>(ctx);
    uintptr_t lo = 0, hi = 0;
    got_page_bounds(reinterpret_cast<uintptr_t>(addr), len, &lo, &hi);
    int prot = 0;
    if (got_device_page_prot(reinterpret_cast<uintptr_t>(addr), &prot)) {
        if (c) {
            c->prot = prot;
            c->page = lo;
            c->known = true;
        }
    } else if (c) {
        c->prot = PROT_READ;  // DF_1_NOW: the GOT is read-only after relocation
        c->page = lo;
        c->known = false;
    }
    return mprotect(reinterpret_cast<void*>(lo), static_cast<size_t>(hi - lo),
                    PROT_READ | PROT_WRITE) == 0;
}

bool device_restore(void* ctx, void* addr, size_t len) {
    DeviceProtectCtx* c = static_cast<DeviceProtectCtx*>(ctx);
    uintptr_t lo = 0, hi = 0;
    got_page_bounds(reinterpret_cast<uintptr_t>(addr), len, &lo, &hi);
    const int prot = (c && c->known) ? c->prot : PROT_READ;
    return mprotect(reinterpret_cast<void*>(lo), static_cast<size_t>(hi - lo), prot) == 0;
}

}  // namespace

bool got_device_page_prot(uintptr_t addr, int* prot) {
    std::vector<MapsRegion> regions;
    if (maps_read_self(&regions) == 0) return false;
    for (const MapsRegion& r : regions) {
        if (addr < r.start || addr >= r.end) continue;
        int p = 0;
        if (r.perms[0] == 'r') p |= PROT_READ;
        if (r.perms[1] == 'w') p |= PROT_WRITE;
        if (r.perms[2] == 'x') p |= PROT_EXEC;
        if (prot) *prot = p;
        return true;
    }
    return false;
}

ProtectOps got_device_protect_ops(DeviceProtectCtx* ctx) {
    ProtectOps ops;
    ops.make_writable = device_make_writable;
    ops.restore = device_restore;
    ops.ctx = ctx;
    return ops;
}

InstallOutcome got_device_install(MapsByteReader reader, void* ctx, uintptr_t base,
                                  const char* symbol, void* replacement, bool dry_run,
                                  GotTable* table, RelaPltSlot* slot, GotStatus* status) {
    if (!table) {
        if (status) *status = GotStatus::BadArgument;
        return InstallOutcome::BadArgument;
    }
    ElfDynamic dyn;
    GotStatus st = GotStatus::Ok;
    if (!got_parse_dynamic(reader, ctx, base, &dyn, &st)) {
        if (status) *status = st;
        return InstallOutcome::SlotMissing;
    }
    RelaPltSlot found;
    if (!got_find_slot(reader, ctx, dyn, symbol, &found, &st)) {
        if (status) *status = st;
        return InstallOutcome::SlotMissing;
    }
    if (slot) *slot = found;
    if (found.slot_addr == 0) {
        if (status) *status = GotStatus::SlotMissing;
        return InstallOutcome::SlotMissing;
    }
    return table->install(symbol, reinterpret_cast<void*>(found.slot_addr), replacement, dry_run,
                          nullptr, status);
}

#endif  // !_WIN32

}  // namespace mgs::got
