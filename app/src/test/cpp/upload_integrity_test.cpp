// Link with the native engine (excluding JNI). Run in a fresh test directory.
// The only substitution is the HTTP transport. No real DAV requests are made.
#include "dav.h"
#include "exif_writer.h"
#include "queue.h"
#include "sidecar_v2.h"

#include <algorithm>
#include <cassert>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <memory>
#include <string>
#include <vector>

namespace {
enum class Fault { EmptyOnce, AlwaysEmpty, WrongMiddle, None, ReplaceDuringVerify };

struct Server {
    Fault fault;
    std::string stored;
    int puts = 0;
    int reads = 0;
    std::vector<std::string> folders;
    std::vector<std::string> requests;
    std::string location;
    std::filesystem::path source;
};

class Channel final : public mgs::dav::Transport {
    Server& server;
    std::string request;
    std::string reply;
    size_t cursor = 0;

    void respond() {
        std::string status = "200 OK";
        std::string body;
        const bool head = request.starts_with("HEAD ");
        server.requests.push_back(request);
        if (!server.location.empty() && server.requests.size() == 1) {
            reply = "HTTP/1.1 302 Found\r\nLocation: " + server.location +
                    "\r\nConnection: close\r\nContent-Length: 0\r\n\r\n";
            return;
        }
        if (request.starts_with("MKCOL ")) {
            const auto url = request.substr(6, request.find(' ', 6) - 6);
            server.folders.push_back(url);
            // A real server rejected leaf-first creation when ancestors were missing.
            status = server.folders.size() == 1 && url.ends_with("My%20Album/")
                    ? "409 Conflict" : "201 Created";
        } else if (head) {
            if (!server.puts) status = "404 Not Found";
        } else if (request.starts_with("PUT ")) {
            status = "201 Created";
            ++server.puts;
            server.stored = request.substr(request.find("\r\n\r\n") + 4);
            assert(!server.stored.empty());
            if (server.fault == Fault::AlwaysEmpty ||
                (server.fault == Fault::EmptyOnce && server.puts == 1)) {
                server.stored.clear();
            } else if (server.fault == Fault::WrongMiddle) {
                server.stored[server.stored.size()/2] ^= 1;
            }
        } else if (request.starts_with("PROPFIND ")) {
            status = "207 Multi-Status";
            body = "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:propstat><d:prop>"
                   "<d:getcontentlength>" + std::to_string(server.stored.size()) +
                   "</d:getcontentlength></d:prop></d:propstat></d:response></d:multistatus>";
        } else {
            assert(request.starts_with("GET "));
            ++server.reads;
            if (server.fault == Fault::ReplaceDuringVerify && server.reads == 1) {
                namespace fs = std::filesystem;
                const auto replacement = server.source.parent_path() / "final.jpg";
                std::ofstream(replacement, std::ios::binary) << std::string(server.stored.size(), 'B');
                fs::last_write_time(replacement, fs::last_write_time(server.source));
                fs::rename(replacement, server.source);
            }
            body = server.stored;
        }
        reply = "HTTP/1.1 " + status + "\r\nConnection: close\r\nContent-Length: " +
                std::to_string(head ? server.stored.size() : body.size()) + "\r\n\r\n" + body;
    }
  public:
    explicit Channel(Server& state) : server(state) {}
    bool write_all(const void* data, size_t n, int, std::string*) override {
        request.append(static_cast<const char*>(data), n);
        return true;
    }
    int read_some(void* data, size_t n, int, std::string*) override {
        if (reply.empty()) respond();
        n = std::min(n, reply.size() - cursor);
        std::memcpy(data, reply.data() + cursor, n);
        cursor += n;
        return static_cast<int>(n);
    }
    void close() override {}
};

struct Time final : mgs::QueueClock, mgs::QueueSleeper, mgs::WifiCheck {
    std::atomic<int64_t> ms{1700000000000LL};
    int64_t now_ms() override { return ms.load(); }
    void sleep_ms(int64_t delta) override { ms += delta; }
    bool wifi_up() override { return true; }
};
} // namespace

int main() {
    namespace fs = std::filesystem;
    assert(mgs::camera_capture("DCIM/Camera/arbitrary.heic"));
    assert(mgs::camera_capture("DCIM/other/IMG_123.jpg"));
    assert(mgs::camera_capture("dcim/VID_123.mp4"));
    assert(!mgs::camera_capture("Pictures/IMG_123.jpg"));
    assert(!mgs::camera_capture("DCIM/CameraCache/arbitrary.jpg"));
    assert(mgs::capture_delay_ms(114999, 100000, 0, 15000) == 1);
    assert(mgs::capture_delay_ms(115000, 100000, 0, 15000) == 0);
    assert(mgs::capture_delay_ms(115000, 100000, 112000, 15000) == 12000);
    assert(mgs::capture_delay_ms(115000, 999999, 112000, 15000) == 12000);
    std::puts("verified delayed camera edits and restored mtime");
    {
        std::string icc(224, '\0');
        auto word = [&](size_t pos, uint32_t n) {
            for (unsigned k = 0; k < 4; ++k)
                icc[pos + k] = static_cast<char>(n >> (24 - k * 8));
        };
        word(0, icc.size()); word(36, 0x61637370); word(128, 2);
        word(132, 0x64657363); word(136, 168); word(140, 32); word(148, 0xf0000000);
        word(168, 0x64657363); word(176, 11); icc.replace(180, 10, "Display P3");
        const auto probe = [&] {
            std::ofstream file("icc.jpg", std::ios::binary);
            file.write("\xff\xd8\xff\xe2\x00\xf0", 6);
            file.write("ICC_PROFILE\0\1\1", 14);
            file << icc;
            file.write("\xff\xd9", 2);
            file.close();
            mgs::meta_v2::Media media;
            mgs::meta_v2::Embedded info;
            mgs::meta_v2::probe_jpeg_embedded("icc.jpg", &media, &info);
            assert(info.icc_present && info.has_icc_sha);
            return info.icc_profile;
        };
        assert(probe() == "Display P3");
        icc[181] = '\xff';
        assert(probe().empty());
        icc[181] = 'i';
        word(176, 21);
        assert(probe().empty());
        word(176, 11); word(136, 0xffffffff);
        assert(probe().empty());
        fs::remove("icc.jpg");
        std::puts("verified ICC tag table and malformed descriptions");
    }
    for (int i = 0; i < 3; ++i) {
        Server server{Fault::None, "{}"};
        server.location = i == 2 ? "http://storage.invalid/meta" : "https://storage.invalid/meta?sig=test";
        mgs::dav::Options opts;
        opts.transport_factory = [&](const mgs::dav::Url&, std::string*) {
            return std::make_unique<Channel>(server);
        };
        mgs::dav::Request req;
        req.method = "GET";
        req.sidecar_get = i != 1;
        std::string error;
        assert(mgs::dav::parse_url("https://dav.invalid/backup/.mgs-meta/a.json", &req.url, &error));
        req.url.has_userinfo = true;
        req.url.user = "fixture";
        req.url.pass = "fixture";
        const auto result = mgs::dav::request(req, opts);
        assert(server.requests.front().find("Authorization: Basic") != std::string::npos);
        if (i == 0) {
            assert(result.error == mgs::dav::Error::Ok && result.body == "{}");
            assert(server.requests.size() == 2);
            assert(server.requests.back().find("Authorization:") == std::string::npos);
            assert(server.requests.back().starts_with("GET /meta?sig=test "));
        } else {
            assert(server.requests.size() == 1 && result.error != mgs::dav::Error::Ok);
        }
    }
    std::puts("verified bounded sidecar GET redirect policy");
    for (const std::string folder : {".mgs-meta", ".mgs-previews"}) {
        Server server{Fault::None, {}};
        mgs::dav::Options opts;
        opts.transport_factory = [&](const mgs::dav::Url&, std::string*) {
            return std::make_unique<Channel>(server);
        };
        mgs::dav::Url target;
        std::string error;
        const std::string base = "/dav/backup/" + folder + "/";
        const std::string album = base + "DCIM/My%20Album/";
        assert(mgs::dav::parse_url("https://dav.invalid" + album + "image.jpg", &target, &error));
        const auto result = mgs::dav::ensure_sidecar_parent(target, opts);
        assert(result.error == mgs::dav::Error::Ok);
        std::vector<std::string> expected{base, base + "DCIM/", album};
        if (folder == ".mgs-meta") expected.insert(expected.begin(), album);
        assert(server.folders == expected);
        target.path = "/dav/backup/image.jpg";
        assert(mgs::dav::ensure_sidecar_parent(target, opts).error == mgs::dav::Error::BadPath);
        assert(server.folders == expected);
    }
    std::puts("verified scoped metadata and preview collection creation");
    for (auto fault : {Fault::EmptyOnce, Fault::AlwaysEmpty, Fault::WrongMiddle, Fault::None,
                       Fault::ReplaceDuringVerify}) {
        Server server{fault, {}};
        mgs::dav::Options opts;
        opts.expect_continue = false;
        opts.transport_factory = [&](const mgs::dav::Url&, std::string*) {
            return std::make_unique<Channel>(server);
        };
        std::unique_ptr<mgs::DavOps> dav(mgs::make_dav_ops(opts, "", ""));
        Time time;
        mgs::QueueConfig cfg;
        auto dir = fs::absolute("fixture-" + std::to_string(static_cast<int>(fault)));
        assert(fs::create_directory(dir));
        cfg.data_dir = (dir / "state").string();
        fs::create_directory(cfg.data_dir);
        cfg.storage_root = dir.string();
        cfg.base_url = "https://dav.invalid";
        cfg.remote_root = "/backup";
        cfg.concurrency = 1;
        cfg.meta_enabled = false;
        cfg.wifi_only = false;
        const std::string bytes(300000, 'A');
        server.source = dir / "image.jpg";
        std::ofstream(server.source, std::ios::binary) << bytes;
        int64_t size, modified;
        assert(mgs::exif_stat_file((dir / "image.jpg").string(), &size, &modified));
        mgs::Queue queue(cfg, dav.get(), &time, &time, &time);
        std::string error;
        assert(queue.open(&error));
        assert(!queue.enqueue("empty.jpg", 0, modified, &error));
        assert(queue.enqueue("image.jpg", size, modified, &error));
        auto stats = queue.run(nullptr);
        const bool valid = fault == Fault::None || fault == Fault::EmptyOnce;
        assert(stats.uploaded == (valid ? 1 : 0) && stats.skipped == 0);
        if (valid) assert(server.reads > 0 && server.stored == bytes);
        if (fault == Fault::EmptyOnce) assert(server.puts == 2);
        if (fault == Fault::AlwaysEmpty) assert(server.puts > 1);
        if (fault == Fault::WrongMiddle) assert(server.reads > 0);
        if (fault == Fault::ReplaceDuringVerify) {
            assert(server.reads == 1 && stats.failed == 1 && stats.uploaded == 0);
            assert(!queue.admit_known("image.jpg", size, modified));
            std::puts("verified replacement during readback cannot complete the upload");
        }
        queue.close();
    }
    std::puts("verified 5 HTTP upload cases");
}
