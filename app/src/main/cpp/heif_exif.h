#pragma once

// Minimal HEIF/HEIC metadata reader for the Exif item. Pure file I/O so the
// host tests can compile it without Android headers.
//
// The module's preview encoder used to look for the literal "Exif\0\0" in
// the first 512 KiB of a source HEIC. Xiaomi's camera stores the Exif item as
// a normal HEIF item (in iinf/iloc) whose payload can sit far into mdat, past
// the scan window; the item *name* in iinf also contains the same literal near
// the file head, which made the old check report Exif while extraction found
// nothing. This reader follows iinf -> iloc -> item extents instead.

#include <cstdint>
#include <string>
#include <vector>

namespace mgs::heif {

enum class ExifStatus {
    Absent,  // parsed the container and found no Exif item
    Present, // returned "Exif\0\0" + TIFF bytes in *out
    Error,   // malformed/unsupported container, or the Exif item is unreadable
};

// Reads the Exif item of a HEIF/HEIC file. On Present, *out is the exact block
// an AMediaMuxer Exif sample expects: "Exif\0\0" followed by the TIFF header
// and all IFDs. reason receives a short code on Error.
ExifStatus read_exif(const std::string& path, std::vector<uint8_t>* out,
                     std::string* reason);

// Convenience for metadata-preservation checks: true only on Present.
bool has_exif(const std::string& path);

}  // namespace mgs::heif
