#include "maps_base.h"

#include <algorithm>
#include <cstdio>
#include <cstring>

#if !defined(_WIN32)
#include <cerrno>
#include <fcntl.h>
#include <sys/uio.h>
#include <unistd.h>
#endif

namespace mgs {
namespace {

bool is_hex(char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
}

int hex_value(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

}  // namespace

bool maps_parse_line(const char* line, MapsRegion* out) {
    if (!line || !out) return false;
    // %llx: uintptr_t is 64-bit on the device but unsigned long is 32-bit on
    // Windows, so the portable spelling matters for the host tests.
    unsigned long long start = 0;
    unsigned long long end = 0;
    unsigned long long offset = 0;
    unsigned long long inode = 0;
    char perms[8] = {};
    char dev[16] = {};
    int consumed = 0;
    const int fields = std::sscanf(line, "%llx-%llx %7s %llx %15s %llu %n", &start, &end, perms,
                                   &offset, dev, &inode, &consumed);
    if (fields < 6 || consumed <= 0) return false;
    if (end <= start) return false;
    if (std::strlen(perms) != 4) return false;
    for (int i = 0; i < 4; ++i) {
        if (perms[i] != '-' && perms[i] != 'r' && perms[i] != 'w' && perms[i] != 'x' &&
            perms[i] != 'p' && perms[i] != 's') {
            return false;
        }
    }
    MapsRegion region;
    region.start = static_cast<uintptr_t>(start);
    region.end = static_cast<uintptr_t>(end);
    region.offset = static_cast<uint64_t>(offset);
    std::memcpy(region.perms, perms, 4);
    region.perms[4] = 0;
    region.inode = static_cast<uint64_t>(inode);
    const char* path = line + consumed;
    while (*path == ' ' || *path == '\t') ++path;
    size_t len = std::strlen(path);
    while (len > 0 && (path[len - 1] == '\n' || path[len - 1] == '\r' || path[len - 1] == ' ')) --len;
    region.path.assign(path, len);
    *out = region;
    return true;
}

size_t maps_parse(const char* text, size_t len, std::vector<MapsRegion>* out) {
    if (!out) return 0;
    out->clear();
    if (!text) return 0;
    size_t pos = 0;
    while (pos < len) {
        size_t eol = pos;
        while (eol < len && text[eol] != '\n') ++eol;
        const size_t line_len = eol - pos;
        if (line_len > 0) {
            std::string line(text + pos, line_len);
            MapsRegion region;
            if (maps_parse_line(line.c_str(), &region)) out->push_back(region);
        }
        pos = eol + 1;
    }
    return out->size();
}

bool maps_path_matches(const std::string& path, const std::string& needle) {
    if (needle.empty()) return false;
    std::string candidate = path;
    const std::string deleted = " (deleted)";
    if (candidate.size() > deleted.size() &&
        candidate.compare(candidate.size() - deleted.size(), deleted.size(), deleted) == 0) {
        candidate.resize(candidate.size() - deleted.size());
    }
    if (candidate == needle) return true;
    const size_t slash = candidate.find_last_of('/');
    const std::string base = slash == std::string::npos ? candidate : candidate.substr(slash + 1);
    if (base == needle) return true;
    // A needle that is itself a suffix ("/lib64/libapp_gallery.so") still matches.
    if (needle.size() < candidate.size() && needle[0] == '/' &&
        candidate.compare(candidate.size() - needle.size(), needle.size(), needle) == 0) {
        return true;
    }
    return false;
}

std::vector<MapsBaseCandidate> maps_base_candidates(const std::vector<MapsRegion>& regions,
                                                    const std::string& needle) {
    // Every mapping of the file contributes a candidate base = start - offset.
    // For the H4 library the executable mapping yields 0x7ad80ac000, which is
    // NOT the load base: that segment has p_offset=0x764000 but is mapped at
    // vaddr 0x768000, so start-offset is 0x4000 too high. The offset==0
    // mapping of the same load (0x7ad80a8000) yields the base that the P0.0
    // byte comparison confirmed. Both are candidates; the ELF header check
    // later rejects the wrong one.
    struct Exec {
        uintptr_t start = 0;
        uint64_t offset = 0;
    };
    std::vector<Exec> execs;
    for (const MapsRegion& region : regions) {
        if (!maps_path_matches(region.path, needle)) continue;
        if (!region.executable() || !region.private_map()) continue;
        execs.push_back(Exec{region.start, region.offset});
    }
    if (execs.empty()) return {};  // no code: this is not a loadable copy

    struct Scored {
        MapsBaseCandidate candidate;
        uintptr_t distance = 0;
        int rank = 2;
    };
    std::vector<Scored> scored;
    constexpr uintptr_t kMaxLoadSpan = 0x40000000;  // 1 GiB between base and code
    for (const MapsRegion& region : regions) {
        if (!maps_path_matches(region.path, needle)) continue;
        if (!region.readable()) continue;
        if (region.start < region.offset) continue;
        // A load base is the start of a file-offset-0 mapping, or the address
        // the executable segment was loaded at (start - offset). The other
        // segments (.data at p_offset 0x76000 etc.) produce meaningless
        // start-offset values that sit closer to the code and would otherwise
        // outrank the real base; skip them.
        if (region.offset != 0 && !region.executable()) continue;
        // Ordering: the file-offset-0 r--p page IS the ELF header page and the
        // load base (t6 device: r--p offset=0 start read 7f 45 4c 46 and its
        // +0x1621fa8 matched the guard), while start-offset of the executable
        // segment can be one page too high when p_vaddr != p_offset. Prefer the
        // header page; the guard check still rejects anything that does not
        // verify.
        const int rank = region.offset != 0 ? 2 : (region.executable() ? 1 : 0);
        const uintptr_t base = region.start - static_cast<uintptr_t>(region.offset);
        uintptr_t best_distance = UINTPTR_MAX;
        Exec best{};
        for (const Exec& exec : execs) {
            if (exec.start < base) continue;
            const uintptr_t distance = exec.start - base;
            if (distance < best_distance) {
                best_distance = distance;
                best = exec;
            }
        }
        // A base whose nearest code is gigabytes away is a duplicate mapping of
        // the same file (H4 has two decoys at 0x7a212dc000 and 0x7a3f9e4000),
        // never this load.
        if (best_distance == UINTPTR_MAX || best_distance > kMaxLoadSpan) continue;
        MapsBaseCandidate candidate;
        candidate.base = base;
        candidate.exec_start = best.start;
        candidate.exec_offset = best.offset;
        candidate.rank = rank;
        scored.push_back(Scored{candidate, best_distance, rank});
    }
    std::sort(scored.begin(), scored.end(), [](const Scored& a, const Scored& b) {
        if (a.rank != b.rank) return a.rank < b.rank;
        if (a.distance != b.distance) return a.distance < b.distance;
        return a.candidate.base < b.candidate.base;
    });
    std::vector<MapsBaseCandidate> out;
    for (const Scored& item : scored) {
        bool duplicate = false;
        for (const MapsBaseCandidate& seen : out) {
            if (seen.base == item.candidate.base) {
                duplicate = true;
                break;
            }
        }
        if (!duplicate) out.push_back(item.candidate);
    }
    return out;
}

bool maps_has_elf_magic(const unsigned char* bytes, size_t len) {
    if (!bytes || len < 4) return false;
    return bytes[0] == 0x7f && bytes[1] == 'E' && bytes[2] == 'L' && bytes[3] == 'F';
}

bool maps_elf_magic(MapsByteReader reader, void* ctx, uintptr_t addr) {
    if (!reader || addr == 0) return false;
    unsigned char header[4] = {};
    if (!reader(ctx, addr, header, sizeof(header))) return false;
    return maps_has_elf_magic(header, sizeof(header));
}

namespace {

// The candidate base must be inside a readable mapping of the library; that
// mapping is the ELF header page (file offset 0) for the real base.
bool base_is_mapped(const std::vector<MapsRegion>& regions, const std::string& needle,
                    uintptr_t base) {
    for (const MapsRegion& region : regions) {
        if (!maps_path_matches(region.path, needle)) continue;
        if (!region.readable()) continue;
        if (region.start <= base && base < region.end) return true;
    }
    return false;
}

}  // namespace

uintptr_t maps_find_base(const std::vector<MapsRegion>& regions, const std::string& needle,
                         MapsByteReader reader, void* ctx) {
    for (const MapsBaseCandidate& candidate : maps_base_candidates(regions, needle)) {
        if (candidate.base == 0) continue;
        if (!base_is_mapped(regions, needle, candidate.base)) continue;
        if (!maps_elf_magic(reader, ctx, candidate.base)) continue;
        return candidate.base;
    }
    return 0;
}

uintptr_t maps_find_verified_base(const std::vector<MapsRegion>& regions, const std::string& needle,
                                  MapsByteReader reader, void* ctx, const ExportGuard* guards,
                                  size_t guard_count, MapsBaseSearchStats* stats) {
    MapsBaseSearchStats local;
    if (stats) *stats = local;
    const std::vector<MapsBaseCandidate> candidates = maps_base_candidates(regions, needle);
    local.candidates = static_cast<int>(candidates.size());
    for (const MapsBaseCandidate& candidate : candidates) {
        if (candidate.base == 0) continue;
        if (!base_is_mapped(regions, needle, candidate.base)) continue;
        if (!maps_elf_magic(reader, ctx, candidate.base)) continue;
        ++local.elf_headers;
        bool all_match = true;
        for (size_t i = 0; i < guard_count; ++i) {
            if (!maps_check_export(reader, ctx, candidate.base, guards[i])) {
                all_match = false;
                break;
            }
        }
        if (!all_match) continue;
        ++local.verified;
        if (stats) *stats = local;
        return candidate.base;
    }
    if (stats) *stats = local;
    return 0;
}

bool maps_check_export(MapsByteReader reader, void* ctx, uintptr_t base,
                       const ExportGuard& guard) {
    if (!reader || base == 0 || guard.len == 0 || guard.len > sizeof(guard.bytes)) return false;
    unsigned char got[16] = {};
    if (!reader(ctx, base + static_cast<uintptr_t>(guard.vaddr), got, guard.len)) return false;
    return std::memcmp(got, guard.bytes, guard.len) == 0;
}

bool maps_parse_guard_words(const char* words, unsigned char* out, size_t cap, size_t* out_len) {
    if (!words || !out || !out_len) return false;
    *out_len = 0;
    size_t produced = 0;
    const char* p = words;
    while (*p) {
        while (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r') ++p;
        if (!*p) break;
        char word[9] = {};
        int n = 0;
        while (is_hex(*p) && n < 8) {
            word[n++] = *p++;
        }
        if (n != 8) return false;  // one AArch64 instruction is exactly 8 hex chars
        if (produced + 4 > cap) return false;
        // Text spells the instruction as a 32-bit value: little-endian bytes.
        for (int b = 3; b >= 0; --b) {
            out[produced++] = static_cast<unsigned char>(hex_value(word[b * 2]) * 16 +
                                                         hex_value(word[b * 2 + 1]));
        }
    }
    *out_len = produced;
    return produced > 0;
}

bool maps_export_guard(uint64_t vaddr, const char* name, const char* words, ExportGuard* out) {
    if (!out) return false;
    ExportGuard guard;
    guard.vaddr = vaddr;
    guard.name = name;
    size_t len = 0;
    if (!maps_parse_guard_words(words, guard.bytes, sizeof(guard.bytes), &len)) return false;
    if (len != sizeof(guard.bytes)) return false;
    guard.len = len;
    *out = guard;
    return true;
}

#if !defined(_WIN32)
size_t maps_read_self(std::vector<MapsRegion>* out) {
    if (!out) return 0;
    out->clear();
    FILE* fp = std::fopen("/proc/self/maps", "re");
    if (!fp) return 0;
    std::string text;
    char buffer[4096];
    size_t n = 0;
    while ((n = std::fread(buffer, 1, sizeof(buffer), fp)) > 0) text.append(buffer, n);
    std::fclose(fp);
    return maps_parse(text.data(), text.size(), out);
}

namespace {
// Diagnostics for the last memory read; written by the device reader, read by
// the base_not_found / mem_unreadable log path.
int g_read_errno = 0;
int g_read_mode = 0;  // 0 none, 1 process_vm_readv, 2 /proc/self/mem
}  // namespace

int maps_last_read_errno() { return g_read_errno; }

const char* maps_read_self_mode() {
    switch (g_read_mode) {
        case 1: return "vm_readv";
        case 2: return "proc_mem";
        default: return "none";
    }
}

bool maps_read_self_mem(void* /*ctx*/, uintptr_t addr, unsigned char* out, size_t len) {
    if (!out || len == 0 || addr == 0) return false;
    // 1) process_vm_readv(getpid(), ...) first: reading our own memory this way
    //    is allowed in the gallery's SELinux domain, whereas /proc/self/mem is
    //    denied there with EACCES (t6 device probe: vmread=4, mem errno=13).
    errno = 0;
    struct iovec local;
    local.iov_base = out;
    local.iov_len = len;
    struct iovec remote;
    remote.iov_base = reinterpret_cast<void*>(addr);
    remote.iov_len = len;
    const ssize_t got = process_vm_readv(getpid(), &local, 1, &remote, 1, 0);
    if (got == static_cast<ssize_t>(len)) {
        g_read_mode = 1;
        g_read_errno = 0;
        return true;
    }
    g_read_errno = errno != 0 ? errno : EFAULT;
    // 2) Fallback: pread on /proc/self/mem (root / permissive contexts, and
    //    older kernels); never fatal on its own.
    errno = 0;
    const int fd = open("/proc/self/mem", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        size_t off = 0;
        bool ok = true;
        while (off < len) {
            const ssize_t n = pread(fd, out + off, len - off, static_cast<off_t>(addr + off));
            if (n <= 0) {
                ok = false;
                break;
            }
            off += static_cast<size_t>(n);
        }
        close(fd);
        if (ok) {
            g_read_mode = 2;
            g_read_errno = 0;
            return true;
        }
        if (errno != 0) g_read_errno = errno;
    } else if (errno != 0) {
        g_read_errno = errno;
    }
    g_read_mode = 0;
    return false;
}
#endif

}  // namespace mgs
