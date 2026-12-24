#pragma once

// MediaStore visibility for bytes the module lands in an album (download /
// restore / preview replacement).
//
// Xiaomi's gallery engine is native (HyperOS Rust runtime), so a completed
// download that only touches /sdcard is invisible in the gallery app until
// MediaStore has a row for it. The module's Java side only scans restore
// paths while its UI is composed, which never covers background downloads.
// This helper runs inside the gallery process and calls the same HyperOS
// scanner entry the gallery itself uses (libhyper_os_media_public.so,
// media_scanner_connection_scan_file_quietly) with the runtime pointer that
// libapp_gallery.so keeps in its GLOBAL_RUNTIME OnceLock.

#include <string>

namespace mgs::media_scan {

// Pure path filter: a regular album media path under storage_root that
// MediaStore should index. Hidden components (mirror root .mgs-mirror) and
// non-media extensions are rejected.
bool path_allowed(const std::string& abs_path, const std::string& storage_root);

// Host-testable extension check.
bool media_extension(const std::string& path);

// Queue one absolute album path for a scanner call. Never blocks the caller;
// calls outside the gallery process or for a rejected path are no-ops.
void enqueue(const std::string& abs_path, const std::string& storage_root);

// Queue every existing album path recorded in <data_dir>/downloaded_origin.tsv
// so files downloaded by earlier builds (or while scanning was unavailable)
// become visible after the next gallery start. Bounded and fail-open.
void reconcile_origin(const std::string& data_dir, const std::string& storage_root);

// Background sweep of the public album trees (DCIM/Pictures/Movies/Download/
// Documents): normalize capture time (EXIF / filename) for files that predate
// the module or were imported from a backup, then ask MediaStore to rescan
// them. Runs on its own thread; bounded and fail-open.
void reconcile_storage(const std::string& data_dir, const std::string& storage_root);

// Receives one structured, path-free log line per outcome.
void set_logger(void (*logger)(const char* line));

// Directory holding the media_scanned.tsv fingerprint sidecar; set once at init.
void set_data_dir(const std::string& data_dir);

}  // namespace mgs::media_scan
