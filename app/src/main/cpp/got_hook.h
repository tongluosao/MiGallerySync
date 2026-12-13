// P3.0: GOT slot hook infrastructure for libapp_gallery.so.
//
// A GOT (PLT) slot is a pointer the dynamic linker filled for one imported
// symbol. Overwriting it redirects every call the gallery library makes through
// that slot, and nothing else: no instruction patch, no trampoline, no symbol
// lookup at run time, and restoring the 8 bytes we saved puts the library back
// exactly as it was. On H4 the gallery imports its libc surface through
// .rela.plt (1859 entries, all R_AARCH64_JUMP_SLOT, one slot per symbol), which
// is why this is the cheapest hook class available to us.
//
// Why the dynamic segment instead of section headers
// --------------------------------------------------
// At run time the section header table is *not* mapped: for gallery
// 5.4.2.26-1008-cn e_shoff = 0x25334d8 while the last PT_LOAD ends at file
// offset 0x25333b0, so base + e_shoff is unmapped and reading it faults. The
// PLT relocation table itself is mapped (it lives in the first r-- PT_LOAD), and
// it is reachable through PT_DYNAMIC: DT_JMPREL (0x293860), DT_PLTRELSZ
// (0xae48), DT_SYMTAB (0x308), DT_STRTAB (0x17a20), DT_PLTREL = DT_RELA (7).
// That is the primary parse path here. The on-disk path (section headers are
// present in the file) is kept as a fallback for tooling and tests, and is what
// p3_disasm_gate.py uses.
//
// One more relocation detail that the parse depends on: PT_DYNAMIC lives in a
// writable PT_LOAD and the linker adds the load bias in place to DT_STRTAB /
// DT_SYMTAB / DT_JMPREL at load time, while the r_offset stored in each Rela
// stays link-relative. Both forms are accepted (rel_addr()), so the same parse
// works on the raw file (bias 0) and on the mapped image (bias = load base).
//
// Writing a slot safely
// ---------------------
// gallery 5.4.2.26 sets DT_FLAGS_1 = DF_1_NOW, so the GOT is remapped read-only
// after relocation (-z relro -z now). A write therefore needs
//   mprotect(page, PROT_READ|PROT_WRITE) -> store -> mprotect(page, original)
// and the original protection is read back from /proc/self/maps instead of
// being assumed. The write itself is one aligned 8-byte store through
// __atomic_store_n, followed by a read-back verification: a hook that did not
// land must be reported, never silently assumed.
//
// Everything except the device glue (!_WIN32: /proc/self/maps + mprotect) is
// pure and host-testable: the byte reader is injected (MapsByteReader from
// maps_base.h) and the protection calls are injected (ProtectOps), so the host
// tests exercise the real parse and the real patch path without a device.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "maps_base.h"

namespace mgs::got {

// ---------------------------------------------------------------------------
// ELF constants (MinGW has no <elf.h>, and only these are needed)

constexpr uint16_t kElfClass64 = 2;
constexpr uint16_t kElfMachineAArch64 = 183;
constexpr uint32_t kPtDynamic = 2;
constexpr uint32_t kRelaAarch64JumpSlot = 1026;
constexpr size_t kRelaEntSize = 24;   // Elf64_Rela
constexpr size_t kSymEntSize = 24;    // Elf64_Sym
constexpr size_t kDynEntSize = 16;    // Elf64_Dyn
constexpr uint8_t kElfSymTypeFunc = 2;

// Fixed-layout mirrors of the ELF64 structures we read. They are public so the
// host tests can build a synthetic image with the same layout the parser sees.
namespace elf64 {

struct Ehdr {
    unsigned char e_ident[16];
    uint16_t e_type;
    uint16_t e_machine;
    uint32_t e_version;
    uint64_t e_entry;
    uint64_t e_phoff;
    uint64_t e_shoff;
    uint32_t e_flags;
    uint16_t e_ehsize;
    uint16_t e_phentsize;
    uint16_t e_phnum;
    uint16_t e_shentsize;
    uint16_t e_shnum;
    uint16_t e_shstrndx;
};

struct Phdr {
    uint32_t p_type;
    uint32_t p_flags;
    uint64_t p_offset;
    uint64_t p_vaddr;
    uint64_t p_paddr;
    uint64_t p_filesz;
    uint64_t p_memsz;
    uint64_t p_align;
};

struct Dyn {
    int64_t d_tag;
    uint64_t d_val;
};

struct Rela {
    uint64_t r_offset;
    uint64_t r_info;
    int64_t r_addend;
};

struct Sym {
    uint32_t st_name;
    unsigned char st_info;
    unsigned char st_other;
    uint16_t st_shndx;
    uint64_t st_value;
    uint64_t st_size;
};

}  // namespace elf64

// ---------------------------------------------------------------------------
// Status

enum class GotStatus {
    Ok = 0,
    BadElf,          // not ELF64 aarch64, or program headers unusable
    NoDynamic,       // no PT_DYNAMIC
    NoJmprel,        // DT_JMPREL / DT_PLTRELSZ missing or not a DT_RELA table
    NoSymtab,        // DT_SYMTAB / DT_STRTAB unusable
    ReaderFailed,    // the injected reader refused a required read
    BadReloc,        // a relocation entry is malformed (type != JUMP_SLOT when one was required)
    SymbolNotFound,  // the requested symbol is not in .rela.plt
    SlotMissing,     // the resolved slot address is zero
    TableFull,       // more slots than kMaxSlots
    AlreadyInstalled,
    NotInstalled,
    ProtectFailed,   // mprotect (or the injected make_writable) failed: nothing was written
    WriteFailed,     // the store itself failed
    VerifyFailed,    // read-back differs from the value that was written
    BadArgument,
};
const char* got_status_name(GotStatus status);

// ---------------------------------------------------------------------------
// Parsed dynamic segment

struct ElfDynamic {
    uintptr_t base = 0;
    uint64_t dyn_addr = 0;      // runtime address of PT_DYNAMIC
    uint64_t dyn_size = 0;
    uintptr_t strtab = 0;       // runtime addresses (.rela.plt lives in a mapped PT_LOAD)
    uint64_t strsz = 0;
    uintptr_t symtab = 0;
    uint64_t syment = kSymEntSize;
    uintptr_t jmprel = 0;
    uint64_t pltrelsz = 0;
    uint64_t pltrel = 0;        // 7 = DT_RELA
    uintptr_t rela = 0;
    uint64_t relasz = 0;
    uint64_t relaent = kRelaEntSize;
    uintptr_t pltgot = 0;
    uint64_t phnum = 0;
    // (strtab - symtab) / syment, with sanity checks: lets a symbol lookup walk
    // .dynsym without a section header table.
    uint32_t dynsym_count = 0;
};

// Adds the load bias when v still looks link-relative. On a mapped image the
// DT_* pointers are absolute; on the raw file (bias 0) they are not. Both are
// accepted, which is what lets the host tests run against the shipping .so.
uintptr_t rel_addr(uintptr_t base, uint64_t v);

bool got_parse_dynamic(MapsByteReader reader, void* ctx, uintptr_t base, ElfDynamic* out,
                       GotStatus* status);

// On-disk fallback: section-header based. image is the whole file; base is the
// load bias the offsets are reported against (0 for tooling on the raw file).
struct ElfSections {
    uint64_t base = 0;
    uint64_t rela_plt_off = 0;  // file offset of .rela.plt
    uint64_t rela_plt_size = 0;
    uint64_t dynsym_off = 0;
    uint64_t dynsym_size = 0;
    uint64_t dynstr_off = 0;
    uint64_t dynstr_size = 0;
    uint64_t got_plt_addr = 0;
    uint64_t got_plt_size = 0;
};
bool got_parse_sections(const unsigned char* image, size_t size, ElfSections* out,
                        GotStatus* status);
// File-image variant of the two lookups below (used by the gate script's twin in
// C++ and by host tests; the device uses the dynamic path).
bool got_find_slot_in_file(const unsigned char* image, size_t size, const char* symbol,
                           struct RelaPltSlot* out, GotStatus* status);
bool got_dynsym_find_in_file(const unsigned char* image, size_t size, const char* symbol,
                             uint64_t* value, uint64_t* sym_size, unsigned char* info,
                             GotStatus* status);

// ---------------------------------------------------------------------------
// One PLT slot

// FRB export names are ~94 characters (frbgen_hyper_gallery_ui_wire__...); 128
// keeps the whole name plus room for a future prefix change.
constexpr size_t kMaxSymbolLen = 128;
constexpr size_t kMaxSlots = 32;

struct RelaPltSlot {
    uint32_t index = 0;                    // position in the relocation table
    uint64_t r_offset = 0;                 // link-relative slot address
    uintptr_t slot_addr = 0;               // base + r_offset (rel_addr normalized)
    uint32_t r_type = 0;                   // 1026 = R_AARCH64_JUMP_SLOT
    uint32_t sym_index = 0;
    uint64_t sym_value = 0;
    uint64_t sym_size = 0;
    uintptr_t current = 0;                 // pointer read from the slot (0 when unreadable)
    bool readable = false;
    char symbol[kMaxSymbolLen] = {};
};

// Finds the JUMP_SLOT relocation whose .dynsym name equals symbol exactly.
bool got_find_slot(MapsByteReader reader, void* ctx, const ElfDynamic& dyn, const char* symbol,
                   RelaPltSlot* out, GotStatus* status);

// Enumerates up to cap JUMP_SLOT relocations in table order and returns how many
// were stored. total_jump_slots receives the number present in the table
// (independent of cap) so a caller can report "1859 slots, 2 used".
size_t got_enumerate_slots(MapsByteReader reader, void* ctx, const ElfDynamic& dyn,
                           RelaPltSlot* out, size_t cap, size_t* total_jump_slots,
                           GotStatus* status);

// Exact .dynsym lookup (no relocation table involved). Used by P3.3 to confirm
// get_video_play_info is still the 1464-byte function at 0x160dee8.
bool got_dynsym_find(MapsByteReader reader, void* ctx, const ElfDynamic& dyn, const char* symbol,
                     uint64_t* value, uint64_t* sym_size, unsigned char* info,
                     GotStatus* status);

// ---------------------------------------------------------------------------
// Patch / restore

struct ProtectOps {
    // Makes [addr, len) writable. False = do not write anything.
    bool (*make_writable)(void* ctx, void* addr, size_t len) = nullptr;
    // Re-applies the protection captured by make_writable. False = the slot is
    // patched but the page stayed writable (reported, not fatal).
    bool (*restore)(void* ctx, void* addr, size_t len) = nullptr;
    void* ctx = nullptr;
};

// System page size (sysconf on device, 4096 on the host), cached after the first call.
// mprotect requires addr to be aligned to this value, so the rounding must use it.
uintptr_t got_page_size();
// [lo, hi) covering [addr, addr+len) rounded out to got_page_size().
void got_page_bounds(uintptr_t addr, size_t len, uintptr_t* lo, uintptr_t* hi);

struct PatchResult {
    GotStatus status = GotStatus::Ok;
    uintptr_t before = 0;
    uintptr_t after = 0;
    bool wrote = false;
    bool restore_failed = false;
};

// One aligned 8-byte store with protection bracketing, read-back verification
// and a cache flush. Never writes when make_writable fails or when slot/value
// are null.
PatchResult got_patch_pointer(const ProtectOps& ops, void* slot, void* value);

// Reads the pointer stored in slot (no protection change).
bool got_read_pointer(void* slot, uintptr_t* out);

enum class InstallOutcome {
    Installed = 0,
    DryRun,          // resolved and verified in read-only mode: nothing written
    SlotMissing,
    AlreadyInstalled,
    TableFull,
    ProtectFailed,
    WriteFailed,
    VerifyFailed,
    BadArgument,
};
const char* got_outcome_name(InstallOutcome outcome);

struct ManagedSlot {
    char symbol[kMaxSymbolLen] = {};
    void* slot = nullptr;
    uintptr_t original = 0;
    uintptr_t replacement = 0;
    uint32_t reloc_index = 0;
    bool installed = false;
    bool planned = false;   // dry_run: the patch that would have been written
    bool dry_run = false;
};

// Multi-slot table. Install order is kept; uninstall_all() restores in reverse
// (LIFO) so overlapping patches unwind in the order they were applied.
class GotTable {
  public:
    void set_protect(const ProtectOps& ops) { ops_ = ops; }
    const ProtectOps& protect() const { return ops_; }

    size_t size() const { return count_; }
    bool full() const { return count_ >= kMaxSlots; }
    const ManagedSlot* find(const char* symbol) const;
    const ManagedSlot& at(size_t index) const { return slots_[index]; }
    size_t installed_count() const;

    // known_current is the slot value the caller already read through its own
    // injected reader; when given, the table never dereferences slot itself
    // (that is what makes a dry-run install testable against a file image).
    InstallOutcome install(const char* symbol, void* slot, void* replacement, bool dry_run,
                           uintptr_t* original_out, GotStatus* status,
                           const uintptr_t* known_current = nullptr);

    // Restores the saved pointer. Idempotent: NotInstalled when nothing was
    // installed for that symbol (a dry-run entry is forgotten, not written).
    GotStatus uninstall(const char* symbol);
    // Restores every installed slot in reverse install order. Returns the number
    // of slots written back.
    size_t uninstall_all();
    void clear();

    // "p3_got slots=N installed=M planned=P dry_run=0/1"
    std::string summary() const;

  private:
    ProtectOps ops_{};
    ManagedSlot slots_[kMaxSlots] = {};
    size_t count_ = 0;
};

// ---------------------------------------------------------------------------
// Device glue (not compiled on the host): /proc/self/maps + mprotect.

#if !defined(_WIN32)
struct DeviceProtectCtx {
    uintptr_t page = 0;
    int prot = 1;   // PROT_READ; DF_1_NOW makes the GOT read-only after relocation
    bool known = false;
};
// Reads the current protection of addr from /proc/self/maps. Falls back to
// PROT_READ (relro) when the mapping cannot be found.
ProtectOps got_device_protect_ops(DeviceProtectCtx* ctx);
// Parses /proc/self/maps once and answers the protection of addr. Exposed for
// device diagnostics.
bool got_device_page_prot(uintptr_t addr, int* prot);
// Convenience: resolve + install one symbol from a loaded library. Fills slot
// (with current slot value) and returns the outcome.
InstallOutcome got_device_install(MapsByteReader reader, void* ctx, uintptr_t base,
                                  const char* symbol, void* replacement, bool dry_run,
                                  GotTable* table, RelaPltSlot* slot, GotStatus* status);
#endif

}  // namespace mgs::got
