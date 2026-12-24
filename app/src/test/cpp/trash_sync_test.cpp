#include "trash_watcher.h"
#include <cassert>
#include <filesystem>
#include <fstream>

using namespace mgs;

int main() {
    constexpr int64_t now = 1798000000;
    const std::string path = "/storage/emulated/0/DCIM/Camera/a b.jpg";
    TrashRecord record;
    for (auto ts : {now, now * 1000 + 123}) {
        SqliteRow row{{"1", false}, {std::to_string(ts), false}, {path, false},
                      {"1", false}, {"Delete", false}, {"0", false}};
        assert(parse_delete_record_row(row, &record));
        assert(record.timestamp == now && trash_record_eligible(record, now * 1000, now));
        assert(!trash_record_eligible(record, record.deleted_ms + 1, now));
        assert(!trash_record_eligible(record, 0, now));
        assert(!trash_move_due(record, now - 1));
        assert(!trash_move_due(record, now + kTrashTtlSeconds));
    }
    assert(record.deleted_ms == now * 1000 + 123);
    for (int reason : {13, 93, -1}) {
        auto cleanup = record;
        cleanup.reason = reason;
        assert(!trash_record_eligible(cleanup, 1, now));
    }
    TrashSignals signals;
    using Tri = TrashSignals::Tri;
    signals.remote_exists = Tri::Yes;
    signals.local_exists = Tri::No;
    assert(trash_classify(signals) == TrashAction::SkipUncertain);
    signals.cloud_row_present = Tri::Yes;
    assert(trash_classify(signals) == TrashAction::SkipLocalOnly);
    signals.cloud_row_present = Tri::No;
    assert(trash_classify(signals) == TrashAction::PlanRemoteMove);
    signals.local_exists = Tri::Yes;
    assert(trash_classify(signals) == TrashAction::SkipLocalPresent);
    int calls = 0;
    TrashMoveHooks hooks;
    hooks.ctx = &calls;
    hooks.move = [](void* raw, const std::string& src, const std::string& dst, std::string*) {
        assert(src == "/test/DCIM/Camera/a%20b.jpg");
        assert(dst == "/test_trash/DCIM/Camera/a%20b.jpg");
        return ++*static_cast<int*>(raw) == 2;
    };
    TrashMoverConfig cfg;
    cfg.enabled = true;
    cfg.remote_root = "/test";
    cfg.max_moves_per_round = 1;
    TrashMover mover(cfg, hooks);
    assert(mover.move(record, now).state == TrashMoveState::Failed);
    mover.begin_round();
    assert(mover.move(record, now).state == TrashMoveState::Moved);
    assert(mover.move(record, now).state == TrashMoveState::Skipped);
    cfg.dry_run = true;
    assert(TrashMover(cfg, hooks).move(record, now).state == TrashMoveState::Skipped);
    assert(calls == 2);
    namespace fs = std::filesystem;
    auto dir = fs::temp_directory_path() / ("trash-test-" +
        std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()));
    if (!fs::create_directory(dir)) return 1;
    auto base = dir.generic_string();
    assert(p1c_read_dry_run(base.c_str()));
    std::ofstream(dir / "config.json") << R"({"trash":{"watch":false,"dry_run":false}})";
    assert(p1c_read_dry_run(base.c_str()));
    std::ofstream(dir / "config.json") << R"({"trash":{"watch":true,"dry_run":false}})";
    assert(!p1c_read_dry_run(base.c_str()));
    TrashConfig config;
    config.webdav_url = "https://example.com/dav";
    assert(p1c_read_dry_run(base.c_str(), &config));
    std::ofstream(dir / "config.json") <<
        R"({"mode":"upload","webdav":{"url":"https://example.com/dav"},"trash":{"watch":true,"dry_run":false}})";
    assert(!p1c_read_dry_run(base.c_str(), &config));
    config.webdav_root = "/changed";
    assert(p1c_read_dry_run(base.c_str(), &config));
    fs::remove_all(dir);
}
