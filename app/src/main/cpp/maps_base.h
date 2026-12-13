// /proc/<pid>/maps parsing and load-base resolution for the gallery libraries.
//
// P0.0 H4 finding (2026-12-12, gallery 5.4.2.26-1008-cn): libapp_gallery.so is
// mapped three times with file offset 0 (0x7a212dc000, 0x7a3f9e4000,
// 0x7ad80a8000) and only the third set has the executable segment
// (0x7ad8810000-0x7ada433000 r-xp off=0x764000). Taking the first offset==0
// mapping yields a base whose "exports" read garbage (1f2003d5... instead of
// d101c3ff...), so every offset into the library would be wrong.
//
// The rule implemented here is the one the device measurement proved:
//   1. every readable mapping of the file contributes a candidate base
//      (start - offset), scored by its distance to the file's executable
//      mapping; a candidate whose nearest code is > 1 GiB away is a duplicate
//      mapping of the same file, not this load (H4 has two such decoys),
//   2. the candidate is accepted only when it is inside a readable mapping of
//      the file and the 4 bytes there are \x7fELF,
//   3. the first 4 instructions of *both* target exports must match at that
//      base (maps_find_verified_base), otherwise nothing is hooked.
// Why not simply base = exec.start - exec.offset? On H4 the executable segment
// has p_offset=0x764000 but is mapped at vaddr 0x768000, so start-offset is
// 0x4000 too high (0x7ad80ac000 instead of 0x7ad80a8000) and every offset
// would miss. The offset==0 mapping of the same load is the base; the ELF
// header check tells the two candidates apart.
//
// Everything here is pure and host-testable: the caller injects the byte
// reader, so the host tests use a fake memory image and the device glue reads
// /proc/self/mem.
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace mgs {

struct MapsRegion {
    uintptr_t start = 0;
    uintptr_t end = 0;
    uint64_t offset = 0;        // file offset of the mapping
    char perms[5] = {};         // "rwxp" order: r, w, x, p/s
    uint64_t inode = 0;
    std::string path;           // trailing " (deleted)" is stripped by matching
    bool readable() const { return perms[0] == 'r'; }
    bool executable() const { return perms[2] == 'x'; }
    bool private_map() const { return perms[3] == 'p'; }
};

// One /proc/<pid>/maps line. Returns false for a malformed line.
bool maps_parse_line(const char* line, MapsRegion* out);
// Parses a whole maps snapshot; malformed lines are skipped. Returns the number
// of regions stored.
size_t maps_parse(const char* text, size_t len, std::vector<MapsRegion>* out);

// True when path matches needle: exact full path, or the needle equals the
// basename (so "libapp_gallery.so" works without knowing the install dir).
bool maps_path_matches(const std::string& path, const std::string& needle);

struct MapsBaseCandidate {
    uintptr_t base = 0;
    uintptr_t exec_start = 0;
    uint64_t exec_offset = 0;
    // 0: start of a file-offset-0 r--p mapping (the ELF header page, the true
    //    load base); 1: start of another file-offset-0 mapping; 2: derived from
    //    an executable segment as start-offset (may be off by a page when
    //    p_vaddr != p_offset). Verified ones are tried in this order.
    int rank = 2;
};
// Candidate load bases derived from the mappings of the file. Offset-0 header
// pages come first (rank 0), executable-segment derivations last, and each
// group is ordered by distance to the code segment; de-duplicated. Not yet
// confirmed by the ELF header.
std::vector<MapsBaseCandidate> maps_base_candidates(const std::vector<MapsRegion>& regions,
                                                    const std::string& needle);

// Injected memory reader: returns true and fills out when [addr, addr+len) is
// readable in the target process.
using MapsByteReader = bool (*)(void* ctx, uintptr_t addr, unsigned char* out, size_t len);

bool maps_has_elf_magic(const unsigned char* bytes, size_t len);
bool maps_elf_magic(MapsByteReader reader, void* ctx, uintptr_t addr);

// First candidate backed by an ELF header. Returns 0 when none passes.
uintptr_t maps_find_base(const std::vector<MapsRegion>& regions, const std::string& needle,
                         MapsByteReader reader, void* ctx);

// First 4 AArch64 instructions (16 bytes) of one export, from P0.0 S2.
struct ExportGuard {
    uint64_t vaddr = 0;
    const char* name = nullptr;
    unsigned char bytes[16] = {};
    size_t len = 16;
};
// True only when the reader delivers guard.len bytes equal to guard.bytes.
bool maps_check_export(MapsByteReader reader, void* ctx, uintptr_t base,
                       const ExportGuard& guard);
// "d101c3ff a9026ffe ..." -> little-endian bytes. Accepts 1..4 words.
bool maps_parse_guard_words(const char* words, unsigned char* out, size_t cap, size_t* out_len);
bool maps_export_guard(uint64_t vaddr, const char* name, const char* words, ExportGuard* out);

struct MapsBaseSearchStats {
    int candidates = 0;    // mapping-derived candidates (after the decoy filter)
    int elf_headers = 0;   // candidates whose first 4 bytes are \x7fELF
    int verified = 0;      // candidates where every export guard matched
};

// Finds a base where the ELF header AND every export guard match. This is what
// the device path calls before installing any hook: a base that passes the
// header check but fails a guard is a different library version, and nothing
// is hooked then. Returns 0 when no candidate verifies.
uintptr_t maps_find_verified_base(const std::vector<MapsRegion>& regions, const std::string& needle,
                                  MapsByteReader reader, void* ctx, const ExportGuard* guards,
                                  size_t guard_count, MapsBaseSearchStats* stats);

// The two P1a set_download_status_callback targets (P0.0 S2: 11/11 byte
// identical, 0 paciasp/bti). Both must be hooked or download events are lost.
constexpr uint64_t kAppSetDownloadStatusCallbackVaddr = 0x1621fa8;
constexpr uint64_t kDartSetDownloadStatusCallbackVaddr = 0x166b044;
constexpr const char* kSetDownloadStatusCallbackWords =
        "d101c3ff a9026ffe a90367fa a9045ff8";

#if !defined(_WIN32)
// Device glue: reads /proc/self/maps and the target's memory. The memory reader
// tries process_vm_readv(self) first, because /proc/self/mem is denied by
// SELinux in the gallery's u:r:platform_app_36:s0 domain (EACCES, t6 device
// probe), and falls back to pread on /proc/self/mem. The reader signature
// matches MapsByteReader so it can be passed directly to maps_find_base().
size_t maps_read_self(std::vector<MapsRegion>* out);
bool maps_read_self_mem(void* ctx, uintptr_t addr, unsigned char* out, size_t len);
// Diagnostics for base_not_found / mem_unreadable: errno of the last failed
// memory read (0 after a success) and which mechanism served the last read
// ("vm_readv", "proc_mem", or "none").
int maps_last_read_errno();
const char* maps_read_self_mode();
#endif

}  // namespace mgs
