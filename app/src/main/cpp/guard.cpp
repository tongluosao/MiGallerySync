#include "guard.h"

#include <cerrno>
#include <chrono>
#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <mutex>

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif

#ifdef _WIN32
#include <direct.h>
#endif

#include "json_lite.h"

namespace mgs {
namespace {

constexpr size_t kMaxConfigBytes = 64 * 1024;
constexpr off_t kMaxLogBytes = 2 * 1024 * 1024;
constexpr int kLogGenerations = 4;  // engine.log + .1 .. .4

std::mutex g_log_mutex;

void join_path(char* out, size_t outlen, const char* dir, const char* name) {
    snprintf(out, outlen, "%s/%s", dir, name);
}

bool ensure_dir(const char* path) {
#ifdef _WIN32
    return _mkdir(path) == 0 || errno == EEXIST;
#else
    return mkdir(path, 0700) == 0 || errno == EEXIST;
#endif
}

bool file_exists(const char* path) { return access(path, F_OK) == 0; }

void set_err(char* dst, size_t dstlen, const char* fmt, ...) {
    if (!dst || !dstlen) return;
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(dst, dstlen, fmt, ap);
    va_end(ap);
}

const char* get_string(const json::Value* obj, const char* key, const char* fallback) {
    if (!obj) return fallback;
    const json::Value* v = obj->find(key);
    if (!v || !v->is_string()) return fallback;
    return v->str.c_str();
}

bool get_bool(const json::Value* obj, const char* key, bool fallback) {
    if (!obj) return fallback;
    const json::Value* v = obj->find(key);
    if (!v || !v->is_bool()) return fallback;
    return v->boolean;
}

int get_int(const json::Value* obj, const char* key, int fallback) {
    if (!obj) return fallback;
    const json::Value* v = obj->find(key);
    if (!v || !v->is_number()) return fallback;
    return static_cast<int>(v->number);
}

int64_t get_int64(const json::Value* obj, const char* key, int64_t fallback) {
    if (!obj) return fallback;
    const json::Value* v = obj->find(key);
    if (!v || !v->is_number()) return fallback;
    return static_cast<int64_t>(v->number);
}

std::vector<std::string> get_string_array(const json::Value* obj, const char* key,
                                           size_t max_count = 32) {
    std::vector<std::string> out;
    if (!obj) return out;
    const json::Value* v = obj->find(key);
    if (!v || !v->is_array()) return out;
    for (const json::Value& item : v->array) {
        if (item.is_string() && !item.str.empty() && out.size() < max_count) out.push_back(item.str);
    }
    return out;
}

std::vector<TextRuleConfig> get_text_rules(const json::Value* obj, const char* key) {
    std::vector<TextRuleConfig> out;
    if (!obj) return out;
    const json::Value* v = obj->find(key);
    if (!v || !v->is_array()) return out;
    for (const json::Value& item : v->array) {
        if (!item.is_object()) continue;
        if (out.size() >= 16) break;  // text_compile_rules enforces the same cap
        TextRuleConfig rule;
        rule.match = get_string(&item, "match", "");
        rule.replace = get_string(&item, "replace", "");
        rule.caller = get_string(&item, "caller", "");
        if (rule.match.empty()) continue;
        out.push_back(std::move(rule));
    }
    return out;
}

bool parse_mode(const char* text, Mode* out) {
    if (strcmp(text, "read_only") == 0) {
        *out = Mode::ReadOnly;
        return true;
    }
    if (strcmp(text, "upload") == 0) {
        *out = Mode::Upload;
        return true;
    }
    if (strcmp(text, "restore_test") == 0) {
        *out = Mode::RestoreTest;
        return true;
    }
    if (strcmp(text, "restore_dcim") == 0) {
        *out = Mode::RestoreDcim;
        return true;
    }
    return false;
}

void rotate_logs(const char* data_dir) {
    char cur[512];
    join_path(cur, sizeof(cur), data_dir, "engine.log");
    struct stat st {};
    if (stat(cur, &st) != 0 || st.st_size < kMaxLogBytes) return;
    for (int i = kLogGenerations - 1; i >= 1; --i) {
        char src[544];
        char dst[544];
        snprintf(src, sizeof(src), "%s.%d", cur, i);
        snprintf(dst, sizeof(dst), "%s.%d", cur, i + 1);
        rename(src, dst);  // best effort: a missing generation is fine
    }
    char first[544];
    snprintf(first, sizeof(first), "%s.1", cur);
    rename(cur, first);
}

// FRB wire structs are 0x180 bytes: an offset outside that range is treated
// as "not measured" so the write path skips instead of guessing a layout.
// 0x17c is the last start a 4-byte value can have; 8-byte writes are checked
// again by frb_span_ok against the actual buffer.
constexpr int kFrbMaxOffset = 0x17c;

int patch_offset(const json::Value* obj, const char* key) {
    const int v = get_int(obj, key, -1);
    if (v < 0 || v > kFrbMaxOffset) return -1;
    return v;
}

int patch_width(const json::Value* obj, const char* key) {
    const int v = get_int(obj, key, 8);
    return (v == 4 || v == 8) ? v : 8;
}

bool path_under(const char* path, const char* root) {
    if (!path || !root || !*root) return false;
    size_t n = strlen(root);
    if (strncmp(path, root, n) != 0) return false;
    return path[n] == '\0' || path[n] == '/';
}

}  // namespace

const char* mask_secret(const std::string& secret) { return secret.empty() ? "" : "***"; }

const char* mode_name(Mode mode) {
    switch (mode) {
        case Mode::ReadOnly: return "read_only";
        case Mode::Upload: return "upload";
        case Mode::RestoreTest: return "restore_test";
        case Mode::RestoreDcim: return "restore_dcim";
    }
    return "read_only";
}

GuardState guard_init(const char* data_dir) {
    GuardState state;
    if (!data_dir || !*data_dir) {
        set_err(state.config_err, sizeof(state.config_err), "no data dir");
        return state;
    }
    if (!ensure_dir(data_dir)) {
        set_err(state.config_err, sizeof(state.config_err), "data dir not writable: %s", strerror(errno));
        return state;
    }
    rotate_logs(data_dir);

    char path[512];
    join_path(path, sizeof(path), data_dir, "config.json");
    state.config_present = file_exists(path);

    if (state.config_present) {
        json::Value root;
        char err[128] = {};
        if (json::parse_file(path, kMaxConfigBytes, &root, err, sizeof(err)) && root.is_object()) {
            state.config_valid = true;
            state.config_version = get_int(&root, "version", 0);

            const json::Value* webdav = root.find("webdav");
            state.webdav_url = get_string(webdav, "url", "");
            state.webdav_root = get_string(webdav, "root", "/MiGallerySync");
            state.webdav_user = get_string(webdav, "user", "");
            state.webdav_pass = get_string(webdav, "pass", "");
            if (state.webdav_root.empty() || state.webdav_root[0] != '/') {
                state.webdav_root = "/MiGallerySync";
            }

            const json::Value* upload = root.find("upload");
            state.max_file_bytes = get_int64(upload, "max_file_bytes", 0);
            state.recheck_id = get_int64(upload, "recheck_id", 0);
            state.wifi_only = get_bool(upload, "wifi_only", true);
            state.concurrency = get_int(upload, "concurrency", 3);
            if (state.concurrency < 1) state.concurrency = 1;
            if (state.concurrency > 8) state.concurrency = 8;
            state.max_files_per_run = get_int(upload, "max_files_per_run", 50);
            if (state.max_files_per_run < 0) state.max_files_per_run = 0;
            if (state.max_files_per_run > 100000) state.max_files_per_run = 100000;
            state.max_bytes_per_run = get_int64(upload, "max_bytes_per_run", 0);
            if (state.max_bytes_per_run < 0) state.max_bytes_per_run = 0;
            state.overwrite = get_bool(upload, "overwrite", false);

            const json::Value* status = root.find("status");
            state.status_port = get_int(status, "port", 39217);
            if (state.status_port < 1024) state.status_port = 1024;
            if (state.status_port > 65535) state.status_port = 65535;

            // M5 patch section. Legacy ui.patch_* keys keep working when the
            // patch section does not carry the sub-switch.
            const json::Value* ui = root.find("ui");
            const json::Value* patch = root.find("patch");
            state.patch_enabled = get_bool(patch, "enabled", false);
            state.patch_dry_run = get_bool(patch, "dry_run", false);
            state.patch_synced_count = get_bool(patch, "synced_count",
                                                get_bool(ui, "patch_synced_count", false));
            state.patch_cloud_space = get_bool(patch, "cloud_space",
                                               get_bool(ui, "patch_cloud_space", false));
            state.patch_synced_count_offset = patch_offset(patch, "synced_count_offset");
            state.patch_synced_count_width = patch_width(patch, "synced_count_width");
            state.patch_cloud_total_offset = patch_offset(patch, "cloud_total_offset");
            state.patch_cloud_used_offset = patch_offset(patch, "cloud_used_offset");
            state.patch_cloud_width = patch_width(patch, "cloud_width");
            state.patch_probe_limit = get_int(patch, "probe_limit", 5);
            if (state.patch_probe_limit < 0) state.patch_probe_limit = 0;
            if (state.patch_probe_limit > 20) state.patch_probe_limit = 20;

            // OS4 phase 2 watchers: explicit opt-in, default off. Unknown or
            // missing sections keep both watchers off.
            const json::Value* events = root.find("events");
            state.p1a_enabled = get_bool(events, "auto_download",
                                         get_bool(events, "enabled", false));
            const json::Value* trash = root.find("trash");
            state.trash_since_ms = get_int64(trash, "since_ms", 0);
            state.p1c_enabled = get_bool(trash, "watch", get_bool(trash, "enabled", false));

            const json::Value* scan = root.find("scan");
            state.scan_enabled = get_bool(scan, "enabled", false);
            state.scan_dirs = get_string_array(scan, "dirs");
            const json::Value* scan_albums_value = scan ? scan->find("albums") : nullptr;
            state.scan_albums_configured = scan_albums_value != nullptr && scan_albums_value->is_array();
            if (state.scan_albums_configured)
                state.scan_albums = get_string_array(scan, "albums", 512);
            state.scan_max_new_files = get_int(scan, "max_new_files", 0);
            if (state.scan_max_new_files < 0) state.scan_max_new_files = 0;
            if (state.scan_max_new_files > 200000) state.scan_max_new_files = 200000;
            state.scan_exclude = get_string_array(scan, "exclude");

            // M6 v2 restore section. mode=test|mirror|album (default test); an
            // unknown value is treated as test, never as album. The legacy
            // mode="dcim" spelling keeps working as an album alias, and then
            // allow_dcim is accepted in place of allow_album.
            const json::Value* restore = root.find("restore");
            state.restore_enabled = get_bool(restore, "enabled", false);
            const std::string restore_mode = get_string(restore, "mode", "test");
            state.restore_mode_dcim = restore_mode == "dcim";
            if (restore_mode == "album" || restore_mode == "dcim") {
                state.restore_landing = RestoreLanding::Album;
            } else if (restore_mode == "mirror") {
                state.restore_landing = RestoreLanding::Mirror;
            } else {
                state.restore_landing = RestoreLanding::Test;
            }
            state.restore_album_allowed = get_bool(restore, "allow_album", false);
            state.restore_allow_dcim = get_bool(restore, "allow_dcim", false);
            if (state.restore_mode_dcim && state.restore_allow_dcim) {
                state.restore_album_allowed = true;
            }
            state.restore_dry_run = get_bool(restore, "dry_run", false);
            state.restore_max_files = get_int(restore, "max_files", 50);
            if (state.restore_max_files < 0) state.restore_max_files = 0;
            if (state.restore_max_files > 10000) state.restore_max_files = 10000;
            state.restore_max_bytes = get_int64(restore, "max_bytes", 0);
            if (state.restore_max_bytes < 0) state.restore_max_bytes = 0;
            // Restore never overwrites. A config that asks for it is not an
            // error, but it is reported so the operator knows it was ignored.
            state.restore_overwrite_ignored = get_bool(restore, "overwrite", false);
            // P2.8: reverse slim on restore. Only the flag is read here; the slim
            // engine itself still requires slim.enabled + slim.dry_run=false.
            state.restore_preview_only = get_bool(restore, "preview_only", false);

            // OS4 P1b download section. OS4 t1: the DEFAULT landing is the
            // original album (guard.download.mode defaults to "album" and
            // allow_album to true), so a normal cloud backfill lands beside the
            // photo it belongs to instead of creating a second album. Only an
            // explicit mode="mirror" asks for the pure mirror, and mode="test"
            // keeps the v1 mirror-only behaviour. The mirror fallback (conflicts)
            // is the hidden <storage>/DCIM/.mgs-mirror.
            const json::Value* download = root.find("download");
            state.download_enabled = get_bool(download, "enabled", false);
            state.download_dry_run = get_bool(download, "dry_run", false);
            const std::string download_mode = get_string(download, "mode", "album");
            state.download_album_mode = download_mode == "album";
            state.download_album_allowed =
                get_bool(download, "allow_album", state.download_album_mode);
            state.download_max_files = get_int(download, "max_files", 50);
            if (state.download_max_files < 0) state.download_max_files = 0;
            if (state.download_max_files > 10000) state.download_max_files = 10000;
            state.download_max_bytes = get_int64(download, "max_bytes", 0);
            if (state.download_max_bytes < 0) state.download_max_bytes = 0;
            state.download_concurrency = get_int(download, "concurrency", 8);
            if (state.download_concurrency < 1) state.download_concurrency = 1;
            if (state.download_concurrency > 16) state.download_concurrency = 16;
            state.download_run_on_start = get_bool(download, "run_on_start", false);
            // OS4 t9: test-only self-drive accelerator (hidden from every UI).
            // Default 600000 ms (10 min, same as OS1/OS3 NativeDownloadHook);
            // clamped to 500..600000 so a bad value can never busy-loop.
            state.download_self_drive_interval_ms =
                get_int64(download, "self_drive_test_interval_ms", 600000);
            if (state.download_self_drive_interval_ms < 500)
                state.download_self_drive_interval_ms = 500;
            if (state.download_self_drive_interval_ms > 600000)
                state.download_self_drive_interval_ms = 600000;

            // OS4 P2.8 native slim. Explicit opt-in; dry_run defaults to false
            // (not a UI switch). slim.enabled=false still means nothing is scanned.
            const json::Value* slim = root.find("slim");
            state.slim_enabled = get_bool(slim, "enabled", false);
            state.slim_dry_run = get_bool(slim, "dry_run", false);
            state.slim_min_age_days = get_int(slim, "min_age_days", 7);
            if (state.slim_min_age_days < 0) state.slim_min_age_days = 0;
            if (state.slim_min_age_days > 3650) state.slim_min_age_days = 3650;
            state.slim_min_bytes = get_int64(slim, "min_bytes", 4LL << 20);
            if (state.slim_min_bytes < 0) state.slim_min_bytes = 0;
            state.slim_albums = get_string_array(slim, "albums", 512);
            state.slim_max_files = get_int(slim, "max_files", 50);
            if (state.slim_max_files < 0) state.slim_max_files = 0;
            if (state.slim_max_files > 10000) state.slim_max_files = 10000;
            state.slim_max_bytes = get_int64(slim, "max_bytes", 0);
            if (state.slim_max_bytes < 0) state.slim_max_bytes = 0;
            state.slim_preview_max_edge = get_int(slim, "preview_max_edge", 2560);
            if (state.slim_preview_max_edge < 320) state.slim_preview_max_edge = 320;
            if (state.slim_preview_max_edge > 4096) state.slim_preview_max_edge = 4096;
            state.slim_preview_quality = get_int(slim, "preview_quality", 84);
            if (state.slim_preview_quality < 40) state.slim_preview_quality = 40;
            if (state.slim_preview_quality > 100) state.slim_preview_quality = 100;
            // P2.9 cloud preview mirror. Default ON: it is what lets a restored
            // phone pull the preview instead of the whole original.
            state.slim_upload_preview = get_bool(slim, "upload_preview", false);

            // mgs-meta/2 sidecar / metadata backfill (metadata-v2-spec §8, §11).
            const json::Value* meta = root.find("meta");
            state.meta_enabled = get_bool(meta, "enabled", true);
            state.meta_backfill_enabled = get_bool(meta, "backfill_enabled", true);
            state.meta_backfill_interval_ms = get_int64(meta, "backfill_interval_ms", 3600000);
            if (state.meta_backfill_interval_ms < 60000) state.meta_backfill_interval_ms = 60000;
            if (state.meta_backfill_interval_ms > 86400000) state.meta_backfill_interval_ms = 86400000;
            state.meta_backfill_max_files = get_int(meta, "backfill_max_files", 200);
            if (state.meta_backfill_max_files < 0) state.meta_backfill_max_files = 0;
            if (state.meta_backfill_max_files > 100000) state.meta_backfill_max_files = 100000;
            state.meta_backfill_throttle_ms = get_int(meta, "backfill_throttle_ms", 200);
            if (state.meta_backfill_throttle_ms < 0) state.meta_backfill_throttle_ms = 0;
            if (state.meta_backfill_throttle_ms > 10000) state.meta_backfill_throttle_ms = 10000;
            state.meta_restore_enabled = get_bool(meta, "restore_enabled", true);

            // OS4 P2.5 text rewrite, nested in the patch section so the same
            // master switch gates it. Off by default; dry_run defaults to false.
            // Only rules from text_rules[] can change anything. Non-neutral
            // wording is rejected in text_compile_rules (reported as dropped).
            // patch.text accepts both spellings: a boolean switch
            // ("text": true) and a nested object
            // ("text": {"enabled": true, "sample_limit": 8, ...}). The nested
            // object wins when present so a config written against the documented
            // patch.text.enabled key is not silently ignored.
            state.text_enabled = get_bool(patch, "text", false);
            state.text_sample_only = get_bool(patch, "text_dry_run", false);
            state.text_sample_limit = get_int(patch, "text_sample_limit", 16);
            state.text_rate_ms = get_int(patch, "text_rate_ms", 250);
            state.text_rules = get_text_rules(patch, "text_rules");
            const json::Value* text_obj = patch ? patch->find("text") : nullptr;
            if (text_obj && text_obj->is_object()) {
                state.text_enabled = get_bool(text_obj, "enabled", state.text_enabled);
                state.text_sample_only = get_bool(text_obj, "dry_run", state.text_sample_only);
                state.text_sample_limit = get_int(text_obj, "sample_limit", state.text_sample_limit);
                state.text_rate_ms = get_int(text_obj, "rate_ms", state.text_rate_ms);
                if (text_obj->find("rules")) {
                    const std::vector<TextRuleConfig> nested = get_text_rules(text_obj, "rules");
                    if (!nested.empty()) state.text_rules = nested;
                }
            }
            if (state.text_sample_limit < 1) state.text_sample_limit = 1;
            if (state.text_sample_limit > 32) state.text_sample_limit = 32;
            if (state.text_rate_ms < 50) state.text_rate_ms = 50;
            if (state.text_rate_ms > 5000) state.text_rate_ms = 5000;

            // OS4 P2.6 read-only probes: every switch defaults to off. dry_run
            // defaults to false and is reported only; no probe has a write path.
            const json::Value* probe = root.find("probe");
            state.probe_enabled = get_bool(probe, "enabled", false);
            state.probe_frb = get_bool(probe, "a_frb_trace", false);
            state.probe_post_cobject = get_bool(probe, "b_dart_post_cobject", false);
            state.probe_got = get_bool(probe, "c_got", false);
            state.probe_dry_run = get_bool(probe, "dry_run", false);
            state.probe_limit = get_int(probe, "limit", 32);
            if (state.probe_limit < 1) state.probe_limit = 1;
            if (state.probe_limit > 64) state.probe_limit = 64;
            state.probe_rate_ms = get_int(probe, "rate_ms", 250);
            if (state.probe_rate_ms < 50) state.probe_rate_ms = 50;
            if (state.probe_rate_ms > 5000) state.probe_rate_ms = 5000;
            state.probe_frb_max = get_int(probe, "a_max", 8);
            if (state.probe_frb_max < 1) state.probe_frb_max = 1;
            if (state.probe_frb_max > 8) state.probe_frb_max = 8;

            // OS4 P3.1 open/openat interposer and P3.3 video probe. Both default
            // to off; dry_run also defaults to false, and every limit is
            // clamped here so a hand-edited config can never widen the ring
            // buffers past what the modules were built and tested for.
            const json::Value* p31 = root.find("p31");
            state.p31_enabled = get_bool(p31, "enabled", false);
            state.p31_dry_run = get_bool(p31, "dry_run", false);
            state.p31_pull_sync = get_bool(p31, "pull_sync", false);
            state.p31_rate_ms = get_int(p31, "rate_ms", 250);
            if (state.p31_rate_ms < 50) state.p31_rate_ms = 50;
            if (state.p31_rate_ms > 5000) state.p31_rate_ms = 5000;
            state.p31_max_hits = get_int(p31, "max_hits", 64);
            if (state.p31_max_hits < 1) state.p31_max_hits = 1;
            if (state.p31_max_hits > 64) state.p31_max_hits = 64;
            state.p31_queue = get_int(p31, "queue", 32);
            if (state.p31_queue < 1) state.p31_queue = 1;
            if (state.p31_queue > 64) state.p31_queue = 64;

            const json::Value* p33 = root.find("p33");
            state.p33_enabled = get_bool(p33, "enabled", false);
            state.p33_rate_ms = get_int(p33, "rate_ms", 250);
            if (state.p33_rate_ms < 0) state.p33_rate_ms = 0;
            if (state.p33_rate_ms > 5000) state.p33_rate_ms = 5000;
            state.p33_max_records = get_int(p33, "max_records", 16);
            if (state.p33_max_records < 1) state.p33_max_records = 1;
            if (state.p33_max_records > 32) state.p33_max_records = 32;

            // P1c remote MOVE: the mover reads the same key through
            // p1c_read_dry_run (fail-closed); parsed here for the init log line.
            state.trash_dry_run = get_bool(trash, "dry_run", false);

            const json::Value* mode = root.find("mode");
            if (!mode || !mode->is_string() || !parse_mode(mode->str.c_str(), &state.mode)) {
                set_err(state.config_err, sizeof(state.config_err), "unknown or missing mode");
                state.config_valid = false;
            }
        } else {
            set_err(state.config_err, sizeof(state.config_err), "config parse: %s", err[0] ? err : "invalid root");
        }
    } else {
        set_err(state.config_err, sizeof(state.config_err), "config absent, default read_only");
    }

    char sentinel[512];
    join_path(sentinel, sizeof(sentinel), data_dir, "SAFE_LOCK");
    state.safe_lock = file_exists(sentinel);
    join_path(sentinel, sizeof(sentinel), data_dir, "CRASH");
    state.crash_flag = file_exists(sentinel);

    if (!state.config_valid || state.safe_lock || state.crash_flag) {
        state.mode = Mode::ReadOnly;
    }
    return state;
}

bool guard_allow_media_write(const GuardState& state, const char* path,
                             const char* const* allowed_roots, size_t root_count) {
    if (state.mode != Mode::RestoreTest && state.mode != Mode::RestoreDcim) return false;
    if (!path || !*path || !allowed_roots) return false;
    if (strstr(path, "/../") || strcmp(path, "..") == 0) return false;
    for (size_t i = 0; i < root_count; ++i) {
        if (path_under(path, allowed_roots[i])) return true;
    }
    return false;
}

void engine_debug_phase(const char* data_dir, const char* operation, const char* phase) {
    if (!data_dir || !*data_dir) return;
    using namespace std::chrono;
    constexpr int64_t window_ms = 30 * 60 * 1000;
    // Read just the diagnostic permission without reinitializing the active engine.
    // The app atomically replaces config.json. Bound polling to once per second.
    static std::mutex mutex;
    static std::string directory;
    static steady_clock::time_point refresh;
    static int64_t until = 0;
    {
        std::lock_guard<std::mutex> lock(mutex);
        const auto tick = steady_clock::now();
        const int64_t now = duration_cast<milliseconds>(system_clock::now().time_since_epoch()).count();
        if (directory != data_dir || tick >= refresh) {
            directory = data_dir;
            refresh = tick + seconds(1);
            until = 0;
            json::Value root;
            char error[128] = {};
            if (json::parse_file((directory + "/config.json").c_str(), kMaxConfigBytes,
                                 &root, error, sizeof(error)) && root.is_object()) {
                const auto* debug = root.find("debug");
                const auto* expiry = debug && debug->is_object() ? debug->find("verbose_until_ms") : nullptr;
                if (expiry && expiry->is_number() && expiry->number > now &&
                    expiry->number <= now + window_ms && std::floor(expiry->number) == expiry->number) {
                    until = static_cast<int64_t>(expiry->number);
                }
            }
        }
        if (now >= until || until > now + window_ms) return;
    }
    engine_log(data_dir, "event=%s_phase level=DEBUG name=%s", operation, phase);
}

void engine_log(const char* data_dir, const char* fmt, ...) {
    if (!data_dir || !*data_dir || !fmt) return;
    char body[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(body, sizeof(body), fmt, ap);
    va_end(ap);

    std::lock_guard<std::mutex> lock(g_log_mutex);
    char path[512];
    join_path(path, sizeof(path), data_dir, "engine.log");
    int fd = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0) return;
    struct stat st {};
    if (fstat(fd, &st) == 0 && st.st_size >= kMaxLogBytes) {
        close(fd);
        rotate_logs(data_dir);
        fd = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
        if (fd < 0) return;
    }
    char line[1280];
    int n = snprintf(line, sizeof(line), "t=%ld pid=%d %s\n",
                     static_cast<long>(time(nullptr)), getpid(), body);
    if (n > 0) {
        size_t off = 0;
        size_t total = static_cast<size_t>(n < static_cast<int>(sizeof(line)) ? n : sizeof(line) - 1);
        while (off < total) {
            ssize_t w = write(fd, line + off, total - off);
            if (w <= 0) break;
            off += static_cast<size_t>(w);
        }
    }
    close(fd);
}

}  // namespace mgs
