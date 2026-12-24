// M2 WebDAV client for the native engine.
//
// Self-contained C++20: URL handling, HTTP/1.1 request/response, RFC 4331
// quota parsing, streaming PUT and SHA-256. TLS is loaded lazily through
// dlopen("libssl.so"/"libcrypto.so"); the library is never a NEEDED dependency.
// Certificate verification is always PEER (system trust store) *and* the peer
// certificate must match the expected host (DNS via SSL_set1_host, IP literals
// via X509_VERIFY_PARAM_set1_ip_asc); a missing symbol fails closed.
//
// Nothing here touches the network on its own: callers pass a URL and the
// client only talks to it. Credentials never appear in Result::detail.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>
#include <utility>
#include <vector>

// Forward declaration for the DNS test seam below (POSIX netdb.h and
// winsock2/ws2tcpip both define this struct; the header itself stays
// platform-free).
struct addrinfo;

namespace mgs::dav {

// Stable error codes. Values are append-only: never renumber, only add.
enum class Error {
    Ok = 0,
    InvalidUrl,         // malformed URL (missing scheme/host, bad port)
    UnsupportedScheme,  // not http/https
    BadPath,            // "..", empty segment, or absolute media path
    TlsUnavailable,     // libssl/libcrypto missing or missing symbols
    TlsHandshake,       // SSL_connect / SSL_write / SSL_read failed
    TlsVerify,          // certificate verification failed
    ResolveFailed,      // getaddrinfo failed
    ConnectFailed,      // TCP connect failed or refused
    Timeout,            // connect/read/write deadline expired
    SendFailed,         // send/write error
    RecvFailed,         // recv/read error or unexpected EOF
    BadResponse,        // malformed status line or headers
    HeaderTooLarge,     // response head above Options::max_header_bytes
    BodyTooLarge,       // response body above Options::max_body_bytes
    TooManyRedirects,   // more than Options::max_redirects hops
    CrossHostRedirect,  // redirect to another host or https -> http
    HttpStatus,         // final status outside 2xx
    QuotaAbsent,        // PROPFIND body has no RFC 4331 quota fields
    LocalIo,            // local file read/lseek failure
    Cancelled,          // Options::cancel or progress callback asked to stop
    ContentLengthMismatch,  // GET body length differs from the advertised Content-Length
    InsecureRedirect,   // GET redirect target is not https (credentials would leak)
    RedirectLoop,       // GET redirect chain revisited a URL it already fetched
};

const char* error_name(Error error);

// ---------------------------------------------------------------------------
// URL

struct Url {
    std::string scheme;  // "http" or "https" (lowercase)
    std::string user;    // decoded userinfo user ("" when absent)
    std::string pass;    // decoded userinfo password
    bool has_userinfo = false;
    std::string host;    // lowercase, IPv6 without brackets
    int port = 0;
    std::string path;   // percent-encoded path, always starts with '/'
    std::string query;  // raw text after '?' ("" when absent)

    bool tls() const { return scheme == "https"; }
    int default_port() const { return tls() ? 443 : 80; }
    // "host" or "host:port" (IPv6 bracketed), default port omitted.
    std::string host_header() const;
    // path[?query] as sent on the request line.
    std::string target() const;
};

bool parse_url(const std::string& text, Url* out, std::string* err);

// Ensures a leading '/', drops trailing '/' (except for "/"), collapses "//".
std::string normalize_root(const std::string& root);

// Display name of a media path: the last component of a relative or absolute
// path, split on BOTH separators ('/' and '\\', so a Windows-style fixture
// works too). Never returns a separator, a "." / ".." component, or control
// bytes; an empty result means "no usable name". The result is capped at
// kBasenameMaxBytes so one hostile name cannot inflate /status; when the cap
// splits a UTF-8 sequence the trailing partial bytes are dropped, so the
// returned string is always valid UTF-8. This is the ONLY place a device file
// name is derived for /status (items[].name) - callers must never hand a full
// path to the JSON serializer.
constexpr size_t kBasenameMaxBytes = 96;
std::string path_basename(const std::string& path);

// RFC 3986 percent-encoding of one UTF-8 segment: unreserved kept, all other
// bytes %XX (uppercase). '#' and '?' are encoded.
std::string encode_segment(const std::string& text);

// Encodes every segment of a path, preserving '/'.
std::string encode_path(const std::string& path);

// root + encoded relative media path. Rejects absolute paths, "." / ".." and
// empty segments (path traversal guard). On success *out starts with '/'.
bool join_media_path(const std::string& root, const std::string& rel, std::string* out,
                     std::string* err);

std::string base64_encode(const std::string& data);
std::string basic_auth_value(const std::string& user, const std::string& pass);

// Masks the password in a URL: "https://u:p@h/x" -> "https://u:***@h/x".
// Also masks a bare "user:pass" userinfo form. Never returns the password.
std::string redact_url(const std::string& url);

// Masks a host for logs so a redirect target can be named without publishing the
// exact bucket endpoint: "ykj-eos-wx2-01.eos-wuxi-3.cmecloud.cn" becomes
// "ykj***.cmecloud.cn". IP literals keep their first octet ("192.***"); an empty
// host becomes "***". Never returns more than three labels.
std::string mask_host(const std::string& host);

// ---------------------------------------------------------------------------
// SHA-256 (streaming, no OpenSSL dependency)

class Sha256 {
  public:
    Sha256();
    void update(const void* data, size_t len);
    void final(unsigned char out[32]);
    std::string hex();  // final() + lowercase hex
    static std::string hex_of(const void* data, size_t len);

  private:
    void block(const unsigned char* p);
    uint32_t state_[8];
    uint64_t bits_ = 0;
    unsigned char buffer_[64];
    size_t used_ = 0;
    bool finalized_ = false;
};

// Streams fd from offset 0, reading exactly size bytes (64 KiB chunks).
bool sha256_fd(int fd, int64_t size, std::string* hex, std::atomic<bool>* cancel,
               Error* err, std::string* detail);

// ---------------------------------------------------------------------------
// Transport: the only place that talks to a socket. Tests provide an in-memory
// implementation; production uses the socket/TLS transports below.

class Transport {
  public:
    virtual ~Transport() = default;
    // >0 bytes, 0 clean EOF, -1 error, -2 timeout.
    virtual int read_some(void* buf, size_t len, int timeout_ms, std::string* err) = 0;
    virtual bool write_all(const void* data, size_t len, int timeout_ms, std::string* err) = 0;
    virtual void close() = 0;
};

bool tls_available();
void close_all_sockets();  // test helper: no-op on POSIX

// ---------------------------------------------------------------------------
// TLS host binding (RFC 6125 / RFC 2818). Chain verification alone accepts any
// CA-signed certificate, including one issued for another domain, so the peer
// certificate is also bound to the expected host before the handshake.

// DNS name vs IPv4/IPv6 literal. Url::host never carries IPv6 brackets.
enum class HostKind { Dns, Ipv4, Ipv6 };
HostKind classify_host(const std::string& host);

// Symbols needed to bind a host; injectable so host tests exercise the
// fail-closed paths without libssl.
struct TlsHostBindApi {
    int (*set1_host)(void* ssl, const char* host) = nullptr;         // libssl
    void* (*get0_param)(const void* ssl) = nullptr;                  // libssl
    int (*param_set1_ip_asc)(void* param, const char* ip) = nullptr; // libcrypto
};

enum class HostBindResult {
    Ok,
    Unavailable,  // a required symbol is missing: fail closed, no handshake
    Failed,       // the call rejected the host/param
};

// Binds host to ssl before SSL_connect: DNS uses SSL_set1_host, IP literals use
// X509_VERIFY_PARAM_set1_ip_asc(SSL_get0_param(ssl), ip) so BoringSSL checks the
// SAN IP during the handshake. *detail names the missing symbol or failed call
// and never contains credentials.
HostBindResult bind_expected_host(const TlsHostBindApi& api, void* ssl, const std::string& host,
                                  std::string* detail);

// ---------------------------------------------------------------------------
// TLS trust anchors (Android system store)
//
// Android has no /etc/ssl/certs: BoringSSL's default verify paths load nothing,
// so every public HTTPS request fails with TlsVerify. The system anchors live as
// individual PEM files under /apex/com.android.conscrypt/cacerts (preferred)
// and /system/etc/security/cacerts (fallback). They are injected into a private
// X509_STORE that is attached to every SSL_CTX. Certificate content and URL
// credentials never reach the log.

// Symbols needed to build the trust store; injectable so host tests exercise
// directory scanning, bad-PEM skipping and duplicate handling without libssl.
struct TrustAnchorApi {
    void* (*store_new)() = nullptr;                                    // libcrypto
    void (*store_free)(void* store) = nullptr;                         // libcrypto
    int (*store_add_cert)(void* store, void* cert) = nullptr;          // libcrypto
    int (*store_load_locations)(void* store, const char* file, const char* dir) = nullptr;
    void* (*bio_new_mem_buf)(const void* data, int len) = nullptr;     // libcrypto
    int (*bio_free)(void* bio) = nullptr;                              // libcrypto
    void* (*pem_read_bio_x509)(void* bio, void** x, void* cb, void* u) = nullptr;
    void (*x509_free)(void* cert) = nullptr;                           // libcrypto
};

struct TrustAnchorStats {
    bool store_ready = false;
    int loaded = 0;    // certificates added; -1 when only store_load_locations worked
    int skipped = 0;   // unreadable/bad-PEM/duplicate entries
    std::string source;  // directory that supplied the anchors ("" when none)
    std::string detail;  // short diagnostic, no certificate bytes
};

// Tries each directory in order, reading every regular file as PEM and adding
// it to a fresh X509_STORE. The first directory with at least one usable
// certificate wins; individual bad files are skipped. When nothing loads and
// store_load_locations is available it is used as a hashed-directory fallback.
// On success *store_out receives the store (caller owns it); on failure the
// store is freed and *store_out is null.
bool load_trust_anchors(const TrustAnchorApi& api, const std::vector<std::string>& dirs,
                        TrustAnchorStats* out, void** store_out = nullptr);

// "20 X509_V_ERR_UNABLE_TO_GET_ISSUER_CERT_LOCALLY"; 0 -> "0 X509_V_OK";
// unknown values keep the number with X509_V_ERR_UNKNOWN.
std::string x509_verify_error_text(long code);

// "tls_ca ok=1 source=... ca_loaded=145 ca_skipped=0" (never certificate content).
std::string format_trust_stats(const TrustAnchorStats& stats);

// ---------------------------------------------------------------------------
// HTTP

struct Options {
    int64_t connect_timeout_ms = 10000;
    // Fallback read/write deadline for requests that do not fall into one of
    // the specialized buckets below (also keeps old host tests working).
    int64_t io_timeout_ms = 30000;
    // Idle read deadline for short metadata requests (HEAD/PROPFIND/MKCOL/
    // DELETE/OPTIONS and small in-memory bodies). 0 = io_timeout_ms.
    int64_t metadata_timeout_ms = 0;
    // Idle read deadline for response bodies streamed to disk (GET). 0 =
    // io_timeout_ms.
    int64_t transfer_timeout_ms = 0;
    // Socket write deadline for the request head (and small request bodies).
    // 0 = io_timeout_ms.
    int64_t head_write_timeout_ms = 0;
    // Deadline for waiting for the server's response after a PUT body was
    // fully handed to the socket. A server may merge/commit a large file after
    // receiving the last byte (nginx dav, sync uploads, video transcodes); the
    // fixed 30 s io timeout used to abort perfectly healthy uploads while the
    // server was still committing them. 0 = automatic dynamic budget:
    //   floor + body_size / response_min_bps, capped at cap.
    int64_t response_timeout_ms = 0;
    int64_t response_timeout_floor_ms = 120000;
    int64_t response_timeout_min_bps = 65536;  // bytes per second
    int64_t response_timeout_cap_ms = 6LL * 3600 * 1000;
    int64_t upload_idle_timeout_ms = 120000;
    int64_t upload_timeout_ms = 0;  // whole-body deadline; 0 = no total limit
    // HTTP/1.1 connection reuse for the real socket/TLS transport. Disabled
    // automatically when transport_factory is set (scripted test transports
    // are single-use by contract).
    bool keepalive = true;
    int64_t keepalive_idle_ms = 45000;
    int keepalive_max_idle = 8;
    size_t max_header_bytes = 64 * 1024;
    size_t max_body_bytes = 8 * 1024 * 1024;
    int max_redirects = 3;
    std::string user_agent = "mgs-engine/1";
    std::atomic<bool>* cancel = nullptr;
    // Called after each uploaded chunk (sent, total); return false to cancel.
    std::function<bool(int64_t sent, int64_t total)> progress;
    bool expect_continue = true;
    int64_t continue_wait_ms = 1000;
    // Optional diagnostic sink (engine.log in production, captured in tests).
    // Lines are short and credential-free: tls_ca / tls_verify / http_redirect.
    std::function<void(const std::string&)> log;
    // Test seam: when set, every hop is served by this factory instead of a real
    // socket/TLS connection. Production leaves it empty. A null return fails the
    // hop with ConnectFailed and the factory's message as detail.
    std::function<std::unique_ptr<Transport>(const Url&, std::string*)> transport_factory;
    // Test seam for DNS: when set, used instead of getaddrinfo() for the connect
    // path. rc is a getaddrinfo-style return code; on 0 the callback must store
    // a freeaddrinfo()-compatible list in *res. Production leaves it empty.
    std::function<int(const char* host, const char* service, const struct addrinfo* hints,
                      struct addrinfo** res)> resolve;
    // Native UDP DNS fallback servers ("1.2.3.4" or "1.2.3.4:5353"); empty uses
    // default_dns_servers(). The ":port" form exists so host tests can point the
    // fallback at a loopback server instead of the privileged port 53.
    std::vector<std::string> dns_servers;
    // Per-server receive deadline for the fallback (short on purpose: a blocked
    // resolver must not eat the whole connect budget). Still bounded by
    // connect_timeout_ms.
    int64_t dns_query_timeout_ms = 1000;
    // Test seam for the DNS cache TTL: production uses steady_clock.
    std::function<int64_t()> clock_ms;
};

struct Request {
    std::string method;  // PROPFIND / HEAD / PUT / MKCOL / DELETE / MOVE
    Url url;
    std::vector<std::pair<std::string, std::string>> headers;
    const void* body = nullptr;  // small in-memory body (PROPFIND)
    size_t body_len = 0;
    int body_fd = -1;  // streaming body (PUT); rewound with lseek before sending
    int64_t body_size = -1;
    bool expect_continue = false;
    std::string auth;          // pre-built Authorization value
    std::string user_agent;    // defaults to "mgs-engine/1"
    // Bounded GETs of sidecars may resolve to signed HTTPS storage URLs.
    bool sidecar_get = false;
};

struct ResponseHead {
    int status = 0;
    std::string reason;
    bool http10 = false;  // status line was HTTP/1.0
    std::vector<std::pair<std::string, std::string>> headers;

    // Case-insensitive; first value wins.
    std::string header(const std::string& name) const;
    std::vector<std::string> header_all(const std::string& name) const;
};

struct Quota {
    bool present = false;
    int64_t available = -1;
    int64_t used = -1;
};

struct Result {
    Error error = Error::Ok;
    int status = 0;
    ResponseHead head;
    std::string body;
    std::string detail;     // short, credential-free
    std::string sha256_hex; // filled by put_file
    Quota quota;            // filled by propfind_quota
    int64_t content_length = -1;  // filled by propfind_resource (DAV:getcontentlength)
    // Byte accounting for request bodies (t24): local bytes read from the body
    // fd and bytes actually handed to the transport (TLS/socket). They differ
    // only on a short read or a write error; both are reported so the queue can
    // log real network traffic instead of guessing from the file size.
    int64_t bytes_read = 0;
    int64_t bytes_sent = 0;
    // GET redirect accounting (t35). redirect_host is the raw target host of the
    // hop that was refused or followed across hosts; mask it with mask_host()
    // before logging. auth_stripped is set once Basic was dropped for a
    // cross-host hop (it is never re-attached, even if the chain returns to the
    // origin host, which sets back_to_origin).
    std::string redirect_host;
    int redirects = 0;
    bool auth_stripped = false;
    bool back_to_origin = false;
};

// Deadline for waiting for a PUT response after the body was sent. Explicit
// response_timeout_ms wins; otherwise floor + size/rate (rate is bytes/s from
// response_timeout_min_bps) capped at response_timeout_cap_ms.
int64_t put_response_timeout_ms(const Options& options, int64_t body_size);
// Metadata read deadline (metadata_timeout_ms > 0 ? it : io_timeout_ms).
int64_t metadata_timeout_for(const Options& options);

std::string build_request_head(const Request& request);

// Reads exactly one head (1xx included, status 100..199 returned as-is).
// timeout_ms < 0 means Options::io_timeout_ms; a timeout returns false with
// *err = Error::Timeout.
bool read_head(Transport* transport, const Options& options, ResponseHead* out, Error* err,
               std::string* detail, int timeout_ms = -1);
// Reads one head (skipping 1xx) plus its body. no_body is true for HEAD.
bool read_response(Transport* transport, const Options& options, bool no_body, Result* out);
// Reads the body for an already-parsed head (out->head must be set).
bool read_body(Transport* transport, const Options& options, bool no_body, Result* out);

// Same-host 301/302/307 only by default; rejects https -> http and other hosts.
// allow_cross_host enables the GET policy: a cross-host target is followed only
// when it is https, and its userinfo is cleared so no Basic header is sent.
// *target_host receives the raw target host on every cross-host outcome (also
// when refused) so callers can log it masked.
bool redirect_target(const Url& from, int status, const std::string& location, Url* out,
                     Error* err, std::string* detail, bool allow_cross_host = false,
                     std::string* target_host = nullptr);

// Full exchange (connect, TLS, expect-100, body streaming, redirects).
Result request(const Request& request, const Options& options);

// ---------------------------------------------------------------------------
// DNS resolution policy (used by connect_transport, host-tested through
// Options::resolve). A phone that just switched Wi-Fi/mobile, or that boots and
// probes before netd is ready, sees getaddrinfo fail transiently; resolving
// once and reporting ResolveFailed leaves /status wrong for minutes.

// True for a getaddrinfo code that is worth another attempt: EAI_AGAIN,
// EAI_NONAME/EAI_NODATA and EAI_FAIL. Bad flags, an unsupported family or an
// out-of-memory code is not retried.
bool gai_transient(int gai_rc);
// Backoff before attempt n (n >= 1): attempt 1 is immediate, then 150 ms, then
// 400 ms.
int gai_retry_delay_ms(int attempt);
// Short, credential-free name for a getaddrinfo code: "again", "noname",
// "fail", "service", "memory", "family", "socktype", "badflags", "system",
// "ok", or "rc_<n>". Safe for engine.log and /status last_error.
std::string gai_code_name(int gai_rc);
// Resolves url.host:url.port for connect(): AF_UNSPEC first, then an AF_INET
// fallback when that yields no usable answer (Android's resolver often answers
// AF_UNSPEC with EAI_NONAME while it still has no IPv6 route). Up to 3 attempts
// with the backoff above, never sleeping past Options::connect_timeout_ms. On
// success *out holds a freeaddrinfo()-compatible list; on failure *out_rc is the
// last getaddrinfo code (0 when every call succeeded but returned no address).
bool resolve_host_for_connect(const Url& url, const Options& options,
                              struct addrinfo** out, int* out_rc);

// ---------------------------------------------------------------------------
// DNS answer cache + native UDP A-record fallback
//
// Some Android builds (MIUI gallery process behind an EasyTier/VPN uid route)
// accept packets but answer every getaddrinfo with EAI_NODATA for minutes,
// while a raw UDP query to a public resolver still works from the same socket
// namespace. Restarting the app "fixes" getaddrinfo, so it is the process-local
// resolver state that goes stale, not the network. The portable cure is a
// last-resort RFC 1035 A query sent directly to a DNS server, exactly like the
// Java client already does, plus a short TTL cache so a working answer is not
// re-derived per request.
//
// TLS SNI and the HTTP Host header are unaffected: only connect() receives the
// resolved IPv4 address, url.host keeps the DNS name for certificate binding
// (SSL_set1_host) and virtual-host routing.

// Cache lifetime for a system-resolver answer (positive A record TTLs clamp
// into [kDnsMinTtlS, kDnsMaxTtlS], which also bound the cache). The cache is
// invalidated on connect failure, so a network switch cannot pin a dead IP.
constexpr int64_t kDnsCacheTtlMs = 300 * 1000;
constexpr int kDnsMinTtlS = 30;
constexpr int kDnsMaxTtlS = 300;

// Public resolvers tried by the fallback, in order: the two low-latency
// domestic ones first (1.1.1.1/8.8.8.8 are commonly blocked or slow on
// mainland mobile networks), then the two global ones.
std::vector<std::string> default_dns_servers();

void dns_cache_clear();
size_t dns_cache_size();
// True when host has an unexpired entry; *ip receives it.
bool dns_cache_lookup(const std::string& host, int64_t now_ms, std::string* ip);
void dns_cache_store(const std::string& host, const std::string& ip, int64_t ttl_ms,
                     int64_t now_ms);
void dns_cache_invalidate(const std::string& host);

struct DnsAnswer {
    std::string ip;       // dotted IPv4
    int ttl_s = 0;        // clamped to [kDnsMinTtlS, kDnsMaxTtlS]
    std::string server;   // "ip[:port]" that answered
    int64_t elapsed_ms = 0;
};

// Parses one DNS reply for an A record: id must match, QR=1, RCODE=0, and the
// first answer with type=1/class=1/rdlength=4 wins. Names are skipped with
// compression-pointer awareness, so a CNAME chain (type=5 answers, 0xC0 names)
// is walked instead of being mistaken for a name to decode. False on a short
// packet, a mismatched id, a non-zero RCODE or no A record.
bool dns_message_parse_a(const unsigned char* data, size_t len, unsigned short id,
                         std::string* ip, int* ttl_s);

// One A query over UDP to server ("1.2.3.4" or "1.2.3.4:5353"), no retry.
// timeout_ms bounds send+receive; replies with another transaction id are
// ignored until the deadline. False on any socket error or timeout.
bool dns_udp_query_a(const std::string& host, const std::string& server, int timeout_ms,
                     unsigned short id, DnsAnswer* out);

// Resolution order for connect(): fresh cache entry -> system getaddrinfo
// (retries + AF_INET fallback) -> native UDP A fallback. *used_cache reports
// that the address list came from the cache (the caller drops it and retries
// once when connect then fails, because a switched network can invalidate a
// still-unexpired answer). *out_rc carries the system resolver's code when
// every path failed.
bool resolve_for_connect(const Url& url, const Options& options, struct addrinfo** out,
                         int* out_rc, bool* used_cache);

// ---------------------------------------------------------------------------
// High-level operations (all synchronous, no retries; M3 adds the queue)

Result propfind_quota(const Url& url, const Options& options);
// True when a quota probe proves the endpoint answers: the PROPFIND returned a
// 2xx (Error::Ok with RFC 4331 fields, or Error::QuotaAbsent when the server
// simply has no quota properties). Every transport, TLS, DNS or HTTP failure
// (401/403/404/5xx/timeout...) is NOT reachable. Callers that publish
// connectivity (/status webdav.reachable) must use this instead of
// quota.present: a missing quota is a limited server, not an offline one.
bool quota_probe_reachable(const Result& result);
// PROPFIND Depth:0 for one resource; fills Result::content_length from
// DAV:getcontentlength. Never lists a collection.
Result propfind_resource(const Url& url, const Options& options);
// The exact PROPFIND request used above (Depth:0, DAV:getcontentlength only);
// exposed so host tests can assert the method/depth/body.
Request make_propfind_resource_request(const Url& url);
// PROPFIND Depth:1 listing used by M6 restore: DAV:resourcetype + getcontentlength
// so a collection can be walked without a second round trip per entry.
Request make_propfind_list_request(const Url& url, int depth);
Result propfind_list(const Url& url, int depth, const Options& options);
Result head_request(const Url& url, const Options& options);
// Streams fd (size bytes) after computing SHA-256; Result::sha256_hex is set.
Result put_file(const Url& url, int fd, int64_t size, const Options& options);

// Two-phase PUT (t2): put_file_begin connects, sends the request head and the
// whole body (hashing it) and then returns WITHOUT waiting for the server's
// final response when the body was fully sent. In that case result.error is
// Ok, result.status is 0 and *session is non-null; the caller may hand the
// session to a background thread and call put_file_complete() later. The
// session borrows fd until put_file_complete() returns (it must stay open in
// case a redirect requires re-sending the body). If the server answered before
// the body was complete (expect-100 rejection) or any error occurred, status
// is final and *session is null. put_file() is exactly begin + complete.
struct PutSession {
    Url url;
    Request request;
    std::unique_ptr<Transport> transport;
    std::string pending;
    std::string pool_key;
    std::string digest;
    int64_t bytes_read = 0;
    int64_t bytes_sent = 0;
    int64_t t_start = 0;
    int64_t t_connected = 0;
    int64_t t_sent = 0;
    int hop = 0;
    ~PutSession();  // closes the transport when the session is dropped
};
struct PutBegin {
    Result result;
    std::unique_ptr<PutSession> session;
};
PutBegin put_file_begin(const Url& url, int fd, int64_t size, const Options& options);
// Waits for the final response of a session returned by put_file_begin (with
// the dynamic post-body response budget), follows same-host redirects and
// returns the final Result. The session is consumed. Result::bytes_sent is the
// bytes already reported by put_file_begin; callers must not add it twice.
Result put_file_complete(std::unique_ptr<PutSession> session, const Options& options);
// GET that streams the body into fd (64 KiB chunks) instead of buffering it, so
// a multi-gigabyte restore never sits in memory. Redirects (301/302/303/307/308,
// at most kGetMaxRedirects=5 hops) are followed: same-host hops keep Basic,
// cross-host hops require an https target and drop Authorization/Cookie for the
// rest of the chain (never re-attached, even when the chain returns to the
// origin). A repeated URL is Error::RedirectLoop, a non-https cross-host target
// is Error::InsecureRedirect, more hops are Error::TooManyRedirects. Only the
// final 200 is written to fd. When that response advertises Content-Length the
// body must match it exactly (Error::ContentLengthMismatch); otherwise the body
// is read until EOF. max_bytes > 0 caps the body (Error::BodyTooLarge). The body
// is hashed while it is written: Result::sha256_hex describes exactly the bytes
// handed to fd, Result::bytes_read is their count and Result::content_length is
// the advertised length (-1 when absent). fd is never truncated or seeked.
Result get_to_fd(const Url& url, int fd, const Options& options, int64_t max_bytes);
// Same as get_to_fd but asks for the tail with a "Range: bytes=<offset>-"
// header. offset==0 is exactly get_to_fd. A 206 stores only the remainder
// (Result::bytes_read counts it, Result::content_length is its length); a 200
// means the server ignored the Range header, so the caller must discard the
// bytes it appended before resuming from 0. Callers that append to an existing
// file must never seek: the body starts at the fd's current offset.
Result get_to_fd_range(const Url& url, int fd, const Options& options, int64_t offset,
                       int64_t max_bytes);
Result mkcol(const Url& url, const Options& options);
Result remove_resource(const Url& url, const Options& options);

// ---------------------------------------------------------------------------
// P1c trash move (WebDAV MOVE, RFC 4918 §9.9)

// "scheme://host[:port]/path" without userinfo: the Destination header value.
// Credentials never enter a header through this helper (Basic is attached by
// request() from the source URL only).
std::string absolute_url(const Url& url);

// The MOVE head: MOVE <src> + Destination: <absolute dst> + Overwrite: F|T +
// Depth: infinity. Exposed so the host tests can pin the exact headers.
Request make_move_request(const Url& src, const Url& dst, bool overwrite);

// The collection URL for MKCOL: the query is dropped and the path is forced to
// end in '/' (RFC 4918 §9.3). nginx dav answers 301 to a slash-less MKCOL, which
// used to surface as mkcol_TooManyRedirects (t3 F3).
Url collection_url(const Url& url);

// Creates one collection. 405 Method Not Allowed means "it is already there"
// (RFC 4918 §9.3.1) and is reported as Ok, so the caller can be idempotent.
// The MKCOL is sent to collection_url(url), and exactly one same-origin hop is
// tolerated: a 3xx whose Location resolves to this same collection (the server
// insisting on its canonical form) counts as existing. A cross-origin Location
// is still refused with Error::CrossHostRedirect before any credential is sent.
Result ensure_collection(const Url& url, const Options& options);

// Creates every missing ancestor of url.path in order (/a, /a/b, ...) and never
// the final segment. Bounded to 16 segments; used before a MOVE.
Result ensure_collection_path(const Url& url, const Options& options);

// Ensure the parent of a metadata or preview file, without MKCOL on the DAV
// mount or the user's backup root. Paths retain their existing URL encoding.
Result ensure_sidecar_parent(const Url& file, const Options& options);

// Moves src to dst. Before the MOVE every missing destination collection is
// created with MKCOL, so callers do not have to know <root>_trash exists.
// overwrite=false sends "Overwrite: F": an existing destination is never
// replaced, the server answers 412 Precondition Failed and the move fails with
// Error::HttpStatus (detail "destination exists"). A destination on another
// scheme/host/port is refused with Error::InvalidUrl before any I/O, so Basic
// credentials can never be forwarded to a third party. Redirects are NOT
// followed (a redirecting MOVE fails with Error::TooManyRedirects), because a
// rewritten request line would no longer match the Destination header.
Result move_request(const Url& src, const Url& dst, const Options& options,
                    bool overwrite = false);

// ---------------------------------------------------------------------------
// PROPFIND payloads

// RFC 4331: local names quota-available-bytes / quota-used-bytes, any namespace
// prefix, case-insensitive element names.
bool parse_quota(const std::string& xml, Quota* out);

// DAV:getcontentlength from a PROPFIND response; any namespace prefix and
// case-insensitive local name. False when absent or not a non-negative integer.
bool parse_getcontentlength(const std::string& xml, int64_t* out);

// Collects <href> values (any prefix), XML entities decoded.
std::vector<std::string> parse_hrefs(const std::string& xml);

// href -> path: strips scheme://host and percent-decodes. Used for existence
// checks against locally encoded paths.
std::string href_path(const std::string& href);

// Percent-decodes a string (%XX, no '+' handling).
std::string percent_decode(const std::string& text);

}  // namespace mgs::dav
