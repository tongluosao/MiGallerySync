#pragma once

#include <algorithm>
#include <cstdint>
#include <string>
#include <sys/stat.h>

namespace mgs {

// Do not persist these values in the seconds-based journal. They identify
// in-place rewrites and atomic replacements within one scan or upload.
struct FileRevision {
    int64_t inode = 0;
    int64_t changed_s = 0;
    int64_t changed_ns = 0;
    int64_t modified_ns = 0;

    template<class Stat> static FileRevision from(const Stat& st) {
        FileRevision r;
        r.inode = st.st_ino;
        r.changed_s = st.st_ctime;
#if defined(__ANDROID__) || defined(__linux__)
        r.changed_ns = st.st_ctim.tv_nsec;
        r.modified_ns = st.st_mtim.tv_nsec;
#endif
        return r;
    }
    bool operator!=(const FileRevision& b) const {
        return inode != b.inode || changed_s != b.changed_s ||
               changed_ns != b.changed_ns || modified_ns != b.modified_ns;
    }
};

inline bool camera_capture(const std::string& path) {
    std::string lower = path;
    for (auto& c : lower) if (c >= 'A' && c <= 'Z') c += 'a' - 'A';
    if (lower.rfind("camera/", 0) == 0 || lower.find("/camera/") != std::string::npos)
        return true;
    if (lower.rfind("dcim/", 0) != 0) return false;
    const auto name = lower.find_last_of('/') + 1;
    return lower.compare(name, 4, "img_") == 0 || lower.compare(name, 4, "vid_") == 0 ||
           lower.compare(name, 6, "mvimg_") == 0;
}

inline int64_t capture_delay_ms(int64_t now, int64_t modified, int64_t changed, int64_t quiet) {
    // Ignore a future EXIF-derived mtime. A restored old mtime cannot hide a new ctime.
    const auto last = std::max(modified <= now ? modified : 0, changed <= now ? changed : 0);
    return last > 0 && now >= last && now - last < quiet ? quiet - (now - last) : 0;
}
}  // namespace mgs
