// SPDX-License-Identifier: GPL-3.0-or-later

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
#include <android/data_space.h>
#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <media/NdkImageReader.h>
#include <reims_vgpu.h>

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#include <array>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <functional>
#include <map>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "diagnostics/b1p_shared.h"
#include "display_gate.hpp"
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
    width_ = width, height_ = height, relay_ = relay, afbc_ = afbc;
    const char* drv = getenv("IDROID_VULKAN_DRIVER_NAME");
    panvk_ = drv && strcmp(drv, "libvulkan_panfrost.so") == 0;
    reader_ = make_reader(&window_);
    if (!reader_) return false;
    std::thread([this] { link_loop(); }).detach();
    return true;
  }

  ANativeWindow* window() const { return window_; }
  uint32_t width() const { return width_; }
  uint32_t height() const { return height_; }
  int64_t display_period_ns() const { return display_period_ns_.load(std::memory_order_relaxed); }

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

  // Waits up to `timeout` while a compatible app explicitly reports no visible display
  // surface, waking immediately when the surface returns or the link falls back.
  bool wait_until_showing(std::chrono::milliseconds timeout) {
    return gate_.wait_until_showing(timeout);
  }

  // Whether the app shows what is presented now (lock-free hot check).
  bool showing() const {
    return showing_atomic_.load(std::memory_order_acquire);
  }

  // A second's count, for the log: frames sent, and since the start (lock-free). A present
  // shows the layer again.
  void note_presented() {
    presented_atomic_.fetch_add(1, std::memory_order_relaxed);
    last_present_start_ns_.store(steady_ns(), std::memory_order_release);
    hidden_.store(false, std::memory_order_release);
  }

  // The layer hides until the next present: the screen is the panel link's (a picture the CPU
  // made, which the device holds no texture of). A frame of an earlier present that comes after
  // this is not sent: it would show the layer again.
  void hide() {
    std::lock_guard<std::mutex> hold(lock_);
    if (hidden_.exchange(true, std::memory_order_acq_rel)) return;
    if (link_ < 0 || !showing_) return;
    DisplayPacket p = {kDisplayFrame, 0, 0, 0, 0};
    if (send(link_, &p, sizeof p, MSG_NOSIGNAL) != static_cast<ssize_t>(sizeof p)) shutdown(link_, SHUT_RDWR);
  }

 private:
  // 120 Hz presentation with async release-fence feedback can legitimately keep 5-6 images
  // in flight at once (app/jni/display.c caches up to kBuffers = 16).
  static constexpr int32_t kImages = 8;
  // One ID scheme per link. Android 11 has no AHardwareBuffer_getId.
  using GetId = int (*)(const AHardwareBuffer*, uint64_t*);
  const GetId get_id_ = reinterpret_cast<GetId>(dlsym(RTLD_DEFAULT, "AHardwareBuffer_getId"));

  AImageReader* make_reader(ANativeWindow** window) {
    // On ARM Mali with PanVK over mali_kbase, COMPOSER_OVERLAY selects vendor AFBC/tiled
    // layouts that SurfaceFlinger shows black; linear uncompressed buffers stay zero-copy.
    // Elsewhere include GPU_COLOR_OUTPUT so Arm Mali / Adreno gralloc allocates
    // AFBC-compressed direct render targets (unless --afbc 0).
    const uint64_t usage = panvk_
        ? (AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
           AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN)
        : (AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
           (afbc_ ? AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT : 0ull));
    AImageReader* reader = nullptr;
    media_status_t result = AImageReader_newWithUsage(static_cast<int32_t>(width_), static_cast<int32_t>(height_),
                                                      AIMAGE_FORMAT_RGBA_8888, usage, kImages, &reader);
    if (result != AMEDIA_OK || !reader) {
      // Graceful fallback if a vendor gralloc rejects GPU_COLOR_OUTPUT on an AImageReader.
      const uint64_t fallback = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
      result = AImageReader_newWithUsage(static_cast<int32_t>(width_), static_cast<int32_t>(height_),
                                        AIMAGE_FORMAT_RGBA_8888, fallback, kImages, &reader);
    }
    if (result != AMEDIA_OK || !reader) {
      say_("the display: no image reader (%d)", result);
      return nullptr;
    }
    AImageReader_ImageListener listener = {this, [](void* ctx, AImageReader* source) {
                                             static_cast<DisplayOut*>(ctx)->image_available(source);
                                           }};
    AImageReader_BufferRemovedListener removed = {
        this, [](void* ctx, AImageReader* source, AHardwareBuffer* buffer) {
          static_cast<DisplayOut*>(ctx)->buffer_removed(source, buffer);
        }};
    if (AImageReader_getWindow(reader, window) != AMEDIA_OK || !*window ||
        AImageReader_setImageListener(reader, &listener) != AMEDIA_OK ||
        (!get_id_ && AImageReader_setBufferRemovedListener(reader, &removed) != AMEDIA_OK)) {
      say_("the display: cannot set up the image reader");
      AImageReader_delete(reader);
      return nullptr;
    }
    ANativeWindow_setBuffersDataSpace(*window, ADATASPACE_SRGB);
    return reader;
  }

  // The old images are still acquired. Once the window thread has destroyed its
  // producer, deleting that reader cannot return them to a live swapchain.
  bool replace_reader() {
    ANativeWindow* next_window = nullptr;
    AImageReader* next = make_reader(&next_window);
    if (!next) return false;
    {
      std::lock_guard<std::mutex> hold(lock_);
      next_reader_ = next;
    }
    const bool replaced = rvg_android_replace_native_window(next_window);
    AImageReader* discard = next;
    std::vector<AHardwareBuffer*> drop;
    {
      std::lock_guard<std::mutex> hold(lock_);
      next_reader_ = nullptr;
      if (replaced) {
        discard = reader_;
        reader_ = next;
        held_clear();  // AImageReader_delete also deletes each acquired image.
        retired_ = false;
        update_showing_atomic();
        sync_gate_locked();
      }
      drop = take_fallback_buffers_locked(discard);
    }
    if (!get_id_) AImageReader_setBufferRemovedListener(discard, nullptr);
    release_buffers(drop);
    AImageReader_delete(discard);
    return replaced;
  }

  static double now() {
    return std::chrono::duration<double>(std::chrono::steady_clock::now().time_since_epoch()).count();
  }

  // Monotonic nanoseconds for frame-work durations (note_presented -> image_available).
  static uint64_t steady_ns() {
    return static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count());
  }

  void reset_counts_locked(double since) {
    since_ = since;
    frames_ = released_ = dropped_ = waited_ = 0;
    presented_atomic_.exchange(0, std::memory_order_relaxed);
  }

  static void release_buffers(const std::vector<AHardwareBuffer*>& buffers) {
    for (AHardwareBuffer* b : buffers) AHardwareBuffer_release(b);
  }

  std::vector<AHardwareBuffer*> take_fallback_buffers_locked(AImageReader* source) {
    std::vector<AHardwareBuffer*> drop;
    for (auto it = fallback_ids_.begin(); it != fallback_ids_.end();) {
      if (!source || it->first.first == source) {
        sent_.erase(it->second);
        drop.push_back(it->first.second);
        it = fallback_ids_.erase(it);
      } else {
        ++it;
      }
    }
    return drop;
  }

  void buffer_removed(AImageReader* source, AHardwareBuffer* buffer) {
    AHardwareBuffer* release = nullptr;
    {
      std::lock_guard<std::mutex> hold(lock_);
      auto it = fallback_ids_.find({source, buffer});
      if (it != fallback_ids_.end()) {
        sent_.erase(it->second);
        release = it->first.second;
        fallback_ids_.erase(it);
      }
    }
    if (release) AHardwareBuffer_release(release);
  }

  // Without platform IDs, retain each live buffer until its reader removes it or
  // the link ends. A recycled address must never reuse an ID the app may have cached.
  uint64_t buffer_id_locked(AImageReader* source, AHardwareBuffer* buffer) {
    uint64_t id = 0;
    if (get_id_) return get_id_(buffer, &id) == 0 ? id : 0;
    const auto key = std::make_pair(source, buffer);
    auto it = fallback_ids_.find(key);
    if (it != fallback_ids_.end()) return it->second;
    AHardwareBuffer_acquire(buffer);
    id = next_fallback_id_++;
    if (next_fallback_id_ == 0) next_fallback_id_ = 1;
    fallback_ids_.emplace(key, id);
    return id;
  }

  // The reader's thread: a frame the library presented.
  void image_available(AImageReader* source) {
    std::unique_lock<std::mutex> hold(lock_);
    if (source == reader_ && held_count_ == kImages) {
      // SurfaceFlinger may still be scanning out the oldest image.
      ++waited_;
      image_released_.wait(hold, [&] { return held_count_ < kImages || retired_ || source != reader_; });
    }
    // The new producer may draw before the replacement call returns. Drain its
    // frames while there is no link. Never acquire from the retired reader.
    if (source != next_reader_ && (source != reader_ || retired_)) return;
    const uint64_t frame_done_ns = steady_ns();
    AImage* image = nullptr;
    int fence = -1;
    using Stage = b1p::FrameStage;
    const auto acquire = b1p::display_frame_begin(Stage::gpu_image_acquire);
    media_status_t r = AImageReader_acquireNextImageAsync(source, &image, &fence);
    b1p::display_frame_end(Stage::gpu_image_acquire, acquire, r == AMEDIA_OK && image);
    if (r != AMEDIA_OK || !image) {
      if (++failures_ <= 5) say_("the display: no image of a presented frame (%d)", r);
      return;
    }
    // PanVK's acquire fence is not always signalled cleanly across MediaTek SurfaceFlinger;
    // wait here and publish without a fence only once the fence has signalled.
    if (panvk_ && fence >= 0) {
      pollfd p = {fence, POLLIN, 0};
      int waited;
      do {
        p.revents = 0;
        waited = poll(&p, 1, 200);
      } while (waited < 0 && errno == EINTR);
      if (waited <= 0 || !(p.revents & POLLIN)) {
        if (++failures_ <= 5) say_("the display: PanVK acquire fence did not signal (%d)", waited);
        AImage_deleteAsync(image, fence);
        ++dropped_;
        return;
      }
      close(fence);
      fence = -1;
    }
    AHardwareBuffer* buffer = nullptr;
    if (link_ < 0 || !showing_ || hidden_.load(std::memory_order_acquire) || AImage_getHardwareBuffer(image, &buffer) != AMEDIA_OK || !buffer) {
      AImage_deleteAsync(image, fence);
      ++dropped_;
      return;
    }
    const uint64_t id = buffer_id_locked(source, buffer);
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
                         (fence >= 0 ? kDisplayAcquireFence : 0u) |
                             (release_fences_ ? kDisplayReleaseFences : 0u)};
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
      const auto relay = b1p::display_frame_begin(Stage::gpu_relay_send);
      ok = sendmsg(link_, &msg, MSG_NOSIGNAL) == static_cast<ssize_t>(sizeof p);
      b1p::display_frame_end(Stage::gpu_relay_send, relay, ok);
    }
    if (!ok) {
      // An IDBF header may have arrived without its handle. Restart the packet stream.
      shutdown(link_, SHUT_RDWR);
      AImage_deleteAsync(image, fence);
      ++dropped_;
      return;
    }
    if (fence >= 0) close(fence);
    held_put(seq, image);
    ++frames_;

    // Report actual frame work duration & render TID to Android ADPF session ('IDFT').
    const uint64_t present_start = last_present_start_ns_.load(std::memory_order_acquire);
    if (present_start > 0 && frame_done_ns >= present_start) {
      uint64_t work_ns = frame_done_ns - present_start;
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
      const uint32_t presented = presented_atomic_.exchange(0, std::memory_order_relaxed);
      say_("the display: %u frames to the app in %.2f s (%u presents asked, %u released, %u dropped, %u waits "
           "for release, %zu held, vsync %u Hz, thermal %u)",
           frames_, t - since_, presented, released_, dropped_, waited_, held_count_,
           vsync_hz_.load(std::memory_order_relaxed), thermal_status_.load(std::memory_order_relaxed));
      reset_counts_locked(t);
    }
  }

  void sync_gate_locked() {
    gate_.set_state(DisplayGate::classify(link_ >= 0, retired_, showing_, hidden_by_app_));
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
        update_showing_atomic();
        sync_gate_locked();
      }
      for (;;) {
        DisplayPacket p;
        iovec iov = {&p, sizeof p};
        alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))] = {};
        msghdr msg = {};
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = control;
        msg.msg_controllen = sizeof control;
        ssize_t n;
        do n = recvmsg(sv[0], &msg, MSG_CMSG_CLOEXEC);
        while (n < 0 && errno == EINTR);
        PressureCallback cb;
        int fence = -1;
        size_t descriptors = 0;
        for (cmsghdr* c = n > 0 ? CMSG_FIRSTHDR(&msg) : nullptr; c; c = CMSG_NXTHDR(&msg, c)) {
          if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
          const size_t count = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
          descriptors += count;
          for (size_t i = 0; i < count; ++i) {
            int fd;
            memcpy(&fd, CMSG_DATA(c) + i * sizeof(int), sizeof fd);
            if (fence < 0) fence = fd;
            else close(fd);
          }
        }
        const bool received = n == static_cast<ssize_t>(sizeof p) && !(msg.msg_flags & (MSG_TRUNC | MSG_CTRUNC));
        const bool released = received && p.magic == kDisplayReleased;
        const bool with_fence = released && p.b == kDisplayReleaseFence;
        if (!received || (released && p.b && !with_fence) || descriptors != static_cast<size_t>(with_fence)) {
          if (fence >= 0) close(fence);
          if (n > 0) say_("the display: incomplete release packet");
          break;
        }
        {
          std::lock_guard<std::mutex> hold(lock_);
          if (released) {
            AImage* released_img = held_take(p.a);
            if (released_img) {
              AImage_deleteAsync(released_img, fence);
              fence = -1;
              image_released_.notify_one();
              ++released_;
            }
          } else if (p.magic == kDisplayShowing) {
            // Older APKs can acknowledge a buffer while SurfaceFlinger still uses it.
            const bool compatible = p.c == kDisplayVersion;
            const bool showing = compatible && p.a != 0;
            if (showing != showing_) say_("the display: the app %s", showing ? "shows it" : "has no surface");
            // Losing the layer does not release submitted images. The app can still acknowledge them.
            release_fences_ = compatible && p.b != 0;
            if (showing && !showing_) reset_counts_locked(0);
            showing_ = showing;
            hidden_by_app_ = DisplayGate::is_hidden_showing(compatible, showing, p.d, kDisplayShowingHidden);
            update_showing_atomic();
            sync_gate_locked();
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
          } else if (p.magic == kDisplayRefresh) {
            int64_t period_ns = 0;
            if (display_parse_refresh_packet(&p, &period_ns) &&
                display_period_ns_.exchange(period_ns, std::memory_order_relaxed) != period_ns) {
              say_("the display: live refresh %.1f Hz (%lld ns)", 1e9 / static_cast<double>(period_ns),
                   static_cast<long long>(period_ns));
            }
          }
        }
        if (fence >= 0) close(fence);
        if (cb) cb(p.a, p.b, p.c, p.d);
      }
      // Wake any producer send before taking its lock and closing the link.
      shutdown(sv[0], SHUT_RDWR);
      std::vector<AHardwareBuffer*> drop;
      bool retired;
      {
        std::lock_guard<std::mutex> hold(lock_);
        if (showing_) say_("the display: the app is gone");
        link_ = -1;
        showing_ = false;
        hidden_by_app_ = false;
        release_fences_ = false;
        display_period_ns_.store(0, std::memory_order_relaxed);
        sent_.clear();
        drop = take_fallback_buffers_locked(nullptr);
        // Keep unresolved images acquired while this producer still owns the queue.
        retired = retired_ = (held_count_ > 0);
        update_showing_atomic();
        sync_gate_locked();
        image_released_.notify_one();
      }
      release_buffers(drop);
      close(sv[0]);
      int status = 0;
      pid_t ended;
      do ended = waitpid(pid, &status, 0);
      while (ended < 0 && errno == EINTR);
      // The relay ends with 0 (this end closed) or 3 (the app went); anything else is a relay
      // that cannot run, or run-as refusing the package.
      if (ended < 0) {
        say_("the display: waiting for the relay failed (%s)", strerror(errno));
        return;
      }
      if (!WIFEXITED(status) || (WEXITSTATUS(status) != 0 && WEXITSTATUS(status) != 3)) {
        say_("the display: the relay cannot run (%s: status %#x); frames go the panel link's way", relay_.c_str(),
            status);
        return;
      }
      if (retired && !replace_reader()) {
        say_("the display: cannot replace the retired queue; frames go the panel link's way");
        return;
      }
      std::this_thread::sleep_for(std::chrono::milliseconds(500));
    }
  }

  struct HeldSlot {
    uint32_t seq = 0;
    AImage* img = nullptr;
  };
  void update_showing_atomic() {
    showing_atomic_.store(link_ >= 0 && showing_ && !retired_, std::memory_order_release);
  }

  void held_put(uint32_t seq, AImage* img) {
    for (size_t i = 0; i < static_cast<size_t>(kImages); ++i) {
      if (!held_[i].img) {
        held_[i] = {seq, img};
        ++held_count_;
        return;
      }
    }
  }

  AImage* held_take(uint32_t seq) {
    for (size_t i = 0; i < static_cast<size_t>(kImages); ++i) {
      if (held_[i].img && held_[i].seq == seq) {
        AImage* out = held_[i].img;
        held_[i] = {0, nullptr};
        if (held_count_ > 0) --held_count_;
        return out;
      }
    }
    return nullptr;
  }

  void held_clear() {
    for (auto& s : held_) s = {0, nullptr};
    held_count_ = 0;
  }

  void (*say_)(const char* fmt, ...);
  uint32_t width_ = 0, height_ = 0;
  bool afbc_ = true;
  std::string relay_;
  bool panvk_ = false;
  ANativeWindow* window_ = nullptr;  // initial window, for graphics device creation only
  DisplayGate gate_;
  std::atomic<int64_t> display_period_ns_{0};  // live physical panel period from kDisplayRefresh (0: unset)

  std::mutex lock_;  // all below unless atomic
  std::condition_variable vsync_changed_;
  AImageReader* reader_ = nullptr;
  AImageReader* next_reader_ = nullptr;
  std::condition_variable image_released_;
  uint64_t vsync_seq_ = 0;
  int link_ = -1;
  bool showing_ = false;
  bool hidden_by_app_ = false;  // compatible app explicitly sent kDisplayShowing(0)
  bool release_fences_ = false;
  bool retired_ = false;
  std::atomic<bool> hidden_{false};  // the app layer is hidden (hide), until the next present
  std::set<uint64_t> sent_;          // the buffers this link app knows
  std::map<std::pair<AImageReader*, AHardwareBuffer*>, uint64_t> fallback_ids_;
  uint64_t next_fallback_id_ = 1;
  std::array<HeldSlot, kImages> held_{};
  size_t held_count_ = 0;
  uint32_t seq_ = 0;
  double since_ = 0;
  uint32_t frames_ = 0, released_ = 0, dropped_ = 0, waited_ = 0, failures_ = 0;
  PressureCallback on_pressure_;

  std::atomic<bool> showing_atomic_{false};
  std::atomic<uint64_t> last_present_start_ns_{0};
  std::atomic<uint32_t> presented_atomic_{0};
  std::atomic<uint64_t> last_vsync_ns_{0};
  std::atomic<uint32_t> vsync_period_ns_{16666666};
  std::atomic<uint32_t> vsync_hz_{60};
  std::atomic<uint32_t> thermal_status_{0};
  std::atomic<uint32_t> trim_level_{0};
};
