#pragma once
#include "dav.h"
#include <fcntl.h>
#ifdef _WIN32
#include <io.h>
#else
#include <unistd.h>
#endif

namespace mgs::dav {
// The download transport hashes bytes as it streams. Never cache a second copy
// of a large original on a device that may already be low on free space.
inline bool read_original_digest(const Url& url, const Options& options, int64_t size,
                                 std::string* sha, std::string* reason) {
    if (size <= 0 || !sha) return false;
#ifdef _WIN32
    int fd = ::_open("NUL", _O_WRONLY | _O_BINARY);
#else
    int fd = ::open("/dev/null", O_WRONLY | O_CLOEXEC);
#endif
    if (fd < 0) {
        if (reason) *reason = "io";
        return false;
    }
    const Result result = get_to_fd(url, fd, options, size);
#ifdef _WIN32
    ::_close(fd);
#else
    ::close(fd);
#endif
    if (result.error != Error::Ok || result.status != 200 || result.bytes_read != size ||
        result.sha256_hex.size() != 64) {
        if (reason) *reason = result.error == Error::Ok ? "remote_size" : error_name(result.error);
        return false;
    }
    *sha = result.sha256_hex;
    return true;
}
}  // namespace mgs::dav
