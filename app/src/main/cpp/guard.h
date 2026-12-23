// Engine guard: config, sentinels and the write policy.
// Everything here is fail-safe: any doubt resolves to read_only.
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace mgs {

enum class Mode : int {
    ReadOnly = 0,
    Upload = 1,
    RestoreTest = 2,
    RestoreDcim = 3,
};

// M6 v2 landing policy (restore.mode).
//   Test   - mirror only; the album dirs are never touched (the v1
//            restore_test contract, also forced by Mode::RestoreTest).
//   Mirror - mirror only: <storage>/DCIM/.mgs-mirror/<rel> (hidden dot dir, so
//            the MIUI media scanner never indexes it as a second album).
//   Album  - DCIM/, Pictures/ and Movies/ relative paths go back to
//            <storage>/<rel>, every other path still goes to the mirror.
// Album landing additionally requires restore.allow_album=true; without it the
// run is refused instead of silently falling back (see restore_start_allowed).
enum class RestoreLanding : int {
    Test = 0,
    Mirror = 1,
    Album = 2,
};

constexpr const char* kDefaultDataDir = "/data/data/com.miui.gallery/files/mgs";

// One P2.5 text-rewrite rule (patch.text_rules[]). match/replace are UTF-8 and
// carry no state claim; caller is an optional call-site tag ("" = any).
struct TextRuleConfig {
    std::string match;
    std::string replace;
    std::string caller;
};

struct GuardState {
    Mode mode = Mode::ReadOnly;
    bool safe_lock = false;      // SAFE_LOCK sentinel present
    bool crash_flag = false;     // CRASH sentinel from a previous fatal error
    bool config_present = false;
    bool config_valid = false;
    int config_version = 0;
    char config_err[160] = {};
    // patch section (M5): FRB number rewrite. Disabled unless patch.enabled=true;
    // dry_run defaults to false (not exposed as an ordinary settings switch).
    bool patch_enabled = false;
    bool patch_dry_run = false;
    bool patch_synced_count = false;
    bool patch_cloud_space = false;
    // Offsets are measured in dry-run; -1 means "not measured yet" and makes
    // the write path skip instead of guessing a layout.
    int patch_synced_count_offset = -1;
    int patch_synced_count_width = 8;
    int patch_cloud_total_offset = -1;
    int patch_cloud_used_offset = -1;
    int patch_cloud_width = 8;
    int patch_probe_limit = 5;       // dry-run records per target (0..20)
    int64_t patch_local_media_count = 0;  // upper bound for the count check
    bool wifi_only = true;
    int concurrency = 3;      // upload.concurrency (clamped 1..8)
    // upload section (M3): per-run budget and remote overwrite policy.
    int64_t recheck_id = 0;
    int64_t max_file_bytes = 0;
    int max_files_per_run = 50;     // 0 = unlimited (clamped to 0..100000)
    int64_t max_bytes_per_run = 0;  // 0 = unlimited
    bool overwrite = false;         // upload even when the remote size matches
    // status section (M4): loopback status server port (clamped to 1024..65535).
    int status_port = 39217;
    std::string webdav_url;
    std::string webdav_root;
    std::string webdav_user;
    std::string webdav_pass;  // never logged; use mask_secret()
    // scan section (M1). Disabled unless config.json sets scan.enabled=true;
    // empty dirs/excludes mean the scanner's built-in defaults.
    bool scan_enabled = false;
    std::vector<std::string> scan_dirs;
    // Album picker selection: relative album dirs under /storage/emulated/0.
    // The key's presence (even []) makes it authoritative over scan_dirs;
    // empty means "nothing selected" and uploads/optimisation scan nothing.
    bool scan_albums_configured = false;
    std::vector<std::string> scan_albums;
    int scan_max_new_files = 0;  // 0 means the scanner default
    std::vector<std::string> scan_exclude;
    // restore section (M6): pull files back from WebDAV. Off unless
    // restore.enabled=true; mode=restore_test|restore_dcim selects the root and
    // restore_dcim additionally requires restore.allow_dcim. restore.overwrite
    // is parsed only so it can be reported as ignored: restore never overwrites.
    // OS4 phase 2 watchers. Both are explicit opt-ins (default off): P1a
    // observes automatic-download events, P1c follows gallery_sub.db deletes.
    // Neither starts without an operator switch in config.json.
    bool p1a_enabled = false;  // events.auto_download / events.enabled
    bool p1c_enabled = false;  // trash.watch / trash.enabled

    bool restore_enabled = false;
    RestoreLanding restore_landing = RestoreLanding::Test;  // restore.mode (default test)
    bool restore_album_allowed = false;  // restore.allow_album (default false)
    bool restore_dry_run = false;        // restore.dry_run (default false)
    bool restore_mode_dcim = false;      // legacy restore.mode="dcim" -> album landing
    bool restore_allow_dcim = false;     // legacy alias for allow_album with mode="dcim"
    int restore_max_files = 50;     // 0 = unlimited (clamped to 0..10000)
    int64_t restore_max_bytes = 0;  // 0 = unlimited
    bool restore_overwrite_ignored = false;
    // P2.8 reverse slim: restore.preview_only=true lands the downloaded original
    // and then replaces it in place with the HD preview (EXIF/ICC kept, ledger
    // SLIMMED). Off by default; also needs slim.enabled and slim.dry_run=false.
    bool restore_preview_only = false;

    // OS4 P1b download section. Off unless download.enabled=true; the default is
    // a dry run (decide + ledger only). concurrency is clamped to 1..2 so the
    // download workers never starve the upload queue. OS4 t1: the default
    // landing is the ORIGINAL album (download.mode defaults to "album" and
    // allow_album to true); only an explicit mode="mirror" keeps the pure
    // mirror, and the mirror/conflict fallback dir is the hidden
    // <storage>/DCIM/.mgs-mirror.
    bool download_enabled = false;
    bool download_dry_run = false;
    bool download_album_mode = true;     // download.mode = "album" (default)
    bool download_album_allowed = true;  // download.allow_album (default)
    int download_max_files = 50;          // 0 = unlimited (clamped 0..10000)
    int64_t download_max_bytes = 0;       // 0 = unlimited
    int download_concurrency = 8;         // download.concurrency (clamped 1..16)
    bool download_run_on_start = false;   // module App "download now" entry
    // OS4 t9: test-only acceleration for the native download self-drive cadence
    // (config download.self_drive_test_interval_ms; absent = 600000 ms = 10 min,
    // clamped to 500..600000). No UI maps or exposes it; it only feeds the
    // self-drive log line and host/fixture tests.
    int64_t download_self_drive_interval_ms = 600000;

    // OS4 P2.5 display-layer text rewrite. Off unless patch.text=true; even
    // then patch.text_dry_run defaults to true (sample only). A rule that
    // would claim a backup/sync finished is dropped at load time (plan §8-8).
    bool text_enabled = false;        // patch.text
    bool text_sample_only = false;    // patch.text_dry_run (default false = apply)
    int text_sample_limit = 16;       // patch.text_sample_limit (1..32)
    int text_rate_ms = 250;           // patch.text_rate_ms (50..5000)
    std::vector<TextRuleConfig> text_rules;  // patch.text_rules[]

    // OS4 P2.6 read-only probes. Every switch defaults to off; probe.dry_run
    // must stay true (it is reported, not used to gate a write path: no
    // probe writes anything).
    // OS4 P2.8 native slim (module-driven space optimisation). Off unless
    // slim.enabled=true; slim.dry_run defaults to false. SAFE_LOCK/CRASH veto every run,
    // and gallery.db is never touched: only the uploaded photo files change.
    bool slim_enabled = false;
    bool slim_dry_run = false;
    int slim_min_age_days = 7;               // skip photos newer than this
    int64_t slim_min_bytes = 4LL << 20;      // skip files below 4 MiB
    std::vector<std::string> slim_albums;    // album whitelist ("" = whole root)
    int slim_max_files = 50;                 // 0 = unlimited (clamped 0..10000)
    int64_t slim_max_bytes = 0;              // 0 = engine default budget
    int slim_preview_max_edge = 2560;        // long edge of the preview
    int slim_preview_quality = 84;           // encoder quality
    // P2.9: after tightening an original in place, PUT the 2560px preview to the
    // hidden cloud folder <root>/.mgs-previews/<rel> so a new phone can land it
    // directly (90% less traffic than re-downloading the original). On by
    // default, because it is what makes "preview only" restores cheap; a failed
    // upload only logs a warning and never blocks the local slim pass.
    bool slim_upload_preview = true;

    // OS4 P3.0/P3.1/P3.3. Modules are off by default; dry_run also defaults to
    // false. Key names mirror ui/SettingsMirror.kt exactly
    // (p31.enabled / p31.dry_run / p33.enabled), so the App writes what the
    // engine reads.
    bool p31_enabled = false;    // p31.enabled
    bool p31_dry_run = false;    // p31.dry_run
    bool p31_pull_sync = false;  // p31.pull_sync (false = queue + worker)
    int p31_rate_ms = 250;       // p31.rate_ms (50..5000)
    int p31_max_hits = 64;       // p31.max_hits (1..64)
    int p31_queue = 32;          // p31.queue (1..64)
    bool p33_enabled = false;    // p33.enabled
    int p33_rate_ms = 250;       // p33.rate_ms (0..5000)
    int p33_max_records = 16;    // p33.max_records (1..32)
    // trash.dry_run (P1c remote MOVE). Reported here so one log line can state
    // the whole gate; the mover itself re-reads the portable value from
    // config.json (p1c_read_dry_run) and stays fail-closed on its own.
    bool trash_dry_run = false;

    bool probe_enabled = false;       // probe.enabled
    bool probe_frb = false;           // probe.a_frb_trace
    bool probe_post_cobject = false;  // probe.b_dart_post_cobject
    bool probe_got = false;           // probe.c_got
    bool probe_dry_run = false;       // probe.dry_run
    int probe_limit = 32;             // probe.limit (1..64 events per probe)
    int probe_rate_ms = 250;          // probe.rate_ms (50..5000)
    int probe_frb_max = 8;            // probe.a_max (1..8 export hooks)
    // mgs-meta/2 sidecar (metadata-v2-spec §8, §11). Enabled by default.
    bool meta_enabled = true;
    bool meta_backfill_enabled = true;
    int64_t meta_backfill_interval_ms = 3600000;  // clamped 60000..86400000
    int meta_backfill_max_files = 200;            // 0 = unlimited, clamped 0..100000
    int meta_backfill_throttle_ms = 200;          // clamped 0..10000
    bool meta_restore_enabled = true;
};

// Reads <data_dir>/config.json, SAFE_LOCK and CRASH. Creates data_dir when
// missing. Never throws; a missing/invalid config yields read_only.
GuardState guard_init(const char* data_dir);

const char* mode_name(Mode mode);

// Log-safe form of a secret: "***" when non-empty, "" otherwise. Log sites must
// pass secrets through this (or dav::redact_url for URLs) instead of the value.
const char* mask_secret(const std::string& secret);

// True only when the mode permits writing and path is below one of the roots.
// Rejects any path containing a ".." component.
bool guard_allow_media_write(const GuardState& state, const char* path,
                             const char* const* allowed_roots, size_t root_count);

// Appends one line to <data_dir>/engine.log (0600), rotating at 2 MiB.
void engine_log(const char* data_dir, const char* fmt, ...);

}  // namespace mgs
