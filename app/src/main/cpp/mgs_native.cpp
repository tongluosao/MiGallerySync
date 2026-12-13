// MiGallerySync native entry (libxposed API 102 native_init.list).
// Runs inside the scoped process before/without ART, so it must not touch JNI.
#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/stat.h>
#include <arpa/inet.h>
#include <link.h>
#include <netdb.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <atomic>
#include <chrono>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <thread>

#include "dav.h"
#include "download_queue.h"
#include "elf_dynsym.h"
#include "event_watcher.h"
#include "elf_symbols.h"
#include "frb_hook.h"
#include "got_hook.h"
#include "guard.h"
#include "orig_open_hook.h"
#include "video_play_probe.h"
#include "journal.h"
#include "preview_cloud.h"
#include "preview_guard.h"
#include "probe_suite.h"
#include "queue.h"
#include "restore.h"
#include "scanner.h"
#include "slim_engine.h"
#include "status_server.h"
#include "text_rewrite.h"
#include "trash_watcher.h"

namespace {
// 目标进程自己的 cache 目录一定可写；/data/local/tmp 只是兜底（SELinux 常拒 app 写 shell_data_file）。
constexpr const char* kLogPaths[] = {
        "/data/data/com.miui.gallery/cache/mgs-native.log",
        "/data/local/tmp/mgs-native.log",
};

void log_line(const char* fmt, ...) {
    int fd = -1;
    for (const char* path : kLogPaths) {
        fd = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0666);
        if (fd >= 0) break;
    }
    if (fd < 0) return;
    char body[1024];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(body, sizeof(body), fmt, ap);
    va_end(ap);
    if (n > 0) {
        char line[1200];
        int total = snprintf(line, sizeof(line), "[pid=%d uid=%d] %s\n", getpid(), getuid(), body);
        ssize_t off = 0;
        while (off < total) {
            ssize_t w = write(fd, line + off, static_cast<size_t>(total - off));
            if (w <= 0) break;
            off += w;
        }
    }
    close(fd);
}

bool cmdline_is(const char* expected) {
    char buf[256]{};
    int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    return n > 0 && std::string_view(buf) == expected;
}

const char* basename_of(const char* path) {
    if (!path) return "";
    const char* slash = strrchr(path, '/');
    return slash ? slash + 1 : path;
}

void snapshot_maps() {
    FILE* fp = fopen("/proc/self/maps", "re");
    if (!fp) return;
    char line[512];
    int art = 0, ssl = 0, flutter = 0, app = 0, hyper = 0, total = 0;
    while (fgets(line, sizeof(line), fp)) {
        total++;
        if (strstr(line, "libart.so")) art++;
        if (strstr(line, "libssl.so")) ssl++;
        if (strstr(line, "libhyper_os_flutter.so")) flutter++;
        if (strstr(line, "/libapp.so")) app++;
        if (strstr(line, "libhyper_os_")) hyper++;
    }
    fclose(fp);
    void* ssl_write = dlsym(RTLD_DEFAULT, "SSL_write");
    void* ssl_read = dlsym(RTLD_DEFAULT, "SSL_read");
    log_line("maps total=%d art=%d ssl=%d flutter=%d appso=%d hyperos=%d SSL_write=%p SSL_read=%p",
             total, art, ssl, flutter, app, hyper, ssl_write, ssl_read);
    fp = fopen("/proc/self/maps", "re");
    if (fp) {
        char libs[900] = {};
        int n = 0;
        while (fgets(line, sizeof(line), fp)) {
            const char* slash = strrchr(line, '/');
            if (!slash) continue;
            const char* base = slash + 1;
            if (strstr(base, ".so") && (strstr(base, "ssl") || strstr(base, "crypto") ||
                                        strstr(base, "quic") || strstr(base, "cronet") ||
                                        strstr(base, "rust") || strstr(base, "tls") ||
                                        strstr(base, "http") || strstr(base, "flutter"))) {
                if (strstr(libs, base)) continue;
                n += snprintf(libs + n, sizeof(libs) - n, "%s ", base);
                if (n > 700) break;
            }
        }
        fclose(fp);
        log_line("tls_libs=%s", libs);
    }
}

struct NativeAPIEntries {
    uint32_t version;
    int (*hook_func)(void*, void*, void**);
    int (*unhook_func)(void*);
};
using NativeOnModuleLoaded = void (*)(const char*, void*);

#ifndef MGS_ENABLE_HOOK_PROBES
#define MGS_ENABLE_HOOK_PROBES 0
#endif

#if MGS_ENABLE_HOOK_PROBES
int (*g_hook_func)(void*, void*, void**) = nullptr;
int (*g_orig_ssl_write)(void*, const void*, int) = nullptr;

void log_http(const char* tag, const void* data, int len) {
    if (!data || len < 8) return;
    const char* p = static_cast<const char*>(data);
    int n = len < 320 ? len : 320;
    for (int i = 0; i < n; ++i) {
        unsigned char c = static_cast<unsigned char>(p[i]);
        if (c < 0x20 && c != '\r' && c != '\n' && c != '\t') return;
    }
    char line[400];
    int j = 0;
    for (int i = 0; i < n && j < static_cast<int>(sizeof(line)) - 2; ++i) {
        char c = p[i];
        if (c == '\r' || c == '\n') break;
        line[j++] = c;
    }
    line[j] = 0;
    if (j < 8) return;
    log_line("%s %s", tag, line);
}

std::atomic<int> g_ssl_writes{0};
std::atomic<int> g_ssl_reads{0};

int ssl_write_proxy(void* ssl, const void* buf, int num) {
    int n = g_ssl_writes.fetch_add(1);
    log_http("tls_write", buf, num);
    if (n < 200 && buf && num > 0) {
        const unsigned char* b = static_cast<const unsigned char*>(buf);
        int m = num < 24 ? num : 24;
        char hex[80];
        int off = 0;
        for (int i = 0; i < m; ++i) off += snprintf(hex + off, sizeof(hex) - off, "%02x", b[i]);
        log_line("sslw#%d len=%d head=%s", n, num, hex);
    }
    return g_orig_ssl_write ? g_orig_ssl_write(ssl, buf, num) : -1;
}

int (*g_orig_ssl_read)(void*, void*, int) = nullptr;
int ssl_read_proxy(void* ssl, void* buf, int num) {
    int rc = g_orig_ssl_read ? g_orig_ssl_read(ssl, buf, num) : -1;
    if (rc > 0 && g_ssl_reads.fetch_add(1) < 100) {
        const unsigned char* b = static_cast<const unsigned char*>(buf);
        int m = rc < 16 ? rc : 16;
        char hex[64];
        int off = 0;
        for (int i = 0; i < m; ++i) off += snprintf(hex + off, sizeof(hex) - off, "%02x", b[i]);
        log_line("sslr len=%d head=%s", rc, hex);
    }
    return rc;
}

// Attribute a call to the module that made it: the cloud stack lives in
// libapp_gallery.so (Rust), while Flutter UI traffic comes from the engine.
void log_caller(const char* tag, void* ret) {
    if (!ret) return;
    Dl_info info {};
    if (dladdr(ret, &info) == 0 || !info.dli_fname) {
        log_line("%s caller_unknown", tag);
        return;
    }
    const uintptr_t off = reinterpret_cast<uintptr_t>(ret) - reinterpret_cast<uintptr_t>(info.dli_fbase);
    log_line("%s caller=%s off=0x%lx", tag, basename_of(info.dli_fname), static_cast<unsigned long>(off));
}

int (*g_orig_getaddrinfo)(const char*, const char*, const struct addrinfo*, struct addrinfo**) = nullptr;
int getaddrinfo_proxy(const char* node, const char* service, const struct addrinfo* hints,
                      struct addrinfo** res) {
    static std::atomic<int> calls{0};
    if (calls.fetch_add(1) < 300) {
        log_line("dns node=%s service=%s", node ? node : "", service ? service : "");
        log_caller("dns_caller", __builtin_extract_return_addr(__builtin_return_address(0)));
    }
    if (!g_orig_getaddrinfo) {
        // The interposer is installed before the real symbol is resolved (or the
        // install ran in a process where libc's getaddrinfo was not reached), so
        // the call has not been attempted at all. -1 is not a valid EAI code and
        // callers turn it into a permanent "resolve failed"; EAI_FAIL is the
        // honest transient verdict, and dav's resolver retries it / falls back.
        static std::atomic<int> missing{0};
        if (missing.fetch_add(1) < 20) log_line("dns_orig_missing ret=EAI_FAIL");
        return EAI_FAIL;
    }
    return g_orig_getaddrinfo(node, service, hints, res);
}

bool g_tls_fd[1024] = {};
int (*g_orig_send)(int, const void*, size_t, int) = nullptr;
int send_proxy(int fd, const void* buf, size_t len, int flags) {
    if (fd >= 0 && fd < 1024 && g_tls_fd[fd] && buf && len > 5) {
        g_tls_fd[fd] = false;
        const unsigned char* b = static_cast<const unsigned char*>(buf);
        char hex[400];
        int m = len < 120 ? static_cast<int>(len) : 120;
        int off = 0;
        for (int i = 0; i < m && off < 380; ++i) off += snprintf(hex + off, sizeof(hex) - off, "%02x", b[i]);
        log_line("tlshello fd=%d len=%zu head=%s", fd, len, hex);
    }
    return g_orig_send ? g_orig_send(fd, buf, len, flags) : -1;
}

void log_first_bytes(const char* tag, int fd, const void* buf, size_t len) {
    if (fd < 0 || fd >= 1024 || !g_tls_fd[fd] || !buf || len < 6) return;
    const unsigned char* b = static_cast<const unsigned char*>(buf);
    if (b[0] != 0x16 || b[1] != 0x03) return;  // TLS handshake record only
    g_tls_fd[fd] = false;
    char hex[400];
    int m = len < 120 ? static_cast<int>(len) : 120;
    int off = 0;
    for (int i = 0; i < m && off < 380; ++i) off += snprintf(hex + off, sizeof(hex) - off, "%02x", b[i]);
    log_line("%s fd=%d len=%zu head=%s", tag, fd, len, hex);
}

ssize_t (*g_orig_write)(int, const void*, size_t) = nullptr;
ssize_t write_proxy(int fd, const void* buf, size_t len) {
    log_first_bytes("tlshello_write", fd, buf, len);
    return g_orig_write ? g_orig_write(fd, buf, len) : -1;
}

ssize_t (*g_orig_sendto)(int, const void*, size_t, int, const struct sockaddr*, socklen_t) = nullptr;
ssize_t sendto_proxy(int fd, const void* buf, size_t len, int flags, const struct sockaddr* addr, socklen_t alen) {
    log_first_bytes("tlshello_sendto", fd, buf, len);
    return g_orig_sendto ? g_orig_sendto(fd, buf, len, flags, addr, alen) : -1;
}

ssize_t (*g_orig_writev)(int, const struct iovec*, int) = nullptr;
ssize_t writev_proxy(int fd, const struct iovec* iov, int cnt) {
    if (iov && cnt > 0) log_first_bytes("tlshello_writev", fd, iov[0].iov_base, iov[0].iov_len);
    return g_orig_writev ? g_orig_writev(fd, iov, cnt) : -1;
}

int (*g_orig_connect)(int, const struct sockaddr*, socklen_t) = nullptr;
int connect_proxy(int fd, const struct sockaddr* addr, socklen_t len) {
    if (addr && addr->sa_family == AF_INET) {
        const auto* in = reinterpret_cast<const struct sockaddr_in*>(addr);
        int port = ntohs(in->sin_port);
        if (port == 443 || port == 80) {
            char ip[INET_ADDRSTRLEN];
            inet_ntop(AF_INET, &in->sin_addr, ip, sizeof(ip));
            static std::atomic<int> calls{0};
            if (calls.fetch_add(1) < 300) {
                log_line("connect %s:%d", ip, port);
                log_caller("connect_caller", __builtin_extract_return_addr(__builtin_return_address(0)));
            }
            if (port == 443 && fd >= 0 && fd < 1024) g_tls_fd[fd] = true;
        }
    }
    return g_orig_connect ? g_orig_connect(fd, addr, len) : -1;
}

void hook_one(const char* name, void* target, void* proxy, void** backup, const char* where) {
    if (!g_hook_func || !target || *backup) return;
    int rc = g_hook_func(target, proxy, backup);
    log_line("hook where=%s sym=%s target=%p rc=%d", where, name, target, rc);
}

void hook_ssl(const char* where, void* handle) {
    if (!g_hook_func) return;
    void* h = handle ? handle : RTLD_DEFAULT;
    hook_one("SSL_write", dlsym(h, "SSL_write"), reinterpret_cast<void*>(ssl_write_proxy),
             reinterpret_cast<void**>(&g_orig_ssl_write), where);
    hook_one("SSL_read", dlsym(h, "SSL_read"), reinterpret_cast<void*>(ssl_read_proxy),
             reinterpret_cast<void**>(&g_orig_ssl_read), where);
}

void hook_libc() {
    if (!g_hook_func) return;
    hook_one("getaddrinfo", dlsym(RTLD_DEFAULT, "getaddrinfo"),
             reinterpret_cast<void*>(getaddrinfo_proxy),
             reinterpret_cast<void**>(&g_orig_getaddrinfo), "native_init");
    hook_one("connect", dlsym(RTLD_DEFAULT, "connect"),
             reinterpret_cast<void*>(connect_proxy),
             reinterpret_cast<void**>(&g_orig_connect), "native_init");
    hook_one("send", dlsym(RTLD_DEFAULT, "send"),
             reinterpret_cast<void*>(send_proxy),
             reinterpret_cast<void**>(&g_orig_send), "native_init");
    hook_one("write", dlsym(RTLD_DEFAULT, "write"),
             reinterpret_cast<void*>(write_proxy),
             reinterpret_cast<void**>(&g_orig_write), "native_init");
    hook_one("sendto", dlsym(RTLD_DEFAULT, "sendto"),
             reinterpret_cast<void*>(sendto_proxy),
             reinterpret_cast<void**>(&g_orig_sendto), "native_init");
    hook_one("writev", dlsym(RTLD_DEFAULT, "writev"),
             reinterpret_cast<void*>(writev_proxy),
             reinterpret_cast<void**>(&g_orig_writev), "native_init");
}

#endif  // MGS_ENABLE_HOOK_PROBES

// ---- Flutter engine (Dart) BoringSSL hooks ----
// The engine is stripped, but ships .gnu_debugdata with a local symbol table.
#if MGS_ENABLE_HOOK_PROBES
int (*g_engine_orig_write)(void*, const void*, int) = nullptr;
int (*g_engine_orig_read)(void*, void*, int) = nullptr;
bool g_engine_hooked = false;

// Log only the first printable request/status line, even when the rest is binary.
void log_first_line(const char* tag, const void* data, int len) {
    if (!data || len < 8) return;
    const char* p = static_cast<const char*>(data);
    int n = len < 512 ? len : 512;
    char line[512];
    int j = 0;
    for (int i = 0; i < n; ++i) {
        char c = p[i];
        if (c == '\r' || c == '\n') break;
        unsigned char u = static_cast<unsigned char>(c);
        if (u < 0x20 || u > 0x7e) return;
        if (j < static_cast<int>(sizeof(line)) - 1) line[j++] = c;
    }
    line[j] = 0;
    if (j >= 8) log_line("%s %s", tag, line);
}

// Plaintext TLS capture: records are written as [dir:1][len:4 LE][payload].
// dir 'W' = bytes handed to SSL_write (HTTP/2 request frames), 'R' = bytes
// returned by SSL_read (response frames). Capped to keep disk usage bounded.
constexpr size_t kTlsDumpMax = 4u * 1024 * 1024;
std::mutex g_tls_dump_mutex;
int g_tls_dump_fd = -1;
size_t g_tls_dump_written = 0;

void dump_tls(char dir, const void* data, int len) {
    if (!data || len <= 0) return;
    std::lock_guard<std::mutex> lock(g_tls_dump_mutex);
    if (g_tls_dump_written >= kTlsDumpMax) return;
    if (g_tls_dump_fd < 0) {
        char path[160];
        snprintf(path, sizeof(path), "/data/data/com.miui.gallery/cache/mgs-tls-%d.bin", getpid());
        g_tls_dump_fd = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
        if (g_tls_dump_fd < 0) return;
        log_line("tls_dump file=%s", path);
    }
    unsigned char hdr[5];
    hdr[0] = static_cast<unsigned char>(dir);
    uint32_t n = static_cast<uint32_t>(len);
    memcpy(hdr + 1, &n, sizeof(n));
    if (write(g_tls_dump_fd, hdr, sizeof(hdr)) != static_cast<ssize_t>(sizeof(hdr))) return;
    ssize_t off = 0;
    while (off < len) {
        ssize_t w = write(g_tls_dump_fd, static_cast<const char*>(data) + off, static_cast<size_t>(len - off));
        if (w <= 0) break;
        off += w;
    }
    g_tls_dump_written += static_cast<size_t>(off) + sizeof(hdr);
}

int engine_ssl_write_proxy(void* ssl, const void* buf, int num) {
    dump_tls('W', buf, num);
    static std::atomic<int> calls{0};
    int n = calls.fetch_add(1);
    if (n < 200) {
        log_first_line("eng_write", buf, num);
        if (buf && num > 0) {
            const unsigned char* b = static_cast<const unsigned char*>(buf);
            int m = num < 32 ? num : 32;
            char hex[80];
            int off = 0;
            for (int i = 0; i < m; ++i) off += snprintf(hex + off, sizeof(hex) - off, "%02x", b[i]);
            log_line("engw#%d len=%d head=%s", n, num, hex);
        }
    }
    return g_engine_orig_write ? g_engine_orig_write(ssl, buf, num) : -1;
}

int engine_ssl_read_proxy(void* ssl, void* buf, int num) {
    int rc = g_engine_orig_read ? g_engine_orig_read(ssl, buf, num) : -1;
    if (rc > 0) dump_tls('R', buf, rc);
    static std::atomic<int> calls{0};
    int n = calls.fetch_add(1);
    if (rc > 0 && n < 200) {
        log_first_line("eng_read", buf, rc);
        const unsigned char* b = static_cast<const unsigned char*>(buf);
        int m = rc < 24 ? rc : 24;
        char hex[64];
        int off = 0;
        for (int i = 0; i < m; ++i) off += snprintf(hex + off, sizeof(hex) - off, "%02x", b[i]);
        log_line("engr#%d len=%d head=%s", n, rc, hex);
    }
    return rc;
}

#endif  // MGS_ENABLE_HOOK_PROBES

struct PhdrFind {
    const char* suffix;
    uint64_t bias = 0;
    char path[512] = {};
    bool found = false;
};

int phdr_cb(struct dl_phdr_info* info, size_t, void* data) {
    auto* find = static_cast<PhdrFind*>(data);
    if (info->dlpi_name && find->suffix && strstr(info->dlpi_name, find->suffix)) {
        find->bias = info->dlpi_addr;
        snprintf(find->path, sizeof(find->path), "%s", info->dlpi_name);
        find->found = true;
        return 1;
    }
    return 0;
}

#if MGS_ENABLE_HOOK_PROBES
void hook_engine_by_name(const char* suffix) {
    if (!g_hook_func || g_engine_hooked) return;
    PhdrFind find;
    find.suffix = suffix;
    dl_iterate_phdr(phdr_cb, &find);
    if (!find.found) {
        log_line("engine_resolve not_loaded %s", suffix);
        return;
    }
    log_line("engine_resolve path=%s bias=0x%lx", find.path, static_cast<unsigned long>(find.bias));
    char path[512];
    snprintf(path, sizeof(path), "%s", find.path);
    const uint64_t bias = find.bias;
    char err[128] = {};
    const char* names[2] = {"SSL_write", "SSL_read"};
    uintptr_t addrs[2] = {0, 0};
    uint64_t sizes[2] = {0, 0};
    // One read + one xz decode for both symbols (the library is ~19 MB).
    bool parsed = mgs::resolve_mini_debug_symbols(path, bias, names, 2, addrs, sizes, err, sizeof(err));
    if (!parsed && path[0] != '/') {
        // dlpi_name is sometimes only a basename; retry the system locations.
        snprintf(path, sizeof(path), "/system_ext/lib64/%s", find.path);
        parsed = mgs::resolve_mini_debug_symbols(path, bias, names, 2, addrs, sizes, err, sizeof(err));
        if (!parsed) {
            snprintf(path, sizeof(path), "/system/lib64/%s", find.path);
            parsed = mgs::resolve_mini_debug_symbols(path, bias, names, 2, addrs, sizes, err, sizeof(err));
        }
    }
    if (!parsed) log_line("engine_resolve failed path=%s err=%s", find.path, err);
    void* write_target = addrs[0] ? reinterpret_cast<void*>(addrs[0]) : nullptr;
    void* read_target = addrs[1] ? reinterpret_cast<void*>(addrs[1]) : nullptr;
    log_line("engine_sym SSL_write=0x%lx size=%llu SSL_read=0x%lx size=%llu",
             static_cast<unsigned long>(addrs[0]), static_cast<unsigned long long>(sizes[0]),
             static_cast<unsigned long>(addrs[1]), static_cast<unsigned long long>(sizes[1]));
    if (!write_target) return;
    // Sanity check: the resolved address must point at the real prologue, not
    // at a stale mapping (guards against a mismatched .gnu_debugdata copy).
    const unsigned char* probe = static_cast<const unsigned char*>(write_target);
    log_line("engine_probe SSL_write bytes=%02x %02x %02x %02x", probe[0], probe[1], probe[2], probe[3]);
    int rc1 = g_hook_func(write_target, reinterpret_cast<void*>(engine_ssl_write_proxy),
                          reinterpret_cast<void**>(&g_engine_orig_write));
    log_line("engine_hook SSL_write rc=%d orig=%p", rc1, g_engine_orig_write);
    if (read_target) {
        int rc2 = g_hook_func(read_target, reinterpret_cast<void*>(engine_ssl_read_proxy),
                              reinterpret_cast<void**>(&g_engine_orig_read));
        log_line("engine_hook SSL_read rc=%d orig=%p", rc2, g_engine_orig_read);
    }
    g_engine_hooked = true;
}
#endif  // MGS_ENABLE_HOOK_PROBES

// ---- read-only symbol survey (M0) ----
// Confirms that the cloud/UI entry points we plan to hook are exported under
// their known names. No hook is installed here; this only reads .dynsym.
mgs::GuardState g_guard;
bool g_guard_ready = false;
std::shared_ptr<mgs::StatusStore> g_status;
// P1b: the download queue service. It is created once in init and only when
// download_start_allowed() says so; P1a callbacks (and the App's manual entry)
// poke it through download_trigger_now().
std::shared_ptr<mgs::DownloadService> g_download;
std::mutex g_download_mu;
// Last P1a event count already handed to P1b, so a status republish with the
// same count never restarts a cycle.
std::atomic<int64_t> g_p1a_last_events{0};
// OS4 P2.8: one slim pass at a time. The stats survive the worker so /status can
// report the last result after it finishes; g_slim_cancel is shared with the
// scanner cancel so a stop request reaches every worker.
std::mutex g_slim_mu;
mgs::slim::SlimStats g_slim_stats;
bool g_slim_running = false;
std::atomic<bool> g_slim_cancel{false};
// P2.9: one Xiaomi-native preview guard (read-only gallery.db snapshot, no DB
// writes) shared by the upload queue, and one cloud preview mirror shared by
// every landing path (restore engine + download service). Both are created
// lazily after the guard config is loaded and live for the process lifetime.
std::shared_ptr<mgs::preview::SnapshotMiCloudDb> g_mi_db;
std::shared_ptr<mgs::preview::MiPreviewGuard> g_mi_guard;
std::shared_ptr<mgs::preview::DavPreviewMirror> g_preview_mirror;
// Defined below (after slim_preview_armed), declared here because the scanner is
// started before them in this translation unit.
void ensure_mi_preview_guard();
mgs::preview::PreviewMirror* preview_mirror_instance();

bool module_by_suffix(const char* suffix, PhdrFind* out) {
    out->suffix = suffix;
    dl_iterate_phdr(phdr_cb, out);
    return out->found;
}

void probe_exported_symbols(const char* path, uint64_t bias) {
    static const char* kNeedles[] = {
            "CloudSync_get_synced_media_count",
            "CloudSpaceInfo_get_total",
            "CloudSpaceInfo_get_used",
            "CloudSpaceInfo_is_space_low",
            "CloudSync_get_status_async",
    };
    for (const char* needle : kNeedles) {
        char names[8][256];
        mgs::ElfSymInfo info[8];
        char err[128] = {};
        size_t n = mgs::dynsym_match(path, needle, &names[0][0], sizeof(names[0]), info, 8, err, sizeof(err));
        log_line("frb_probe needle=%s matches=%zu err=%s", needle, n, err[0] ? err : "-");
        for (size_t i = 0; i < n; ++i) {
            log_line("frb_sym needle=%s name=%s vaddr=0x%lx rt=0x%lx size=%llu", needle, names[i],
                     static_cast<unsigned long>(info[i].value),
                     static_cast<unsigned long>(bias + info[i].value),
                     static_cast<unsigned long long>(info[i].size));
        }
    }
}

std::mutex g_probe_mutex;
bool g_frb_probed = false;

void probe_libapp_gallery() {
    if (!g_guard_ready) return;
    std::lock_guard<std::mutex> lock(g_probe_mutex);
    if (g_frb_probed) return;
    PhdrFind find;
    if (!module_by_suffix("libapp_gallery.so", &find)) return;  // retried by the 3s timer
    log_line("frb_probe libapp_gallery path=%s bias=0x%lx", find.path, static_cast<unsigned long>(find.bias));
    probe_exported_symbols(find.path, find.bias);
    g_frb_probed = true;
}

// ---- read-only scanner (M1) + upload queue (M3) ----
// Started only when config.json sets scan.enabled=true; off by default so the
// M0 zero-write baseline is unchanged. The scanner only stats files and appends
// to <data_dir>/journal.log. When mode==upload the queue reads media O_RDONLY
// and writes only <data_dir>/queue.jsonl|queue.snap plus the remote WebDAV tree.
std::atomic<bool> g_scan_cancel{false};

// Optional WebDAV quota probe for /status (M4): one PROPFIND, then a refresh
// every 300 s while the server answers. A probe that fails only records a short
// code; nothing blocks the engine and no URL, user or password is ever stored
// in the status store.
//
// Reachability is the transport/HTTP verdict (dav::quota_probe_reachable), not
// "the server advertises RFC 4331 quota": a real server that answers 207
// without quota-available-bytes/quota-used-bytes is reachable with an unknown
// quota. Failing probes are retried on a short backoff (5 s, then +5 s up to
// 30 s) because the first probe of a run can land before the phone's resolver
// or the Wi-Fi/mobile route is ready; /status must not sit on ResolveFailed for
// the full 300 s refresh. A successful probe always clears last_error.
void start_webdav_status_thread() {
    if (!g_status || g_guard.mode != mgs::Mode::Upload || g_guard.webdav_url.empty()) return;
    const std::string base = g_guard.webdav_url;
    const std::string root = g_guard.webdav_root;
    const std::string user = g_guard.webdav_user;
    const std::string pass = g_guard.webdav_pass;
    std::thread([base, root, user, pass] {
        std::string joined = base;
        while (!joined.empty() && joined.back() == '/') joined.pop_back();
        if (!root.empty()) joined += root;
        mgs::dav::Url url;
        std::string url_err;
        if (!mgs::dav::parse_url(joined, &url, &url_err)) {
            mgs::WebdavStatus ws;
            ws.reachable = false;
            ws.last_error = "bad_url";
            g_status->set_webdav(ws);
            return;
        }
        url.user = user;
        url.pass = pass;
        url.has_userinfo = !user.empty() || !pass.empty();
        int failures = 0;
        std::string last_state;
        for (;;) {
            mgs::dav::Options options;
            options.connect_timeout_ms = 10000;
            options.io_timeout_ms = 15000;
            options.max_body_bytes = 256 * 1024;
            // dns_resolve / http_timing lines: short codes only, no URL.
            options.log = [](const std::string& line) { log_line("dav %s", line.c_str()); };
            const mgs::dav::Result result = mgs::dav::propfind_quota(url, options);
            const bool quota_ok = result.error == mgs::dav::Error::Ok && result.quota.present;
            const bool reachable = mgs::dav::quota_probe_reachable(result);
            // Only the error code reaches /status: for a HTTP failure the enum
            // is generic, so the status code is used instead ("http_401"), and
            // a resolve failure keeps its gai code ("dns:again").
            std::string error_code;
            if (!reachable) {
                if (result.error == mgs::dav::Error::ResolveFailed && !result.detail.empty()) {
                    error_code = result.detail;
                } else if (result.error != mgs::dav::Error::HttpStatus) {
                    error_code = mgs::dav::error_name(result.error);
                }
            }
            g_status->set_webdav(mgs::make_webdav_status(
                    reachable, quota_ok, result.quota.used, result.quota.available, result.status,
                    error_code.c_str(), static_cast<int64_t>(time(nullptr))));
            // Retry backoff can probe every 5 s while offline; log the transition
            // only, so a day without network does not flood engine.log.
            const std::string state = std::string(reachable ? "up" : "down") + ":" +
                                      (error_code.empty() ? "-" : error_code) + ":" +
                                      (quota_ok ? "quota" : "noquota");
            if (state != last_state) {
                last_state = state;
                log_line("webdav_probe reachable=%d status=%d quota=%d err=%s",
                         reachable ? 1 : 0, result.status, quota_ok ? 1 : 0,
                         error_code.empty() ? "-" : error_code.c_str());
            }
            if (reachable) {
                failures = 0;
                std::this_thread::sleep_for(std::chrono::seconds(300));
            } else {
                const int64_t backoff_s = failures < 5 ? 5 + 5 * static_cast<int64_t>(failures) : 30;
                failures = failures < 5 ? failures + 1 : failures;
                std::this_thread::sleep_for(std::chrono::seconds(backoff_s));
            }
        }
    }).detach();
}

void start_scanner_if_enabled() {
    if (!g_guard_ready || !g_guard.scan_enabled) return;
    bool upload = mgs::queue_start_allowed(g_guard);
    if (upload && g_guard.webdav_url.empty()) {
        upload = false;
        log_line("queue_disabled reason=no_url");
        mgs::engine_log(mgs::kDefaultDataDir, "queue_disabled reason=no_url");
    }
    char journal_path[512];
    snprintf(journal_path, sizeof(journal_path), "%s/journal.log", mgs::kDefaultDataDir);
    mgs::ScanConfig config;
    config.roots = g_guard.scan_dirs;
    config.excludes = g_guard.scan_exclude;
    if (g_guard.scan_max_new_files > 0) config.max_new_files = g_guard.scan_max_new_files;

    mgs::QueueConfig queue_config;
    queue_config.data_dir = mgs::kDefaultDataDir;
    queue_config.base_url = g_guard.webdav_url;
    queue_config.remote_root = g_guard.webdav_root;
    queue_config.concurrency = g_guard.concurrency;
    queue_config.max_files_per_run = g_guard.max_files_per_run;
    queue_config.max_bytes_per_run = g_guard.max_bytes_per_run;
    queue_config.wifi_only = g_guard.wifi_only;
    queue_config.overwrite = g_guard.overwrite;
    const std::string webdav_user = g_guard.webdav_user;
    const std::string webdav_pass = g_guard.webdav_pass;
    // P2.9: read-only gallery.db guard against pushing a Xiaomi-native preview.
    ensure_mi_preview_guard();
    const std::shared_ptr<mgs::preview::MiPreviewGuard> mi_guard = g_mi_guard;

    std::thread([config, journal_path, upload, queue_config, webdav_user, webdav_pass,
                 mi_guard] {
        mgs::Journal journal;
        std::string err;
        if (!journal.open(journal_path, &err)) {
            log_line("scan_journal_failed path=%s err=%s", journal_path, err.c_str());
            mgs::engine_log(mgs::kDefaultDataDir, "scan_journal_failed path=%s err=%s", journal_path,
                            err.c_str());
            return;
        }
        mgs::ScanConfig scan_config = config;
        std::unique_ptr<mgs::DavOps> dav;
        std::shared_ptr<mgs::Queue> queue;
        if (upload) {
            dav.reset(mgs::make_dav_ops(queue_config.dav_options, webdav_user, webdav_pass));
            queue = std::make_shared<mgs::Queue>(queue_config, dav.get(), mgs::system_clock(),
                                                 mgs::system_sleeper(), mgs::system_wifi_check());
            queue->set_mi_preview_guard(mi_guard.get());
            std::string queue_err;
            if (!queue->open(&queue_err)) {
                log_line("queue_open_failed err=%s", queue_err.c_str());
                mgs::engine_log(mgs::kDefaultDataDir, "queue_open_failed err=%s", queue_err.c_str());
                queue.reset();
            } else {
                scan_config.on_queued = [q = queue.get()](const std::string& rel, int64_t size,
                                                         int64_t mtime) {
                    std::string enqueue_err;
                    if (!q->enqueue(rel, size, mtime, &enqueue_err)) {
                        // Never log the relative path (user media); a failure is
                        // already reflected in the scan/queue counters.
                        log_line("queue_enqueue_failed");
                    }
                };
                const mgs::Queue::Counters counters = queue->counters();
                log_line("queue_start pending=%d concurrency=%d max_files=%d max_bytes=%lld "
                         "wifi_only=%d overwrite=%d",
                         counters.pending, queue_config.concurrency, queue_config.max_files_per_run,
                         static_cast<long long>(queue_config.max_bytes_per_run),
                         queue_config.wifi_only ? 1 : 0, queue_config.overwrite ? 1 : 0);
                mgs::engine_log(mgs::kDefaultDataDir,
                                "queue_start pending=%d concurrency=%d max_files=%d max_bytes=%lld "
                                "wifi_only=%d overwrite=%d",
                                counters.pending, queue_config.concurrency,
                                queue_config.max_files_per_run,
                                static_cast<long long>(queue_config.max_bytes_per_run),
                                queue_config.wifi_only ? 1 : 0, queue_config.overwrite ? 1 : 0);
                if (g_status) {
                    std::weak_ptr<mgs::Queue> weak_queue = queue;
                    g_status->set_queue_providers(
                            [weak_queue](mgs::QueueStatus* out) -> bool {
                                const auto q = weak_queue.lock();
                                if (!q || !out) return false;
                                const mgs::Queue::Counters c = q->counters();
                                out->pending = c.pending;
                                out->uploading = c.uploading;
                                out->done = c.done;
                                out->failed = c.failed;
                                out->bytes_total = c.bytes_total;
                                out->bytes_sent = c.bytes_sent;
                                // OS4 v2: the top-level "upload" block shares
                                // this one provider call (live bytes + speed).
                                out->skipped = c.skipped;
                                out->bytes_done = c.bytes_done;
                                out->speed_bps = c.speed_bps;
                                out->updated_at = c.updated_at_ms / 1000;
                                return true;
                            },
                            [weak_queue]() {
                                std::vector<mgs::QueueItemStatus> items;
                                const auto q = weak_queue.lock();
                                if (!q) return items;
                                const int64_t now_ms = static_cast<int64_t>(time(nullptr)) * 1000;
                                for (const mgs::QueueItemView& view : q->items()) {
                                    mgs::QueueItemStatus item;
                                    item.path_hash = mgs::path_hash8(view.path);
                                    switch (view.state) {
                                        case mgs::ItemState::Pending:
                                            item.state = view.retry_at_ms > now_ms ? "retry"
                                                                                  : "pending";
                                            break;
                                        case mgs::ItemState::Uploading:
                                            item.state = "uploading";
                                            break;
                                        case mgs::ItemState::Ok:
                                        case mgs::ItemState::Skip:
                                            item.state = "done";
                                            break;
                                        case mgs::ItemState::Fail:
                                            item.state = "failed";
                                            break;
                                    }
                                    item.size = view.size;
                                    // Live: while uploading, report the bytes of
                                    // the running PUT, not just the finished size.
                                    if (view.state == mgs::ItemState::Ok) {
                                        item.sent = view.size;
                                    } else if (view.state == mgs::ItemState::Uploading) {
                                        item.sent = view.progress;
                                    } else {
                                        item.sent = 0;
                                    }
                                    // Display name only (basename); the App falls
                                    // back to path_hash[:8] when this is empty.
                                    item.name = view.name;
                                    item.attempts = view.attempts;
                                    item.next_at = view.retry_at_ms > 0 ? view.retry_at_ms / 1000 : 0;
                                    item.error = view.reason;
                                    item.updated_at = view.ts / 1000;
                                    items.push_back(std::move(item));
                                }
                                return items;
                            });
                }
            }
        }
        mgs::Scanner scanner(mgs::posix_fs_ops(), scan_config, &journal);
        const mgs::ScanConfig& eff = scanner.effective_config();
        if (g_status) g_status->set_scan_state("running");
        // Log configured and effective values separately: empty roots/excludes
        // mean "scanner defaults", which is easy to misread in a single count.
        log_line("scan_start journal=%s cfg_roots=%zu cfg_excludes=%zu roots=%zu excludes=%zu "
                 "stability_ms=%lld budget_ms=%lld max_files=%d",
                 journal_path, config.roots.size(), config.excludes.size(), eff.roots.size(),
                 eff.excludes.size(), static_cast<long long>(eff.stability_ms),
                 static_cast<long long>(eff.budget_ms), eff.max_new_files);
        mgs::engine_log(mgs::kDefaultDataDir,
                        "scan_start roots=%zu excludes=%zu max_files=%d stability_ms=%lld budget_ms=%lld",
                        eff.roots.size(), eff.excludes.size(), eff.max_new_files,
                        static_cast<long long>(eff.stability_ms), static_cast<long long>(eff.budget_ms));
        const mgs::ScanStats stats = scanner.run(&g_scan_cancel);
        if (g_status) {
            mgs::ScanStatus scan_status;
            scan_status.state = stats.cancelled ? "cancelled" : "done";
            scan_status.files = stats.files;
            scan_status.queued = stats.queued;
            scan_status.dup = stats.skipped_dup;
            scan_status.errors = stats.errors;
            scan_status.budget_hit = stats.budget_hit;
            scan_status.updated_at = static_cast<int64_t>(time(nullptr));
            g_status->set_scan(scan_status);
        }
        log_line("scan_done dirs=%d files=%d cand=%d queued=%d ext=%d zero=%d unstable=%d dup=%d excl=%d "
                 "err=%d budget=%d cancel=%d records=%zu",
                 stats.dirs, stats.files, stats.candidates, stats.queued, stats.skipped_ext,
                 stats.skipped_zero, stats.skipped_unstable, stats.skipped_dup, stats.skipped_excluded,
                 stats.errors, stats.budget_hit ? 1 : 0, stats.cancelled ? 1 : 0, journal.record_count());
        mgs::engine_log(mgs::kDefaultDataDir,
                        "scan_done dirs=%d files=%d cand=%d queued=%d ext=%d zero=%d unstable=%d dup=%d "
                        "excl=%d err=%d budget=%d cancel=%d",
                        stats.dirs, stats.files, stats.candidates, stats.queued, stats.skipped_ext,
                        stats.skipped_zero, stats.skipped_unstable, stats.skipped_dup,
                        stats.skipped_excluded, stats.errors, stats.budget_hit ? 1 : 0,
                        stats.cancelled ? 1 : 0);
        if (queue) {
            const mgs::Queue::RunStats qs = queue->run(&g_scan_cancel);
            const mgs::Queue::Counters counters = queue->counters();
            log_line("queue_done attempted=%d uploaded=%d skipped=%d failed=%d budget=%d cancel=%d "
                     "safe_lock=%d wifi_blocked=%d pending=%d done=%d failed_total=%d "
                     "bytes_total=%lld bytes_sent=%lld",
                     qs.attempted, qs.uploaded, qs.skipped, qs.failed, qs.budget_hit ? 1 : 0,
                     qs.cancelled ? 1 : 0, qs.safe_lock ? 1 : 0, qs.wifi_blocked ? 1 : 0,
                     counters.pending, counters.done, counters.failed,
                     static_cast<long long>(counters.bytes_total),
                     static_cast<long long>(counters.bytes_sent));
            mgs::engine_log(mgs::kDefaultDataDir,
                            "queue_done attempted=%d uploaded=%d skipped=%d failed=%d budget=%d "
                            "cancel=%d safe_lock=%d wifi_blocked=%d pending=%d done=%d "
                            "failed_total=%d bytes_total=%lld bytes_sent=%lld",
                            qs.attempted, qs.uploaded, qs.skipped, qs.failed,
                            qs.budget_hit ? 1 : 0, qs.cancelled ? 1 : 0, qs.safe_lock ? 1 : 0,
                            qs.wifi_blocked ? 1 : 0, counters.pending, counters.done, counters.failed,
                            static_cast<long long>(counters.bytes_total),
                            static_cast<long long>(counters.bytes_sent));
            if (g_status) g_status->clear_queue();
            queue->close();
        }
        journal.close();
        // Journal grew during the scan; refresh so /status stays truthful.
        if (g_status) {
            const mgs::JournalStats js = mgs::read_journal_stats(mgs::kDefaultDataDir);
            g_status->set_journal(js.records, js.bytes);
        }
    }).detach();
}


// P1a / P1c: event-driven observation (default dry-run).
//   P1a watches gallery.db-wal, diffs `cloud WHERE localFlag=0`, and installs
//   the two observe-only set_download_status_callback hooks when patch.dry_run
//   and the P0.0 byte check both pass. Nothing downloads: events are log lines
//   and /status counters, and P1b consumes them later.
//   P1c watches gallery_sub.db-wal, reads DeleteRecord and records delete
//   decisions in trash_plan.jsonl (0600); there is no mover in this phase.
// Wakes the P1b queue without owning it: the service may already be gone when a
// late P1a callback lands, and copying the shared_ptr under the lock keeps that
// safe. False means no service was listening, so the caller must not treat the
// event as consumed: start order decides whether P1b exists yet
// (start_download_if_enabled runs right after start_p1ac_if_enabled), and a
// swallowed first event would keep the queue idle for the whole process.
bool download_trigger_now() {
    std::shared_ptr<mgs::DownloadService> service;
    {
        std::lock_guard<std::mutex> lock(g_download_mu);
        service = g_download;
    }
    if (!service) return false;
    service->trigger_now();
    return true;
}

void download_status_publish(const std::string& json) {
    if (g_status) g_status->set_download(json);
}

// P2: the same publish point also hands /status the structured rows, so the
// App can list per-file download state instead of re-parsing our JSON.
void download_view_publish(const mgs::DownloadStatus& status) {
    if (!g_status) return;
    std::vector<mgs::TransferItemStatus> rows;
    const size_t limit = status.items.size() < mgs::kMaxItemsLimit
                                 ? status.items.size()
                                 : mgs::kMaxItemsLimit;
    rows.reserve(limit);
    for (size_t i = 0; i < limit; ++i) {
        const mgs::DlItemView& item = status.items[i];
        mgs::TransferItemStatus row;
        row.dir = "download";
        row.path_hash = item.path_hash;
        // v2: basename only; status_server re-sanitizes before serializing.
        row.name = item.name;
        row.state = mgs::dl_state_name(item.state);
        row.size = item.size;
        row.bytes = item.bytes;
        row.attempts = item.attempts;
        row.reason = item.reason;
        row.updated_at = item.updated_at;
        rows.push_back(std::move(row));
    }
    g_status->set_download_items(std::move(rows));
}

// ---- OS4 P2.8: native slim (module-driven space optimisation) ----
// Only *uploaded* originals are replaced, and only after the remote copy checks
// out. The ledger appended here is what stops the upload queue from pushing the
// preview back over the cloud original. Mi Gallery's own Rust slim is never
// called or rewritten, and gallery.db / localFlag are never touched.

// Remote checks over the same dav/TLS options as the upload queue.
class DavSlimRemote final : public mgs::slim::SlimRemote {
  public:
    DavSlimRemote(mgs::dav::Options options, std::string base, std::string root, std::string user,
                  std::string pass)
        : options_(std::move(options)), base_(std::move(base)), root_(std::move(root)),
          user_(std::move(user)), pass_(std::move(pass)) {}

    bool head(const std::string& rel_path, mgs::slim::SlimRemoteInfo* info,
              std::string* reason) override {
        mgs::dav::Url url;
        if (!build_url(rel_path, &url, reason)) return false;
        // PROPFIND Depth:0, never HEAD alone: dav::head_request does not fill
        // Result::content_length (dav.h says it is filled by propfind_resource), so
        // a HEAD-only probe reported size -1 and skipped every real candidate as
        // remote_size on device (t4). This is also the check the upload queue uses
        // to verify a PUT (queue.cpp propfind_size), so both sides agree on what
        // "the remote copy matches" means.
        const mgs::dav::Result probe = mgs::dav::propfind_resource(url, options_);
        // dav::request() turns every non-2xx into Error::HttpStatus, so a 404 must
        // be classified by status: a missing cloud original is the ordinary
        // "not uploaded yet" skip, not a probe failure.
        if (probe.error != mgs::dav::Error::Ok && probe.error != mgs::dav::Error::HttpStatus) {
            if (reason) *reason = mgs::dav::error_name(probe.error);
            return false;
        }
        const mgs::slim::RemoteStatus status = mgs::slim::classify_remote_status(probe.status);
        if (status == mgs::slim::RemoteStatus::Missing) {
            info->exists = false;
            return true;
        }
        if (status == mgs::slim::RemoteStatus::Error) {
            if (reason) *reason = "http_" + std::to_string(probe.status);
            return false;
        }
        int64_t size = probe.content_length;
        if (size < 0) {
            // A multistatus answer without DAV:getcontentlength: fall back to the
            // plain HEAD Content-Length header. slim_remote_size still returns -1
            // when neither is usable, and the engine then fails closed with
            // remote_size_unknown instead of guessing.
            const mgs::dav::Result head = mgs::dav::head_request(url, options_);
            std::string header;
            if ((head.error == mgs::dav::Error::Ok || head.error == mgs::dav::Error::HttpStatus) &&
                head.status >= 200 && head.status < 300) {
                header = head.head.header("Content-Length");
            }
            size = mgs::slim::slim_remote_size(probe.content_length, header);
        }
        info->exists = true;
        info->size = size;
        // Plain WebDAV exposes no content digest (ETag is opaque), so identity is
        // verified by size and the local SHA-256 is recorded in the ledger.
        info->sha256.clear();
        return true;
    }

    // P2.9: <root>/.mgs-previews/<rel>. Built from the same base/root/user as the
    // originals so one WebDAV account covers both trees.
    mgs::preview::DavMirrorOptions mirror_options() const {
        mgs::preview::DavMirrorOptions mirror;
        mirror.dav_options = options_;
        mirror.base_url = base_;
        mirror.remote_root = root_;
        mirror.user = user_;
        mirror.pass = pass_;
        mirror.part_tag = std::to_string(static_cast<long>(getpid()));
        return mirror;
    }

    bool put_preview(const std::string& rel_path, const std::string& local_path, int64_t size,
                     std::string* reason) override {
        return mgs::preview::put_preview(mirror_options(), rel_path, local_path, size, reason);
    }

    bool get_preview(const std::string& rel_path, const std::string& dst_path, bool* missing,
                     int64_t* written, std::string* sha256, std::string* reason) override {
        return mgs::preview::get_preview(mirror_options(), rel_path, dst_path, missing, written,
                                         sha256, reason);
    }

    bool get(const std::string& rel_path, const std::string& dst_path, int64_t* written,
             std::string* sha256, std::string* reason) override {
        mgs::dav::Url url;
        if (!build_url(rel_path, &url, reason)) return false;
        const int fd = open(dst_path.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
        if (fd < 0) {
            if (reason) *reason = "io";
            return false;
        }
        const mgs::dav::Result result =
                mgs::dav::get_to_fd(url, fd, options_, 512LL * 1024 * 1024);
        close(fd);
        if (result.error != mgs::dav::Error::Ok || result.status < 200 || result.status >= 300) {
            unlink(dst_path.c_str());
            if (reason) {
                *reason = result.error != mgs::dav::Error::Ok
                                  ? mgs::dav::error_name(result.error)
                                  : "http_" + std::to_string(result.status);
            }
            return false;
        }
        std::string hex;
        std::string why;
        if (!mgs::meta_sha256_file(dst_path, &hex, &why)) {
            unlink(dst_path.c_str());
            if (reason) *reason = "hash_io";
            return false;
        }
        if (written) *written = result.bytes_read;
        if (sha256) *sha256 = hex;
        return true;
    }

  private:
    bool build_url(const std::string& rel_path, mgs::dav::Url* url, std::string* reason) const {
        std::string joined = base_;
        while (!joined.empty() && joined.back() == '/') joined.pop_back();
        std::string root = root_;
        if (root.empty() || root[0] != '/') root = "/" + root;
        while (root.size() > 1 && root.back() == '/') root.pop_back();
        joined += root;
        joined += "/";
        joined += mgs::dav::encode_path(rel_path);
        std::string err;
        if (!mgs::dav::parse_url(joined, url, &err)) {
            if (reason) *reason = err.empty() ? "bad_url" : err;
            return false;
        }
        if (!user_.empty()) {
            url->has_userinfo = true;
            url->user = user_;
            url->pass = pass_;
        }
        return true;
    }

    mgs::dav::Options options_;
    std::string base_;
    std::string root_;
    std::string user_;
    std::string pass_;
};

bool slim_stat_regular(const std::string& path, int64_t* size, int64_t* mtime) {
    struct stat st {};
    if (stat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) return false;
    if (size) *size = static_cast<int64_t>(st.st_size);
    if (mtime) *mtime = static_cast<int64_t>(st.st_mtime);
    return true;
}

bool slim_is_dir(const std::string& path) {
    struct stat st {};
    if (stat(path.c_str(), &st) != 0) return false;
    return S_ISDIR(st.st_mode) != 0;
}

// The gallery process has no JPEG/HEIC codec of its own (this library must not
// touch JNI), so the pixels come from the module App encoder: it stages a
// metadata-complete preview at "<original>.mgs-preview-src" and this maker
// adopts it. The engine then transplants EXIF/ICC itself and verifies the facts,
// so a staged file that lost its metadata is rejected instead of landed.
class StagedPreviewMaker final : public mgs::slim::SlimPreviewMaker {
  public:
    bool make(const std::string& src_path, const std::string& dst_path, int, int,
              std::string* reason) override {
        std::string staged = src_path + ".mgs-preview-src";
        if (!slim_stat_regular(staged, nullptr, nullptr)) {
            // Reverse slim: src is "<original>.mgs-restore" and the App staged
            // the preview next to the original path instead.
            static const char kRestore[] = ".mgs-restore";
            constexpr size_t kRestoreLen = sizeof(kRestore) - 1;
            if (src_path.size() > kRestoreLen &&
                src_path.compare(src_path.size() - kRestoreLen, kRestoreLen, kRestore) == 0) {
                staged = src_path.substr(0, src_path.size() - kRestoreLen) + ".mgs-preview-src";
            }
        }
        int64_t staged_size = 0;
        int64_t staged_mtime = 0;
        if (!slim_stat_regular(staged, &staged_size, &staged_mtime) || staged_size < 1024) {
            if (reason) *reason = "no_staged_preview";
            return false;
        }
        int64_t src_mtime = 0;
        slim_stat_regular(src_path, nullptr, &src_mtime);
        if (src_mtime > 0 && staged_mtime + 5 < src_mtime) {
            unlink(staged.c_str());
            if (reason) *reason = "staged_stale";
            return false;
        }
        if (rename(staged.c_str(), dst_path.c_str()) != 0) {
            if (reason) *reason = "staged_rename";
            return false;
        }
        return true;
    }
};

void slim_publish(const mgs::slim::SlimStats& stats) {
    if (!g_status) return;
    g_status->set_slim(mgs::slim::slim_status_json(stats));
}

mgs::slim::SlimConfig slim_config_from_guard() {
    mgs::slim::SlimConfig config;
    config.data_dir = mgs::kDefaultDataDir;
    config.storage_root = "/storage/emulated/0";
    config.base_url = g_guard.webdav_url;
    config.remote_root = g_guard.webdav_root;
    config.enabled = g_guard.slim_enabled;
    config.dry_run = g_guard.slim_dry_run;
    config.min_age_days = g_guard.slim_min_age_days;
    config.min_bytes = g_guard.slim_min_bytes;
    config.albums = g_guard.slim_albums;
    config.max_files = g_guard.slim_max_files;
    config.max_bytes =
            g_guard.slim_max_bytes > 0 ? g_guard.slim_max_bytes : mgs::slim::kSlimDefaultMaxBytes;
    config.preview_max_edge = g_guard.slim_preview_max_edge;
    config.preview_quality = g_guard.slim_preview_quality;
    config.upload_preview = g_guard.slim_upload_preview;
    return config;
}

// Gate: SAFE_LOCK/CRASH always veto; a real (non dry-run) pass additionally
// needs a write mode, because it replaces media in place.
bool slim_start_allowed(std::string* reason) {
    const auto fail = [reason](const char* code) {
        if (reason) *reason = code;
        return false;
    };
    if (!g_guard_ready) return fail("not_ready");
    if (!g_guard.config_valid) return fail("config_invalid");
    if (!g_guard.slim_enabled) return fail("slim_disabled");
    if (g_guard.safe_lock || g_guard.crash_flag) return fail("sentinels");
    if (g_guard.mode == mgs::Mode::ReadOnly && !g_guard.slim_dry_run) return fail("read_only");
    if (g_guard.webdav_url.empty()) return fail("no_url");
    return true;
}

// Starts one detached pass. "slim_now" optimises, "restore_original" pulls one
// full original back (the path came from /control and is re-validated by the
// engine against storage_root).
bool slim_run_job(const std::string& action, const std::string& path, std::string* reason) {
    std::string why;
    if (!slim_start_allowed(&why)) {
        log_line("slim_skip reason=%s", why.c_str());
        mgs::engine_log(mgs::kDefaultDataDir, "slim_skip reason=%s", why.c_str());
        if (reason) *reason = why;
        return false;
    }
    {
        std::lock_guard<std::mutex> lock(g_slim_mu);
        if (g_slim_running) {
            if (reason) *reason = "slim_busy";
            return false;
        }
        g_slim_running = true;
        mgs::slim::SlimStats running;
        running.enabled = true;
        running.dry_run = g_guard.slim_dry_run;
        running.state = "running";
        running.updated_at = static_cast<int64_t>(time(nullptr));
        g_slim_stats = running;
        slim_publish(running);
    }
    g_slim_cancel.store(false);
    const mgs::slim::SlimConfig config = slim_config_from_guard();
    const std::string user = g_guard.webdav_user;
    const std::string pass = g_guard.webdav_pass;
    std::thread([config, action, path, user, pass] {
        mgs::dav::Options options;
        options.connect_timeout_ms = 10000;
        options.io_timeout_ms = 30000;
        options.max_body_bytes = 512LL * 1024 * 1024;
        options.cancel = &g_slim_cancel;
        DavSlimRemote remote(options, config.base_url, config.remote_root, user, pass);
        StagedPreviewMaker maker;
        const int64_t now = static_cast<int64_t>(time(nullptr));
        mgs::slim::SlimStats stats;
        if (action == "restore_original") {
            // A path that is a directory restores the whole album (every SLIMMED
            // entry under it); a single path restores that one photo.
            std::string err;
            if (slim_is_dir(path)) {
                const int n = mgs::slim::slim_restore_album(config, &remote, path, &g_slim_cancel,
                                                            now, &stats);
                (void)n;
                if (stats.state == "disabled") stats.state = "failed";
                if (stats.err.empty() && stats.failed > 0) stats.err = "partial";
            } else {
                const bool ok = mgs::slim::slim_restore_original(config, &remote, path, now, &err);
                stats.enabled = config.enabled;
                stats.dry_run = config.dry_run;
                stats.updated_at = now;
                stats.state = ok ? "done" : "failed";
                if (ok) {
                    stats.restored = 1;
                } else {
                    stats.failed = 1;
                    stats.err = err;
                }
                mgs::slim::SlimItemView view;
                view.path_hash = mgs::slim::slim_path_hash(path);
                view.state = ok ? "restored" : "failed";
                view.reason = ok ? "restore_original" : err;
                view.updated_at = now;
                stats.items.push_back(std::move(view));
            }
        } else {
            stats = mgs::slim::slim_run(config, &remote, &maker, &g_slim_cancel, now);
        }
        {
            std::lock_guard<std::mutex> lock(g_slim_mu);
            g_slim_stats = stats;
            g_slim_running = false;
        }
        slim_publish(stats);
        log_line("slim_finish action=%s state=%s scanned=%d candidates=%d slimmed=%d skipped=%d "
                 "failed=%d restored=%d reclaimed=%lld dry_run=%d preview_up=%d preview_fail=%d "
                 "preview_mirrored=%d",
                 action.c_str(), stats.state.c_str(), stats.scanned, stats.candidates,
                 stats.slimmed, stats.skipped, stats.failed, stats.restored,
                 static_cast<long long>(stats.reclaimed), stats.dry_run ? 1 : 0,
                 stats.preview_uploaded, stats.preview_failed, stats.preview_mirrored);
        mgs::engine_log(mgs::kDefaultDataDir,
                        "slim_finish action=%s state=%s scanned=%d candidates=%d slimmed=%d "
                        "skipped=%d failed=%d restored=%d reclaimed=%lld dry_run=%d preview_up=%d "
                        "preview_fail=%d preview_mirrored=%d",
                        action.c_str(), stats.state.c_str(), stats.scanned, stats.candidates,
                        stats.slimmed, stats.skipped, stats.failed, stats.restored,
                        static_cast<long long>(stats.reclaimed), stats.dry_run ? 1 : 0,
                        stats.preview_uploaded, stats.preview_failed, stats.preview_mirrored);
        if (stats.preview_failed > 0 && !stats.preview_warn.empty()) {
            // A preview that could not be mirrored only costs a later restore some
            // traffic: warn once per pass, never fail the slim.
            log_line("slim_preview_upload_warn reason=%s", stats.preview_warn.c_str());
            mgs::engine_log(mgs::kDefaultDataDir, "slim_preview_upload_warn reason=%s",
                            stats.preview_warn.c_str());
        }
    }).detach();
    return true;
}

// Publishes the "idle/disabled" frame at startup so the App can always tell
// "never ran" from "not installed".
void publish_slim_idle() {
    if (!g_status || !g_guard_ready) return;
    mgs::slim::SlimStats stats;
    stats.enabled = g_guard.slim_enabled;
    stats.dry_run = g_guard.slim_dry_run;
    stats.state = g_guard.slim_enabled ? "idle" : "disabled";
    stats.updated_at = static_cast<int64_t>(time(nullptr));
    if (!g_guard.config_valid) stats.err = "config_invalid";
    g_status->set_slim(mgs::slim::slim_status_json(stats));
}

// P2.8 reverse slim at landing time (restore.preview_only): the restore/download
// engine has just verified and landed a full original; this replaces that file in
// place with the HD preview, keeping EXIF/ICC and the original directory. The
// module App encoder stages "<original>.mgs-preview-src" — this library has no
// codec and must not touch JNI — and a missing/stale staged file is a skip, never
// a silent "slimmed". Wraps the meta hook so snapshot capture keeps working.
class SlimPreviewHook final : public mgs::RestoreMetaHook {
  public:
    SlimPreviewHook(mgs::RestoreMetaHook* inner, bool armed) : inner_(inner), armed_(armed) {}

    void on_landed(const std::string& abs_path, const std::string& rel_path,
                   const std::string& sha256_hex) override {
        if (inner_ != nullptr) inner_->on_landed(abs_path, rel_path, sha256_hex);
        if (!armed_) return;
        const mgs::slim::SlimConfig config = slim_config_from_guard();
        StagedPreviewMaker maker;
        mgs::slim::LedgerEntry entry;
        std::string why;
        const int64_t now = static_cast<int64_t>(time(nullptr));
        if (mgs::slim::slim_preview_restore(config, &maker, abs_path, rel_path, now, &entry,
                                            &why)) {
            log_line("slim_preview path_hash=%s preview_size=%lld",
                     mgs::slim::slim_path_hash(abs_path).c_str(),
                     static_cast<long long>(entry.preview_size));
            mgs::engine_log(mgs::kDefaultDataDir, "slim_preview path_hash=%s preview_size=%lld",
                            mgs::slim::slim_path_hash(abs_path).c_str(),
                            static_cast<long long>(entry.preview_size));
        } else {
            log_line("slim_preview_skip reason=%s", why.c_str());
            mgs::engine_log(mgs::kDefaultDataDir, "slim_preview_skip reason=%s", why.c_str());
        }
    }

  private:
    mgs::RestoreMetaHook* inner_ = nullptr;
    bool armed_ = false;
};

// Armed only when the user asked for preview-only restores AND the slim engine is
// enabled for real (not dry-run) AND no sentinel/write gate forbids it.
bool slim_preview_armed() {
    if (!g_guard_ready || !g_guard.config_valid) return false;
    if (!g_guard.restore_preview_only || !g_guard.slim_enabled || g_guard.slim_dry_run) {
        return false;
    }
    if (g_guard.safe_lock || g_guard.crash_flag) return false;
    if (g_guard.mode == mgs::Mode::ReadOnly) return false;
    return true;
}

// P2.9: arm the Xiaomi-native preview guard once. The lookup reads a private
// copy of gallery.db (ro_snapshot) and never writes, so it is safe in every
// mode; whether anything is uploaded is decided by the queue's own gates.
void ensure_mi_preview_guard() {
    static std::once_flag once;
    std::call_once(once, [] {
        g_mi_db = std::make_shared<mgs::preview::SnapshotMiCloudDb>(mgs::kDefaultDataDir);
        g_mi_guard = std::make_shared<mgs::preview::MiPreviewGuard>(true, g_mi_db.get(),
                                                                   "/storage/emulated/0");
        log_line("mi_preview_guard armed=1");
        mgs::engine_log(mgs::kDefaultDataDir, "mi_preview_guard armed=1");
    });
}

// P2.9: the cloud preview mirror, armed only when a preview-only restore is
// possible at all (restore.preview_only + slim enabled for real, no sentinel).
mgs::preview::PreviewMirror* preview_mirror_instance() {
    static std::once_flag once;
    std::call_once(once, [] {
        if (!slim_preview_armed()) {
            log_line("preview_mirror off reason=not_armed");
            mgs::engine_log(mgs::kDefaultDataDir, "preview_mirror off reason=not_armed");
            return;
        }
        mgs::preview::DavMirrorOptions options;
        options.dav_options.connect_timeout_ms = 10000;
        options.dav_options.io_timeout_ms = 30000;
        options.dav_options.max_body_bytes = 512LL * 1024 * 1024;
        options.base_url = g_guard.webdav_url;
        options.remote_root = g_guard.webdav_root;
        options.user = g_guard.webdav_user;
        options.pass = g_guard.webdav_pass;
        options.part_tag = std::to_string(static_cast<long>(getpid()));
        g_preview_mirror =
                std::make_shared<mgs::preview::DavPreviewMirror>(options, mgs::kDefaultDataDir);
        log_line("preview_mirror armed=1");
        mgs::engine_log(mgs::kDefaultDataDir, "preview_mirror armed=1");
    });
    return g_preview_mirror.get();
}

// P2 control plane: POST /control verbs land here. The lock only protects the
// shared_ptr copy: the service's own lock is taken after it is released, so a
// long download cycle can never block /status.
bool control_dispatch(const mgs::ControlRequest& request, std::string* reason) {
    // P2.8 slim verbs do not need the download service.
    if (request.action == "slim_now" || request.action == "restore_original") {
        return slim_run_job(request.action, request.path, reason);
    }
    std::shared_ptr<mgs::DownloadService> service;
    {
        std::lock_guard<std::mutex> lock(g_download_mu);
        service = g_download;
    }
    if (!service) {
        if (reason) *reason = "download_disabled";
        return false;
    }
    if (request.action == "pause") {
        service->pause();
        return true;
    }
    if (request.action == "resume") {
        service->resume();
        return true;
    }
    if (request.action == "download_now") {
        service->trigger_now();
        return true;
    }
    if (request.action == "retry") {
        if (request.path_hash.empty()) {
            // Omitted hash = retry everything retryable. The queue owns the
            // retry rules (attempt caps, terminal states), we only forward.
            service->retry_all();
            return true;
        }
        std::string err;
        if (!service->retry_hash(request.path_hash, &err)) {
            if (reason) *reason = err.empty() ? "unknown_item" : err;
            return false;
        }
        return true;
    }
    if (reason) *reason = "unknown_action";
    return false;
}

void p1a_status_publish(void* /*ctx*/, const mgs::P1aStatus& status) {
    if (!g_status) return;
    g_status->set_p1a(mgs::p1a_status_json(status));
    // P1b consumes P1a events (never polls on a timer). P1a already debounces
    // and throttles, so one trigger per new event count is enough; repeating it
    // for the same count would busy-loop an empty queue. The count is only
    // recorded when the wake was actually delivered, so an event published
    // before the queue exists (download.enabled switched on, start-order race)
    // still triggers the first real cycle instead of being dropped.
    const int64_t events = status.events;
    if (mgs::p1b_event_pending(events, g_p1a_last_events.load()) && download_trigger_now()) {
        g_p1a_last_events.store(events);
    }
}

void p1c_status_publish(void* /*ctx*/, const mgs::TrashStatus& status) {
    if (!g_status) return;
    g_status->set_p1c(mgs::trash_status_json(status));
}

void start_p1ac_if_enabled() {
    if (!g_guard_ready) return;
    // Read-only watchers, but they still write trash_plan.jsonl: keep them out
    // of a safe-locked / post-crash session.
    if (g_guard.safe_lock || g_guard.crash_flag) {
        // Both watchers are skipped here, so both say so: a parse of
        // engine.log must not suggest P1c was even considered.
        mgs::engine_log(mgs::kDefaultDataDir, "p1a_skip reason=sentinel");
        mgs::engine_log(mgs::kDefaultDataDir, "p1c_skip reason=sentinel");
        return;
    }
    mgs::P1aStatusSink p1a_sink;
    p1a_sink.publish = p1a_status_publish;
    if (mgs::p1a_start_for_process(mgs::kDefaultDataDir, g_guard, p1a_sink, &g_scan_cancel)) {
        log_line("p1a_start dry_run=%d", g_guard.patch_dry_run ? 1 : 0);
    }
    mgs::TrashStatusSink p1c_sink;
    p1c_sink.publish = p1c_status_publish;
    if (mgs::p1c_start_for_process(mgs::kDefaultDataDir, g_guard, p1c_sink, &g_scan_cancel)) {
        log_line("p1c_start dry_run=1");
    }
}

// M6 v2: reverse restore. Off by default: without a restore mode this returns
// before touching the network, the filesystem or the log. Only a mode of
// restore_test/restore_dcim (plus restore.enabled and, for album landing,
// restore.allow_album) can start the single serial worker.
void start_restore_if_enabled() {
    if (!g_guard_ready) return;
    const bool restore_mode =
            g_guard.mode == mgs::Mode::RestoreTest || g_guard.mode == mgs::Mode::RestoreDcim;
    if (!restore_mode) return;
    if (!mgs::restore_start_allowed(g_guard)) {
        const char* reason = "sentinels";
        if (!g_guard.config_valid) reason = "config_invalid";
        else if (!g_guard.restore_enabled) reason = "restore_disabled";
        else if (mgs::restore_landing_mode(g_guard) == mgs::RestoreLanding::Album &&
                 !g_guard.restore_album_allowed)
            reason = "album_not_allowed";
        log_line("restore_skip reason=%s", reason);
        mgs::engine_log(mgs::kDefaultDataDir, "restore_skip reason=%s", reason);
        return;
    }
    if (g_guard.mode == mgs::Mode::RestoreTest &&
        g_guard.restore_landing == mgs::RestoreLanding::Album) {
        // restore_test is the mirror-only contract; restore.mode=album needs
        // the engine in restore_dcim mode.
        log_line("restore_ignore_album reason=restore_test");
        mgs::engine_log(mgs::kDefaultDataDir, "restore_ignore_album reason=restore_test");
    }
    if (g_guard.webdav_url.empty()) {
        log_line("restore_disabled reason=no_url");
        mgs::engine_log(mgs::kDefaultDataDir, "restore_disabled reason=no_url");
        return;
    }
    if (g_guard.restore_overwrite_ignored) {
        // restore.overwrite is accepted but never honoured: restore never
        // replaces an existing file.
        log_line("restore_ignore_overwrite");
        mgs::engine_log(mgs::kDefaultDataDir, "restore_ignore_overwrite");
    }
    mgs::RestoreConfig config;
    config.data_dir = mgs::kDefaultDataDir;
    config.storage_root = "/storage/emulated/0";
    config.base_url = g_guard.webdav_url;
    config.remote_root = g_guard.webdav_root;
    config.local_root = mgs::restore_local_root(g_guard, config.storage_root);
    config.album_root = config.storage_root;
    config.landing = mgs::restore_landing_mode(g_guard);
    config.album_allowed = mgs::restore_album_mapping(g_guard);
    config.dry_run = g_guard.restore_dry_run;
    config.max_files = g_guard.restore_max_files;
    config.max_bytes = g_guard.restore_max_bytes;
    config.part_tag = std::to_string(getpid());
    config.dav_options.connect_timeout_ms = 10000;
    config.dav_options.io_timeout_ms = 30000;
    const std::string webdav_user = g_guard.webdav_user;
    const std::string webdav_pass = g_guard.webdav_pass;
    std::thread([config, webdav_user, webdav_pass] {
        std::unique_ptr<mgs::RestoreDav> dav(
                mgs::make_restore_dav(config.dav_options, webdav_user, webdav_pass));
        std::unique_ptr<mgs::RestoreFs> fs(mgs::posix_restore_fs());
        std::unique_ptr<mgs::RestoreSleeper> sleeper(mgs::system_restore_sleeper());
        if (!dav || !fs || !sleeper) {
            log_line("restore_fail reason=engine_unavailable");
            mgs::engine_log(mgs::kDefaultDataDir, "restore_fail reason=engine_unavailable");
            return;
        }
        mgs::JournalHash journal;
        journal.load(config.data_dir);
        SlimPreviewHook preview_hook(nullptr, slim_preview_armed());
        mgs::RestoreEngine engine(config, dav.get(), fs.get(), &journal, sleeper.get(),
                                  slim_preview_armed() ? &preview_hook : nullptr);
        engine.set_log([](const std::string& line) { log_line("%s", line.c_str()); });
        // P2.9: a preview-only restore tries the cloud preview first (injected only
        // when that mode is armed; nullptr keeps the plain download).
        engine.set_preview_mirror(preview_mirror_instance());
        const mgs::RestoreStats stats = engine.run(&g_scan_cancel);
        log_line("restore_finish listed=%d restored=%d skipped=%d conflicts=%d planned=%d "
                 "failed=%d bytes=%lld stopped=%d nospace=%d dry_run=%d",
                 stats.listed, stats.restored, stats.skipped, stats.conflicts, stats.planned,
                 stats.failed, static_cast<long long>(stats.bytes), stats.stopped ? 1 : 0,
                 stats.nospace ? 1 : 0, stats.dry_run ? 1 : 0);
        if (g_status) {
            // Hand the App the paths it must index with MediaScannerConnection.
            mgs::RestoreStatus rs;
            rs.dry_run = stats.dry_run;
            rs.count = stats.restored;
            rs.skipped = stats.skipped;
            rs.conflicts = stats.conflicts;
            rs.failed = stats.failed;
            rs.updated_at = static_cast<int64_t>(time(nullptr));
            rs.items.reserve(stats.items.size());
            for (const mgs::RestoreItem& item : stats.items) {
                mgs::RestoredPathStatus out;
                out.path = item.path;
                out.path_hash = item.path_hash;
                out.size = item.size;
                out.at = item.at;
                rs.items.push_back(std::move(out));
            }
            g_status->set_restore(rs);
        }
    }).detach();
}

// P1b: native download queue (OS4 parity). Off by default: the service is only
// constructed when download.enabled=true and no sentinel forbids writes, so a
// normal run never opens download.jsonl, never touches the network and never
// creates .part files. It receives P1a events (and the App's "download now"
// entry) and shares dav/TLS/quota with the upload queue at concurrency 1..2.
void start_download_if_enabled() {
    if (!g_guard_ready) return;
    if (!mgs::download_start_allowed(g_guard)) {
        const char* reason = "sentinels";
        if (!g_guard.config_valid) reason = "config_invalid";
        else if (!g_guard.download_enabled) reason = "download_disabled";
        else if (g_guard.mode == mgs::Mode::ReadOnly && !g_guard.download_dry_run)
            reason = "read_only";
        log_line("download_skip reason=%s", reason);
        mgs::engine_log(mgs::kDefaultDataDir, "download_skip reason=%s", reason);
        return;
    }
    if (g_guard.webdav_url.empty()) {
        log_line("download_skip reason=no_url");
        mgs::engine_log(mgs::kDefaultDataDir, "download_skip reason=no_url");
        return;
    }
    mgs::DownloadConfig config;
    config.data_dir = mgs::kDefaultDataDir;
    config.storage_root = "/storage/emulated/0";
    config.base_url = g_guard.webdav_url;
    config.remote_root = g_guard.webdav_root;
    config.local_root = mgs::download_local_root(g_guard, config.storage_root);
    config.album_root = config.storage_root;
    config.landing = mgs::download_landing_mode(g_guard);
    config.album_allowed = mgs::download_album_mapping(g_guard);
    config.dry_run = g_guard.download_dry_run;
    config.concurrency = g_guard.download_concurrency;
    config.max_files = g_guard.download_max_files;
    config.max_bytes = g_guard.download_max_bytes;
    config.part_tag = std::to_string(getpid());
    config.run_on_start = g_guard.download_run_on_start;
    config.dav_options.connect_timeout_ms = 10000;
    config.dav_options.io_timeout_ms = 30000;
    std::unique_ptr<mgs::DownloadDav> dav(
            mgs::make_download_dav(config.dav_options, g_guard.webdav_user, g_guard.webdav_pass));
    std::unique_ptr<mgs::DownloadFs> fs(mgs::posix_download_fs());
    std::unique_ptr<mgs::DownloadSleeper> sleeper(mgs::system_download_sleeper());
    if (!dav || !fs || !sleeper) {
        log_line("download_fail reason=engine_unavailable");
        mgs::engine_log(mgs::kDefaultDataDir, "download_fail reason=engine_unavailable");
        return;
    }
    std::unique_ptr<mgs::MetaRestoreHook> meta(new mgs::MetaRestoreHook());
    meta->set_data_dir(config.data_dir);
    std::unique_ptr<SlimPreviewHook> slim_meta(
            new SlimPreviewHook(meta.get(), slim_preview_armed()));
    std::unique_ptr<mgs::JournalHash> journal(new mgs::JournalHash());
    journal->load(config.data_dir);
    auto service = std::make_shared<mgs::DownloadService>(config, dav.get(), fs.get(),
                                                          sleeper.get(), slim_meta.get(),
                                                          journal.get());
    service->set_status_sink(download_status_publish);
    service->set_status_view_sink(download_view_publish);
    service->set_log([](const std::string& line) { log_line("%s", line.c_str()); });
    // P2.9: same cloud-preview-first landing for the download queue.
    service->queue().set_preview_mirror(preview_mirror_instance());
    std::string err;
    if (!service->start(&err)) {
        const char* reason = err.empty() ? "start_failed" : err.c_str();
        log_line("download_fail reason=%s", reason);
        mgs::engine_log(mgs::kDefaultDataDir, "download_fail reason=%s", reason);
        return;  // service is destroyed here; the injected objects go with it
    }
    // The service outlives init: it owns the worker thread, so the adapters it
    // was handed must stay alive for the process lifetime.
    dav.release();
    fs.release();
    sleeper.release();
    meta.release();
    slim_meta.release();
    journal.release();
    {
        std::lock_guard<std::mutex> lock(g_download_mu);
        g_download = service;
    }
    log_line("download_start dry_run=%d concurrency=%d max_files=%d max_bytes=%lld "
             "album=%d run_on_start=%d",
             config.dry_run ? 1 : 0, config.concurrency, config.max_files,
             static_cast<long long>(config.max_bytes), config.album_allowed ? 1 : 0,
             config.run_on_start ? 1 : 0);
    mgs::engine_log(mgs::kDefaultDataDir,
                    "download_start dry_run=%d concurrency=%d max_files=%d max_bytes=%lld",
                    config.dry_run ? 1 : 0, config.concurrency, config.max_files,
                    static_cast<long long>(config.max_bytes));
}

// ---- OS4 P3.0 / P3.1 / P3.3: GOT interposer, original restore, video probe ----
// Everything here is opt-in (p31.enabled / p33.enabled) and fail-closed:
//  * nothing is resolved or patched until the gallery library carries the same
//    fingerprint the host tests pinned (ELF header + the P3.3 export prologue at
//    0x160dee8), so a gallery update simply means "do not install";
//  * mapS read, ledger snapshot and hook API failures are logged and leave the
//    default (no hook) in place;
//  * the only write path is the P3.1 pull, which delegates to the P2.8 restore
//    engine and re-checks the sentinels per action.
// libapp_gallery.so is mapped *after* native_init, so the install runs on the
// same bounded retry budget (250 ms x 240 = 60 s) the FRB/P2.5/P2.6 paths use.
mgs::got::GotTable g_got;
mgs::origopen::Snapshot g_p31_snap;
mgs::origopen::PullQueue g_p31_queue;
mgs::origopen::HitLog g_p31_hits;
mgs::origopen::Counters g_p31_counters;
mgs::origopen::Runtime g_p31_rt;
mgs::origopen::HitFileSink g_p31_sink;
mgs::origopen::PullWorker g_p31_worker;
mgs::p33::Probe g_p33_probe;
mgs::p33::LogFile g_p33_log;
void* g_p33_backup = nullptr;
std::mutex g_p3_mutex;
bool g_p3_done = false;  // installed, or terminally refused: stops the retry

bool p3_page_is_executable(void* /*ctx*/, uintptr_t addr) {
    int prot = 0;
    if (!mgs::got::got_device_page_prot(addr, &prot)) return false;
    return (prot & 0x4) != 0;  // PROT_EXEC
}

void* p31_proxy_for_symbol(const char* symbol) {
    if (symbol == nullptr) return nullptr;
    if (strcmp(symbol, "open") == 0) {
        return reinterpret_cast<void*>(&mgs::origopen::mgs_p31_open_proxy);
    }
    if (strcmp(symbol, "openat") == 0) {
        return reinterpret_cast<void*>(&mgs::origopen::mgs_p31_openat_proxy);
    }
    return nullptr;
}

// P3.1 pull: the only path in this file that writes media. It is the P2.8
// restore engine's job, not this callback's: slim_restore_original re-verifies
// the cloud copy, downloads it to a staging path, renames it into place and only
// then flips the ledger entry to RESTORED. A sentinel that appeared after
// install vetoes the pull (per-action check, like every other write path).
bool p31_pull_original(void* /*ctx*/, const char* path, size_t len) {
    if (!g_guard_ready || path == nullptr || len == 0) return false;
    char lock[512];
    snprintf(lock, sizeof(lock), "%s/SAFE_LOCK", mgs::kDefaultDataDir);
    char crash[512];
    snprintf(crash, sizeof(crash), "%s/CRASH", mgs::kDefaultDataDir);
    if (access(lock, F_OK) == 0 || access(crash, F_OK) == 0) {
        mgs::engine_log(mgs::kDefaultDataDir, "p31_pull result=0 reason=sentinel");
        return false;
    }
    const std::string abs(path, len);
    mgs::slim::SlimConfig config = slim_config_from_guard();
    // The pull *is* "restore this one original": the P2.8 entry gates
    // (slim.enabled / slim.dry_run) do not apply here, p31.enabled did.
    config.enabled = true;
    config.dry_run = false;
    if (config.base_url.empty()) {
        mgs::engine_log(mgs::kDefaultDataDir, "p31_pull result=0 reason=no_url");
        return false;
    }
    mgs::dav::Options options;
    options.connect_timeout_ms = 10000;
    options.io_timeout_ms = 30000;
    options.max_body_bytes = 512LL * 1024 * 1024;
    DavSlimRemote remote(options, config.base_url, config.remote_root, g_guard.webdav_user,
                         g_guard.webdav_pass);
    std::string err;
    const bool ok = mgs::slim::slim_restore_original(config, &remote, abs,
                                                     static_cast<int64_t>(time(nullptr)), &err);
    mgs::engine_log(mgs::kDefaultDataDir, "p31_pull result=%d path_hash=%s err=%s", ok ? 1 : 0,
                    mgs::slim::slim_path_hash(abs).c_str(), err.c_str());
    return ok;
}

bool p3_install_p31(uintptr_t base) {
    mgs::origopen::Config cfg;
    cfg.enabled = g_guard.p31_enabled;
    cfg.dry_run = g_guard.p31_dry_run;
    cfg.pull_sync = g_guard.p31_pull_sync;
    cfg.rate_ms = g_guard.p31_rate_ms;
    cfg.max_hits = g_guard.p31_max_hits;
    cfg.queue_capacity = g_guard.p31_queue;
    const mgs::origopen::Gate gate =
            mgs::origopen::origopen_gate(cfg, g_guard.safe_lock, g_guard.crash_flag);
    if (gate == mgs::origopen::Gate::Off) {
        mgs::engine_log(mgs::kDefaultDataDir, "p31_open gate=off enabled=%d safe_lock=%d crash=%d",
                        cfg.enabled ? 1 : 0, g_guard.safe_lock ? 1 : 0,
                        g_guard.crash_flag ? 1 : 0);
        return true;  // nothing to install, retrying would change nothing
    }
    char err[128] = {};
    mgs::slim::LedgerIndex ledger;
    ledger.load(mgs::kDefaultDataDir, nullptr);
    if (!g_p31_snap.build_from_ledger(ledger, err, sizeof(err))) {
        // Only the hit path is lost: an empty snapshot turns every open into a
        // pass-through, which is the safe direction.
        mgs::engine_log(mgs::kDefaultDataDir, "p31 snapshot_failed err=%s", err);
    }
    if (g_p31_snap.empty()) {
        mgs::engine_log(mgs::kDefaultDataDir, "p31_open gate=%s snapshot=0 entries=%zu",
                        mgs::origopen::gate_name(gate), ledger.size());
        return true;
    }
    g_p31_queue.init(cfg.queue_capacity);
    g_p31_hits.configure(cfg.max_hits, cfg.rate_ms);
    if (!mgs::origopen::origopen_open_hit_sink(mgs::kDefaultDataDir, &g_p31_sink, err,
                                               sizeof(err))) {
        mgs::engine_log(mgs::kDefaultDataDir, "p31_hit_log unavailable err=%s", err);
    }
    g_p31_rt.cfg = cfg;
    g_p31_rt.gate = gate;
    g_p31_rt.snapshot = &g_p31_snap;
    g_p31_rt.queue = &g_p31_queue;
    g_p31_rt.hits = &g_p31_hits;
    g_p31_rt.counters = &g_p31_counters;
    g_p31_rt.pull = p31_pull_original;
    g_p31_rt.pull_ctx = nullptr;
    g_p31_rt.module_base = base;
    mgs::origopen::origopen_set_runtime(&g_p31_rt);

    static mgs::got::DeviceProtectCtx protect_ctx;
    g_got.set_protect(mgs::got::got_device_protect_ops(&protect_ctx));

    mgs::origopen::InstallOps ops;
    ops.reader = mgs::maps_read_self_mem;
    ops.reader_ctx = nullptr;
    ops.base = base;
    ops.proxy = p31_proxy_for_symbol;
    ops.table = &g_got;
    ops.dry_run = (gate == mgs::origopen::Gate::DryRun);
    ops.is_executable = p3_page_is_executable;
    ops.exec_ctx = nullptr;
    const mgs::origopen::InstallReport report = mgs::origopen::origopen_install(ops);
    mgs::engine_log(mgs::kDefaultDataDir,
                    "p31 install gate=%s resolved=%d installed=%d dry_run=%d failed=%d "
                    "open=%d openat=%d detail=%s",
                    mgs::origopen::gate_name(gate), report.resolved, report.installed,
                    report.dry_run, report.failed, report.open_ok ? 1 : 0,
                    report.openat_ok ? 1 : 0, report.detail);
    mgs::engine_log(mgs::kDefaultDataDir, "%s",
                    mgs::origopen::origopen_status_line(g_p31_rt).c_str());
    if (gate == mgs::origopen::Gate::Pull && !cfg.pull_sync) {
        if (g_p31_worker.start(&g_p31_rt)) {
            mgs::engine_log(mgs::kDefaultDataDir, "p31_worker on");
        }
    }
    if (report.installed > 0) {
        mgs::engine_log(mgs::kDefaultDataDir, "p3_got %s", g_got.summary().c_str());
    }
    return true;
}

bool p3_install_p33(uintptr_t base) {
    mgs::p33::Config cfg;
    cfg.enabled = g_guard.p33_enabled;
    cfg.rate_ms = g_guard.p33_rate_ms;
    cfg.max_records = g_guard.p33_max_records;
    if (mgs::p33::p33_gate(cfg, g_guard.safe_lock, g_guard.crash_flag) != mgs::p33::Gate::Probe) {
        mgs::engine_log(mgs::kDefaultDataDir, "p33 gate=off enabled=%d", cfg.enabled ? 1 : 0);
        return true;
    }
    char err[128] = {};
    if (!mgs::p33::p33_open_log(mgs::kDefaultDataDir, &g_p33_log, err, sizeof(err))) {
        mgs::engine_log(mgs::kDefaultDataDir, "p33_log unavailable err=%s", err);
    }
    g_p33_probe.configure(cfg);
    g_p33_probe.set_reader(mgs::maps_read_self_mem, nullptr);
    g_p33_probe.set_sink(&mgs::p33::p33_file_sink, &g_p33_log);
    g_p33_probe.set_module_base(base);
    mgs::p33::p33_set_probe(&g_p33_probe);

    const mgs::FrbHookApi frb = mgs::frb_hook_api();
    mgs::p33::HookApi api;
    api.hook = frb.hook;
    api.unhook = frb.unhook;
    const mgs::p33::InstallReport report =
            mgs::p33::p33_install(mgs::maps_read_self_mem, nullptr, base, api);
    g_p33_backup = report.backup;
    mgs::engine_log(mgs::kDefaultDataDir,
                    "p33 install installed=%d backup_ok=%d target=0x%llx gate=%s detail=%s",
                    report.installed ? 1 : 0, report.backup_ok ? 1 : 0,
                    static_cast<unsigned long long>(report.target),
                    report.gate.reason(), report.detail);
    return true;
}

// One attempt. Returns true when there is nothing left to retry.
bool p3_install_once() {
    std::vector<mgs::MapsRegion> regions;
    if (mgs::maps_read_self(&regions) == 0 || regions.empty()) return false;
    mgs::ExportGuard guard;
    if (!mgs::maps_export_guard(mgs::p33::kGetVideoPlayInfoVaddr,
                                mgs::p33::kGetVideoPlayInfoSymbol,
                                mgs::p33::kGetVideoPlayInfoWords, &guard)) {
        mgs::engine_log(mgs::kDefaultDataDir, "p3_refused reason=guard_decode_failed");
        return true;  // a constant is wrong, retrying cannot fix it
    }
    mgs::MapsBaseSearchStats stats;
    const uintptr_t base = mgs::maps_find_verified_base(regions, "libapp_gallery.so",
                                                       mgs::maps_read_self_mem, nullptr, &guard, 1,
                                                       &stats);
    if (base == 0) {
        if (stats.elf_headers == 0) {
            // Not mapped yet (the normal case during the first seconds), or the
            // memory reader was refused: both stay retryable.
            static int diag = 0;
            ++diag;
            if (diag <= 3 || diag % 40 == 0) {
                mgs::engine_log(mgs::kDefaultDataDir,
                                "p3_wait reason=base_not_found candidates=%d elf=0 read=%s "
                                "errno=%d attempt=%d",
                                stats.candidates, mgs::maps_read_self_mode(),
                                mgs::maps_last_read_errno(), diag);
            }
            return false;
        }
        mgs::engine_log(mgs::kDefaultDataDir,
                        "p3_refused reason=version_mismatch candidates=%d elf=%d expected=%s",
                        stats.candidates, stats.elf_headers, mgs::p33::kGetVideoPlayInfoWords);
        return true;  // every offset in the table is suspect: install nothing
    }
    mgs::engine_log(mgs::kDefaultDataDir, "p3_version_ok base=0x%llx candidates=%d elf=%d",
                    static_cast<unsigned long long>(base), stats.candidates, stats.elf_headers);
    p3_install_p31(base);
    p3_install_p33(base);
    return true;
}

void p3_thread_main() {
    for (int attempt = 0; attempt < 240; ++attempt) {
        if (g_scan_cancel.load()) {
            mgs::engine_log(mgs::kDefaultDataDir, "p3_stop reason=cancel attempt=%d", attempt);
            return;
        }
        if (p3_install_once()) {
            std::lock_guard<std::mutex> lock(g_p3_mutex);
            g_p3_done = true;
            return;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(250));
    }
    mgs::engine_log(mgs::kDefaultDataDir, "p3_stop reason=timeout attempts=240");
}

void start_p3_if_enabled() {
    if (!g_guard_ready) return;
    if (!g_guard.p31_enabled && !g_guard.p33_enabled) {
        mgs::engine_log(mgs::kDefaultDataDir, "p3_off p31=0 p33=0");
        return;
    }
    mgs::engine_log(mgs::kDefaultDataDir,
                    "p3_start p31=%d p31_dry_run=%d p31_pull_sync=%d p33=%d safe_lock=%d "
                    "crash=%d mode=%s",
                    g_guard.p31_enabled ? 1 : 0, g_guard.p31_dry_run ? 1 : 0,
                    g_guard.p31_pull_sync ? 1 : 0, g_guard.p33_enabled ? 1 : 0,
                    g_guard.safe_lock ? 1 : 0, g_guard.crash_flag ? 1 : 0,
                    mgs::mode_name(g_guard.mode));
    std::thread(p3_thread_main).detach();
}

// M5: the FRB getters are called on the gallery UI thread, so this must stay
// cheap: a snapshot copy, no network, no file I/O.
void frb_values_from_status(mgs::FrbValues* out) {
    if (!out || !g_status) return;
    const mgs::StatusStore::Snapshot snap = g_status->snapshot();
    if (snap.has_queue) out->synced_count = snap.queue.done;
    if (snap.has_webdav && snap.webdav.quota_used >= 0 && snap.webdav.quota_available >= 0) {
        out->cloud_used = snap.webdav.quota_used;
        out->cloud_total = snap.webdav.quota_used + snap.webdav.quota_available;
    }
}

void on_library_loaded(const char* name, void* handle) {
    const char* base = basename_of(name);
    if (strstr(base, "libssl") || strstr(base, "libcrypto") || strstr(base, "flutter") ||
        strcmp(base, "libapp.so") == 0 || strstr(base, "libhyper")) {
        log_line("lib_loaded=%s", base);
    }
#if MGS_ENABLE_HOOK_PROBES
    if (strstr(base, "libssl") || strstr(base, "libhyper_os_flutter")) {
        hook_ssl(base, handle);
    }
    if (strstr(base, "libhyper_os_flutter.so")) {
        (void)handle;
        hook_engine_by_name("libhyper_os_flutter.so");
    }
#else
    (void)handle;
#endif
    if (strcmp(base, "libapp_gallery.so") == 0) {
        probe_libapp_gallery();
    }
}
}  // namespace

extern "C" __attribute__((visibility("default"))) __attribute__((used))
NativeOnModuleLoaded native_init(const NativeAPIEntries* api) {
#if MGS_ENABLE_HOOK_PROBES
    g_hook_func = api ? api->hook_func : nullptr;
#endif
    // M5: hand libxposed's hook entry points to the FRB install path. Without
    // this the controller gets an empty API and every target fails silently
    // (F3 in the t31 device report). Independent of the probe build flag.
    {
        mgs::FrbHookApi frb_api;
        if (api) {
            frb_api.hook = api->hook_func;
            frb_api.unhook = api->unhook_func;
        }
        mgs::frb_set_hook_api(frb_api);
    }
    log_line("native_init version=%u hook=%p gallery=%d",
             api ? api->version : 0, api ? reinterpret_cast<void*>(api->hook_func) : nullptr,
             cmdline_is("com.miui.gallery") ? 1 : 0);
    snapshot_maps();
    // Read-only guard: config + sentinels only. No scanner/network in M0.
    if (cmdline_is("com.miui.gallery")) {
        g_guard = mgs::guard_init(mgs::kDefaultDataDir);
        g_guard_ready = true;
        log_line("engine_init mode=%s safe_lock=%d crash=%d config_present=%d config_valid=%d err=%s",
                 mgs::mode_name(g_guard.mode), g_guard.safe_lock ? 1 : 0, g_guard.crash_flag ? 1 : 0,
                 g_guard.config_present ? 1 : 0, g_guard.config_valid ? 1 : 0, g_guard.config_err);
        mgs::engine_log(mgs::kDefaultDataDir,
                        "engine_init mode=%s safe_lock=%d crash=%d config_present=%d config_valid=%d ver=%d "
                        "patch_count=%d patch_space=%d concurrency=%d wifi_only=%d err=%s",
                        mgs::mode_name(g_guard.mode), g_guard.safe_lock ? 1 : 0, g_guard.crash_flag ? 1 : 0,
                        g_guard.config_present ? 1 : 0, g_guard.config_valid ? 1 : 0, g_guard.config_version,
                        g_guard.patch_synced_count ? 1 : 0, g_guard.patch_cloud_space ? 1 : 0,
                        g_guard.concurrency, g_guard.wifi_only ? 1 : 0, g_guard.config_err);
        // Credentials must never reach engine.log: the URL is redacted and the
        // password only ever appears as "***".
        // Only log when a config actually carries WebDAV settings: an absent or
        // empty config must not look like a configured (but broken) backend.
        if (g_guard.config_present &&
            (!g_guard.webdav_url.empty() || !g_guard.webdav_user.empty())) {
            mgs::engine_log(mgs::kDefaultDataDir,
                            "webdav_config source=config url=%s user=%s pass=%s",
                            mgs::dav::redact_url(g_guard.webdav_url).c_str(),
                            g_guard.webdav_user.c_str(), mgs::mask_secret(g_guard.webdav_pass));
        }
        // M4: loopback status server starts in every mode (read_only included);
        // a bind failure is logged and never blocks the engine.
        if (!g_status) {
            g_status = std::make_shared<mgs::StatusStore>();
            g_status->set_identity(getpid(), static_cast<int64_t>(time(nullptr)),
                                   mgs::mode_name(g_guard.mode));
            // Fill the first frame before the listener starts.
            g_status->set_engine_flags(g_guard.safe_lock, g_guard.config_present);
            // P2.8: the App always sees a slim block ("disabled" when off).
            publish_slim_idle();
            const mgs::JournalStats journal_stats = mgs::read_journal_stats(mgs::kDefaultDataDir);
            g_status->set_journal(journal_stats.records, journal_stats.bytes);
            mgs::StatusServerOptions status_options;
            status_options.port = g_guard.status_port;
            status_options.data_dir = mgs::kDefaultDataDir;
            // P2: POST /control. The server mints <data_dir>/control.token
            // (0600) itself; without a handler the route answers 503 and the
            // App falls back to read-only status.
            status_options.control = control_dispatch;
            std::string status_err;
            int bound_port = 0;
            if (mgs::start_status_server(g_status.get(), status_options, nullptr, &status_err,
                                         &bound_port)) {
                log_line("status_listen port=%d", bound_port);
            } else {
                log_line("status_listen_failed err=%s", status_err.c_str());
            }
            if (g_guard.scan_enabled) {
                mgs::ScanStatus idle;
                idle.state = "idle";
                idle.updated_at = static_cast<int64_t>(time(nullptr));
                g_status->set_scan(idle);
            }
            start_webdav_status_thread();
        }
        // M5: FRB number rewrite. Off by default: with patch.enabled=false
        // nothing is resolved, nothing is hooked and no log line is added.
        if (g_guard.patch_enabled) {
            mgs::frb_set_value_provider(frb_values_from_status);
            const mgs::JournalStats frb_journal = mgs::read_journal_stats(mgs::kDefaultDataDir);
            g_guard.patch_local_media_count = frb_journal.records;
            // F1: the gallery library is mapped by the Flutter/hyper engine
            // *after* native_init, so the first attempt usually reports
            // lib_not_loaded. Keep the synchronous attempt (fast path) and let
            // the bounded retry (250 ms x 240 = 60 s) install once the library
            // is there; the gallery UI calls the getters long after that.
            const bool hooked = mgs::frb_install_for_process(
                    mgs::kDefaultDataDir, g_guard, frb_journal.records);
            log_line("frb_install hooked=%d gate=%s local_media=%lld", hooked ? 1 : 0,
                     g_guard.patch_dry_run ? "dry_run" : "write",
                     static_cast<long long>(frb_journal.records));
            if (!hooked) {
                mgs::FrbRetryPlan retry_plan;
                if (mgs::frb_start_install_retry(mgs::kDefaultDataDir, g_guard,
                                                 frb_journal.records, retry_plan,
                                                 &g_scan_cancel)) {
                    log_line("frb_retry_start interval_ms=%d max_attempts=%d",
                             retry_plan.interval_ms, retry_plan.max_attempts);
                }
            }
        }
        // P1b: event-driven download queue. Skipped unless download.enabled.
        // Started before P1a on purpose: the first P1a publish (the WAL watcher
        // fires within one debounce window) must find a live queue, and
        // p1a_status_publish only consumes an event count after the wake was
        // delivered.
        start_download_if_enabled();
        // P1a/P1c observation (dry-run only): independent of patch_enabled
        // because the WAL watchers never write an album database.
        start_p1ac_if_enabled();
        // M6: reverse restore. Starts only in a restore mode with
        // restore.enabled=true, so a normal run is completely unaffected.
        start_restore_if_enabled();
        // P3.0/P3.1/P3.3: opt-in GOT interposer + video probe. Installs on a
        // bounded retry because libapp_gallery.so is mapped after native_init.
        start_p3_if_enabled();
        // P2.5 display-layer text rewrite (dry_run by default) and the P2.6
        // read-only probe suite. Both publish their state to /status even when
        // they are off, so a user can always tell "disabled" from "failed".
        // libhyper_os_flutter.so and libapp_gallery.so are mapped *after*
        // native_init, so the synchronous attempt here normally reports
        // lib_not_loaded; like the FRB patch (F1) both features then run a
        // bounded retry (250 ms x 240 = 60 s) and install as soon as the
        // library appears. A terminal failure (build mismatch, sentinel, no
        // hook API) stops the retry instead of hammering it for a minute.
        const mgs::RetryOutcome text_start = mgs::text_start_for_process(
                mgs::kDefaultDataDir, g_guard, g_status.get(), &g_scan_cancel);
        log_line("p25_start result=%s", mgs::retry_outcome_name(text_start));
        if (text_start == mgs::RetryOutcome::Retry) {
            mgs::RetryPlan plan;
            if (mgs::text_start_retry_for_process(mgs::kDefaultDataDir, g_guard,
                                                  g_status.get(), &g_scan_cancel, plan)) {
                log_line("p25_retry_start interval_ms=%u max_attempts=%u", plan.interval_ms,
                         plan.max_attempts);
            }
        }
        const mgs::RetryOutcome probe_start = mgs::probe_start_for_process(
                mgs::kDefaultDataDir, g_guard, g_status.get(), &g_scan_cancel);
        log_line("p26_start result=%s", mgs::retry_outcome_name(probe_start));
        if (probe_start == mgs::RetryOutcome::Retry) {
            mgs::RetryPlan plan;
            if (mgs::probe_start_retry_for_process(mgs::kDefaultDataDir, g_guard,
                                                   g_status.get(), &g_scan_cancel, plan)) {
                log_line("p26_retry_start interval_ms=%u max_attempts=%u", plan.interval_ms,
                         plan.max_attempts);
            }
        }
    }
#if MGS_ENABLE_HOOK_PROBES
    hook_ssl("native_init", nullptr);
    hook_libc();
    // Flutter engine may already be mapped before native_init runs.
    hook_engine_by_name("libhyper_os_flutter.so");
#endif
    std::thread([] {
        std::this_thread::sleep_for(std::chrono::seconds(3));
        snapshot_maps();
        probe_libapp_gallery();
    }).detach();
    start_scanner_if_enabled();
    return on_library_loaded;
}
