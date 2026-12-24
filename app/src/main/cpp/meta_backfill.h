// mgs-meta/2 remote backfill engine (metadata-v2-spec §8, §9).
//
// Enumerates the remote media tree (PROPFIND Depth:1, bounded depth/size),
// pairs every original with its <root>/.mgs-meta sidecar, proves that the
// local original matches the remote bytes (length + SHA-256), and writes a
// complete v2 sidecar for every missing or v1/v2-incomplete entry. It never
// PUTs, MOVEs or DELETEs an original and never overwrites a conflicting
// sidecar. Runs on its own thread with its own connection options so the
// upload/download queues are never blocked.
#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "dav.h"
#include "guard.h"
#include "sidecar_v2.h"

namespace mgs::meta_v2 {

struct BackfillConfig {
    std::string data_dir;
    std::string storage_root = "/storage/emulated/0";
    std::string base_url;
    std::string remote_root = "/MiGallerySync";
    std::string user;
    std::string pass;
    dav::Options dav_options;
    int64_t interval_ms = 3600000;
    int max_files = 200;        // 0 = unlimited
    int64_t throttle_ms = 200;
    int64_t first_delay_ms = 60000;
    std::vector<std::string> scan_dirs;  // optional extra roots (absolute)
};

class MetaBackfill {
  public:
    // gate: guard.config_valid && mode!=ReadOnly && !safe_lock && !crash_flag &&
    // meta.enabled && meta.backfill_enabled && valid webdav url.
    static bool gate_ok(const GuardState& guard);

    // "" when the gate allows a pass; otherwise a stable reason token
    // (config_invalid, sentinel, meta_disabled, backfill_disabled, read_only,
    // no_url, invalid_url) used by the structured meta_backfill_skip logs.
    static std::string skip_reason(const GuardState& guard);

    MetaBackfill(BackfillConfig config, std::function<void(const std::string&)> log = nullptr);
    ~MetaBackfill();

    // Starts the background thread. First run after config.first_delay_ms,
    // then every config.interval_ms. A gated-off state stops the worker.
    bool start();
    void stop();
    // Request an immediate pass (the /control meta_backfill verb); the next
    // scheduled run is reset to interval_ms after this pass.
    void trigger_now();
    // Ask a running pass to stop after the current item (bounded latency).
    void request_cancel();

    bool running() const;
    bool pass_active() const;
    // Synchronous single pass (host tests + self-drive). Returns the number of
    // sidecars written in this pass.
    int run_pass();

    // Test seam (injected clock/sleep; default real time).
    void set_clock(std::function<int64_t()> clock_ms);
    void set_sleeper(std::function<void(int64_t)> sleeper_ms);

  private:
    struct Entry {
        std::string rel;
    };
    struct RemoteTree {
        std::vector<Entry> media;
        std::vector<std::string> sidecars;  // rel keys that have a .mgs-meta sidecar
    };
    struct Fetch {
        bool ok = false;
        bool missing = false;
        bool invalid = false;  // oversized sidecar body: invalid_size, not a read error
        std::string body;
        std::string reason;
    };
    enum class Action {
        Done,
        Missing,
        Invalid,
        Conflict,
        ConflictStale,
        NoLocal,
        MismatchLength,
        MismatchSha,
        Ok,
        Cancelled,
        Error,
    };

    void thread_main();
    bool cancelled() const;
    void sleep_ms(int64_t ms);
    int64_t now_ms() const;

    bool parse_base();
    dav::Url url_for(const std::string& rel) const;
    dav::Url meta_url(const std::string& rel, const std::string& dir = std::string()) const;
    dav::Url hash_url(const std::string& rel) const;
    dav::Options options_for(bool transfer) const;

    bool enumerate_remote(RemoteTree* tree);
    bool enumerate_dir(const std::string& rel_dir, int depth, RemoteTree* tree);
    Fetch fetch_meta(const std::string& rel);
    Fetch fetch_hash_sidecar(const std::string& rel);
    bool propfind_size(const std::string& rel, int64_t* size, std::string* reason);
    bool remote_sha256(const std::string& rel, int64_t size, std::string* sha, std::string* reason,
                       bool* cancelled_out);
    bool local_exists(const std::string& rel, std::string* abs, int64_t* size, int64_t* mtime_ms) const;
    std::string write_sidecar(const std::string& rel, const std::string& body, bool* upgraded,
                              std::string* reason);
    void log(const std::string& line);

    Action process_entry(const std::string& rel, std::string* detail, bool* upgraded_out,
                         std::string* written_sha);
    void process_pending(State* state, int* writes, bool* mutated);

    BackfillConfig config_;
    std::function<void(const std::string&)> log_;
    std::function<int64_t()> clock_;
    std::function<void(int64_t)> sleeper_;

    mutable std::mutex mu_;
    std::condition_variable cv_;
    std::thread thread_;
    bool started_ = false;
    bool stop_ = false;
    bool trigger_ = false;
    std::atomic<bool> cancel_{false};
    std::atomic<bool> pass_active_{false};
    int64_t next_run_ms_ = 0;

    mutable std::mutex base_mu_;
    dav::Url base_;
    bool base_ok_ = false;
    std::string base_err_;

    std::mutex log_mu_;
};

}  // namespace mgs::meta_v2
