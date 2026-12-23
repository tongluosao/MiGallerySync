#include "dav.h"

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <dirent.h>
#include <map>
#include <memory>
#include <mutex>
#include <sys/stat.h>
#include <thread>
#include <unordered_map>
#include <vector>

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#include <io.h>
#else
#include <arpa/inet.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

namespace mgs::dav {
namespace {

// ---------------------------------------------------------------------------
// Small helpers

int64_t now_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
                   std::chrono::steady_clock::now().time_since_epoch())
            .count();
}

std::string lower(std::string text) {
    for (char& c : text) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return text;
}

bool iequals(const std::string& a, const std::string& b) {
    if (a.size() != b.size()) return false;
    for (size_t i = 0; i < a.size(); ++i) {
        char x = a[i], y = b[i];
        if (x >= 'A' && x <= 'Z') x = static_cast<char>(x - 'A' + 'a');
        if (y >= 'A' && y <= 'Z') y = static_cast<char>(y - 'A' + 'a');
        if (x != y) return false;
    }
    return true;
}

std::string trim(const std::string& text) {
    size_t begin = 0;
    size_t end = text.size();
    while (begin < end && (text[begin] == ' ' || text[begin] == '\t')) ++begin;
    while (end > begin && (text[end - 1] == ' ' || text[end - 1] == '\t')) --end;
    return text.substr(begin, end - begin);
}

bool is_unreserved(unsigned char c) {
    return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
           c == '-' || c == '.' || c == '_' || c == '~';
}

int hex_value(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

void set_err(std::string* detail, const char* text) {
    if (detail) *detail = text ? text : "";
}

// ---------------------------------------------------------------------------
// Socket portability

#ifdef _WIN32
using socket_t = SOCKET;
constexpr socket_t kInvalidSocket = INVALID_SOCKET;

void ensure_wsa() {
    static std::once_flag once;
    std::call_once(once, [] {
        WSADATA data{};
        WSAStartup(MAKEWORD(2, 2), &data);
    });
}

int socket_error() { return WSAGetLastError(); }
bool would_block(int e) { return e == WSAEWOULDBLOCK || e == WSAEINPROGRESS; }
void close_socket(socket_t s) { closesocket(s); }
int set_nonblocking(socket_t s, bool on) {
    u_long mode = on ? 1 : 0;
    return ioctlsocket(s, FIONBIO, &mode);
}
int recv_some(socket_t s, void* buf, size_t len) {
    return recv(s, static_cast<char*>(buf), static_cast<int>(len), 0);
}
int send_some(socket_t s, const void* buf, size_t len) {
    return send(s, static_cast<const char*>(buf), static_cast<int>(len), 0);
}
int wait_fd(socket_t s, bool write, int timeout_ms) {
    WSAPOLLFD p{};
    p.fd = s;
    p.events = write ? POLLOUT : POLLIN;
    return WSAPoll(&p, 1, timeout_ms);
}
#else
using socket_t = int;
constexpr socket_t kInvalidSocket = -1;

void ensure_wsa() {}
int socket_error() { return errno; }
bool would_block(int e) { return e == EAGAIN || e == EWOULDBLOCK || e == EINPROGRESS; }
void close_socket(socket_t s) { ::close(s); }
int set_nonblocking(socket_t s, bool on) {
    int flags = fcntl(s, F_GETFL, 0);
    if (flags < 0) return -1;
    return fcntl(s, F_SETFL, on ? (flags | O_NONBLOCK) : (flags & ~O_NONBLOCK));
}
int recv_some(socket_t s, void* buf, size_t len) {
    return static_cast<int>(::recv(s, buf, len, 0));
}
int send_some(socket_t s, const void* buf, size_t len) {
    return static_cast<int>(::send(s, buf, len, MSG_NOSIGNAL));
}
int wait_fd(socket_t s, bool write, int timeout_ms) {
    struct pollfd p{};
    p.fd = s;
    p.events = write ? POLLOUT : POLLIN;
    return ::poll(&p, 1, timeout_ms);
}
#endif

int64_t file_read(int fd, void* buf, size_t len) {
#ifdef _WIN32
    return _read(fd, buf, static_cast<unsigned int>(len));
#else
    return ::read(fd, buf, len);
#endif
}

int64_t file_write(int fd, const void* buf, size_t len) {
#ifdef _WIN32
    return _write(fd, buf, static_cast<unsigned int>(len));
#else
    return ::write(fd, buf, len);
#endif
}

int64_t file_seek_start(int fd) {
#ifdef _WIN32
    return _lseeki64(fd, 0, SEEK_SET);
#else
    return ::lseek(fd, 0, SEEK_SET);
#endif
}

// ---------------------------------------------------------------------------
// TLS through dlopen. libssl/libcrypto are never link-time dependencies.

constexpr int kSslVerifyPeer = 1;
[[maybe_unused]] constexpr int kSslErrorNone = 0;
constexpr int kSslErrorSsl = 1;
constexpr int kSslErrorWantRead = 2;
constexpr int kSslErrorWantWrite = 3;
[[maybe_unused]] constexpr int kSslErrorSyscall = 5;
constexpr int kSslErrorZeroReturn = 6;

struct TlsApi {
    void* lib_ssl = nullptr;
    void* lib_crypto = nullptr;
    void* (*ctx_new)(const void*) = nullptr;
    const void* (*client_method)() = nullptr;
    void* (*ssl_new)(void*) = nullptr;
    int (*set_fd)(void*, int) = nullptr;
    int (*set_sni)(void*, const char*) = nullptr;
    int (*ctrl)(void*, int, long, void*) = nullptr;
    int (*connect)(void*) = nullptr;
    int (*write)(void*, const void*, int) = nullptr;
    int (*read)(void*, void*, int) = nullptr;
    int (*get_error)(const void*, int) = nullptr;
    long (*get_verify_result)(const void*) = nullptr;
    int (*ctx_set_default_verify_paths)(void*) = nullptr;
    void (*ctx_set_verify)(void*, int, void*) = nullptr;
    void (*ssl_free)(void*) = nullptr;
    void (*ctx_free)(void*) = nullptr;
    // Best-effort clean TLS shutdown (close_notify) before SSL_free.
    int (*shutdown)(void*, int) = nullptr;
    // Host binding. Loaded best-effort: a missing symbol fails closed at bind
    // time (TlsUnavailable) instead of downgrading to chain-only verification.
    int (*set1_host)(void*, const char*) = nullptr;
    void* (*get0_param)(const void*) = nullptr;
    int (*param_set1_ip_asc)(void*, const char*) = nullptr;
    // Trust store injection (Android system CA anchors). Required: without a
    // populated store every public HTTPS request fails with TlsVerify.
    void* (*store_new)() = nullptr;
    void (*store_free)(void*) = nullptr;
    int (*store_add_cert)(void*, void*) = nullptr;
    int (*store_load_locations)(void*, const char*, const char*) = nullptr;
    void* (*bio_new_mem_buf)(const void*, int) = nullptr;
    int (*bio_free)(void*) = nullptr;
    void* (*pem_read_bio_x509)(void*, void**, void*, void*) = nullptr;
    void (*x509_free)(void*) = nullptr;
    void (*ctx_set1_verify_store)(void*, void*) = nullptr;  // BoringSSL returns void

    bool loaded = false;
    bool load();
};

#ifdef _WIN32
bool TlsApi::load() {
    loaded = false;
    return false;
}
#else
template <typename T>
bool load_symbol(void* lib, const char* name, T* out) {
    if (!lib) return false;
    void* sym = dlsym(lib, name);
    if (!sym) return false;
    *out = reinterpret_cast<T>(sym);
    return true;
}

bool TlsApi::load() {
    if (loaded) return true;
    lib_ssl = dlopen("libssl.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib_ssl) lib_ssl = dlopen("libssl.so.3", RTLD_NOW | RTLD_LOCAL);
    if (!lib_ssl) lib_ssl = dlopen("libssl.so.1.1", RTLD_NOW | RTLD_LOCAL);
    if (!lib_ssl) return false;
    lib_crypto = dlopen("libcrypto.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib_crypto) lib_crypto = dlopen("libcrypto.so.3", RTLD_NOW | RTLD_LOCAL);
    if (!lib_crypto) lib_crypto = dlopen("libcrypto.so.1.1", RTLD_NOW | RTLD_LOCAL);
    if (!lib_crypto) return false;

    bool ok = load_symbol(lib_ssl, "TLS_client_method", &client_method) &&
              load_symbol(lib_ssl, "SSL_CTX_new", &ctx_new) &&
              load_symbol(lib_ssl, "SSL_new", &ssl_new) &&
              load_symbol(lib_ssl, "SSL_set_fd", &set_fd) &&
              load_symbol(lib_ssl, "SSL_connect", &connect) &&
              load_symbol(lib_ssl, "SSL_write", &write) &&
              load_symbol(lib_ssl, "SSL_read", &read) &&
              load_symbol(lib_ssl, "SSL_get_error", &get_error) &&
              load_symbol(lib_ssl, "SSL_get_verify_result", &get_verify_result) &&
              load_symbol(lib_ssl, "SSL_CTX_set_default_verify_paths", &ctx_set_default_verify_paths) &&
              load_symbol(lib_ssl, "SSL_CTX_set_verify", &ctx_set_verify) &&
              load_symbol(lib_ssl, "SSL_free", &ssl_free) &&
              load_symbol(lib_ssl, "SSL_CTX_free", &ctx_free);
    if (!load_symbol(lib_ssl, "SSL_shutdown", &shutdown)) shutdown = nullptr;
    if (!load_symbol(lib_ssl, "SSL_set1_host", &set1_host)) set1_host = nullptr;
    if (!load_symbol(lib_ssl, "SSL_get0_param", &get0_param)) get0_param = nullptr;
    if (!load_symbol(lib_crypto, "X509_VERIFY_PARAM_set1_ip_asc", &param_set1_ip_asc)) {
        param_set1_ip_asc = nullptr;
    }
    // Required: build and attach a trust store with the Android system anchors.
    // Without these symbols verification cannot succeed, so fail closed.
    if (!load_symbol(lib_crypto, "X509_STORE_new", &store_new)) ok = false;
    if (!load_symbol(lib_crypto, "X509_STORE_add_cert", &store_add_cert)) ok = false;
    if (!load_symbol(lib_crypto, "X509_STORE_free", &store_free)) ok = false;
    if (!load_symbol(lib_crypto, "BIO_new_mem_buf", &bio_new_mem_buf)) ok = false;
    if (!load_symbol(lib_crypto, "BIO_free", &bio_free)) ok = false;
    if (!load_symbol(lib_crypto, "PEM_read_bio_X509", &pem_read_bio_x509)) ok = false;
    if (!load_symbol(lib_crypto, "X509_free", &x509_free)) ok = false;
    if (!load_symbol(lib_ssl, "SSL_CTX_set1_verify_cert_store", &ctx_set1_verify_store)) {
        ok = false;
    }
    if (!load_symbol(lib_crypto, "X509_STORE_load_locations", &store_load_locations)) {
        store_load_locations = nullptr;  // optional hashed-directory fallback
    }
    // BoringSSL exports SSL_set_tlsext_host_name; OpenSSL only has the SSL_ctrl
    // form, so accept either.
    if (!load_symbol(lib_ssl, "SSL_set_tlsext_host_name", &set_sni)) {
        set_sni = nullptr;
        if (!load_symbol(lib_ssl, "SSL_ctrl", &ctrl)) ok = false;
    }
    loaded = ok;
    return loaded;
}
#endif

TlsApi& tls_api() {
    static TlsApi api;
    static std::once_flag once;
    // The initializer must never call tls_api(): that waits on this same
    // once_flag and deadlocks the first https request (t17 blocker). `api` has
    // static storage duration, so the lambda can use it without capturing.
    std::call_once(once, [] { api.load(); });
    return api;
}

namespace {

struct TrustState {
    void* store = nullptr;
    TrustAnchorStats stats;
};

// Builds the Android system trust store once per process. Never falls back to
// an empty store: a missing store means HTTPS cannot be verified, so callers
// fail closed with TlsUnavailable instead of silently trusting nothing.
[[maybe_unused]] TrustState& trust_state() {
    static TrustState state;
    static std::once_flag once;
    std::call_once(once, [] {
        TlsApi& api = tls_api();
        if (!api.loaded) {
            state.stats.detail = "tls api unavailable";
            return;
        }
        TrustAnchorApi anchors;
        anchors.store_new = api.store_new;
        anchors.store_free = api.store_free;
        anchors.store_add_cert = api.store_add_cert;
        anchors.store_load_locations = api.store_load_locations;
        anchors.bio_new_mem_buf = api.bio_new_mem_buf;
        anchors.bio_free = api.bio_free;
        anchors.pem_read_bio_x509 = api.pem_read_bio_x509;
        anchors.x509_free = api.x509_free;
        std::vector<std::string> dirs;
#ifndef _WIN32
        dirs.push_back("/apex/com.android.conscrypt/cacerts");
        dirs.push_back("/system/etc/security/cacerts");
#endif
        load_trust_anchors(anchors, dirs, &state.stats, &state.store);
    });
    return state;
}

[[maybe_unused]] void log_tls_verify(const Options& options, long code) {
    if (!options.log) return;
    options.log("tls_verify ssl_get_verify_result=" + std::to_string(code) +
                " code=" + x509_verify_error_text(code));
}

}  // namespace


// ---------------------------------------------------------------------------
// Transports

class SocketTransport final : public Transport {
  public:
    explicit SocketTransport(socket_t fd) : fd_(fd) {}
    ~SocketTransport() override { close(); }

    int read_some(void* buf, size_t len, int timeout_ms, std::string* err) override {
        const int64_t deadline = now_ms() + (timeout_ms < 0 ? 0 : timeout_ms);
        for (;;) {
            const int remaining = static_cast<int>(deadline - now_ms());
            if (remaining <= 0) {
                set_err(err, "read timeout");
                return -2;
            }
            const int rc = wait_fd(fd_, false, remaining);
            if (rc == 0) {
                set_err(err, "read timeout");
                return -2;
            }
            if (rc < 0) {
                set_err(err, "poll failed");
                return -1;
            }
            const int n = recv_some(fd_, buf, len);
            if (n > 0) return n;
            if (n == 0) return 0;
            const int e = socket_error();
            if (would_block(e)) continue;
            set_err(err, "recv failed");
            return -1;
        }
    }

    bool write_all(const void* data, size_t len, int timeout_ms, std::string* err) override {
        const char* p = static_cast<const char*>(data);
        size_t off = 0;
        const int64_t deadline = now_ms() + (timeout_ms < 0 ? 0 : timeout_ms);
        while (off < len) {
            const int remaining = static_cast<int>(deadline - now_ms());
            if (remaining <= 0) {
                set_err(err, "write timeout");
                return false;
            }
            const int rc = wait_fd(fd_, true, remaining);
            if (rc == 0) {
                set_err(err, "write timeout");
                return false;
            }
            if (rc < 0) {
                set_err(err, "poll failed");
                return false;
            }
            const int n = send_some(fd_, p + off, len - off);
            if (n > 0) {
                off += static_cast<size_t>(n);
                continue;
            }
            const int e = socket_error();
            if (would_block(e)) continue;
            set_err(err, "send failed");
            return false;
        }
        return true;
    }

    void close() override {
        if (fd_ != kInvalidSocket) {
            close_socket(fd_);
            fd_ = kInvalidSocket;
        }
    }

  private:
    socket_t fd_;
};

class TlsTransport final : public Transport {
  public:
    TlsTransport(socket_t fd, void* ctx, void* ssl) : fd_(fd), ctx_(ctx), ssl_(ssl) {}
    ~TlsTransport() override { close(); }

    int read_some(void* buf, size_t len, int timeout_ms, std::string* err) override {
        TlsApi& api = tls_api();
        const int64_t deadline = now_ms() + (timeout_ms < 0 ? 0 : timeout_ms);
        for (;;) {
            const int n = api.read(ssl_, buf, static_cast<int>(len));
            if (n > 0) return n;
            const int e = api.get_error(ssl_, n);
            if (e == kSslErrorZeroReturn) return 0;
            if (e == kSslErrorWantRead || e == kSslErrorWantWrite) {
                const int remaining = static_cast<int>(deadline - now_ms());
                if (remaining <= 0) {
                    set_err(err, "tls read timeout");
                    return -2;
                }
                if (wait_fd(fd_, e == kSslErrorWantWrite, remaining) <= 0) {
                    set_err(err, "tls read timeout");
                    return -2;
                }
                continue;
            }
            set_err(err, e == kSslErrorSsl ? "tls read failed" : "tls read error");
            return -1;
        }
    }

    bool write_all(const void* data, size_t len, int timeout_ms, std::string* err) override {
        TlsApi& api = tls_api();
        const char* p = static_cast<const char*>(data);
        size_t off = 0;
        const int64_t deadline = now_ms() + (timeout_ms < 0 ? 0 : timeout_ms);
        while (off < len) {
            const int n = api.write(ssl_, p + off, static_cast<int>(len - off));
            if (n > 0) {
                off += static_cast<size_t>(n);
                continue;
            }
            const int e = api.get_error(ssl_, n);
            if (e == kSslErrorWantRead || e == kSslErrorWantWrite) {
                const int remaining = static_cast<int>(deadline - now_ms());
                if (remaining <= 0) {
                    set_err(err, "tls write timeout");
                    return false;
                }
                if (wait_fd(fd_, e == kSslErrorWantWrite, remaining) <= 0) {
                    set_err(err, "tls write timeout");
                    return false;
                }
                continue;
            }
            set_err(err, e == kSslErrorSsl ? "tls write failed" : "tls write error");
            return false;
        }
        return true;
    }

    void close() override {
        TlsApi& api = tls_api();
        if (ssl_) {
            // Drain whatever the peer already sent (TLS 1.3 session tickets,
            // trailing records) and then send close_notify. Closing a socket
            // with unread data makes the kernel send RST instead of FIN; some
            // servers then abort/delay the just-finished upload session, and
            // the next request blocks until their timeout (t24: 30 s stall
            // after every PUT). The fd is non-blocking, so neither step waits.
            char scratch[4096];
            for (int i = 0; i < 16; ++i) {
                const int n = api.read(ssl_, scratch, static_cast<int>(sizeof(scratch)));
                if (n <= 0) break;
            }
            if (api.shutdown) api.shutdown(ssl_, 0);
            api.ssl_free(ssl_);
            ssl_ = nullptr;
        }
        if (ctx_) {
            api.ctx_free(ctx_);
            ctx_ = nullptr;
        }
        if (fd_ != kInvalidSocket) {
            close_socket(fd_);
            fd_ = kInvalidSocket;
        }
    }

  private:
    socket_t fd_;
    void* ctx_;
    void* ssl_;
};

// Defined after connect_transport(); declared here so close_all_sockets() can
// drop every pooled keep-alive connection at shutdown.
void clear_transport_pool();

}  // namespace

bool tls_available() {
    // Always go through tls_api(): hosts without libssl fail inside load(),
    // which still exercises the one-time initializer (host regression test).
    return tls_api().loaded;
}

void close_all_sockets() {
    clear_transport_pool();
#ifdef _WIN32
    WSACleanup();
#endif
}

HostKind classify_host(const std::string& host) {
    std::string text = host;
    if (text.size() >= 2 && text.front() == '[' && text.back() == ']') {
        text = text.substr(1, text.size() - 2);
    }
    if (text.find(':') != std::string::npos) return HostKind::Ipv6;
    // Strict dotted quad: four decimal octets, each 0..255, no sign/space and no
    // trailing dot. Anything else is treated as a DNS name (SSL_set1_host),
    // which fails closed for names that do not appear in the certificate.
    size_t i = 0;
    int octets = 0;
    while (i < text.size()) {
        const size_t begin = i;
        while (i < text.size() && text[i] >= '0' && text[i] <= '9') ++i;
        if (i == begin || i - begin > 3) return HostKind::Dns;
        int value = 0;
        for (size_t k = begin; k < i; ++k) value = value * 10 + (text[k] - '0');
        if (value > 255) return HostKind::Dns;
        ++octets;
        if (i == text.size()) break;
        if (text[i] != '.') return HostKind::Dns;
        ++i;
        if (i == text.size()) return HostKind::Dns;
    }
    return octets == 4 ? HostKind::Ipv4 : HostKind::Dns;
}

HostBindResult bind_expected_host(const TlsHostBindApi& api, void* ssl, const std::string& host,
                                  std::string* detail) {
    if (!ssl || host.empty()) {
        set_err(detail, "tls host bind: empty host");
        return HostBindResult::Failed;
    }
    if (classify_host(host) == HostKind::Dns) {
        if (!api.set1_host) {
            set_err(detail, "tls host bind: SSL_set1_host unavailable");
            return HostBindResult::Unavailable;
        }
        if (api.set1_host(ssl, host.c_str()) != 1) {
            set_err(detail, "tls host bind: SSL_set1_host failed");
            return HostBindResult::Failed;
        }
        return HostBindResult::Ok;
    }
    if (!api.get0_param || !api.param_set1_ip_asc) {
        set_err(detail, "tls host bind: X509_VERIFY_PARAM_set1_ip_asc unavailable");
        return HostBindResult::Unavailable;
    }
    void* param = api.get0_param(ssl);
    if (!param) {
        set_err(detail, "tls host bind: SSL_get0_param returned null");
        return HostBindResult::Failed;
    }
    std::string ip = host;
    if (ip.size() >= 2 && ip.front() == '[' && ip.back() == ']') {
        ip = ip.substr(1, ip.size() - 2);
    }
    if (api.param_set1_ip_asc(param, ip.c_str()) != 1) {
        set_err(detail, "tls host bind: X509_VERIFY_PARAM_set1_ip_asc failed");
        return HostBindResult::Failed;
    }
    return HostBindResult::Ok;
}

namespace {

bool read_cert_file(const std::string& path, std::string* out) {
    FILE* file = std::fopen(path.c_str(), "rb");
    if (!file) return false;
    char buffer[8192];
    out->clear();
    size_t got = 0;
    while ((got = std::fread(buffer, 1, sizeof(buffer), file)) > 0) {
        out->append(buffer, got);
        if (out->size() > 64 * 1024) {  // a CA certificate is far smaller
            std::fclose(file);
            return false;
        }
    }
    const bool ok = std::ferror(file) == 0 && !out->empty();
    std::fclose(file);
    return ok;
}

bool is_regular_file(const std::string& path) {
    struct stat info {};
    if (::stat(path.c_str(), &info) != 0) return false;
    return (info.st_mode & S_IFMT) == S_IFREG;
}

}  // namespace

bool load_trust_anchors(const TrustAnchorApi& api, const std::vector<std::string>& dirs,
                        TrustAnchorStats* out, void** store_out) {
    if (!out) return false;
    *out = TrustAnchorStats{};
    if (store_out) *store_out = nullptr;
    if (!api.store_new || !api.store_add_cert || !api.bio_new_mem_buf || !api.bio_free ||
        !api.pem_read_bio_x509 || !api.x509_free) {
        out->detail = "anchor api incomplete";
        return false;
    }
    void* store = api.store_new();
    if (!store) {
        out->detail = "store_new failed";
        return false;
    }
    int total_skipped = 0;
    for (const std::string& dir : dirs) {
        DIR* handle = opendir(dir.c_str());
        if (!handle) continue;
        int loaded = 0;
        int skipped = 0;
        while (dirent* entry = readdir(handle)) {
            if (entry->d_name[0] == '.') continue;  // '.'/'..' and hidden files
            const std::string path = dir + "/" + entry->d_name;
            if (!is_regular_file(path)) continue;
            std::string pem;
            if (!read_cert_file(path, &pem)) {
                ++skipped;
                continue;
            }
            void* bio = api.bio_new_mem_buf(pem.data(), static_cast<int>(pem.size()));
            if (!bio) {
                ++skipped;
                continue;
            }
            void* cert = api.pem_read_bio_x509(bio, nullptr, nullptr, nullptr);
            api.bio_free(bio);
            if (!cert) {
                ++skipped;
                continue;
            }
            const int added = api.store_add_cert(store, cert);
            api.x509_free(cert);
            if (added == 1) {
                ++loaded;
            } else {
                ++skipped;  // duplicate or rejected certificate
            }
        }
        closedir(handle);
        total_skipped += skipped;
        if (loaded > 0) {
            out->store_ready = true;
            out->loaded = loaded;
            out->skipped = total_skipped;
            out->source = dir;
            if (store_out) *store_out = store;
            return true;
        }
    }
    if (api.store_load_locations) {
        for (const std::string& dir : dirs) {
            if (api.store_load_locations(store, nullptr, dir.c_str()) == 1) {
                out->store_ready = true;
                out->loaded = -1;  // hashed-directory API does not report a count
                out->skipped = total_skipped;
                out->source = dir;
                out->detail = "loaded via X509_STORE_load_locations";
                if (store_out) *store_out = store;
                return true;
            }
        }
    }
    if (api.store_free) api.store_free(store);
    out->skipped = total_skipped;
    out->detail = "no system CA anchors";
    return false;
}

std::string x509_verify_error_text(long code) {
    const char* name = nullptr;
    switch (code) {
        case 0: name = "X509_V_OK"; break;
        case 2: name = "X509_V_ERR_UNABLE_TO_GET_ISSUER_CERT"; break;
        case 7: name = "X509_V_ERR_CERT_SIGNATURE_FAILURE"; break;
        case 9: name = "X509_V_ERR_CERT_NOT_YET_VALID"; break;
        case 10: name = "X509_V_ERR_CERT_HAS_EXPIRED"; break;
        case 18: name = "X509_V_ERR_DEPTH_ZERO_SELF_SIGNED_CERT"; break;
        case 19: name = "X509_V_ERR_SELF_SIGNED_CERT_IN_CHAIN"; break;
        case 20: name = "X509_V_ERR_UNABLE_TO_GET_ISSUER_CERT_LOCALLY"; break;
        case 21: name = "X509_V_ERR_UNABLE_TO_VERIFY_LEAF_SIGNATURE"; break;
        case 23: name = "X509_V_ERR_CERT_REVOKED"; break;
        case 27: name = "X509_V_ERR_CERT_UNTRUSTED"; break;
        case 28: name = "X509_V_ERR_CERT_REJECTED"; break;
        case 62: name = "X509_V_ERR_HOSTNAME_MISMATCH"; break;
        case 63: name = "X509_V_ERR_EMAIL_MISMATCH"; break;
        case 64: name = "X509_V_ERR_IP_ADDRESS_MISMATCH"; break;
        case 66: name = "X509_V_ERR_EE_KEY_TOO_SMALL"; break;
        default: name = "X509_V_ERR_UNKNOWN"; break;
    }
    return std::to_string(code) + " " + name;
}

std::string format_trust_stats(const TrustAnchorStats& stats) {
    std::string line = "tls_ca ok=" + std::string(stats.store_ready ? "1" : "0");
    line += " source=" + (stats.source.empty() ? std::string("none") : stats.source);
    line += " ca_loaded=" +
            (stats.loaded < 0 ? std::string("unknown") : std::to_string(stats.loaded));
    line += " ca_skipped=" + std::to_string(stats.skipped);
    if (!stats.detail.empty()) line += " detail=" + stats.detail;
    return line;
}

// ---------------------------------------------------------------------------
// URL and encoding

namespace {

int parse_port(const std::string& text, bool* ok) {
    *ok = false;
    if (text.empty() || text.size() > 5) return 0;
    int value = 0;
    for (char c : text) {
        if (c < '0' || c > '9') return 0;
        value = value * 10 + (c - '0');
    }
    if (value < 1 || value > 65535) return 0;
    *ok = true;
    return value;
}

}  // namespace

std::string percent_decode(const std::string& text) {
    std::string out;
    out.reserve(text.size());
    for (size_t i = 0; i < text.size(); ++i) {
        if (text[i] == '%' && i + 2 < text.size()) {
            const int hi = hex_value(text[i + 1]);
            const int lo = hex_value(text[i + 2]);
            if (hi >= 0 && lo >= 0) {
                out.push_back(static_cast<char>((hi << 4) | lo));
                i += 2;
                continue;
            }
        }
        out.push_back(text[i]);
    }
    return out;
}

bool parse_url(const std::string& text, Url* out, std::string* err) {
    if (!out) return false;
    Url url;
    std::string input = trim(text);
    const size_t hash = input.find('#');
    if (hash != std::string::npos) input.resize(hash);
    const size_t scheme_end = input.find("://");
    if (scheme_end == std::string::npos) {
        set_err(err, "missing scheme");
        return false;
    }
    url.scheme = lower(input.substr(0, scheme_end));
    if (url.scheme != "http" && url.scheme != "https") {
        set_err(err, "unsupported scheme");
        return false;
    }
    const size_t authority_begin = scheme_end + 3;
    const size_t authority_end = input.find_first_of("/?", authority_begin);
    std::string authority = input.substr(
            authority_begin, authority_end == std::string::npos ? std::string::npos
                                                               : authority_end - authority_begin);
    const std::string rest = authority_end == std::string::npos ? "" : input.substr(authority_end);

    const size_t at = authority.rfind('@');
    if (at != std::string::npos) {
        const std::string userinfo = authority.substr(0, at);
        authority = authority.substr(at + 1);
        url.has_userinfo = true;
        const size_t colon = userinfo.find(':');
        if (colon == std::string::npos) {
            url.user = percent_decode(userinfo);
        } else {
            url.user = percent_decode(userinfo.substr(0, colon));
            url.pass = percent_decode(userinfo.substr(colon + 1));
        }
    }

    std::string host;
    int port = 0;
    if (!authority.empty() && authority.front() == '[') {
        const size_t close = authority.find(']');
        if (close == std::string::npos) {
            set_err(err, "bad ipv6 literal");
            return false;
        }
        host = authority.substr(1, close - 1);
        const std::string after = authority.substr(close + 1);
        if (!after.empty()) {
            if (after.front() != ':') {
                set_err(err, "bad authority");
                return false;
            }
            bool ok = false;
            port = parse_port(after.substr(1), &ok);
            if (!ok) {
                set_err(err, "bad port");
                return false;
            }
        }
    } else {
        const size_t colon = authority.rfind(':');
        if (colon != std::string::npos && authority.find(':') == colon) {
            host = authority.substr(0, colon);
            bool ok = false;
            port = parse_port(authority.substr(colon + 1), &ok);
            if (!ok) {
                set_err(err, "bad port");
                return false;
            }
        } else if (colon != std::string::npos) {
            set_err(err, "ipv6 literal must be bracketed");
            return false;
        } else {
            host = authority;
        }
    }
    if (host.empty()) {
        set_err(err, "missing host");
        return false;
    }
    url.host = lower(host);
    url.port = port == 0 ? url.default_port() : port;

    std::string path = "/";
    std::string query;
    if (!rest.empty()) {
        if (rest.front() == '?') {
            query = rest.substr(1);
        } else {
            const size_t q = rest.find('?');
            path = rest.substr(0, q);
            if (q != std::string::npos) query = rest.substr(q + 1);
        }
    }
    url.path = path.empty() ? "/" : path;
    url.query = query;
    *out = std::move(url);
    return true;
}

std::string Url::host_header() const {
    std::string out;
    if (host.find(':') != std::string::npos) {
        out = "[" + host + "]";
    } else {
        out = host;
    }
    if (port != default_port()) out += ":" + std::to_string(port);
    return out;
}

std::string Url::target() const {
    std::string out = path.empty() ? "/" : path;
    if (!query.empty()) out += "?" + query;
    return out;
}

std::string normalize_root(const std::string& root) {
    std::string out;
    bool last_slash = false;
    for (char c : root) {
        if (c == '/') {
            if (!last_slash) {
                out.push_back('/');
                last_slash = true;
            }
        } else {
            out.push_back(c);
            last_slash = false;
        }
    }
    if (out.empty() || out.front() != '/') out.insert(out.begin(), '/');
    while (out.size() > 1 && out.back() == '/') out.pop_back();
    return out;
}

std::string path_basename(const std::string& path) {
    size_t end = path.size();
    while (end > 0) {
        const char c = path[end - 1];
        if (c != '/' && c != '\\' && c != ' ' && c != '\t') break;
        --end;
    }
    size_t start = end;
    while (start > 0) {
        const char c = path[start - 1];
        if (c == '/' || c == '\\') break;
        --start;
    }
    std::string out;
    out.reserve(end - start);
    for (size_t i = start; i < end; ++i) {
        const unsigned char c = static_cast<unsigned char>(path[i]);
        // Strip control bytes (0x00-0x1f, 0x7f): a raw newline or tab must never
        // reach the JSON payload. Quotes/backslashes are left to append_json_string.
        if (c < 0x20 || c == 0x7f) continue;
        out.push_back(static_cast<char>(c));
    }
    // "." and ".." are components, never file names.
    if (out == "." || out == "..") return {};
    if (out.size() > kBasenameMaxBytes) {
        // Cut at the last complete UTF-8 sequence that fits, so the name (which
        // the App renders and the JSON encoder copies byte-for-byte) is always
        // valid UTF-8 and never exceeds the cap.
        size_t cut = 0;
        while (cut < out.size() && cut < kBasenameMaxBytes) {
            const unsigned char lead = static_cast<unsigned char>(out[cut]);
            size_t need = 1;
            if ((lead & 0xe0) == 0xc0) {
                need = 2;
            } else if ((lead & 0xf0) == 0xe0) {
                need = 3;
            } else if ((lead & 0xf8) == 0xf0) {
                need = 4;
            } else if ((lead & 0xc0) == 0x80) {
                break;  // stray continuation byte: stop before it
            }
            if (cut + need > out.size() || cut + need > kBasenameMaxBytes) break;
            cut += need;
        }
        out.resize(cut);
    }
    return out;
}

std::string encode_segment(const std::string& text) {
    static const char* kHex = "0123456789ABCDEF";
    std::string out;
    out.reserve(text.size() + 8);
    for (unsigned char c : text) {
        if (is_unreserved(c)) {
            out.push_back(static_cast<char>(c));
        } else {
            out.push_back('%');
            out.push_back(kHex[c >> 4]);
            out.push_back(kHex[c & 0x0f]);
        }
    }
    return out;
}

std::string encode_path(const std::string& path) {
    std::string out;
    out.reserve(path.size() + 8);
    size_t start = 0;
    while (start <= path.size()) {
        const size_t slash = path.find('/', start);
        const std::string segment =
                path.substr(start, slash == std::string::npos ? std::string::npos : slash - start);
        out += encode_segment(segment);
        if (slash == std::string::npos) break;
        out.push_back('/');
        start = slash + 1;
    }
    return out;
}

bool join_media_path(const std::string& root, const std::string& rel, std::string* out,
                     std::string* err) {
    if (rel.empty()) {
        set_err(err, "empty relative path");
        return false;
    }
    if (rel.front() == '/') {
        set_err(err, "absolute media path");
        return false;
    }
    const std::string root_normalized = normalize_root(root);
    std::string encoded;
    size_t start = 0;
    while (true) {
        const size_t slash = rel.find('/', start);
        const std::string segment =
                rel.substr(start, slash == std::string::npos ? std::string::npos : slash - start);
        if (segment.empty() || segment == "." || segment == "..") {
            set_err(err, "bad path segment");
            return false;
        }
        if (!encoded.empty()) encoded.push_back('/');
        encoded += encode_segment(segment);
        if (slash == std::string::npos) break;
        start = slash + 1;
    }
    *out = root_normalized == "/" ? "/" + encoded : root_normalized + "/" + encoded;
    return true;
}

std::string base64_encode(const std::string& data) {
    static const char* kTable = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    out.reserve((data.size() + 2) / 3 * 4);
    size_t i = 0;
    while (i + 2 < data.size()) {
        const unsigned int v = (static_cast<unsigned char>(data[i]) << 16) |
                               (static_cast<unsigned char>(data[i + 1]) << 8) |
                               static_cast<unsigned char>(data[i + 2]);
        out.push_back(kTable[(v >> 18) & 63]);
        out.push_back(kTable[(v >> 12) & 63]);
        out.push_back(kTable[(v >> 6) & 63]);
        out.push_back(kTable[v & 63]);
        i += 3;
    }
    const size_t left = data.size() - i;
    if (left == 1) {
        const unsigned int v = static_cast<unsigned char>(data[i]) << 16;
        out.push_back(kTable[(v >> 18) & 63]);
        out.push_back(kTable[(v >> 12) & 63]);
        out += "==";
    } else if (left == 2) {
        const unsigned int v = (static_cast<unsigned char>(data[i]) << 16) |
                               (static_cast<unsigned char>(data[i + 1]) << 8);
        out.push_back(kTable[(v >> 18) & 63]);
        out.push_back(kTable[(v >> 12) & 63]);
        out.push_back(kTable[(v >> 6) & 63]);
        out.push_back('=');
    }
    return out;
}

std::string basic_auth_value(const std::string& user, const std::string& pass) {
    return "Basic " + base64_encode(user + ":" + pass);
}

std::string redact_url(const std::string& url) {
    const size_t scheme = url.find("://");
    const size_t authority_begin = scheme == std::string::npos ? 0 : scheme + 3;
    size_t authority_end = url.find_first_of("/?#", authority_begin);
    if (authority_end == std::string::npos) authority_end = url.size();
    const size_t at = url.rfind('@', authority_end);
    if (at == std::string::npos || at < authority_begin) {
        if (scheme == std::string::npos) {
            const size_t colon = url.find(':');
            if (colon != std::string::npos && url.find('/') == std::string::npos) {
                return url.substr(0, colon) + ":***";
            }
        }
        return url;
    }
    const size_t colon = url.find(':', authority_begin);
    if (colon == std::string::npos || colon > at) return url;
    return url.substr(0, colon) + ":***" + url.substr(at);
}

std::string mask_host(const std::string& host) {
    if (host.empty()) return "***";
    if (classify_host(host) != HostKind::Dns) {
        const size_t dot = host.find('.');
        if (dot == std::string::npos) return "***";
        return host.substr(0, dot) + ".***";
    }
    std::vector<std::string> labels;
    size_t start = 0;
    for (;;) {
        const size_t dot = host.find('.', start);
        labels.push_back(host.substr(start, dot == std::string::npos ? std::string::npos : dot - start));
        if (dot == std::string::npos) break;
        start = dot + 1;
    }
    std::string first = labels.front();
    if (first.size() > 3) first.resize(3);
    if (labels.size() <= 2) return first + "***";
    return first + "***." + labels[labels.size() - 2] + "." + labels.back();
}

// ---------------------------------------------------------------------------
// SHA-256

namespace {

constexpr uint32_t kSha256Init[8] = {0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
                                     0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u};

constexpr uint32_t kSha256K[64] = {
        0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u,
        0xab1c5ed5u, 0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu,
        0x9bdc06a7u, 0xc19bf174u, 0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu,
        0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau, 0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u,
        0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u, 0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu,
        0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u, 0xa2bfe8a1u, 0xa81a664bu,
        0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u, 0x19a4c116u,
        0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
        0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u,
        0xc67178f2u};

inline uint32_t rotr(uint32_t x, int n) { return (x >> n) | (x << (32 - n)); }

}  // namespace

Sha256::Sha256() { std::memcpy(state_, kSha256Init, sizeof(state_)); }

void Sha256::block(const unsigned char* p) {
    uint32_t w[64];
    for (int i = 0; i < 16; ++i) {
        w[i] = (static_cast<uint32_t>(p[i * 4]) << 24) | (static_cast<uint32_t>(p[i * 4 + 1]) << 16) |
               (static_cast<uint32_t>(p[i * 4 + 2]) << 8) | static_cast<uint32_t>(p[i * 4 + 3]);
    }
    for (int i = 16; i < 64; ++i) {
        const uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
        const uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    uint32_t a = state_[0], b = state_[1], c = state_[2], d = state_[3];
    uint32_t e = state_[4], f = state_[5], g = state_[6], h = state_[7];
    for (int i = 0; i < 64; ++i) {
        const uint32_t s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
        const uint32_t ch = (e & f) ^ (~e & g);
        const uint32_t t1 = h + s1 + ch + kSha256K[i] + w[i];
        const uint32_t s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
        const uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        const uint32_t t2 = s0 + maj;
        h = g;
        g = f;
        f = e;
        e = d + t1;
        d = c;
        c = b;
        b = a;
        a = t1 + t2;
    }
    state_[0] += a;
    state_[1] += b;
    state_[2] += c;
    state_[3] += d;
    state_[4] += e;
    state_[5] += f;
    state_[6] += g;
    state_[7] += h;
}

void Sha256::update(const void* data, size_t len) {
    if (finalized_ || len == 0) return;
    const unsigned char* p = static_cast<const unsigned char*>(data);
    bits_ += static_cast<uint64_t>(len) * 8;
    while (len > 0) {
        const size_t take = std::min(len, sizeof(buffer_) - used_);
        std::memcpy(buffer_ + used_, p, take);
        used_ += take;
        p += take;
        len -= take;
        if (used_ == sizeof(buffer_)) {
            block(buffer_);
            used_ = 0;
        }
    }
}

void Sha256::final(unsigned char out[32]) {
    if (!finalized_) {
        const uint64_t bits = bits_;
        unsigned char pad[72] = {0x80};
        size_t pad_len = (used_ < 56) ? (56 - used_) : (120 - used_);
        update(pad, pad_len);
        unsigned char length[8];
        for (int i = 0; i < 8; ++i) length[i] = static_cast<unsigned char>(bits >> (56 - 8 * i));
        update(length, 8);
        finalized_ = true;
    }
    for (int i = 0; i < 8; ++i) {
        out[i * 4] = static_cast<unsigned char>(state_[i] >> 24);
        out[i * 4 + 1] = static_cast<unsigned char>(state_[i] >> 16);
        out[i * 4 + 2] = static_cast<unsigned char>(state_[i] >> 8);
        out[i * 4 + 3] = static_cast<unsigned char>(state_[i]);
    }
}

std::string Sha256::hex() {
    unsigned char digest[32];
    final(digest);
    static const char* kHex = "0123456789abcdef";
    std::string out;
    out.reserve(64);
    for (unsigned char c : digest) {
        out.push_back(kHex[c >> 4]);
        out.push_back(kHex[c & 0x0f]);
    }
    return out;
}

std::string Sha256::hex_of(const void* data, size_t len) {
    Sha256 hash;
    hash.update(data, len);
    return hash.hex();
}

bool sha256_fd(int fd, int64_t size, std::string* hex, std::atomic<bool>* cancel, Error* err,
               std::string* detail) {
    if (fd < 0 || size < 0) {
        if (err) *err = Error::LocalIo;
        set_err(detail, "bad fd or size");
        return false;
    }
    if (file_seek_start(fd) < 0) {
        if (err) *err = Error::LocalIo;
        set_err(detail, "lseek failed");
        return false;
    }
    Sha256 hash;
    std::vector<unsigned char> buffer(64 * 1024);
    int64_t remaining = size;
    while (remaining > 0) {
        if (cancel && cancel->load()) {
            if (err) *err = Error::Cancelled;
            set_err(detail, "cancelled");
            return false;
        }
        const size_t want = static_cast<size_t>(std::min<int64_t>(remaining, buffer.size()));
        const int64_t n = file_read(fd, buffer.data(), want);
        if (n <= 0) {
            if (err) *err = Error::LocalIo;
            set_err(detail, "short read");
            return false;
        }
        hash.update(buffer.data(), static_cast<size_t>(n));
        remaining -= n;
    }
    if (hex) *hex = hash.hex();
    return true;
}

// ---------------------------------------------------------------------------
// HTTP/1.1

namespace {

std::string header_value(const std::vector<std::pair<std::string, std::string>>& headers,
                         const std::string& name) {
    for (const auto& h : headers) {
        if (iequals(h.first, name)) return h.second;
    }
    return {};
}

std::vector<std::string> header_values(
        const std::vector<std::pair<std::string, std::string>>& headers, const std::string& name) {
    std::vector<std::string> out;
    for (const auto& h : headers) {
        if (iequals(h.first, name)) out.push_back(h.second);
    }
    return out;
}

bool parse_int64(const std::string& text, int64_t* out) {
    if (text.empty() || text.size() > 19) return false;
    int64_t value = 0;
    for (char c : text) {
        if (c < '0' || c > '9') return false;
        value = value * 10 + (c - '0');
    }
    *out = value;
    return true;
}

int64_t parse_hex64(const std::string& text) {
    if (text.empty() || text.size() > 16) return -1;
    int64_t value = 0;
    for (char c : text) {
        const int v = hex_value(c);
        if (v < 0) return -1;
        value = value * 16 + v;
    }
    return value;
}

// Buffered body reader. The head is parsed from a larger read buffer (t2:
// reading a head one byte per recv made every response cost hundreds of
// syscalls and defeated connection reuse), so a Reader may start with bytes
// that were already pulled past the head.
class Reader {
  public:
    Reader(Transport* transport, const Options& options, std::string* pending = nullptr)
        : transport_(transport), options_(options) {
        if (pending && !pending->empty()) buffer_.swap(*pending);
    }

    // 1 = data appended, 0 = EOF, -1 = error (err set).
    int pull(Error* err, std::string* detail) {
        if (options_.cancel && options_.cancel->load()) {
            *err = Error::Cancelled;
            set_err(detail, "cancelled");
            return -1;
        }
        char chunk[128 * 1024];
        const int n = transport_->read_some(chunk, sizeof(chunk),
                                            static_cast<int>(options_.io_timeout_ms), detail);
        if (n > 0) {
            buffer_.append(chunk, static_cast<size_t>(n));
            return 1;
        }
        if (n == 0) return 0;
        *err = n == -2 ? Error::Timeout : Error::RecvFailed;
        return -1;
    }

    bool read_exact(size_t count, std::string* out, Error* err, std::string* detail) {
        while (buffer_.size() < count) {
            const int r = pull(err, detail);
            if (r <= 0) {
                if (r == 0) {
                    *err = Error::RecvFailed;
                    set_err(detail, "unexpected eof");
                }
                return false;
            }
        }
        out->append(buffer_.data(), count);
        buffer_.erase(0, count);
        return true;
    }

    // Moves at most max buffered bytes into *out, pulling once when the buffer is
    // empty. 1 = bytes produced, 0 = EOF, -1 = error. Used by the streaming GET
    // sink, which must never buffer a whole file.
    int drain(size_t max, std::string* out, Error* err, std::string* detail) {
        if (buffer_.empty()) {
            const int r = pull(err, detail);
            if (r <= 0) return r;
        }
        const size_t take = max < buffer_.size() ? max : buffer_.size();
        out->append(buffer_.data(), take);
        buffer_.erase(0, take);
        return 1;
    }

    bool read_until_close(size_t max_bytes, std::string* out, Error* err, std::string* detail) {
        for (;;) {
            if (!buffer_.empty()) {
                if (out->size() + buffer_.size() > max_bytes) {
                    *err = Error::BodyTooLarge;
                    set_err(detail, "response body too large");
                    return false;
                }
                out->append(buffer_);
                buffer_.clear();
            }
            const int r = pull(err, detail);
            if (r == 0) return true;
            if (r < 0) return false;
        }
    }

    // Bytes pulled past the end of the framed body: for a keep-alive connection
    // these must be empty, otherwise the connection is closed instead of pooled.
    std::string take_leftover() { return std::move(buffer_); }
    bool buffer_empty() const { return buffer_.empty(); }

    bool read_line(size_t max_bytes, std::string* out, Error* err, std::string* detail) {
        out->clear();
        for (;;) {
            const size_t pos = buffer_.find('\n');
            if (pos != std::string::npos) {
                *out = buffer_.substr(0, pos);
                buffer_.erase(0, pos + 1);
                if (!out->empty() && out->back() == '\r') out->pop_back();
                if (out->size() > max_bytes) {
                    *err = Error::HeaderTooLarge;
                    set_err(detail, "line too long");
                    return false;
                }
                return true;
            }
            if (buffer_.size() > max_bytes) {
                *err = Error::HeaderTooLarge;
                set_err(detail, "line too long");
                return false;
            }
            const int r = pull(err, detail);
            if (r <= 0) {
                if (r == 0) {
                    *err = Error::RecvFailed;
                    set_err(detail, "unexpected eof");
                }
                return false;
            }
        }
    }

  private:
    Transport* transport_;
    const Options& options_;
    std::string buffer_;
};

bool parse_head(const std::string& raw, const Options& options, ResponseHead* out, Error* err,
                std::string* detail) {
    if (raw.size() > options.max_header_bytes) {
        *err = Error::HeaderTooLarge;
        set_err(detail, "response head too large");
        return false;
    }
    std::string normalized = raw;
    std::string clean;
    clean.reserve(normalized.size());
    for (size_t i = 0; i < normalized.size(); ++i) {
        if (normalized[i] == '\r' && i + 1 < normalized.size() && normalized[i + 1] == '\n') {
            clean.push_back('\n');
            ++i;
        } else {
            clean.push_back(normalized[i]);
        }
    }
    const size_t first_end = clean.find('\n');
    if (first_end == std::string::npos) {
        *err = Error::BadResponse;
        set_err(detail, "missing status line");
        return false;
    }
    const std::string status_line = clean.substr(0, first_end);
    if (status_line.rfind("HTTP/", 0) != 0) {
        *err = Error::BadResponse;
        set_err(detail, "bad status line");
        return false;
    }
    const size_t space = status_line.find(' ');
    if (space == std::string::npos || space + 3 >= status_line.size()) {
        *err = Error::BadResponse;
        set_err(detail, "bad status line");
        return false;
    }
    const std::string code = status_line.substr(space + 1, 3);
    if (code.size() != 3 || code[0] < '1' || code[0] > '5' || code[1] < '0' || code[1] > '9' ||
        code[2] < '0' || code[2] > '9') {
        *err = Error::BadResponse;
        set_err(detail, "bad status code");
        return false;
    }
    ResponseHead head;
    head.status = (code[0] - '0') * 100 + (code[1] - '0') * 10 + (code[2] - '0');
    head.http10 = status_line.compare(0, 8, "HTTP/1.0") == 0;
    if (status_line.size() > space + 4) head.reason = status_line.substr(space + 4);

    size_t pos = first_end + 1;
    while (pos < clean.size()) {
        const size_t line_end = clean.find('\n', pos);
        const std::string line =
                clean.substr(pos, line_end == std::string::npos ? std::string::npos : line_end - pos);
        if (line.empty()) break;
        if ((line.front() == ' ' || line.front() == '\t') && !head.headers.empty()) {
            head.headers.back().second += " " + trim(line);
        } else {
            const size_t colon = line.find(':');
            if (colon == std::string::npos) {
                *err = Error::BadResponse;
                set_err(detail, "bad header line");
                return false;
            }
            head.headers.emplace_back(trim(line.substr(0, colon)), trim(line.substr(colon + 1)));
        }
        if (line_end == std::string::npos) break;
        pos = line_end + 1;
    }
    *out = std::move(head);
    return true;
}

}  // namespace

std::string ResponseHead::header(const std::string& name) const {
    return header_value(headers, name);
}

std::vector<std::string> ResponseHead::header_all(const std::string& name) const {
    return header_values(headers, name);
}

std::string build_request_head(const Request& request) {
    const std::string user_agent =
            request.user_agent.empty() ? "mgs-engine/1" : request.user_agent;
    std::string out;
    out.reserve(256);
    out += request.method;
    out += ' ';
    out += request.url.target();
    out += " HTTP/1.1\r\nHost: ";
    out += request.url.host_header();
    out += "\r\nUser-Agent: ";
    out += user_agent;
    out += "\r\n";
    if (!request.auth.empty()) {
        out += "Authorization: ";
        out += request.auth;
        out += "\r\n";
    }
    for (const auto& header : request.headers) {
        out += header.first;
        out += ": ";
        out += header.second;
        out += "\r\n";
    }
    if (request.body_fd >= 0) {
        out += "Content-Length: " + std::to_string(request.body_size) + "\r\n";
    } else if (request.body_len > 0) {
        out += "Content-Length: " + std::to_string(request.body_len) + "\r\n";
    }
    if (request.expect_continue) out += "Expect: 100-continue\r\n";
    // t2: HTTP/1.1 persistent connections. The transport pool reuses the socket
    // for the next request on the same (scheme, host, port, auth) when the
    // response was framed and did not ask to close.
    out += "Connection: keep-alive\r\n\r\n";
    return out;
}

namespace {

// Reads one response head into *pending (which keeps any bytes pulled past the
// terminator for the body reader / next pooled request). timeout_ms < 0 falls
// back to options.io_timeout_ms; callers pass a copy of Options whose
// io_timeout_ms carries the bucket-specific deadline.
bool read_head_buffered(Transport* transport, const Options& options, std::string* pending,
                        ResponseHead* out, Error* err, std::string* detail, int timeout_ms) {
    if (!transport || !out || !pending) return false;
    const int timeout = timeout_ms < 0 ? static_cast<int>(options.io_timeout_ms) : timeout_ms;
    size_t scanned = 0;
    for (;;) {
        const size_t from = scanned > 3 ? scanned - 3 : 0;
        const size_t crlf = pending->find("\r\n\r\n", from);
        const size_t lf = pending->find("\n\n", from);
        size_t end = std::string::npos;
        if (crlf != std::string::npos && (lf == std::string::npos || crlf < lf)) {
            end = crlf + 4;
        } else if (lf != std::string::npos) {
            end = lf + 2;
        }
        if (end != std::string::npos) {
            const std::string raw = pending->substr(0, end);
            pending->erase(0, end);
            return parse_head(raw, options, out, err, detail);
        }
        if (pending->size() > options.max_header_bytes) {
            *err = Error::HeaderTooLarge;
            set_err(detail, "response head too large");
            return false;
        }
        if (options.cancel && options.cancel->load()) {
            *err = Error::Cancelled;
            set_err(detail, "cancelled");
            return false;
        }
        scanned = pending->size();
        char chunk[8192];
        size_t want = sizeof(chunk);
        const size_t room = options.max_header_bytes + 1 - pending->size();
        if (want > room) want = room;
        if (want == 0) {
            *err = Error::HeaderTooLarge;
            set_err(detail, "response head too large");
            return false;
        }
        std::string read_detail;
        const int n = transport->read_some(chunk, want, timeout, &read_detail);
        if (n == -2) {
            *err = Error::Timeout;
            if (detail) *detail = read_detail.empty() ? "read timeout" : read_detail;
            return false;
        }
        if (n <= 0) {
            *err = Error::RecvFailed;
            if (detail) *detail = (n == 0 && read_detail.empty()) ? "unexpected eof" : read_detail;
            return false;
        }
        pending->append(chunk, static_cast<size_t>(n));
    }
}

bool read_chunked(Reader& reader, const Options& options, Result* out) {
    for (;;) {
        std::string line;
        if (!reader.read_line(1024, &line, &out->error, &out->detail)) return false;
        const size_t semicolon = line.find(';');
        const std::string hex = trim(semicolon == std::string::npos ? line : line.substr(0, semicolon));
        const int64_t size = parse_hex64(hex);
        if (size < 0) {
            out->error = Error::BadResponse;
            set_err(&out->detail, "bad chunk size");
            return false;
        }
        if (size == 0) {
            for (;;) {
                std::string trailer;
                if (!reader.read_line(1024, &trailer, &out->error, &out->detail)) return false;
                if (trailer.empty()) return true;
            }
        }
        if (out->body.size() + static_cast<size_t>(size) > options.max_body_bytes) {
            out->error = Error::BodyTooLarge;
            set_err(&out->detail, "response body too large");
            return false;
        }
        if (!reader.read_exact(static_cast<size_t>(size), &out->body, &out->error, &out->detail)) {
            return false;
        }
        std::string crlf;
        if (!reader.read_exact(2, &crlf, &out->error, &out->detail)) return false;
        if (crlf != "\r\n") {
            out->error = Error::BadResponse;
            set_err(&out->detail, "bad chunk terminator");
            return false;
        }
    }
}

}  // namespace

namespace {

// Reads the body for an already-parsed head. *pending holds bytes pulled ahead
// by the head reader (and receives the leftover on success). *reusable is set
// only when the body was explicitly framed (Content-Length/chunked/no-body) and
// exactly consumed, i.e. the connection may serve another request.
// HTTP/1.1 keeps a connection alive unless the response says "Connection:
// close"; HTTP/1.0 closes unless it explicitly opts in with keep-alive. A
// server-closed socket that we wrongly pool poisons the next request on it.
bool response_allows_keepalive(const ResponseHead& head) {
    const std::string connection = lower(head.header("Connection"));
    if (connection.find("close") != std::string::npos) return false;
    if (head.http10) return connection.find("keep-alive") != std::string::npos;
    return true;
}

bool read_body_buffered(Transport* transport, const Options& options, bool no_body, Result* out,
                        std::string* pending, bool* reusable) {
    if (reusable) *reusable = false;
    if (!transport || !out || !pending) return false;
    out->body.clear();
    // HEAD never has a body, whatever Content-Length advertises: reading it
    // would block until the peer closes (or until io_timeout) because the
    // bytes are simply not on the wire (t24 F1).
    if (no_body || out->status == 204 || out->status == 304 || out->status < 200) {
        if (reusable) *reusable = pending->empty() && response_allows_keepalive(out->head);
        return true;
    }

    Reader reader(transport, options, pending);
    const std::string transfer_encoding = lower(out->head.header("Transfer-Encoding"));
    bool ok = false;
    bool close_framed = false;
    if (transfer_encoding.find("chunked") != std::string::npos) {
        ok = read_chunked(reader, options, out);
    } else {
        const std::string content_length = out->head.header("Content-Length");
        if (!content_length.empty()) {
            int64_t length = 0;
            if (!parse_int64(trim(content_length), &length)) {
                out->error = Error::BadResponse;
                set_err(&out->detail, "bad content-length");
                return false;
            }
            if (static_cast<size_t>(length) > options.max_body_bytes) {
                out->error = Error::BodyTooLarge;
                set_err(&out->detail, "response body too large");
                return false;
            }
            ok = reader.read_exact(static_cast<size_t>(length), &out->body, &out->error,
                                   &out->detail);
        } else {
            // Connection-close framing: the stream ends only when the peer
            // closes, so the connection can never be pooled.
            close_framed = true;
            ok = reader.read_until_close(options.max_body_bytes, &out->body, &out->error,
                                         &out->detail);
        }
    }
    if (ok) {
        *pending = reader.take_leftover();
        if (reusable) {
            *reusable = !close_framed && pending->empty() &&
                        response_allows_keepalive(out->head);
        }
    }
    return ok;
}

bool read_response_buffered(Transport* transport, const Options& options, bool no_body, Result* out,
                            std::string* pending, bool* reusable) {
    if (reusable) *reusable = false;
    if (!transport || !out || !pending) return false;
    for (int i = 0; i < 8; ++i) {
        ResponseHead head;
        Error err = Error::Ok;
        std::string detail;
        if (!read_head_buffered(transport, options, pending, &head, &err, &detail, -1)) {
            out->error = err;
            out->detail = detail;
            return false;
        }
        if (head.status >= 100 && head.status < 200) continue;
        out->head = std::move(head);
        out->status = out->head.status;
        out->error = Error::Ok;
        return read_body_buffered(transport, options, no_body, out, pending, reusable);
    }
    out->error = Error::BadResponse;
    set_err(&out->detail, "too many interim responses");
    return false;
}

}  // namespace

bool read_head(Transport* transport, const Options& options, ResponseHead* out, Error* err,
               std::string* detail, int timeout_ms) {
    std::string pending;
    return read_head_buffered(transport, options, &pending, out, err, detail, timeout_ms);
}

bool read_body(Transport* transport, const Options& options, bool no_body, Result* out) {
    std::string pending;
    return read_body_buffered(transport, options, no_body, out, &pending, nullptr);
}

bool read_response(Transport* transport, const Options& options, bool no_body, Result* out) {
    std::string pending;
    return read_response_buffered(transport, options, no_body, out, &pending, nullptr);
}

// ---------------------------------------------------------------------------
// Redirects

bool redirect_target(const Url& from, int status, const std::string& location, Url* out,
                     Error* err, std::string* detail, bool allow_cross_host,
                     std::string* target_host) {
    if (status != 301 && status != 302 && status != 307) {
        *err = Error::HttpStatus;
        set_err(detail, "not a redirect status");
        return false;
    }
    const std::string loc = trim(location);
    if (loc.empty()) {
        *err = Error::BadResponse;
        set_err(detail, "empty location");
        return false;
    }
    Url next;
    if (loc.find("://") != std::string::npos) {
        std::string parse_error;
        if (!parse_url(loc, &next, &parse_error)) {
            *err = Error::InvalidUrl;
            set_err(detail, "bad redirect location");
            return false;
        }
    } else {
        next = from;
        if (loc.front() == '/') {
            const size_t q = loc.find('?');
            next.path = loc.substr(0, q);
            next.query = q == std::string::npos ? "" : loc.substr(q + 1);
        } else {
            const size_t q = loc.find('?');
            const std::string rel = loc.substr(0, q);
            const size_t slash = from.path.rfind('/');
            next.path = from.path.substr(0, slash + 1) + rel;
            next.query = q == std::string::npos ? "" : loc.substr(q + 1);
        }
    }
    const bool cross_host = !iequals(next.host, from.host) || next.port != from.port;
    if (cross_host) {
        if (target_host) *target_host = next.host;
        if (!allow_cross_host) {
            *err = Error::CrossHostRedirect;
            set_err(detail, "redirect to another host");
            return false;
        }
        // GET policy (M6 restore): a different origin is only followed when it
        // is https, and the credentials of the original origin never travel
        // with it. The signed query string (X-Amz-Signature) stays in the URL.
        if (!next.tls()) {
            *err = Error::InsecureRedirect;
            set_err(detail, "redirect to a non-https host");
            return false;
        }
        next.user.clear();
        next.pass.clear();
        next.has_userinfo = false;
        *out = std::move(next);
        return true;
    }
    if (from.tls() && !next.tls()) {
        *err = Error::CrossHostRedirect;
        set_err(detail, "https to http redirect refused");
        return false;
    }
    if (!next.has_userinfo) {
        next.user = from.user;
        next.pass = from.pass;
        next.has_userinfo = from.has_userinfo;
    }
    *out = std::move(next);
    return true;
}

// ---------------------------------------------------------------------------
// Connecting

namespace {

#ifdef _WIN32
using socklen_type = int;
#else
using socklen_type = socklen_t;
#endif

bool connect_tcp(const Url& url, const Options& options, socket_t* out_fd, Error* err,
                  std::string* detail) {
    ensure_wsa();
    struct addrinfo* addresses = nullptr;
    int gai_rc = 0;
    bool from_cache = false;
    // Resolution order (see resolve_for_connect): TTL cache -> system resolve
    // with retries and the AF_INET fallback -> native UDP A query. One resolve
    // is not enough on a phone: the first probe after boot, or right after a
    // Wi-Fi/mobile switch, hits a resolver that is not ready yet, and MIUI's
    // gallery process can keep answering EAI_NODATA for minutes while packets
    // still flow.
    if (!resolve_for_connect(url, options, &addresses, &gai_rc, &from_cache) || !addresses) {
        *err = Error::ResolveFailed;
        // Short code only ("dns:again"): engine.log and /status explain the
        // failure without ever carrying the URL, the host or a credential.
        set_err(detail, ("dns:" + gai_code_name(gai_rc)).c_str());
        return false;
    }
    Error last_err = Error::Ok;
    std::string last_detail;
    auto attempt = [&](struct addrinfo* list) -> bool {
        const int64_t deadline = now_ms() + options.connect_timeout_ms;
        for (struct addrinfo* ai = list; ai; ai = ai->ai_next) {
            socket_t fd = socket(ai->ai_family, ai->ai_socktype, ai->ai_protocol);
            if (fd == kInvalidSocket) continue;
            set_nonblocking(fd, true);
            const int rc = ::connect(fd, ai->ai_addr, static_cast<socklen_type>(ai->ai_addrlen));
            if (rc != 0) {
                const int e = socket_error();
                if (!would_block(e)) {
                    close_socket(fd);
                    continue;
                }
                const int remaining = static_cast<int>(deadline - now_ms());
                if (remaining <= 0) {
                    close_socket(fd);
                    last_err = Error::Timeout;
                    last_detail = "connect timeout";
                    return false;
                }
                if (wait_fd(fd, true, remaining) <= 0) {
                    close_socket(fd);
                    continue;
                }
                int so_error = 0;
                socklen_type length = sizeof(so_error);
                if (getsockopt(fd, SOL_SOCKET, SO_ERROR, reinterpret_cast<char*>(&so_error),
                               &length) != 0 ||
                    so_error != 0) {
                    close_socket(fd);
                    continue;
                }
            }
            *out_fd = fd;
            return true;
        }
        return false;
    };
    bool connected = attempt(addresses);
    freeaddrinfo(addresses);
    bool resolve_failed = false;
    if (!connected && from_cache && last_err != Error::Timeout) {
        // A cached address can outlive the network it was learned on (Wi-Fi ->
        // mobile, VPN up/down). Drop it and look again, once, instead of
        // reporting an offline server: resolve_for_connect caches the fresh
        // answer.
        dns_cache_invalidate(url.host);
        addresses = nullptr;
        gai_rc = 0;
        if (resolve_for_connect(url, options, &addresses, &gai_rc, nullptr) && addresses) {
            connected = attempt(addresses);
        } else {
            resolve_failed = true;
            *err = Error::ResolveFailed;
            set_err(detail, ("dns:" + gai_code_name(gai_rc)).c_str());
        }
        if (addresses) freeaddrinfo(addresses);
    }
    if (!connected && !resolve_failed) {
        *err = last_err == Error::Ok ? Error::ConnectFailed : last_err;
        set_err(detail, last_detail.empty() ? "connect failed" : last_detail.c_str());
    }
    return connected;
}

bool wrap_tls(const Url& url, socket_t fd, const Options& options,
              std::unique_ptr<Transport>* out, Error* err, std::string* detail) {
#ifndef _WIN32
    TlsApi& api = tls_api();
    if (!api.loaded) {
        *err = Error::TlsUnavailable;
        set_err(detail, "tls unavailable");
        return false;
    }
    TrustState& trust = trust_state();
    if (!trust.store) {
        *err = Error::TlsUnavailable;
        set_err(detail, trust.stats.detail.empty() ? "no system CA anchors"
                                                   : trust.stats.detail.c_str());
        return false;
    }
    if (options.log) {
        static std::atomic<bool> logged{false};
        bool expected = false;
        if (logged.compare_exchange_strong(expected, true)) {
            options.log(format_trust_stats(trust.stats));
        }
    }
    void* ctx = api.ctx_new(api.client_method());
    if (!ctx) {
        *err = Error::TlsUnavailable;
        set_err(detail, "tls context failed");
        return false;
    }
    // Android has no /etc/ssl/certs: attach the explicitly loaded system store
    // instead of relying on SSL_CTX_set_default_verify_paths.
    if (!api.ctx_set1_verify_store) {
        api.ctx_free(ctx);
        *err = Error::TlsUnavailable;
        set_err(detail, "tls trust store attach failed");
        return false;
    }
    // BoringSSL's SSL_CTX_set1_verify_cert_store returns void (OpenSSL returns
    // int); the symbol is required at load time, so a missing one fails closed.
    api.ctx_set1_verify_store(ctx, trust.store);
    api.ctx_set_verify(ctx, kSslVerifyPeer, nullptr);
    void* ssl = api.ssl_new(ctx);
    if (!ssl) {
        api.ctx_free(ctx);
        *err = Error::TlsUnavailable;
        set_err(detail, "tls session failed");
        return false;
    }
    if (api.set_fd(ssl, static_cast<int>(fd)) != 1) {
        api.ssl_free(ssl);
        api.ctx_free(ctx);
        *err = Error::TlsHandshake;
        set_err(detail, "tls set_fd failed");
        return false;
    }
    // Bind the expected host before the handshake. PEER + verify_result only
    // prove the chain; without this any CA-signed certificate for another name
    // would pass, so every failure here aborts instead of continuing.
    const TlsHostBindApi bind_api{api.set1_host, api.get0_param, api.param_set1_ip_asc};
    std::string bind_detail;
    const HostBindResult bind_result = bind_expected_host(bind_api, ssl, url.host, &bind_detail);
    if (bind_result != HostBindResult::Ok) {
        api.ssl_free(ssl);
        api.ctx_free(ctx);
        *err = bind_result == HostBindResult::Unavailable ? Error::TlsUnavailable
                                                         : Error::TlsVerify;
        if (options.log) options.log("tls_verify stage=host_bind detail=" + bind_detail);
        set_err(detail, bind_detail.c_str());
        return false;
    }
    // SNI carries DNS names only (RFC 6066 forbids IP literals).
    if (classify_host(url.host) == HostKind::Dns) {
        if (api.set_sni) {
            api.set_sni(ssl, url.host.c_str());
        } else if (api.ctrl) {
            api.ctrl(ssl, 55 /* SSL_CTRL_SET_TLSEXT_HOSTNAME */, 0 /* TLSEXT_NAMETYPE_host_name */,
                     const_cast<char*>(url.host.c_str()));
        }
    }
    const int64_t deadline = now_ms() + options.connect_timeout_ms;
    for (;;) {
        const int rc = api.connect(ssl);
        if (rc == 1) break;
        const int e = api.get_error(ssl, rc);
        if (e == kSslErrorWantRead || e == kSslErrorWantWrite) {
            const int remaining = static_cast<int>(deadline - now_ms());
            if (remaining <= 0) {
                api.ssl_free(ssl);
                api.ctx_free(ctx);
                *err = Error::Timeout;
                set_err(detail, "tls handshake timeout");
                return false;
            }
            if (wait_fd(fd, e == kSslErrorWantWrite, remaining) <= 0) {
                api.ssl_free(ssl);
                api.ctx_free(ctx);
                *err = Error::Timeout;
                set_err(detail, "tls handshake timeout");
                return false;
            }
            continue;
        }
        const long verify = api.get_verify_result(ssl);
        api.ssl_free(ssl);
        api.ctx_free(ctx);
        if (verify != 0) {
            log_tls_verify(options, verify);
            *err = Error::TlsVerify;
            set_err(detail, x509_verify_error_text(verify).c_str());
        } else {
            *err = Error::TlsHandshake;
            set_err(detail, "tls handshake failed");
        }
        return false;
    }
    // The host binding above makes BoringSSL check the SAN/CN during the
    // handshake; a mismatch surfaces here as a non-OK verify result (the chain
    // and the host name are both folded into it, so no extra matcher is needed).
    const long verify = api.get_verify_result(ssl);
    if (verify != 0) {
        api.ssl_free(ssl);
        api.ctx_free(ctx);
        log_tls_verify(options, verify);
        *err = Error::TlsVerify;
        set_err(detail, x509_verify_error_text(verify).c_str());
        return false;
    }
    *out = std::make_unique<TlsTransport>(fd, ctx, ssl);
    return true;
#else
    (void)url;
    (void)fd;
    (void)options;
    (void)out;
    *err = Error::TlsUnavailable;
    set_err(detail, "tls unavailable");
    return false;
#endif
}

Error connect_transport(const Url& url, const Options& options,
                        std::unique_ptr<Transport>* out, std::string* detail) {
    if (options.transport_factory) {
        std::string factory_error;
        std::unique_ptr<Transport> injected = options.transport_factory(url, &factory_error);
        if (!injected) {
            set_err(detail, factory_error.empty() ? "transport factory failed"
                                                  : factory_error.c_str());
            return Error::ConnectFailed;
        }
        *out = std::move(injected);
        return Error::Ok;
    }
    if (url.tls() && !tls_available()) {
        set_err(detail, "tls unavailable");
        return Error::TlsUnavailable;
    }
    socket_t fd = kInvalidSocket;
    Error err = Error::Ok;
    if (!connect_tcp(url, options, &fd, &err, detail)) return err;
    if (!url.tls()) {
        *out = std::make_unique<SocketTransport>(fd);
        return Error::Ok;
    }
    if (!wrap_tls(url, fd, options, out, &err, detail)) {
        close_socket(fd);
        return err;
    }
    return Error::Ok;
}

// --- HTTP/1.1 connection pool (t2) -----------------------------------------
// A single upload used to open three TCP+TLS connections (HEAD, PUT, PROPFIND)
// because every request carried "Connection: close". The pool is keyed by
// scheme/host/port/Authorization so credentials are never shared across
// identities, hands each connection to exactly one request at a time, and is
// bypassed entirely when a test transport_factory is installed.
struct PooledTransport {
    std::unique_ptr<Transport> transport;
    std::string pending;
    int64_t idle_since_ms = 0;
};

struct TransportPoolState {
    std::mutex mu;
    std::unordered_map<std::string, std::vector<PooledTransport>> idle;
    int idle_count = 0;
};

TransportPoolState& transport_pool_state() {
    // Intentionally leaked: avoids static-destruction ordering against sockets
    // and the lazily loaded TLS library at process exit.
    static TransportPoolState* state = new TransportPoolState();
    return *state;
}

int64_t pool_now_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
                   std::chrono::steady_clock::now().time_since_epoch())
            .count();
}

std::string pool_key_for(const Url& url, const std::string& auth) {
    std::string key = url.scheme;
    key += '|';
    key += url.host;
    key += '|';
    key += std::to_string(url.port);
    key += '|';
    key += auth;
    return key;
}

void close_transports(std::vector<std::unique_ptr<Transport>>& list) {
    for (auto& transport : list) {
        if (transport) transport->close();
    }
    list.clear();
}

void prune_locked(TransportPoolState& state, const Options& options, int64_t now,
                  std::vector<std::unique_ptr<Transport>>* expired) {
    for (auto it = state.idle.begin(); it != state.idle.end();) {
        auto& list = it->second;
        for (size_t i = 0; i < list.size();) {
            if (options.keepalive_idle_ms > 0 &&
                now - list[i].idle_since_ms > options.keepalive_idle_ms) {
                if (expired) expired->push_back(std::move(list[i].transport));
                list.erase(list.begin() + static_cast<std::ptrdiff_t>(i));
                --state.idle_count;
            } else {
                ++i;
            }
        }
        if (list.empty()) it = state.idle.erase(it);
        else ++it;
    }
}

void clear_transport_pool() {
    TransportPoolState& state = transport_pool_state();
    std::vector<std::unique_ptr<Transport>> drop;
    {
        std::lock_guard<std::mutex> lock(state.mu);
        for (auto& entry : state.idle) {
            for (auto& pooled : entry.second) drop.push_back(std::move(pooled.transport));
        }
        state.idle.clear();
        state.idle_count = 0;
    }
    close_transports(drop);
}

bool acquire_pooled(const Url& url, const Options& options, const std::string& key,
                    std::unique_ptr<Transport>* out, std::string* pending) {
    (void)url;
    if (!options.keepalive || options.transport_factory || !out) return false;
    TransportPoolState& state = transport_pool_state();
    std::vector<std::unique_ptr<Transport>> expired;
    std::unique_ptr<Transport> picked;
    {
        std::lock_guard<std::mutex> lock(state.mu);
        prune_locked(state, options, pool_now_ms(), &expired);
        auto it = state.idle.find(key);
        if (it != state.idle.end() && !it->second.empty()) {
            PooledTransport pooled = std::move(it->second.back());
            it->second.pop_back();
            --state.idle_count;
            if (it->second.empty()) state.idle.erase(it);
            picked = std::move(pooled.transport);
            if (pending) *pending = std::move(pooled.pending);
        }
    }
    close_transports(expired);
    if (!picked) return false;
    *out = std::move(picked);
    return true;
}

void release_pooled(const std::string& key, const Options& options,
                    std::unique_ptr<Transport> transport, const std::string& pending,
                    bool reusable) {
    if (!transport) return;
    if (!reusable || !options.keepalive || options.transport_factory ||
        !pending.empty() || options.keepalive_max_idle <= 0) {
        transport->close();
        return;
    }
    TransportPoolState& state = transport_pool_state();
    std::vector<std::unique_ptr<Transport>> expired;
    std::unique_ptr<Transport> to_close;
    const int64_t now = pool_now_ms();
    {
        std::lock_guard<std::mutex> lock(state.mu);
        prune_locked(state, options, now, &expired);
        if (state.idle_count >= options.keepalive_max_idle) {
            to_close = std::move(transport);
        } else {
            PooledTransport pooled;
            pooled.transport = std::move(transport);
            pooled.pending = pending;
            pooled.idle_since_ms = now;
            state.idle[key].push_back(std::move(pooled));
            ++state.idle_count;
        }
    }
    close_transports(expired);
    if (to_close) to_close->close();
}

}  // namespace  // closes the transport helpers namespace (opened before connect_transport)

int64_t metadata_timeout_for(const Options& options) {
    return options.metadata_timeout_ms > 0 ? options.metadata_timeout_ms : options.io_timeout_ms;
}

int64_t put_response_timeout_ms(const Options& options, int64_t body_size) {
    if (options.response_timeout_ms > 0) return options.response_timeout_ms;
    const int64_t floor_ms =
            options.response_timeout_floor_ms > 0 ? options.response_timeout_floor_ms : 120000;
    const int64_t rate = options.response_timeout_min_bps > 0 ? options.response_timeout_min_bps
                                                              : 65536;
    const int64_t size = body_size > 0 ? body_size : 0;
    int64_t extra = (size / rate) * 1000;
    const int64_t rem = size % rate;
    if (rem > 0) extra += (rem * 1000 + rate - 1) / rate;
    const int64_t cap =
            options.response_timeout_cap_ms > 0 ? options.response_timeout_cap_ms : 6LL * 3600 * 1000;
    int64_t total = floor_ms + extra;
    if (total < floor_ms) total = floor_ms;  // overflow guard
    if (total > cap) total = cap;
    return total;
}

namespace {

bool send_body(Transport* transport, const Request& request, const Options& options,
               int64_t* bytes_read, int64_t* bytes_sent, Error* err, std::string* detail,
               Sha256* sha = nullptr) {
    if (request.body_fd >= 0) {
        if (request.body_size < 0) {
            *err = Error::LocalIo;
            set_err(detail, "missing body size");
            return false;
        }
        if (file_seek_start(request.body_fd) < 0) {
            *err = Error::LocalIo;
            set_err(detail, "lseek failed");
            return false;
        }
        // t2: larger write blocks (fewer TLS records / syscalls per PUT).
        std::vector<char> buffer(256 * 1024);
        int64_t sent = 0;
        const int64_t upload_deadline =
                options.upload_timeout_ms > 0 ? now_ms() + options.upload_timeout_ms : 0;
        while (sent < request.body_size) {
            if (upload_deadline > 0 && now_ms() > upload_deadline) {
                *err = Error::Timeout;
                set_err(detail, "upload deadline exceeded");
                return false;
            }
            if (options.cancel && options.cancel->load()) {
                *err = Error::Cancelled;
                set_err(detail, "cancelled");
                return false;
            }
            const size_t want =
                    static_cast<size_t>(std::min<int64_t>(request.body_size - sent, buffer.size()));
            const int64_t n = file_read(request.body_fd, buffer.data(), want);
            if (n <= 0) {
                *err = Error::LocalIo;
                set_err(detail, "short read");
                return false;
            }
            if (bytes_read) *bytes_read += n;
            if (sha) sha->update(buffer.data(), static_cast<size_t>(n));
            if (!transport->write_all(buffer.data(), static_cast<size_t>(n),
                                      static_cast<int>(options.upload_idle_timeout_ms), detail)) {
                *err = Error::SendFailed;
                return false;
            }
            if (bytes_sent) *bytes_sent += n;
            sent += n;
            if (options.progress && !options.progress(sent, request.body_size)) {
                *err = Error::Cancelled;
                set_err(detail, "cancelled by progress callback");
                return false;
            }
        }
        return true;
    }
    if (request.body_len > 0) {
        if (options.cancel && options.cancel->load()) {
            *err = Error::Cancelled;
            set_err(detail, "cancelled");
            return false;
        }
        const int64_t write_timeout = options.head_write_timeout_ms > 0
                                              ? options.head_write_timeout_ms
                                              : options.io_timeout_ms;
        if (!transport->write_all(request.body, request.body_len,
                                  static_cast<int>(write_timeout), detail)) {
            *err = Error::SendFailed;
            return false;
        }
        if (bytes_sent) *bytes_sent += request.body_len;
        if (options.progress) options.progress(request.body_len, request.body_len);
    }
    return true;
}

}  // namespace

// ---------------------------------------------------------------------------
// DNS resolution policy

bool gai_transient(int gai_rc) {
    if (gai_rc == 0) return false;
#ifdef EAI_AGAIN
    if (gai_rc == EAI_AGAIN) return true;  // temporary resolver failure
#endif
#ifdef EAI_NONAME
    if (gai_rc == EAI_NONAME) return true;  // name unknown (network still settling)
#endif
#ifdef EAI_NODATA
    if (gai_rc == EAI_NODATA) return true;  // no address for this family
#endif
#ifdef EAI_FAIL
    if (gai_rc == EAI_FAIL) return true;  // resolver reported a non-recoverable error
#endif
    return false;
}

int gai_retry_delay_ms(int attempt) {
    if (attempt <= 1) return 0;
    return attempt == 2 ? 150 : 400;
}

std::string gai_code_name(int gai_rc) {
    if (gai_rc == 0) return "ok";
#ifdef EAI_AGAIN
    if (gai_rc == EAI_AGAIN) return "again";
#endif
#ifdef EAI_NONAME
    if (gai_rc == EAI_NONAME) return "noname";
#endif
#ifdef EAI_NODATA
    if (gai_rc == EAI_NODATA) return "nodata";
#endif
#ifdef EAI_FAIL
    if (gai_rc == EAI_FAIL) return "fail";
#endif
#ifdef EAI_SERVICE
    if (gai_rc == EAI_SERVICE) return "service";
#endif
#ifdef EAI_SOCKTYPE
    if (gai_rc == EAI_SOCKTYPE) return "socktype";
#endif
#ifdef EAI_FAMILY
    if (gai_rc == EAI_FAMILY) return "family";
#endif
#ifdef EAI_BADFLAGS
    if (gai_rc == EAI_BADFLAGS) return "badflags";
#endif
#ifdef EAI_MEMORY
    if (gai_rc == EAI_MEMORY) return "memory";
#endif
#ifdef EAI_SYSTEM
    if (gai_rc == EAI_SYSTEM) return "system";
#endif
    return "rc_" + std::to_string(gai_rc);
}

bool resolve_host_for_connect(const Url& url, const Options& options, struct addrinfo** out,
                              int* out_rc) {
    // 3 attempts, 150/400 ms apart: enough to ride out a resolver that is coming
    // up (boot, Wi-Fi/mobile handover) without stalling the connect path.
    constexpr int kMaxAttempts = 3;
    static const int kFamilies[] = {AF_UNSPEC, AF_INET};
    const std::string port = std::to_string(url.port);
    const int64_t timeout = options.connect_timeout_ms > 0 ? options.connect_timeout_ms : 0;
    const int64_t deadline = now_ms() + timeout;
    struct addrinfo hints{};
    hints.ai_socktype = SOCK_STREAM;
    int rc = 0;
    int attempts_done = 0;
    bool inet_fallback = false;
    for (int attempt = 1; attempt <= kMaxAttempts; ++attempt) {
        if (attempt > 1) {
            const int delay = gai_retry_delay_ms(attempt);
            if (timeout <= 0 || now_ms() + delay >= deadline) break;
            std::this_thread::sleep_for(std::chrono::milliseconds(delay));
        }
        for (const int family : kFamilies) {
            hints.ai_family = family;
            if (family == AF_INET) inet_fallback = true;
            ++attempts_done;
            struct addrinfo* head = nullptr;
            rc = options.resolve ? options.resolve(url.host.c_str(), port.c_str(), &hints, &head)
                                 : ::getaddrinfo(url.host.c_str(), port.c_str(), &hints, &head);
            if (rc == 0 && head) {
                *out = head;
                if (out_rc) *out_rc = 0;
                return true;
            }
            // rc == 0 with no address: nothing to connect to. Keep rc == 0 so
            // the caller reports "looked up, no address" instead of a stale code.
            if (head) ::freeaddrinfo(head);
        }
        if (!gai_transient(rc)) break;
    }
    // One credential-free diagnostic line: the code, how many lookups ran and
    // whether the AF_INET fallback was tried. The host name never appears.
    if (options.log) {
        options.log("dns_resolve rc=" + gai_code_name(rc) + " lookups=" +
                    std::to_string(attempts_done) + " fallback_inet=" +
                    (inet_fallback ? "1" : "0"));
    }
    if (out_rc) *out_rc = rc;
    return false;
}

// ---------------------------------------------------------------------------
// DNS answer cache

namespace {

struct DnsCacheEntry {
    std::string ip;
    int64_t expires_ms = 0;
};

std::mutex& dns_cache_mutex() {
    static std::mutex mutex;
    return mutex;
}

std::map<std::string, DnsCacheEntry>& dns_cache_table() {
    static std::map<std::string, DnsCacheEntry> table;
    return table;
}

// A host->A cache is tiny (one entry per WebDAV host); the cap only keeps a
// pathological redirector from growing it without bound.
constexpr size_t kDnsCacheMaxHosts = 256;

int64_t options_now_ms(const Options& options) {
    return options.clock_ms ? options.clock_ms() : now_ms();
}

std::string dns_cache_key(const std::string& host) { return lower(host); }

unsigned short next_dns_id() {
    // Random start (so a stale reply from a previous process cannot be taken
    // for this one) and then a counter (so two queries in the same millisecond
    // still differ).
    static std::atomic<unsigned int> seq{0};
    static const unsigned int seed =
            static_cast<unsigned int>(std::chrono::steady_clock::now().time_since_epoch().count());
    const unsigned int n = seq.fetch_add(1, std::memory_order_relaxed);
    return static_cast<unsigned short>((seed + n * 2654435761u) & 0xFFFFu);
}

constexpr size_t kDnsSkipFailed = static_cast<size_t>(-1);

// Skips one DNS name (RFC 1035 3.1): sequence of length-prefixed labels ended
// by 0, or a two-byte 0xC0 compression pointer. Answer names are almost always
// pointers, so this must never try to decode the pointer target as labels.
size_t dns_skip_name(const unsigned char* data, size_t len, size_t at) {
    for (;;) {
        if (at >= len) return kDnsSkipFailed;
        const unsigned char octet = data[at];
        if (octet == 0) return at + 1;
        if ((octet & 0xC0) == 0xC0) return at + 2 <= len ? at + 2 : kDnsSkipFailed;
        if ((octet & 0xC0) != 0) return kDnsSkipFailed;  // 0x40/0x80 labels are obsolete
        at += 1u + octet;
    }
}

unsigned int dns_u16(const unsigned char* at) {
    return (static_cast<unsigned int>(at[0]) << 8) | static_cast<unsigned int>(at[1]);
}

unsigned long dns_u32(const unsigned char* at) {
    return (static_cast<unsigned long>(at[0]) << 24) |
           (static_cast<unsigned long>(at[1]) << 16) |
           (static_cast<unsigned long>(at[2]) << 8) | static_cast<unsigned long>(at[3]);
}

// Encodes host as a QNAME: length-prefixed labels, terminating 0.
bool dns_encode_name(const std::string& host, std::vector<unsigned char>* out) {
    if (host.empty() || host.size() > 253) return false;
    size_t start = 0;
    while (start < host.size()) {
        size_t dot = host.find('.', start);
        if (dot == std::string::npos) dot = host.size();
        const size_t label = dot - start;
        if (label == 0 || label > 63) return false;
        out->push_back(static_cast<unsigned char>(label));
        out->insert(out->end(), host.begin() + static_cast<std::ptrdiff_t>(start),
                    host.begin() + static_cast<std::ptrdiff_t>(dot));
        start = dot + 1;
    }
    out->push_back(0);
    return true;
}

// "1.2.3.4" or "1.2.3.4:5353" (the port form exists for host tests).
bool split_dns_server(const std::string& spec, std::string* ip, int* port) {
    if (spec.empty()) return false;
    const size_t colon = spec.rfind(':');
    std::string host = spec;
    int value = 53;
    if (colon != std::string::npos) {
        host = spec.substr(0, colon);
        const std::string text = spec.substr(colon + 1);
        if (text.empty() || text.size() > 5) return false;
        value = 0;
        for (const char c : text) {
            if (c < '0' || c > '9') return false;
            value = value * 10 + (c - '0');
        }
    }
    if (host.empty() || value <= 0 || value > 65535) return false;
    *ip = host;
    *port = value;
    return true;
}

// A freeaddrinfo()-compatible IPv4 list for an address we already know. The
// list is built by getaddrinfo(AI_NUMERICHOST) rather than malloc'ed by hand so
// freeaddrinfo() stays valid on every platform (winsock owns its allocator).
bool addrinfo_from_ipv4(const std::string& ip, int port, struct addrinfo** out) {
    struct addrinfo hints {};
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_STREAM;
    hints.ai_flags = AI_NUMERICHOST;
    const std::string port_text = std::to_string(port);
    struct addrinfo* list = nullptr;
    if (::getaddrinfo(ip.c_str(), port_text.c_str(), &hints, &list) != 0 || !list) return false;
    *out = list;
    return true;
}

// First AF_INET address of a resolved list as dotted text ("" when IPv6-only).
std::string first_ipv4_text(const struct addrinfo* list) {
    char text[INET_ADDRSTRLEN] = {};
    for (const struct addrinfo* ai = list; ai; ai = ai->ai_next) {
        if (ai->ai_family != AF_INET || !ai->ai_addr) continue;
        const struct sockaddr_in* sin = reinterpret_cast<const struct sockaddr_in*>(ai->ai_addr);
        if (::inet_ntop(AF_INET, &sin->sin_addr, text, sizeof(text))) return text;
    }
    return std::string();
}

}  // namespace

std::vector<std::string> default_dns_servers() {
    // Domestic low-latency resolvers first: 1.1.1.1/8.8.8.8 are routinely slow
    // or blocked on mainland mobile networks and would only burn the budget.
    return {"223.5.5.5", "119.29.29.29", "8.8.8.8", "1.1.1.1"};
}

void dns_cache_clear() {
    std::lock_guard<std::mutex> lock(dns_cache_mutex());
    dns_cache_table().clear();
}

size_t dns_cache_size() {
    std::lock_guard<std::mutex> lock(dns_cache_mutex());
    return dns_cache_table().size();
}

bool dns_cache_lookup(const std::string& host, int64_t now, std::string* ip) {
    std::lock_guard<std::mutex> lock(dns_cache_mutex());
    auto& table = dns_cache_table();
    const auto it = table.find(dns_cache_key(host));
    if (it == table.end()) return false;
    if (now >= it->second.expires_ms) {
        table.erase(it);
        return false;
    }
    if (ip) *ip = it->second.ip;
    return true;
}

void dns_cache_store(const std::string& host, const std::string& ip, int64_t ttl_ms,
                     int64_t now) {
    if (host.empty() || ip.empty() || ttl_ms <= 0) return;
    std::lock_guard<std::mutex> lock(dns_cache_mutex());
    auto& table = dns_cache_table();
    table[dns_cache_key(host)] = DnsCacheEntry{ip, now + ttl_ms};
    while (table.size() > kDnsCacheMaxHosts) table.erase(table.begin());
}

void dns_cache_invalidate(const std::string& host) {
    std::lock_guard<std::mutex> lock(dns_cache_mutex());
    dns_cache_table().erase(dns_cache_key(host));
}

// ---------------------------------------------------------------------------
// Native UDP DNS fallback (RFC 1035 A query)

bool dns_message_parse_a(const unsigned char* data, size_t len, unsigned short id,
                         std::string* ip, int* ttl_s) {
    if (!data || len < 12) return false;
    if (dns_u16(data) != static_cast<unsigned int>(id)) return false;  // transaction id
    if ((data[2] & 0x80) == 0) return false;                           // QR: this is a reply
    if ((data[3] & 0x0F) != 0) return false;                           // RCODE: only NOERROR
    const unsigned int questions = dns_u16(data + 4);
    const unsigned int answers = dns_u16(data + 6);
    // A sanity cap: a real reply to one A question has 1 question and a handful
    // of answers; refusing absurd counts keeps a hostile packet cheap.
    if (questions > 8 || answers > 4096) return false;
    size_t at = 12;
    for (unsigned int i = 0; i < questions; ++i) {
        at = dns_skip_name(data, len, at);
        if (at == kDnsSkipFailed || at + 4 > len) return false;
        at += 4;  // QTYPE + QCLASS
    }
    for (unsigned int i = 0; i < answers; ++i) {
        at = dns_skip_name(data, len, at);
        if (at == kDnsSkipFailed || at + 10 > len) return false;
        const unsigned int type = dns_u16(data + at);
        const unsigned int klass = dns_u16(data + at + 2);
        const unsigned long ttl = dns_u32(data + at + 4);
        const unsigned int rdlen = dns_u16(data + at + 8);
        const size_t rd = at + 10;
        if (rd + rdlen > len) return false;
        if (type == 1 && klass == 1 && rdlen == 4) {
            char text[16] = {};
            std::snprintf(text, sizeof(text), "%u.%u.%u.%u", data[rd], data[rd + 1], data[rd + 2],
                          data[rd + 3]);
            if (ip) *ip = text;
            if (ttl_s) {
                int clamped = ttl > static_cast<unsigned long>(kDnsMaxTtlS)
                                      ? kDnsMaxTtlS
                                      : static_cast<int>(ttl);
                if (clamped < kDnsMinTtlS) clamped = kDnsMinTtlS;
                *ttl_s = clamped;
            }
            return true;
        }
        // CNAME (type 5) and everything else: skip the RDATA and keep walking
        // the answer section until an A record shows up.
        at = rd + rdlen;
    }
    return false;
}

bool dns_udp_query_a(const std::string& host, const std::string& server, int timeout_ms,
                     unsigned short id, DnsAnswer* out) {
    ensure_wsa();
    if (host.empty() || timeout_ms <= 0) return false;
    std::string server_ip;
    int server_port = 53;
    if (!split_dns_server(server, &server_ip, &server_port)) return false;
    std::vector<unsigned char> query;
    query.reserve(64);
    query.push_back(static_cast<unsigned char>((id >> 8) & 0xFF));
    query.push_back(static_cast<unsigned char>(id & 0xFF));
    query.push_back(0x01);  // RD=1: ask the server to recurse
    query.push_back(0x00);
    query.push_back(0x00);  // QDCOUNT = 1
    query.push_back(0x01);
    query.push_back(0x00);  // ANCOUNT
    query.push_back(0x00);
    query.push_back(0x00);  // NSCOUNT
    query.push_back(0x00);
    query.push_back(0x00);  // ARCOUNT
    query.push_back(0x00);
    if (!dns_encode_name(host, &query)) return false;
    query.push_back(0x00);  // QTYPE = A
    query.push_back(0x01);
    query.push_back(0x00);  // QCLASS = IN
    query.push_back(0x01);
    struct addrinfo hints {};
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_DGRAM;
    hints.ai_flags = AI_NUMERICHOST;
    const std::string port_text = std::to_string(server_port);
    struct addrinfo* target = nullptr;
    if (::getaddrinfo(server_ip.c_str(), port_text.c_str(), &hints, &target) != 0 || !target) {
        return false;
    }
    const socket_t fd = socket(target->ai_family, target->ai_socktype, target->ai_protocol);
    if (fd == kInvalidSocket) {
        ::freeaddrinfo(target);
        return false;
    }
    set_nonblocking(fd, true);
    const int64_t start = now_ms();
    const int sent = static_cast<int>(::sendto(
            fd, reinterpret_cast<const char*>(query.data()), static_cast<int>(query.size()), 0,
            target->ai_addr, static_cast<socklen_type>(target->ai_addrlen)));
    ::freeaddrinfo(target);
    if (sent != static_cast<int>(query.size())) {
        close_socket(fd);
        return false;
    }
    unsigned char reply[1500];
    bool answered = false;
    const int64_t deadline = start + timeout_ms;
    for (;;) {
        const int64_t left = deadline - now_ms();
        if (left <= 0) break;
        if (wait_fd(fd, false, static_cast<int>(left)) <= 0) break;
        const int got = static_cast<int>(::recvfrom(fd, reinterpret_cast<char*>(reply),
                                                    sizeof(reply), 0, nullptr, nullptr));
        if (got <= 0) continue;  // ICMP-triggered reset or a truncated datagram
        std::string ip;
        int ttl = 0;
        // Another transaction id (a late reply to an earlier query) is ignored
        // rather than trusted; the loop keeps waiting under the same deadline.
        if (!dns_message_parse_a(reply, static_cast<size_t>(got), id, &ip, &ttl)) continue;
        if (out) {
            out->ip = ip;
            out->ttl_s = ttl;
            out->server = server;
            out->elapsed_ms = now_ms() - start;
        }
        answered = true;
        break;
    }
    close_socket(fd);
    return answered;
}

bool resolve_for_connect(const Url& url, const Options& options, struct addrinfo** out,
                         int* out_rc, bool* used_cache) {
    if (out) *out = nullptr;
    if (out_rc) *out_rc = 0;
    if (used_cache) *used_cache = false;
    // Numeric hosts never need DNS; the system call handles them without a
    // network round trip.
    if (classify_host(url.host) != HostKind::Dns) {
        return resolve_host_for_connect(url, options, out, out_rc);
    }
    const int64_t now = options_now_ms(options);
    const std::string key = dns_cache_key(url.host);
    std::string cached;
    if (dns_cache_lookup(key, now, &cached)) {
        if (addrinfo_from_ipv4(cached, url.port, out)) {
            if (used_cache) *used_cache = true;
            return true;
        }
        // The cached text is not usable (it can only happen through corruption):
        // drop it and resolve normally.
        dns_cache_invalidate(key);
    }
    int gai_rc = 0;
    if (resolve_host_for_connect(url, options, out, &gai_rc) && out && *out) {
        // Cache the IPv4 answer so the next connect skips the resolver
        // entirely; an IPv6-only answer is not cached (this cache is A-only).
        const std::string ipv4 = first_ipv4_text(*out);
        if (!ipv4.empty()) dns_cache_store(key, ipv4, kDnsCacheTtlMs, now);
        return true;
    }
    // getaddrinfo failed. On Android this can mean "the process-local resolver
    // is stuck", not "there is no network": ask a DNS server directly.
    const int64_t budget_ms =
            options.connect_timeout_ms > 0 ? options.connect_timeout_ms : 0;
    const int64_t deadline = budget_ms > 0 ? now + budget_ms : now;
    const int64_t per_query = options.dns_query_timeout_ms > 0 ? options.dns_query_timeout_ms : 1000;
    std::vector<std::string> servers =
            options.dns_servers.empty() ? default_dns_servers() : options.dns_servers;
    for (const std::string& server : servers) {
        const int64_t left = deadline - options_now_ms(options);
        if (left <= 0) break;
        const int64_t allowed = std::min(per_query, left);
        if (allowed <= 0) break;
        DnsAnswer answer;
        if (!dns_udp_query_a(url.host, server, static_cast<int>(allowed), next_dns_id(), &answer)) {
            continue;
        }
        if (addrinfo_from_ipv4(answer.ip, url.port, out)) {
            dns_cache_store(key, answer.ip, static_cast<int64_t>(answer.ttl_s) * 1000,
                            options_now_ms(options));
            if (options.log) {
                options.log("dns_udp_fallback ok=1 server=" + server + " ms=" +
                            std::to_string(answer.elapsed_ms));
            }
            return true;
        }
    }
    if (options.log) {
        // One summary line per failed resolution: attempted servers and the
        // system code. Never the host or credentials.
        options.log("dns_udp_fallback ok=0 servers=" + std::to_string(servers.size()) +
                    " rc=" + gai_code_name(gai_rc));
    }
    if (out_rc) *out_rc = gai_rc;
    return false;
}

Result request(const Request& request_in, const Options& options) {
    Url url = request_in.url;
    const bool signed_get = request_in.sidecar_get && request_in.method == "GET" &&
            request_in.auth.empty() && request_in.headers.empty() && request_in.body == nullptr &&
            request_in.body_fd < 0 && request_in.body_len == 0;
    bool strip_auth = false;
    const int max_hops = std::max(0, options.max_redirects);
    int64_t bytes_read = 0;
    int64_t bytes_sent = 0;
    const bool allow_pool = options.keepalive && !options.transport_factory;
    const int head_timeout =
            static_cast<int>(options.head_write_timeout_ms > 0 ? options.head_write_timeout_ms
                                                               : options.io_timeout_ms);
    const int meta_timeout = static_cast<int>(metadata_timeout_for(options));
    for (int hop = 0;; ++hop) {
        if (options.cancel && options.cancel->load()) {
            Result cancelled;
            cancelled.error = Error::Cancelled;
            cancelled.detail = "cancelled";
            return cancelled;
        }
        Request request = request_in;
        request.url = url;
        if (request.user_agent.empty()) request.user_agent = options.user_agent;
        if (request.auth.empty() && url.has_userinfo) {
            request.auth = basic_auth_value(url.user, url.pass);
        }
        const bool is_body_fd = request.body_fd >= 0;
        const bool is_head_request = request.method == "HEAD";
        // A PUT's post-body response wait gets the dynamic budget; metadata
        // requests (PROPFIND/HEAD/...) use the metadata bucket. Small in-memory
        // request bodies (PROPFIND XML) are metadata, not uploads.
        const int response_timeout =
                is_body_fd ? static_cast<int>(put_response_timeout_ms(options, request.body_size))
                           : meta_timeout;
        const std::string head = build_request_head(request);
        const std::string key = pool_key_for(url, request.auth);
        bool next_hop = false;
        for (int attempt_no = 0; attempt_no < 2 && !next_hop; ++attempt_no) {
            if (options.cancel && options.cancel->load()) {
                Result cancelled;
                cancelled.error = Error::Cancelled;
                cancelled.detail = "cancelled";
                return cancelled;
            }
            Result result;
            std::string pending;
            std::unique_ptr<Transport> transport;
            bool reused = false;
            const int64_t t_start = now_ms();
            if (allow_pool && acquire_pooled(url, options, key, &transport, &pending)) {
                reused = true;
            } else {
                const Error connect_error = connect_transport(url, options, &transport, &result.detail);
                if (connect_error != Error::Ok) {
                    result.error = connect_error;
                    return result;
                }
                pending.clear();
            }
            const int64_t t_connected = now_ms();
            int64_t t_sent = t_connected;
            bool reusable = false;

            // One diagnostic line for slow exchanges (t24): without it a 30 s
            // stall after a PUT is indistinguishable from a slow server. Never
            // logs the URL, credentials or headers; only method/status/stage
            // timings. t2 adds reused= to make connection reuse measurable.
            auto finish = [&](bool keep) -> Result {
                const int64_t now = now_ms();
                if (options.log && (now - t_start >= 2000 || result.error == Error::Timeout)) {
                    options.log("http_timing method=" + request.method + " status=" +
                                std::to_string(result.status) + " connect_ms=" +
                                std::to_string(reused ? 0 : t_connected - t_start) +
                                " send_ms=" + std::to_string(t_sent - t_connected) +
                                " read_ms=" + std::to_string(now - t_sent) +
                                " reused=" + (reused ? "1" : "0") + " error=" +
                                (result.error == Error::Ok ? std::string("ok")
                                                           : std::string(error_name(result.error))));
                }
                result.bytes_read = bytes_read;
                result.bytes_sent = bytes_sent;
                if (allow_pool && keep && reusable && transport) {
                    release_pooled(key, options, std::move(transport), pending, true);
                } else if (transport) {
                    transport->close();
                }
                return result;
            };

            if (!transport->write_all(head.data(), head.size(), head_timeout, &result.detail)) {
                result.error = Error::SendFailed;
                if (reused && attempt_no == 0 && bytes_sent == 0) continue;  // stale keep-alive
                return finish(false);
            }

            const bool has_body = request.body_fd >= 0 || request.body_len > 0;
            bool body_skipped = false;
            if (has_body && request.expect_continue) {
                Options early_opts = options;
                early_opts.io_timeout_ms = options.continue_wait_ms;
                ResponseHead early;
                Error head_error = Error::Ok;
                std::string head_detail;
                if (read_head_buffered(transport.get(), early_opts, &pending, &early, &head_error,
                                       &head_detail, -1)) {
                    if (early.status >= 100 && early.status < 200) {
                        // 100 Continue: send the body below.
                    } else {
                        result.head = early;
                        result.status = early.status;
                        Options body_opts = options;
                        body_opts.io_timeout_ms = response_timeout;
                        bool body_reusable = false;
                        if (!read_body_buffered(transport.get(), body_opts, is_head_request, &result,
                                                &pending, &body_reusable)) {
                            return finish(false);
                        }
                        reusable = body_reusable && pending.empty();
                        body_skipped = true;
                        result.error = (result.status >= 200 && result.status < 300)
                                               ? Error::Ok
                                               : Error::HttpStatus;
                    }
                } else if (head_error != Error::Timeout) {
                    result.error = head_error;
                    result.detail = head_detail;
                    if (reused && attempt_no == 0 && head_error == Error::RecvFailed) continue;
                    return finish(false);
                }
            }
            if (!body_skipped) {
                if (!send_body(transport.get(), request, options, &bytes_read, &bytes_sent,
                               &result.error, &result.detail, nullptr)) {
                    if (reused && attempt_no == 0 && bytes_sent == 0 &&
                        (result.error == Error::SendFailed || result.error == Error::RecvFailed)) {
                        continue;  // stale keep-alive, nothing was written
                    }
                    return finish(false);
                }
                t_sent = now_ms();
                Options read_opts = options;
                read_opts.io_timeout_ms = response_timeout;
                bool body_reusable = false;
                if (!read_response_buffered(transport.get(), read_opts, is_head_request, &result,
                                            &pending, &body_reusable)) {
                    if (reused && attempt_no == 0 && bytes_sent == 0 &&
                        result.error == Error::RecvFailed) {
                        continue;
                    }
                    // Metadata requests (HEAD/PROPFIND/OPTIONS) are idempotent and
                    // cheap to repeat: one retry on a fresh connection absorbs a
                    // slow/stuck first attempt without risking the upload body.
                    const bool meta_idempotent = !is_body_fd &&
                            (request.method == "HEAD" || request.method == "PROPFIND" ||
                             request.method == "OPTIONS");
                    if (meta_idempotent && attempt_no == 0 && result.error == Error::Timeout) {
                        if (transport) transport->close();
                        continue;
                    }
                    return finish(false);
                }
                reusable = body_reusable && pending.empty();
                result.error = (result.status >= 200 && result.status < 300) ? Error::Ok
                                                                             : Error::HttpStatus;
            }

            // HEAD never follows redirects: the caller needs the 3xx status to
            // fall back to PROPFIND Depth:0. Following a signed cross-host
            // Location would also leak Authorization and hide whether the
            // object exists.
            if (!is_head_request &&
                (result.status == 301 || result.status == 302 || result.status == 307)) {
                const std::string location = result.head.header("Location");
                if (!location.empty()) {
                    Url next;
                    Error redirect_error = Error::Ok;
                    std::string redirect_detail;
                    if (!redirect_target(url, result.status, location, &next, &redirect_error,
                                         &redirect_detail, signed_get)) {
                        result.error = redirect_error;
                        result.detail = redirect_detail;
                        return finish(false);
                    }
                    if (hop >= max_hops) {
                        result.error = Error::TooManyRedirects;
                        result.detail = "too many redirects";
                        return finish(false);
                    }
                    if (signed_get) {
                        strip_auth = strip_auth || !iequals(next.host, url.host) ||
                                     next.port != url.port || !iequals(next.scheme, url.scheme);
                        if (strip_auth) {
                            next.user.clear();
                            next.pass.clear();
                            next.has_userinfo = false;
                        }
                    }
                    // Redirects still close the connection: the request line
                    // changes authority/target and pooling it would be fragile.
                    if (transport) transport->close();
                    url = next;
                    next_hop = true;
                    break;
                }
            }
            return finish(true);
        }
        if (!next_hop) {
            Result loop_error;
            loop_error.error = Error::ConnectFailed;
            loop_error.detail = "request failed";
            return loop_error;
        }
    }
}

// ---------------------------------------------------------------------------
// High-level operations

Result propfind_quota(const Url& url, const Options& options) {
    static const char kBody[] =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            "<d:propfind xmlns:d=\"DAV:\"><d:prop>"
            "<d:quota-available-bytes/><d:quota-used-bytes/>"
            "</d:prop></d:propfind>";
    Request request_message;
    request_message.method = "PROPFIND";
    request_message.url = url;
    request_message.headers.emplace_back("Depth", "0");
    request_message.headers.emplace_back("Content-Type", "application/xml; charset=utf-8");
    request_message.body = kBody;
    request_message.body_len = sizeof(kBody) - 1;
    Result result = request(request_message, options);
    if (result.error != Error::Ok) return result;
    Quota quota;
    if (!parse_quota(result.body, &quota)) {
        result.error = Error::QuotaAbsent;
        result.detail = "quota fields absent";
        return result;
    }
    result.quota = quota;
    return result;
}

Request make_propfind_resource_request(const Url& url) {
    static const char kBody[] =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            "<d:propfind xmlns:d=\"DAV:\"><d:prop><d:getcontentlength/></d:prop></d:propfind>";
    Request message;
    message.method = "PROPFIND";
    message.url = url;
    // Depth:0 only: never enumerate a collection.
    message.headers.emplace_back("Depth", "0");
    message.headers.emplace_back("Content-Type", "application/xml; charset=utf-8");
    message.body = kBody;
    message.body_len = sizeof(kBody) - 1;
    return message;
}

Result propfind_resource(const Url& url, const Options& options) {
    Result result = request(make_propfind_resource_request(url), options);
    if (result.error != Error::Ok) return result;
    int64_t length = -1;
    if (parse_getcontentlength(result.body, &length)) {
        result.content_length = length;
    }
    return result;
}

Request make_propfind_list_request(const Url& url, int depth) {
    static const char kBody[] =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            "<d:propfind xmlns:d=\"DAV:\"><d:prop><d:resourcetype/><d:getcontentlength/>"
            "</d:prop></d:propfind>";
    Request message;
    message.method = "PROPFIND";
    message.url = url;
    message.headers.emplace_back("Depth", depth <= 0 ? "0" : "1");
    message.headers.emplace_back("Content-Type", "application/xml; charset=utf-8");
    message.body = kBody;
    message.body_len = sizeof(kBody) - 1;
    return message;
}

Result propfind_list(const Url& url, int depth, const Options& options) {
    return request(make_propfind_list_request(url, depth), options);
}

Result head_request(const Url& url, const Options& options) {
    Request message;
    message.method = "HEAD";
    message.url = url;
    return request(message, options);
}

PutSession::~PutSession() {
    if (transport) transport->close();
}

namespace {

Request make_put_request(const Url& url, int fd, int64_t size, const Options& options,
                         std::string* auth) {
    Request message;
    message.method = "PUT";
    message.url = url;
    message.headers.emplace_back("Content-Type", "application/octet-stream");
    message.body_fd = fd;
    message.body_size = size;
    message.expect_continue = options.expect_continue && size > 0;
    message.user_agent = options.user_agent;
    if (url.has_userinfo) *auth = basic_auth_value(url.user, url.pass);
    return message;
}

void log_put_timing(const Options& options, const char* method, const Result& result,
                    bool reused, int64_t t_start, int64_t t_connected, int64_t t_sent) {
    if (!options.log) return;
    const int64_t now = now_ms();
    if (now - t_start < 2000 && result.error != Error::Timeout) return;
    options.log("http_timing method=" + std::string(method) + " status=" +
                std::to_string(result.status) + " connect_ms=" +
                std::to_string(reused ? 0 : t_connected - t_start) + " send_ms=" +
                std::to_string(t_sent - t_connected) + " read_ms=" + std::to_string(now - t_sent) +
                " reused=" + (reused ? "1" : "0") + " error=" +
                (result.error == Error::Ok ? std::string("ok")
                                           : std::string(error_name(result.error))));
}

}  // namespace

PutBegin put_file_begin(const Url& url_in, int fd, int64_t size, const Options& options) {
    PutBegin begin;
    Result& result = begin.result;
    if (fd < 0 || size < 0) {
        result.error = Error::LocalIo;
        result.detail = "invalid body fd";
        return begin;
    }
    if (options.cancel && options.cancel->load()) {
        result.error = Error::Cancelled;
        result.detail = "cancelled";
        return begin;
    }
    const Url url = url_in;
    std::string auth;
    Request message = make_put_request(url, fd, size, options, &auth);
    message.auth = auth;
    const bool allow_pool = options.keepalive && !options.transport_factory;
    const std::string key = pool_key_for(url, auth);
    const int head_timeout =
            static_cast<int>(options.head_write_timeout_ms > 0 ? options.head_write_timeout_ms
                                                               : options.io_timeout_ms);
    const int response_timeout =
            static_cast<int>(put_response_timeout_ms(options, size));
    for (int attempt_no = 0; attempt_no < 2; ++attempt_no) {
        result = Result{};
        std::string pending;
        std::unique_ptr<Transport> transport;
        bool reused = false;
        const int64_t t_start = now_ms();
        if (allow_pool && acquire_pooled(url, options, key, &transport, &pending)) {
            reused = true;
        } else {
            const Error ce = connect_transport(url, options, &transport, &result.detail);
            if (ce != Error::Ok) {
                result.error = ce;
                return begin;
            }
            pending.clear();
        }
        const int64_t t_connected = now_ms();
        int64_t bytes_read = 0;
        int64_t bytes_sent = 0;
        const std::string head = build_request_head(message);
        if (!transport->write_all(head.data(), head.size(), head_timeout, &result.detail)) {
            result.error = Error::SendFailed;
            if (transport) transport->close();
            if (reused && attempt_no == 0) continue;
            return begin;
        }
        bool body_skipped = false;
        if (message.expect_continue) {
            Options early_opts = options;
            early_opts.io_timeout_ms = options.continue_wait_ms;
            ResponseHead early;
            Error head_error = Error::Ok;
            std::string head_detail;
            if (read_head_buffered(transport.get(), early_opts, &pending, &early, &head_error,
                                   &head_detail, -1)) {
                if (early.status >= 100 && early.status < 200) {
                    // 100 Continue: send the body below.
                } else {
                    result.head = early;
                    result.status = early.status;
                    Options body_opts = options;
                    body_opts.io_timeout_ms = response_timeout;
                    bool body_reusable = false;
                    if (!read_body_buffered(transport.get(), body_opts, false, &result, &pending,
                                            &body_reusable)) {
                        log_put_timing(options, "PUT", result, reused, t_start, t_connected,
                                       t_connected);
                        transport->close();
                        return begin;
                    }
                    result.error = (result.status >= 200 && result.status < 300) ? Error::Ok
                                                                                 : Error::HttpStatus;
                    log_put_timing(options, "PUT", result, reused, t_start, t_connected, t_connected);
                    // The server rejected the upload before the body was sent;
                    // the request body is still on the wire as far as the
                    // framing is concerned, so this connection is not pooled.
                    transport->close();
                    return begin;
                }
            } else if (head_error != Error::Timeout) {
                result.error = head_error;
                result.detail = head_detail;
                transport->close();
                if (reused && attempt_no == 0 && head_error == Error::RecvFailed) continue;
                return begin;
            }
        }
        if (!body_skipped) {
            Sha256 sha;
            if (!send_body(transport.get(), message, options, &bytes_read, &bytes_sent,
                           &result.error, &result.detail, &sha)) {
                transport->close();
                if (reused && attempt_no == 0 && bytes_sent == 0 &&
                    (result.error == Error::SendFailed || result.error == Error::RecvFailed)) {
                    continue;
                }
                return begin;
            }
            const int64_t t_sent = now_ms();
            std::string digest = sha.hex();
            auto session = std::make_unique<PutSession>();
            session->url = url;
            session->request = std::move(message);
            session->request.auth = auth;
            session->transport = std::move(transport);
            session->pending = std::move(pending);
            session->pool_key = key;
            session->digest = digest;
            session->bytes_read = bytes_read;
            session->bytes_sent = bytes_sent;
            session->t_start = t_start;
            session->t_connected = t_connected;
            session->t_sent = t_sent;
            result.status = 0;
            result.error = Error::Ok;
            result.sha256_hex = digest;
            result.bytes_read = bytes_read;
            result.bytes_sent = bytes_sent;
            begin.session = std::move(session);
            return begin;
        }
        transport->close();
        return begin;
    }
    result.error = Error::SendFailed;
    result.detail = "put begin failed";
    return begin;
}

Result put_file_complete(std::unique_ptr<PutSession> session, const Options& options) {
    Result result;
    if (!session) {
        result.error = Error::InvalidUrl;
        result.detail = "empty put session";
        return result;
    }
    result.sha256_hex = session->digest;
    result.bytes_read = session->bytes_read;
    result.bytes_sent = session->bytes_sent;
    for (;;) {
        if (options.cancel && options.cancel->load()) {
            result.error = Error::Cancelled;
            result.detail = "cancelled";
            return result;
        }
        Options read_opts = options;
        read_opts.io_timeout_ms = put_response_timeout_ms(options, session->request.body_size);
        bool reusable = false;
        result.error = Error::Ok;
        result.status = 0;
        if (!read_response_buffered(session->transport.get(), read_opts, false, &result,
                                    &session->pending, &reusable)) {
            log_put_timing(options, "PUT", result, false, session->t_start, session->t_connected,
                           session->t_sent);
            if (session->transport) session->transport->close();
            return result;
        }
        reusable = reusable && session->pending.empty();
        result.error =
                (result.status >= 200 && result.status < 300) ? Error::Ok : Error::HttpStatus;
        // Same-host redirects are followed by re-sending the whole body (the fd
        // is rewound by send_body); the connection is closed first.
        if (result.status == 301 || result.status == 302 || result.status == 307) {
            const std::string location = result.head.header("Location");
            if (!location.empty()) {
                Url next;
                Error redirect_error = Error::Ok;
                std::string redirect_detail;
                if (redirect_target(session->url, result.status, location, &next,
                                    &redirect_error, &redirect_detail)) {
                    if (session->hop < std::max(0, options.max_redirects)) {
                        session->transport->close();
                        session->transport.reset();
                        session->pending.clear();
                        ++session->hop;
                        session->url = next;
                        Request message = session->request;
                        message.url = next;
                        if (message.auth.empty() && next.has_userinfo) {
                            message.auth = basic_auth_value(next.user, next.pass);
                        }
                        Result redirected = request(message, options);
                        if (!redirected.sha256_hex.empty()) {
                            // keep the streamed digest
                        } else {
                            redirected.sha256_hex = session->digest;
                        }
                        redirected.bytes_sent = session->bytes_sent;
                        redirected.bytes_read = session->bytes_read;
                        return redirected;
                    }
                    result.error = Error::TooManyRedirects;
                    result.detail = "too many redirects";
                } else if (result.status == 301 || result.status == 302 || result.status == 307) {
                    // redirect_target failure for a redirect status.
                    result.error = redirect_error;
                    result.detail = redirect_detail;
                }
            }
        }
        const bool allow_pool = options.keepalive && !options.transport_factory;
        log_put_timing(options, "PUT", result, false, session->t_start, session->t_connected,
                       session->t_sent);
        if (allow_pool && reusable && session->transport) {
            release_pooled(session->pool_key, options, std::move(session->transport),
                           session->pending, true);
        } else if (session->transport) {
            session->transport->close();
        }
        return result;
    }
}

Result put_file(const Url& url, int fd, int64_t size, const Options& options) {
    PutBegin begin = put_file_begin(url, fd, size, options);
    if (!begin.session) return begin.result;
    return put_file_complete(std::move(begin.session), options);
}


namespace {

// Streams one body piece into fd while hashing it; enforces the byte cap.
bool stream_piece(int fd, Sha256* sha, int64_t* written, int64_t max_bytes, const char* data,
                  size_t len, Error* err, std::string* detail) {
    if (max_bytes > 0 && *written + static_cast<int64_t>(len) > max_bytes) {
        *err = Error::BodyTooLarge;
        set_err(detail, "response body too large");
        return false;
    }
    size_t off = 0;
    while (off < len) {
        const int64_t n = file_write(fd, data + off, len - off);
        if (n <= 0) {
            *err = Error::LocalIo;
            set_err(detail, "write failed");
            return false;
        }
        off += static_cast<size_t>(n);
    }
    sha->update(data, len);
    *written += static_cast<int64_t>(len);
    return true;
}

// Reads the whole body into fd: chunked, Content-Length or connection-close
// framing. Every piece is written and hashed before the next read, so memory
// stays bounded no matter how large the file is.
bool stream_body(Transport* transport, const Options& options, bool chunked, int64_t declared,
                 int fd, Sha256* sha, int64_t* written, int64_t max_bytes, Result* out,
                 std::string* pending) {
    Reader reader(transport, options, pending ? pending : nullptr);
    Error err = Error::Ok;
    std::string detail;
    // t2: larger write/read pieces for multi-GB downloads.
    constexpr size_t kPiece = 256 * 1024;
    auto cancelled = [&]() {
        if (options.cancel && options.cancel->load()) {
            out->error = Error::Cancelled;
            set_err(&out->detail, "cancelled");
            return true;
        }
        return false;
    };
    auto drain_and_write = [&](int64_t want, int* status) -> bool {
        std::string piece;
        const size_t limit = static_cast<size_t>(want < static_cast<int64_t>(kPiece)
                                                         ? want
                                                         : static_cast<int64_t>(kPiece));
        const int r = reader.drain(limit, &piece, &err, &detail);
        if (r <= 0) {
            out->error = r == 0 ? Error::RecvFailed : err;
            out->detail = r == 0 ? std::string("unexpected eof") : detail;
            *status = r;
            return false;
        }
        if (!stream_piece(fd, sha, written, max_bytes, piece.data(), piece.size(), &out->error,
                          &out->detail)) {
            *status = -1;
            return false;
        }
        if (options.progress && !options.progress(*written, declared)) {
            out->error = Error::Cancelled;
            set_err(&out->detail, "cancelled by progress callback");
            *status = -1;
            return false;
        }
        return true;
    };

    if (chunked) {
        for (;;) {
            std::string line;
            if (!reader.read_line(1024, &line, &err, &detail)) {
                out->error = err;
                out->detail = detail;
                return false;
            }
            const size_t semicolon = line.find(';');
            const int64_t size = parse_hex64(
                    trim(semicolon == std::string::npos ? line : line.substr(0, semicolon)));
            if (size < 0) {
                out->error = Error::BadResponse;
                set_err(&out->detail, "bad chunk size");
                return false;
            }
            if (size == 0) {
                for (;;) {
                    std::string trailer;
                    if (!reader.read_line(1024, &trailer, &err, &detail)) {
                        out->error = err;
                        out->detail = detail;
                        return false;
                    }
                    if (trailer.empty()) {
                        if (pending) *pending = reader.take_leftover();
                        return true;
                    }
                }
            }
            int64_t remaining = size;
            while (remaining > 0) {
                if (cancelled()) return false;
                int status = 0;
                const int64_t before = *written;
                if (!drain_and_write(remaining, &status)) return false;
                remaining -= (*written - before);
            }
            std::string crlf;
            if (!reader.read_exact(2, &crlf, &err, &detail)) {
                out->error = err;
                out->detail = detail;
                return false;
            }
            if (crlf != "\r\n") {
                out->error = Error::BadResponse;
                set_err(&out->detail, "bad chunk terminator");
                return false;
            }
        }
    }

    if (declared >= 0) {
        if (max_bytes > 0 && declared > max_bytes) {
            out->error = Error::BodyTooLarge;
            set_err(&out->detail, "response body too large");
            return false;
        }
        int64_t remaining = declared;
        while (remaining > 0) {
            if (cancelled()) return false;
            int status = 0;
            const int64_t before = *written;
            if (!drain_and_write(remaining, &status)) {
                // A peer that closes before Content-Length bytes arrived is a
                // length mismatch, not a generic receive error.
                if (out->error == Error::RecvFailed && *written < declared) {
                    out->error = Error::ContentLengthMismatch;
                    set_err(&out->detail, "content-length mismatch");
                }
                return false;
            }
            remaining -= (*written - before);
        }
        if (pending) *pending = reader.take_leftover();
        return true;
    }

    // Connection-close framing: read until the peer closes.
    for (;;) {
        if (cancelled()) return false;
        std::string piece;
        const int r = reader.drain(kPiece, &piece, &err, &detail);
        if (r < 0) {
            out->error = err;
            out->detail = detail;
            return false;
        }
        if (r == 0) {
            if (pending) *pending = reader.take_leftover();
            return true;
        }
        if (!stream_piece(fd, sha, written, max_bytes, piece.data(), piece.size(), &out->error,
                          &out->detail)) {
            return false;
        }
        if (options.progress && !options.progress(*written, declared)) {
            out->error = Error::Cancelled;
            set_err(&out->detail, "cancelled by progress callback");
            return false;
        }
    }
}

}  // namespace

namespace {

Result get_to_fd_impl(const Url& url_in, int fd, const Options& options, int64_t max_bytes,
                      int64_t offset) {
    Result result;
    if (fd < 0) {
        result.error = Error::LocalIo;
        set_err(&result.detail, "bad fd");
        return result;
    }
    Url url = url_in;
    // GET is the only method that follows a signed cross-host redirect (M6
    // restore): 301/302/303/307/308, at most kMaxGetRedirects hops. HEAD,
    // PROPFIND, PUT and DELETE keep refusing cross-host hops (request() below):
    // HEAD needs the 3xx to fall back to PROPFIND, and the others must never
    // ship a body or a credential to another origin.
    constexpr int kMaxGetRedirects = 5;
    const Url origin = url;
    int redirects = 0;
    bool auth_stripped = false;
    bool back_to_origin = false;
    std::string redirect_host;
    std::vector<std::string> visited;
    auto url_key = [](const Url& u) {
        return u.scheme + "://" + u.host + ":" + std::to_string(u.port) + u.path + "?" + u.query;
    };
    visited.push_back(url_key(origin));
    Sha256 sha;
    int64_t written = 0;
    auto finish = [&]() -> Result {
        result.redirects = redirects;
        result.auth_stripped = auth_stripped;
        result.back_to_origin = back_to_origin;
        if (!redirect_host.empty()) result.redirect_host = redirect_host;
        return result;
    };
    for (int hop = 0;; ++hop) {
        if (options.cancel && options.cancel->load()) {
            result.error = Error::Cancelled;
            set_err(&result.detail, "cancelled");
            result.bytes_read = written;
            return finish();
        }
        Request request_message;
        request_message.method = "GET";
        request_message.url = url;
        request_message.user_agent = options.user_agent;
        if (offset > 0) {
            // Same-process .part resume: the server answers 206 with the tail,
            // or 200 with the whole resource (the caller detects that case).
            request_message.headers.emplace_back(
                    "Range", "bytes=" + std::to_string(offset) + "-");
        }
        // After a cross-host hop the chain stays unauthenticated: Basic is never
        // re-attached, even if the redirect points back at the origin host.
        if (!auth_stripped && url.has_userinfo) {
            request_message.auth = basic_auth_value(url.user, url.pass);
        }
        if (auth_stripped) {
            // Defence in depth: never forward a cookie or an Authorization header
            // a caller may have staged on the request.
            request_message.headers.erase(
                    std::remove_if(request_message.headers.begin(), request_message.headers.end(),
                                   [](const std::pair<std::string, std::string>& header) {
                                       return iequals(header.first, "authorization") ||
                                              iequals(header.first, "cookie");
                                   }),
                    request_message.headers.end());
        }
        const std::string head = build_request_head(request_message);
        Options meta_opts = options;
        meta_opts.io_timeout_ms = metadata_timeout_for(options);
        const bool allow_pool = options.keepalive && !options.transport_factory;
        const std::string pool_key = pool_key_for(url, request_message.auth);
        std::unique_ptr<Transport> transport;
        std::string pending;
        bool reused = false;
        bool have_head = false;
        Error fail_error = Error::Ok;
        std::string fail_detail;
        for (int attempt_no = 0; attempt_no < 2 && !have_head; ++attempt_no) {
            pending.clear();
            reused = false;
            transport.reset();
            if (allow_pool && acquire_pooled(url, options, pool_key, &transport, &pending)) {
                reused = true;
            } else {
                const Error connect_error =
                        connect_transport(url, options, &transport, &result.detail);
                if (connect_error != Error::Ok) {
                    result.error = connect_error;
                    result.bytes_read = written;
                    return finish();
                }
                pending.clear();
            }
            if (!transport->write_all(head.data(), head.size(),
                                      static_cast<int>(options.io_timeout_ms), &result.detail)) {
                fail_error = Error::SendFailed;
                fail_detail = result.detail;
                transport->close();
                if (reused && attempt_no == 0) continue;
                break;
            }
            fail_error = Error::Ok;
            for (int i = 0; i < 8; ++i) {
                ResponseHead response_head;
                Error head_error = Error::Ok;
                std::string head_detail;
                if (!read_head_buffered(transport.get(), meta_opts, &pending, &response_head,
                                        &head_error, &head_detail, -1)) {
                    fail_error = head_error;
                    fail_detail = head_detail;
                    break;
                }
                if (response_head.status >= 100 && response_head.status < 200) continue;
                result.head = std::move(response_head);
                result.status = result.head.status;
                have_head = true;
                break;
            }
            if (!have_head && fail_error == Error::Ok) {
                fail_error = Error::BadResponse;
                fail_detail = "too many interim responses";
            }
            if (!have_head) {
                transport->close();
                if (reused && attempt_no == 0 && fail_error != Error::Cancelled) continue;
                break;
            }
        }
        if (!have_head) {
            result.error = fail_error;
            result.detail = fail_detail;
            result.bytes_read = written;
            return finish();
        }
        if (result.status == 301 || result.status == 302 || result.status == 303 ||
            result.status == 307 || result.status == 308) {
            const std::string location = result.head.header("Location");
            if (!location.empty()) {
                Url next;
                Error redirect_error = Error::Ok;
                std::string redirect_detail;
                std::string next_host;
                // 303/308 share the 302 policy (the method is already GET).
                const int policy_status =
                        (result.status == 303 || result.status == 308) ? 302 : result.status;
                if (!redirect_target(url, policy_status, location, &next, &redirect_error,
                                     &redirect_detail, true, &next_host)) {
                    result.error = redirect_error;
                    result.detail = redirect_detail;
                    if (!next_host.empty()) redirect_host = next_host;
                    result.bytes_read = written;
                    return finish();
                }
                if (hop >= kMaxGetRedirects) {
                    result.error = Error::TooManyRedirects;
                    set_err(&result.detail, "too many redirects");
                    result.bytes_read = written;
                    return finish();
                }
                const std::string key = url_key(next);
                for (const std::string& seen : visited) {
                    if (seen == key) {
                        result.error = Error::RedirectLoop;
                        set_err(&result.detail, "redirect loop");
                        result.bytes_read = written;
                        return finish();
                    }
                }
                const bool cross_host = !iequals(next.host, url.host) || next.port != url.port;
                if (cross_host) {
                    auth_stripped = true;
                    redirect_host = next.host;
                    if (iequals(next.host, origin.host) && next.port == origin.port) {
                        back_to_origin = true;
                    }
                }
                ++redirects;
                visited.push_back(key);
                if (options.log) {
                    options.log("http_redirect hop=" + std::to_string(redirects) + " status=" +
                                std::to_string(result.status) + " cross_host=" +
                                (cross_host ? "1" : "0") + " auth=" +
                                (auth_stripped ? "stripped" : "kept") + " host=" +
                                mask_host(next.host));
                }
                transport->close();
                transport.reset();
                pending.clear();
                url = next;
                result = Result{};
                continue;
            }
        }
        if (result.status < 200 || result.status >= 300) {
            result.error = Error::HttpStatus;
            set_err(&result.detail, "http status");
            result.bytes_read = written;
            return finish();
        }
        result.content_length = -1;
        if (result.status == 204 || result.status == 304) {
            result.error = Error::Ok;
            result.bytes_read = written;
            result.sha256_hex = sha.hex();
            return finish();
        }
        const std::string transfer_encoding = lower(result.head.header("Transfer-Encoding"));
        const bool chunked = transfer_encoding.find("chunked") != std::string::npos;
        int64_t declared = -1;
        if (!chunked) {
            const std::string content_length = result.head.header("Content-Length");
            if (!content_length.empty()) {
                if (!parse_int64(trim(content_length), &declared) || declared < 0) {
                    result.error = Error::BadResponse;
                    set_err(&result.detail, "bad content-length");
                    result.bytes_read = written;
                    return finish();
                }
            }
        }
        result.content_length = declared;
        Options xfer_opts = options;
        xfer_opts.io_timeout_ms =
                options.transfer_timeout_ms > 0 ? options.transfer_timeout_ms : options.io_timeout_ms;
        if (!stream_body(transport.get(), xfer_opts, chunked, declared, fd, &sha, &written,
                         max_bytes, &result, &pending)) {
            result.bytes_read = written;
            return finish();
        }
        if (declared >= 0 && written != declared) {
            result.error = Error::ContentLengthMismatch;
            set_err(&result.detail, "content-length mismatch");
            result.bytes_read = written;
            return finish();
        }
        result.error = Error::Ok;
        result.bytes_read = written;
        result.sha256_hex = sha.hex();
        if (allow_pool && (chunked || declared >= 0) && pending.empty() && transport &&
            response_allows_keepalive(result.head)) {
            release_pooled(pool_key, options, std::move(transport), pending, true);
        } else if (transport) {
            transport->close();
        }
        return finish();
    }
}

}  // namespace

Result get_to_fd(const Url& url, int fd, const Options& options, int64_t max_bytes) {
    return get_to_fd_impl(url, fd, options, max_bytes, 0);
}

Result get_to_fd_range(const Url& url, int fd, const Options& options, int64_t offset,
                       int64_t max_bytes) {
    return get_to_fd_impl(url, fd, options, max_bytes, offset > 0 ? offset : 0);
}

Result mkcol(const Url& url, const Options& options) {
    Request message;
    message.method = "MKCOL";
    message.url = url;
    return request(message, options);
}

Result remove_resource(const Url& url, const Options& options) {
    Request message;
    message.method = "DELETE";
    message.url = url;
    return request(message, options);
}

// ---------------------------------------------------------------------------
// P1c trash move (WebDAV MOVE)

std::string absolute_url(const Url& url) {
    std::string out = url.scheme;
    out += "://";
    out += url.host_header();
    out += url.path.empty() ? "/" : url.path;
    return out;
}

namespace {

// "/a/b/c.jpg" -> "/a/b"; "/a.jpg" -> "/". A trailing slash is ignored first.
std::string parent_path(const std::string& path) {
    std::string trimmed = path;
    while (trimmed.size() > 1 && trimmed.back() == '/') trimmed.pop_back();
    const size_t slash = trimmed.find_last_of('/');
    if (slash == std::string::npos || slash == 0) return "/";
    return trimmed.substr(0, slash);
}

// Every ancestor of a collection path, shallowest first: "/a/b/c" ->
// ["/a", "/a/b", "/a/b/c"]. The final segment is included because the caller
// passes the *parent* it wants to exist.
std::vector<std::string> collection_chain(const std::string& path) {
    std::vector<std::string> out;
    std::string trimmed = path;
    while (trimmed.size() > 1 && trimmed.back() == '/') trimmed.pop_back();
    if (trimmed.empty() || trimmed == "/") return out;
    size_t pos = 0;
    while (pos < trimmed.size() && out.size() < 16) {
        const size_t slash = trimmed.find('/', pos + 1);
        const std::string prefix =
                slash == std::string::npos ? trimmed : trimmed.substr(0, slash);
        if (prefix.size() > 1) out.push_back(prefix);
        if (slash == std::string::npos) break;
        pos = slash;
    }
    return out;
}

}  // namespace

Request make_move_request(const Url& src, const Url& dst, bool overwrite) {
    Request message;
    message.method = "MOVE";
    message.url = src;
    message.headers.emplace_back("Destination", absolute_url(dst));
    message.headers.emplace_back("Overwrite", overwrite ? "T" : "F");
    // RFC 4918 §9.9.2: MOVE on a non-collection requires Depth: infinity.
    message.headers.emplace_back("Depth", "infinity");
    return message;
}

Url collection_url(const Url& url) {
    Url out = url;
    out.query.clear();
    if (out.path.empty()) {
        out.path = "/";
    } else if (out.path.back() != '/') {
        out.path += '/';
    }
    return out;
}

namespace {

std::string strip_trailing_slashes(std::string path) {
    while (path.size() > 1 && path.back() == '/') path.pop_back();
    return path;
}

// Resolves a Location header the way redirect_target() does, without applying
// any host policy: callers decide what a cross-origin value means.
bool resolve_location(const Url& from, const std::string& location, Url* out) {
    if (location.find("://") != std::string::npos) {
        std::string parse_error;
        return parse_url(location, out, &parse_error);
    }
    *out = from;
    const size_t q = location.find('?');
    const std::string path = location.substr(0, q);
    out->query = q == std::string::npos ? "" : location.substr(q + 1);
    if (path.empty()) return true;
    if (path.front() == '/') {
        out->path = path;
    } else {
        const size_t slash = from.path.rfind('/');
        out->path = from.path.substr(0, slash + 1) + path;
    }
    return true;
}

}  // namespace

Result ensure_collection(const Url& url, const Options& options) {
    const Url collection = collection_url(url);
    Options follow_once = options;
    // One same-origin hop is safe: request() refuses a cross-host Location (so
    // Basic credentials never leave the origin) and HEAD does not reach here.
    // Without it a server that canonicalises MKCOL URLs by redirect answers
    // TooManyRedirects and the whole preview upload fails (t3 F3).
    follow_once.max_redirects = 1;
    Result result = mkcol(collection, follow_once);
    if (result.error == Error::Ok) return result;
    // Already a collection: RFC 4918 §9.3.1 says the server answers 405.
    if (result.status == 405) {
        result.error = Error::Ok;
        result.detail.clear();
        return result;
    }
    // A cross-origin Location is a policy refusal (CrossHostRedirect) and must
    // keep its error: only a plain "this URL moved" answer is tolerable here.
    if ((result.error == Error::HttpStatus || result.error == Error::TooManyRedirects) &&
        (result.status == 301 || result.status == 308)) {
        // A stop, not a failure: the server wants its own spelling of this very
        // collection. Same scheme/host/port and the same path modulo slashes is
        // the only tolerated shape.
        const std::string location = trim(result.head.header("Location"));
        Url target;
        if (!location.empty() && resolve_location(collection, location, &target) &&
            iequals(target.scheme, collection.scheme) && iequals(target.host, collection.host) &&
            target.port == collection.port &&
            strip_trailing_slashes(target.path) == strip_trailing_slashes(collection.path)) {
            result.error = Error::Ok;
            result.detail.clear();
            return result;
        }
        set_err(&result.detail, location.empty() ? "mkcol redirect without location"
                                                 : "mkcol redirect elsewhere");
        result.error = Error::HttpStatus;
        return result;
    }
    return result;
}

Result ensure_collection_path(const Url& url, const Options& options) {
    Result result;
    const std::vector<std::string> chain = collection_chain(url.path);
    for (const std::string& path : chain) {
        Url step = url;
        step.path = path;
        step.query.clear();
        result = ensure_collection(step, options);
        if (result.error != Error::Ok) return result;
    }
    return result;
}

Result ensure_sidecar_parent(const Url& file, const Options& options) {
    const std::string& path = file.path;
    const size_t leaf = path.rfind('/');
    size_t start = path.rfind("/.mgs-meta/");
    const size_t preview = path.rfind("/.mgs-previews/");
    if (preview != std::string::npos && (start == std::string::npos || preview > start)) {
        start = preview;
    }
    Result result;
    if (start == std::string::npos || leaf + 1 >= path.size() ||
        path.find("/../") != std::string::npos || path.find("/./") != std::string::npos) {
        result.error = Error::BadPath;
        return result;
    }
    Url dir = file;
    dir.query.clear();
    const size_t first = path.find('/', start + 1);
    // Preview mirrors require all parent collections to be discoverable even
    // when the backend accepts a leaf MKCOL with missing ancestors.
    if (start != preview) {
        dir.path = path.substr(0, leaf);
        result = ensure_collection(dir, options);
        if (first == leaf || result.error == Error::Ok ||
            (result.status != 404 && result.status != 409)) return result;
    }
    for (size_t end = first; end <= leaf; end = path.find('/', end + 1)) {
        dir.path = path.substr(0, end);
        result = ensure_collection(dir, options);
        if (result.error != Error::Ok || end == leaf) break;
    }
    return result;
}

Result move_request(const Url& src, const Url& dst, const Options& options, bool overwrite) {
    Result result;
    if (src.path.empty() || src.path == "/" || dst.path.empty() || dst.path == "/") {
        result.error = Error::BadPath;
        set_err(&result.detail, "bad move path");
        return result;
    }
    if (!iequals(src.scheme, dst.scheme) || !iequals(src.host, dst.host) ||
        src.port != dst.port) {
        // A cross-origin Destination would hand Basic credentials to a third
        // party: refuse before the first byte leaves.
        result.error = Error::InvalidUrl;
        set_err(&result.detail, "cross-origin move destination");
        return result;
    }
    Url target = dst;
    // The destination is authorized like the source: same account, same move.
    if (!target.has_userinfo) {
        target.user = src.user;
        target.pass = src.pass;
        target.has_userinfo = src.has_userinfo;
    }
    // <root>_trash/<album>/<file>: every missing collection must exist first,
    // otherwise WebDAV answers 409 Conflict.
    Url parent = target;
    parent.path = parent_path(target.path);
    parent.query.clear();
    Result ensured = ensure_collection_path(parent, options);
    if (ensured.error != Error::Ok) {
        ensured.detail = ensured.detail.empty() ? std::string("mkcol failed")
                                                : ("mkcol " + ensured.detail);
        return ensured;
    }
    // MOVE is not retried across redirects: the Destination header is absolute
    // and would not follow the rewritten request line.
    Options no_redirect = options;
    no_redirect.max_redirects = 0;
    result = request(make_move_request(src, target, overwrite), no_redirect);
    if (result.error == Error::HttpStatus && result.status == 412) {
        set_err(&result.detail, "destination exists");
    }
    return result;
}

// ---------------------------------------------------------------------------
// PROPFIND payload parsing

namespace {

std::string decode_entities(const std::string& text) {
    std::string out;
    out.reserve(text.size());
    for (size_t i = 0; i < text.size(); ++i) {
        if (text[i] != '&') {
            out.push_back(text[i]);
            continue;
        }
        const size_t semicolon = text.find(';', i + 1);
        if (semicolon == std::string::npos || semicolon - i > 12) {
            out.push_back(text[i]);
            continue;
        }
        const std::string entity = text.substr(i + 1, semicolon - i - 1);
        bool handled = true;
        if (entity == "amp") {
            out.push_back('&');
        } else if (entity == "lt") {
            out.push_back('<');
        } else if (entity == "gt") {
            out.push_back('>');
        } else if (entity == "quot") {
            out.push_back('"');
        } else if (entity == "apos") {
            out.push_back('\'');
        } else if (entity.size() > 1 && entity.front() == '#') {
            int base = 10;
            size_t index = 1;
            if (entity[1] == 'x' || entity[1] == 'X') {
                base = 16;
                index = 2;
            }
            const long value = std::strtol(entity.c_str() + index, nullptr, base);
            if (value > 0 && value < 0x110000) {
                if (value < 0x80) {
                    out.push_back(static_cast<char>(value));
                } else if (value < 0x800) {
                    out.push_back(static_cast<char>(0xC0 | (value >> 6)));
                    out.push_back(static_cast<char>(0x80 | (value & 0x3F)));
                } else if (value < 0x10000) {
                    out.push_back(static_cast<char>(0xE0 | (value >> 12)));
                    out.push_back(static_cast<char>(0x80 | ((value >> 6) & 0x3F)));
                    out.push_back(static_cast<char>(0x80 | (value & 0x3F)));
                } else {
                    out.push_back(static_cast<char>(0xF0 | (value >> 18)));
                    out.push_back(static_cast<char>(0x80 | ((value >> 12) & 0x3F)));
                    out.push_back(static_cast<char>(0x80 | ((value >> 6) & 0x3F)));
                    out.push_back(static_cast<char>(0x80 | (value & 0x3F)));
                }
            } else {
                handled = false;
            }
        } else {
            handled = false;
        }
        if (handled) {
            i = semicolon;
        } else {
            out.push_back(text[i]);
        }
    }
    return out;
}

bool is_name_char(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' ||
           c == '-' || c == ':' || c == '.';
}

// Finds the next <prefix:local> element at or after start; returns its inner
// text (child tags included) and the offset just past the closing tag.
bool find_element(const std::string& xml, const std::string& local, size_t start,
                  std::string* text, size_t* next) {
    const std::string lowered = lower(xml);
    size_t pos = start;
    while ((pos = lowered.find('<', pos)) != std::string::npos) {
        size_t cursor = pos + 1;
        if (cursor >= xml.size()) return false;
        if (xml[cursor] == '/' || xml[cursor] == '?' || xml[cursor] == '!') {
            pos = cursor;
            continue;
        }
        size_t name_end = cursor;
        while (name_end < xml.size() && is_name_char(xml[name_end])) ++name_end;
        const std::string qualified = xml.substr(cursor, name_end - cursor);
        const size_t colon = qualified.rfind(':');
        const std::string local_name =
                colon == std::string::npos ? qualified : qualified.substr(colon + 1);
        if (iequals(local_name, local)) {
            const size_t gt = xml.find('>', name_end);
            if (gt == std::string::npos) return false;
            if (gt > name_end && xml[gt - 1] == '/') {
                *text = "";
                *next = gt + 1;
                return true;
            }
            const size_t close = lowered.find("</", gt + 1);
            const size_t text_end = close == std::string::npos ? xml.size() : close;
            *text = xml.substr(gt + 1, text_end - gt - 1);
            *next = text_end;
            return true;
        }
        pos = name_end;
    }
    return false;
}

}  // namespace

bool parse_quota(const std::string& xml, Quota* out) {
    Quota quota;
    std::string text;
    size_t next = 0;
    if (find_element(xml, "quota-available-bytes", 0, &text, &next)) {
        int64_t value = 0;
        if (parse_int64(trim(text), &value)) {
            quota.available = value;
            quota.present = true;
        }
    }
    if (find_element(xml, "quota-used-bytes", 0, &text, &next)) {
        int64_t value = 0;
        if (parse_int64(trim(text), &value)) {
            quota.used = value;
            quota.present = true;
        }
    }
    *out = quota;
    return quota.present;
}

bool parse_getcontentlength(const std::string& xml, int64_t* out) {
    std::string text;
    size_t next = 0;
    if (!find_element(xml, "getcontentlength", 0, &text, &next)) return false;
    int64_t value = 0;
    if (!parse_int64(trim(text), &value) || value < 0) return false;
    *out = value;
    return true;
}

std::vector<std::string> parse_hrefs(const std::string& xml) {
    std::vector<std::string> hrefs;
    std::string text;
    size_t next = 0;
    while (find_element(xml, "href", next, &text, &next)) {
        hrefs.push_back(decode_entities(trim(text)));
    }
    return hrefs;
}

std::string href_path(const std::string& href) {
    std::string value = trim(href);
    const size_t scheme = value.find("://");
    if (scheme != std::string::npos) {
        const size_t slash = value.find('/', scheme + 3);
        value = slash == std::string::npos ? "/" : value.substr(slash);
    }
    return percent_decode(value);
}

const char* error_name(Error error) {
    switch (error) {
        case Error::Ok: return "Ok";
        case Error::InvalidUrl: return "InvalidUrl";
        case Error::UnsupportedScheme: return "UnsupportedScheme";
        case Error::BadPath: return "BadPath";
        case Error::TlsUnavailable: return "TlsUnavailable";
        case Error::TlsHandshake: return "TlsHandshake";
        case Error::TlsVerify: return "TlsVerify";
        case Error::ResolveFailed: return "ResolveFailed";
        case Error::ConnectFailed: return "ConnectFailed";
        case Error::Timeout: return "Timeout";
        case Error::SendFailed: return "SendFailed";
        case Error::RecvFailed: return "RecvFailed";
        case Error::BadResponse: return "BadResponse";
        case Error::HeaderTooLarge: return "HeaderTooLarge";
        case Error::BodyTooLarge: return "BodyTooLarge";
        case Error::TooManyRedirects: return "TooManyRedirects";
        case Error::CrossHostRedirect: return "CrossHostRedirect";
        case Error::HttpStatus: return "HttpStatus";
        case Error::QuotaAbsent: return "QuotaAbsent";
        case Error::LocalIo: return "LocalIo";
        case Error::Cancelled: return "Cancelled";
        case Error::ContentLengthMismatch: return "ContentLengthMismatch";
        case Error::InsecureRedirect: return "InsecureRedirect";
        case Error::RedirectLoop: return "RedirectLoop";
    }
    return "Unknown";
}

bool quota_probe_reachable(const Result& result) {
    // QuotaAbsent is produced only after a successful 2xx PROPFIND whose body
    // carries no RFC 4331 properties, so the server is up and answered us.
    return result.error == Error::Ok || result.error == Error::QuotaAbsent;
}

}  // namespace mgs::dav
