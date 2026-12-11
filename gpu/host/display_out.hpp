// The host's end of the display link (kernel/display_link.h): the window the library presents
// the panel's pictures into, and each picture's way to the app as the buffer it was drawn in.
//
// The window is an AImageReader's: a buffer queue this process consumes. The library's swapchain
// on it gives each presented frame as an image whose AHardwareBuffer goes to the app, which
// sets it on its panel layer and says when it is off the screen; then the image goes back to
// the queue. Nothing reads or copies a pixel here.
//
// Track D additions:
//   - Allocates with AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT | GPU_SAMPLED_IMAGE | COMPOSER_OVERLAY
//     so Mali/Adreno gralloc enables Arm AFBC compression with zero CPU readback.
//   - Receives hardware AChoreographer VSync timestamps ('IDVS') and thermal/memory pressure
//     signals ('IDPR') from Android, and reports frame work durations + render TID ('IDFT')
//     back to Android's ADPF APerformanceHintSession.
#pragma once
#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <media/NdkImageReader.h>

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <functional>
#include <map>
#include <mutex>
#include <set>
#include <string>
#include <thread>

#include "display_link.h"

class DisplayOut {
 public:
  using PressureCallback = std::function<void(uint32_t thermal, uint32_t trim, uint32_t glass_permille, uint32_t hz)>;

  // `say` writes a line of the host's log.
  explicit DisplayOut(void (*say)(const char* fmt, ...)) : say_(say) {}

  void set_pressure_callback(PressureCallback cb) {
    std::lock_guard<std::mutex> hold(lock_);
    on_pressure_ = std::move(cb);
  }

  bool start(uint32_t width, uint32_t height, const std::string& relay, bool afbc = true) {
    width_ = width, height_ = height, relay_ = relay;
    // Include GPU_COLOR_OUTPUT so Arm Mali / Adreno gralloc allocates AFBC-compressed direct render targets.
    const uint64_t usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                           AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
                           (afbc ? AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT : 0ull);
    media_status_t r = AImageReader_newWithUsage(static_cast<int32_t>(width), static_cast<int32_t>(height),
                                                 AIMAGE_FORMAT_RGBA_8888, usage, kImages, &reader_);
    if (r != AMEDIA_OK || !reader_) {
      // Graceful fallback if a vendor gralloc rejects GPU_COLOR_OUTPUT on an AImageReader.
      const uint64_t fallback = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
      r = AImageReader_newWithUsage(static_cast<int32_t>(width), static_cast<int32_t>(height),
                                    AIMAGE_FORMAT_RGBA_8888, fallback, kImages, &reader_);
    }
    if (r != AMEDIA_OK || !reader_) {
      say_("the display: no image reader (%d)", r);
      return false;
    }
    AImageReader_ImageListener listener = {this, [](void* ctx, AImageReader*) {
                                             static_cast<DisplayOut*>(ctx)->image_available();
                                           }};
    AImageReader_setImageListener(reader_, &listener);
    if (AImageReader_getWindow(reader_, &window_) != AMEDIA_OK || !window_) {
      say_("the display: the image reader has no window");
      return false;
    }
    std::thread([this] { link_loop(); }).detach();
    return true;
  }

  ANativeWindow* window() const { return window_; }
  uint32_t width() const { return width_; }
  uint32_t height() const { return height_; }

  // Hardware AChoreographer VSync state delivered by Android ('IDVS').
  uint64_t last_vsync_ns() const { return last_vsync_ns_.load(std::memory_order_acquire); }
  uint32_t vsync_period_ns() const { return vsync_period_ns_.load(std::memory_order_acquire); }
  uint32_t vsync_hz() const { return vsync_hz_.load(std::memory_order_acquire); }
  uint32_t thermal_status() const { return thermal_status_.load(std::memory_order_acquire); }
  uint32_t trim_level() const { return trim_level_.load(std::memory_order_acquire); }

  // Waits for the next hardware VSync tick (bounded to `timeout_ms`) when VSync is active.
  bool wait_next_vsync(uint64_t after_seq, int timeout_ms) {
    std::unique_lock<std::mutex> hold(lock_);
    return vsync_changed_.wait_for(hold, std::chrono::milliseconds(timeout_ms),
                                   [&] { return vsync_seq_ > after_seq; });
  }

  // Whether the app shows what is presented now.
  bool showing() {
    std::lock_guard<std::mutex> hold(lock_);
    return link_ >= 0 && showing_;
  }

  // How many pictures the library has drawn into the window so far.
  uint64_t drawn() {
    std::lock_guard<std::mutex> hold(lock_);
    return drawn_;
  }

  // Waits until more than `before` are, `ms` at most: whether one came.
  bool wait_drawn(uint64_t before, int ms) {
    std::unique_lock<std::mutex> hold(lock_);
    return drawn_changed_.wait_for(hold, std::chrono::milliseconds(ms), [&] { return drawn_ > before; });
  }

  // A second's count, for the log: frames sent, and since the start.
  void note_presented() {
    std::lock_guard<std::mutex> hold(lock_);
    ++presented_;
    last_present_start_ns_ = steady_ns();
  }

 private:
  static constexpr int32_t kImages = 5;  // triple-buffered + 2 in-flight slack

  static uint64_t steady_ns() {
    return static_cast<uint64_t>(
        std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch())
            .count());
  }

  static double now() {
    return std::chrono::duration<double>(std::chrono::steady_clock::now().time_since_epoch()).count();
  }

  // The reader's thread: a frame the library presented.
  void image_available() {
    std::lock_guard<std::mutex> hold(lock_);
    const uint64_t frame_done_ns = steady_ns();
    AImage* image = nullptr;
    int fence = -1;
    media_status_t r = AImageReader_acquireNextImageAsync(reader_, &image, &fence);
    if (r == AMEDIA_IMGREADER_MAX_IMAGES_ACQUIRED && !held_.empty()) {
      // The app holds every image: the oldest goes back, whatever shows it.
      AImage_delete(held_.begin()->second);
      held_.erase(held_.begin());
      ++forced_;
      r = AImageReader_acquireNextImageAsync(reader_, &image, &fence);
    }
    if (r != AMEDIA_OK || !image) {
      if (++failures_ <= 5) say_("the display: no image of a presented frame (%d)", r);
      return;
    }
    ++drawn_;
    drawn_changed_.notify_all();
    AHardwareBuffer* buffer = nullptr;
    if (link_ < 0 || !showing_ || AImage_getHardwareBuffer(image, &buffer) != AMEDIA_OK || !buffer) {
      if (fence >= 0) close(fence);
      AImage_delete(image);
      ++dropped_;
      return;
    }
    uint64_t id = 0;
    AHardwareBuffer_getId(buffer, &id);
    bool ok = true;
    if (!sent_.count(id)) {
      AHardwareBuffer_Desc d = {};
      AHardwareBuffer_describe(buffer, &d);
      DisplayPacket p = {kDisplayBuffer, static_cast<uint32_t>(id), static_cast<uint32_t>(id >> 32), d.width,
                         d.height};
      ok = send(link_, &p, sizeof p, MSG_NOSIGNAL) == static_cast<ssize_t>(sizeof p) &&
           AHardwareBuffer_sendHandleToUnixSocket(buffer, link_) == 0;
      if (ok) sent_.insert(id);
    }
    const uint32_t seq = ++seq_;
    if (ok) {
      DisplayPacket p = {kDisplayFrame, static_cast<uint32_t>(id), static_cast<uint32_t>(id >> 32), seq,
                         fence >= 0 ? 1u : 0u};
      iovec iov = {&p, sizeof p};
      msghdr msg = {};
      msg.msg_iov = &iov;
      msg.msg_iovlen = 1;
      alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))] = {};
      if (fence >= 0) {
        msg.msg_control = control;
        msg.msg_controllen = sizeof control;
        cmsghdr* cm = CMSG_FIRSTHDR(&msg);
        cm->cmsg_level = SOL_SOCKET;
        cm->cmsg_type = SCM_RIGHTS;
        cm->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(cm), &fence, sizeof(int));
      }
      ok = sendmsg(link_, &msg, MSG_NOSIGNAL) == static_cast<ssize_t>(sizeof p);
    }
    if (fence >= 0) close(fence);
    if (!ok) {
      AImage_delete(image);
      ++dropped_;
      return;
    }
    held_[seq] = image;
    ++frames_;

    // Report actual frame work duration & render TID to Android ADPF session ('IDFT').
    if (last_present_start_ns_ > 0 && frame_done_ns >= last_present_start_ns_) {
      uint64_t work_ns = frame_done_ns - last_present_start_ns_;
      if (work_ns < 500000ull) work_ns = 500000ull;        // clamp >= 0.5 ms
      if (work_ns > 100000000ull) work_ns = 100000000ull;  // clamp <= 100 ms
      const uint32_t target_ns = vsync_period_ns_.load(std::memory_order_relaxed);
      const uint32_t tid = static_cast<uint32_t>(syscall(SYS_gettid));
      DisplayPacket timing = {kDisplayFrameTiming, static_cast<uint32_t>(work_ns),
                              static_cast<uint32_t>(work_ns >> 32),
                              target_ns > 0 ? target_ns : 16666666u, tid};
      (void)send(link_, &timing, sizeof timing, MSG_NOSIGNAL);
    }

    const double t = now();
    if (!since_) since_ = t;
    if (t - since_ >= 1.0) {
      say_("the display: %u frames to the app in %.2f s (%u presents asked, %u released, %u dropped, %u taken "
           "back, %zu held, vsync %u Hz, thermal %u)",
           frames_, t - since_, presented_, released_, dropped_, forced_, held_.size(),
           vsync_hz_.load(std::memory_order_relaxed), thermal_status_.load(std::memory_order_relaxed));
      since_ = t, frames_ = presented_ = released_ = dropped_ = forced_ = 0;
    }
  }

  void forget_link() {  // lock_ held
    for (auto& [seq, image] : held_) AImage_delete(image);
    held_.clear();
    sent_.clear();
    showing_ = false;
  }

  // The relay, for as long as it lives, again and again: the app may come and go.
  void link_loop() {
    for (;;) {
      int sv[2];
      if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) != 0) {
        say_("the display: no socket pair (%s)", strerror(errno));
        return;
      }
      const std::string command = "exec " + relay_ + " " + std::to_string(sv[1]);
      const pid_t pid = fork();
      if (pid == 0) {
        fcntl(sv[1], F_SETFD, 0);
        for (int fd = 3; fd < 1024; ++fd)
          if (fd != sv[1]) close(fd);
        execl("/system/bin/sh", "sh", "-c", command.c_str(), static_cast<char*>(nullptr));
        _exit(127);
      }
      close(sv[1]);
      if (pid < 0) {
        close(sv[0]);
        say_("the display: no relay (%s)", strerror(errno));
        return;
      }
      {
        std::lock_guard<std::mutex> hold(lock_);
        link_ = sv[0];
      }
      for (;;) {
        DisplayPacket p;
        ssize_t n;
        do n = recv(sv[0], &p, sizeof p, 0);
        while (n < 0 && errno == EINTR);
        if (n != static_cast<ssize_t>(sizeof p)) break;
        PressureCallback cb;
        {
          std::lock_guard<std::mutex> hold(lock_);
          if (p.magic == kDisplayReleased) {
            auto it = held_.find(p.a);
            if (it != held_.end()) {
              AImage_delete(it->second);
              held_.erase(it);
              ++released_;
            }
          } else if (p.magic == kDisplayShowing) {
            const bool showing = p.a != 0;
            if (showing != showing_) say_("the display: the app %s", showing ? "shows it" : "has no surface");
            if (!showing) forget_link();
            showing_ = showing;
          } else if (p.magic == kDisplayVsync) {
            const uint64_t ts = (static_cast<uint64_t>(p.b) << 32) | p.a;
            last_vsync_ns_.store(ts, std::memory_order_release);
            if (p.c > 0) vsync_period_ns_.store(p.c, std::memory_order_release);
            if (p.d > 0) vsync_hz_.store(p.d, std::memory_order_release);
            ++vsync_seq_;
            vsync_changed_.notify_all();
          } else if (p.magic == kDisplayPressure) {
            thermal_status_.store(p.a, std::memory_order_release);
            trim_level_.store(p.b, std::memory_order_release);
            cb = on_pressure_;
          }
        }
        if (cb) cb(p.a, p.b, p.c, p.d);
      }
      {
        std::lock_guard<std::mutex> hold(lock_);
        if (showing_) say_("the display: the app is gone");
        link_ = -1;
        forget_link();
      }
      close(sv[0]);
      int status = 0;
      waitpid(pid, &status, 0);
      if (!WIFEXITED(status) || (WEXITSTATUS(status) != 0 && WEXITSTATUS(status) != 3)) {
        say_("the display: the relay cannot run (%s: status %#x); frames go the panel link's way", relay_.c_str(),
            status);
        return;
      }
      std::this_thread::sleep_for(std::chrono::milliseconds(500));
    }
  }

  void (*say_)(const char* fmt, ...);
  uint32_t width_ = 0, height_ = 0;
  std::string relay_;
  AImageReader* reader_ = nullptr;
  ANativeWindow* window_ = nullptr;

  std::mutex lock_;  // all below
  std::condition_variable drawn_changed_;
  std::condition_variable vsync_changed_;
  uint64_t drawn_ = 0;  // images the library queued
  uint64_t vsync_seq_ = 0;
  uint64_t last_present_start_ns_ = 0;
  int link_ = -1;
  bool showing_ = false;
  std::set<uint64_t> sent_;          // the buffers this link's app knows
  std::map<uint32_t, AImage*> held_;  // the frames the app has, by sequence
  uint32_t seq_ = 0;
  double since_ = 0;
  uint32_t frames_ = 0, presented_ = 0, released_ = 0, dropped_ = 0, forced_ = 0, failures_ = 0;
  PressureCallback on_pressure_;

  std::atomic<uint64_t> last_vsync_ns_{0};
  std::atomic<uint32_t> vsync_period_ns_{16666666};
  std::atomic<uint32_t> vsync_hz_{60};
  std::atomic<uint32_t> thermal_status_{0};
  std::atomic<uint32_t> trim_level_{0};
};
