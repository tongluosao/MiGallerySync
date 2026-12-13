#pragma once
#include <cstddef>
#include <cstdint>

namespace mgs {

// Resolve symbols out of the .gnu_debugdata mini ELF inside a shared library.
// path: on-disk path of the loaded library; bias: load bias (link_map l_addr).
// The file is read and decompressed once for all requested names. Missing
// symbols keep address 0. Returns false and fills err when the file itself
// cannot be parsed; never throws.
bool resolve_mini_debug_symbols(const char* path, uint64_t bias,
                                const char* const* symbols, size_t symbol_count,
                                uintptr_t* addresses, uint64_t* symbol_sizes,
                                char* err, size_t err_len);

// Single-symbol convenience wrapper.
bool resolve_mini_debug_symbol(const char* path, uint64_t bias, const char* symbol,
                               uintptr_t* address, uint64_t* symbol_size,
                               char* err, size_t err_len);

}  // namespace mgs
