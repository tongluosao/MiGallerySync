// Link with the native engine (excluding JNI). Exercise the actual scanner,
// persistent queue and status API. Only the WebDAV endpoint is simulated.
#include "upload_self_drive.h"
#include "status_server.h"
#include "meta_snapshot.h"

#include <algorithm>
#include <cassert>
#include <chrono>
#include <filesystem>
#include <fstream>
#include <map>
#include <mutex>

namespace {
namespace fs = std::filesystem;
using namespace mgs;

struct Cloud {
    std::mutex mu;
    std::map<std::string, int64_t> files;
    int puts = 0;
    int probes = 0;
};

struct Dav final : DavOps {
    Cloud& cloud;
    explicit Dav(Cloud& c) : cloud(c) {}
    DavResult head(const std::string& url) override {
        std::lock_guard lock(cloud.mu);
        ++cloud.probes;
        const auto found = cloud.files.find(url);
        DavResult result;
        result.status = found == cloud.files.end() ? 404 : 200;
        if (result.status == 200) result.content_length = found->second;
        return result;
    }
    DavResult propfind_size(const std::string& url) override {
        auto result = head(url);
        if (result.status == 200) result.status = 207;
        return result;
    }
    DavResult mkcol(const std::string&) override {
        DavResult result;
        result.status = 201;
        return result;
    }
    DavResult put(const std::string& url, const std::string& path, int64_t bytes,
                  std::atomic<bool>*) override {
        std::lock_guard lock(cloud.mu);
        assert(!cloud.files.contains(url));
        cloud.files[url] = bytes;
        ++cloud.puts;
        DavResult result;
        result.status = 201;
        assert(meta_sha256_file(path, &result.sha256_hex, nullptr));
        result.bytes_sent = result.bytes_read = bytes;
        return result;
    }
    bool verify_uploaded(const std::string& url, int64_t bytes, const std::string& hash,
                         std::atomic<bool>*) override {
        std::lock_guard lock(cloud.mu);
        return hash.size() == 64 && cloud.files.at(url) == bytes;
    }
};
}  // namespace

int main() {
    const auto root = fs::temp_directory_path() / ("mgs-backlog-" +
            std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()));
    if (!fs::create_directory(root)) return 1;
    fs::create_directories(root / "storage/DCIM");
    fs::create_directory(root / "data");
    UploadRoundConfig config;
    config.scan.storage_root = config.queue.storage_root = (root / "storage").generic_string();
    config.scan.roots = {config.scan.storage_root + "/DCIM"};
    config.scan.stability_ms = 0;
    config.queue.data_dir = (root / "data").generic_string();
    config.journal_path = config.queue.data_dir + "/journal.log";
    config.queue.base_url = "https://dav.example";
    config.queue.remote_root = "/test";
    config.queue.wifi_only = config.queue.meta_enabled = config.queue.overwrite = false;
    config.queue.concurrency = 4;
    config.queue.max_files_per_run = 50;
    config.queue.recheck_id = 1;

    Cloud cloud;
    const std::string prefix = "https://dav.example/test/DCIM/";
    for (int i = 0; i < 121; ++i) {
        const auto name = std::to_string(1000 + i) + ".jpg";
        std::ofstream(root / "storage/DCIM" / name, std::ios::binary) << "test";
        if (i < 50) cloud.files[prefix + name] = i == 22 ? 6 : 4;
    }
    StatusStore status;
    UploadRoundHooks hooks;
    hooks.status = &status;
    hooks.make_dav = [&](const auto&, const auto&, const auto&) { return new Dav(cloud); };
    int backfills = 0;
    hooks.meta_backfill_round = [&] { ++backfills; };
    std::atomic<bool> cancel{false};
    int batches = 0;
    hooks.log = [&](const std::string& line) {
        if (!line.starts_with("queue_done ")) return;
        const auto snap = status.snapshot();
        assert(snap.has_queue && backfills == 0);
        if (++batches == 1) {
            assert(line.find("attempted=50 uploaded=0 skipped=49 failed=1") != std::string::npos);
            assert(snap.queue.pending == 71 && line.ends_with("more=1"));
        }
    };
    const auto first = run_upload_round(config, hooks, &cancel);
    assert(first.queued == 121 && batches == 3 && backfills == 1);
    assert(cloud.puts == 71 && cloud.files.at(prefix + "1022.jpg") == 6);
    const auto summary = status.snapshot().queue;
    assert(summary.done == 120 && summary.failed == 1 && summary.pending == 0);
    assert(status.queue_items().size() == 1 && status.queue_items()[0].error == "remote_conflict");

    hooks.log = {};
    const auto probes = cloud.probes;
    run_upload_round(config, hooks, &cancel);
    assert(cloud.probes == probes && status.snapshot().queue.failed == 1);

    // A byte cap must never turn an oversized item into a busy loop.
    ++config.queue.recheck_id;
    config.queue.max_bytes_per_run = 1;
    run_upload_round(config, hooks, &cancel);
    assert(cloud.probes == probes && status.snapshot().queue.pending == 121 && backfills == 2);

    // Stop on a batch boundary, then resume from the same generation.
    config.queue.max_bytes_per_run = 0;
    hooks.log = [&](const std::string& line) {
        if (line.starts_with("queue_done ")) cancel = true;
    };
    const auto stopped = run_upload_round(config, hooks, &cancel);
    assert(stopped.cancelled && status.snapshot().queue.pending == 71 && backfills == 2);
    const auto after_stop = cloud.probes;
    cancel = false;
    hooks.log = {};
    run_upload_round(config, hooks, &cancel);
    assert(cloud.probes == after_stop + 71 && cloud.puts == 71 && backfills == 3);
    assert(status.snapshot().queue.pending == 0 && status.snapshot().queue.failed == 1);
    {
        Queue receipts(config.queue, nullptr, nullptr, nullptr, nullptr);
        assert(receipts.load_receipts());
        int64_t bytes = 0;
        std::string hash;
        assert(receipts.receipt("DCIM/1100.jpg", INT64_MAX, &bytes, &hash));
        assert(bytes == 4 && hash.size() == 64);
        assert(!receipts.receipt("DCIM/1100.jpg", 1, &bytes, &hash));
        assert(!receipts.receipt("DCIM/1022.jpg", INT64_MAX, &bytes, &hash));
        auto next = config.queue;
        ++next.recheck_id;
        Queue stale(next, nullptr, nullptr, nullptr, nullptr);
        assert(stale.load_receipts());
        assert(!stale.receipt("DCIM/1100.jpg", INT64_MAX, &bytes, &hash));
    }
    // Old installations can have both limits. A generous byte allowance
    // must not stop the queue at 50. A smaller one must span all batches.
    for (const auto limit : {4096, 200, 241}) {
        ++config.queue.recheck_id;
        config.queue.max_bytes_per_run = limit;
        const int expected = std::min(121, limit / 4);
        const int before = cloud.probes;
        int rounds = 0;
        hooks.log = [&](const std::string& line) {
            if (!line.starts_with("queue_done ")) return;
            ++rounds;
            const bool last = rounds == (expected + 49) / 50;
            assert(line.ends_with(last ? "more=0" : "more=1"));
            assert((line.find("byte_budget=1") != std::string::npos) ==
                   (last && expected < 121));
        };
        run_upload_round(config, hooks, &cancel);
        assert(rounds == (expected + 49) / 50 && cloud.probes - before == expected);
        assert(status.snapshot().queue.pending == 121 - expected);
        assert(cloud.puts == 71 && cloud.files.at(prefix + "1022.jpg") == 6);
    }
    fs::remove_all(root);
}
