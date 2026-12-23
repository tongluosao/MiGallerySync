// Host: c++ -std=c++20 -I src/main/cpp src/test/cpp/scanner_admission_test.cpp
//       src/main/cpp/{scanner,journal,json_lite}.cpp -o scanner_admission_test
#include "journal.h"
#include "scanner.h"

#include <cassert>
#include <filesystem>
#include <set>
#include <string>
#include <vector>

namespace {
class Album final : public mgs::FsOps {
  public:
    bool list_dir(const std::string&, std::vector<std::string>* names, std::string*) override {
        *names = {"large.mp4", "old.jpg", "z-new.jpg"};
        return true;
    }
    mgs::PathStat stat_path(const std::string& path) override {
        using Kind = mgs::PathStat::Kind;
        if (path == "/root/DCIM") return {Kind::Dir, 0, 0};
        return {Kind::File, path.ends_with("mp4") ? 100 : 8, 123};
    }
    void sleep_ms(int64_t) override {}
    int64_t mono_ms() override { return 0; }
};
}  // namespace

int main(int argc, char** argv) {
    if (argc != 2 || std::filesystem::exists(argv[1])) return 2;
    Album fs;
    mgs::Journal journal;
    std::string err;
    assert(journal.open(argv[1], &err));
    assert(journal.append_add("DCIM/old.jpg", 8, 123, 1, &err));
    mgs::ScanConfig cfg;
    cfg.roots = {"/root/DCIM"};
    cfg.storage_root = "/root";
    cfg.max_new_files = 1;
    cfg.max_file_bytes = 8;
    std::set<std::string> queue;
    cfg.known = [&](const std::string& path, int64_t, int64_t) { return queue.contains(path); };
    bool writable = true;
    cfg.enqueue = [&](const std::string& path, int64_t, int64_t) {
        return writable && queue.insert(path).second;
    };
    auto scan = [&] { return mgs::Scanner(&fs, cfg, &journal).run(nullptr); };
    assert(scan().queued == 1 && queue.contains("DCIM/old.jpg"));
    assert(journal.record_count() == 1);
    writable = false;
    auto failed = scan();
    assert(failed.queued == 0 && failed.errors == 1 && journal.record_count() == 1);
    writable = true;
    assert(scan().queued == 1 && queue.contains("DCIM/z-new.jpg"));
    auto complete = scan();
    assert(complete.skipped_dup == 2 && complete.queued == 0 && complete.skipped_excluded == 1);
    cfg.max_file_bytes = 0;
    assert(scan().queued == 1 && queue.contains("DCIM/large.mp4"));
    assert(journal.record_count() == 3);
    journal.close();
    std::filesystem::remove(argv[1]);
}
