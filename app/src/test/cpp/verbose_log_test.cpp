// Link with guard.cpp and json_lite.cpp. Uses only a unique temporary directory.
#include "guard.h"

#include <cassert>
#include <chrono>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <thread>

using namespace std::chrono;
namespace fs = std::filesystem;

int main() {
    auto now = [] { return duration_cast<milliseconds>(system_clock::now().time_since_epoch()).count(); };
    auto dir = fs::temp_directory_path() / ("mgs-debug-test-" + std::to_string(now()));
    if (!fs::create_directory(dir)) return 1;
    auto record = [&](const char* phase) {
        mgs::engine_debug_phase(dir.string().c_str(), "upload", phase);
    };
    auto config = [&](int64_t until) {
        std::ofstream(dir / "config.json") << "{\"debug\":{\"verbose_until_ms\":" << until << "}}";
    };
    auto wait_for_refresh = [] { std::this_thread::sleep_for(milliseconds(1100)); };
    auto log = dir / "engine.log";
    record("disabled");
    assert(!fs::exists(log));
    wait_for_refresh();
    config(now() + 1800000);
    record("probe_start");
    assert(fs::exists(log));
    std::ifstream input(log);
    std::string line;
    std::getline(input, line);
    input.close();
    assert(line.find("event=upload_phase level=DEBUG name=probe_start") != std::string::npos);
    auto size = fs::file_size(log);
    config(0);
    wait_for_refresh();
    record("after_manual_disable");
    assert(fs::file_size(log) == size);
    wait_for_refresh();
    config(now() + 450);
    record("put_start");
    assert(fs::file_size(log) > size);
    size = fs::file_size(log);
    std::this_thread::sleep_for(milliseconds(525));
    record("after_expiry");
    assert(fs::file_size(log) == size);
    wait_for_refresh();
    config(now() + 3600000);
    record("invalid_window");
    assert(fs::file_size(log) == size);
    std::ofstream(dir / "config.json") << "{";
    wait_for_refresh();
    record("invalid_config");
    assert(fs::file_size(log) == size);
    mgs::engine_log(dir.string().c_str(), "event=scan_done");
    assert(fs::file_size(log) > size);
    fs::remove(dir / "config.json");
    fs::remove(log);
    fs::remove(dir);
}
