// P1c: second-level trash (recycle bin) awareness, dry-run first.
//
// P0.0 S1 correction (H4, gallery 5.4.2.26-1008-cn): gallery.db has NO trash
// table and NO is_trashed column (0 rows in sqlite_master, 0 in
// pragma_table_info). The delete business rows live in gallery_sub.db:
//   DeleteRecord(_id,timestamp,reason,filePath,tag,isThumbnailFile)  14 rows
//   TrashSyncTag(_id,accountName,accountType,syncTag,isContinue)      1 row
// while the MediaStore mirror (external.db files.is_trashed) belongs to the
// media provider and is not readable from the gallery uid. So this module:
//   * watches gallery_sub.db-wal (directory watch: the WAL is recreated on
//     checkpoint, a watch on the inode would go silent),
//   * reads DeleteRecord with a READONLY short connection and a schema probe
//     plus column whitelist (Xiaomi renames columns between builds),
//   * diffs the rows against a ledger keyed by _id (fallback
//     path|timestamp|tag when a build has no _id),
//   * classifies every new row with the read-only signals available in this
//     process and never plans a move for "deleted the local copy only"
//     (仅删本地),
//   * in dry-run writes only <data_dir>/trash_plan.jsonl (0600, append-only):
//     it never moves, deletes or writes any album database.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <string>
#include <unordered_set>
#include <vector>

#include "guard.h"
#include "sqlite_ro.h"

namespace mgs {

constexpr const char* kGallerySubDbName = "gallery_sub.db";
constexpr const char* kGallerySubDbWalName = "gallery_sub.db-wal";
constexpr const char* kTrashPlanName = "trash_plan.jsonl";
// OS1 TrashQueue parameters, kept identical (P1c: at most 40 per round).
constexpr int kTrashMaxPlansPerRound = 40;

// Column names as reported by PRAGMA table_info(...), original case.
struct TrashSchema {
    std::vector<std::string> columns;
    bool has(const char* name) const;
    int index_of(const char* name) const;
};

// --- query building (SELECT only; identifiers are whitelisted) --------------

bool build_delete_record_columns_query(std::string* sql);
bool build_trash_sync_tag_columns_query(std::string* sql);

// Positional contract of the SELECT produced here:
//   _id, timestamp, filePath, reason, tag, isThumbnailFile
// A missing optional column becomes a literal ('' / 0); a missing filePath
// fails instead of silently selecting the wrong column.
bool build_delete_record_query(const TrashSchema& schema, int limit, std::string* sql,
                               std::string* error);
// Positions: accountName, syncTag, isContinue.
bool build_trash_sync_tag_query(const TrashSchema& schema, std::string* sql, std::string* error);
// SELECT count(*) FROM cloud WHERE localFile=? (one bound text parameter).
bool build_cloud_row_query(std::string* sql);

struct TrashRecord {
    int64_t id = 0;
    int64_t timestamp = 0;
    std::string file_path;
    std::string tag;
    int reason = -1;
    bool is_thumbnail = false;
    std::string sha1;  // filled from gallery.db when available
};

bool parse_delete_record_row(const SqliteRow& row, TrashRecord* out);
bool parse_trash_sync_tag_row(const SqliteRow& row, std::string* account, std::string* sync_tag,
                              bool* has_sync_tag);

// New DeleteRecord rows only.
class TrashLedger {
  public:
    bool ingest(const TrashRecord& record);  // false = already known
    size_t size() const { return ids_.size() + keys_.size(); }
    void clear();

  private:
    std::unordered_set<int64_t> ids_;
    std::unordered_set<std::string> keys_;
};

// --- classification ---------------------------------------------------------

enum class TrashAction {
    PlanRemoteMove = 0,  // evidence complete: remote copy is a move candidate
    SkipLocalOnly,       // 仅删本地: the cloud row survives -> never move
    SkipNoRemote,        // no uploaded copy known -> nothing to move
    SkipLocalPresent,    // the file is still on disk -> stale delete record
    SkipUncertain,       // evidence incomplete -> wait, never move
};
const char* trash_action_name(TrashAction action);

// Read-only cross-check inputs. Unknown is a first-class value: a missing
// signal is never read as "no" and never produces a move candidate.
struct TrashSignals {
    enum class Tri { Unknown = 0, No = 1, Yes = 2 };
    Tri remote_exists = Tri::Unknown;       // upload journal knows the path
    Tri local_exists = Tri::Unknown;        // stat() of the deleted path
    Tri cloud_row_present = Tri::Unknown;   // gallery.db cloud row for the path
    Tri mediastore_present = Tri::Unknown;  // MediaStore row (Java side; native = Unknown)
};

TrashAction trash_classify(const TrashSignals& signals);

// --- status and plan lines --------------------------------------------------

struct TrashStatus {
    bool enabled = false;
    bool dry_run = true;
    bool watch_ok = false;
    bool schema_ok = false;
    int64_t observed = 0;            // new DeleteRecord rows
    int64_t planned = 0;             // plan_remote_move decisions
    int64_t skipped_local_only = 0;
    int64_t skipped_no_remote = 0;
    int64_t skipped_local_present = 0;
    int64_t uncertain = 0;
    int64_t duplicates = 0;
    int64_t queries = 0;
    // Real mover accounting (trash.dry_run=false only). Zero in dry-run.
    int64_t moved = 0;        // remote copies actually moved into <root>_trash/
    int64_t move_failed = 0;  // MOVE attempts that failed (logged as failed)
    int64_t last_event_at = 0;       // unix seconds
    std::string last_action;
    std::string last_reason;
    // Both databases are read through private copies under <data_dir>/ro_snap
    // (see ro_snapshot.h): the live gallery files are never opened, because
    // that is what crashed the gallery with SIGBUS.
    bool snapshot_ok = true;
    std::string snapshot_error;
    std::string off_reason;
};

std::string trash_status_json(const TrashStatus& status);

// One line for trash_plan.jsonl (dry-run record; never a move).
std::string trash_plan_line(const TrashRecord& record, TrashAction action, int64_t now_s,
                            bool dry_run);

// --- planner ----------------------------------------------------------------

struct TrashPlanDecision {
    TrashAction action = TrashAction::SkipUncertain;
    bool planned = false;     // counted as a move candidate
    bool write_line = false;  // append the plan line (dry-run record)
};

// Classifies and records. The planner never touches a remote file: "planned"
// is only a counted candidate, and TrashMover is the only code that moves
// anything (and only when the gate in trash_mover_enabled() is open). The cap
// mirrors the OS1 TrashQueue "at most 40 per round".
class TrashPlanner {
  public:
    explicit TrashPlanner(bool dry_run, int max_plans_per_round = kTrashMaxPlansPerRound);
    void begin_round();
    TrashPlanDecision submit(const TrashRecord& record, const TrashSignals& signals, int64_t now_s,
                             std::string* plan_line);
    // Always 0: the planner only counts candidates, TrashMover performs moves.
    int moves() const { return 0; }
    const TrashStatus& status() const { return status_; }
    TrashStatus& status() { return status_; }

  private:
    bool dry_run_;
    int max_plans_per_round_;
    int round_plans_ = 0;
    TrashStatus status_;
};

// --- real mover (trash.dry_run=false) ---------------------------------------
//
// OS1 TrashQueue parity, now with an actual remote move:
//   * gate: trash.watch && !trash.dry_run && no SAFE_LOCK (fail closed),
//   * retention: only a remote copy whose local delete is at least 30 days old
//     is moved, so the album's own recycle window finishes first,
//   * budget: at most kTrashMaxPlansPerRound moves per round,
//   * target: <root>_trash/<rel> (same account, same host),
//   * ledger: every attempt appends "result":"moved" / "result":"failed" to
//     <data_dir>/trash_plan.jsonl. No album database is ever written.

constexpr int64_t kTrashTtlDays = 30;
constexpr int64_t kTrashTtlSeconds = kTrashTtlDays * 24 * 60 * 60;
constexpr const char* kTrashRemoteSuffix = "_trash";

// The mover needs all three: an explicit watcher opt-in, an explicit
// trash.dry_run=false and no SAFE_LOCK. Anything else keeps the dry-run plan.
bool trash_mover_enabled(bool enabled, bool dry_run, bool safe_lock);

// 30-day TTL on DeleteRecord.timestamp. A missing/zero timestamp is never due.
bool trash_move_due(const TrashRecord& record, int64_t now_s,
                    int64_t ttl_seconds = kTrashTtlSeconds);

// "/storage/emulated/0/DCIM/Camera/a.jpg" -> "DCIM/Camera/a.jpg". A path that
// is not below the storage root, or that carries "." / "..", is refused
// (path-traversal guard); every storage root prefix is accepted.
bool trash_relative_path(const std::string& file_path, std::string* out, std::string* err);

// <root>/<rel> -> (<root>/<rel>, <root>_trash/<rel>), both starting with '/'.
// A "/" root maps to "/_trash". Both paths are percent-encoded per segment.
bool trash_remote_paths(const std::string& root, const std::string& rel, std::string* src,
                        std::string* dst, std::string* err);

enum class TrashMoveState : int { Skipped = 0, Moved = 1, Failed = 2 };
const char* trash_move_state_name(TrashMoveState state);

struct TrashMoveHooks {
    // Performs the WebDAV MOVE src -> dst. The device glue wires
    // dav::move_request (which creates <root>_trash first); the host tests
    // inject a recorder, so no test ever opens a socket. Returns true on
    // success, false with *detail set to a short, credential-free reason.
    bool (*move)(void* ctx, const std::string& src_path, const std::string& dst_path,
                 std::string* detail) = nullptr;
    void* ctx = nullptr;
    // Optional: re-checked before every single move, so SAFE_LOCK wins even
    // when it appears in the middle of a round.
    bool (*safe_lock)(void* ctx) = nullptr;
};

struct TrashMoveOutcome {
    TrashMoveState state = TrashMoveState::Skipped;
    std::string detail;     // "moved", "ttl", "safe_lock", "round_cap", "bad_path", ...
    std::string plan_line;  // <data_dir>/trash_plan.jsonl line (result=moved|failed)
};

// One line for a move attempt: event=trash_move, result moved|failed|skipped.
std::string trash_move_line(const TrashRecord& record, int64_t now_s, TrashMoveState state,
                            const std::string& detail);

struct TrashMoverConfig {
    bool enabled = false;      // trash.watch && !trash.dry_run && !SAFE_LOCK
    bool dry_run = true;
    std::string remote_root;   // webdav.root (default "/MiGallerySync")
    int max_moves_per_round = kTrashMaxPlansPerRound;
    int64_t ttl_seconds = kTrashTtlSeconds;
};

// Pure mover: decides TTL / round budget / gate and delegates the transfer to
// the injected hook. Never touches a database, never logs a credential.
class TrashMover {
  public:
    TrashMover(TrashMoverConfig config, TrashMoveHooks hooks);
    bool enabled() const { return config_.enabled && !config_.dry_run; }
    const TrashMoverConfig& config() const { return config_; }
    void begin_round();
    TrashMoveOutcome move(const TrashRecord& record, int64_t now_s);
    int64_t moved() const { return moved_; }
    int64_t failed() const { return failed_; }
    int64_t skipped() const { return skipped_; }

  private:
    TrashMoverConfig config_;
    TrashMoveHooks hooks_;
    int round_moves_ = 0;
    int64_t moved_ = 0;
    int64_t failed_ = 0;
    int64_t skipped_ = 0;
};

// trash.dry_run from <data_dir>/config.json. Fail-closed: a missing config, an
// unreadable file or an absent/typed-wrong key keeps dry_run=true. guard.{h,cpp}
// (t5's integration file) does not carry trash.dry_run yet, so P1c reads its own
// switch; TrashConfig keeps the same default.
bool p1c_read_dry_run(const char* data_dir);

// --- configuration and device glue -----------------------------------------

struct TrashConfig {
    // Explicit switch (config trash.watch / trash.enabled). Default off, so a
    // fresh install never starts a background reader by itself.
    bool enabled = false;
    bool watch_enabled = true;
    // Default dry-run. trash.dry_run=false (read by p1c_read_dry_run) enables
    // the real mover, which stays gated by trash.watch and SAFE_LOCK.
    bool dry_run = true;
    int debounce_ms = 300;
    int poll_ms = 60000;
    int max_rows = 200;
    // P0.0: DeleteRecord.reason=13 / tag=MediaScanner in the baseline; kept for
    // logging only, never used as a filter (a new tag must not silence P1c).
    std::string sub_db_path;
    std::string gallery_db_path;
    std::string journal_path;
    // WebDAV target of the real mover (webdav.* in config.json). webdav_pass is
    // never logged; only dav::redact_url/mask_secret output would carry it.
    std::string webdav_url;
    std::string webdav_root = "/MiGallerySync";
    std::string webdav_user;
    std::string webdav_pass;
};
TrashConfig p1c_config_from_guard(const GuardState& state);

struct TrashStatusSink {
    void (*publish)(void* ctx, const TrashStatus& status) = nullptr;
    void* ctx = nullptr;
};

bool p1c_start_for_process(const char* data_dir, const GuardState& state,
                           const TrashStatusSink& sink, std::atomic<bool>* cancel);
void p1c_stop_for_process();

}  // namespace mgs
