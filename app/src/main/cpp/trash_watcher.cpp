#include "trash_watcher.h"

#include <cstdio>
#include <cstring>
#include <mutex>
#include <chrono>
#include <unordered_map>
#include <thread>
#include <utility>

#include "event_watcher.h"  // Debouncer, kGalleryDbDir
#include "json_lite.h"
#include "ro_snapshot.h"
#include "sqlite_ro.h"

#if !defined(_WIN32)
#include <fcntl.h>
#include <poll.h>
#include <sys/inotify.h>
#include <unistd.h>
#include <chrono>
#include <ctime>
#endif

namespace mgs {
namespace {

constexpr size_t kLedgerMaxEntries = 50000;

std::string lower_ascii(std::string text) {
    for (char& c : text) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return text;
}

bool identifier_ok(const std::string& name) {
    if (name.empty() || name.size() > 64) return false;
    for (const char c : name) {
        const bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                        (c >= '0' && c <= '9') || c == '_';
        if (!ok) return false;
    }
    return true;
}

// First column present in the schema, or "" when none of the candidates exist.
std::string pick_column(const TrashSchema& schema, const char* const* candidates, int count) {
    for (int i = 0; i < count; ++i) {
        if (schema.has(candidates[i])) return candidates[i];
    }
    return std::string();
}

std::string quote_identifier(const std::string& name) { return "\"" + name + "\""; }

std::string json_escape(const std::string& text) {
    std::string out;
    out.reserve(text.size() + 8);
    for (const char raw : text) {
        const unsigned char c = static_cast<unsigned char>(raw);
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char escaped[8];
                    std::snprintf(escaped, sizeof(escaped), "\\u%04x", c);
                    out += escaped;
                } else {
                    out += raw;
                }
        }
    }
    return out;
}

const char* tri_name(TrashSignals::Tri value) {
    switch (value) {
        case TrashSignals::Tri::Yes: return "yes";
        case TrashSignals::Tri::No: return "no";
        case TrashSignals::Tri::Unknown: break;
    }
    return "unknown";
}

}  // namespace

// --- schema -----------------------------------------------------------------

bool TrashSchema::has(const char* name) const { return index_of(name) >= 0; }

int TrashSchema::index_of(const char* name) const {
    if (!name) return -1;
    const std::string needle = lower_ascii(name);
    for (size_t i = 0; i < columns.size(); ++i) {
        if (lower_ascii(columns[i]) == needle) return static_cast<int>(i);
    }
    return -1;
}

// --- query building ---------------------------------------------------------

bool build_delete_record_columns_query(std::string* sql) {
    if (!sql) return false;
    *sql = "PRAGMA table_info(DeleteRecord)";
    return true;
}

bool build_trash_sync_tag_columns_query(std::string* sql) {
    if (!sql) return false;
    *sql = "PRAGMA table_info(TrashSyncTag)";
    return true;
}

bool build_delete_record_query(const TrashSchema& schema, int limit, std::string* sql,
                               std::string* error) {
    if (!sql) return false;
    static const char* const kId[] = {"_id", "id"};
    static const char* const kTimestamp[] = {"timestamp", "deleteTime", "delete_time", "time"};
    static const char* const kFilePath[] = {"filePath", "file_path", "path", "localFile"};
    static const char* const kReason[] = {"reason"};
    static const char* const kTag[] = {"tag"};
    static const char* const kThumb[] = {"isThumbnailFile", "is_thumbnail", "isThumbnail"};

    const std::string id = pick_column(schema, kId, 2);
    const std::string timestamp = pick_column(schema, kTimestamp, 4);
    const std::string file_path = pick_column(schema, kFilePath, 4);
    const std::string reason = pick_column(schema, kReason, 1);
    const std::string tag = pick_column(schema, kTag, 1);
    const std::string thumb = pick_column(schema, kThumb, 3);
    if (file_path.empty()) {
        // Without a path a delete record cannot be matched to a remote file.
        if (error) *error = "no_filepath_column";
        return false;
    }
    for (const std::string& name : {id, timestamp, file_path, reason, tag, thumb}) {
        if (!name.empty() && !identifier_ok(name)) {
            if (error) *error = "bad_identifier";
            return false;
        }
    }
    int safe_limit = limit;
    if (safe_limit < 1) safe_limit = 1;
    if (safe_limit > 1000) safe_limit = 1000;

    std::string out = "SELECT ";
    out += id.empty() ? "rowid" : ("IFNULL(" + quote_identifier(id) + ",0)");
    out += ",";
    out += timestamp.empty() ? "0" : ("IFNULL(" + quote_identifier(timestamp) + ",0)");
    out += ",IFNULL(" + quote_identifier(file_path) + ",'')";
    out += ",";
    out += reason.empty() ? "-1" : ("IFNULL(" + quote_identifier(reason) + ",-1)");
    out += ",";
    out += tag.empty() ? "''" : ("IFNULL(" + quote_identifier(tag) + ",'')");
    out += ",";
    out += thumb.empty() ? "0" : ("IFNULL(" + quote_identifier(thumb) + ",0)");
    out += " FROM DeleteRecord ORDER BY ";
    out += id.empty() ? "rowid" : quote_identifier(id);
    out += " DESC LIMIT ";
    out += std::to_string(safe_limit);
    *sql = out;
    if (error) error->clear();
    return true;
}

bool build_trash_sync_tag_query(const TrashSchema& schema, std::string* sql, std::string* error) {
    if (!sql) return false;
    static const char* const kAccount[] = {"accountName", "account_name", "account"};
    static const char* const kSyncTag[] = {"syncTag", "sync_tag"};
    static const char* const kContinue[] = {"isContinue", "is_continue"};
    const std::string account = pick_column(schema, kAccount, 3);
    const std::string sync_tag = pick_column(schema, kSyncTag, 2);
    const std::string cont = pick_column(schema, kContinue, 2);
    if (sync_tag.empty()) {
        if (error) *error = "no_sync_tag_column";
        return false;
    }
    for (const std::string& name : {account, sync_tag, cont}) {
        if (!name.empty() && !identifier_ok(name)) {
            if (error) *error = "bad_identifier";
            return false;
        }
    }
    std::string out = "SELECT ";
    out += account.empty() ? "''" : ("IFNULL(" + quote_identifier(account) + ",'')");
    out += ",IFNULL(" + quote_identifier(sync_tag) + ",'')";
    out += ",";
    out += cont.empty() ? "0" : ("IFNULL(" + quote_identifier(cont) + ",0)");
    out += " FROM TrashSyncTag LIMIT 5";
    *sql = out;
    if (error) error->clear();
    return true;
}

bool build_cloud_row_query(std::string* sql) {
    if (!sql) return false;
    *sql = "SELECT count(*) FROM cloud WHERE localFile=?";
    return true;
}

// --- row parsing ------------------------------------------------------------

bool parse_delete_record_row(const SqliteRow& row, TrashRecord* out) {
    if (!out || row.size() < 6) return false;
    if (row[2].null || row[2].text.empty()) return false;  // no path: nothing to match
    TrashRecord record;
    record.id = sqlite_cell_int(row[0]);
    const int64_t raw = sqlite_cell_int(row[1]);
    if (raw <= 0 || raw > 9999999999999LL) return false;
    record.deleted_ms = raw < 10000000000LL ? raw * 1000 : raw;
    record.timestamp = record.deleted_ms / 1000;
    record.file_path = row[2].text;
    record.reason = row[3].null || row[3].text.empty() ? -1
                                                       : static_cast<int>(sqlite_cell_int(row[3]));
    record.tag = row[4].null ? std::string() : row[4].text;
    record.is_thumbnail = sqlite_cell_bool(row[5]);
    *out = record;
    return true;
}

bool parse_trash_sync_tag_row(const SqliteRow& row, std::string* account, std::string* sync_tag,
                              bool* has_sync_tag) {
    if (row.size() < 3) return false;
    if (account) *account = row[0].null ? std::string() : row[0].text;
    if (sync_tag) *sync_tag = row[1].null ? std::string() : row[1].text;
    if (has_sync_tag) *has_sync_tag = !row[1].null && !row[1].text.empty();
    return true;
}

// --- ledger -----------------------------------------------------------------

bool TrashLedger::contains(const TrashRecord& r) const {
    if (r.id > 0) return ids_.count(r.id) != 0;
    return keys_.count(r.file_path + '|' + std::to_string(r.timestamp) + '|' + r.tag) != 0;
}

bool TrashLedger::ingest(const TrashRecord& record) {
    if (ids_.size() + keys_.size() > kLedgerMaxEntries) {
        // Bounded memory for a long-running process; the next poll re-adds any
        // record that still exists as a duplicate, which is harmless.
        clear();
    }
    if (record.id > 0) {
        return ids_.insert(record.id).second;
    }
    std::string key = record.file_path;
    key += '|';
    key += std::to_string(record.timestamp);
    key += '|';
    key += record.tag;
    return keys_.insert(key).second;
}

void TrashLedger::clear() {
    ids_.clear();
    keys_.clear();
}

// --- classification ---------------------------------------------------------

const char* trash_action_name(TrashAction action) {
    switch (action) {
        case TrashAction::PlanRemoteMove: return "plan_remote_move";
        case TrashAction::SkipLocalOnly: return "skip_local_only";
        case TrashAction::SkipNoRemote: return "skip_no_remote";
        case TrashAction::SkipLocalPresent: return "skip_local_present";
        case TrashAction::SkipUncertain: return "skip_uncertain";
    }
    return "skip_uncertain";
}

TrashAction trash_classify(const TrashSignals& signals) {
    using Tri = TrashSignals::Tri;
    if (signals.local_exists == Tri::Yes) return TrashAction::SkipLocalPresent;
    // "Only the local copy was deleted" (仅删本地): the cloud row survives, so
    // the album still knows the item and moving the remote copy would destroy
    // a user's backup. P0.0 S1 proved this row lives in gallery.db.cloud.
    if (signals.cloud_row_present == Tri::Yes) return TrashAction::SkipLocalOnly;
    if (signals.remote_exists != Tri::Yes) return TrashAction::SkipNoRemote;
    if (signals.local_exists != Tri::No) return TrashAction::SkipUncertain;
    if (signals.cloud_row_present != Tri::No) return TrashAction::SkipUncertain;
    // MediaStore still lists the item while the file is gone: a delete is in
    // flight, so wait one more round instead of planning a move.
    if (signals.mediastore_present == Tri::Yes) return TrashAction::SkipUncertain;
    return TrashAction::PlanRemoteMove;
}

std::string trash_signal_summary(const TrashSignals& signals) {
    std::string out = "remote=";
    out += tri_name(signals.remote_exists);
    out += ",local=";
    out += tri_name(signals.local_exists);
    out += ",cloud=";
    out += tri_name(signals.cloud_row_present);
    out += ",mediastore=";
    out += tri_name(signals.mediastore_present);
    return out;
}

// --- status / plan lines ----------------------------------------------------

std::string trash_status_json(const TrashStatus& status) {
    char numbers[512];
    std::snprintf(numbers, sizeof(numbers),
                  "\"enabled\":%s,\"dry_run\":%s,\"watch_ok\":%s,\"schema_ok\":%s,"
                  "\"observed\":%lld,\"planned\":%lld,\"skipped_local_only\":%lld,"
                  "\"skipped_no_remote\":%lld,\"skipped_local_present\":%lld,\"uncertain\":%lld,"
                  "\"duplicates\":%lld,\"queries\":%lld,\"last_event_at\":%lld,"
                  "\"moved\":%lld,\"move_failed\":%lld",
                  status.enabled ? "true" : "false", status.dry_run ? "true" : "false",
                  status.watch_ok ? "true" : "false", status.schema_ok ? "true" : "false",
                  static_cast<long long>(status.observed), static_cast<long long>(status.planned),
                  static_cast<long long>(status.skipped_local_only),
                  static_cast<long long>(status.skipped_no_remote),
                  static_cast<long long>(status.skipped_local_present),
                  static_cast<long long>(status.uncertain),
                  static_cast<long long>(status.duplicates),
                  static_cast<long long>(status.queries),
                  static_cast<long long>(status.last_event_at),
                  static_cast<long long>(status.moved),
                  static_cast<long long>(status.move_failed));
    std::string out = "{";
    out += numbers;
    out += ",\"last_action\":\"";
    out += json_escape(status.last_action);
    out += "\",\"last_reason\":\"";
    out += json_escape(status.last_reason);
    out += "\",\"snapshot_ok\":";
    out += status.snapshot_ok ? "true" : "false";
    if (!status.snapshot_error.empty()) {
        out += ",\"snapshot_error\":\"";
        out += json_escape(status.snapshot_error);
        out += "\"";
    }
    out += ",\"off_reason\":\"";
    out += json_escape(status.off_reason);
    out += "\"}";
    return out;
}

std::string trash_plan_line(const TrashRecord& record, TrashAction action, int64_t now_s,
                            bool dry_run) {
    std::string out = "{\"ts\":";
    out += std::to_string(now_s);
    out += ",\"event\":\"trash\"";
    out += ",\"id\":";
    out += std::to_string(record.id);
    out += ",\"delete_time\":";
    out += std::to_string(record.timestamp);
    out += ",\"reason\":";
    out += std::to_string(record.reason);
    out += ",\"tag\":\"";
    out += json_escape(record.tag);
    out += "\",\"path\":\"";
    out += json_escape(record.file_path);
    out += "\",\"sha1\":\"";
    out += json_escape(record.sha1);
    out += "\",\"action\":\"";
    out += trash_action_name(action);
    out += "\",\"dry_run\":";
    out += dry_run ? "true" : "false";
    out += "}";
    return out;
}

// --- planner ----------------------------------------------------------------

TrashPlanner::TrashPlanner(bool dry_run, int max_plans_per_round)
    : dry_run_(dry_run), max_plans_per_round_(max_plans_per_round) {
    if (max_plans_per_round_ < 0) max_plans_per_round_ = 0;
    status_.dry_run = dry_run_;
}

void TrashPlanner::begin_round() { round_plans_ = 0; }

TrashPlanDecision TrashPlanner::submit(const TrashRecord& record, const TrashSignals& signals,
                                       int64_t now_s, std::string* plan_line) {
    TrashPlanDecision decision;
    decision.action = trash_classify(signals);
    decision.write_line = true;  // every observed record is recorded (0600 file)
    ++status_.observed;
    status_.last_event_at = now_s;
    status_.last_action = trash_action_name(decision.action);
    status_.last_reason = trash_signal_summary(signals);
    switch (decision.action) {
        case TrashAction::PlanRemoteMove:
            if (round_plans_ < max_plans_per_round_) {
                ++round_plans_;
                decision.planned = true;
                ++status_.planned;
            }
            // The mover is out of scope for P1c dry-run: planned is a count,
            // and moves() stays 0 by construction.
            break;
        case TrashAction::SkipLocalOnly: ++status_.skipped_local_only; break;
        case TrashAction::SkipNoRemote: ++status_.skipped_no_remote; break;
        case TrashAction::SkipLocalPresent: ++status_.skipped_local_present; break;
        case TrashAction::SkipUncertain: ++status_.uncertain; break;
    }
    if (plan_line) *plan_line = trash_plan_line(record, decision.action, now_s, dry_run_);
    return decision;
}

TrashConfig p1c_config_from_guard(const GuardState& state) {
    TrashConfig config;
    // Default off, and never on with an unusable config: trash.watch /
    // trash.enabled is an explicit operator decision.
    config.enabled = state.p1c_enabled && state.config_valid && !state.safe_lock &&
                     !state.crash_flag && state.mode == Mode::Upload;
    config.since_ms = state.trash_since_ms;
    config.recheck_id = state.recheck_id;
    config.wifi_only = state.wifi_only;
    config.sub_db_path = std::string(kGalleryDbDir) + "/" + kGallerySubDbName;
    config.gallery_db_path = std::string(kGalleryDbDir) + "/" + kGalleryDbName;
    // dry_run defaults off; p1c_start_for_process still re-reads the switch
    // itself with p1c_read_dry_run() before starting the thread.
    config.dry_run = false;
    config.webdav_url = state.webdav_url;
    config.webdav_root = state.webdav_root.empty() ? std::string("/MiGallerySync")
                                                   : state.webdav_root;
    config.webdav_user = state.webdav_user;
    config.webdav_pass = state.webdav_pass;
    return config;
}

// --- real mover -------------------------------------------------------------

const char* trash_move_state_name(TrashMoveState state) {
    switch (state) {
        case TrashMoveState::Moved: return "moved";
        case TrashMoveState::Failed: return "failed";
        case TrashMoveState::Skipped: return "skipped";
    }
    return "skipped";
}

bool trash_mover_enabled(bool enabled, bool dry_run, bool safe_lock) {
    // Fail closed on all three: an explicit opt-in, an explicit dry_run=false
    // and a released safe lock. Anything else keeps the dry-run plan.
    return enabled && !dry_run && !safe_lock;
}

bool trash_move_due(const TrashRecord& record, int64_t now_s, int64_t ttl_seconds) {
    if (record.timestamp <= 0) return false;  // unknown/never: never due
    if (now_s < record.timestamp) return false;  // clock went backwards
    const int64_t age = now_s - record.timestamp;
    // TTL bounds the age of pending work, never delay a new deletion by 30 days.
    return ttl_seconds > 0 && age < ttl_seconds;
}

bool trash_record_eligible(const TrashRecord& r, int64_t since_ms, int64_t now_s) {
    if (since_ms <= 0 || r.deleted_ms < since_ms || r.is_thumbnail ||
        r.reason <= 0 || r.reason == 13 || r.reason == 93 ||
        r.tag == "MediaScanner" || r.tag == "clean_no_file_trash") return false;
    return trash_move_due(r, now_s);
}

namespace {

// Keeps the RFC 3986 unreserved set plus the path-safe sub-delims; everything
// else is percent-encoded, so a space or a CJK album name survives the round
// trip through dav::parse_url. Portable on purpose: the host tests link this
// file without dav.cpp.
std::string trash_encode_segment(const std::string& segment) {
    static const char* kHex = "0123456789ABCDEF";
    std::string out;
    out.reserve(segment.size());
    for (const unsigned char c : segment) {
        const bool unreserved = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                                (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_' ||
                                c == '~' || c == '!' || c == '$' || c == '&' || c == '\'' ||
                                c == '(' || c == ')' || c == '*' || c == '+' || c == ',' ||
                                c == ';' || c == '=' || c == '@';
        if (unreserved) {
            out.push_back(static_cast<char>(c));
        } else {
            out.push_back('%');
            out.push_back(kHex[c >> 4]);
            out.push_back(kHex[c & 0x0f]);
        }
    }
    return out;
}

std::string trash_encode_path(const std::string& rel) {
    std::string out;
    size_t start = 0;
    while (start <= rel.size()) {
        const size_t slash = rel.find('/', start);
        const std::string segment =
                slash == std::string::npos ? rel.substr(start) : rel.substr(start, slash - start);
        if (!segment.empty()) {
            if (!out.empty()) out += '/';
            out += trash_encode_segment(segment);
        }
        if (slash == std::string::npos) break;
        start = slash + 1;
    }
    return out;
}

// "/MiGallerySync" (or "" / "/") -> ("/MiGallerySync", "/MiGallerySync_trash").
bool trash_remote_bases(const std::string& root, std::string* media, std::string* trash) {
    if (!media || !trash) return false;
    std::string base = root;
    while (base.size() > 1 && base.back() == '/') base.pop_back();
    if (base.empty()) base = "/";
    if (base.front() != '/') base.insert(base.begin(), '/');
    if (base.size() > 900) return false;
    *media = base;
    if (base == "/") {
        *trash = "/_trash";
    } else {
        *trash = base + kTrashRemoteSuffix;
    }
    return true;
}

}  // namespace

bool trash_relative_path(const std::string& file_path, std::string* out, std::string* err) {
    auto fail = [&](const char* why) {
        if (err) *err = why;
        return false;
    };
    // Android storage roots we accept. Anything else is not something P1c is
    // allowed to move to the remote trash.
    static const char* kRoots[] = {"/storage/emulated/0/", "/sdcard/",
                                   "/storage/self/primary/"};
    std::string rel;
    for (const char* root : kRoots) {
        const std::string prefix(root);
        if (file_path.size() > prefix.size() && file_path.compare(0, prefix.size(), prefix) == 0) {
            rel = file_path.substr(prefix.size());
            break;
        }
    }
    if (rel.empty()) return fail("not_below_storage_root");
    if (rel.size() > 512) return fail("path_too_long");
    size_t start = 0;
    while (start <= rel.size()) {
        const size_t slash = rel.find('/', start);
        const std::string segment =
                slash == std::string::npos ? rel.substr(start) : rel.substr(start, slash - start);
        if (segment.empty()) return fail("empty_segment");  // "//" or a trailing '/'
        if (segment == "." || segment == "..") return fail("dot_segment");
        for (const char c : segment) {
            if (static_cast<unsigned char>(c) < 0x20) return fail("control_char");
            if (c == '\\') return fail("backslash");
        }
        if (slash == std::string::npos) break;
        start = slash + 1;
    }
    if (out) *out = rel;
    if (err) err->clear();
    return true;
}

bool trash_remote_paths(const std::string& root, const std::string& rel, std::string* src,
                        std::string* dst, std::string* err) {
    auto fail = [&](const char* why) {
        if (err) *err = why;
        return false;
    };
    std::string checked;
    if (!trash_relative_path(rel.empty() ? std::string("/") : ("/storage/emulated/0/" + rel),
                             &checked, err)) {
        return false;
    }
    if (checked != rel) return fail("relative_path_mismatch");
    std::string media;
    std::string trash;
    if (!trash_remote_bases(root, &media, &trash)) return fail("bad_remote_root");
    const std::string encoded = trash_encode_path(rel);
    if (encoded.empty()) return fail("empty_relative_path");
    if (src) *src = (media == "/" ? "/" : media + "/") + encoded;
    if (dst) *dst = trash + "/" + encoded;
    if (err) err->clear();
    return true;
}

std::string trash_move_line(const TrashRecord& record, int64_t now_s, TrashMoveState state,
                            const std::string& detail) {
    std::string out = "{\"ts\":";
    out += std::to_string(now_s);
    out += ",\"event\":\"trash_move\"";
    out += ",\"id\":";
    out += std::to_string(record.id);
    out += ",\"delete_time\":";
    out += std::to_string(record.timestamp);
    out += ",\"reason\":";
    out += std::to_string(record.reason);
    out += ",\"tag\":\"";
    out += json_escape(record.tag);
    out += "\",\"path\":\"";
    out += json_escape(record.file_path);
    out += "\",\"sha1\":\"";
    out += json_escape(record.sha1);
    out += "\",\"result\":\"";
    out += trash_move_state_name(state);
    out += "\",\"detail\":\"";
    out += json_escape(detail);
    out += "\",\"dry_run\":false}";
    return out;
}

TrashMover::TrashMover(TrashMoverConfig config, TrashMoveHooks hooks)
    : config_(std::move(config)), hooks_(hooks) {
    if (config_.max_moves_per_round < 0) config_.max_moves_per_round = 0;
    if (config_.max_moves_per_round > kTrashMaxPlansPerRound) {
        config_.max_moves_per_round = kTrashMaxPlansPerRound;
    }
    if (config_.ttl_seconds < 0) config_.ttl_seconds = 0;
}

void TrashMover::begin_round() { round_moves_ = 0; }

TrashMoveOutcome TrashMover::move(const TrashRecord& record, int64_t now_s) {
    TrashMoveOutcome out;
    auto skip = [&](const char* why) {
        out.state = TrashMoveState::Skipped;
        out.detail = why;
        ++skipped_;
        return out;
    };
    if (!enabled()) return skip("disabled");
    if (hooks_.safe_lock && hooks_.safe_lock(hooks_.ctx)) return skip("safe_lock");
    if (round_moves_ >= config_.max_moves_per_round) return skip("round_cap");
    if (!trash_move_due(record, now_s, config_.ttl_seconds)) return skip("ttl");

    std::string rel;
    std::string err;
    std::string src;
    std::string dst;
    const bool paths_ok = trash_relative_path(record.file_path, &rel, &err) &&
                          trash_remote_paths(config_.remote_root, rel, &src, &dst, &err);
    if (!paths_ok) {
        ++failed_;
        out.state = TrashMoveState::Failed;
        out.detail = err.empty() ? "bad_path" : err;
        out.plan_line = trash_move_line(record, now_s, out.state, out.detail);
        return out;
    }
    if (!hooks_.move) {
        ++failed_;
        out.state = TrashMoveState::Failed;
        out.detail = "no_move_hook";
        out.plan_line = trash_move_line(record, now_s, out.state, out.detail);
        return out;
    }
    std::string detail;
    // The budget counts attempts, not successes: a failing server must not be
    // hammered 40 times per round forever.
    ++round_moves_;
    if (hooks_.move(hooks_.ctx, src, dst, &detail)) {
        ++moved_;
        out.state = TrashMoveState::Moved;
        out.detail = detail.empty() ? "moved" : detail;
    } else {
        ++failed_;
        out.state = TrashMoveState::Failed;
        out.detail = detail.empty() ? "move_failed" : detail;
    }
    out.plan_line = trash_move_line(record, now_s, out.state, out.detail);
    return out;
}

bool p1c_read_dry_run(const char* data_dir, const TrashConfig* expected) {
    if (!data_dir || !*data_dir) return true;
    std::string path(data_dir);
    if (path.back() != '/') path += '/';
    path += "config.json";
    json::Value root;
    char err[64] = {0};
    if (!json::parse_file(path.c_str(), 1u << 20, &root, err, sizeof(err))) {
        return true;
    }
    const json::Value* trash = root.find("trash");
    if (!trash || !trash->is_object()) return true;
    const auto* watch = trash->find("watch");
    const auto* dry = trash->find("dry_run");
    if (!watch || !watch->is_bool() || !watch->boolean || !dry || !dry->is_bool()) return true;
    if (expected) {
        const auto* mode = root.find("mode");
        const auto* dav = root.find("webdav");
        const auto* upload = root.find("upload");
        if (!mode || !mode->is_string() || mode->str != "upload" || !dav || !dav->is_object())
            return true;
        auto matches = [](const json::Value* v, const std::string& value,
                          const std::string& fallback = "") {
            return v ? v->is_string() && v->str == value : value == fallback;
        };
        const auto* since = trash->find("since_ms");
        const auto* generation = upload ? upload->find("recheck_id") : nullptr;
        const auto* wifi = upload ? upload->find("wifi_only") : nullptr;
        if (!matches(dav->find("url"), expected->webdav_url) ||
            !matches(dav->find("root"), expected->webdav_root, "/MiGallerySync") ||
            !matches(dav->find("user"), expected->webdav_user) ||
            !matches(dav->find("pass"), expected->webdav_pass) ||
            (since && (!since->is_number() || since->number != expected->since_ms)) ||
            (!since && expected->since_ms != 0) ||
            (generation && !generation->is_number()) ||
            (generation ? generation->number : 0) != expected->recheck_id ||
            (wifi && !wifi->is_bool()) || (wifi ? wifi->boolean : true) != expected->wifi_only)
            return true;
    }
    return dry->boolean;
}

}  // namespace mgs

#if !defined(_WIN32)

// ===========================================================================
// Device glue: gallery_sub.db watch, READONLY probes, dry-run plan file.
// ===========================================================================

#include <cerrno>
#include <sys/stat.h>

#include "dav_verify.h"
#include "queue.h"
#include <memory>

namespace mgs {
namespace {

constexpr int64_t kPlanFileMaxBytes = 8 * 1024 * 1024;

std::string join_path(const std::string& dir, const char* name) {
    std::string out = dir;
    if (!out.empty() && out.back() != '/') out += '/';
    out += name;
    return out;
}

int64_t monotonic_ms() {
    using clock = std::chrono::steady_clock;
    return std::chrono::duration_cast<std::chrono::milliseconds>(clock::now().time_since_epoch())
            .count();
}

bool append_plan_line(const std::string& data_dir, const std::string& line) {
    const std::string path = join_path(data_dir, kTrashPlanName);
    int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0) return false;
    struct stat st {};
    if (fstat(fd, &st) == 0 && st.st_size >= kPlanFileMaxBytes) {
        close(fd);
        const std::string rotated = path + ".1";
        ::rename(path.c_str(), rotated.c_str());
        fd = open(path.c_str(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
        if (fd < 0) return false;
    }
    const std::string body = line + "\n";
    size_t off = 0;
    bool ok = true;
    while (off < body.size()) {
        const ssize_t written = write(fd, body.data() + off, body.size() - off);
        if (written <= 0) {
            ok = false;
            break;
        }
        off += static_cast<size_t>(written);
    }
    close(fd);
    return ok;
}


// --- device mover glue ------------------------------------------------------
//
// The portable TrashMover decides TTL / budget / gate; this is the only place
// that speaks WebDAV. dav::move_request creates <root>_trash on the way, so a
// first move into a fresh account still succeeds.

struct MoveEndpoint {
    bool ok = false;
    std::string reason;  // why not ok; never contains a credential
    dav::Url base;
    dav::Options options;
};

MoveEndpoint make_move_endpoint(const TrashConfig& config) {
    MoveEndpoint out;
    if (config.webdav_url.empty()) {
        out.reason = "no_webdav_url";
        return out;
    }
    std::string err;
    if (!dav::parse_url(config.webdav_url, &out.base, &err) || out.base.host.empty()) {
        out.reason = "bad_webdav_url";
        return out;
    }
    if (!out.base.has_userinfo) {
        out.base.user = config.webdav_user;
        out.base.pass = config.webdav_pass;
        out.base.has_userinfo = !out.base.user.empty();
    }
    out.options.connect_timeout_ms = 8000;
    out.options.io_timeout_ms = 20000;
    // A redirected MOVE would no longer match its absolute Destination header.
    out.options.max_redirects = 0;
    out.ok = true;
    return out;
}

struct MoveContext {
    MoveEndpoint endpoint;
    const TrashConfig* initial = nullptr;
    std::string lock_path;
    std::string data_dir;
    std::string local;
    int64_t expected_size = 0;
    std::string expected_sha;
    bool wifi_only = true;
};

bool p1c_safe_lock_hook(void* raw) {
    auto* ctx = static_cast<MoveContext*>(raw);
    if (!ctx) return true;  // fail closed
    return access(ctx->lock_path.c_str(), F_OK) == 0;
}

bool p1c_move_hook(void* raw, const std::string& src_path, const std::string& dst_path,
                   std::string* detail) {
    auto* ctx = static_cast<MoveContext*>(raw);
    if (!ctx || !ctx->endpoint.ok) {
        if (detail) *detail = "dav_config_missing";
        return false;
    }
    dav::Url src = ctx->endpoint.base;
    std::string prefix = src.path;
    while (!prefix.empty() && prefix.back() == '/') prefix.pop_back();
    src.path = prefix + src_path;
    src.query.clear();
    dav::Url dst = ctx->endpoint.base;
    dst.path = prefix + dst_path;
    dst.query.clear();
    auto permitted = [&]() {
        struct stat st {};
        return !ctx->local.empty() && lstat(ctx->local.c_str(), &st) != 0 && errno == ENOENT &&
               !p1c_safe_lock_hook(ctx) && !p1c_read_dry_run(ctx->data_dir.c_str(), ctx->initial) &&
               (!ctx->wifi_only || (system_wifi_check() && system_wifi_check()->wifi_up()));
    };
    std::string digest, error;
    auto block = [&](const std::string& reason) {
        if (detail) *detail = reason;
        return false;
    };
    if (!permitted() || ctx->expected_sha.size() != 64) return block("policy");
    if (!dav::read_original_digest(src, ctx->endpoint.options, ctx->expected_size, &digest, &error))
        return block("verify_" + error);
    if (digest != ctx->expected_sha) return block("content_changed");
    if (!permitted()) return block("policy");
    const dav::Result result =
            dav::move_request(src, dst, ctx->endpoint.options, /*overwrite=*/false);
    if (result.status == 412) return block("destination_exists");
    if (result.error == dav::Error::Ok) {
        if (detail) *detail = result.status == 201 ? "moved_created" : "moved";
        return true;
    }
    if (detail) {
        // Short and credential-free: error name, status and the server's own
        // detail string (dav never echoes the request head).
        *detail = dav::error_name(result.error);
        if (result.status != 0) {
            *detail += ":";
            *detail += std::to_string(result.status);
        }
        if (!result.detail.empty()) {
            *detail += ":";
            *detail += result.detail;
            if (detail->size() > 160) detail->resize(160);
        }
    }
    return false;
}

bool count_row_cb(void* ctx, const SqliteRow& row) {
    if (!ctx || row.empty()) return false;
    *static_cast<int64_t*>(ctx) = sqlite_cell_int(row[0]);
    return false;
}

bool schema_row_cb(void* ctx, const SqliteRow& row) {
    auto* schema = static_cast<TrashSchema*>(ctx);
    if (!schema || row.size() < 2) return true;
    if (!row[1].null && !row[1].text.empty()) schema->columns.push_back(row[1].text);
    return true;
}

struct TagContext {
    std::string sync_tag;
};

bool tag_row_cb(void* ctx, const SqliteRow& row) {
    auto* tag = static_cast<TagContext*>(ctx);
    if (!tag || row.size() < 2) return true;
    std::string account;
    std::string sync_tag;
    bool has_sync_tag = false;
    if (parse_trash_sync_tag_row(row, &account, &sync_tag, &has_sync_tag) && has_sync_tag) {
        tag->sync_tag = sync_tag;
    }
    return true;
}

bool probe_schema(SnapshotCache* cache, const char* table, TrashSchema* schema) {
    if (!cache || !schema) return false;
    schema->columns.clear();
    std::string sql = "PRAGMA table_info(";
    sql += table;
    sql += ")";
    const SnapshotPolicy policy;
    const SnapshotQueryResult result = snapshot_query(cache, sql.c_str(), nullptr, schema_row_cb,
                                                      schema, monotonic_ms(), policy);
    return result.ok && !schema->columns.empty();
}

// Path shapes seen in DeleteRecord across builds: absolute, or the MediaStore
// relative form. Every probe tries each variant and treats a failed query as
// Unknown, never as "absent".
std::vector<std::string> path_variants(const std::string& path) {
    constexpr const char* kStoragePrefix = "/storage/emulated/0/";
    std::vector<std::string> out;
    if (path.empty()) return out;
    out.push_back(path);
    if (path.rfind(kStoragePrefix, 0) == 0 && path.size() > std::strlen(kStoragePrefix)) {
        out.push_back(path.substr(std::strlen(kStoragePrefix)));
    } else if (path.front() != '/') {
        out.push_back(std::string(kStoragePrefix) + path);
    }
    return out;
}

TrashSignals::Tri local_exists_for(const std::string& path) {
    struct stat st {};
    if (lstat(path.c_str(), &st) == 0) return TrashSignals::Tri::Yes;
    return errno == ENOENT ? TrashSignals::Tri::No : TrashSignals::Tri::Unknown;
}

TrashSignals::Tri cloud_row_for(SnapshotCache* cache, const std::string& path) {
    std::string sql;
    if (!build_cloud_row_query(&sql)) return TrashSignals::Tri::Unknown;
    const SnapshotPolicy policy;
    for (const std::string& candidate : path_variants(path)) {
        int64_t count = -1;
        const SnapshotQueryResult result = snapshot_query(cache, sql.c_str(), candidate.c_str(),
                                                          count_row_cb, &count, monotonic_ms(), policy);
        if (!result.ok || count < 0) return TrashSignals::Tri::Unknown;
        if (count > 0) return TrashSignals::Tri::Yes;
    }
    return TrashSignals::Tri::No;
}

struct RoundContext {
    const TrashConfig* config = nullptr;
    TrashPlanner* planner = nullptr;
    SnapshotCache* cloud_snapshot = nullptr;  // private copy of gallery.db
    const std::string* data_dir = nullptr;
    TrashLedger* ledger = nullptr;
    MoveContext* move_ctx = nullptr;
    std::unique_ptr<Queue> receipts;
    bool loaded = false;
    std::unordered_map<int64_t, int64_t>* retry_after = nullptr;
    int64_t now_s = 0;
    int64_t now_ms = 0;
    TrashMover* mover = nullptr;  // null in dry-run: no MOVE is ever attempted
    int planned_lines = 0;
    int move_lines = 0;
    int64_t moved = 0;
    int64_t move_failed = 0;
    bool plan_write_failed = false;
    bool log_throttled = false;
};

bool delete_row_cb(void* raw, const SqliteRow& row) {
    auto* ctx = static_cast<RoundContext*>(raw);
    if (!ctx || !ctx->planner) return true;
    TrashRecord record;
    if (!parse_delete_record_row(row, &record)) return true;
    if (!trash_record_eligible(record, ctx->config->since_ms, ctx->now_s)) return true;
    if (record.file_path.empty()) return true;
    if (record.file_path.front() != '/') record.file_path.insert(0, "/storage/emulated/0/");
    std::string rel, error;
    if (!trash_relative_path(record.file_path, &rel, &error)) return true;
    if (ctx->ledger->contains(record)) {
        ++ctx->planner->status().duplicates;
        return true;
    }
    auto& retry = *ctx->retry_after;
    if (retry.size() > kLedgerMaxEntries) retry.clear();
    if (retry[record.id] > ctx->now_s) return true;
    retry[record.id] = ctx->now_s + 60;
    if (!ctx->receipts) {
        QueueConfig qc;
        qc.data_dir = *ctx->data_dir;
        qc.recheck_id = ctx->config->recheck_id;
        ctx->receipts = std::make_unique<Queue>(qc, nullptr, nullptr, nullptr, nullptr);
        ctx->loaded = ctx->receipts->load_receipts();
    }
    auto& move = *ctx->move_ctx;
    move.local = record.file_path;
    TrashSignals signals;
    signals.remote_exists = ctx->loaded && ctx->receipts->receipt(
            rel, record.deleted_ms, &move.expected_size, &move.expected_sha)
            ? TrashSignals::Tri::Yes : TrashSignals::Tri::Unknown;
    signals.local_exists = local_exists_for(record.file_path);
    if (signals.remote_exists == TrashSignals::Tri::Yes &&
        signals.local_exists == TrashSignals::Tri::No) {
        signals.cloud_row_present = cloud_row_for(ctx->cloud_snapshot, record.file_path);
    }
    // MediaStore is owned by the media provider; native code cannot see it.
    signals.mediastore_present = TrashSignals::Tri::Unknown;

    std::string plan_line;
    const TrashPlanDecision decision = ctx->planner->submit(record, signals, ctx->now_s, &plan_line);
    if (decision.write_line) {
        if (append_plan_line(*ctx->data_dir, plan_line)) {
            ++ctx->planned_lines;
        } else {
            ctx->plan_write_failed = true;
        }
    }
    // A real move happens only for a candidate the planner accepted, and only
    // when the mover gate is open. The album database is never touched: the
    // only write here is the append-only plan file.
    if (ctx->mover && decision.action == TrashAction::PlanRemoteMove && decision.planned) {
        const TrashMoveOutcome outcome = ctx->mover->move(record, ctx->now_s);
        if (!outcome.plan_line.empty()) {
            if (append_plan_line(*ctx->data_dir, outcome.plan_line)) {
                ++ctx->move_lines;
            } else {
                ctx->plan_write_failed = true;
            }
        }
        if (outcome.state == TrashMoveState::Moved) {
            ++ctx->moved;
            ctx->ledger->ingest(record);
            retry.erase(record.id);
        } else if (outcome.state == TrashMoveState::Failed) {
            ++ctx->move_failed;
            if (outcome.detail == "destination_exists" || outcome.detail == "content_changed" ||
                outcome.detail == "verify_remote_size" || outcome.detail == "verify_BodyTooLarge") {
                // A persistent conflict must not repeatedly download a large video.
                ctx->ledger->ingest(record);
                retry.erase(record.id);
            } else {
                retry[record.id] = ctx->now_s + 600;
            }
            engine_log(ctx->data_dir->c_str(), "p1c_move_failed id=%lld reason=%s",
                       static_cast<long long>(record.id), outcome.detail.c_str());
        }
    }
    if ((ctx->loaded && decision.action == TrashAction::SkipNoRemote) ||
        decision.action == TrashAction::SkipLocalOnly || ctx->config->dry_run) {
        ctx->ledger->ingest(record);
        retry.erase(record.id);
    }
    if (!ctx->log_throttled) {
        ctx->log_throttled = true;
        engine_log(ctx->data_dir->c_str(), "p1c_event id=%lld action=%s reason=%d tag=%s",
                   static_cast<long long>(record.id),
                   trash_action_name(decision.action), record.reason,
                   record.tag.empty() ? "-" : record.tag.c_str());
    }
    return true;
}

struct P1cRuntime {
    std::mutex mutex;
    std::thread thread;
    std::atomic<bool> stop{false};
    bool running = false;
    std::string data_dir;
};

P1cRuntime g_runtime;

}  // namespace

namespace {

void p1c_thread_main(std::string data_dir, TrashStatusSink sink, std::atomic<bool>* cancel,
                     TrashConfig config) {
    config.dry_run = p1c_read_dry_run(data_dir.c_str());
    TrashPlanner planner(config.dry_run, kTrashMaxPlansPerRound);
    planner.status().enabled = true;
    planner.status().dry_run = config.dry_run;

    // Real mover. SAFE_LOCK was checked by p1c_start_for_process before this
    // thread existed, and p1c_safe_lock_hook re-checks it before every MOVE.
    const TrashConfig initial = config;
    MoveContext move_ctx;
    move_ctx.initial = &initial;
    move_ctx.endpoint = make_move_endpoint(config);
    move_ctx.data_dir = data_dir;
    move_ctx.wifi_only = config.wifi_only;
    if (config.since_ms <= 0) {
        // Upgrade from builds without an opt-in timestamp: leave historical rows alone.
        config.since_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::system_clock::now().time_since_epoch()).count();
    }
    move_ctx.lock_path = join_path(data_dir, "SAFE_LOCK");
    TrashMoverConfig mover_config;
    mover_config.dry_run = config.dry_run;
    mover_config.remote_root = config.webdav_root;
    mover_config.max_moves_per_round = kTrashMaxPlansPerRound;
    mover_config.ttl_seconds = kTrashTtlSeconds;
    mover_config.enabled =
            trash_mover_enabled(config.enabled, config.dry_run, false) && move_ctx.endpoint.ok;
    TrashMoveHooks move_hooks;
    move_hooks.move = &p1c_move_hook;
    move_hooks.ctx = &move_ctx;
    move_hooks.safe_lock = &p1c_safe_lock_hook;
    TrashMover mover(mover_config, move_hooks);
    if (!mover_config.enabled) {
        engine_log(data_dir.c_str(), "p1c_mover_off reason=%s",
                   config.dry_run ? "dry_run"
                                  : (move_ctx.endpoint.ok ? "gated" : move_ctx.endpoint.reason.c_str()));
    } else {
        engine_log(data_dir.c_str(), "p1c_mover_on root=%s ttl_days=%lld max_per_round=%d",
                   config.webdav_root.c_str(), static_cast<long long>(kTrashTtlDays),
                   kTrashMaxPlansPerRound);
    }

    DebounceConfig debounce_config;
    debounce_config.quiet_ms = config.debounce_ms;
    Debouncer debouncer(debounce_config);

    // Every read goes through a private copy under <data_dir>/ro_snap: opening
    // the live gallery databases from this process is what crashed the gallery
    // (two SQLite implementations, one -shm; see ro_snapshot.h).
    SnapshotCache sub_snapshot;
    sub_snapshot.dir = snapshot_dir_for(data_dir);
    sub_snapshot.source_db = config.sub_db_path;
    SnapshotCache cloud_snapshot;
    cloud_snapshot.dir = sub_snapshot.dir;
    cloud_snapshot.source_db = config.gallery_db_path;

    TrashSchema schema;
    bool schema_ok = probe_schema(&sub_snapshot, "DeleteRecord", &schema);
    planner.status().schema_ok = schema_ok;
    if (!schema_ok) planner.status().off_reason = "schema_unavailable";

    TrashSchema tag_schema;
    if (probe_schema(&sub_snapshot, "TrashSyncTag", &tag_schema)) {
        std::string sql;
        std::string error;
        if (build_trash_sync_tag_query(tag_schema, &sql, &error)) {
            TagContext tag_ctx;
            const SnapshotPolicy policy;
            const SnapshotQueryResult result = snapshot_query(&sub_snapshot, sql.c_str(), nullptr,
                                                              tag_row_cb, &tag_ctx, monotonic_ms(),
                                                              policy);
            engine_log(data_dir.c_str(), "p1c_trash_tag rows=%d sync_tag=%s query_ok=%d",
                       result.rows, tag_ctx.sync_tag.empty() ? "-" : tag_ctx.sync_tag.c_str(),
                       result.ok ? 1 : 0);
        }
    }

    const int watch_fd = [&]() -> int {
        if (!config.watch_enabled) return -1;
        const int fd = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
        if (fd < 0) return -1;
        const int wd = inotify_add_watch(fd, kGalleryDbDir,
                                         IN_MODIFY | IN_CLOSE_WRITE | IN_ATTRIB | IN_MOVED_TO |
                                                 IN_CREATE);
        if (wd < 0) {
            close(fd);
            return -1;
        }
        return fd;
    }();
    planner.status().watch_ok = watch_fd >= 0;
    if (watch_fd < 0 && planner.status().off_reason.empty()) {
        planner.status().off_reason = "sub_wal_watch_unavailable";
    }
    engine_log(data_dir.c_str(),
               "p1c_start watch=%s table=DeleteRecord schema=%d dry_run=%d debounce_ms=%d "
               "poll_ms=%d max_plans=%d snapshot_dir=%s",
               watch_fd >= 0 ? "on" : "off", schema_ok ? 1 : 0, config.dry_run ? 1 : 0,
               config.debounce_ms, config.poll_ms, kTrashMaxPlansPerRound,
               sub_snapshot.dir.c_str());

    std::unordered_map<int64_t, int64_t> retry_after;
    TrashLedger ledger;
    int64_t next_poll_ms = 0;
    int64_t next_publish_ms = 0;
    int64_t next_lock_check_ms = 0;
    int64_t last_event_log_ms = 0;
    int64_t last_query_error_ms = -1;
    bool event_this_round = false;

    while (!g_runtime.stop.load() && !(cancel && cancel->load())) {
        if (watch_fd >= 0) {
            struct pollfd pfd {};
            pfd.fd = watch_fd;
            pfd.events = POLLIN;
            const int ready = poll(&pfd, 1, 50);
            if (ready > 0 && (pfd.revents & POLLIN)) {
                char buffer[4096] __attribute__((aligned(__alignof__(struct inotify_event))));
                ssize_t got = 0;
                while ((got = read(watch_fd, buffer, sizeof(buffer))) > 0) {
                    for (char* p = buffer; p < buffer + got;) {
                        const auto* event = reinterpret_cast<const inotify_event*>(p);
                        if (event->len > 0 &&
                            std::strcmp(event->name, kGallerySubDbWalName) == 0) {
                            debouncer.notify(monotonic_ms());
                        }
                        p += sizeof(struct inotify_event) + event->len;
                    }
                }
            }
        } else {
            struct timespec pause {0, 50 * 1000 * 1000};
            nanosleep(&pause, nullptr);
        }

        const int64_t now = monotonic_ms();
        bool run_round = false;
        if (debouncer.take(now)) run_round = true;
        if (now >= next_poll_ms) {
            run_round = true;
            next_poll_ms = now + config.poll_ms;
        }
        if (!run_round) continue;

        planner.begin_round();
        mover.begin_round();
        event_this_round = false;
        if (!schema_ok) {
            // A sub-db created after the engine started (first launch) is
            // picked up here instead of requiring an app restart.
            schema_ok = probe_schema(&sub_snapshot, "DeleteRecord", &schema);
            planner.status().schema_ok = schema_ok;
            if (schema_ok) planner.status().off_reason.clear();
        }
        if (!schema_ok) continue;

        std::string sql;
        std::string error;
        if (!build_delete_record_query(schema, config.max_rows, &sql, &error)) {
            planner.status().off_reason = error;
            engine_log(data_dir.c_str(), "p1c_query_failed reason=build_%s", error.c_str());
            continue;
        }
        RoundContext ctx;
        ctx.config = &config;
        ctx.planner = &planner;
        ctx.cloud_snapshot = &cloud_snapshot;
        ctx.data_dir = &data_dir;
        ctx.ledger = &ledger;
        ctx.move_ctx = &move_ctx;
        ctx.retry_after = &retry_after;
        ctx.mover = mover.enabled() ? &mover : nullptr;
        ctx.now_s = static_cast<int64_t>(time(nullptr));
        ctx.now_ms = now;
        const SnapshotPolicy policy;
        const SnapshotQueryResult result = snapshot_query(&sub_snapshot, sql.c_str(), nullptr,
                                                          delete_row_cb, &ctx, now, policy);
        planner.status().snapshot_ok = result.ok;
        planner.status().snapshot_error = result.ok ? std::string() : result.error;
        planner.status().queries += result.ok ? 1 : 0;
        planner.status().moved = mover.moved();
        planner.status().move_failed = mover.failed();
        if (!result.ok) {
            if (last_query_error_ms < 0 || now - last_query_error_ms >= 60000) {
                last_query_error_ms = now;
                engine_log(data_dir.c_str(),
                           "p1c_query_failed reason=%s rc=%d rows=%d retried_wal=%d retried_copy=%d",
                           result.error.c_str(), result.rc, result.rows,
                           result.retried_without_wal ? 1 : 0,
                           result.retried_full_copy ? 1 : 0);
            }
        } else if (ctx.planned_lines > 0) {
            event_this_round = true;
        }
        if (ctx.plan_write_failed) {
            engine_log(data_dir.c_str(), "p1c_plan_write_failed file=%s", kTrashPlanName);
        }
        if (result.ok && planner.status().last_event_at > 0 &&
            (last_event_log_ms == 0 || now - last_event_log_ms >= 1000)) {
            last_event_log_ms = now;
            engine_log(data_dir.c_str(),
                       "p1c_round rows=%d new_events=%lld planned=%lld local_only=%lld "
                       "no_remote=%lld uncertain=%lld moved=%lld move_failed=%lld",
                       result.rows, static_cast<long long>(planner.status().observed),
                       static_cast<long long>(planner.status().planned),
                       static_cast<long long>(planner.status().skipped_local_only),
                       static_cast<long long>(planner.status().skipped_no_remote),
                       static_cast<long long>(planner.status().uncertain),
                       static_cast<long long>(mover.moved()),
                       static_cast<long long>(mover.failed()));
        }

        if (now >= next_publish_ms || event_this_round) {
            next_publish_ms = now + 1000;
            if (sink.publish) sink.publish(sink.ctx, planner.status());
        }

        if (now >= next_lock_check_ms) {
            next_lock_check_ms = now + 2000;
            const std::string lock = join_path(data_dir, "SAFE_LOCK");
            if (access(lock.c_str(), F_OK) == 0) {
                engine_log(data_dir.c_str(), "p1c_stop reason=safe_lock");
                break;
            }
        }
    }

    if (watch_fd >= 0) close(watch_fd);
    planner.status().enabled = false;
    if (sink.publish) sink.publish(sink.ctx, planner.status());
    engine_log(data_dir.c_str(),
               "p1c_stop observed=%lld planned=%lld local_only=%lld no_remote=%lld "
               "local_present=%lld uncertain=%lld moves=%lld move_failed=%lld",
               static_cast<long long>(planner.status().observed),
               static_cast<long long>(planner.status().planned),
               static_cast<long long>(planner.status().skipped_local_only),
               static_cast<long long>(planner.status().skipped_no_remote),
               static_cast<long long>(planner.status().skipped_local_present),
               static_cast<long long>(planner.status().uncertain),
               static_cast<long long>(mover.moved()),
               static_cast<long long>(mover.failed()));

    std::lock_guard<std::mutex> lock(g_runtime.mutex);
    g_runtime.running = false;
}

}  // namespace

bool p1c_start_for_process(const char* data_dir, const GuardState& state,
                           const TrashStatusSink& sink, std::atomic<bool>* cancel) {
    if (!data_dir || !*data_dir) return false;
    const TrashConfig config = p1c_config_from_guard(state);
    // Explicit gates, fail closed: trash.watch / trash.enabled must be on and
    // no SAFE_LOCK sentinel may exist. A fresh install runs neither watcher.
    if (!config.enabled) {
        engine_log(data_dir, "p1c_skip reason=disabled");
        return false;
    }
    const std::string lock_path = std::string(data_dir) + "/SAFE_LOCK";
    if (access(lock_path.c_str(), F_OK) == 0) {
        engine_log(data_dir, "p1c_skip reason=sentinel");
        return false;
    }
    std::lock_guard<std::mutex> lock(g_runtime.mutex);
    if (g_runtime.running) return false;
    g_runtime.data_dir = data_dir;
    g_runtime.stop.store(false);
    g_runtime.running = true;
    g_runtime.thread = std::thread(p1c_thread_main, g_runtime.data_dir, sink, cancel, config);
    return true;
}

void p1c_stop_for_process() {
    std::thread worker;
    {
        std::lock_guard<std::mutex> lock(g_runtime.mutex);
        if (!g_runtime.running) return;
        g_runtime.stop.store(true);
        worker = std::move(g_runtime.thread);
    }
    if (worker.joinable()) worker.join();
}

}  // namespace mgs

#else  // _WIN32

namespace mgs {

bool p1c_start_for_process(const char*, const GuardState&, const TrashStatusSink&,
                           std::atomic<bool>*) {
    return false;
}
void p1c_stop_for_process() {}

}  // namespace mgs

#endif
