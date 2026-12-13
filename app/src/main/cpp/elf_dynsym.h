// Minimal ELF64 reader for dynamic symbols.
// Deliberately does not include <elf.h>: the host test toolchain (MinGW) has no
// copy, and we only need a few fixed-layout structures.
#pragma once

#include <cstddef>
#include <cstdint>

namespace mgs {

struct ElfSymInfo {
    uint64_t value = 0;  // st_value; add the library load bias for a runtime address
    uint64_t size = 0;   // st_size
};

// Looks up exact symbol names in .dynsym. Missing names keep value == 0.
// Returns false and fills err when the file cannot be parsed as ELF64.
bool dynsym_find(const char* path, const char* const* names, size_t count,
                 ElfSymInfo* out, char* err, size_t errlen);

// Collects up to max exported symbols whose name contains needle. Returns the
// number written. names is a flat buffer of max * name_stride bytes.
size_t dynsym_match(const char* path, const char* needle, char* names,
                    size_t name_stride, ElfSymInfo* out, size_t max,
                    char* err, size_t errlen);

}  // namespace mgs
