#pragma once

#include "upload_self_drive.h"
#include "scanner.h"

#ifdef __ANDROID__
#include <algorithm>
#include <chrono>
#include <cerrno>
#include <dirent.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/inotify.h>
#include <sys/stat.h>
#include <unistd.h>
#include <unordered_set>

namespace mgs {

// Only the serial upload thread touches the directory descriptors. A wake
// requests an ordinary guarded scan; an event never authorizes a file upload.
class UploadMediaClock final : public UploadSelfDriveClock {
  public:
    explicit UploadMediaClock(const ScanConfig& scan) : roots_(scan.roots) {
        if (roots_.empty() && !scan.roots_explicit) {
            for (auto name : {"DCIM", "Pictures", "Movies"})
                roots_.push_back(scan.storage_root + "/" + name);
        }
    }
    ~UploadMediaClock() override {
        if (fd_ >= 0) close(fd_);
        if (wake_ >= 0) close(wake_);
    }
    void prepare() override {
        int fresh = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
        if (fresh < 0) return;
        std::unordered_set<int> watched;
        for (const auto& path : roots_) add(fresh, path, 0, watched);
        if (fd_ >= 0) close(fd_);
        fd_ = fresh;
    }
    bool media_event() const override { return changed_; }
    void wake() override {
        uint64_t value = 1;
        if (wake_ >= 0) (void)write(wake_, &value, sizeof(value));
    }
    bool wait_for(int64_t ms, const std::atomic<bool>& stop) override {
        using namespace std::chrono;
        using Clock = steady_clock;
        changed_ = false;
        auto deadline = Clock::now() + milliseconds(ms);
        auto until = deadline;
        bool refresh = false;
        while (!stop.load()) {
            auto left = duration_cast<milliseconds>(until - Clock::now()).count();
            if (left <= 0) break;
            pollfd fds[] = {{fd_, POLLIN, 0}, {wake_, POLLIN, 0}};
            const int rc = poll(fds, 2, static_cast<int>(wake_ < 0 && left > 1000 ? 1000 : left));
            if (rc < 0 && errno == EINTR) continue;
            if (rc < 0 || stop.load()) return true;
            if (fds[1].revents & POLLIN) {
                uint64_t ignored;
                (void)read(wake_, &ignored, sizeof(ignored));
                if (stop.load()) return true;
            }
            if (fds[0].revents & (POLLERR | POLLNVAL | POLLHUP)) {
                close(fd_); fd_ = -1;
                continue;
            }
            if (!(fds[0].revents & POLLIN)) continue;
            alignas(inotify_event) char bytes[16384];
            const ssize_t count = read(fd_, bytes, sizeof(bytes));
            bool signal = false;
            for (ssize_t i = 0; i + static_cast<ssize_t>(sizeof(inotify_event)) <= count;) {
                const auto* e = reinterpret_cast<const inotify_event*>(bytes + i);
                i += sizeof(*e) + e->len;
                if (i > count) break;
                if (e->mask & (IN_Q_OVERFLOW | IN_IGNORED | IN_MOVE_SELF | IN_DELETE_SELF | IN_ISDIR)) {
                    refresh = signal = true;
                } else if ((e->mask & (IN_CLOSE_WRITE | IN_MOVED_TO)) && e->len &&
                           e->name[0] != '.' && Scanner::has_media_extension(e->name)) {
                    signal = true;
                }
            }
            if (signal) {
                auto now = Clock::now();
                if (!changed_) deadline = std::min(deadline, now + seconds(5));
                until = std::min(deadline, now + milliseconds(1200));
                changed_ = true;
            }
        }
        if (!stop.load() && (refresh || !changed_)) prepare();
        return stop.load();
    }

  private:
    static void add(int fd, const std::string& path, int depth, std::unordered_set<int>& watched) {
        if (depth > 32 || watched.size() >= 512 || path.empty() || path.front() != '/') return;
        int wd = inotify_add_watch(fd, path.c_str(), IN_ONLYDIR | IN_DONT_FOLLOW |
                IN_CLOSE_WRITE | IN_MOVED_TO | IN_CREATE | IN_MOVE_SELF | IN_DELETE_SELF);
        if (wd < 0 || !watched.insert(wd).second) return;
        DIR* dir = opendir(path.c_str());
        if (!dir) return;
        while (watched.size() < 512) {
            auto* ent = readdir(dir);
            if (!ent) break;
            if (ent->d_name[0] == '.' || (ent->d_type != DT_DIR && ent->d_type != DT_UNKNOWN)) continue;
            const auto child = path + "/" + ent->d_name;
            if (ent->d_type == DT_UNKNOWN) {
                struct stat st{};
                if (lstat(child.c_str(), &st) || !S_ISDIR(st.st_mode)) continue;
            }
            add(fd, child, depth + 1, watched);
        }
        closedir(dir);
    }
    std::vector<std::string> roots_;
    int fd_ = -1;
    const int wake_ = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    bool changed_ = false;
};
}  // namespace mgs
#endif
