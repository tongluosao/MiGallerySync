#include "media_scan.h"

#include "maps_base.h"
#include "media_time.h"
#include "origin_ledger.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <deque>
#include <map>
#include <mutex>
#include <utility>
#include <string>
#include <thread>
#include <unordered_set>
#include <vector>

#if defined(__ANDROID__)
#include <cerrno>
#include <cstdlib>
#include <dirent.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#define MGS_MEDIA_SCAN_DEVICE 1
#endif

namespace mgs::media_scan {
namespace {

bool ext_is(const std::string& ext, const char* const* list, size_t n) {
    for (size_t i = 0; i < n; ++i) {
        if (ext == list[i]) return true;
    }
    return false;
}

std::string lower_ext(const std::string& path) {
    const size_t slash = path.rfind('/');
    const size_t dot = path.rfind('.');
    if (dot == std::string::npos || dot <= slash || dot + 1 >= path.size()) return std::string();
    std::string ext = path.substr(dot + 1);
    for (char& c : ext) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return ext;
}

#if defined(MGS_MEDIA_SCAN_DEVICE)
std::string path_hash(const std::string& path) {
    uint64_t hash = 1469598103934665603ULL;
    for (const char c : path) {
        hash ^= static_cast<unsigned char>(c);
        hash *= 1099511628211ULL;
    }
    char buf[9] = {};
    std::snprintf(buf, sizeof(buf), "%08x", static_cast<unsigned>(hash >> 32));
    return std::string(buf);
}
#endif

void (*g_logger)(const char*) = nullptr;

#if defined(MGS_MEDIA_SCAN_DEVICE)
void emit(const std::string& line) {
    void (*fn)(const char*) = g_logger;
    if (fn != nullptr) fn(line.c_str());
}
#endif

#if defined(MGS_MEDIA_SCAN_DEVICE)

constexpr uint64_t kGlobalRuntimeStateVaddr = 0x2544318ull;
constexpr uint64_t kGlobalRuntimeArcVaddr = 0x2544320ull;
constexpr uint64_t kRuntimeAccessGuardVaddr = 0x82f700ull;
// adrp x8,0x2544000; add x8,x8,#0x318; ldar x8,[x8]; cmp x8,#2
const unsigned char kRuntimeAccessGuardBytes[16] = {
        0xa8, 0xe8, 0x00, 0xb0, 0x08, 0x61, 0x0c, 0x91,
        0x08, 0xfd, 0xdf, 0xc8, 0x1f, 0x09, 0x00, 0xf1,
};

using ScanFn = bool (*)(const uint64_t* runtime_word, const char* path, size_t len);

std::string g_data_dir;
std::mutex g_scan_mu;
bool g_fp_loaded = false;
std::map<std::string, std::pair<int64_t, int64_t>> g_scanned;

bool stat_fingerprint(const std::string& path, int64_t* size, int64_t* mtime) {
    struct stat st {};
    if (::stat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) return false;
    *size = static_cast<int64_t>(st.st_size);
    *mtime = static_cast<int64_t>(st.st_mtime);
    return true;
}

void load_scanned_locked() {
    if (g_fp_loaded) return;
    g_fp_loaded = true;
    if (g_data_dir.empty()) return;
    const std::string file = g_data_dir + "/media_scanned.tsv";
    FILE* f = std::fopen(file.c_str(), "r");
    if (f == nullptr) return;
    char line[2048];
    while (std::fgets(line, sizeof(line), f) != nullptr) {
        char* t1 = std::strchr(line, '\t');
        if (t1 == nullptr) continue;
        *t1++ = 0;
        char* t2 = std::strchr(t1, '\t');
        if (t2 == nullptr) continue;
        *t2++ = 0;
        char* nl = std::strchr(t2, '\n');
        if (nl != nullptr) *nl = 0;
        char* end1 = nullptr;
        char* end2 = nullptr;
        const long long size = std::strtoll(t1, &end1, 10);
        const long long mtime = std::strtoll(t2, &end2, 10);
        if (end1 == t1 || end2 == t2 || size <= 0) continue;
        std::string path;
        if (!mgs::origin::hex_decode(line, &path)) continue;
        g_scanned[line] = {static_cast<int64_t>(size), static_cast<int64_t>(mtime)};
    }
    std::fclose(f);
}

bool scanned_matches(const std::string& path, int64_t size, int64_t mtime) {
    const std::string key = mgs::origin::hex_encode(path);
    auto it = g_scanned.find(key);
    return it != g_scanned.end() && it->second.first == size && it->second.second == mtime;
}

void record_scanned(const std::string& path) {
    int64_t size = 0;
    int64_t mtime = 0;
    if (!stat_fingerprint(path, &size, &mtime)) return;
    std::lock_guard<std::mutex> lock(g_scan_mu);
    load_scanned_locked();
    const std::string key = mgs::origin::hex_encode(path);
    auto it = g_scanned.find(key);
    if (it != g_scanned.end() && it->second.first == size && it->second.second == mtime) return;
    g_scanned[key] = {size, mtime};
    if (g_data_dir.empty()) return;
    const std::string file = g_data_dir + "/media_scanned.tsv";
    const std::string line = key + "\t" + std::to_string(size) + "\t" + std::to_string(mtime) + "\n";
    const int fd = ::open(file.c_str(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0) return;
    size_t off = 0;
    while (off < line.size()) {
        const ssize_t n = ::write(fd, line.data() + off, line.size() - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (n == 0) break;
        off += static_cast<size_t>(n);
    }
    ::close(fd);
}

struct Scanner {
    uintptr_t base = 0;
    uint64_t runtime_word = 0;
    ScanFn scan = nullptr;
    void* handle = nullptr;
    bool resolved = false;
    bool failed = false;
    std::string why;
};

Scanner g_scanner;
std::mutex g_scanner_mu;

bool read_u32(uintptr_t addr, uint32_t* out) {
    unsigned char buf[4] = {};
    if (!mgs::maps_read_self_mem(nullptr, addr, buf, sizeof(buf))) return false;
    std::memcpy(out, buf, sizeof(buf));
    return true;
}

bool read_u64(uintptr_t addr, uint64_t* out) {
    unsigned char buf[8] = {};
    if (!mgs::maps_read_self_mem(nullptr, addr, buf, sizeof(buf))) return false;
    std::memcpy(out, buf, sizeof(buf));
    return true;
}

bool resolve_scanner(Scanner* out, std::string* why) {
    std::vector<mgs::MapsRegion> regions;
    if (mgs::maps_read_self(&regions) == 0) {
        *why = "maps";
        return false;
    }
    mgs::ExportGuard guard;
    std::memcpy(guard.bytes, kRuntimeAccessGuardBytes, sizeof(guard.bytes));
    guard.len = sizeof(guard.bytes);
    guard.vaddr = kRuntimeAccessGuardVaddr;
    mgs::MapsBaseSearchStats stats;
    const uintptr_t base = mgs::maps_find_verified_base(
            regions, "libapp_gallery.so", mgs::maps_read_self_mem, nullptr, &guard, 1, &stats);
    if (base == 0) {
        *why = stats.candidates == 0 ? "lib_not_loaded" : "base_unverified";
        return false;
    }
    uint32_t state = 0;
    uint64_t runtime_word = 0;
    if (!read_u32(base + kGlobalRuntimeStateVaddr, &state) || state != 2) {
        *why = "runtime_not_ready";
        return false;
    }
    if (!read_u64(base + kGlobalRuntimeArcVaddr, &runtime_word) || runtime_word == 0) {
        *why = "runtime_null";
        return false;
    }
    void* handle = ::dlopen("libhyper_os_media_public.so", RTLD_NOW | RTLD_LOCAL);
    if (handle == nullptr) {
        handle = ::dlopen("/system_ext/lib64/libhyper_os_media_public.so", RTLD_NOW | RTLD_LOCAL);
    }
    if (handle == nullptr) {
        *why = "dlopen";
        return false;
    }
    void* sym = ::dlsym(handle, "media_scanner_connection_scan_file_quietly");
    if (sym == nullptr) {
        ::dlclose(handle);
        *why = "dlsym";
        return false;
    }
    out->base = base;
    out->runtime_word = runtime_word;
    out->scan = reinterpret_cast<ScanFn>(sym);
    out->handle = handle;
    out->resolved = true;
    out->failed = false;
    why->clear();
    return true;
}

#endif  // MGS_MEDIA_SCAN_DEVICE

#if defined(MGS_MEDIA_SCAN_DEVICE)

struct QueueState {
    std::mutex mu;
    std::condition_variable cv;
    std::deque<std::string> pending;
    std::unordered_set<std::string> queued;
    bool started = false;
};

QueueState& queue_state() {
    static QueueState* state = new QueueState();
    return *state;
}

void start_worker_locked(QueueState& s) {
    if (s.started) return;
    s.started = true;
    std::thread([&s] {
        bool gave_up_logged = false;
        for (;;) {
            std::deque<std::string> batch;
            {
                std::unique_lock<std::mutex> lock(s.mu);
                s.cv.wait(lock, [&s] { return !s.pending.empty(); });
                batch.swap(s.pending);
            }
            // A path is removed from queued only after it is handled so a
            // second landing of the same file during processing can enqueue it
            // again (the rescan after preview replacement relies on that).
            const auto started = std::chrono::steady_clock::now();
            for (size_t i = 0; i < batch.size(); ++i) {
                const std::string& path = batch[i];
                bool ok = false;
                {
                    std::lock_guard<std::mutex> sl(g_scanner_mu);
                    if (g_scanner.resolved) {
                        uint64_t word = g_scanner.runtime_word;
                        const auto t0 = std::chrono::steady_clock::now();
                        ok = g_scanner.scan(&word, path.c_str(), path.size());
                        const auto t1 = std::chrono::steady_clock::now();
                        const long long ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                                                     t1 - t0)
                                                     .count();
                        char line[160];
                        std::snprintf(line, sizeof(line),
                                      "media_scan path_hash=%s ok=%d ms=%lld",
                                      path_hash(path).c_str(), ok ? 1 : 0, ms);
                        emit(line);
                        if (ok) record_scanned(path);
                    } else {
                        std::string r;
                        if (resolve_scanner(&g_scanner, &r)) {
                            uint64_t word = g_scanner.runtime_word;
                            ok = g_scanner.scan(&word, path.c_str(), path.size());
                            char line[160];
                            std::snprintf(line, sizeof(line),
                                          "media_scan path_hash=%s ok=%d ms=0",
                                          path_hash(path).c_str(), ok ? 1 : 0);
                            emit(line);
                            if (ok) record_scanned(path);
                        } else {
                            // libapp_gallery is mapped after native_init; keep
                            // the queue until it appears (bounded by 60 s).
                            const auto waited = std::chrono::steady_clock::now() - started;
                            if (waited > std::chrono::seconds(60)) {
                                if (!gave_up_logged) {
                                    emit("media_scan_unavailable reason=" + r);
                                    gave_up_logged = true;
                                }
                                std::lock_guard<std::mutex> ql(s.mu);
                                for (size_t k = i; k < batch.size(); ++k) s.queued.erase(batch[k]);
                                break;
                            }
                            // Put the rest back and retry shortly.
                            {
                                std::lock_guard<std::mutex> ql(s.mu);
                                for (size_t k = batch.size(); k > i; --k) {
                                    const std::string& back = batch[k - 1];
                                    s.pending.push_front(back);
                                }
                            }
                            std::this_thread::sleep_for(std::chrono::milliseconds(300));
                            goto next_round;
                        }
                    }
                }
                if (ok) {
                    // A later scan of the same path (preview replacement) is
                    // allowed once the earlier item is done.
                }
                {
                    std::lock_guard<std::mutex> ql(s.mu);
                    s.queued.erase(path);
                }
            }
        next_round:;
        }
    }).detach();
}

#endif  // MGS_MEDIA_SCAN_DEVICE

}  // namespace

bool media_extension(const std::string& path) {
    static const char* const kExts[] = {
            "jpg", "jpeg", "png", "heic", "heif", "gif", "webp", "bmp", "dng",
            "mp4", "m4v", "mov", "mkv", "webm", "3gp", "3g2", "avi", "ts", "mts", "m2ts",
    };
    const std::string ext = lower_ext(path);
    return !ext.empty() && ext_is(ext, kExts, sizeof(kExts) / sizeof(kExts[0]));
}

bool path_allowed(const std::string& abs_path, const std::string& storage_root) {
    if (abs_path.empty() || abs_path.size() > 1024) return false;
    std::string base = storage_root;
    while (base.size() > 1 && base.back() == '/') base.pop_back();
    if (base.empty()) return false;
    if (abs_path.size() <= base.size() + 1 || abs_path.compare(0, base.size(), base) != 0 ||
        abs_path[base.size()] != '/') {
        return false;
    }
    if (abs_path.find("//") != std::string::npos || abs_path.find("/../") != std::string::npos ||
        abs_path.find("/./") != std::string::npos) {
        return false;
    }
    if (abs_path.size() >= 3 && abs_path.compare(abs_path.size() - 3, 3, "/..") == 0) return false;
    for (unsigned char c : abs_path) {
        if (c == 0 || c == '\n' || c == '\r' || c < 0x20) return false;
    }
    // Hidden components (mirror root .mgs-mirror, preview spool, etc.) are not
    // album media and must not be indexed by MediaStore.
    const std::string rel = abs_path.substr(base.size() + 1);
    size_t start = 0;
    for (;;) {
        const size_t slash = rel.find('/', start);
        const size_t len = slash == std::string::npos ? rel.size() - start : slash - start;
        if (len == 0 || rel[start] == '.') return false;
        if (slash == std::string::npos) break;
        start = slash + 1;
    }
    return media_extension(abs_path);
}

void set_logger(void (*logger)(const char* line)) {
    g_logger = logger;
}

void set_data_dir(const std::string& data_dir) {
#ifdef MGS_MEDIA_SCAN_DEVICE
    std::lock_guard<std::mutex> lock(g_scan_mu);
    if (g_data_dir == data_dir) return;
    g_data_dir = data_dir;
    g_fp_loaded = false;
    g_scanned.clear();
#else
    (void)data_dir;
#endif
}

void enqueue(const std::string& abs_path, const std::string& storage_root) {
    if (!path_allowed(abs_path, storage_root)) return;
#ifdef MGS_MEDIA_SCAN_DEVICE
    QueueState& s = queue_state();
    std::lock_guard<std::mutex> lock(s.mu);
    if (s.queued.find(abs_path) != s.queued.end()) return;
    s.queued.insert(abs_path);
    s.pending.push_back(abs_path);
    start_worker_locked(s);
    s.cv.notify_one();
#else
    (void)abs_path;
    (void)storage_root;
#endif
}

void reconcile_origin(const std::string& data_dir, const std::string& storage_root) {
#ifdef MGS_MEDIA_SCAN_DEVICE
    if (data_dir.empty() || storage_root.empty()) return;
    set_data_dir(data_dir);
    // Statting thousands of origin files on /sdcard takes seconds; never do
    // that on the gallery's startup path (process start timeout).
    std::thread([data_dir, storage_root] {
        mgs::origin::Index index;
        if (!mgs::origin::load_downloaded(data_dir, &index)) return;
        {
            std::lock_guard<std::mutex> lock(g_scan_mu);
            load_scanned_locked();
        }
        constexpr size_t kMaxReconcile = 12000;
        size_t n = 0;
        for (const auto& kv : index) {
            if (n >= kMaxReconcile) break;
            const std::string& path = kv.first;
            if (!path_allowed(path, storage_root)) continue;
            int64_t size = 0;
            int64_t mtime = 0;
            if (!stat_fingerprint(path, &size, &mtime) || size <= 0) continue;
            {
                std::lock_guard<std::mutex> lock(g_scan_mu);
                if (scanned_matches(path, size, mtime)) continue;
            }
            enqueue(path, storage_root);
            ++n;
        }
        char line[80];
        std::snprintf(line, sizeof(line), "media_scan_reconcile queued=%zu", n);
        emit(line);
    }).detach();
#else
    (void)data_dir;
    (void)storage_root;
#endif
}

void reconcile_storage(const std::string& data_dir, const std::string& storage_root) {
#ifdef MGS_MEDIA_SCAN_DEVICE
    if (data_dir.empty() || storage_root.empty()) return;
    set_data_dir(data_dir);
    std::thread([data_dir, storage_root] {
        (void)data_dir;
        std::string base = storage_root;
        while (base.size() > 1 && base.back() == '/') base.pop_back();
        if (base.empty()) return;
        {
            std::lock_guard<std::mutex> lock(g_scan_mu);
            load_scanned_locked();
        }
        size_t files = 0;
        size_t queued = 0;
        constexpr size_t kMaxFiles = 40000;
        auto consider = [&](const std::string& path, const struct stat& st2) {
            if (files >= kMaxFiles || !S_ISREG(st2.st_mode) || st2.st_size <= 0) return;
            if (!path_allowed(path, base)) return;
            ++files;
            bool need = false;
            {
                std::lock_guard<std::mutex> lock(g_scan_mu);
                need = !scanned_matches(path, static_cast<int64_t>(st2.st_size),
                                        static_cast<int64_t>(st2.st_mtime));
            }
            // An mtime far in the future is corrupt (older epoch parser
            // matched a digit run inside a hash); queue it for repair even
            // when the sidecar already recorded that bad fingerprint.
            if (static_cast<int64_t>(st2.st_mtime) > static_cast<int64_t>(std::time(nullptr)) + 86400) {
                need = true;
            }
            if (need) {
                enqueue(path, base);
                ++queued;
            }
        };
        // Loose media in the storage root (screenshots dropped there by some
        // apps) plus the trees Gallery actually indexes.
        DIR* root_dir = ::opendir(base.c_str());
        if (root_dir != nullptr) {
            while (dirent* de = ::readdir(root_dir)) {
                const char* name = de->d_name;
                if (name[0] == '.') continue;
                const std::string path = base + "/" + name;
                struct stat st2 {};
                if (::lstat(path.c_str(), &st2) == 0 && S_ISREG(st2.st_mode)) consider(path, st2);
            }
            ::closedir(root_dir);
        }
        static const char* const kRoots[] = {"DCIM", "Pictures", "Movies", "Download", "Documents"};
        std::vector<std::string> stack;
        for (const char* r : kRoots) {
            const std::string p = base + "/" + r;
            struct stat st2 {};
            if (::lstat(p.c_str(), &st2) == 0 && S_ISDIR(st2.st_mode)) stack.push_back(p);
        }
        while (!stack.empty() && files < kMaxFiles) {
            const std::string dir = stack.back();
            stack.pop_back();
            DIR* d = ::opendir(dir.c_str());
            if (d == nullptr) continue;
            std::vector<std::string> sub;
            while (files < kMaxFiles) {
                dirent* de = ::readdir(d);
                if (de == nullptr) break;
                const char* name = de->d_name;
                if (name[0] == '.') continue;
                const std::string path = dir + "/" + name;
                struct stat st2 {};
                if (::lstat(path.c_str(), &st2) != 0) continue;
                if (S_ISDIR(st2.st_mode)) {
                    sub.push_back(path);
                    continue;
                }
                if (S_ISREG(st2.st_mode)) consider(path, st2);
            }
            ::closedir(d);
            for (auto it = sub.rbegin(); it != sub.rend(); ++it) stack.push_back(*it);
        }
        char line[128];
        std::snprintf(line, sizeof(line), "media_scan_storage queued=%zu files=%zu", queued, files);
        emit(line);
    }).detach();
#else
    (void)data_dir;
    (void)storage_root;
#endif
}

}  // namespace mgs::media_scan