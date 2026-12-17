// SPDX-License-Identifier: GPL-3.0-or-later

// gpu-host: the GPU's host process for ikernel's guests.
//
//   gpu-host [-v] [--display RELAY [--mode WxH]] [--surface-ram MiB] SOCKET
//                                                   ("@name": the abstract namespace)
//
// It holds reims-vgpu's graphics device (libreims_vgpu, on this host's Vulkan) and does for
// each guest process what the guest's accelerator kext does on a Mac: the device's start, the
// control ring (every create, destroy, grant and close, and their answers), the region's
// blocks, the context numbers and resource-id chunks, the queues' doorbells and the wake of a
// process's completion thread. A guest process reaches it through ikernel (kernel/gpu.cpp,
// kernel/gpu_link.h), which carries the calls of its Metal bundle on the accelerator's user
// client here as they are, and maps the region's blocks the process is given out of the
// region's file.
//
// Shared events cross processes as the kext carries them (RgfxSharedEventUserClient.hpp): a
// port's Export and Import are posted here, and the driver takes the device's
// SHARED_EVENT_NAMES. The display's part in them is here too: a context of this process's own
// holds each event a swap names, so it learns the values the GPU gives it and sets it once
// the swap's surface is off the glass (kEventWait, kEventSignal).
//
// With --display the panel's pictures go to the screen as the GPU drew them (display_out.hpp,
// kernel/display_link.h): the device has a window, an image reader's, and a swap's surface is
// presented to it (kPresent) by the IOSurface's id, as the framebuffer driver presents one.
//
// IOSurfaces go in place (surface blocks, the kext's RgfxAcceleratorContexts.cpp and
// RgfxAcceleratorLocks.cpp): the surfaces' memory is one file of this process's making, the
// "surface RAM", which ikernel allocates every surface from (kSurfaceRam) and the device has as
// its guest's memory map. A surface's block names its pages there, cached: the GPU keeps its
// own copy of the surface, and the pages and that copy meet only at a CPU lock of the surface
// (kSurfaceLock) and at the block's release. No frame is copied to or from the pages.
//
// What it does not do yet, and answers kIOReturnUnsupported: pages blocks, the Shared pool and
// Private blocks, scanouts, batches,
// shared textures, surface blocks that are copies (the three-input form), uncached blocks in
// place, dormant blocks, a surface's seeds. From bit 3 the driver takes shared events, commit
// ordering and, for cached surfaces, surface ordering.
//
// The kext's rules it follows are those of reims-vgpu's guest/kext/src (RgfxAccelerator*.cpp),
// and it builds that tree's plain headers.
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <sched.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <unwind.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <ctime>
#include <condition_variable>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <thread>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#include "reims_graphics_wire.h"
#include "reims_vgpu.h"

#include "RgfxContextSlots.hpp"
#include "RgfxDeferredAnswers.hpp"
#include "RgfxFeatures.hpp"
#include "RgfxIdChunks.hpp"
#include "RgfxQueuePublish.hpp"
#include "RgfxRegionSpans.hpp"
#include "RgfxSharedEventPorts.hpp"
#include "RgfxSharedPipelines.hpp"
#include "RgfxSubmitGate.hpp"
#include "RgfxUserClientABI.hpp"

#include "diagnostics/b1p_shared.h"
#include "gpu_link.h"

#include "device_profile.h"
#include "display_out.hpp"
#include "shader_dir.h"
#include "video_mediacodec.h"
#include "vulkan_driver_loader.h"
#include "frame_hint.hpp"
#include "frame_trace.hpp"
#include "gpu_perf.hpp"
#include "peer_watch.hpp"

// SIGUSR2: every thread's frames (module + offset), for a call that never comes back from the
// library or the driver. Each thread writes its own, one at a time.
namespace threads {
const int kSignal = SIGRTMIN + 7;
std::atomic<int> g_pending{0};

struct Frames { uintptr_t pc[48]; int n; };
_Unwind_Reason_Code step(struct _Unwind_Context* c, void* arg) {
  auto* f = static_cast<Frames*>(arg);
  if (f->n >= 48) return _URC_END_OF_STACK;
  f->pc[f->n++] = _Unwind_GetIP(c);
  return _URC_NO_REASON;
}

void on_signal(int) {
  int saved = errno;
  Frames f{};
  _Unwind_Backtrace(step, &f);
  char line[8192];
  char name[32] = "?";
  int fd = open("/proc/thread-self/comm", O_RDONLY | O_CLOEXEC);
  if (fd >= 0) {
    ssize_t n = read(fd, name, sizeof name - 1);
    if (n > 0) name[n - 1] = 0;
    close(fd);
  }
  int at = snprintf(line, sizeof line, "gpu-host: thread %d (%s):\n", static_cast<int>(syscall(SYS_gettid)), name);
  for (int i = 2; i < f.n && at < static_cast<int>(sizeof line) - 200; ++i) {
    Dl_info info{};
    if (dladdr(reinterpret_cast<void*>(f.pc[i]), &info) && info.dli_fname) {
      const char* base = strrchr(info.dli_fname, '/');
      at += snprintf(line + at, sizeof line - at, "  %s+%#lx %s\n", base ? base + 1 : info.dli_fname,
                     static_cast<unsigned long>(f.pc[i] - reinterpret_cast<uintptr_t>(info.dli_fbase)),
                     info.dli_sname ? info.dli_sname : "");
    } else {
      at += snprintf(line + at, sizeof line - at, "  %#lx\n", static_cast<unsigned long>(f.pc[i]));
    }
  }
  (void)!write(2, line, at);
  g_pending.store(0);
  errno = saved;
}

void dump_all() {
  DIR* d = opendir("/proc/self/task");
  if (!d) return;
  int self = static_cast<int>(syscall(SYS_gettid));
  while (dirent* e = readdir(d)) {
    int tid = atoi(e->d_name);
    if (tid <= 0 || tid == self) continue;
    g_pending.store(1);
    if (syscall(SYS_tgkill, getpid(), tid, kSignal) != 0) continue;
    for (int i = 0; i < 500 && g_pending.load(); ++i) usleep(1000);
  }
  closedir(d);
}

void install() {
  struct sigaction sa {};
  sa.sa_handler = on_signal;
  sa.sa_flags = SA_RESTART;
  sigaction(kSignal, &sa, nullptr);
}
}  // namespace threads

namespace {

using namespace idroid;

constexpr int32_t kIOReturnSuccess = 0;
constexpr int32_t kIOReturnInternalError = static_cast<int32_t>(0xE00002BC);
constexpr int32_t kIOReturnNoMemory = static_cast<int32_t>(0xE00002BD);
constexpr int32_t kIOReturnNoResources = static_cast<int32_t>(0xE00002BE);
constexpr int32_t kIOReturnBadArgument = static_cast<int32_t>(0xE00002C2);
constexpr int32_t kIOReturnExclusiveAccess = static_cast<int32_t>(0xE00002C5);
constexpr int32_t kIOReturnUnsupported = static_cast<int32_t>(0xE00002C7);
constexpr int32_t kIOReturnNotOpen = static_cast<int32_t>(0xE00002CD);
constexpr int32_t kIOReturnTimeout = static_cast<int32_t>(0xE00002D6);
constexpr int32_t kIOReturnNotReady = static_cast<int32_t>(0xE00002D8);
constexpr int32_t kIOReturnAborted = static_cast<int32_t>(0xE00002EB);

// The guest's page: a block's granularity, as the arm64 kext's.
constexpr uint64_t kPage = 0x4000;
// The largest lifecycle message and answer (ReimsGraphics.hpp).
constexpr uint32_t kLifecycleMessageMax = RGFX_CONTROL_RING_DATA_SIZE / 2;
constexpr uint32_t kLifecycleReplyMax = 128;
constexpr uint32_t kContextNumberLimit = uint32_t{1} << (64 - RGFX_CONTEXT_OBJ_ID_SHIFT);
// The display's context's one block: its listen queue's two rings, each a half of it.
constexpr uint64_t kDisplayBlock = 0x10000;
// The surface RAM's place among the device's guest physical addresses (none is 0), and a
// surface block's parts (RgfxSurfaceBlocks.hpp): the span its holders map, the hold room, the
// runs, one run a surface here.
constexpr uint64_t kSurfaceRamBase = 0x100000000ull;
constexpr uint64_t kSurfaceSpan = kPage;
constexpr uint64_t kSurfaceRunsFrom = kSurfaceSpan + RGFX_SURFACE_HOLD_ROOM;
constexpr uint64_t kSurfaceTotal = kSurfaceRunsFrom + 0x1000;
constexpr uint64_t kSurfaceTaken = (kSurfaceTotal + kPage - 1) & ~(kPage - 1);
constexpr uint64_t kSurfaceClientsAt = 12, kSurfaceGenAt = 16;  // in the block's header
constexpr uint32_t kDisplayRing = 0x4000;
// The record ikernel reads a device from (kernel/gpu.cpp).
struct Record {
  uint32_t magic;
  uint32_t wire_version;
  uint64_t region_size;
  uint64_t features;
  uint64_t taken;
  uint32_t features_ext;
  uint32_t device_info_size;
  uint32_t video_caps_size;
  uint32_t reserved;
};
constexpr uint32_t kRecordMagic = 0x56444749;

bool g_verbose = false;
bool g_trace_frames = false;  // --trace-frames: display stages on CLOCK_MONOTONIC
bool g_trace = false;  // --trace: a line for each command buffer the GPU completed, with what it holds
bool g_trace_draws = false;  // --trace-draws: --trace, with each render pass's fragment functions
bool g_batch = true;  // --no-batch: the bundle's messages one a call, as before SubmitBatch
bool g_affinity_auto = false;  // --affinity auto: pin gpu-host ring/service threads to big cores
bool g_probe_bench = false;    // --probe-bench: emit startup init & device latency telemetry
bool g_prewarm_pso = true;     // --prewarm-pso 0|1: background idle PSO/shader cache pre-warming
uint32_t g_wait_spin_us = 0;   // Bounded hybrid spin-before-futex (50us Tier3 / 25us Tier2 / 0us Tier1)
std::atomic<bool> g_stopping{false};
std::atomic<uint32_t> g_live_glass_permille{1000};
std::atomic<uint32_t> g_live_thermal_status{0};
std::atomic<uint32_t> g_fg_active_calls{0};
std::atomic<int64_t> g_last_fg_ns{0};
std::atomic<uint64_t> g_prewarmed_psos{0};

inline int64_t monotonic_now_ns() {
  return std::chrono::duration_cast<std::chrono::nanoseconds>(
             std::chrono::steady_clock::now().time_since_epoch())
      .count();
}

struct FgActivityGuard {
  FgActivityGuard() {
    g_fg_active_calls.fetch_add(1, std::memory_order_acq_rel);
    g_last_fg_ns.store(monotonic_now_ns(), std::memory_order_release);
  }
  ~FgActivityGuard() {
    g_last_fg_ns.store(monotonic_now_ns(), std::memory_order_release);
    g_fg_active_calls.fetch_sub(1, std::memory_order_acq_rel);
  }
};

// TGID-2 Native ADPF Session owned strictly by gpu-host (same-process TIDs only).
// Uses Android API 35 AWorkDuration (CPU+GPU split) when available, falling back to API 33
// APerformanceHint_reportActualWorkDuration, plus API 36 notifyWorkloadSpike for compile bursts.
class GpuAdpfSession {
 public:
  void register_current_thread() {
    std::lock_guard<std::mutex> hold(lock_);
    resolve_locked();
    if (!fn_get_mgr_ || !fn_create_session_) return;
    const int32_t tid = static_cast<int32_t>(syscall(SYS_gettid));
    if (tid <= 0 || syscall(SYS_tgkill, getpid(), tid, 0) != 0) return;
    if (std::find(tids_.begin(), tids_.end(), tid) != tids_.end()) return;
    if (tids_.size() >= 16) return;
    tids_.push_back(tid);
    if (!mgr_) mgr_ = fn_get_mgr_();
    if (!mgr_) return;
    if (!session_) {
      session_ = fn_create_session_(mgr_, tids_.data(), tids_.size(), target_ns_);
    } else if (fn_set_threads_) {
      fn_set_threads_(session_, tids_.data(), tids_.size());
    }
  }

  void report_frame(int64_t cpu_ns, int64_t gpu_ns, int64_t target_ns) {
    std::lock_guard<std::mutex> hold(lock_);
    if (!session_) return;
    if (target_ns >= 4000000ll && target_ns <= 50000000ll && target_ns != target_ns_) {
      target_ns_ = target_ns;
      if (fn_update_target_) fn_update_target_(session_, target_ns_);
    }
    const int64_t total_ns = std::max<int64_t>(cpu_ns + gpu_ns, 500000ll);
    if (fn_wd_create_ && fn_wd_set_cpu_ && fn_wd_set_gpu_ && fn_wd_set_total_ &&
        fn_report_work2_ && fn_wd_release_) {
      AWorkDuration* wd = fn_wd_create_();
      if (wd) {
        fn_wd_set_cpu_(wd, std::max<int64_t>(cpu_ns, 100000ll));
        fn_wd_set_gpu_(wd, std::max<int64_t>(gpu_ns, 100000ll));
        fn_wd_set_total_(wd, total_ns);
        fn_report_work2_(session_, wd);
        fn_wd_release_(wd);
        return;
      }
    }
    if (fn_report_work_) {
      fn_report_work_(session_, total_ns);
    }
  }

  void notify_spike(bool cpu_spike, bool gpu_spike) {
    std::lock_guard<std::mutex> hold(lock_);
    if (session_ && fn_notify_spike_) {
      fn_notify_spike_(session_, cpu_spike, gpu_spike, "gpu-host-burst");
    }
  }

  void close() {
    std::lock_guard<std::mutex> hold(lock_);
    if (session_ && fn_close_session_) fn_close_session_(session_);
    session_ = nullptr;
    tids_.clear();
  }

 private:
  struct APerformanceHintManager;
  struct APerformanceHintSession;
  struct AWorkDuration;

  void resolve_locked() {
    if (resolved_) return;
    resolved_ = true;
    fn_get_mgr_ = reinterpret_cast<APerformanceHintManager* (*)()>(dlsym(RTLD_DEFAULT, "APerformanceHint_getManager"));
    fn_create_session_ = reinterpret_cast<APerformanceHintSession* (*)(APerformanceHintManager*, const int32_t*, size_t, int64_t)>(
        dlsym(RTLD_DEFAULT, "APerformanceHint_createSession"));
    fn_set_threads_ = reinterpret_cast<int (*)(APerformanceHintSession*, const int32_t*, size_t)>(
        dlsym(RTLD_DEFAULT, "APerformanceHint_setThreads"));
    fn_update_target_ = reinterpret_cast<int (*)(APerformanceHintSession*, int64_t)>(
        dlsym(RTLD_DEFAULT, "APerformanceHint_updateTargetWorkDuration"));
    fn_report_work_ = reinterpret_cast<int (*)(APerformanceHintSession*, int64_t)>(
        dlsym(RTLD_DEFAULT, "APerformanceHint_reportActualWorkDuration"));
    fn_report_work2_ = reinterpret_cast<int (*)(APerformanceHintSession*, AWorkDuration*)>(
        dlsym(RTLD_DEFAULT, "APerformanceHint_reportActualWorkDuration2"));
    fn_notify_spike_ = reinterpret_cast<int (*)(APerformanceHintSession*, bool, bool, const char*)>(
        dlsym(RTLD_DEFAULT, "APerformanceHint_notifyWorkloadSpike"));
    fn_close_session_ = reinterpret_cast<void (*)(APerformanceHintSession*)>(
        dlsym(RTLD_DEFAULT, "APerformanceHint_closeSession"));
    fn_wd_create_ = reinterpret_cast<AWorkDuration* (*)()>(dlsym(RTLD_DEFAULT, "AWorkDuration_create"));
    fn_wd_set_cpu_ = reinterpret_cast<void (*)(AWorkDuration*, int64_t)>(dlsym(RTLD_DEFAULT, "AWorkDuration_setActualCpuDurationNanos"));
    fn_wd_set_gpu_ = reinterpret_cast<void (*)(AWorkDuration*, int64_t)>(dlsym(RTLD_DEFAULT, "AWorkDuration_setActualGpuDurationNanos"));
    fn_wd_set_total_ = reinterpret_cast<void (*)(AWorkDuration*, int64_t)>(dlsym(RTLD_DEFAULT, "AWorkDuration_setActualTotalDurationNanos"));
    fn_wd_release_ = reinterpret_cast<void (*)(AWorkDuration*)>(dlsym(RTLD_DEFAULT, "AWorkDuration_release"));
  }

  std::mutex lock_;
  bool resolved_ = false;
  APerformanceHintManager* mgr_ = nullptr;
  APerformanceHintSession* session_ = nullptr;
  std::vector<int32_t> tids_;
  int64_t target_ns_ = 16666666ll;

  APerformanceHintManager* (*fn_get_mgr_)() = nullptr;
  APerformanceHintSession* (*fn_create_session_)(APerformanceHintManager*, const int32_t*, size_t, int64_t) = nullptr;
  int (*fn_set_threads_)(APerformanceHintSession*, const int32_t*, size_t) = nullptr;
  int (*fn_update_target_)(APerformanceHintSession*, int64_t) = nullptr;
  int (*fn_report_work_)(APerformanceHintSession*, int64_t) = nullptr;
  int (*fn_report_work2_)(APerformanceHintSession*, AWorkDuration*) = nullptr;
  int (*fn_notify_spike_)(APerformanceHintSession*, bool, bool, const char*) = nullptr;
  void (*fn_close_session_)(APerformanceHintSession*) = nullptr;
  AWorkDuration* (*fn_wd_create_)() = nullptr;
  void (*fn_wd_set_cpu_)(AWorkDuration*, int64_t) = nullptr;
  void (*fn_wd_set_gpu_)(AWorkDuration*, int64_t) = nullptr;
  void (*fn_wd_set_total_)(AWorkDuration*, int64_t) = nullptr;
  void (*fn_wd_release_)(AWorkDuration*) = nullptr;
};

GpuAdpfSession g_gpu_adpf;

// Discovers high-capacity (big) CPU cores via sysfs cpu_capacity / cpufreq and binds the calling
// thread when a heterogeneous topology exists. Invariant: never passes an empty cpu_set_t (0x0)
// and skips pinning on All-Big SoCs (min_cap * 100 >= max_cap * 80) so EAS retains thermal headroom.
void apply_big_core_affinity() {
  if (!g_affinity_auto) return;
  long ncpus = sysconf(_SC_NPROCESSORS_CONF);
  if (ncpus <= 1 || ncpus > CPU_SETSIZE) return;
  std::vector<long> cap(static_cast<size_t>(ncpus), 0);
  long max_cap = 0, min_cap = -1;
  for (long i = 0; i < ncpus; ++i) {
    char p[128];
    long v = 0;
    snprintf(p, sizeof p, "/sys/devices/system/cpu/cpu%ld/cpu_capacity", i);
    if (FILE* f = fopen(p, "r")) {
      if (fscanf(f, "%ld", &v) != 1) v = 0;
      fclose(f);
    }
    if (v <= 0) {
      snprintf(p, sizeof p, "/sys/devices/system/cpu/cpu%ld/cpufreq/cpuinfo_max_freq", i);
      if (FILE* f = fopen(p, "r")) {
        if (fscanf(f, "%ld", &v) != 1) v = 0;
        fclose(f);
      }
    }
    cap[static_cast<size_t>(i)] = v;
    if (v > max_cap) max_cap = v;
    if (v > 0 && (min_cap < 0 || v < min_cap)) min_cap = v;
  }
  if (max_cap <= 0 || min_cap == max_cap) return;  // homogeneous or sysfs unreadable
  if (min_cap > 0 && min_cap * 100 >= max_cap * 80) return;  // All-Big SoC guard
  const long threshold = min_cap + (max_cap - min_cap) / 2;
  cpu_set_t set;
  CPU_ZERO(&set);
  for (long i = 0; i < ncpus; ++i) {
    if (cap[static_cast<size_t>(i)] >= threshold) CPU_SET(static_cast<int>(i), &set);
  }
  if (CPU_COUNT(&set) == 0) return;  // invariant guard: never set empty affinity mask
  if (sched_setaffinity(0, sizeof set, &set) == 0) {
    (void)setpriority(PRIO_PROCESS, 0, -4);
  }
}
bool g_frame_hint = true;  // --no-frame-hint: no performance hint session (frame_hint.hpp)

// Pins low-priority background workers (idle PSO pre-warming) to efficiency cores when
// a heterogeneous big.LITTLE cluster exists and lowers scheduling priority to nice +10.
void apply_efficiency_core_affinity() {
  (void)setpriority(PRIO_PROCESS, 0, 10);
  long ncpus = sysconf(_SC_NPROCESSORS_CONF);
  if (ncpus <= 1 || ncpus > CPU_SETSIZE) return;
  std::vector<long> cap(static_cast<size_t>(ncpus), 0);
  long max_cap = 0, min_cap = -1;
  for (long i = 0; i < ncpus; ++i) {
    char p[128];
    long v = 0;
    snprintf(p, sizeof p, "/sys/devices/system/cpu/cpu%ld/cpu_capacity", i);
    if (FILE* f = fopen(p, "r")) {
      if (fscanf(f, "%ld", &v) != 1) v = 0;
      fclose(f);
    }
    if (v <= 0) {
      snprintf(p, sizeof p, "/sys/devices/system/cpu/cpu%ld/cpufreq/cpuinfo_max_freq", i);
      if (FILE* f = fopen(p, "r")) {
        if (fscanf(f, "%ld", &v) != 1) v = 0;
        fclose(f);
      }
    }
    cap[static_cast<size_t>(i)] = v;
    if (v > max_cap) max_cap = v;
    if (v > 0 && (min_cap < 0 || v < min_cap)) min_cap = v;
  }
  if (max_cap <= 0 || min_cap == max_cap) return;
  if (min_cap > 0 && min_cap * 100 >= max_cap * 80) return;  // All-Big SoC guard
  const long threshold = min_cap + (max_cap - min_cap) / 2;
  cpu_set_t set;
  CPU_ZERO(&set);
  for (long i = 0; i < ncpus; ++i) {
    if (cap[static_cast<size_t>(i)] < threshold) CPU_SET(static_cast<int>(i), &set);
  }
  if (CPU_COUNT(&set) == 0) return;  // invariant guard: never set empty affinity mask
  (void)sched_setaffinity(0, sizeof set, &set);
}

void write_prewarm_status_json(const std::string& cache_dir, uint64_t warmed, uint64_t skipped_bad,
                               bool paused_thermal, bool done) {
  const std::string final_path = cache_dir + "/prewarm-status.json";
  const std::string tmp_path = final_path + ".tmp";
  int fd = open(tmp_path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
  if (fd < 0) return;
  char buf[256];
  int n = snprintf(buf, sizeof buf,
                   "{\"warmed\":%llu,\"skipped_bad\":%llu,\"paused_thermal\":%s,\"done\":%s}\n",
                   static_cast<unsigned long long>(warmed),
                   static_cast<unsigned long long>(skipped_bad),
                   paused_thermal ? "true" : "false",
                   done ? "true" : "false");
  if (n > 0) {
    (void)!write(fd, buf, static_cast<size_t>(n));
    (void)fsync(fd);
  }
  close(fd);
  (void)rename(tmp_path.c_str(), final_path.c_str());
}

void trim_line(std::string& s) {
  while (!s.empty() && (s.back() == '\n' || s.back() == '\r' || s.back() == ' ' || s.back() == '\t'))
    s.pop_back();
  size_t start = 0;
  while (start < s.size() && (s[start] == ' ' || s[start] == '\t')) ++start;
  if (start > 0) s.erase(0, start);
}

void collect_blob_files(const std::string& dir_path, std::vector<std::string>& out, int depth) {
  if (depth > 2 || out.size() >= 512) return;
  DIR* d = opendir(dir_path.c_str());
  if (!d) return;
  while (dirent* e = readdir(d)) {
    if (e->d_name[0] == '.') continue;
    std::string full = dir_path + "/" + e->d_name;
    struct stat st {};
    if (stat(full.c_str(), &st) != 0) continue;
    if (S_ISDIR(st.st_mode)) {
      if (strncmp(e->d_name, "blobs-", 6) == 0 || strcmp(e->d_name, "spirv") == 0) {
        collect_blob_files(full, out, depth + 1);
      }
    } else if (S_ISREG(st.st_mode) && st.st_size > 0 && st.st_size <= (16ll << 20)) {
      const char* dot = strrchr(e->d_name, '.');
      if (dot && (strcmp(dot, ".pso") == 0 || strcmp(dot, ".spv") == 0 ||
                  strcmp(dot, ".bin") == 0 || strcmp(dot, ".blob") == 0)) {
        out.push_back(std::move(full));
        if (out.size() >= 512) break;
      }
    }
  }
  closedir(d);
}

std::string format_log(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  char line[512];
  va_list again;
  va_copy(again, ap);
  const int n = vsnprintf(line, sizeof line, fmt, ap);
  va_end(ap);
  std::string out;
  if (n >= static_cast<int>(sizeof line)) {
    out.resize(static_cast<size_t>(n) + 1);
    vsnprintf(&out[0], out.size(), fmt, again);
    out.pop_back();
  } else if (n > 0) {
    out.assign(line, static_cast<size_t>(n));
  }
  va_end(again);
  return out;
}

void say(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  char line[512];
  va_list again;
  va_copy(again, ap);
  const int n = vsnprintf(line, sizeof line, fmt, ap);
  va_end(ap);
  if (n >= static_cast<int>(sizeof line)) {  // a long one (--trace's lines)
    std::string all(static_cast<size_t>(n) + 1, 0);
    vsnprintf(&all[0], all.size(), fmt, again);
    fprintf(stderr, "gpu-host: %s\n", all.c_str());
  } else {
    fprintf(stderr, "gpu-host: %s\n", line);
  }
  va_end(again);
  fflush(stderr);
}

char g_attempt[49] = "unknown";

using StartupClock = std::chrono::steady_clock;

StartupClock::time_point stage_begin(const char* name) {
  say("stage name=%s phase=begin", name);
  return StartupClock::now();
}

void stage_end(const char* name, StartupClock::time_point begin, const char* result) {
  const auto elapsed =
      std::chrono::duration_cast<std::chrono::microseconds>(StartupClock::now() - begin);
  say("stage name=%s phase=end elapsed_us=%lld result=%s", name, (long long)elapsed.count(), result);
}

int terminal(const char* result, int code) {
  say("terminal result=%s exit_code=%d", result, code);
  return code;
}

#define VERBOSE(...) \
  do { \
    if (g_verbose) say(__VA_ARGS__); \
  } while (0)

uint64_t load64(volatile uint8_t* p) {
  return __atomic_load_n(reinterpret_cast<volatile uint64_t*>(p), __ATOMIC_SEQ_CST);
}
uint32_t load32(volatile uint8_t* p) {
  return __atomic_load_n(reinterpret_cast<volatile uint32_t*>(p), __ATOMIC_SEQ_CST);
}
void store64(volatile uint8_t* p, uint64_t v) {
  __atomic_store_n(reinterpret_cast<volatile uint64_t*>(p), v, __ATOMIC_SEQ_CST);
}
void store32(volatile uint8_t* p, uint32_t v) {
  __atomic_store_n(reinterpret_cast<volatile uint32_t*>(p), v, __ATOMIC_SEQ_CST);
}

// The clock the completion records' gpu_start_ns/gpu_end_ns are taken on: metal2vulkan's runtime
// counts CLOCK_MONOTONIC on Android, and the pinned reims-vgpu forwards those times unchanged
// (Domain::Device - an offset between the clocks leaves a run's length as it is), so the third time
// of a latency is read on CLOCK_MONOTONIC too. CLOCK_MONOTONIC_RAW here would measure the NTP slew
// between the two clocks as well as the delay, which is the one thing this line exists to tell
// apart.
static uint64_t record_now_ns() {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return static_cast<uint64_t>(ts.tv_sec) * 1000000000ull + static_cast<uint64_t>(ts.tv_nsec);
}

constexpr uint64_t kProducer = offsetof(RgfxRingHeader, producer);
constexpr uint64_t kConsumer = offsetof(RgfxRingHeader, consumer);
constexpr uint64_t kConsumerIdle = offsetof(RgfxRingHeader, consumer_idle);
constexpr uint64_t kArmed = offsetof(RgfxRingHeader, armed);

// Borrowed for one post only: a local wire struct, or this connection's receive packet.
// Even a deferred post copies the whole message into the ring before returning.
struct ControlMessage {
  const uint8_t* data;
  size_t size;
};

template <typename T>
ControlMessage bytes_of(const T& message) {
  static_assert(sizeof(T) >= sizeof(RgfxMsgHeader));
  return {reinterpret_cast<const uint8_t*>(&message), sizeof(T)};
}

// Whether the peer of a connection that owes us nothing has gone: it sends nothing while its
// call is in flight, so anything to read is its end.
bool peer_gone(int fd) {
  pollfd p = {fd, POLLIN, 0};
  if (poll(&p, 1, 0) <= 0) return false;
  char c;
  ssize_t n = recv(fd, &c, 1, MSG_PEEK | MSG_DONTWAIT);
  return n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR);
}

struct Queue {
  RgfxQueueCreate create;
  uint64_t last_producer = 0;  // the completion ring's producer at the last look
  uint64_t completed = 0;      // the last command buffer its completion ring says is complete
  uint64_t posted_seen = 0;    // -v: the submission ring's producer at the last look (0: none yet)
};

// A surface's block in place: the region block that names its pages, and who holds it.
struct SurfaceBlock {
  uint32_t surface = 0;  // its IOSurfaceID
  uint64_t offset = 0;   // the block's, in the region
  uint64_t size = 0;     // the bytes its holders use
  uint64_t serial = 0;
  uint64_t ram_offset = 0, length = 0;  // its pages in the surface RAM
  std::map<uint64_t, int> holds;        // client -> its asks not yet let go; none and not `making`
                                        // or `releasing`: the device refused its release
  bool making = true;                   // its SURFACE_PAGES is not answered yet
  bool releasing = false;               // its BLOCK_RELEASE is not answered yet
  uint64_t cpu_gen = 0;                 // its count of read-write CPU locks
  bool syncing = false;                 // a CPU lock of it is making its pages current
  bool written = false;                 // a command buffer wrote it since the pages were last made current
  std::vector<std::pair<uint64_t, uint64_t>> writes;  // (queue, seqno) of the buffers that write it, not retired
};

// A shared event's port, by its name: what the kext keeps of one (RgfxPortName), and the
// display's event made of it.
struct EventPort {
  bool exporting = false;
  bool exported = false;
  uint64_t display_obj = 0;  // the display's own event of the name, 0 while it has none
  uint64_t value = 0;        // the event's value as the display's listen queue told it
};

// A guest process's client: its context, its blocks and its queues.
struct Client {
  uint64_t id = 0;
  uint64_t key = 0;
  std::string name;  // its process, for the log
  int connections = 0;
  int calls = 0;  // in flight
  std::atomic<bool> closed{false};  // its close has begun: no call starts
  bool has_context = false;
  uint32_t context = 0;
  uint32_t first_unit = 0, units = 0;  // its run of the GPU's addresses (RgfxContextSlots.hpp)
  std::map<uint64_t, uint64_t> blocks;  // region offset -> bytes
  std::vector<Queue> queues;
  uint64_t creating_queue = 0;
  uint64_t wakes = 0;
  std::condition_variable wakes_changed;  // guarded by Host::lock_: closed or calls == 0
  // Decoupled per-client completion wakeup path: never contends on Host::lock_.
  alignas(64) std::mutex wake_lock;
  std::condition_variable wake_cv;
  std::atomic<uint64_t> wakes_atomic{0};
  // Unified CLOCK_MONOTONIC 5-stage completion telemetry (submit -> gpu_done -> publish -> wake -> present).
  std::atomic<uint64_t> last_submit_ns{0};
  std::atomic<uint64_t> last_gpu_done_ns{0};
  std::atomic<uint64_t> last_publish_ns{0};
  std::atomic<uint64_t> last_wake_ns{0};
  // 5-stage microsecond histograms guarded by wake_lock (100 us buckets up to 25.5 ms).
  uint64_t stage_L_100us[256] = {};
  uint64_t stage_count = 0, stage_L_sum_us = 0, stage_L_max_us = 0;
  uint64_t stage_submit_to_gpu_us = 0, stage_gpu_to_pub_us = 0, stage_pub_to_wake_us = 0;
  uint64_t stage_first_ns = 0;
  // A second's command buffers, for the log: how many completed, and the GPU's time for them.
  uint64_t gpu_buffers = 0, gpu_ns = 0, gpu_longest_ns = 0, gpu_first_ns = 0;
  // The delivery of completions, as the record's own times say: from the GPU ending a command
  // buffer to this process reading its completion record. 1 ms buckets to 255, the rest in the
  // last one: the distribution says whether the wait is the GPU or the delivery.
  uint64_t lat_ms[256] = {};
  uint64_t lat_count = 0, lat_sum_ms = 0, lat_max_ms = 0, lat_run_ns = 0, lat_first_ns = 0;
  std::map<uint64_t, std::pair<uint64_t, uint64_t>> calls_noted;  // op << 32 | selector -> count, microseconds
  std::map<uint32_t, uint64_t> submits_noted;  // -v: a Submit's message type -> count
  uint64_t refusal_cache_hits = 0;             // -v: cached pipeline refusals answered without posting
  std::chrono::steady_clock::time_point calls_since;
  // And what was in the command buffers it posted meanwhile: encoders by kind, draws, bytes.
  uint64_t posted_buffers = 0, posted_bytes = 0, passes = 0, computes = 0, blits = 0, draws = 0, dispatches = 0;
};

class Host {
 public:
  bool start(DisplayOut* display, uint64_t surface_ram_bytes) {
    display_out_ = display;
    RvgMemoryRange ram_range = {};
    RvgMemoryMap ram_map = {&ram_range, 1};
    if (surface_ram_bytes) {
      // The surfaces' memory: a file ikernel's processes map their surfaces from, all of it
      // mapped here for the device, for as long as the process lives.
      ram_fd_ = static_cast<int>(syscall(SYS_memfd_create, "idroid-surfaces", MFD_CLOEXEC));
      void* at = MAP_FAILED;
      if (ram_fd_ >= 0 && ftruncate(ram_fd_, static_cast<off_t>(surface_ram_bytes)) == 0)
        at = mmap(nullptr, surface_ram_bytes, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_NORESERVE, ram_fd_, 0);
      if (at == MAP_FAILED) {
        say("no surface RAM of %llu MiB (%s): surfaces are copied", (unsigned long long)(surface_ram_bytes >> 20),
            strerror(errno));
        if (ram_fd_ >= 0) close(ram_fd_);
        ram_fd_ = -1;
      } else {
        ram_size_ = surface_ram_bytes;
        ram_range.physical_address = kSurfaceRamBase;
        ram_range.physical_length = surface_ram_bytes;
        ram_range.host_address = at;
      }
    }
    RvgGraphicsCallbacks cb = {};
    cb.struct_size = sizeof cb;
    cb.ctx = this;
    cb.raise_interrupt = &Host::raise;
    RvgGraphicsDeviceConfig config = {};
    config.struct_size = sizeof config;
    config.callbacks = &cb;
    config.guest_arch = RVG_GUEST_ARCH_ARM64;
    // The display's window, the image reader's: the library draws what is presented into it.
    RvgWindowConfig window = {};
    window.struct_size = sizeof window;
    if (display) {
      window.mode_width = static_cast<uint16_t>(display->width());
      window.mode_height = static_cast<uint16_t>(display->height());
      rvg_android_set_native_window(display->window());
      config.window = &window;
    }
    if (ram_size_) config.memory_map = &ram_map;
    say("admission mapped_surface_mib=%llu window=%d", (unsigned long long)(ram_size_ >> 20),
        config.window != nullptr);
    // The runtime's actual device detection and opening happen within this single call.
    say("stage name=runtime_device_detection coverage=unavailable reason=inside_device_create");
    const auto t0 = stage_begin("device_create");
    RvgStatus status = rvg_graphics_device_create(&config, &device_);
    const auto init_ms =
        std::chrono::duration_cast<std::chrono::milliseconds>(StartupClock::now() - t0).count();
    const char* create_result = status != RVG_OK ? "failed" : device_ ? "ok" : "no_device";
    stage_end("device_create", t0, create_result);
    say("device-create status=%u result=%s", status, create_result);
    if (status != RVG_OK || !device_) {
      say("no graphics device (status %u, %lld ms)", status, (long long)init_ms);
      return false;
    }
    if (g_probe_bench) {
      say("probe-bench: create_ms=%lld surface_ram_mib=%llu", (long long)init_ms,
          (unsigned long long)(ram_size_ >> 20));
    }
    region_ = static_cast<volatile uint8_t*>(rvg_graphics_device_region(device_, &size_));
    // The framebuffer driver's start (ReimsGraphics::start): the device checked, reset, its
    // features taken, the control rings' counts taken as they stand, then the driver ready.
    if (read_reg(RGFX_REG_MAGIC) != RGFX_MAGIC || read_reg(RGFX_REG_VERSION) != RGFX_VERSION) {
      say("not the device, or not wire version %u", RGFX_VERSION);
      return false;
    }
    uint64_t size = (static_cast<uint64_t>(read_reg(RGFX_REG_REGION_SIZE_HI)) << 32) |
                    read_reg(RGFX_REG_REGION_SIZE_LO);
    if (!region_ || size != size_ || size_ <= RGFX_CONTEXT_ALLOCATIONS_OFFSET + RGFX_CURSOR_SPAN) {
      say("a region of %llu bytes, the register says %llu", (unsigned long long)size_,
          (unsigned long long)size);
      return false;
    }
    features_ = (static_cast<uint64_t>(read_reg(RGFX_REG_FEATURES_HI)) << 32) |
                read_reg(RGFX_REG_FEATURES_LO);
    features_ext_ = read_reg(RGFX_REG_FEATURES_EXT);
    write_reg(RGFX_REG_STATUS, RGFX_STATUS_RESET);
    // Surfaces in place need both of the device: its use of their pages, and a cache of its own.
    surfaces_in_place_ = ram_size_ != 0 && (features_ & RGFX_FEATURE_SURFACE_PAGES) &&
                         (features_ & RGFX_FEATURE_SURFACE_CACHE);
    // Negotiate commit ordering whenever offered (needed for cross-queue ordering such as async
    // replaceRegion: uploads even when surfaces are copied). For cached surfaces in place, also
    // negotiate surface ordering: an import-time wait cannot order later writes to the same
    // texture.
    uint32_t carried = RGFX_FEATURE_SHARED_EVENT_NAMES | RGFX_FEATURE_COMMIT_ORDER;
    if (surfaces_in_place_) carried |= RGFX_FEATURE_SURFACE_ORDER;
    write_reg(RGFX_REG_DRIVER_FEATURES_LO, static_cast<uint32_t>(features_) & carried);
    constexpr uint64_t kCarriedHi = RGFX_FEATURE_PIPELINE_KEYS | RGFX_FEATURE_PIPELINE_ANSWERS;
    write_reg(RGFX_REG_DRIVER_FEATURES_HI, static_cast<uint32_t>((features_ & kCarriedHi) >> 32));
    produced_ = load64(ring0_submit() + kProducer);
    consumed_ = load64(ring0_complete() + kConsumer);
    write_reg(RGFX_REG_STATUS, RGFX_STATUS_DRIVER_READY);
    if (read_reg(RGFX_REG_STATUS) != RGFX_STATUS_DRIVER_READY) {
      say("the device did not take DRIVER_READY");
      return false;
    }
    taken_ = (static_cast<uint64_t>(read_reg(RGFX_REG_DRIVER_FEATURES_HI)) << 32) |
             read_reg(RGFX_REG_DRIVER_FEATURES_LO);
    if (taken_ & RGFX_FEATURE_PIPELINE_KEYS)
      shared_pipelines_ = std::make_unique<SharedPipelines>();
    arm_control();
    region_fd_ = find_region_file();
    if (region_fd_ < 0) {
      say("the region's file is not among this process's");
      return false;
    }
    const uint64_t end = (size_ - RGFX_CURSOR_SPAN) & ~(kPage - 1);
    free_[RGFX_CONTEXT_ALLOCATIONS_OFFSET] = end - RGFX_CONTEXT_ALLOCATIONS_OFFSET;
    perf_.init();
    peers_.start([this](uint64_t watch_id) { on_peer_gone(watch_id); });
    service_ = std::thread([this] {
      apply_big_core_affinity();
      if (g_frame_hint) g_gpu_adpf.register_current_thread();
      service_loop();
    });
    if (shared_pipelines_ && (taken_ & RGFX_FEATURE_PIPELINE_ANSWERS))
      seed_shared_pipelines();
    RgfxDeviceInfo info;
    memcpy(&info, const_cast<uint8_t*>(region_) + RGFX_DEVICE_INFO_OFFSET, sizeof info);
    if (info.version == RGFX_DEVICE_INFO_VERSION && info.name_len) {
      const int name_len = static_cast<int>(std::min<size_t>(info.name_len, sizeof info.name));
      say("device source=runtime coverage=measured name=\"%.*s\"", name_len,
          reinterpret_cast<const char*>(info.name));
    } else {
      say("device source=runtime coverage=unavailable reason=device_info_name_unavailable");
    }
    // A context's units hold twice the device's largest buffer.
    context_units_ = rgfxContextUnitsFor(
        info.version == RGFX_DEVICE_INFO_VERSION ? info.sizes[RGFX_DEVICE_INFO_MAX_BUFFER_LENGTH] : 0);
    say("wire %u, region %llu MiB, features 0x%llx ext 0x%x, taken 0x%llx, device info "
        "version %u",
        RGFX_VERSION, (unsigned long long)(size_ >> 20), (unsigned long long)features_,
        features_ext_, (unsigned long long)taken_, info.version);
    say("surfaces: %s (surface RAM %llu MiB, linear textures' rows aligned to %u bytes)",
        surfaces_in_place_ ? "in place, cached" : "copied", (unsigned long long)(ram_size_ >> 20),
        info.version == RGFX_DEVICE_INFO_VERSION ? info.min_linear_alignment_bgra8 : 0);
    perf_.apply_placement();
    return true;
  }

  // The runtime bounds the drain and flushes its pipeline cache. Keep the listener
  // alive until _exit so main cannot return while the flush is in progress.
  [[noreturn]] static void shutdown_gracefully(int timeout_ms) {
    g_stopping.store(true, std::memory_order_release);
    bool clean = rvg_quiesce_for_exit(timeout_ms);
    fprintf(stderr, "gpu-host: quiesced (%s)\n", clean ? "clean" : "not clean");
    _exit(terminal(clean ? "sigterm_quiesced" : "sigterm_quiesce_incomplete", 0));
  }

  // Per display connection, in milliseconds. -v separates time waiting for the
  // producer from the window copy and posting the release.
  struct SwapTimes {
    double since = 0, wait = 0, copy = 0, release = 0;
    unsigned count = 0;

    void note(double start, double ready, double copied, double end) {
      if (!count) since = start;
      wait += ready - start;
      copy += copied - ready;
      release += end - copied;
      if (++count < 2 || end - since < 1000) return;
      say("swaps: %u frames, mean wait %.2f ms, copy %.2f ms, release %.2f ms",
          count, wait / count, copy / count, release / count);
      *this = {};
    }
  };

  // Place a newly spawned gpu-client-* thread onto performance cores immediately.
  void boost_client_thread(const char* name) {
    perf_.place_thread(static_cast<int32_t>(syscall(SYS_gettid)), name);
  }

  // One connection, to its end.
  void serve(int fd) {
    bool display = false;
    SwapTimes swaps;
    Client* client = nullptr;
    auto peer = peers_.add(fd);
    std::vector<uint8_t> packet(sizeof(gpulink::Request) + gpulink::kStructMax);
    std::vector<uint8_t> struct_out;
    for (;;) {
      ssize_t n;
      do n = recv(fd, packet.data(), packet.size(), 0);
      while (n < 0 && errno == EINTR);
      if (n <= 0) break;
      gpulink::Request rq;
      if (static_cast<size_t>(n) < sizeof rq) break;
      memcpy(&rq, packet.data(), sizeof rq);
      if (rq.magic != gpulink::kMagic || rq.scalars_in > gpulink::kScalars ||
          rq.scalars_out > gpulink::kScalars ||
          sizeof rq + rq.struct_in_size != static_cast<size_t>(n))
        break;
      gpulink::Reply rp = {};
      struct_out.clear();
      int pass_fd = -1;
      switch (rq.op) {
        case gpulink::kHello: {
          Record r = {};
          r.magic = kRecordMagic;
          r.wire_version = RGFX_VERSION;
          r.region_size = size_;
          r.features = features_;
          r.taken = taken_;
          r.features_ext = features_ext_;
          r.device_info_size = sizeof(RgfxDeviceInfo);
          r.video_caps_size = sizeof(RgfxVideoCaps);
          struct_out.resize(sizeof r + r.device_info_size + r.video_caps_size);
          memcpy(struct_out.data(), &r, sizeof r);
          memcpy(struct_out.data() + sizeof r, const_cast<uint8_t*>(region_) + RGFX_DEVICE_INFO_OFFSET,
                 r.device_info_size + r.video_caps_size);
          break;
        }
        case gpulink::kOpen:
          if (client) {
            rp.result = kIOReturnBadArgument;
            break;
          }
          client = new_client(fd);
          if (peer && client) {
            std::lock_guard<std::mutex> hold(lock_);
            conn_clients_[peer->id] = client;
          }
          rp.client = client->id;
          rp.key = client->key;
          pass_fd = region_fd_;
          break;
        case gpulink::kAttach:
          if (client || !(client = attach(rq.client, rq.key))) {
            rp.result = kIOReturnNotOpen;
          } else if (peer) {
            std::lock_guard<std::mutex> hold(lock_);
            conn_clients_[peer->id] = client;
          }
          break;
        case gpulink::kEventPort: {
          std::lock_guard<std::mutex> hold(lock_);
          if (!(taken_ & RGFX_FEATURE_SHARED_EVENT_NAMES)) {
            rp.result = kIOReturnUnsupported;
            break;
          }
          rp.scalars_out = 1;
          rp.out[0] = ++event_names_;
          events_[rp.out[0]] = EventPort{};
          break;
        }
        case gpulink::kEventUnname:
          event_unname(rq.in[0]);
          break;
        case gpulink::kEventWait:
          rp.scalars_out = 1;
          rp.result = display_wait(fd, peer.get(), rq.in[0], rq.in[1], rq.in[2], &rp.out[0]);
          break;
        case gpulink::kEventSignal:
          rp.result = display_signal(rq.in[0], rq.in[1]);
          break;
        case gpulink::kSwap: {
          if (rq.scalars_in != 8 || !rq.in[0] || rq.in[0] > UINT32_MAX || rq.in[5] > UINT32_MAX) {
            rp.result = kIOReturnBadArgument;
            break;
          }
          // The display connection arrives after the startup thread scan.
          // Place its worker once, like the service and display relay threads.
          if (!display) {
            display = true;
            pthread_setname_np(pthread_self(), "display-link-rx");
            perf_.boost_tid(static_cast<int32_t>(syscall(SYS_gettid)), -8, true);
          }
          uint64_t now = 0;
          const double start = g_verbose ? trace_now_ms() : 0;
          double ready = 0, copied_at = 0;
          std::optional<FrameTrace> frame;
          if (g_trace_frames)
            frame.emplace(say, record_now_ns, "swap", static_cast<uint32_t>(rq.in[0]), rq.in[1],
                          rq.in[3], rq.in[4], rq.in[6], rq.in[7]);
          rp.scalars_out = 1;
          const auto result = gpulink::run_swap(
              [&] {
                const bool ok = display_wait(fd, peer.get(), rq.in[3], rq.in[4], rq.in[5], &now) == kIOReturnSuccess;
                if (frame) frame->mark(FrameTrace::Ready);
                return ok;
              },
              [&](uint64_t* copied) {
                if (g_verbose) ready = trace_now_ms();
                const bool ok = present(static_cast<uint32_t>(rq.in[0]), copied, rq.in[1], rq.in[2],
                                        frame ? &*frame : nullptr) == kIOReturnSuccess;
                if (frame) frame->mark(FrameTrace::Returned);
                return ok;
              },
              [&] {
                if (g_verbose) copied_at = trace_now_ms();
                return display_signal(rq.in[6], rq.in[7]) == kIOReturnSuccess;
              });
          rp.out[0] = static_cast<uint64_t>(result);
          // Read -v's end before any log write and finish the frame trace before the -v
          // summary, so neither log's formatting is charged to a release interval.
          const double end = g_verbose && result == gpulink::SwapResult::Released ? trace_now_ms() : 0;
          if (frame) frame->finish(static_cast<uint64_t>(result));
          if (g_verbose && result == gpulink::SwapResult::Released)
            swaps.note(start, ready, copied_at, end);
          break;
        }
        case gpulink::kPresent: {
          FgActivityGuard fg_guard;
          std::optional<FrameTrace> frame;
          if (g_trace_frames) {
            frame.emplace(say, record_now_ns, "present", static_cast<uint32_t>(rq.in[0]),
                          rq.scalars_in > 1 ? rq.in[1] : 0);
            frame->mark(FrameTrace::Ready);  // no producer wait in this request
          }
          rp.scalars_out = 1;
          rp.result = present(static_cast<uint32_t>(rq.in[0]), &rp.out[0], rq.scalars_in > 1 ? rq.in[1] : 0,
                              rq.scalars_in > 2 ? rq.in[2] : 0, frame ? &*frame : nullptr,
                              rq.scalars_in > 3 && rq.in[3] == 1);
          if (frame) {
            frame->mark(FrameTrace::Returned);
            frame->finish(static_cast<uint32_t>(rp.result));
          }
          break;
        }
        case gpulink::kSurfaceRam:
          if (!surfaces_in_place_) {
            rp.result = kIOReturnUnsupported;
            break;
          }
          rp.scalars_out = 1;
          rp.out[0] = ram_size_;
          pass_fd = ram_fd_;
          break;
        case gpulink::kSurfaceLock:
          rp.result = surface_lock(fd, static_cast<uint32_t>(rq.in[0]), rq.in[1] != 0);
          break;
        case gpulink::kSurfaceGone:
          rp.result = surface_gone(fd, static_cast<uint32_t>(rq.in[0]));
          break;
        case gpulink::kEventExport:
        case gpulink::kEventImport:
        case gpulink::kMethod: {
          if (!client) {
            rp.result = kIOReturnNotOpen;
            break;
          }
          FgActivityGuard fg_guard;
          rp.scalars_out = rq.scalars_out;
          rp.result = call(*client, fd, peer.get(), rq, packet.data() + sizeof rq, rp, struct_out);
          if (rp.result != kIOReturnSuccess)
            VERBOSE("client %llu: op %u selector %#x -> %#x", (unsigned long long)client->id, rq.op,
                    rq.selector, rp.result);
          break;
        }
        default:
          rp.result = kIOReturnUnsupported;
      }
      rp.struct_out_size = static_cast<uint32_t>(struct_out.size());
      if (!send_packet(fd, rp, struct_out, pass_fd)) break;
    }
    if (peer) {
      {
        std::lock_guard<std::mutex> hold(lock_);
        conn_clients_.erase(peer->id);
      }
      peers_.remove(peer->id, fd);
    }
    if (client) detach(client);
    close(fd);
  }

  // The last records of a ring, as "type/seqno" (an answer's command buffer after ':').
  std::string records(volatile uint8_t* ring, uint64_t data) {
    const uint64_t producer = load64(ring + kProducer);
    std::string all;
    // From the ring's start where it has not wrapped, which a boot's first frames have not.
    if (producer > data) return "wrapped";
    for (uint64_t at = 0; at + 8 <= producer;) {
      uint32_t words[2];
      memcpy(words, const_cast<uint8_t*>(ring + RGFX_RING_HEADER_SIZE + at), sizeof words);
      if (words[1] < 8 || words[1] % 8) break;
      uint64_t seqno = 0, object = 0;
      if (words[1] >= 16) memcpy(&seqno, const_cast<uint8_t*>(ring + RGFX_RING_HEADER_SIZE + at + 8), 8);
      if (words[1] >= 24) memcpy(&object, const_cast<uint8_t*>(ring + RGFX_RING_HEADER_SIZE + at + 16), 8);
      char one[64];
      snprintf(one, sizeof one, "%u/%llu:%llx(%u) ", words[0], (unsigned long long)seqno,
               (unsigned long long)(object & 0xffffffff), words[1]);
      all += one;
      // A command buffer's ops, as "op" or "op[first words of its body]" for the short ones.
      if (words[0] == RGFX_CMD_COMMAND_BUFFER && words[1] >= sizeof(RgfxCommandBuffer)) {
        all += "{";
        const uint8_t* ops = const_cast<uint8_t*>(ring + RGFX_RING_HEADER_SIZE + at) + sizeof(RgfxCommandBuffer);
        for (uint64_t o = 0; o + sizeof(RgfxOpHeader) <= words[1] - sizeof(RgfxCommandBuffer);) {
          RgfxOpHeader h;
          memcpy(&h, ops + o, sizeof h);
          if (h.len < sizeof h || h.len % 8) break;
          snprintf(one, sizeof one, "%u", static_cast<unsigned>(h.tag));
          all += one;
          if (h.len > sizeof h && h.len <= sizeof h + 32) {
            all += "[";
            for (uint64_t b = sizeof h; b + 8 <= h.len; b += 8) {
              uint64_t v;
              memcpy(&v, ops + o + b, 8);
              snprintf(one, sizeof one, "%llx ", (unsigned long long)v);
              all += one;
            }
            all += "]";
          }
          all += " ";
          o += h.len;
        }
        all += "} ";
      }
      at += words[1];
    }
    if (all.size() > 6000) all = "... " + all.substr(all.size() - 6000);
    return all;
  }

  // SIGUSR1: where every client's rings stand, for a guest that waits and is not answered.
  void dump() {
    {
      std::lock_guard<std::mutex> hold(lock_);
      say("display: context %u, queue %#llx, %zu event ports", display_context_,
          (unsigned long long)display_queue_, events_.size());
      for (const auto& [name, e] : events_)
        if (e.exported || e.display_obj)
          say("  event port %llu:%s display event %#llx value %llu", (unsigned long long)name,
              e.exported ? "" : " not exported,", (unsigned long long)e.display_obj,
              (unsigned long long)e.value);
    }
    std::lock_guard<std::mutex> hold(lock_);
    say("control ring: posted %llu taken by the host %llu (idle %u); answers %llu taken %llu (armed %u); raised %llu",
        (unsigned long long)load64(ring0_submit() + kProducer), (unsigned long long)load64(ring0_submit() + kConsumer),
        load32(ring0_submit() + kConsumerIdle), (unsigned long long)load64(ring0_complete() + kProducer),
        (unsigned long long)load64(ring0_complete() + kConsumer), load32(ring0_complete() + kArmed),
        (unsigned long long)raised_);
    for (const auto& [seqno, w] : waiters_)
      say("  control message %llu (type %u) waits for its answer (type %u)", (unsigned long long)seqno,
          w.sent_type, w.type);
    {
      std::lock_guard<std::mutex> presents(present_lock_);
      for (const auto& [seqno, surface] : presents_)
        say("  the present of surface %u (control message %llu) is not answered", surface,
            (unsigned long long)seqno);
    }
    {
      std::lock_guard<std::mutex> surfaces(surface_lock_);
      say("surfaces: %zu blocks in place; %llu made, %llu locks, %llu downloads", surfaces_.size(),
          (unsigned long long)surface_serials_, (unsigned long long)surface_locks_,
          (unsigned long long)surface_downloads_);
      for (const auto& [id, b] : surfaces_)
        say("  surface %u: block %#llx, %llu KiB at %#llx, %zu holders, generation %llu%s%s%s, %zu writes pending",
            id, (unsigned long long)b.offset, (unsigned long long)(b.length >> 10),
            (unsigned long long)b.ram_offset, b.holds.size(), (unsigned long long)b.cpu_gen,
            b.making ? ", making" : "", b.releasing ? ", releasing" : "", b.written ? ", written" : "",
            b.writes.size());
    }
    for (auto& [id, c] : clients_) {
      say("client %llu (%s): context %llu, %zu queues, %d calls in flight, wakes %llu%s", (unsigned long long)id,
          c->name.c_str(), (unsigned long long)c->context, c->queues.size(), c->calls,
          (unsigned long long)c->wakes, c->closed.load() ? ", closing" : "");
      for (Queue& q : c->queues) {
        volatile uint8_t* submit = region_ + q.create.submit_offset;
        volatile uint8_t* complete = region_ + q.create.complete_offset;
        say("  queue %#llx: posted %llu taken by the host %llu (idle %u); answers %llu taken %llu (armed %u), last look %llu",
            (unsigned long long)q.create.obj_id, (unsigned long long)load64(submit + kProducer),
            (unsigned long long)load64(submit + kConsumer), load32(submit + kConsumerIdle),
            (unsigned long long)load64(complete + kProducer), (unsigned long long)load64(complete + kConsumer),
            load32(complete + kArmed), (unsigned long long)q.last_producer);
        // In pieces: a line of the log holds less than a frame's ops.
        for (const char* which : {"posted", "answers"}) {
          const std::string all = which[0] == 'p' ? records(submit, q.create.submit_data_size)
                                                  : records(complete, q.create.complete_data_size);
          for (size_t at = 0; at < all.size(); at += 700)
            say("    %s: %s", which, all.substr(at, 700).c_str());
        }
      }
    }
  }

 private:
  static constexpr uint32_t kDeferredAnswers = 256;
  static constexpr uint32_t kDeferredPerContext = 64;
  using DeferredAnswers = RgfxDeferredAnswers<kDeferredAnswers, kDeferredPerContext, kLifecycleReplyMax>;
  using SharedPipelines = RgfxSharedPipelines<256, 8>;

  struct Waiter {
    Waiter(uint32_t type, uint32_t sent_type, bool seed = false, uint32_t seed_order = 0)
        : type(type), sent_type(sent_type), seed(seed), seed_order(seed_order) {}
    uint32_t type;
    uint32_t sent_type;  // the message's, for the dump
    bool seed;
    uint32_t seed_order;
    std::condition_variable changed;
    std::vector<uint8_t> reply;
    bool done = false;
  };

  using SizeDescKey = std::array<uint8_t, sizeof(RgfxTextureDescriptor)>;
  struct SizeDescHash {
    size_t operator()(const SizeDescKey& k) const {
      // Hash the full binary descriptor in blocks, including any embedded zeros.
      return std::hash<std::string_view>{}({reinterpret_cast<const char*>(k.data()), k.size()});
    }
  };
  static constexpr size_t kSizeCacheGenMax = 8192;

  // Keep both generations' buckets across rotations (size_cache_lock_ held).
  static SizeDescKey make_size_key(const uint8_t* desc_bytes) {
    RgfxTextureDescriptor desc = {};
    memcpy(&desc, desc_bytes, sizeof desc);
    // HEAP_TEXTURE_SIZE_AND_ALIGN ignores swizzle and reserved_2c (reims_graphics_wire.h).
    desc.swizzle = 0;
    desc.reserved_2c = 0;
    SizeDescKey key;
    memcpy(key.data(), &desc, key.size());
    return key;
  }

  void rotate_size_cache() {
    size_cache_cur_.swap(size_cache_prev_);
    size_cache_cur_.clear();
  }

  bool lookup_size_cache(const SizeDescKey& key, RgfxSizeAndAlign* out_val) {
    std::lock_guard<std::mutex> hold(size_cache_lock_);
    auto it = size_cache_cur_.find(key);
    if (it != size_cache_cur_.end()) {
      *out_val = it->second;
      return true;
    }
    auto pit = size_cache_prev_.find(key);
    if (pit == size_cache_prev_.end()) return false;
    // Detach before rotating: the old generation may be cleared beneath this hit.
    auto node = size_cache_prev_.extract(pit);
    *out_val = node.mapped();
    if (size_cache_cur_.size() >= kSizeCacheGenMax) rotate_size_cache();
    size_cache_cur_.insert(std::move(node));
    return true;
  }

  void store_size_cache(const SizeDescKey& key, const RgfxSizeAndAlign& val) {
    std::lock_guard<std::mutex> hold(size_cache_lock_);
    if (size_cache_cur_.size() >= kSizeCacheGenMax) {
      // A concurrent answer for an existing key must not age out the previous generation.
      if (size_cache_cur_.count(key)) return;
      rotate_size_cache();
    }
    size_cache_cur_.try_emplace(key, val);
  }

  // ---- the device --------------------------------------------------------------------------

  uint32_t read_reg(uint32_t offset) { return rvg_graphics_device_mmio_read(device_, offset); }
  void write_reg(uint32_t offset, uint32_t value) {
    rvg_graphics_device_mmio_write_taking(device_, offset, value);
  }
  volatile uint8_t* ring0_submit() const { return region_ + RGFX_CONTROL_SUBMIT_OFFSET; }
  volatile uint8_t* ring0_complete() const { return region_ + RGFX_CONTROL_COMPLETE_OFFSET; }
  void arm_control() {
    store32(ring0_complete() + kArmed, 1);
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
  }

  // The region's file: the library maps a memfd of its own and hands out the mapping alone,
  // so it is found among this process's files by the mapping's inode.
  int find_region_file() {
    FILE* maps = fopen("/proc/self/maps", "r");
    if (!maps) return -1;
    unsigned long long inode = 0;
    char line[512];
    while (fgets(line, sizeof line, maps)) {
      unsigned long long lo, hi, off, ino;
      unsigned maj, min;
      char perms[8];
      if (sscanf(line, "%llx-%llx %7s %llx %x:%x %llu", &lo, &hi, perms, &off, &maj, &min, &ino) == 7 &&
          lo == reinterpret_cast<uintptr_t>(region_) && off == 0) {
        inode = ino;
        break;
      }
    }
    fclose(maps);
    if (!inode) return -1;
    DIR* dir = opendir("/proc/self/fd");
    if (!dir) return -1;
    int found = -1;
    while (dirent* e = readdir(dir)) {
      int fd = atoi(e->d_name);
      struct stat st;
      if (e->d_name[0] == '.' || fd == dirfd(dir) || fstat(fd, &st) != 0) continue;
      if (S_ISREG(st.st_mode) && st.st_ino == inode && static_cast<uint64_t>(st.st_size) >= size_) {
        // The same file, not one with its inode number on another filesystem: its first
        // bytes are the control ring's header as the region shows it after a store.
        found = fcntl(fd, F_DUPFD_CLOEXEC, 3);
        break;
      }
    }
    closedir(dir);
    if (found < 0) return -1;
    void* probe = mmap(nullptr, 4096, PROT_READ, MAP_SHARED, found, RGFX_CONTROL_COMPLETE_OFFSET);
    if (probe == MAP_FAILED) {
      close(found);
      return -1;
    }
    const uint32_t before = load32(ring0_complete() + kArmed);
    store32(ring0_complete() + kArmed, before ^ 1);
    const bool same = load32(static_cast<uint8_t*>(probe) + kArmed) == (before ^ 1);
    store32(ring0_complete() + kArmed, before);
    munmap(probe, 4096);
    if (!same) {
      close(found);
      return -1;
    }
    return found;
  }

  static void raise(void* ctx, uint32_t vector) {
    Host* h = static_cast<Host*>(ctx);
    if (vector != RGFX_CONTROL_VECTOR) return;
    // Its own lock, held around no call into the device: the library raises inside a
    // register write too.
    std::lock_guard<std::mutex> hold(h->irq_lock_);
    h->raised_++;
    h->irq_changed_.notify_all();
  }

  // The framebuffer driver's interrupt service: the control ring's answers taken and handed to
  // their waiters, the ring armed and looked at again; then the accelerator's look at the
  // queues' rings (RgfxAccelerator::queueInterrupt), which wakes a process's completion thread
  // for a ring whose producer moved and that holds records the process has not taken.
  void service_loop() {
    pthread_setname_np(pthread_self(), "gpu-service");
    perf_.place_thread(static_cast<int32_t>(syscall(SYS_gettid)), "gpu-service");
    perf_.apply_placement();
    const uint64_t data = RGFX_CONTROL_RING_DATA_SIZE;
    uint64_t serviced = 0;
    for (;;) {
      {
        std::unique_lock<std::mutex> hold(irq_lock_);
        irq_changed_.wait(hold, [&] { return raised_ != serviced; });
        serviced = raised_;
      }
      struct PendingReply {
        uint64_t seqno;
        uint32_t type;
        std::vector<uint8_t> bytes;
      };
      std::vector<PendingReply> pending_replies;
      bool copied = false;
      auto flush_control = [&]() {
        if (copied) {
          copy_changed_.notify_all();
          copied = false;
        }
        if (!pending_replies.empty()) {
          bool deferred_answered = false;
          {
            std::lock_guard<std::mutex> hold(lock_);
            for (auto& msg : pending_replies) {
              auto it = waiters_.find(msg.seqno);
              if (it != waiters_.end()) {
                if (it->second.seed && msg.type == RGFX_EVT_PIPELINE_REFLECTION) {
                  if (shared_pipelines_)
                    shared_pipelines_->seed(msg.bytes.data(), static_cast<uint32_t>(msg.bytes.size()),
                                            it->second.seed_order++);
                  continue;
                }
                if (it->second.type == msg.type) {
                  it->second.reply = std::move(msg.bytes);
                  it->second.done = true;
                  it->second.changed.notify_one();
                }
                continue;
              }
              RgfxMsgHeader mh = {};
              memcpy(&mh, msg.bytes.data(), sizeof mh);
              bool refused = false;
              uint8_t refused_key[DeferredAnswers::kKeyBytes] = {};
              if (msg.bytes.size() >= sizeof(RgfxMsgHeader) &&
                  deferred_answers_.answer(mh, msg.bytes.data() + sizeof(RgfxMsgHeader),
                                           static_cast<uint32_t>(msg.bytes.size() - sizeof(RgfxMsgHeader)),
                                           &refused, refused_key)) {
                if (shared_pipelines_)
                  shared_pipelines_->answered(msg.bytes.data(), static_cast<uint32_t>(msg.bytes.size()),
                                              refused ? refused_key : nullptr);
                deferred_answered = true;
              }
            }
            pending_replies.clear();
          }
          if (deferred_answered) deferred_changed_.notify_all();
        }
      };
      for (;;) {
        uint64_t produced = load64(ring0_complete() + kProducer);
        while (consumed_ != produced) {
          volatile uint8_t* rec = ring0_complete() + RGFX_RING_HEADER_SIZE + consumed_ % data;
          RgfxMsgHeader h = {};
          memcpy(&h, const_cast<uint8_t*>(rec), sizeof(uint32_t) * 2);
          if (h.size < 8 || h.size % 8 || h.size > data - consumed_ % data) {
            say("a broken record on the control completion ring (type %u, size %u)", h.type, h.size);
            abort();
          }
          // A draw notice needs only its header. Keep a plain COMPLETE on the stack too:
          // only one not answering a present needs to join the owned replies below. Copy
          // before giving the ring back, but take present_lock_ only after doing so.
          const auto* record = const_cast<const uint8_t*>(rec);
          std::vector<uint8_t> bytes;
          RgfxComplete complete;
          const bool plain = h.type == RGFX_EVT_COMPLETE && h.size == sizeof complete;
          if (plain) {
            memcpy(&complete, record, sizeof complete);
            h.seqno = complete.header.seqno;
          } else if (h.type == kPresentCopied && h.size >= sizeof h) {
            memcpy(&h.seqno, record + offsetof(RgfxMsgHeader, seqno), sizeof h.seqno);
          } else if (h.type != RGFX_MSG_PAD && h.size >= sizeof h) {
            bytes.assign(record, record + h.size);
            memcpy(&h.seqno, bytes.data() + offsetof(RgfxMsgHeader, seqno), sizeof h.seqno);
          }
          consumed_ += h.size;
          store64(ring0_complete() + kConsumer, consumed_);
          if (h.type == RGFX_MSG_PAD || h.size < sizeof h) continue;
          if (h.type == kPresentCopied) {
            {
              std::lock_guard<std::mutex> hold(present_lock_);
              auto pending = copies_.find(h.seqno);
              if (pending != copies_.end()) {
                pending->second = CopyState::kDrawn;
                copied = true;
              }
            }
            if (copied) flush_control();
            continue;
          }
          if (h.type == RGFX_EVT_COMPLETE) {
            if (present_answered(h.seqno, plain ? complete.status : status_of(bytes))) continue;
            if (plain) {
              bytes.resize(sizeof complete);
              memcpy(bytes.data(), &complete, sizeof complete);
            }
          }
          pending_replies.push_back({h.seqno, h.type, std::move(bytes)});
          if (pending_replies.size() >= 64) flush_control();
        }
        flush_control();
        arm_control();
        if (load64(ring0_complete() + kProducer) == consumed_) break;
      }
      take_display_ring();
      bool completed = false;
      std::vector<std::string> deferred_logs;
      {
        // Fast completion publication: scan completion rings first and wake each client via its
        // decoupled per-client lock/condvar BEFORE running expensive verbose command-buffer parsing.
        std::vector<std::shared_ptr<Client>> to_wake;
        {
          std::lock_guard<std::mutex> hold(lock_);
          to_wake.reserve(clients_.size());
          for (auto& [id, c] : clients_) {
            bool client_woke = false;
            for (Queue& q : c->queues) {
              volatile uint8_t* complete = region_ + q.create.complete_offset;
              uint64_t producer = load64(complete + kProducer);
              if (producer == q.last_producer) continue;
              completed |= note_completed(*c, q, complete, producer, &deferred_logs);
              q.last_producer = producer;
              if (producer != load64(complete + kConsumer)) {
                c->wakes++;
                client_woke = true;
              }
            }
            if (client_woke) {
              c->last_publish_ns.store(record_now_ns(), std::memory_order_release);
              // Publish monotonically with release ordering so guest sees all ring writes before wake.
              c->wakes_atomic.store(c->wakes, std::memory_order_release);
              to_wake.push_back(c);
            }
          }
        }
        // Wake each client strictly outside Host::lock_ to eliminate lock convoys.
        for (const std::shared_ptr<Client>& c : to_wake) {
          {
            std::lock_guard<std::mutex> wh(c->wake_lock);
          }
          c->wake_cv.notify_all();
        }
        if (completed) queues_changed_.notify_all();
        // Verbose/trace command buffer inspection runs AFTER completions are published and
        // woken, so it cannot delay the wake; --trace implies g_verbose.
        if (g_verbose) {
          std::lock_guard<std::mutex> hold(lock_);
          for (auto& [id, c] : clients_) {
            for (Queue& q : c->queues) note_posted(*c, q);
          }
        }
      }
      for (const std::string& line : deferred_logs) say("%s", line.c_str());
    }
  }

  // The display's listen queue's completion ring (the service thread's): each value another
  // holder gave one of the display's events, taken as the control ring's answers are.
  void take_display_ring() {
    const uint64_t at = display_complete_.load();
    if (!at) return;
    volatile uint8_t* ring = region_ + at;
    for (;;) {
      const uint64_t produced = load64(ring + kProducer);
      while (display_consumed_ != produced) {
        volatile uint8_t* rec = ring + RGFX_RING_HEADER_SIZE + display_consumed_ % kDisplayRing;
        uint32_t words[2];
        memcpy(words, const_cast<uint8_t*>(rec), sizeof words);
        if (words[1] < 8 || words[1] % 8 || words[1] > kDisplayRing - display_consumed_ % kDisplayRing) {
          say("a broken record on the display's ring (type %u, size %u)", words[0], words[1]);
          display_complete_.store(0);
          return;
        }
        RgfxEventSignalled s = {};
        if (words[0] == RGFX_EVT_EVENT_SIGNALLED && words[1] >= sizeof s)
          memcpy(&s, const_cast<uint8_t*>(rec), sizeof s);
        display_consumed_ += words[1];
        store64(ring + kConsumer, display_consumed_);
        if (!s.obj_id) continue;
        std::lock_guard<std::mutex> hold(lock_);
        bool advanced = false;
        for (auto& [name, e] : events_) {
          if (e.display_obj == s.obj_id && e.value < s.value) {
            e.value = s.value;
            advanced = true;
          }
        }
        if (advanced) events_changed_.notify_all();
      }
      store32(ring + kArmed, 1);
      __atomic_thread_fence(__ATOMIC_SEQ_CST);
      if (load64(ring + kProducer) == display_consumed_) break;
    }
  }

  // Posts `message` (its header's type set) on the control ring as the kext's postLifecycle
  // does, stamping its size and seqno, and waits for its answer of `reply_type` where that is
  // not 0: until it comes, or `gone` says the asker has (kIOReturnAborted; the message is
  // posted all the same).
  // Computes wrap padding and waits until `pad + size` bytes are free on ring 0 (post_lock_ held).
  uint64_t wait_ring0_room(uint64_t size) {
    const uint64_t data = RGFX_CONTROL_RING_DATA_SIZE;
    const uint64_t left = data - produced_ % data;
    const uint64_t pad = left < size ? left : 0;
    for (int spins = 0; data - (produced_ - load64(ring0_submit() + kConsumer)) < pad + size;
         spins++) {
      if (load32(ring0_submit() + kConsumerIdle) == 1) write_reg(RGFX_REG_DOORBELL, RGFX_CONTROL_RING_ID);
      // Bounded hybrid spin-before-sleep scaled by GPU tier (50/25/0 us).
      if (g_wait_spin_us > 0 && spins < static_cast<int>(g_wait_spin_us)) {
        sched_yield();
      } else {
        std::this_thread::sleep_for(std::chrono::microseconds(spins < 100 ? 50 : 1000));
      }
    }
    return pad;
  }

  // Copies an optional wrap pad and `message` into ring 0 without publishing producer (post_lock_ held).
  uint32_t write_ring0_record(ControlMessage message, uint64_t seqno, uint64_t pad) {
    const uint64_t data = RGFX_CONTROL_RING_DATA_SIZE;
    if (pad) {
      uint32_t words[2] = {RGFX_MSG_PAD, static_cast<uint32_t>(pad)};
      memcpy(const_cast<uint8_t*>(ring0_submit() + RGFX_RING_HEADER_SIZE + produced_ % data), words,
             sizeof words);
      produced_ += pad;
    }
    RgfxMsgHeader h;
    memcpy(&h, message.data, sizeof h);
    h.size = static_cast<uint32_t>(message.size);
    h.seqno = seqno;
    // As in post_run, stamp only the unpublished copy, never the caller's bytes.
    uint8_t* at = const_cast<uint8_t*>(ring0_submit() + RGFX_RING_HEADER_SIZE + produced_ % data);
    memcpy(at, message.data, message.size);
    memcpy(at, &h, sizeof h);
    produced_ += message.size;
    return h.type;
  }

  // Publishes `produced_` on ring 0 and wakes the consumer if idle (post_lock_ held).
  void publish_ring0() {
    store64(ring0_submit() + kProducer, produced_);
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    if (load32(ring0_submit() + kConsumerIdle) == 1) write_reg(RGFX_REG_DOORBELL, RGFX_CONTROL_RING_ID);
  }

  template <typename Gone>
  int32_t post(ControlMessage message, uint32_t reply_type, std::vector<uint8_t>* reply,
               uint64_t* out_seqno, Gone gone, bool is_seed = false, uint32_t seed_order = 0) {
    uint64_t seqno;
    {
      std::lock_guard<std::mutex> posting(post_lock_);
      seqno = ++seqno_;
      const uint64_t pad = wait_ring0_room(message.size);
      const uint32_t type = write_ring0_record(message, seqno, pad);
      if (reply_type != 0) {
        std::lock_guard<std::mutex> hold(lock_);
        waiters_.try_emplace(seqno, reply_type, type, is_seed, seed_order);
      }
      publish_ring0();
    }
    if (out_seqno) *out_seqno = seqno;
    if (reply_type == 0) return kIOReturnSuccess;
    std::unique_lock<std::mutex> hold(lock_);
    int32_t r = kIOReturnSuccess;
    // Only this caller erases its entry. Other posts leave the map iterator valid.
    auto it = waiters_.find(seqno);
    Waiter& waiter = it->second;
    while (!waiter.done) {
      waiter.changed.wait_for(hold, std::chrono::milliseconds(200));
      if (waiter.done) break;
      hold.unlock();  // (the caller's question may post)
      const bool is_gone = gone();
      hold.lock();
      if (is_gone && !waiter.done) {
        r = kIOReturnAborted;
        break;
      }
    }
    if (r == kIOReturnSuccess && reply) *reply = std::move(waiter.reply);
    waiters_.erase(it);
    return r;
  }
  int32_t post(ControlMessage message, uint32_t reply_type = 0, std::vector<uint8_t>* reply = nullptr) {
    return post(message, reply_type, reply, nullptr, [] { return false; });
  }

  // Posts a pipeline create onto the control ring without waiting, reserving a deferred slot
  // and publishing its seqno before the device can observe the message. Returns kIOReturnNoResources
  // without touching the ring or seqno when the context or table has no free slot.
  int32_t post_deferred(uint32_t context, ControlMessage message, uint64_t* out_seqno,
                        const uint8_t* key) {
    std::lock_guard<std::mutex> posting(post_lock_);
    const uint64_t pad = wait_ring0_room(message.size);
    int slot = -1;
    {
      std::lock_guard<std::mutex> hold(lock_);
      slot = deferred_answers_.reserve(context, key);
    }
    if (slot < 0) return kIOReturnNoResources;
    const uint64_t seqno = ++seqno_;
    __atomic_store_n(deferred_answers_.seqnoOf(slot), seqno, __ATOMIC_RELEASE);
    write_ring0_record(message, seqno, pad);
    publish_ring0();
    if (out_seqno) *out_seqno = seqno;
    return kIOReturnSuccess;
  }

  void seed_shared_pipelines() {
    constexpr uint32_t kSeedBatch = 64;
    static_assert(kSeedBatch * SharedPipelines::kKeyedReplyBytes <= RGFX_CONTROL_RING_DATA_SIZE / 4,
                  "a seed's answers leave the completion ring room");
    uint32_t handed = 0;
    while (handed < SharedPipelines::kSeeds) {
      RgfxPipelineAnswersQuery query = {};
      query.header.type = RGFX_CMD_PIPELINE_ANSWERS;
      query.first = handed;
      query.most = kSeedBatch;
      std::vector<uint8_t> reply;
      const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
      const int32_t r = post(bytes_of(query), RGFX_EVT_COMPLETE, &reply, nullptr,
                             [&] { return std::chrono::steady_clock::now() >= deadline; },
                             true, handed);
      const uint32_t count = reply.size() >= sizeof(RgfxComplete) ? status_of(reply) : 0;
      if (r != kIOReturnSuccess || reply.size() < sizeof(RgfxComplete) || count > kSeedBatch) {
        VERBOSE("pipeline answers stopped at %u (result %d, count %u)", handed, r, count);
        break;
      }
      handed += count;
      if (count < kSeedBatch) break;
    }
    uint32_t kept = 0;
    {
      std::lock_guard<std::mutex> hold(lock_);
      kept = shared_pipelines_->size();
    }
    VERBOSE("pipeline answers: %u from earlier runs, %u kept", handed, kept);
  }

  // Posts `count` whole messages lying back to back at `messages`, each header's type and size
  // set, which no one waits for, on the control ring in their order under one hold of it, and
  // rings its doorbell once after them (the kext's postRun).
  void post_run(const uint8_t* messages, uint32_t count) {
    const uint64_t data = RGFX_CONTROL_RING_DATA_SIZE;
    std::lock_guard<std::mutex> posting(post_lock_);
    for (uint32_t i = 0; i < count; i++) {
      RgfxMsgHeader h = {};
      memcpy(&h, messages, sizeof h);
      h.seqno = ++seqno_;
      const uint64_t left = data - produced_ % data;
      const uint64_t pad = left < h.size ? left : 0;
      // Room for it: the host takes what is published so far as the ring is rung.
      for (int spins = 0; data - (produced_ - load64(ring0_submit() + kConsumer)) < pad + h.size; spins++) {
        store64(ring0_submit() + kProducer, produced_);
        __atomic_thread_fence(__ATOMIC_SEQ_CST);
        if (load32(ring0_submit() + kConsumerIdle) == 1) write_reg(RGFX_REG_DOORBELL, RGFX_CONTROL_RING_ID);
        std::this_thread::sleep_for(std::chrono::microseconds(spins < 100 ? 50 : 1000));
      }
      if (pad) {
        uint32_t words[2] = {RGFX_MSG_PAD, static_cast<uint32_t>(pad)};
        memcpy(const_cast<uint8_t*>(ring0_submit() + RGFX_RING_HEADER_SIZE + produced_ % data), words,
               sizeof words);
        produced_ += pad;
      }
      uint8_t* at = const_cast<uint8_t*>(ring0_submit() + RGFX_RING_HEADER_SIZE + produced_ % data);
      memcpy(at, messages, h.size);
      memcpy(at, &h, sizeof h);
      produced_ += h.size;
      messages += h.size;
    }
    store64(ring0_submit() + kProducer, produced_);
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    if (load32(ring0_submit() + kConsumerIdle) == 1) write_reg(RGFX_REG_DOORBELL, RGFX_CONTROL_RING_ID);
  }

  // A pipeline create's identity, for refused_pipelines_: its type, the libraries its
  // functions come from (the client's own obj_ids for them, stable across its retries), and
  // everything from the first name offset on - the descriptor proper and the message tail
  // (names, constants, layouts). Excluded: the header and the new pipeline's obj_id, which
  // the client picks afresh for every attempt. False for layouts this does not know (mesh).
  bool pipeline_refusal_key(uint32_t type, const uint8_t* message, uint64_t size, uint64_t* key) {
    size_t skip;
    if (type == RGFX_CMD_RENDER_PIPELINE_CREATE && size >= sizeof(RgfxRenderPipelineCreate))
      skip = offsetof(RgfxRenderPipelineCreate, vertex_name_offset);
    else if (type == RGFX_CMD_COMPUTE_PIPELINE_CREATE && size >= sizeof(RgfxComputePipelineCreate))
      skip = offsetof(RgfxComputePipelineCreate, name_offset);
    else
      return false;
    if (size <= skip) return false;
    uint64_t h = 1469598103934665603ull;
    auto mix = [&h](const uint8_t* p, size_t n) {
      for (size_t i = 0; i < n; ++i) {
        h ^= p[i];
        h *= 1099511628211ull;
      }
    };
    mix(reinterpret_cast<const uint8_t*>(&type), sizeof type);
    if (type == RGFX_CMD_RENDER_PIPELINE_CREATE) {
      RgfxRenderPipelineCreate m;
      memcpy(&m, message, sizeof m);
      mix(reinterpret_cast<const uint8_t*>(&m.vertex_library_obj_id), sizeof m.vertex_library_obj_id);
      mix(reinterpret_cast<const uint8_t*>(&m.fragment_library_obj_id), sizeof m.fragment_library_obj_id);
    } else {
      RgfxComputePipelineCreate m;
      memcpy(&m, message, sizeof m);
      mix(reinterpret_cast<const uint8_t*>(&m.function_library_obj_id), sizeof m.function_library_obj_id);
    }
    mix(message + skip, static_cast<size_t>(size - skip));
    *key = h ? h : 1;
    return true;
  }

  // A pipeline the device would not make: what draws with it stays blank or garbled (a
  // wallpaper, a widget), or its process aborts. Said without --verbose, with the client and
  // the function, at most 64 times a run.
  void pipeline_refused(const std::string& client, uint32_t type, const uint8_t* message, uint64_t size,
                        uint32_t status) {
    static std::atomic<uint32_t> refused{0};
    uint32_t n = ++refused;
    if (n > 64) return;
    std::string name;
    if (type == RGFX_CMD_RENDER_PIPELINE_CREATE && size >= sizeof(RgfxRenderPipelineCreate)) {
      RgfxRenderPipelineCreate m;
      memcpy(&m, message, sizeof m);
      if (m.fragment_name_offset <= size && m.fragment_name_len <= size - m.fragment_name_offset)
        name.assign(reinterpret_cast<const char*>(message) + m.fragment_name_offset, m.fragment_name_len);
    } else if (type == RGFX_CMD_COMPUTE_PIPELINE_CREATE && size >= sizeof(RgfxComputePipelineCreate)) {
      RgfxComputePipelineCreate m;
      memcpy(&m, message, sizeof m);
      if (m.name_offset <= size && m.name_len <= size - m.name_offset)
        name.assign(reinterpret_cast<const char*>(message) + m.name_offset, m.name_len);
    }
    say("pipeline refused: client %s, %s pipeline %s: status %u%s", client.c_str(),
        type == RGFX_CMD_RENDER_PIPELINE_CREATE ? "render" : type == RGFX_CMD_COMPUTE_PIPELINE_CREATE ? "compute" : "other",
        name.empty() ? "(unnamed)" : name.c_str(), status, n == 64 ? " (no more of these this run)" : "");
  }

  static uint32_t status_of(const std::vector<uint8_t>& reply) {
    RgfxComplete complete = {};
    if (reply.size() < sizeof complete) return RGFX_STATUS_INVALID_ARGUMENT;
    memcpy(&complete, reply.data(), sizeof complete);
    return complete.status;
  }

  // ---- clients -----------------------------------------------------------------------------

  // Who is at the other end of `fd`, for the log: its pid and its program's name.
  static std::string peer_name(int fd) {
    ucred cred = {};
    socklen_t len = sizeof cred;
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) != 0) return "?";
    char path[64], name[64] = "?";
    snprintf(path, sizeof path, "/proc/%d/comm", cred.pid);
    if (FILE* f = fopen(path, "r")) {
      if (fgets(name, sizeof name, f)) name[strcspn(name, "\n")] = 0;
      fclose(f);
    }
    return std::to_string(cred.pid) + " " + name;
  }

  Client* new_client(int peer) {
    auto c = std::make_shared<Client>();
    c->name = peer_name(peer);
    uint64_t key = 0;
    int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
      if (read(fd, &key, sizeof key) != static_cast<ssize_t>(sizeof key)) key = 0;
      close(fd);
    }
    std::lock_guard<std::mutex> hold(lock_);
    c->id = ++client_ids_;
    c->key = key ^ (c->id * 0x9e3779b97f4a7c15ull);
    c->connections = 1;
    Client* raw = c.get();
    clients_[c->id] = std::move(c);
    VERBOSE("client %llu opened (%s)", (unsigned long long)raw->id, raw->name.c_str());
    return raw;
  }

  Client* attach(uint64_t id, uint64_t key) {
    std::lock_guard<std::mutex> hold(lock_);
    auto it = clients_.find(id);
    if (it == clients_.end() || it->second->key != key || it->second->closed) return nullptr;
    it->second->connections++;
    return it->second.get();
  }

  // A connection of the client's ended: the client's close, at the first that does, and its
  // end at the last.
  void detach(Client* c) {
    bool closer = false;
    {
      std::unique_lock<std::mutex> hold(lock_);
      if (!c->closed) {
        c->closed.store(true, std::memory_order_release);
        closer = true;
        {
          std::lock_guard<std::mutex> wh(c->wake_lock);
        }
        c->wake_cv.notify_all();
        c->wakes_changed.notify_all();
        deferred_changed_.notify_all();
        for (auto& [seqno, waiter] : waiters_) waiter.changed.notify_one();
        // Its calls in flight leave first: each sees the close at its next look.
        c->wakes_changed.wait(hold, [&] { return c->calls == 0; });
      }
    }
    if (closer) close_context(*c);
    std::lock_guard<std::mutex> hold(lock_);
    if (--c->connections == 0) {
      VERBOSE("client %llu gone (%s)", (unsigned long long)c->id, c->name.c_str());
      clients_.erase(c->id);
    }
  }

  // The context's close, as the kext's at a process's end: its queues no longer watched and
  // destroyed, its CONTEXT_CLOSE answered, then its id chunks and blocks free again.
  void close_context(Client& c) {
    std::vector<Queue> queues;
    std::map<uint64_t, uint64_t> blocks;
    bool had;
    {
      std::lock_guard<std::mutex> hold(lock_);
      queues.swap(c.queues);
      blocks.swap(c.blocks);
      if (!queues.empty()) queues_changed_.notify_all();
      had = c.has_context;
    }
    if (!had) return;
    surface_let_go_all(c);
    for (const Queue& q : queues) {
      RgfxObjectDestroy destroy = {};
      destroy.header.type = RGFX_CMD_OBJECT_DESTROY;
      destroy.obj_id = q.create.obj_id;
      post(bytes_of(destroy));
    }
    RgfxContextClose close = {};
    close.header.type = RGFX_CMD_CONTEXT_CLOSE;
    close.context = c.context;
    std::vector<uint8_t> reply;
    post(bytes_of(close), RGFX_EVT_COMPLETE, &reply);
    const uint32_t status = status_of(reply);
    if (status != RGFX_STATUS_OK)
      say("context %u: its close was answered %u", c.context, status);
    // Before its slot is another's: the releases name the context.
    surfaces_release_unheld(c);
    // Once the device has answered, OpenContext and ResourceIds can reuse the slots
    // and chunks even while the detached blocks are still waiting to be cleared.
    {
      std::lock_guard<std::mutex> hold(lock_);
      deferred_answers_.drop(c.context);
      deferred_changed_.notify_all();
      rgfxIdChunksHand(id_owners_, RGFX_RESOURCE_ID_SMALL_CHUNKS, &c, nullptr);
      rgfxContextSlotsGive(slots_, c.first_unit, c.units);
      c.has_context = false;
    }
    if (!blocks.empty()) {
      {
        std::lock_guard<std::mutex> reclaim(blocks_lock_);
        reclaiming_ += static_cast<uint32_t>(blocks.size());
      }
      for (const auto& [offset, bytes] : blocks) {
        zero_block(offset, bytes);
        {
          std::lock_guard<std::mutex> reclaim(blocks_lock_);
          give_block(offset, bytes);
          --reclaiming_;
        }
        blocks_changed_.notify_all();
      }
    }
    VERBOSE("context %u closed (%zu queues, %zu blocks)", c.context, queues.size(), blocks.size());
  }

  // ---- blocks (blocks_lock_ held) ----------------------------------------------------------

  bool take_block(uint64_t bytes, uint64_t align, uint64_t* offset) {
    for (auto it = free_.begin(); it != free_.end(); ++it) {
      const uint64_t at = (it->first + align - 1) & ~(align - 1);
      if (at < it->first || at - it->first > it->second || it->second - (at - it->first) < bytes) continue;
      const uint64_t lo = it->first, len = it->second;
      free_.erase(it);
      if (at > lo) free_[lo] = at - lo;
      if (lo + len > at + bytes) free_[at + bytes] = lo + len - (at + bytes);
      *offset = at;
      return true;
    }
    return false;
  }

  // Reclaim detached pages before taking blocks_lock_ so madvise/memset never stalls
  // other clients' allocations or surface creation.
  void zero_block(uint64_t offset, uint64_t bytes) {
    uint8_t* at = const_cast<uint8_t*>(region_) + offset;
    if (madvise(at, bytes, MADV_REMOVE) != 0) memset(at, 0, bytes);
  }

  // Zeroes detached pages off blocks_lock_, then returns the range to free_ and wakes waiters.
  void reclaim_block(uint64_t offset, uint64_t bytes) {
    {
      std::lock_guard<std::mutex> hold(blocks_lock_);
      ++reclaiming_;
    }
    zero_block(offset, bytes);
    {
      std::lock_guard<std::mutex> hold(blocks_lock_);
      give_block(offset, bytes);
      --reclaiming_;
    }
    blocks_changed_.notify_all();
  }

  // Returns an already-zeroed block to free_ (blocks_lock_ held).
  void give_block(uint64_t offset, uint64_t bytes) {
    auto next = free_.lower_bound(offset);
    if (next != free_.end() && next->first == offset + bytes) {
      bytes += next->second;
      next = free_.erase(next);
    }
    if (next != free_.begin()) {
      auto prev = std::prev(next);
      if (prev->first + prev->second == offset) {
        prev->second += bytes;
        return;
      }
    }
    free_[offset] = bytes;
  }

 public:
  // Reclaim physical pages of all currently-free region blocks under Android memory trim
  // (e.g. 8 GB RAM hosts under TRIM_MEMORY_RUNNING_LOW) without disturbing live IOSurfaces.
  void reclaim_free_blocks() {
    if (!region_) return;
    std::lock_guard<std::mutex> reclaim(blocks_lock_);
    uint64_t reclaimed = 0;
    for (const auto& [offset, bytes] : free_) {
      if (bytes < 4096) continue;
      uint8_t* at = const_cast<uint8_t*>(region_) + offset;
      if (madvise(at, bytes, MADV_REMOVE) != 0) {
        (void)madvise(at, bytes, MADV_DONTNEED);
      }
      reclaimed += bytes;
    }
    if (reclaimed > 0) {
      say("memory-trim: reclaimed %llu MiB of idle surface region blocks",
          static_cast<unsigned long long>(reclaimed >> 20));
    }
  }

 private:
  // Whether [offset, offset + length) lies in one of the client's blocks (lock_ held).
  static bool in_blocks(const Client& c, uint64_t offset, uint64_t length) {
    auto it = c.blocks.upper_bound(offset);
    if (it == c.blocks.begin()) return false;
    --it;
    return offset - it->first <= it->second && length <= it->second - (offset - it->first);
  }

  // ---- a client's calls ----------------------------------------------------------------------

  // Stops watching the client's queue `obj_id` and posts its destroy, where it is one of its
  // queues (the kext's destroyQueueIfTracked).
  bool destroy_queue_if_tracked(Client& c, uint64_t obj_id) {
    {
      std::lock_guard<std::mutex> hold(lock_);
      auto it = std::find_if(c.queues.begin(), c.queues.end(),
                             [&](const Queue& q) { return q.create.obj_id == obj_id; });
      if (it == c.queues.end()) return false;
      c.queues.erase(it);
      queues_changed_.notify_all();
    }
    RgfxObjectDestroy destroy = {};
    destroy.header.type = RGFX_CMD_OBJECT_DESTROY;
    destroy.obj_id = obj_id;
    post(bytes_of(destroy));
    return true;
  }

  int32_t call(Client& c, int fd, const PeerWatcher::Watch* peer, const gpulink::Request& rq,
               const uint8_t* struct_in, gpulink::Reply& rp, std::vector<uint8_t>& struct_out) {
    {
      std::lock_guard<std::mutex> hold(lock_);
      if (c.closed) return kIOReturnNotOpen;
      c.calls++;
    }
    const auto began = g_verbose ? std::chrono::steady_clock::now() : std::chrono::steady_clock::time_point{};
    int32_t r = dispatch(c, fd, peer, rq, struct_in, rp, struct_out);
    const uint64_t took =
        g_verbose
            ? std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now() - began).count()
            : 0;
    std::string call_log;
    {
      std::lock_guard<std::mutex> hold(lock_);
      if (--c.calls == 0 && c.closed) c.wakes_changed.notify_all();
      if (g_verbose) call_log = note_call(c, rq.op, rq.selector, took);
    }
    if (!call_log.empty()) say("%s", call_log.c_str());
    return r;
  }

  // -v: once a second while a client calls, its calls by operation and selector: how many, and
  // how long they took here in all (lock_ held). The wait for completions is listed apart and is
  // in neither sum: it is the process's completion thread asleep until its next completion, which
  // fills every second, with the screen still or at its full rate.
  std::string note_call(Client& c, uint32_t op, uint32_t selector, uint64_t micros) {
    const auto now = std::chrono::steady_clock::now();
    if (c.calls_noted.empty()) c.calls_since = now;
    auto& one = c.calls_noted[(uint64_t{op} << 32) | selector];
    one.first++;
    one.second += micros;
    if (now - c.calls_since < std::chrono::seconds(1)) return {};
    constexpr uint64_t kAsleep = (uint64_t{gpulink::kMethod} << 32) | kRgfxAccelMethodWaitCompletions;
    std::string all, asleep;
    uint64_t count = 0, sum = 0;
    for (const auto& [key, v] : c.calls_noted) {
      char text[80];
      snprintf(text, sizeof text, " %u/%#x:%llux%.1fms", static_cast<unsigned>(key >> 32),
               static_cast<unsigned>(key & 0xffffffff), (unsigned long long)v.first, v.second / 1e3);
      if (key == kAsleep) {
        asleep = std::string(" asleep for completions:") + text;
        continue;
      }
      all += text;
      count += v.first, sum += v.second;
    }
    if (!c.submits_noted.empty()) all += "; submits by type";
    for (const auto& [type, n] : c.submits_noted) all += " " + std::to_string(type) + ":" + std::to_string(n);
    c.submits_noted.clear();
    if (c.refusal_cache_hits) {
      all += "; refusal cache hits " + std::to_string(c.refusal_cache_hits);
      c.refusal_cache_hits = 0;
    }
    if (!all.empty() && !asleep.empty()) all += ";";
    all += asleep;
    std::string line = format_log(
        "calls: %s: %llu in %.2f s, %.1f ms here;%s", c.name.c_str(), (unsigned long long)count,
        std::chrono::duration<double>(now - c.calls_since).count(), sum / 1e3, all.c_str());
    c.calls_noted.clear();
    return line;
  }

  int32_t dispatch(Client& c, int fd, const PeerWatcher::Watch* peer, const gpulink::Request& rq,
                   const uint8_t* struct_in, gpulink::Reply& rp, std::vector<uint8_t>& struct_out) {
    const uint64_t* in = rq.in;
    uint64_t* out = rp.out;
    const uint32_t n_in = rq.scalars_in, n_out = rq.scalars_out;
    // The device's feature word as the kext answers it: bits 0 to 2 as the host offers them,
    // and from bit 3 those the driver took.
    const uint64_t word = (features_ & 7) | (taken_ & ~uint64_t{7});
    auto gone = [&] {
      if (peer && !peer->fallback.load(std::memory_order_acquire))
        return peer->gone.load(std::memory_order_acquire) || c.closed.load();
      if (peer_gone(fd)) return true;
      return c.closed.load();
    };
    if (rq.op != gpulink::kMethod) return event_call(c, rq, rp, gone);
    switch (rq.selector) {
      case kRgfxAccelMethodFeatures:
        if (n_in != 0 || n_out != 3) return kIOReturnBadArgument;
        out[0] = word;
        // surface_block only accepts cached blocks. Tell the bundle to check their rows
        // against the cache's copy alignment. A linear texture's stricter alignment sends
        // Safari tiles to private copies that the compositor cannot share with WebKit.
        if (surfaces_in_place_) out[0] |= RGFX_FEATURE_SURFACE_CACHE_EVERY;
        out[1] = kRgfxKextFeatureZeroedBlocks | kRgfxKextFeatureContextSpan | batch_features_ |
                 kRgfxKextFeatureDeferredAnswers |
                 (taken_ & RGFX_FEATURE_PIPELINE_KEYS ? uint64_t{kRgfxKextFeatureSharedPipelines} : 0) |
                 (taken_ & RGFX_FEATURE_SHARED_EVENT_NAMES ? uint64_t{kRgfxKextFeatureSharedEvents} : 0);
        out[2] = kRgfxSelectorMap;
        return kIOReturnSuccess;
      case kRgfxAccelMethodDeviceInfo: {
        const uint64_t all = sizeof(RgfxDeviceInfo) + sizeof(RgfxVideoCaps);
        if (n_in != 0 || rq.struct_in_size != 0 ||
            (rq.struct_out_max != sizeof(RgfxDeviceInfo) && rq.struct_out_max != all))
          return kIOReturnBadArgument;
        const uint8_t* info = const_cast<uint8_t*>(region_) + RGFX_DEVICE_INFO_OFFSET;
        struct_out.assign(info, info + rq.struct_out_max);
        return kIOReturnSuccess;
      }
      case kRgfxAccelMethodOpenContext: {
        // Five outputs, or a sixth of the span. A bundle that asks for five picks through
        // RGFX_CONTEXT_VA_SPAN, so its context holds that span. The doorbell page is a
        // feature this kext's word lacks.
        const bool span_asked = n_out == 6;
        if (n_in != 0 || (n_out != 5 && !span_asked)) return kIOReturnBadArgument;
        std::lock_guard<std::mutex> hold(lock_);
        if (!c.has_context) {
          const uint32_t want = span_asked ? context_units_ : kRgfxContextOldSpanUnits;
          uint32_t first = 0;
          if (!rgfxContextSlotsTake(slots_, want, true, &first)) {
            say("every context slot is held (%u of %u units free, %u asked)", slots_.freeUnits,
                kRgfxContextUnits, want);
            return kIOReturnNoResources;
          }
          c.first_unit = first;
          c.units = want;
          c.context = next_context_;
          next_context_ = next_context_ + 1 < kContextNumberLimit ? next_context_ + 1 : 1;
          c.has_context = true;
          VERBOSE("client %llu: context %u at unit %u (%u units)", (unsigned long long)c.id, c.context,
                  first, want);
        }
        const uint64_t span = static_cast<uint64_t>(c.units) * RGFX_CONTEXT_VA_UNIT;
        if (!span_asked && span < RGFX_CONTEXT_VA_SPAN) return kIOReturnBadArgument;
        out[0] = c.context;
        out[1] = static_cast<uint64_t>(c.context) << RGFX_CONTEXT_OBJ_ID_SHIFT;
        out[2] = rgfxContextBase(c.first_unit);
        out[3] = 0;  // the window's base: ikernel's, in the process
        out[4] = size_;
        if (span_asked) out[5] = span;
        return kIOReturnSuccess;
      }
      case kRgfxAccelMethodResourceIds: {
        if (n_out != 1 && n_out != 2) return kIOReturnBadArgument;
        RgfxIdGrant g;
        {
          std::lock_guard<std::mutex> hold(lock_);
          if (!c.has_context) return kIOReturnBadArgument;
          g = rgfxIdChunkGrant(id_owners_, word, &c);
        }
        if (g.first < 0) {
          say("context %u: every resource-id chunk is held", c.context);
          return kIOReturnNoResources;
        }
        // The device learns of the chunk before the process does.
        RgfxResourceIdChunk grant = {};
        grant.header.type = g.type;
        grant.context = c.context;
        grant.chunk = g.chunk;
        post(bytes_of(grant));
        out[0] = g.firstId;
        if (n_out == 2) out[1] = static_cast<uint64_t>(g.units) * RGFX_RESOURCE_ID_SMALL_CHUNK;
        return kIOReturnSuccess;
      }
      case kRgfxAccelMethodAlloc: {
        if (n_in != 2 || n_out != 1) return kIOReturnBadArgument;
        const uint64_t size = in[0], align = std::max<uint64_t>(in[1], kPage);
        if (size == 0 || size > size_ || (align & (align - 1)) != 0 || align > size_)
          return kIOReturnBadArgument;
        const uint64_t bytes = (size + kPage - 1) & ~(kPage - 1);
        uint64_t offset = 0;
        {
          std::unique_lock<std::mutex> blocks(blocks_lock_);
          for (;;) {
            {
              std::lock_guard<std::mutex> hold(lock_);
              if (!c.has_context) return kIOReturnBadArgument;
              if (take_block(bytes, align, &offset)) {
                c.blocks[offset] = bytes;
                break;
              }
            }
            if (reclaiming_ == 0) {
              say("context %u: no room for a block of %llu bytes", c.context, (unsigned long long)bytes);
              return kIOReturnNoMemory;
            }
            blocks_changed_.wait_for(blocks, std::chrono::milliseconds(200));
            blocks.unlock();
            const bool is_gone = gone();
            blocks.lock();
            if (is_gone) return kIOReturnAborted;
          }
        }
        // Its grant is on the control ring before the process learns of the block.
        RgfxBlockGrant grant = {};
        grant.header.type = RGFX_CMD_BLOCK_GRANT;
        grant.context = c.context;
        grant.offset = offset;
        grant.size = bytes;
        post(bytes_of(grant));
        out[0] = offset;
        rp.map_offset = offset;
        rp.map_size = bytes;
        return kIOReturnSuccess;
      }
      case kRgfxAccelMethodFree: {
        if (n_in != 1) return kIOReturnBadArgument;
        uint64_t bytes = 0;
        {
          std::lock_guard<std::mutex> hold(lock_);
          auto it = c.blocks.find(in[0]);
          if (it == c.blocks.end()) return kIOReturnBadArgument;
          bytes = it->second;
          // No longer the client's to name. A queue whose ring lies in it is the client's to
          // destroy first; one left is no longer watched.
          c.blocks.erase(it);
          auto in_block = [&](uint64_t at) { return at >= in[0] && at - in[0] < bytes; };
          auto rm = std::remove_if(c.queues.begin(), c.queues.end(), [&](const Queue& q) {
            return in_block(q.create.submit_offset) || in_block(q.create.complete_offset);
          });
          if (rm != c.queues.end()) {
            c.queues.erase(rm, c.queues.end());
            queues_changed_.notify_all();
          }
        }
        // Given out again once the device has answered its release OK.
        RgfxBlockRelease release = {};
        release.header.type = RGFX_CMD_BLOCK_RELEASE;
        release.context = c.context;
        release.offset = in[0];
        release.size = bytes;
        std::vector<uint8_t> reply;
        // The device answers once nothing uses the block, and the display uses the block of the
        // surface it shows until it is told another: a release that waits while one is shown has
        // the display show none (the framebuffer's surfaces go as the panel is turned off).
        bool asked = false;
        post(bytes_of(release), RGFX_EVT_COMPLETE, &reply, nullptr, [&] {
          if (!asked) asked = present_none("a block's release waits", release.offset);
          return false;
        });
        if (status_of(reply) != RGFX_STATUS_OK) {
          say("context %u: the release of the block at %#llx was answered %u; it stays held",
              c.context, (unsigned long long)in[0], status_of(reply));
          return kIOReturnSuccess;
        }
        reclaim_block(in[0], bytes);
        return kIOReturnSuccess;
      }
      case kRgfxAccelMethodQueueCreate: {
        const bool flagged = n_in == 7;
        if ((n_in != 6 && !flagged) || n_out != (flagged ? 2u : 1u)) return kIOReturnBadArgument;
        if (flagged && in[6] > UINT32_MAX) return kIOReturnBadArgument;
        const uint32_t granted = flagged ? rgfxQueueFlagsGranted(static_cast<uint32_t>(in[6]), word) : 0;
        struct {
          RgfxQueueCreate create;
          RgfxQueueCreateFlags tail;
        } message = {};
        RgfxQueueCreate& open = message.create;
        open.header.type = RGFX_CMD_QUEUE_CREATE;
        open.obj_id = in[0];
        open.submit_offset = in[1];
        open.complete_offset = in[2];
        open.submit_data_size = static_cast<uint32_t>(in[3]);
        open.complete_data_size = static_cast<uint32_t>(in[4]);
        open.priority = static_cast<uint32_t>(in[5]);
        open.vector = RGFX_CONTROL_VECTOR;
        message.tail.flags = granted;
        {
          std::lock_guard<std::mutex> hold(lock_);
          // The queue's id is in the context's range, and each of its rings lies in one of
          // the client's own blocks.
          if (!c.has_context || (open.obj_id >> RGFX_CONTEXT_OBJ_ID_SHIFT) != c.context ||
              !in_blocks(c, open.submit_offset, RGFX_RING_HEADER_SIZE + uint64_t{open.submit_data_size}) ||
              !in_blocks(c, open.complete_offset, RGFX_RING_HEADER_SIZE + uint64_t{open.complete_data_size}))
            return kIOReturnBadArgument;
          // Watched before the device has it, so no completion comes before the watch.
          Queue q;
          q.create = open;
          q.last_producer = load64(region_ + open.complete_offset + kProducer);
          c.queues.push_back(q);
        }
        std::vector<uint8_t> reply;
        post(granted ? bytes_of(message) : bytes_of(open), RGFX_EVT_COMPLETE, &reply);
        const uint32_t status = status_of(reply);
        if (status != RGFX_STATUS_OK) {
          std::lock_guard<std::mutex> hold(lock_);
          auto it = std::find_if(c.queues.begin(), c.queues.end(),
                                 [&](const Queue& q) { return q.create.obj_id == open.obj_id; });
          if (it != c.queues.end()) {
            c.queues.erase(it);
            queues_changed_.notify_all();
          }
        } else {
          perf_.apply_placement();
        }
        out[0] = status;
        if (flagged) out[1] = granted;
        return kIOReturnSuccess;
      }
      case kRgfxAccelMethodQueueDestroy:
        if (n_in != 1) return kIOReturnBadArgument;
        destroy_queue_if_tracked(c, in[0]);
        return kIOReturnSuccess;
      case kRgfxAccelMethodSubmit: {
        const uint64_t flags = n_in >= 1 ? in[0] : 0;
        const bool shared_asked = (flags & kRgfxSubmitShared) != 0;
        const bool defer_asked = (flags & kRgfxSubmitDeferred) != 0;
        const bool shaped = shared_asked
            ? (n_in == 1 + kRgfxSubmitKeyWords && n_out == 2 && !defer_asked)
            : (n_in <= 1 && n_out == 1);
        if (!shaped || (flags & ~uint64_t{kRgfxSubmitDeferred | kRgfxSubmitShared}) != 0)
          return kIOReturnBadArgument;
        const uint64_t size = rq.struct_in_size;
        if (size < sizeof(RgfxMsgHeader) + sizeof(uint64_t) || size % 8 || size > kLifecycleMessageMax)
          return kIOReturnBadArgument;
        uint32_t type = 0;
        uint64_t obj_id = 0;
        memcpy(&type, struct_in, sizeof type);
        memcpy(&obj_id, struct_in + sizeof(RgfxMsgHeader), sizeof obj_id);
        const bool pipeline = rgfxSubmitIsPipelineCreate(type);
        // Creates and destroys of the client's own objects only.
        if (!c.has_context || !rgfxSubmitAdmitted(type) || (obj_id >> RGFX_CONTEXT_OBJ_ID_SHIFT) != c.context ||
            ((defer_asked || shared_asked) && !pipeline))
          return kIOReturnBadArgument;
        // A destroy of one of the client's queues goes the way QueueDestroy does.
        if (rgfxSubmitRoutesQueueDestroy(type) && destroy_queue_if_tracked(c, obj_id)) {
          out[0] = 0;
          return kIOReturnSuccess;
        }
        // The region the message names lies in the client's own blocks.
        RgfxRegionSpan spans[kRgfxMaxRegionSpans];
        const int span_count = rgfxRegionSpans(type, struct_in, size, spans);
        if (span_count < 0) return kIOReturnBadArgument;
        {
          std::lock_guard<std::mutex> hold(lock_);
          for (int i = 0; i < span_count; i++)
            if (!in_blocks(c, spans[i].offset, spans[i].length)) return kIOReturnBadArgument;
        }
        if (type == RGFX_CMD_HEAP_TEXTURE_SIZE_AND_ALIGN && size == sizeof(RgfxHeapTextureSizeAndAlign)) {
          const SizeDescKey key = make_size_key(struct_in + offsetof(RgfxHeapTextureSizeAndAlign, desc));
          RgfxSizeAndAlign ans = {};
          bool answered = lookup_size_cache(key, &ans);
          if (!answered &&
              rvg_graphics_device_heap_texture_size(device_, struct_in, size,
                                                    reinterpret_cast<uint8_t*>(&ans), sizeof(ans)) == RVG_OK &&
              ans.header.type == RGFX_EVT_SIZE_AND_ALIGN) {
            ans.header.seqno = 0;
            if (ans.status == RGFX_STATUS_OK) store_size_cache(key, ans);
            answered = true;
          }
          if (answered) {
            ans.header.seqno = 0;
            const auto* raw = reinterpret_cast<const uint8_t*>(&ans);
            const size_t n = std::min<size_t>({sizeof(ans), rq.struct_out_max, kLifecycleReplyMax});
            out[0] = 0;
            struct_out.assign(raw, raw + n);
            return kIOReturnSuccess;
          }
        }
        // A pipeline create the device has recently refused: answer from the cache with a
        // fresh seqno and the current pipeline's obj_id, without posting it for translation
        // again. Entries expire after kRefusalCacheTtl so a transient refusal (e.g. sampler
        // index exhaustion) can recover once capacity returns.
        uint64_t refusal_key = 0;
        if (!defer_asked && pipeline &&
            pipeline_refusal_key(type, struct_in, size, &refusal_key)) {
          std::vector<uint8_t> cached;
          {
            std::lock_guard<std::mutex> hold(lock_);
            auto it = refused_pipelines_.find(refusal_key);
            if (it != refused_pipelines_.end()) {
              if (std::chrono::steady_clock::now() - it->second.at < kRefusalCacheTtl) {
                cached = it->second.reply;
                if (g_verbose) c.refusal_cache_hits++;
              } else {
                refused_pipelines_.erase(it);
              }
            }
          }
          if (cached.size() >= sizeof(RgfxPipelineReflection)) {
            uint64_t seqno;
            {
              std::lock_guard<std::mutex> posting(post_lock_);
              seqno = ++seqno_;
            }
            RgfxPipelineReflection refl;
            memcpy(&refl, cached.data(), sizeof refl);
            refl.header.seqno = seqno;
            refl.obj_id = obj_id;
            memcpy(cached.data(), &refl, sizeof refl);
            out[0] = seqno;
            if (shared_asked) out[1] = 0;
            const size_t n = std::min<size_t>({cached.size(), rq.struct_out_max, kLifecycleReplyMax});
            struct_out.assign(cached.begin(), cached.begin() + static_cast<ptrdiff_t>(n));
            return kIOReturnSuccess;
          }
        }
        // The answers the client waits for (the kext's submitMethod).
        uint32_t reply_type = 0;
        if (rgfxSubmitIsPipelineCreate(type))
          reply_type = RGFX_EVT_PIPELINE_REFLECTION;
        else if (type == RGFX_CMD_HEAP_TEXTURE_SIZE_AND_ALIGN)
          reply_type = RGFX_EVT_SIZE_AND_ALIGN;
        else if (type == RGFX_CMD_SAMPLER_CREATE)
          reply_type = RGFX_EVT_SAMPLER_STATE;
        else if (type == RGFX_CMD_ICB_CREATE)
          reply_type = RGFX_EVT_ICB_STATE;
        else if (type == RGFX_CMD_RATE_MAP_CREATE || type == RGFX_CMD_RATE_MAP_RESET)
          reply_type = RGFX_EVT_RATE_MAP_STATE;
        else if (type == RGFX_CMD_RATE_MAP_QUERY)
          reply_type = RGFX_EVT_RATE_MAP_ANSWER;
        else if (type == RGFX_CMD_FUNCTION_HANDLE_CREATE || type == RGFX_CMD_FUNCTION_TABLE_CREATE)
          reply_type = RGFX_EVT_FUNCTION_POINTER_STATE;
        else if (type == RGFX_CMD_LIBRARY_CREATE || type == RGFX_CMD_LIBRARY_LOOKUP ||
                 type == RGFX_CMD_ARGUMENT_LAYOUT || type == RGFX_CMD_DYNAMIC_LIBRARY_CREATE ||
                 type == RGFX_CMD_PAGES_BUFFER_ADDRESS ||
                 (type == RGFX_CMD_LIBRARY_FROM_REGION && last_library_chunk(struct_in, size)))
          reply_type = RGFX_EVT_COMPLETE;
        if (g_trace) note_texture(struct_in, size);
        if (g_verbose) {
          // For the client's `calls:` line: which messages still come one a call.
          std::lock_guard<std::mutex> hold(lock_);
          c.submits_noted[type]++;
        }
        std::vector<uint8_t> reply;
        uint64_t seqno = 0;
        if (type == RGFX_CMD_TEXTURE_FROM_IOSURFACE && size >= sizeof(RgfxTextureFromIOSurface)) {
          RgfxTextureFromIOSurface texture;
          memcpy(&texture, struct_in, sizeof texture);
          constexpr uint32_t kShaderRead = 1;
          if (texture.desc.usage == kShaderRead)
            wait_for_surface_writers(c.context, texture.iosurface_id);
        }
        bool deferred = false, shared_hit = false;
        RgfxPipelineReflection kept = {};
        uint8_t shared_key[kRgfxSubmitKeyWords * sizeof(uint64_t)] = {};
        if (shared_asked) memcpy(shared_key, &in[1], sizeof shared_key);
        bool found_shared = false;
        if (shared_asked && shared_pipelines_) {
          std::lock_guard<std::mutex> hold(lock_);
          found_shared = shared_pipelines_->find(shared_key, 0, obj_id, &kept);
        }
        int32_t r = kIOReturnSuccess;
        if (defer_asked || found_shared) {
          r = post_deferred(c.context, {struct_in, size}, &seqno, shared_asked ? shared_key : nullptr);
          deferred = (r == kIOReturnSuccess);
          if (r == kIOReturnNoResources) r = kIOReturnSuccess;
          if (deferred && shared_asked) {
            shared_hit = true;
            kept.header.seqno = seqno;
            const auto bytes = bytes_of(kept);
            reply.assign(bytes.data, bytes.data + bytes.size);
          }
        }
        if (!deferred && r == kIOReturnSuccess) {
          r = post({struct_in, size}, reply_type, &reply, &seqno, gone);
          if (r == kIOReturnSuccess && pipeline && shared_pipelines_) {
            std::lock_guard<std::mutex> hold(lock_);
            shared_pipelines_->learn(reply.data(), static_cast<uint32_t>(reply.size()));
          }
        }
        bool closed_since;
        {
          std::lock_guard<std::mutex> hold(lock_);
          closed_since = c.closed;
        }
        const bool posted = (r == kIOReturnSuccess || r == kIOReturnAborted);
        if (rgfxSubmitDestroysBehind(type, posted, r == kIOReturnAborted, closed_since)) {
          // Not answered for an asker that has gone, or made for a context that is closing:
          // destroyed, so the device keeps nothing of it.
          RgfxObjectDestroy destroy = {};
          destroy.header.type = RGFX_CMD_OBJECT_DESTROY;
          destroy.obj_id = obj_id;
          post(bytes_of(destroy));
        }
        if (deferred && closed_since) {
          std::lock_guard<std::mutex> hold(lock_);
          deferred_answers_.forget(seqno);
        }
        // Only the device's own refusal: the reflection's status, not a transport error or an
        // asker that went away.
        if (!deferred && reply_type == RGFX_EVT_PIPELINE_REFLECTION && r == kIOReturnSuccess) {
          RgfxPipelineReflection reflection = {};
          if (reply.size() >= sizeof reflection) {
            memcpy(&reflection, reply.data(), sizeof reflection);
            if (reflection.status != RGFX_PIPELINE_OK) {
              pipeline_refused(c.name, type, struct_in, size, reflection.status);
              if (refusal_key) {
                std::lock_guard<std::mutex> hold(lock_);
                const auto now = std::chrono::steady_clock::now();
                if (refused_pipelines_.size() >= 512) {
                  for (auto it = refused_pipelines_.begin(); it != refused_pipelines_.end();)
                    it = (now - it->second.at >= kRefusalCacheTtl) ? refused_pipelines_.erase(it) : ++it;
                  if (refused_pipelines_.size() >= 512) refused_pipelines_.clear();
                }
                refused_pipelines_[refusal_key] = {reply, now};
              }
            }
          }
        }
        if (r != kIOReturnSuccess) return r;
        if (type == RGFX_CMD_HEAP_TEXTURE_SIZE_AND_ALIGN && size == sizeof(RgfxHeapTextureSizeAndAlign) &&
            reply.size() >= sizeof(RgfxSizeAndAlign)) {
          RgfxSizeAndAlign ans = {};
          memcpy(&ans, reply.data(), sizeof(ans));
          if (ans.header.type == RGFX_EVT_SIZE_AND_ALIGN && ans.status == RGFX_STATUS_OK) {
            ans.header.seqno = 0;
            store_size_cache(make_size_key(struct_in + offsetof(RgfxHeapTextureSizeAndAlign, desc)), ans);
          }
        }
        out[0] = seqno;
        if (shared_asked) out[1] = shared_hit ? 1 : 0;
        const size_t n = std::min<size_t>({reply.size(), rq.struct_out_max, kLifecycleReplyMax});
        struct_out.assign(reply.begin(), reply.begin() + static_cast<ptrdiff_t>(n));
        return kIOReturnSuccess;
      }
      case kRgfxAccelMethodTakeAnswers: {
        if (!c.has_context || n_in != 1 || n_out != 1 || rq.struct_out_max == 0)
          return kIOReturnBadArgument;
        const uint64_t wait_for = in[0];
        const uint32_t cap = static_cast<uint32_t>(std::min<uint64_t>(rq.struct_out_max, gpulink::kStructMax));
        std::unique_lock<std::mutex> hold(lock_);
        constexpr auto kPeerCheck = std::chrono::milliseconds(200);
        auto next_check = std::chrono::steady_clock::now() + kPeerCheck;
        while (wait_for != 0 && !c.closed &&
               deferred_answers_.state(c.context, wait_for) == DeferredAnswers::kWaiting) {
          if (peer && !peer->fallback.load(std::memory_order_acquire)) {
            if (peer->gone.load(std::memory_order_acquire)) break;
            deferred_changed_.wait(hold);
            continue;
          }
          deferred_changed_.wait_until(hold, next_check);
          if (c.closed || deferred_answers_.state(c.context, wait_for) != DeferredAnswers::kWaiting)
            break;
          if (std::chrono::steady_clock::now() >= next_check) {
            hold.unlock();
            const bool is_gone = peer_gone(fd);
            hold.lock();
            next_check = std::chrono::steady_clock::now() + kPeerCheck;
            if (is_gone) break;
          }
        }
        struct_out.resize(cap);
        uint32_t count = 0;
        const uint32_t used = deferred_answers_.take(c.context, struct_out.data(), cap, &count);
        struct_out.resize(used);
        out[0] = count;
        return kIOReturnSuccess;
      }
      case kRgfxAccelMethodSubmitBatch: {
        // The client's messages no one waits for, in one call (the kext's submitBatchMethod):
        // each checked as Submit checks one, all before any is posted.
        const bool publishes = n_in == 3;
        const uint64_t size = rq.struct_in_size;
        if (!c.has_context || (n_in != 0 && !publishes) || n_out != (publishes ? 2u : 1u) || size == 0 ||
            size > kRgfxSubmitBatchBytes || (publishes && (in[2] & ~uint64_t{kRgfxPublishFlags}) != 0))
          return kIOReturnBadArgument;
        auto header_at = [&](uint64_t at) {
          RgfxMsgHeader h;
          memcpy(&h, struct_in + at, sizeof h);
          return h;
        };
        auto obj_at = [&](uint64_t at) {
          uint64_t obj_id = 0;
          memcpy(&obj_id, struct_in + at + sizeof(RgfxMsgHeader), sizeof obj_id);
          return obj_id;
        };
        uint32_t count = 0;
        for (uint64_t at = 0; at < size; count++) {
          if (size - at < sizeof(RgfxMsgHeader) + sizeof(uint64_t)) return kIOReturnBadArgument;
          const RgfxMsgHeader h = header_at(at);
          if (h.size == 0 || h.size != rgfxSubmitBatchSize(h.type) || h.size > size - at)
            return kIOReturnBadArgument;
          if ((obj_at(at) >> RGFX_CONTEXT_OBJ_ID_SHIFT) != c.context) return kIOReturnBadArgument;
          at += h.size;
        }
        if (g_trace)
          for (uint64_t at = 0; at < size; at += header_at(at).size) note_texture(struct_in + at, header_at(at).size);
        auto queue_listed = [&](uint64_t obj_id) {
          std::lock_guard<std::mutex> hold(lock_);
          return std::any_of(c.queues.begin(), c.queues.end(),
                             [&](const Queue& q) { return q.create.obj_id == obj_id; });
        };
        // In their order: the runs between the client's queues' destroys under one hold of the
        // ring each, and each queue's destroy routed as Submit routes it.
        uint64_t from_at = 0, at = 0;
        for (uint32_t i = 0, from = 0; i <= count; i++) {
          if (i < count && !(rgfxSubmitRoutesQueueDestroy(header_at(at).type) && queue_listed(obj_at(at)))) {
            at += header_at(at).size;
            continue;
          }
          if (i > from) post_run(struct_in + from_at, i - from);
          if (i < count) {
            if (!destroy_queue_if_tracked(c, obj_at(at))) post_run(struct_in + at, 1);
            at += header_at(at).size;
          }
          from = i + 1;
          from_at = at;
        }
        // The creates posted for a context that closed since: destroyed behind them.
        if (c.closed.load()) {
          at = 0;
          for (uint32_t i = 0; i < count; i++) {
            if (rgfxSubmitDestroysBehind(header_at(at).type, true, false, true)) {
              RgfxObjectDestroy destroy = {};
              destroy.header.type = RGFX_CMD_OBJECT_DESTROY;
              destroy.obj_id = obj_at(at);
              post(bytes_of(destroy));
            }
            at += header_at(at).size;
          }
        }
        // The queue's command buffer after every message, as the bundle would publish it once
        // the call returned (RgfxQueuePublish.hpp).
        if (publishes) {
          struct Ring {
            volatile uint8_t* header;
            void storeProducer(uint64_t producer) { store64(header + kProducer, producer); }
            void fullFence() { __atomic_thread_fence(__ATOMIC_SEQ_CST); }
            uint32_t consumerIdle() { return load32(header + kConsumerIdle); }
          };
          bool kept = false, rings = false;
          uint32_t word = 0;
          {
            std::lock_guard<std::mutex> hold(lock_);
            auto it = std::find_if(c.queues.begin(), c.queues.end(),
                                   [&](const Queue& q) { return q.create.obj_id == in[0]; });
            if (it != c.queues.end() && it->create.submit_offset <= UINT32_MAX) {
              Ring ring = {region_ + it->create.submit_offset};
              kept = true;
              rings = rgfxQueuePublish(ring, static_cast<uint32_t>(it->create.submit_offset), in[1], in[2], &word);
            }
          }
          const double before = g_trace ? trace_now_ms() : 0;
          if (rings) {
            c.last_submit_ns.store(record_now_ns(), std::memory_order_release);
            write_reg(RGFX_REG_DOORBELL, word);
          }
          if (g_trace)
            say("pub %s: producer %llu flags %llu rung %d at %.2f, write took %.2f", c.name.c_str(),
                (unsigned long long)in[1], (unsigned long long)in[2], rings, before, trace_now_ms() - before);
          if (kept) b1p::gpu_queue_published();
          out[1] = kept ? 1 : 0;
        }
        out[0] = count;
        return kIOReturnSuccess;
      }
      case kRgfxAccelMethodDoorbell: {
        if (n_in != 1 || in[0] > UINT32_MAX) return kIOReturnBadArgument;
        // A queue's ring, never the control ring, which is this process's alone.
        if (in[0] == RGFX_CONTROL_RING_ID) return kIOReturnBadArgument;
        if (g_trace) say("bell %s: %llu at %.2f", c.name.c_str(), (unsigned long long)in[0], trace_now_ms());
        c.last_submit_ns.store(record_now_ns(), std::memory_order_release);
        write_reg(RGFX_REG_DOORBELL, static_cast<uint32_t>(in[0]));
        return kIOReturnSuccess;
      }
      case kRgfxAccelMethodWaitCompletions: {
        if ((n_in != 1 && n_in != 2) || n_out != 1) return kIOReturnBadArgument;
        // Lock-free fast path: acquire-load pairs with release-store in service_loop().
        uint64_t cur = c.wakes_atomic.load(std::memory_order_acquire);
        if (cur == in[0] && !c.closed.load(std::memory_order_acquire) && g_wait_spin_us > 0) {
          const uint64_t spin_deadline = record_now_ns() + static_cast<uint64_t>(g_wait_spin_us) * 1000ull;
          while (record_now_ns() < spin_deadline) {
            cur = c.wakes_atomic.load(std::memory_order_acquire);
            if (cur != in[0] || c.closed.load(std::memory_order_acquire)) break;
#if defined(__aarch64__)
            for (int pause = 0; pause < 16; ++pause) asm volatile("yield" ::: "memory");
#elif defined(__x86_64__)
            for (int pause = 0; pause < 16; ++pause) __builtin_ia32_pause();
#else
            sched_yield();
#endif
          }
        }
        if (cur == in[0] && !c.closed.load(std::memory_order_acquire)) {
          std::unique_lock<std::mutex> hold(c.wake_lock);
          constexpr auto kPeerCheck = std::chrono::milliseconds(200);
          auto next_check = std::chrono::steady_clock::now() + kPeerCheck;
          for (;;) {
            cur = c.wakes_atomic.load(std::memory_order_acquire);
            if (cur != in[0] || c.closed.load(std::memory_order_acquire)) break;
            // Upstream peer watcher: a gone peer ends the wait without the 200 ms poll.
            if (peer && !peer->fallback.load(std::memory_order_acquire) &&
                peer->gone.load(std::memory_order_acquire)) break;
            c.wake_cv.wait_until(hold, next_check);
            cur = c.wakes_atomic.load(std::memory_order_acquire);
            if (cur != in[0] || c.closed.load(std::memory_order_acquire)) break;
            if (std::chrono::steady_clock::now() >= next_check) {
              hold.unlock();
              const bool is_gone = peer_gone(fd);
              hold.lock();
              next_check = std::chrono::steady_clock::now() + kPeerCheck;
              if (is_gone) break;
            }
          }
        }
        out[0] = cur;
        if (c.closed.load(std::memory_order_acquire)) return kIOReturnNotOpen;
        if (cur != in[0]) note_wake_telemetry(c, record_now_ns());
        return cur == in[0] ? kIOReturnAborted : kIOReturnSuccess;
      }
      case kRgfxAccelMethodSurfaceBlock:
        // In place alone, as ikernel names the surface's pages in the surface RAM (two inputs
        // more than the bundle's six); a copy is the process's own to keep.
        if (n_in != 8 || n_out != 5) return kIOReturnUnsupported;
        return surface_block(c, in, struct_in, rq.struct_in_size, rp, gone);
      case kRgfxAccelMethodSurfaceBlockRelease:
        if (n_in != 1) return kIOReturnBadArgument;
        return surface_let_go(c, in[0]);
      case kRgfxAccelMethodSurfaceWrites: {
        // queue, seqno, count, then (block, IOSurfaceID) each: a command buffer's writes of
        // surfaces, which a CPU lock of one waits for.
        uint64_t words[3] = {};
        if (rq.struct_in_size < sizeof words || rq.struct_in_size % 8) return kIOReturnBadArgument;
        memcpy(words, struct_in, sizeof words);
        if (words[2] > (rq.struct_in_size - sizeof words) / 16) return kIOReturnBadArgument;
        std::lock_guard<std::mutex> hold(surface_lock_);
        for (uint64_t i = 0; i < words[2]; ++i) {
          uint64_t pair[2];
          memcpy(pair, struct_in + sizeof words + i * 16, sizeof pair);
          auto it = surfaces_.find(static_cast<uint32_t>(pair[1]));
          if (it == surfaces_.end() || it->second.offset != pair[0]) continue;
          it->second.written = true;
          it->second.writes.emplace_back(words[0], words[1]);
          surfaces_with_writes_.insert(it->first);
        }
        return kIOReturnSuccess;
      }
      case kRgfxAccelMethodSurfaceRetire: {
        if (n_in != 2) return kIOReturnBadArgument;
        bool retired_any = false;
        std::lock_guard<std::mutex> hold(surface_lock_);
        for (auto wit = surfaces_with_writes_.begin(); wit != surfaces_with_writes_.end();) {
          auto it = surfaces_.find(*wit);
          if (it == surfaces_.end()) {
            wit = surfaces_with_writes_.erase(wit);
            continue;
          }
          auto& writes = it->second.writes;
          const size_t before = writes.size();
          writes.erase(std::remove_if(writes.begin(), writes.end(),
                                      [&](const auto& w) { return w.first == in[0] && w.second <= in[1]; }),
                       writes.end());
          if (writes.size() != before) retired_any = true;
          if (writes.empty()) {
            wit = surfaces_with_writes_.erase(wit);
          } else {
            ++wit;
          }
        }
        if (retired_any || surface_retire_waiters_) surface_changed_.notify_all();
        return kIOReturnSuccess;
      }
      default:
        return kIOReturnUnsupported;
    }
  }

  // ---- shared events' ports -------------------------------------------------------------------

  // A port's Export or Import by the client (the kext's RgfxSharedEventUserClient), posted as
  // the client's own asks are.
  template <typename Gone>
  int32_t event_call(Client& c, const gpulink::Request& rq, gpulink::Reply& rp, Gone gone) {
    const bool exporting = rq.op == gpulink::kEventExport;
    if (rq.scalars_in != 4 || rq.scalars_out != (exporting ? 1u : 2u)) return kIOReturnBadArgument;
    const uint64_t name = rq.in[0], ctx = rq.in[1], event = rq.in[2], listen = rq.in[3];
    if (!rgfxPortIdsInContext(ctx, event, listen)) return kIOReturnBadArgument;
    {
      std::lock_guard<std::mutex> hold(lock_);
      if (!c.has_context || c.context != ctx ||
          std::none_of(c.queues.begin(), c.queues.end(),
                       [&](const Queue& q) { return q.create.obj_id == listen; }))
        return kIOReturnBadArgument;
      auto it = events_.find(name);
      if (it == events_.end()) return kIOReturnBadArgument;
      if (exporting) {
        if (it->second.exported || it->second.exporting) return kIOReturnExclusiveAccess;
        it->second.exporting = true;
      } else if (!it->second.exported) {
        return kIOReturnNotReady;
      }
    }
    std::vector<uint8_t> reply;
    if (exporting) {
      const int32_t r = post(bytes_of(rgfxSharedEventNameMessage(event, name, listen)),
                             RGFX_EVT_COMPLETE, &reply, nullptr, gone);
      const uint32_t status = r == kIOReturnSuccess ? status_of(reply) : uint32_t{RGFX_STATUS_REFUSED};
      const bool named = r == kIOReturnSuccess && status == RGFX_STATUS_OK;
      {
        std::lock_guard<std::mutex> hold(lock_);
        auto it = events_.find(name);
        if (it != events_.end()) {
          it->second.exporting = false;
          it->second.exported = named;
        }
      }
      // A name posted and refused, or not answered, may still be taken: let go of behind it.
      if (!named) post(bytes_of(rgfxSharedEventUnnameMessage(name)));
      VERBOSE("context %u: event %#llx is port %llu's (status %u)", c.context,
              (unsigned long long)event, (unsigned long long)name, status);
      rp.out[0] = status;
      return r;
    }
    const int32_t r = post(bytes_of(rgfxSharedEventImportMessage(event, name, listen)),
                           RGFX_EVT_SHARED_EVENT_VALUE, &reply, nullptr, gone);
    if (r == kIOReturnAborted) {
      RgfxObjectDestroy destroy = {};
      destroy.header.type = RGFX_CMD_OBJECT_DESTROY;
      destroy.obj_id = event;
      post(bytes_of(destroy));
    }
    if (r != kIOReturnSuccess) return r;
    RgfxSharedEventValue answer = {};
    if (reply.size() < sizeof answer) return kIOReturnInternalError;
    memcpy(&answer, reply.data(), sizeof answer);
    rp.out[0] = answer.status;
    rp.out[1] = answer.value;
    return kIOReturnSuccess;
  }

  // No process holds the port: its name goes, and the display's event of it.
  void event_unname(uint64_t name) {
    std::lock_guard<std::mutex> display(display_lock_);
    EventPort e;
    {
      std::lock_guard<std::mutex> hold(lock_);
      auto it = events_.find(name);
      if (it == events_.end()) return;
      e = it->second;
      events_.erase(it);
      events_changed_.notify_all();
    }
    if (e.display_obj) {
      RgfxObjectDestroy destroy = {};
      destroy.header.type = RGFX_CMD_OBJECT_DESTROY;
      destroy.obj_id = e.display_obj;
      post(bytes_of(destroy));
    }
    if (e.exported || e.exporting) post(bytes_of(rgfxSharedEventUnnameMessage(name)));
  }

  // ---- surfaces in place --------------------------------------------------------------------

  // The command buffers a queue's completion ring says are complete, from its last look to
  // `producer` (lock_ held, the service thread): true where its count moved.
  static double trace_now_ms() {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now().time_since_epoch()).count();
  }

  // --trace: the size of each texture a client's message makes, by its object.
  void note_texture(const uint8_t* message, uint64_t size) {
    RgfxMsgHeader h;
    memcpy(&h, message, sizeof h);
    uint64_t obj_id = 0;
    memcpy(&obj_id, message + sizeof h, sizeof obj_id);
    std::pair<uint32_t, uint32_t> wh = {0, 0};
    uint32_t format = 0;
    // Where a buffer's bytes are in the region, for a kernel's uniforms.
    auto place = [&](uint64_t id, uint64_t at) {
      std::lock_guard<std::mutex> hold(trace_lock_);
      if (where_.size() > 200000) where_.clear();
      where_[id] = at;
    };
    auto placed = [&](uint64_t id, uint64_t* at) {
      std::lock_guard<std::mutex> hold(trace_lock_);
      auto it = where_.find(id);
      if (it != where_.end()) *at = it->second;
      return it != where_.end();
    };
    if (h.type == RGFX_CMD_HEAP_OVER_HOST_MEMORY && size >= sizeof(RgfxHeapOverHostMemory)) {
      RgfxHeapOverHostMemory m;
      memcpy(&m, message, sizeof m);
      return place(obj_id, m.region_offset);
    } else if (h.type == RGFX_CMD_HEAP_OVER_PAGES && size >= sizeof(RgfxHeapOverPages)) {
      RgfxHeapOverPages m;
      memcpy(&m, message, sizeof m);
      return place(obj_id, m.block_offset);
    } else if (h.type == RGFX_CMD_BUFFER_OVER_HOST_MEMORY && size >= sizeof(RgfxBufferOverHostMemory)) {
      RgfxBufferOverHostMemory m;
      memcpy(&m, message, sizeof m);
      return place(obj_id, m.region_offset);
    } else if (h.type == RGFX_CMD_BUFFER_OVER_PAGES && size >= sizeof(RgfxBufferOverPages)) {
      RgfxBufferOverPages m;
      memcpy(&m, message, sizeof m);
      return place(obj_id, m.block_offset + m.offset);
    } else if (h.type == RGFX_CMD_BUFFER_AT_OFFSET && size >= sizeof(RgfxBufferAtOffset)) {
      RgfxBufferAtOffset m;
      memcpy(&m, message, sizeof m);
      uint64_t heap = 0;
      if (placed(m.heap_obj_id, &heap)) place(obj_id, heap + m.offset);
      return;
    } else if (h.type == RGFX_CMD_BUFFER_MANAGED_AT_OFFSET && size >= sizeof(RgfxBufferManagedAtOffset)) {
      RgfxBufferManagedAtOffset m;
      memcpy(&m, message, sizeof m);
      uint64_t heap = 0;
      if (placed(m.heap_obj_id, &heap)) place(obj_id, heap + m.offset);
      return;
    }
    // How the texture was made, for --trace-draws: h in a heap, p on its own, b over a buffer,
    // l linear over a buffer, i an IOSurface's, m managed, s shared, x a shared one opened,
    // v a view.
    char kind = 0;
    bool memoryless = false;  // (MTLStorageModeMemoryless: the letter in upper case)
    if (h.type == RGFX_CMD_TEXTURE_CREATE && size >= sizeof(RgfxTextureCreate)) {
      RgfxTextureCreate m;
      memcpy(&m, message, sizeof m);
      wh = {m.desc.width, m.desc.height};
      format = m.desc.pixel_format;
      kind = m.heap_obj_id ? 'h' : 'p';
      memoryless = ((m.desc.options >> 4) & 0xf) == 3;
    } else if (h.type == RGFX_CMD_TEXTURE_FROM_IOSURFACE && size >= sizeof(RgfxTextureFromIOSurface)) {
      RgfxTextureFromIOSurface m;
      memcpy(&m, message, sizeof m);
      wh = {m.desc.width, m.desc.height};
      format = m.desc.pixel_format;
      kind = 'i';
    } else if (h.type == RGFX_CMD_MANAGED_TEXTURE_CREATE && size >= sizeof(RgfxManagedTextureCreate)) {
      RgfxManagedTextureCreate m;
      memcpy(&m, message, sizeof m);
      wh = {m.desc.width, m.desc.height};
      format = m.desc.pixel_format;
      kind = 'm';
    } else if (h.type == RGFX_CMD_TEXTURE_FROM_BUFFER && size >= sizeof(RgfxTextureFromBuffer)) {
      RgfxTextureFromBuffer m;
      memcpy(&m, message, sizeof m);
      wh = {m.desc.width, m.desc.height};
      format = m.desc.pixel_format;
      kind = 'b';
    } else if (h.type == RGFX_CMD_LINEAR_TEXTURE_FROM_BUFFER && size >= sizeof(RgfxLinearTextureFromBuffer)) {
      RgfxLinearTextureFromBuffer m;
      memcpy(&m, message, sizeof m);
      wh = {m.desc.width, m.desc.height};
      format = m.desc.pixel_format;
      kind = 'l';
    } else if (h.type == RGFX_CMD_SHARED_TEXTURE_CREATE && size >= sizeof(RgfxSharedTextureCreate)) {
      RgfxSharedTextureCreate m;
      memcpy(&m, message, sizeof m);
      wh = {m.desc.width, m.desc.height};
      format = m.desc.pixel_format;
      kind = 's';
    } else if (h.type == RGFX_CMD_SHARED_TEXTURE_IMPORT && size >= sizeof(RgfxSharedTextureImport)) {
      kind = 'x';
    } else if (h.type == RGFX_CMD_COMPUTE_PIPELINE_CREATE && size >= sizeof(RgfxComputePipelineCreate)) {
      RgfxComputePipelineCreate m;
      memcpy(&m, message, sizeof m);
      if (m.name_offset > size || m.name_len > size - m.name_offset) return;
      std::lock_guard<std::mutex> hold(trace_lock_);
      if (names_.size() > 20000) names_.clear();
      names_[obj_id] = std::string(reinterpret_cast<const char*>(message) + m.name_offset, m.name_len);
      return;
    } else if (h.type == RGFX_CMD_RENDER_PIPELINE_CREATE && size >= sizeof(RgfxRenderPipelineCreate)) {
      // A render pipeline's fragment function, for --trace-draws.
      RgfxRenderPipelineCreate m;
      memcpy(&m, message, sizeof m);
      if (m.fragment_name_offset > size || m.fragment_name_len > size - m.fragment_name_offset) return;
      std::lock_guard<std::mutex> hold(trace_lock_);
      if (names_.size() > 20000) names_.clear();
      names_[obj_id] = std::string(reinterpret_cast<const char*>(message) + m.fragment_name_offset, m.fragment_name_len);
      return;
    } else if (h.type == RGFX_CMD_TEXTURE_VIEW && size >= sizeof(RgfxTextureView)) {
      RgfxTextureView m;
      memcpy(&m, message, sizeof m);
      std::lock_guard<std::mutex> hold(trace_lock_);
      auto it = sizes_.find(m.parent_obj_id);
      if (it != sizes_.end()) sizes_[obj_id] = it->second;
      formats_[obj_id] = m.pixel_format;
      kinds_[obj_id] = 'v';
      return;
    } else {
      return;
    }
    std::lock_guard<std::mutex> hold(trace_lock_);
    if (sizes_.size() > 200000) sizes_.clear(), formats_.clear(), kinds_.clear();
    sizes_[obj_id] = wh;
    formats_[obj_id] = format;
    kinds_[obj_id] = memoryless ? static_cast<char>(toupper(kind)) : kind;
  }

  bool note_completed(Client& c, Queue& q, volatile uint8_t* complete, uint64_t producer,
                      std::vector<std::string>* deferred_logs) {
    const uint64_t data = q.create.complete_data_size;
    if (!data || producer - q.last_producer > data) {
      b1p::gpu_completion_gap();
      return false;
    }
    bool moved = false;
    for (uint64_t at = q.last_producer; at + 8 <= producer;) {
      uint32_t words[2];
      memcpy(words, const_cast<uint8_t*>(complete + RGFX_RING_HEADER_SIZE + at % data), sizeof words);
      if (words[1] < 8 || words[1] % 8 || words[1] > data - at % data) {
        b1p::gpu_completion_gap();
        break;
      }
      if (g_trace && words[1] >= sizeof(RgfxMsgHeader)) {
        RgfxMsgHeader h;
        memcpy(&h, const_cast<uint8_t*>(complete + RGFX_RING_HEADER_SIZE + at % data), sizeof h);
        deferred_logs->push_back(format_log(
            "rec %s: seq %llu %s at %.2f", c.name.c_str(), (unsigned long long)h.seqno,
            words[0] == RGFX_EVT_CB_COMPLETE ? "complete" : words[0] == RGFX_EVT_CB_SUBMITTED ? "submitted" :
            words[0] == RGFX_EVT_CB_SCHEDULED ? "scheduled" : "other", trace_now_ms()));
      }
      if (words[0] == RGFX_EVT_CB_COMPLETE && words[1] >= sizeof(RgfxMsgHeader)) {
        RgfxMsgHeader h;
        memcpy(&h, const_cast<uint8_t*>(complete + RGFX_RING_HEADER_SIZE + at % data), sizeof h);
        if (h.seqno > q.completed) {
          q.completed = h.seqno;
          moved = true;
        }
        RgfxCbComplete done;
        if (words[1] >= sizeof done) {
          memcpy(&done, const_cast<uint8_t*>(complete + RGFX_RING_HEADER_SIZE + at % data), sizeof done);
          if (done.gpu_end_ns > 0) c.last_gpu_done_ns.store(done.gpu_end_ns, std::memory_order_release);
          if (words[1] <= producer - at) {
            b1p::gpu_completion(true, done.status == RGFX_CB_OK, done.gpu_start_ns, done.gpu_end_ns);
            static std::atomic<bool> confirmed{false};
            if (!confirmed.load(std::memory_order_relaxed) && done.status == RGFX_CB_OK && done.gpu_start_ns &&
                done.gpu_end_ns >= done.gpu_start_ns && b1p::enabled() && !confirmed.exchange(true))
              say("first_guest_gpu_command_ok attempt=%s mono_us=%llu gpu_start_ns=%llu gpu_end_ns=%llu", g_attempt,
                  (unsigned long long)b1p::monotonic_us(), (unsigned long long)done.gpu_start_ns,
                  (unsigned long long)done.gpu_end_ns);
          } else b1p::gpu_completion_gap();
          note_delivery(c, done.gpu_start_ns, done.gpu_end_ns, deferred_logs);
        } else b1p::gpu_completion(false, false, 0, 0);
        if (g_verbose && words[1] >= sizeof done) {
          memcpy(&done, const_cast<uint8_t*>(complete + RGFX_RING_HEADER_SIZE + at % data), sizeof done);
          note_gpu_time(c, done.gpu_start_ns, done.gpu_end_ns, deferred_logs);
          if (g_trace) {
            std::lock_guard<std::mutex> tracing(trace_lock_);
            if (!trace_base_ns_) trace_base_ns_ = done.gpu_start_ns;
            auto it = posted_text_.find({q.create.obj_id, h.seqno});
            deferred_logs->push_back(format_log(
                "cb %s: seq %llu from %.1f ms ran %.1f ms:%s", c.name.c_str(), (unsigned long long)h.seqno,
                (static_cast<double>(done.gpu_start_ns) - static_cast<double>(trace_base_ns_)) / 1e6,
                (done.gpu_end_ns - done.gpu_start_ns) / 1e6, it != posted_text_.end() ? it->second.c_str() : " ?"));
            if (it != posted_text_.end()) posted_text_.erase(it);
            if (posted_text_.size() > 4096) posted_text_.clear();
          }
        }
      }
      at += words[1];
    }
    return moved;
  }

  // -v: what a client posted on a queue since the last look (lock_ held, the service thread):
  // its command buffers' encoders and draws, counted for the second's line of the log. The
  // ring's producer is where a record ends, so a look begins where the last one ended.
  void note_posted(Client& c, Queue& q) {
    // Keep the decision outside the op loop. The normal -v scan needs neither
    // the trace's snapshot nor its per-op formatting and texture lookups.
    if (g_trace) scan_posted<true>(c, q);
    else scan_posted<false>(c, q);
  }

  template <bool trace>
  void scan_posted(Client& c, Queue& q) {
    const bool trace_draws = trace && g_trace_draws;
    volatile uint8_t* ring = region_ + q.create.submit_offset;
    const uint64_t data = q.create.submit_data_size;
    const uint64_t producer = load64(ring + kProducer);
    if (!data || !q.posted_seen || producer - q.posted_seen > data) {  // (the first look, or an overrun)
      q.posted_seen = producer;
      return;
    }
    static constexpr size_t kPostedScratchCap = 256u << 10;
    for (uint64_t at = q.posted_seen; at + 8 <= producer;) {
      const uint8_t* entry = const_cast<uint8_t*>(ring + RGFX_RING_HEADER_SIZE + at % data);
      uint32_t words[2];
      memcpy(words, entry, sizeof words);
      if (words[1] < 8 || words[1] % 8 || words[1] > data - at % data || words[1] > producer - at) break;
      // A command buffer, in the ring or (too large for it) in a block the ring's record names.
      const uint8_t* bytes = nullptr;
      size_t length = 0;
      uint64_t seqno = 0;
      if (words[0] == RGFX_CMD_COMMAND_BUFFER && words[1] >= sizeof(RgfxCommandBuffer)) {
        bytes = entry;
        length = words[1];
      } else if (words[0] == RGFX_CMD_COMMAND_BUFFER_IN_REGION && words[1] >= sizeof(RgfxCommandBufferInRegion)) {
        RgfxCommandBufferInRegion ref;
        memcpy(&ref, entry, sizeof ref);
        seqno = ref.header.seqno;
        if (ref.byte_length >= sizeof(RgfxCommandBuffer) && ref.byte_length <= (64u << 20) &&
            ref.region_offset <= size_ && ref.byte_length <= size_ - ref.region_offset) {
          bytes = const_cast<uint8_t*>(region_ + ref.region_offset);
          length = ref.byte_length;
        }
      }
      if (bytes) {
        // -v only counts tags. Copy each op header once, never its payload. Tracing also
        // reads bodies, so keep the snapshot for it: the producer can reuse these bytes.
        std::vector<uint8_t> large_record;
        auto& record = length <= kPostedScratchCap ? posted_scratch_ : large_record;
        if constexpr (trace) {
          record.resize(length);
          memcpy(record.data(), bytes, length);
          bytes = record.data();
          if (words[0] == RGFX_CMD_COMMAND_BUFFER) {
            RgfxMsgHeader mh;
            memcpy(&mh, bytes, sizeof mh);
            seqno = mh.seqno;
          }
        }
        ++c.posted_buffers;
        c.posted_bytes += length;
        std::string text;  // --trace: its encoders, and each render pass's first colour and draws
        std::string kernel;  // the compute encoder's, as last set
        uint32_t pass_draws = 0;
        bool in_pass = false;
        uint32_t pipeline_draws = 0;  // the pass's draws when its last pipeline was set
        auto end_pass = [&] {
          if (in_pass) text += ":" + std::to_string(pass_draws) + "d";
          in_pass = false, pass_draws = 0, pipeline_draws = 0;
        };
        for (uint64_t o = sizeof(RgfxCommandBuffer); o + sizeof(RgfxOpHeader) <= length;) {
          RgfxOpHeader h;
          memcpy(&h, bytes + o, sizeof h);
          // The op is the record's, whole: a length past it is a record cut short, and its
          // body is not read.
          if (h.len < sizeof h || h.len % 8 || h.len > length - o) break;
          if (h.tag == 1) {
            ++c.passes;
            if constexpr (trace) {
              end_pass();
              in_pass = true;
              RgfxRenderPassDesc desc = {};
              RgfxRenderPassColorAttachment color = {};
              if (h.len >= sizeof h + sizeof desc) memcpy(&desc, record.data() + o + sizeof h, sizeof desc);
              if (desc.color_count && h.len >= sizeof h + sizeof desc + sizeof color)
                memcpy(&color, record.data() + o + sizeof h + sizeof desc, sizeof color);
              std::pair<uint32_t, uint32_t> wh = {0, 0};
              uint32_t format = 0;
              char kind = '?';
              {
                std::lock_guard<std::mutex> tracing(trace_lock_);
                auto it = sizes_.find(color.texture_obj_id);
                if (it != sizes_.end()) wh = it->second;
                auto f = formats_.find(color.texture_obj_id);
                if (f != formats_.end()) format = f->second;
                auto k = kinds_.find(color.texture_obj_id);
                if (k != kinds_.end() && k->second) kind = k->second;
              }
              char one[96];
              if (trace_draws) {  // which texture: the low bits of its object, its format and kind
                snprintf(one, sizeof one, " #%llx/f%u%c", (unsigned long long)(color.texture_obj_id & 0xffff), format, kind);
                text += one;
              }
              snprintf(one, sizeof one, "%sR%ux%u/%c%c%s", trace_draws ? "" : " ", wh.first, wh.second,
                       color.load_action == 1 ? 'L' : color.load_action == 2 ? 'C' : '-',
                       color.store_action == 1 ? 'S' : color.store_action == 0 ? '-' : 'r',
                       desc.depth.texture_obj_id || desc.stencil.texture_obj_id ? "+ds" : "");
              text += one;
              // The pass's other colour attachments, each with its index.
              for (uint32_t i = 1; trace_draws && i < desc.color_count && i < 8; i++) {
                RgfxRenderPassColorAttachment more = {};
                if (h.len < sizeof h + sizeof desc + (i + 1) * sizeof more) break;
                memcpy(&more, record.data() + o + sizeof h + sizeof desc + i * sizeof more, sizeof more);
                if (!more.texture_obj_id) continue;
                std::lock_guard<std::mutex> tracing(trace_lock_);
                auto f = formats_.find(more.texture_obj_id);
                auto k = kinds_.find(more.texture_obj_id);
                snprintf(one, sizeof one, "+%u#%llx/f%u%c/%c%c", i, (unsigned long long)(more.texture_obj_id & 0xffff),
                         f != formats_.end() ? f->second : 0, k != kinds_.end() && k->second ? k->second : '?',
                         more.load_action == 1 ? 'L' : more.load_action == 2 ? 'C' : '-',
                         more.store_action == 1 ? 'S' : more.store_action == 0 ? '-' : 'r');
                text += one;
              }
            }
          } else if (h.tag == 2) {
            ++c.computes;
            if (trace) end_pass(), text += " C";
          } else if (h.tag == 3) {
            ++c.blits;
            if (trace) end_pass(), text += " B";
          } else if (trace && (h.tag == 5 || h.tag == 6) && h.len >= sizeof h + 16) {
            uint64_t body[2];
            memcpy(body, record.data() + o + sizeof h, sizeof body);
            char one[80];
            snprintf(one, sizeof one, " %s(%llx,%llu)", h.tag == 5 ? "signal" : "wait", (unsigned long long)body[0],
                     (unsigned long long)body[1]);
            end_pass(), text += one;
          } else if (trace_draws && h.tag == RGFX_OP_RENDER_SET_RENDER_PIPELINE_STATE && h.len >= sizeof h + 8) {
            // --trace-draws: the fragment function of each pipeline a pass sets, and how many
            // draws it had (the count follows the name of the one before).
            uint64_t id;
            memcpy(&id, record.data() + o + sizeof h, sizeof id);
            std::lock_guard<std::mutex> tracing(trace_lock_);
            auto it = names_.find(id);
            if (pass_draws != pipeline_draws) text += "*" + std::to_string(pass_draws - pipeline_draws);
            pipeline_draws = pass_draws;
            text += " {" + (it != names_.end() ? it->second : std::string("?")) + "}";
          } else if (trace_draws && h.tag == RGFX_OP_RENDER_SET_FRAGMENT_TEXTURE && h.len >= sizeof h + 16) {
            uint64_t d[2];  // the texture, the index
            memcpy(d, record.data() + o + sizeof h, sizeof d);
            std::lock_guard<std::mutex> tracing(trace_lock_);
            auto it = sizes_.find(d[0]);
            auto f = formats_.find(d[0]);
            char one[96];
            auto k = kinds_.find(d[0]);
            snprintf(one, sizeof one, " t%llu=#%llx:%ux%u/f%u%c", (unsigned long long)d[1], (unsigned long long)(d[0] & 0xffff),
                     it != sizes_.end() ? it->second.first : 0, it != sizes_.end() ? it->second.second : 0,
                     f != formats_.end() ? f->second : 0, k != kinds_.end() && k->second ? k->second : '?');
            text += one;
          } else if (trace_draws && h.tag == RGFX_OP_RENDER_SET_SCISSOR_RECT && h.len >= sizeof h + 32) {
            uint64_t d[4];
            memcpy(d, record.data() + o + sizeof h, sizeof d);
            char one[96];
            snprintf(one, sizeof one, " s%llu,%llu+%llux%llu", (unsigned long long)d[0], (unsigned long long)d[1],
                     (unsigned long long)d[2], (unsigned long long)d[3]);
            text += one;
          } else if (trace && h.tag == RGFX_OP_COMPUTE_SET_COMPUTE_PIPELINE_STATE && h.len >= sizeof h + 8) {
            // A compute encoder's kernel, the textures it is given and what it dispatches.
            uint64_t id;
            memcpy(&id, record.data() + o + sizeof h, sizeof id);
            std::lock_guard<std::mutex> tracing(trace_lock_);
            auto it = names_.find(id);
            kernel = it != names_.end() ? it->second : std::string("?");
            text += "[" + kernel + "]";
          } else if (trace && h.tag == RGFX_OP_COMPUTE_SET_TEXTURE && h.len >= sizeof h + 16) {
            uint64_t id;
            memcpy(&id, record.data() + o + sizeof h, sizeof id);
            std::lock_guard<std::mutex> tracing(trace_lock_);
            auto it = sizes_.find(id);
            auto f = formats_.find(id);
            char one[64];
            snprintf(one, sizeof one, " t%ux%u/f%u", it != sizes_.end() ? it->second.first : 0,
                     it != sizes_.end() ? it->second.second : 0, f != formats_.end() ? f->second : 0);
            text += one;
            if (trace_draws) {
              snprintf(one, sizeof one, "#%llx", (unsigned long long)(id & 0xffff));
              text += one;
            }
          } else if (trace && h.tag == RGFX_OP_COMPUTE_SET_IMAGEBLOCK_WIDTH && h.len >= sizeof h + 16) {
            uint64_t d[2];
            memcpy(d, record.data() + o + sizeof h, sizeof d);
            text += " block" + std::to_string(d[0]) + "x" + std::to_string(d[1]);
          } else if (trace && h.tag == RGFX_OP_COMPUTE_SET_THREADGROUP_MEMORY_LENGTH && h.len >= sizeof h + 16) {
            uint64_t d[2];
            memcpy(d, record.data() + o + sizeof h, sizeof d);
            text += " mem" + std::to_string(d[0]);
          } else if (trace && h.tag == RGFX_OP_COMPUTE_SET_BUFFERS && h.len >= sizeof h + 16) {
            // The kernel's uniforms as the client has them now: the first few of each kernel.
            uint64_t d[2];
            memcpy(d, record.data() + o + sizeof h, sizeof d);
            for (uint64_t k = 0; k < d[1] && sizeof h + 16 + (k + 1) * 16 <= h.len; ++k) {
              uint64_t b[2];
              memcpy(b, record.data() + o + sizeof h + 16 + k * 16, sizeof b);
              std::lock_guard<std::mutex> tracing(trace_lock_);
              auto at = where_.find(b[0]);
              if (at == where_.end() || at->second + b[1] + 256 > size_ || shown_[kernel]++ >= 6) continue;
              uint32_t words[64];
              memcpy(words, const_cast<uint8_t*>(region_ + at->second + b[1]), sizeof words);
              std::string all;
              for (uint32_t w : words) {
                float f;
                memcpy(&f, &w, 4);
                char one[40];
                if (w == 0) snprintf(one, sizeof one, " 0");
                else if (w < 65536) snprintf(one, sizeof one, " #%u", w);
                else snprintf(one, sizeof one, " %.6g", f);
                all += one;
              }
              say("uniforms of %s at index %llu:%s", kernel.c_str(), (unsigned long long)(d[0] + k), all.c_str());
            }
          } else if (trace && (h.tag == RGFX_OP_COMPUTE_DISPATCH_THREADGROUPS || h.tag == RGFX_OP_COMPUTE_DISPATCH_THREADS) &&
                     h.len >= sizeof h + 48) {
            uint64_t d[6];
            memcpy(d, record.data() + o + sizeof h, sizeof d);
            char one[80];
            snprintf(one, sizeof one, " %s%llux%llu*%llux%llu", h.tag == RGFX_OP_COMPUTE_DISPATCH_THREADS ? "grid" : "groups",
                     (unsigned long long)d[0], (unsigned long long)d[1], (unsigned long long)d[3], (unsigned long long)d[4]);
            text += one;
            ++c.dispatches;
          } else if (trace && h.tag == 8) {
            end_pass(), text += " ask";
          } else if (h.tag >= 4102 && h.tag <= 4113) {
            ++c.draws, ++pass_draws;
          } else if (h.tag >= 8205 && h.tag <= 8208) {
            ++c.dispatches;
          }
          o += h.len;
        }
        if constexpr (trace) {
          end_pass();
          char tail[40];
          snprintf(tail, sizeof tail, " (%zu bytes)", record.size());
          std::lock_guard<std::mutex> tracing(trace_lock_);
          posted_text_[{q.create.obj_id, seqno}] = text + tail;
        }
      }
      at += words[1];
    }
    q.posted_seen = producer;
  }

  // A completion's delivery: from the GPU's end of a command buffer (the record's own time) to
  // this look at its record, both on record_now_ns's clock. 1 ms buckets; the line is printed once
  // a second of observations. Costs a clock read and an array increment per completion, and changes
  // no wait, poll or present.
  //
  // The gap is an upper bound, not the delivery itself: the decoder splits a command buffer between
  // encoders by itself (reims-vgpu's decode/split.rs), and the record's end falls before the last
  // part's own end by the GPU's waits between parts (wire.rs RgfxCbComplete), so a gap measured
  // from it counts those waits too. The host cannot tell such a buffer apart: it does not offer
  // RGFX_FEATURE_CB_PARTS, so no RGFX_CMD_COMMAND_BUFFER_PART reaches it.
  void note_delivery(Client& c, uint64_t start_ns, uint64_t end_ns,
                     std::vector<std::string>* deferred_logs) {
    if (!end_ns || end_ns < start_ns) return;
    const uint64_t now = record_now_ns();
    if (now < end_ns) return;
    const uint64_t gap_ms = (now - end_ns) / 1000000ull;
    ++c.lat_count;
    c.lat_sum_ms += gap_ms;
    if (gap_ms > c.lat_max_ms) c.lat_max_ms = gap_ms;
    ++c.lat_ms[gap_ms < 255 ? gap_ms : 255];
    c.lat_run_ns += end_ns - start_ns;
    if (!c.lat_first_ns) c.lat_first_ns = now;
    if (now - c.lat_first_ns < 1000000000ull) return;
    // A ceiling rank, so that a percentile of a small sample is a bucket that holds a sample (p50 of
    // one is that one), and a flag each so bucket 0 - under a millisecond - is reported as 0 rather
    // than read as "not found".
    auto rank = [](uint64_t n, uint64_t p) { return (n * p + 99) / 100; };
    const uint64_t want50 = rank(c.lat_count, 50), want95 = rank(c.lat_count, 95), want99 = rank(c.lat_count, 99);
    uint64_t p50 = 0, p95 = 0, p99 = 0, seen = 0;
    bool got50 = false, got95 = false, got99 = false;
    for (int i = 0; i < 256; ++i) {
      seen += c.lat_ms[i];
      if (!got50 && seen >= want50) { p50 = static_cast<uint64_t>(i); got50 = true; }
      if (!got95 && seen >= want95) { p95 = static_cast<uint64_t>(i); got95 = true; }
      if (!got99 && seen >= want99) { p99 = static_cast<uint64_t>(i); got99 = true; }
    }
    deferred_logs->push_back(format_log(
        "delivery (an upper bound: a buffer split between encoders counts its later parts): %s: %llu "
        "completions over a %.1f s window, the GPU ran %.1f ms of them, each seen this long after the "
        "GPU ended it: p50 %llu ms, p95 %llu ms, p99 %llu ms, max %llu ms, mean %llu ms",
        c.name.c_str(), (unsigned long long)c.lat_count, (now - c.lat_first_ns) / 1e9,
        c.lat_run_ns / 1e6, (unsigned long long)p50, (unsigned long long)p95,
        (unsigned long long)p99, (unsigned long long)c.lat_max_ms,
        (unsigned long long)(c.lat_sum_ms / (c.lat_count ? c.lat_count : 1))));
    c.lat_first_ns = now;
    memset(c.lat_ms, 0, sizeof c.lat_ms);
    c.lat_count = c.lat_sum_ms = c.lat_max_ms = c.lat_run_ns = 0;
  }

  // Records the 5-stage monotonic timeline (submit -> gpu_done -> host_publish -> guest_wake)
  // and logs microsecond p50/p95/p99 of excess completion-delivery latency L = wake - gpu_done.
  void note_wake_telemetry(Client& c, uint64_t wake_ns) {
    c.last_wake_ns.store(wake_ns, std::memory_order_release);
    if (!g_verbose) return;
    const uint64_t gpu_done = c.last_gpu_done_ns.load(std::memory_order_acquire);
    const uint64_t pub_ns = c.last_publish_ns.load(std::memory_order_acquire);
    const uint64_t sub_ns = c.last_submit_ns.load(std::memory_order_acquire);
    if (!gpu_done || wake_ns < gpu_done) return;
    const uint64_t L_us = (wake_ns - gpu_done) / 1000ull;
    const uint64_t sub_to_gpu = (sub_ns && gpu_done >= sub_ns) ? (gpu_done - sub_ns) / 1000ull : 0;
    const uint64_t gpu_to_pub = (pub_ns && pub_ns >= gpu_done) ? (pub_ns - gpu_done) / 1000ull : 0;
    const uint64_t pub_to_wake = (pub_ns && wake_ns >= pub_ns) ? (wake_ns - pub_ns) / 1000ull : 0;
    std::lock_guard<std::mutex> hold(c.wake_lock);
    ++c.stage_count;
    c.stage_L_sum_us += L_us;
    if (L_us > c.stage_L_max_us) c.stage_L_max_us = L_us;
    c.stage_submit_to_gpu_us += sub_to_gpu;
    c.stage_gpu_to_pub_us += gpu_to_pub;
    c.stage_pub_to_wake_us += pub_to_wake;
    const uint64_t bucket = L_us / 100ull;
    ++c.stage_L_100us[bucket < 255 ? bucket : 255];
    if (!c.stage_first_ns) c.stage_first_ns = wake_ns;
    if (wake_ns - c.stage_first_ns < 2000000000ull) return;
    auto rank = [](uint64_t n, uint64_t p) { return (n * p + 99) / 100; };
    const uint64_t w50 = rank(c.stage_count, 50), w95 = rank(c.stage_count, 95), w99 = rank(c.stage_count, 99);
    uint64_t p50 = 0, p95 = 0, p99 = 0, seen = 0;
    bool g50 = false, g95 = false, g99 = false;
    for (int i = 0; i < 256; ++i) {
      seen += c.stage_L_100us[i];
      if (!g50 && seen >= w50) { p50 = static_cast<uint64_t>(i) * 100ull; g50 = true; }
      if (!g95 && seen >= w95) { p95 = static_cast<uint64_t>(i) * 100ull; g95 = true; }
      if (!g99 && seen >= w99) { p99 = static_cast<uint64_t>(i) * 100ull; g99 = true; }
    }
    const uint64_t n = c.stage_count ? c.stage_count : 1;
    say("completion-stages %s: n=%llu L(gpu->wake) p50=%lluus p95=%lluus p99=%lluus max=%lluus "
        "mean[sub->gpu=%lluus gpu->pub=%lluus pub->wake=%lluus]",
        c.name.c_str(), (unsigned long long)c.stage_count,
        (unsigned long long)p50, (unsigned long long)p95, (unsigned long long)p99,
        (unsigned long long)c.stage_L_max_us,
        (unsigned long long)(c.stage_submit_to_gpu_us / n),
        (unsigned long long)(c.stage_gpu_to_pub_us / n),
        (unsigned long long)(c.stage_pub_to_wake_us / n));
    c.stage_first_ns = wake_ns;
    memset(c.stage_L_100us, 0, sizeof c.stage_L_100us);
    c.stage_count = c.stage_L_sum_us = c.stage_L_max_us = 0;
    c.stage_submit_to_gpu_us = c.stage_gpu_to_pub_us = c.stage_pub_to_wake_us = 0;
  }

  // -v: once a second while a client's command buffers complete, how many did and how long
  // the GPU ran for them (as the device says: its clock's start and end of each).
  //
  // The window is the host's clock, as it is for the delivery above. The device's start and end
  // say how long a buffer ran, not when this process read its completion, and the two can be far
  // apart: an old submit reaped late, or the service thread catching up after a stall, hands over
  // a start from well before. Latched from such a start the window is already past a second at its
  // first sample, so the line fires at once on a handful of buffers and reports that buffer's age
  // as the span it covers - "4 command buffers in 8079.96 s" for about a second of observing them.
  void note_gpu_time(Client& c, uint64_t start_ns, uint64_t end_ns,
                     std::vector<std::string>* deferred_logs) {
    if (!start_ns || end_ns < start_ns) return;
    const uint64_t now = record_now_ns();
    ++c.gpu_buffers;
    c.gpu_ns += end_ns - start_ns;
    if (end_ns - start_ns > c.gpu_longest_ns) c.gpu_longest_ns = end_ns - start_ns;
    if (!c.gpu_first_ns) c.gpu_first_ns = now;
    if (now - c.gpu_first_ns < 1000000000ull) return;
    deferred_logs->push_back(format_log(
        "the GPU: %s: %llu command buffers in %.2f s, %.1f ms of the GPU's time (longest %.1f); posted %llu "
        "(%llu KiB): %llu render passes, %llu draws, %llu blit and %llu compute encoders, %llu dispatches",
        c.name.c_str(), (unsigned long long)c.gpu_buffers, (now - c.gpu_first_ns) / 1e9, c.gpu_ns / 1e6,
        c.gpu_longest_ns / 1e6, (unsigned long long)c.posted_buffers, (unsigned long long)(c.posted_bytes >> 10),
        (unsigned long long)c.passes, (unsigned long long)c.draws, (unsigned long long)c.blits,
        (unsigned long long)c.computes, (unsigned long long)c.dispatches));
    c.gpu_buffers = c.gpu_ns = c.gpu_longest_ns = c.gpu_first_ns = 0;
    c.posted_buffers = c.posted_bytes = c.passes = c.computes = c.blits = c.draws = c.dispatches = 0;
  }

  // Whether the buffer `seqno` of queue `queue` still runs (lock_ held): not where the queue
  // is gone.
  bool still_runs(uint64_t queue, uint64_t seqno) {
    for (auto& [id, c] : clients_)
      for (const Queue& q : c->queues)
        if (q.create.obj_id == queue) return q.completed < seqno;
    return false;
  }

  // A read-only IOSurface view can reach the compositor before another context's
  // render pass finishes. The two queues do not order the first sample after that write.
  void wait_for_surface_writers(uint32_t context, uint32_t surface) {
    std::vector<std::pair<uint64_t, uint64_t>> writes;
    {
      std::lock_guard<std::mutex> hold(surface_lock_);
      auto it = surfaces_.find(surface);
      if (it == surfaces_.end()) return;
      for (const auto& w : it->second.writes)
        if ((w.first >> RGFX_CONTEXT_OBJ_ID_SHIFT) != context) writes.push_back(w);
    }
    if (writes.empty()) return;
    std::unique_lock<std::mutex> queues(lock_);
    const bool ready = queues_changed_.wait_for(queues, std::chrono::milliseconds(500), [&] {
      return std::none_of(writes.begin(), writes.end(), [&](const auto& w) {
        return still_runs(w.first, w.second);
      });
    });
    if (!ready) VERBOSE("surface %u: a read view still has pending writes after 500 ms", surface);
  }

  // The kext's selector 0x109, in place: the block of the surface in[4], whose pages are the
  // in[7] bytes of the surface RAM from in[6]. A new block names them to the device, cached; a
  // block there is shared with the asker's context.
  template <typename Gone>
  int32_t surface_block(Client& c, const uint64_t* in, const uint8_t* struct_in, uint32_t struct_in_size,
                        gpulink::Reply& rp, Gone gone) {
    const uint64_t size = in[2], ram_offset = in[6], length = in[7];
    const uint32_t surface = static_cast<uint32_t>(in[4]);
    // Cached alone: this device lays no texture over a surface's pages (rt), and refuses a
    // block that is not.
    if (!surfaces_in_place_ || in[3] != 1 || in[5] == 0 || !surface) return kIOReturnUnsupported;
    if (size == 0 || size > kSurfaceSpan || length == 0 || ram_offset % kPage || length % kPage ||
        ram_offset > ram_size_ || length > ram_size_ - ram_offset)
      return kIOReturnUnsupported;
    const bool with_layout = struct_in_size >= sizeof(RgfxSurfacePagesLayout);
    std::unique_lock<std::mutex> hold(surface_lock_);
    uint64_t offset = 0;
    for (;;) {
      auto it = surfaces_.find(surface);
      if (it == surfaces_.end()) {
        // A present needs surface_lock_ too. If reclamation is busy, let it through and
        // recheck whether another client made the block while we waited.
        std::unique_lock<std::mutex> blocks(blocks_lock_, std::try_to_lock);
        if (!blocks) {
          hold.unlock();
          std::lock(hold, blocks);
          if (surfaces_.count(surface)) continue;
        }
        if (take_block(kSurfaceTaken, kPage, &offset)) break;
        if (reclaiming_ == 0) return kIOReturnNoResources;
        hold.unlock();
        blocks_changed_.wait_for(blocks, std::chrono::milliseconds(200));
        blocks.unlock();
        if (gone()) return kIOReturnAborted;
        hold.lock();
        continue;
      }
      SurfaceBlock& b = it->second;
      if (b.making || b.releasing) {
        ++surface_retire_waiters_;
        surface_changed_.wait_for(hold, std::chrono::milliseconds(200));
        --surface_retire_waiters_;
        if (gone()) return kIOReturnAborted;
        continue;
      }
      if (b.ram_offset != ram_offset || b.length != length || b.size != size) return kIOReturnBadArgument;
      if (b.holds[c.id]++ == 0) {
        RgfxBlockGrant share = {};
        share.header.type = RGFX_CMD_BLOCK_SHARE;
        share.context = c.context;
        share.offset = b.offset;
        share.size = b.size;
        post(bytes_of(share));
        store32(region_ + b.offset + kSurfaceClientsAt, static_cast<uint32_t>(b.holds.size()));
      }
      rp.out[0] = b.offset, rp.out[1] = b.size, rp.out[2] = b.serial, rp.out[3] = 0, rp.out[4] = 1;
      rp.map_offset = b.offset;
      rp.map_size = kSurfaceSpan;
      return kIOReturnSuccess;
    }
    SurfaceBlock& b = surfaces_[surface];
    b.surface = surface;
    b.offset = offset;
    b.size = size;
    b.serial = ++surface_serials_;
    b.ram_offset = ram_offset;
    b.length = length;
    surface_by_offset_[offset] = surface;
    // The part the holders map and the hold room zeroed (the header's generation and the hold
    // word with them), then the pages' one run.
    memset(const_cast<uint8_t*>(region_) + offset, 0, kSurfaceTaken);
    store32(region_ + offset + kSurfaceClientsAt, 1);
    RgfxPageRun run = {kSurfaceRamBase + ram_offset, length};
    memcpy(const_cast<uint8_t*>(region_) + offset + kSurfaceRunsFrom, &run, sizeof run);
    hold.unlock();
    struct {
      RgfxSurfacePages pages;
      RgfxSurfacePagesCache cache;
      RgfxSurfacePagesLayout layout;
    } message = {};
    static_assert(sizeof(RgfxSurfacePages) == RGFX_SURFACE_PAGES_CACHE_OFFSET, "the cache's part follows");
    static_assert(offsetof(decltype(message), layout) == RGFX_SURFACE_PAGES_LAYOUT_OFFSET, "then the layout");
    message.pages.header.type = RGFX_CMD_SURFACE_PAGES;
    message.pages.context = c.context;
    message.pages.run_count = 1;
    message.pages.block_offset = offset;
    message.pages.block_size = kSurfaceTotal;
    message.pages.runs_offset = offset + kSurfaceRunsFrom;
    message.pages.length = length;
    message.cache.flags = RGFX_SURFACE_PAGES_CACHED;
    if (with_layout) memcpy(&message.layout, struct_in, sizeof message.layout);
    auto bytes = bytes_of(message);
    if (!with_layout) bytes.size = RGFX_SURFACE_PAGES_LAYOUT_OFFSET;
    std::vector<uint8_t> reply;
    const int32_t r = post(bytes, RGFX_EVT_COMPLETE, &reply, nullptr, gone);
    const uint32_t status = r == kIOReturnSuccess ? status_of(reply) : RGFX_STATUS_REFUSED;
    if (r != kIOReturnSuccess || status != RGFX_STATUS_OK) {
      {
        hold.lock();
        if (r == kIOReturnSuccess && ++surfaces_refused_ <= 8)
          say("surface %u: the device refused its pages (status %u): it is copied", surface, status);
        // (One not answered may be the device's yet: its block is not given out again.)
        surface_by_offset_.erase(offset);
        surfaces_with_writes_.erase(surface);
        surfaces_.erase(surface);
        surface_changed_.notify_all();
        hold.unlock();
      }
      if (r == kIOReturnSuccess) reclaim_block(offset, kSurfaceTaken);
      return r == kIOReturnSuccess ? kIOReturnUnsupported : r;
    }
    hold.lock();
    b.making = false;
    b.holds[c.id] = 1;
    RgfxBlockGrant share = {};
    share.header.type = RGFX_CMD_BLOCK_SHARE;
    share.context = c.context;
    share.offset = offset;
    share.size = size;
    post(bytes_of(share));
    surface_changed_.notify_all();
    rp.out[0] = offset, rp.out[1] = size, rp.out[2] = b.serial, rp.out[3] = 1, rp.out[4] = 1;
    rp.map_offset = offset;
    rp.map_size = kSurfaceSpan;
    VERBOSE("surface %u: block %#llx in place, %llu KiB at %#llx%s", surface, (unsigned long long)offset,
            (unsigned long long)(length >> 10), (unsigned long long)ram_offset, with_layout ? "" : ", no layout");
    return kIOReturnSuccess;
  }

  // The kext's selector 8: the client lets go of one ask of the block at `offset`.
  int32_t surface_let_go(Client& c, uint64_t offset) {
    std::unique_lock<std::mutex> hold(surface_lock_);
    auto oit = surface_by_offset_.find(offset);
    if (oit == surface_by_offset_.end()) return kIOReturnBadArgument;
    auto it = surfaces_.find(oit->second);
    if (it == surfaces_.end() || it->second.offset != offset || it->second.making || it->second.releasing)
      return kIOReturnBadArgument;
    SurfaceBlock& b = it->second;
    auto mine = b.holds.find(c.id);
    if (mine == b.holds.end()) return kIOReturnBadArgument;
    if (--mine->second == 0) surface_drop(c, b, hold);
    return kIOReturnSuccess;
  }

  // Drop all of this client's asks. Returns with the lock released. The last holder
  // releases the block, the device writing its cached pixels before it answers.
  void surface_drop(Client& c, SurfaceBlock& b, std::unique_lock<std::mutex>& hold) {
    b.holds.erase(c.id);
    if (!b.holds.empty()) {
      RgfxBlockGrant unshare = {};
      unshare.header.type = RGFX_CMD_BLOCK_UNSHARE;
      unshare.context = c.context;
      unshare.offset = b.offset;
      unshare.size = b.size;
      post(bytes_of(unshare));
      store32(region_ + b.offset + kSurfaceClientsAt, static_cast<uint32_t>(b.holds.size()));
      hold.unlock();
      return;
    }
    b.releasing = true;
    const uint32_t surface = b.surface;
    const uint64_t offset = b.offset;
    // Wait for any in-flight CPU lock sync before releasing and reclaiming the block.
    while (b.syncing) surface_changed_.wait(hold);
    hold.unlock();
    surface_release(c, surface, offset);
  }

  // The release of surface `surface`'s block, which nobody holds and which is marked `releasing`.
  // The device refuses it while an object of any context lies in the block. The block then stays
  // the surface's, with the device's copy of the pixels: a lock still makes the pages current, a
  // process may ask for the block again, and surface_gone() keeps the pages from another surface,
  // since the release asked again writes that copy to them.
  bool surface_release(Client& c, uint32_t surface, uint64_t offset) {
    RgfxBlockRelease release = {};
    release.header.type = RGFX_CMD_BLOCK_RELEASE;
    release.context = c.context;
    release.offset = offset;
    release.size = kSurfaceTotal;
    std::vector<uint8_t> reply;
    // As a block's free: the display lets go of the surface it shows where the release waits.
    bool asked = false;
    post(bytes_of(release), RGFX_EVT_COMPLETE, &reply, nullptr, [&] {
      if (!asked) asked = present_none("a surface block's release waits", release.offset);
      return false;
    });
    const uint32_t status = status_of(reply);
    if (status == RGFX_STATUS_OK) {
      {
        std::lock_guard<std::mutex> hold(surface_lock_);
        surface_by_offset_.erase(offset);
        surfaces_with_writes_.erase(surface);
        surfaces_.erase(surface);
      }
      surface_changed_.notify_all();
      reclaim_block(offset, kSurfaceTaken);
      return true;
    }
    {
      std::lock_guard<std::mutex> hold(surface_lock_);
      surfaces_[surface].releasing = false;
      VERBOSE("surface %u: the release of its block at %#llx was answered %u; asked again at a context's close",
              surface, (unsigned long long)offset, status);
    }
    surface_changed_.notify_all();
    return false;
  }

  // After the close of `c`'s context, the releases the device refused, asked again: a process that
  // ends with textures over its surfaces has them until the close. One whose object is another
  // context's is refused again, and asked at that one's close.
  void surfaces_release_unheld(Client& c) {
    size_t released = 0, kept = 0;
    std::unique_lock<std::mutex> hold(surface_lock_);
    for (auto it = surfaces_.begin(); it != surfaces_.end();) {
      SurfaceBlock& b = it->second;
      const uint32_t surface = it->first;
      if (b.making || b.releasing || !b.holds.empty()) {
        ++it;
        continue;
      }
      if (b.syncing) {  // (a CPU lock makes the pages current: after it)
        ++surface_retire_waiters_;
        surface_changed_.wait(hold);
        --surface_retire_waiters_;
        it = surfaces_.lower_bound(surface);
        continue;
      }
      b.releasing = true;
      const uint64_t offset = b.offset;
      hold.unlock();
      ++(surface_release(c, surface, offset) ? released : kept);
      hold.lock();
      it = surfaces_.upper_bound(surface);
    }
    if (released || kept)
      VERBOSE("context %u: after its close %zu surface blocks released, %zu refused again", c.context, released, kept);
  }

  // A client's end: every block it holds, let go.
  void surface_let_go_all(Client& c) {
    std::unique_lock<std::mutex> hold(surface_lock_);
    for (auto it = surfaces_.begin(); it != surfaces_.end();) {
      SurfaceBlock& b = it->second;
      if (b.making || b.releasing || !b.holds.count(c.id)) {
        ++it;
        continue;
      }
      // detach 已等到此客户端的调用全部结束，不会再新增持有。解锁后表项可能已被删除或复用。
      const uint32_t surface = it->first;
      surface_drop(c, b, hold);
      hold.lock();
      it = surfaces_.upper_bound(surface);
    }
  }

  // A CPU's lock of a surface (IOSurface's lock, as its device cache's control function hears
  // of it): the command buffers that write the surface are waited for, the device's copy is
  // written to the pages where one of them wrote it since, and a lock to write moves the
  // surface's CPU generation, which has the device read the pages again at their next use.
  int32_t surface_lock(int fd, uint32_t surface, bool read_only) {
    std::unique_lock<std::mutex> hold(surface_lock_);
    constexpr auto kSurfacePeerCheck = std::chrono::milliseconds(200);
    auto next_check = std::chrono::steady_clock::now() + kSurfacePeerCheck;
    for (;;) {
      auto it = surfaces_.find(surface);
      if (it == surfaces_.end()) return kIOReturnSuccess;  // no block: the pages are the surface
      SurfaceBlock& b = it->second;
      if (!b.making && !b.releasing && !b.syncing) break;  // (one lock at a time makes the pages current)
      surface_changed_.wait_until(hold, next_check);
      if (std::chrono::steady_clock::now() >= next_check) {
        hold.unlock();
        const bool is_gone = peer_gone(fd);
        hold.lock();
        next_check = std::chrono::steady_clock::now() + kSurfacePeerCheck;
        if (is_gone) return kIOReturnAborted;
      }
    }
    SurfaceBlock& b = surfaces_[surface];
    ++surface_locks_;
    // Retiring a command can empty the queue of writes while its pixels still need downloading.
    // 只有没有待完成的写入、也没有要回读的像素，才可在持锁期间直接完成。
    const bool written = b.written;
    if (!written && b.writes.empty()) {
      if (!read_only) store64(region_ + b.offset + kSurfaceGenAt, ++b.cpu_gen);
      return kIOReturnSuccess;
    }
    b.syncing = true;
    // The writes named so far, each until its buffer is complete, retired, or its queue gone.
    const std::vector<std::pair<uint64_t, uint64_t>> writes = b.writes;
    const uint64_t serial = b.serial, offset = b.offset;
    b.written = false;
    hold.unlock();
    int32_t result = kIOReturnSuccess;
    if (!writes.empty()) {
      const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
      constexpr auto kQueuePeerCheck = std::chrono::milliseconds(100);
      auto next_qcheck = std::chrono::steady_clock::now() + kQueuePeerCheck;
      std::unique_lock<std::mutex> queues(lock_);
      while (result == kIOReturnSuccess &&
             std::any_of(writes.begin(), writes.end(), [&](const auto& w) { return still_runs(w.first, w.second); })) {
        const auto now = std::chrono::steady_clock::now();
        if (now >= deadline) {
          if (++surface_waits_out_ <= 8)
            say("surface %u: a CPU lock goes on with a command buffer that writes it not complete after 5 s",
                surface);
          break;
        }
        queues_changed_.wait_until(queues, std::min(deadline, next_qcheck));
        if (std::chrono::steady_clock::now() >= next_qcheck) {
          queues.unlock();
          const bool is_gone = peer_gone(fd);
          queues.lock();
          next_qcheck = std::chrono::steady_clock::now() + kQueuePeerCheck;
          if (is_gone) result = kIOReturnAborted;
        }
      }
    }
    if (written && result == kIOReturnSuccess) {
      RgfxSurfaceDownload download = {};
      download.header.type = RGFX_CMD_SURFACE_DOWNLOAD;
      download.block_offset = offset;
      std::vector<uint8_t> reply;
      result = post(bytes_of(download), RGFX_EVT_COMPLETE, &reply, nullptr, [&] { return peer_gone(fd); });
      if (result == kIOReturnSuccess && status_of(reply) != RGFX_STATUS_OK && ++surface_downloads_refused_ <= 8)
        say("surface %u: the device's copy was not written to its pages (status %u)", surface, status_of(reply));
    }
    hold.lock();
    auto it = surfaces_.find(surface);
    if (it != surfaces_.end() && it->second.serial == serial) {  // (not another block of the surface's since)
      SurfaceBlock& now = it->second;
      now.syncing = false;
      if (result == kIOReturnSuccess) {
        if (written) ++surface_downloads_;
        // The writes waited for are done with.
        now.writes.erase(std::remove_if(now.writes.begin(), now.writes.end(),
                                        [&](const auto& w) {
                                          return std::find(writes.begin(), writes.end(), w) != writes.end();
                                        }),
                         now.writes.end());
        if (now.writes.empty()) surfaces_with_writes_.erase(surface);
        if (!read_only) store64(region_ + now.offset + kSurfaceGenAt, ++now.cpu_gen);
      } else if (written) {
        now.written = true;
      }
    }
    surface_changed_.notify_all();
    return result;
  }

  // A surface is gone from every process: its memory is given out again once no block names
  // it. kIOReturnTimeout where one still does after a while (a holder that has not ended).
  int32_t surface_gone(int fd, uint32_t surface) {
    std::unique_lock<std::mutex> hold(surface_lock_);
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(3);
    constexpr auto kGonePeerCheck = std::chrono::milliseconds(100);
    auto next_check = std::chrono::steady_clock::now() + kGonePeerCheck;
    while (surfaces_.count(surface)) {
      if (std::chrono::steady_clock::now() >= deadline) return kIOReturnTimeout;
      surface_changed_.wait_until(hold, std::min(deadline, next_check));
      if (!surfaces_.count(surface)) break;
      if (std::chrono::steady_clock::now() >= next_check) {
        hold.unlock();
        const bool is_gone = peer_gone(fd);
        hold.lock();
        next_check = std::chrono::steady_clock::now() + kGonePeerCheck;
        if (is_gone) return kIOReturnAborted;
      }
    }
    return kIOReturnSuccess;
  }

  // ---- the display's events -------------------------------------------------------------------

  // The display's context and its listen queue, made at the first event a swap names
  // (display_lock_ held).
  bool display_start() {
    if (display_queue_) return true;
    if (display_failed_) return false;
    display_failed_ = true;
    uint64_t offset = 0;
    uint32_t context;
    {
      std::unique_lock<std::mutex> blocks(blocks_lock_);
      while (!take_block(kDisplayBlock, kPage, &offset)) {
        if (reclaiming_ == 0) {
          say("the display: no room for its queue's rings");
          return false;
        }
        blocks_changed_.wait(blocks);
      }
    }
    {
      std::lock_guard<std::mutex> hold(lock_);
      context = next_context_;
      next_context_ = next_context_ + 1 < kContextNumberLimit ? next_context_ + 1 : 1;
    }
    RgfxBlockGrant grant = {};
    grant.header.type = RGFX_CMD_BLOCK_GRANT;
    grant.context = context;
    grant.offset = offset;
    grant.size = kDisplayBlock;
    post(bytes_of(grant));
    RgfxQueueCreate open = {};
    open.header.type = RGFX_CMD_QUEUE_CREATE;
    open.obj_id = (static_cast<uint64_t>(context) << RGFX_CONTEXT_OBJ_ID_SHIFT) | 1;
    open.submit_offset = offset;
    open.complete_offset = offset + kDisplayBlock / 2;
    open.submit_data_size = kDisplayRing;
    open.complete_data_size = kDisplayRing;
    open.vector = RGFX_CONTROL_VECTOR;
    // Its ring is taken from before the device has the queue.
    display_consumed_ = load64(region_ + open.complete_offset + kConsumer);
    store32(region_ + open.complete_offset + kArmed, 1);
    display_complete_.store(open.complete_offset);
    std::vector<uint8_t> reply;
    post(bytes_of(open), RGFX_EVT_COMPLETE, &reply);
    if (status_of(reply) != RGFX_STATUS_OK) {
      say("the display: its queue's create was answered %u", status_of(reply));
      display_complete_.store(0);
      return false;
    }
    std::lock_guard<std::mutex> hold(lock_);
    display_context_ = context;
    display_queue_ = open.obj_id;
    display_failed_ = false;
    say("the display holds context %u", context);
    return true;
  }

  // The display's event of the port `name` names, made at the first ask: 0 where the port
  // names no event.
  uint64_t display_event(uint64_t name) {
    std::lock_guard<std::mutex> display(display_lock_);
    {
      std::lock_guard<std::mutex> hold(lock_);
      auto it = events_.find(name);
      if (it == events_.end() || !it->second.exported) return 0;
      if (it->second.display_obj) return it->second.display_obj;
    }
    if (!display_start()) return 0;
    const uint64_t obj = (static_cast<uint64_t>(display_context_) << RGFX_CONTEXT_OBJ_ID_SHIFT) | ++display_ids_;
    {
      // Known before the device has it, so no value of it comes unknown.
      std::lock_guard<std::mutex> hold(lock_);
      events_[name].display_obj = obj;
    }
    std::vector<uint8_t> reply;
    post(bytes_of(rgfxSharedEventImportMessage(obj, name, display_queue_)), RGFX_EVT_SHARED_EVENT_VALUE,
         &reply);
    RgfxSharedEventValue answer = {};
    if (reply.size() >= sizeof answer) memcpy(&answer, reply.data(), sizeof answer);
    std::lock_guard<std::mutex> hold(lock_);
    EventPort& e = events_[name];
    if (reply.size() < sizeof answer || answer.status != RGFX_STATUS_OK) {
      say("the display: no event of port %llu (status %u)", (unsigned long long)name, answer.status);
      e.display_obj = 0;
      return 0;
    }
    if (e.value < answer.value) e.value = answer.value;
    VERBOSE("the display: event %#llx of port %llu, at %llu", (unsigned long long)obj,
            (unsigned long long)name, (unsigned long long)answer.value);
    return obj;
  }

  int32_t display_wait(int fd, const PeerWatcher::Watch* peer, uint64_t name, uint64_t value,
                       uint64_t timeout_ms, uint64_t* now) {
    if (!display_event(name)) return kIOReturnNotReady;
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    constexpr auto kEventPeerCheck = std::chrono::milliseconds(200);
    auto next_check = std::chrono::steady_clock::now() + kEventPeerCheck;
    std::unique_lock<std::mutex> hold(lock_);
    for (;;) {
      auto it = events_.find(name);
      if (it == events_.end()) return kIOReturnAborted;
      const bool use_watch = peer && !peer->fallback.load(std::memory_order_acquire);
      if (use_watch && peer->gone.load(std::memory_order_acquire)) return kIOReturnAborted;
      *now = it->second.value;
      if (*now >= value) return kIOReturnSuccess;
      if (std::chrono::steady_clock::now() >= deadline) return kIOReturnTimeout;
      if (use_watch) {
        events_changed_.wait_until(hold, deadline);
      } else {
        events_changed_.wait_until(hold, std::min(deadline, next_check));
        if (std::chrono::steady_clock::now() >= next_check) {
          hold.unlock();
          const bool is_gone = peer_gone(fd);
          hold.lock();
          next_check = std::chrono::steady_clock::now() + kEventPeerCheck;
          if (is_gone) return kIOReturnAborted;
        }
      }
    }
  }

  int32_t display_signal(uint64_t name, uint64_t value) {
    const uint64_t obj = display_event(name);
    if (!obj) return kIOReturnNotReady;
    RgfxSharedEventSetValue set = {};
    set.header.type = RGFX_CMD_SHARED_EVENT_SET_VALUE;
    set.obj_id = obj;
    set.value = value;
    post(bytes_of(set));
    std::lock_guard<std::mutex> hold(lock_);
    auto it = events_.find(name);
    if (it != events_.end() && it->second.value < value) it->second.value = value;
    events_changed_.notify_all();
    return kIOReturnSuccess;
  }

  // A swap's surface to the screen: the device draws its own picture of the IOSurface into
  // the window (the image reader's), whose images go to the app. The device answers once it
  // shows it, which nothing here waits for; a surface it refused (it holds no texture of it:
  // one the CPU drew) is not asked for again until another was shown, and goes the caller's way.
  // Surface 0 is none: the display lets go of the one it showed.
  //
  // The library reports a window draw against the control-ring sequence number of the
  // source it read. A late notice belongs to that present even if the surface ID is reused.
  //
  // `since_ns`, where nonzero, is when the compositor gave the swap (CLOCK_MONOTONIC) and
  // `period_ns` the panel's refresh period: a present reports to the frame hint (frame_hint.hpp)
  // how long its frame took from there to the window's picture when it drew, or how long the
  // wait took to time out otherwise (which still reaches ADPF; only drawn frames enter the
  // swap-to-picture statistics).
  int32_t present(uint32_t surface, uint64_t* copied, uint64_t since_ns, uint64_t period_ns,
                  FrameTrace* frame = nullptr, bool sample = false) {
    *copied = 0;
    if (!display_out_) return kIOReturnUnsupported;
    if (surface == 0) {
      // None: the app's layer hides too, so the panel link's pictures show under it.
      display_out_->hide();
      present_none(nullptr, 0, frame);
      return kIOReturnSuccess;
    }
    if (!display_out_->showing()) {
      // Pace swaps only when the app reported no visible display surface, waking on resume or fallback.
      present_none("the app shows nothing", 0, frame);
      if (!display_out_->wait_until_showing(std::chrono::milliseconds(kHiddenPresentWaitMs)))
        return kIOReturnUnsupported;
      // Do not charge hidden-display pacing to the frame hint's swap-to-picture duration.
      since_ns = 0;
    }
    // Follow the physical display's live period when thermal or power caps slow it below the guest rate.
    if (period_ns) {
      const int64_t clamped = display_clamp_period_ns(static_cast<int64_t>(period_ns),
                                                      display_out_->display_period_ns());
      if (clamped > 0) period_ns = static_cast<uint64_t>(clamped);
    }
    const auto p_start = std::chrono::steady_clock::now();
    std::unique_lock<std::mutex> hold(present_lock_);
    PresentStage stage(frame);
    stage.locked();
    if (surface == refused_surface_) return kIOReturnUnsupported;
    // Before the device has the present: its frame may come to the image reader at once, and
    // while the layer is hidden that drops it.
    display_out_->note_presented();
    using Stage = b1p::FrameStage;
    const uint64_t post_begin = sample ? b1p::monotonic_us() : b1p::missing_time;
    const uint64_t seqno = stage.posted(post_present(surface));
    const uint64_t post_end = sample ? b1p::monotonic_us() : b1p::missing_time;
    auto pending = copies_.emplace(seqno, CopyState::kPending).first;
    // Serialized by present_lock_. A control-ring submission, before the copy acknowledgement.
    static bool submitted = false;
    if (!submitted && b1p::enabled()) {
      submitted = true;
      say("first_guest_display_post attempt=%s mono_us=%llu seq=%llu", g_attempt, (unsigned long long)b1p::monotonic_us(),
          (unsigned long long)seqno);
    }
    const auto p_cpu_end = std::chrono::steady_clock::now();
    copy_changed_.wait_for(hold, std::chrono::milliseconds(kPresentDrawnMs),
                           [&] { return pending->second != CopyState::kPending; });
    const CopyState state = pending->second;
    if (frame) {
      frame->mark(FrameTrace::Notified);
      frame->state = state == CopyState::kDrawn ? "drawn" : state == CopyState::kRefused ? "refused" : "pending";
    }
    copies_.erase(pending);
    if (state == CopyState::kRefused) return kIOReturnUnsupported;
    const bool drawn = state == CopyState::kDrawn;
    if (drawn) {
      *copied = 1;
      static bool acknowledged = false;
      if (!acknowledged && b1p::enabled()) {
        acknowledged = true;
        say("first_guest_display_copy attempt=%.48s mono_us=%llu seq=%llu",
            g_attempt, (unsigned long long)b1p::monotonic_us(), (unsigned long long)seqno);
      }
    } else if (++presents_not_drawn_ <= 10 || presents_not_drawn_ % 256 == 0)
      say("the display: no copy of surface %u's present after %d ms (%llu so far)", surface, kPresentDrawnMs,
          (unsigned long long)presents_not_drawn_.load());
    const auto p_gpu_end = std::chrono::steady_clock::now();
    const uint64_t ack_end = sample && drawn ? b1p::monotonic_us() : b1p::missing_time;
    const int64_t cpu_ns = std::chrono::duration_cast<std::chrono::nanoseconds>(p_cpu_end - p_start).count();
    const int64_t gpu_ns = std::chrono::duration_cast<std::chrono::nanoseconds>(p_gpu_end - p_cpu_end).count();
    const int64_t target_ns = display_out_->vsync_period_ns() > 0 ? display_out_->vsync_period_ns() : 16666666ll;
    hold.unlock();
    // Report ADPF work durations strictly outside present_lock_ to avoid lock contention with JNI/Binder.
    if (g_frame_hint) {
      g_gpu_adpf.register_current_thread();
      g_gpu_adpf.report_frame(cpu_ns, gpu_ns, target_ns);
      if (cpu_ns + gpu_ns > target_ns * 2)
        g_gpu_adpf.notify_spike(cpu_ns > target_ns, gpu_ns > target_ns);
    }
    b1p::display_frame_expected(Stage::gpu_control_post, sample);
    b1p::display_frame_expected(Stage::gpu_copy_ack, sample);
    if (sample) {
      b1p::display_frame_span(Stage::gpu_control_post, post_begin, post_end);
      b1p::display_frame_span(Stage::gpu_copy_ack, post_end, ack_end);
    }
    if (since_ns && period_ns && g_frame_hint) {
      struct timespec ts;
      clock_gettime(CLOCK_MONOTONIC, &ts);
      const uint64_t now = static_cast<uint64_t>(ts.tv_sec) * 1000000000ull + static_cast<uint64_t>(ts.tv_nsec);
      if (now > since_ns)
        frame_hint_.report(static_cast<int64_t>(now - since_ns), static_cast<int64_t>(period_ns),
                           drawn);
      // Pick up lazily spawned frame/vGPU threads (rvg-lane-*, rvg-ring0-*), repair affinity
      // drift after cpuset resets, and complete any deferred scan once the 500 ms cooldown elapses.
      static std::atomic<uint64_t> last_placement_ns{0};
      uint64_t prev = last_placement_ns.load(std::memory_order_relaxed);
      if (perf_.scan_due(now) ||
          (now - prev >= 2000000000ull &&
           last_placement_ns.compare_exchange_strong(prev, now, std::memory_order_relaxed)))
        perf_.apply_placement();
    }
    return kIOReturnSuccess;
  }

  // The display shows no surface, where it showed one. `why` for the log, null for none.
  bool present_none(const char* why, uint64_t releasing = 0, FrameTrace* frame = nullptr) {
    std::lock_guard<std::mutex> hold(present_lock_);
    PresentStage stage(frame);
    stage.locked();
    if (!shown_surface_) return false;
    // A release can wait on other GPU work. Clearing an unrelated surface
    // before its window copy would lose the last frame until the next swap.
    if (releasing && shown_block_ && releasing != shown_block_) return false;
    if (why) VERBOSE("the display lets go of surface %u: %s", shown_surface_, why);
    stage.posted(post_present(0));
    return true;
  }

  uint64_t post_present(uint32_t surface) {  // present_lock_ held
    struct {
      RgfxPresentSurface show;
      RgfxPresentSurfaceGen gen;
    } message = {};
    static_assert(offsetof(decltype(message), gen) == RGFX_PRESENT_SURFACE_GEN_OFFSET, "the generation follows");
    message.show.header.type = RGFX_CMD_PRESENT_SURFACE;
    message.show.iosurface_id = surface;
    message.show.transaction_id = ++present_ids_;
    // A surface in place is shown as of its CPU generation: the device reads its pages first
    // where a CPU wrote them since it last did.
    bool cached = false;
    shown_block_ = 0;
    if (surface) {
      std::lock_guard<std::mutex> hold(surface_lock_);
      auto it = surfaces_.find(surface);
      if (it != surfaces_.end() && !it->second.making && !it->second.releasing) {
        cached = true;
        shown_block_ = it->second.offset;
        message.gen.cpu_gen = it->second.cpu_gen;
      }
    }
    uint64_t seqno = 0;
    post(cached ? bytes_of(message) : bytes_of(message.show), 0, nullptr, &seqno, [] { return false; });
    presents_[seqno] = surface;
    shown_surface_ = surface;
    shown_seqno_ = seqno;
    return seqno;
  }

  // The control ring's answer `seqno`, where it is a present's (the service thread).
  bool present_answered(uint64_t seqno, uint32_t status) {
    std::lock_guard<std::mutex> hold(present_lock_);
    auto it = presents_.find(seqno);
    if (it == presents_.end()) return false;
    if (status == RGFX_STATUS_OK) {
      refused_surface_ = 0;
    } else {
      // A refused replacement leaves the previous surface on the display.
      if (seqno == shown_seqno_) shown_block_ = 0;
      refused_surface_ = it->second;
      if (auto pending = copies_.find(seqno); pending != copies_.end()) {
        pending->second = CopyState::kRefused;
        copy_changed_.notify_all();
      }
      if (++presents_refused_ <= 10 || presents_refused_ % 256 == 0)
        say("the display: the present of surface %u was answered %u (%u so far)", it->second, status,
            presents_refused_);
    }
    presents_.erase(it);
    return true;
  }

  // Whether a LIBRARY_FROM_REGION message is its library's last chunk, the one the device
  // answers.
  static bool last_library_chunk(const uint8_t* message, uint64_t size) {
    RgfxLibraryFromRegion chunk;
    if (size < sizeof chunk) return false;
    memcpy(&chunk, message, sizeof chunk);
    const uint64_t end = chunk.chunk_offset + chunk.byte_length;
    return end < chunk.chunk_offset || end >= chunk.total_length;
  }

  static bool send_packet(int fd, const gpulink::Reply& rp, const std::vector<uint8_t>& struct_out, int pass_fd) {
    iovec iov[2] = {{const_cast<gpulink::Reply*>(&rp), sizeof rp},
                    {const_cast<uint8_t*>(struct_out.data()), struct_out.size()}};
    msghdr msg = {};
    msg.msg_iov = iov;
    msg.msg_iovlen = struct_out.empty() ? 1 : 2;
    alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))] = {};
    if (pass_fd >= 0) {
      msg.msg_control = control;
      msg.msg_controllen = sizeof control;
      cmsghdr* cm = CMSG_FIRSTHDR(&msg);
      cm->cmsg_level = SOL_SOCKET;
      cm->cmsg_type = SCM_RIGHTS;
      cm->cmsg_len = CMSG_LEN(sizeof(int));
      memcpy(CMSG_DATA(cm), &pass_fd, sizeof(int));
    }
    ssize_t n;
    do n = sendmsg(fd, &msg, MSG_NOSIGNAL);
    while (n < 0 && errno == EINTR);
    return n == static_cast<ssize_t>(sizeof rp + struct_out.size());
  }

  RvgGraphicsDevice* device_ = nullptr;
  volatile uint8_t* region_ = nullptr;
  uint64_t size_ = 0;
  int region_fd_ = -1;
  uint64_t features_ = 0, taken_ = 0;
  uint32_t features_ext_ = 0;

  std::mutex irq_lock_;  // raised_
  std::condition_variable irq_changed_;
  uint64_t raised_ = 0;
  std::vector<uint8_t> posted_scratch_;  // reused by service_loop's note_posted()
  std::thread service_;
  uint64_t consumed_ = 0;  // the control completion ring's count (the service thread's)

  std::mutex post_lock_;  // the control ring's producer side
  std::mutex trace_lock_;  // --trace: the three below
  std::map<uint64_t, std::pair<uint32_t, uint32_t>> sizes_;           // a texture's width and height
  std::unordered_map<uint64_t, std::string> names_;  // a compute pipeline's function, by its object
  std::unordered_map<uint64_t, uint32_t> formats_;   // a texture's pixel format
  std::unordered_map<uint64_t, char> kinds_;         // how a texture was made (note_texture)
  std::unordered_map<uint64_t, uint64_t> where_;     // a heap's or a buffer's place in the region
  std::unordered_map<std::string, int> shown_;       // how often a kernel's uniforms were printed
  std::map<std::pair<uint64_t, uint64_t>, std::string> posted_text_;  // (queue, seqno): what a buffer holds
  uint64_t trace_base_ns_ = 0;
  // The batched submits this host offers the bundle (--no-batch: none), kRgfxKextFeature bits.
  const uint64_t batch_features_ = g_batch ? kRgfxKextFeatureSubmitBatch | kRgfxKextFeatureQueuePublish : 0;
  uint64_t produced_ = 0;
  uint64_t seqno_ = 0;

  // Reclaiming pages can take milliseconds. Keep it off the completion thread's lock_.
  // Take blocks_lock_ before lock_, and never wait for it while holding surface_lock_.
  std::mutex blocks_lock_;
  std::condition_variable blocks_changed_;
  uint32_t reclaiming_ = 0;  // detached blocks currently being zeroed off blocks_lock_
  std::map<uint64_t, uint64_t> free_;  // region offset -> bytes, no two adjacent

  void on_peer_gone(uint64_t watch_id) {
    std::lock_guard<std::mutex> hold(lock_);
    auto it = conn_clients_.find(watch_id);
    if (it != conn_clients_.end()) it->second->wakes_changed.notify_all();
    deferred_changed_.notify_all();
    events_changed_.notify_all();
  }

  std::mutex lock_;  // all below, and every Client
  std::unordered_map<uint64_t, Client*> conn_clients_;  // peer watch id -> attached client
  std::condition_variable queues_changed_;   // Queue completion / teardown (surface_lock)
  std::condition_variable events_changed_;   // events_ (display_wait)
  std::condition_variable deferred_changed_;
  std::map<uint64_t, Waiter> waiters_;
  DeferredAnswers deferred_answers_;
  std::unique_ptr<SharedPipelines> shared_pipelines_;
  // Pipeline creates the device refused, by pipeline_refusal_key below: the reflection reply
  // bytes plus insertion time, replayed with a fresh seqno and current obj_id until
  // kRefusalCacheTtl elapses (so transient refusals such as sampler-index exhaustion recover).
  struct RefusedPipeline {
    std::vector<uint8_t> reply;
    std::chrono::steady_clock::time_point at;
  };
  static constexpr auto kRefusalCacheTtl = std::chrono::seconds(30);
  std::unordered_map<uint64_t, RefusedPipeline> refused_pipelines_;
  std::map<uint64_t, std::shared_ptr<Client>> clients_;
  uint64_t client_ids_ = 0;
  RgfxContextSlots slots_ = kRgfxContextSlotsEmpty;
  uint32_t context_units_ = kRgfxContextOldSpanUnits;
  uint32_t next_context_ = 1;
  const void* id_owners_[RGFX_RESOURCE_ID_SMALL_CHUNKS] = {};
  std::map<uint64_t, EventPort> events_;  // the shared events' ports, by name
  uint64_t event_names_ = 0;              // the last name given
  uint32_t display_context_ = 0;
  uint64_t display_queue_ = 0;  // its listen queue's id, 0 before the display's start

  std::mutex display_lock_;  // the display's start, its events' making, and a port's end
  bool display_failed_ = false;
  uint64_t display_ids_ = 1;  // the last id given in its context; 1 is its queue
  std::atomic<uint64_t> display_complete_{0};  // its completion ring's offset, 0 for none
  uint64_t display_consumed_ = 0;              // the service thread's count of that ring

  int ram_fd_ = -1;        // the surface RAM's file
  uint64_t ram_size_ = 0;  // its bytes, 0 for none
  bool surfaces_in_place_ = false;
  std::mutex surface_lock_;  // all below; before lock_, and held over no wait for the device
  std::condition_variable surface_changed_;
  size_t surface_retire_waiters_ = 0;  // under surface_lock_
  std::map<uint32_t, SurfaceBlock> surfaces_;  // by IOSurfaceID
  std::unordered_set<uint32_t> surfaces_with_writes_;  // active IOSurfaceIDs with non-empty writes
  std::unordered_map<uint64_t, uint32_t> surface_by_offset_;  // block offset -> IOSurfaceID for O(1) release
  uint64_t surface_serials_ = 0;
  uint64_t surface_locks_ = 0, surface_downloads_ = 0;
  uint32_t surfaces_refused_ = 0, surface_downloads_refused_ = 0, surface_waits_out_ = 0;

  DisplayOut* display_out_ = nullptr;  // --display: where presented surfaces go
  static constexpr uint32_t kPresentCopied = 0x49444350;  // IDCP, CompleteAnswer::android_copy_notice
  static constexpr int kPresentDrawnMs = 250;  // how long a present waits for its picture
  static constexpr int kHiddenPresentWaitMs = 500;  // paces backgrounded-app presents to ~2 Hz while keeping panel-link fallback alive
  std::atomic<uint64_t> presents_not_drawn_{0};
  FrameHint frame_hint_{say};  // the host's part of each frame, for Android's performance hints
  enum class CopyState : uint8_t { kPending, kDrawn, kRefused };
  std::mutex present_lock_;  // all below; held over a present's post, and under no other lock
  std::condition_variable copy_changed_;
  std::map<uint64_t, CopyState> copies_;  // one entry per caller waiting for its own draw
  uint32_t present_ids_ = 0;
  std::map<uint64_t, uint32_t> presents_;  // the presents not yet answered: seqno -> surface
  uint32_t refused_surface_ = 0;
  uint32_t shown_surface_ = 0;  // the last asked for, 0 for none
  uint64_t shown_seqno_ = 0;
  uint64_t shown_block_ = 0;    // its in-place block's offset, 0 if unknown
  uint32_t presents_refused_ = 0;

  std::mutex size_cache_lock_;
  std::unordered_map<SizeDescKey, RgfxSizeAndAlign, SizeDescHash> size_cache_cur_, size_cache_prev_;
  GpuPerf perf_{say};
  PeerWatcher peers_;
};

// Background idle PSO & shader-cache pre-warm worker.
// Runs at nice +10 on efficiency cores after a 3-second post-listen settle window,
// skipping quarantined hashes from warm-bad.txt, yielding immediately to foreground GPU work,
// and pausing cleanly when Android thermal status reaches Moderate (>= 2).
void run_idle_pso_prewarm(std::string cache_dir) {
  apply_efficiency_core_affinity();
  for (int i = 0; i < 30; ++i) {
    if (g_stopping.load(std::memory_order_acquire)) return;
    std::this_thread::sleep_for(std::chrono::milliseconds(100));
  }
  if (g_live_thermal_status.load(std::memory_order_acquire) >= 2) {
    write_prewarm_status_json(cache_dir, 0, 0, true, false);
    say("idle-pso-prewarm: paused_thermal=1 before start");
    return;
  }

  std::unordered_set<std::string> bad_hashes;
  if (FILE* f = fopen((cache_dir + "/warm-bad.txt").c_str(), "r")) {
    char line[256];
    while (fgets(line, sizeof line, f)) {
      std::string s(line);
      trim_line(s);
      if (!s.empty()) bad_hashes.insert(std::move(s));
    }
    fclose(f);
  }

  std::vector<std::string> hot_hashes;
  std::unordered_set<std::string> seen_hashes;
  if (FILE* f = fopen((cache_dir + "/drawn-pipelines.txt").c_str(), "r")) {
    char line[256];
    while (fgets(line, sizeof line, f) && hot_hashes.size() < 512) {
      std::string s(line);
      trim_line(s);
      if (s.empty()) continue;
      if (seen_hashes.insert(s).second) hot_hashes.push_back(std::move(s));
    }
    fclose(f);
  }

  using PrewarmHashFn = int (*)(const char*);
  auto prewarm_hash_fn =
      reinterpret_cast<PrewarmHashFn>(dlsym(RTLD_DEFAULT, "rvg_prewarm_pipeline_hash"));

  std::vector<std::string> blob_files;
  collect_blob_files(cache_dir, blob_files, 0);

  uint64_t warmed = 0;
  uint64_t skipped_bad = 0;
  bool paused_thermal = false;

  auto wait_for_idle_slot = [&]() -> bool {
    for (;;) {
      if (g_stopping.load(std::memory_order_acquire)) return false;
      if (g_live_thermal_status.load(std::memory_order_acquire) >= 2) {
        paused_thermal = true;
        return false;
      }
      const bool fg_busy = g_fg_active_calls.load(std::memory_order_acquire) > 0;
      const int64_t since_fg = monotonic_now_ns() - g_last_fg_ns.load(std::memory_order_acquire);
      if (!fg_busy && since_fg >= 500000000ll) return true;
      std::this_thread::sleep_for(std::chrono::milliseconds(50));
    }
  };

  for (const std::string& h : hot_hashes) {
    if (bad_hashes.count(h)) {
      ++skipped_bad;
      continue;
    }
    if (!wait_for_idle_slot()) break;
    if (prewarm_hash_fn) {
      if (prewarm_hash_fn(h.c_str()) == 0) {
        ++warmed;
        g_prewarmed_psos.fetch_add(1, std::memory_order_relaxed);
      }
    } else {
      // Driver does not export direct pipeline pre-compile hook: warm matching cache blob page-cache.
      bool found_blob = false;
      for (const std::string& bf : blob_files) {
        if (bf.find(h) != std::string::npos) {
          int fd = open(bf.c_str(), O_RDONLY | O_CLOEXEC);
          if (fd >= 0) {
            (void)posix_fadvise(fd, 0, 0, POSIX_FADV_WILLNEED);
            close(fd);
            found_blob = true;
            break;
          }
        }
      }
      if (found_blob) {
        ++warmed;
        g_prewarmed_psos.fetch_add(1, std::memory_order_relaxed);
      }
    }
  }

  // Also stage remaining SPIR-V/PSO cache blobs into Linux page cache (up to 64 MiB cap)
  // so the first draw call in newly launched apps hits warm RAM instead of flash I/O.
  uint64_t fadvise_bytes = 0;
  constexpr uint64_t kMaxPrewarmBytes = 64ull << 20;
  for (const std::string& bf : blob_files) {
    if (fadvise_bytes >= kMaxPrewarmBytes) break;
    if (!wait_for_idle_slot()) break;
    int fd = open(bf.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) continue;
    struct stat st {};
    if (fstat(fd, &st) == 0 && st.st_size > 0) {
      const uint64_t len = static_cast<uint64_t>(st.st_size);
      if (fadvise_bytes + len <= kMaxPrewarmBytes) {
        (void)posix_fadvise(fd, 0, static_cast<off_t>(len), POSIX_FADV_WILLNEED);
        fadvise_bytes += len;
        if (!prewarm_hash_fn && hot_hashes.empty()) {
          ++warmed;
          g_prewarmed_psos.fetch_add(1, std::memory_order_relaxed);
        }
      }
    }
    close(fd);
  }

  const bool done = !paused_thermal && !g_stopping.load(std::memory_order_acquire);
  write_prewarm_status_json(cache_dir, warmed, skipped_bad, paused_thermal, done);
  say("idle-pso-prewarm: warmed=%llu skipped_bad=%llu blobs_staged_kib=%llu paused_thermal=%d",
      static_cast<unsigned long long>(warmed), static_cast<unsigned long long>(skipped_bad),
      static_cast<unsigned long long>(fadvise_bytes >> 10), paused_thermal ? 1 : 0);
}

}  // namespace

// SIGTERM (Android's Process.destroy, a script's kill) ends the host after a quiesce, so the
// library's caches are written once more (the pipeline cache keeps what this run compiled: a
// driver whose compiles are slow, PowerVR's, otherwise compiles them again at every boot). A
// thread of its own waits for the signal, blocked everywhere else before any thread starts:
// the quiesce is not a call for a signal handler. The same waiter handles SIGUSR1 and SIGUSR2.
//
// Before the host has started (its device made, `started`), a SIGTERM ends it at once, as the
// signal's default action did: the app sends one where the host has not answered in time (Gpu's
// start and probe), and a quiesce then could wait on a device creation that does not end.
static std::atomic<bool> started{false};
static std::atomic<Host*> g_signal_host{nullptr};

// Single unified signal waiter thread for SIGTERM, SIGINT, SIGUSR1, and SIGUSR2.
// Avoids competing sigwait() threads on SIGTERM while preserving immediate exit before
// device creation and graceful pipeline-cache flush once running.
static void start_signal_thread() {
  sigset_t set;
  sigemptyset(&set);
  sigaddset(&set, SIGTERM);
  sigaddset(&set, SIGINT);
  sigaddset(&set, SIGUSR1);
  sigaddset(&set, SIGUSR2);
  pthread_sigmask(SIG_BLOCK, &set, nullptr);
  std::thread([set] {
    for (int sig = 0;;) {
      if (sigwait(&set, &sig) != 0) continue;
      if (sig == SIGTERM || sig == SIGINT) {
        if (!started.load(std::memory_order_acquire)) {
          fprintf(stderr, "gpu-host: signal %d before the host started: exiting\n", sig);
          _exit(terminal("sigterm_before_start", 0));
        }
        fprintf(stderr, "gpu-host: signal %d: quiescing, then exiting\n", sig);
        Host::shutdown_gracefully(2500);
      } else if (sig == SIGUSR2) {
        threads::dump_all();
      } else if (sig == SIGUSR1) {
        if (Host* h = g_signal_host.load(std::memory_order_acquire)) {
          h->dump();
        }
      }
    }
  }).detach();
}

// --driver DIR: Vulkan through the driver in DIR (libvulkan_freedreno.so, Mesa's Turnip) in
// place of the device's own, where that is below metal2vulkan's floor. libidroid_vulkan.so
// beside this program (vulkan_shim.c) is then the Vulkan loader the library opens: its soname is
// libvulkan.so.1, the first name metal2vulkan's runtime opens, so loaded here first it is the
// one the library finds; it opens the system's loader through libadrenotools, which has that
// loader take the driver in DIR. The library's compile helpers, processes of their own that
// open a device too, preload it (LD_PRELOAD), so they compile with the same driver.
//
// --adapt: the same shim, with or without --driver, answering through its Vulkan 1.3 adapter
// (vulkan_adapt.c): a 1.1 or 1.2 driver (Mali-G78's r38p0 on the Exynos 2100, 1.1) is shown
// to the runtime as a 1.3 driver, with what 1.3 made core done through its extensions or by the
// adapter.
static bool use_driver(const char* dir, bool adapt) {
  char exe[4096];
  ssize_t n = readlink("/proc/self/exe", exe, sizeof exe - 1);
  if (n <= 0) return false;
  exe[n] = 0;
  const char* slash = strrchr(exe, '/');
  if (!slash) return false;
  std::string here(exe, slash - exe + 1);
  std::string shim = here + "libidroid_vulkan.so";
  std::string driver(dir ? dir : "");
  if (dir) {
    if (driver.empty() || driver.back() != '/') driver += '/';
    setenv("IDROID_VULKAN_DRIVER_DIR", driver.c_str(), 1);
    setenv("IDROID_VULKAN_HOOK_DIR", here.c_str(), 1);
  }
  if (adapt) setenv("IDROID_VULKAN_ADAPT", "1", 1);
  setenv("LD_PRELOAD", shim.c_str(), 1);
  if (!dlopen(shim.c_str(), RTLD_NOW | RTLD_GLOBAL)) {
    fprintf(stderr, "gpu-host: %s: %s\n", dir ? "--driver" : "--adapt", dlerror());
    return false;
  }
  if (dir) fprintf(stderr, "gpu-host: Vulkan through the driver in %s\n", driver.c_str());
  if (adapt) fprintf(stderr, "gpu-host: Vulkan through the 1.3 adapter\n");
  return true;
}

// Standalone native processes do not inherit Zygote's Binder thread pool, so Android's
// BackendUnifiedServiceManager refuses to cache AIDL proxies (SurfaceFlinger, IAllocator,
// vendor perf/QSPM HALs) and linkToDeath cannot deliver notifications. Keep the handle
// open because the spawned binder threads run for the lifetime of this process.
static void start_binder_pool() {
  void* lib = dlopen("libbinder_ndk.so", RTLD_LAZY);
  if (!lib) return;
  auto set_max = reinterpret_cast<bool (*)(uint32_t)>(
      dlsym(lib, "ABinderProcess_setThreadPoolMaxThreadCount"));
  auto start = reinterpret_cast<void (*)()>(dlsym(lib, "ABinderProcess_startThreadPool"));
  if (set_max) set_max(2);
  if (start) start();
}

int main(int argc, char** argv) {
  if (const char* attempt = getenv("IDROID_B1P_ATTEMPT")) {
    snprintf(g_attempt, sizeof g_attempt, "%.48s", attempt);
    say("attempt=%s", g_attempt);
  }
  say("starting pid=%ld", (long)getpid());
  start_signal_thread();
  b1p_attach_from_env(0, 0);
  b1p::init_display_frames();
  const char* relay = nullptr;
  const char* shaders_dir = nullptr;
  const char* cache_dir = nullptr;
  const char* vulkan_driver = nullptr;
  const char* driver = nullptr;
  const char* path = nullptr;
  bool adapt = false;
  uint32_t mode_width = 1170, mode_height = 2532;
  uint64_t surface_ram_mib = 1024;
  bool surface_ram_explicit = false;
  bool profile_auto = true;
  bool afbc_enabled = true;
  bool hw_video_enabled = true;
  bool bad_args = false;
  // Order-independent option parser: options may appear before or after positional SOCKET.
  for (int arg = 1; arg < argc; arg++) {
    const char* a = argv[arg];
    if (a[0] != '-') {
      if (path != nullptr) {
        fprintf(stderr, "gpu-host: unexpected extra positional argument '%s'\n", a);
        bad_args = true;
        break;
      }
      path = a;
      continue;
    }
    if (!strcmp(a, "-v")) {
      g_verbose = true;
    } else if (!strcmp(a, "--display") && arg + 1 < argc) {
      relay = argv[++arg];
    } else if (!strcmp(a, "--mode") && arg + 1 < argc &&
               sscanf(argv[arg + 1], "%ux%u", &mode_width, &mode_height) == 2) {
      arg++;
    } else if (!strcmp(a, "--surface-ram") && arg + 1 < argc) {
      surface_ram_mib = strtoull(argv[++arg], nullptr, 0);
      surface_ram_explicit = true;
    } else if (!strcmp(a, "--trace")) {
      g_trace = g_verbose = true;
    } else if (!strcmp(a, "--trace-draws")) {
      g_trace_draws = g_trace = g_verbose = true;
    } else if (!strcmp(a, "--trace-frames")) {
      g_trace_frames = true;
    } else if (!strcmp(a, "--env") && arg + 1 < argc) {
      // NAME=VALUE, set before the library is loaded: its own switches, for a boot's own run.
      char* pair = strdup(argv[++arg]);
      char* value = strchr(pair, '=');
      if (!value) {
        fprintf(stderr, "gpu-host: --env takes NAME=VALUE\n");
        free(pair);
        return terminal("invalid_env_argument", 2);
      }
      *value = 0;
      setenv(pair, value + 1, 1);
      free(pair);
    } else if (!strcmp(a, "--driver") && arg + 1 < argc) {
      driver = argv[++arg];
    } else if (!strcmp(a, "--adapt")) {
      adapt = true;
    } else if (!strcmp(a, "--no-batch")) {
      g_batch = false;
    } else if (!strcmp(a, "--affinity") && arg + 1 < argc) {
      g_affinity_auto = strcmp(argv[++arg], "auto") == 0;
    } else if (!strcmp(a, "--probe-bench")) {
      g_probe_bench = true;
    } else if (!strcmp(a, "--profile") && arg + 1 < argc) {
      profile_auto = strcmp(argv[++arg], "off") != 0;
    } else if (!strcmp(a, "--afbc") && arg + 1 < argc) {
      afbc_enabled = strcmp(argv[++arg], "0") != 0;
    } else if (!strcmp(a, "--hw-video") && arg + 1 < argc) {
      hw_video_enabled = strcmp(argv[++arg], "0") != 0;
    } else if (!strcmp(a, "--vulkan-driver") && arg + 1 < argc) {
      vulkan_driver = argv[++arg];
    } else if (!strcmp(a, "--shaders-dir") && arg + 1 < argc) {
      shaders_dir = argv[++arg];
    } else if (!strcmp(a, "--cache-dir") && arg + 1 < argc) {
      cache_dir = argv[++arg];
    } else if (!strcmp(a, "--prewarm-pso") && arg + 1 < argc) {
      g_prewarm_pso = strcmp(argv[++arg], "0") != 0;
    } else if (!strcmp(a, "--no-frame-hint")) {
      g_frame_hint = false;
    } else {
      fprintf(stderr, "gpu-host: unknown or incomplete option '%s'\n", a);
      bad_args = true;
      break;
    }
  }
  if (bad_args || path == nullptr) {
    fprintf(stderr,
            "gpu-host: usage: gpu-host [-v] [--trace|--trace-draws] [--trace-frames] [--display RELAY [--mode WxH]] [--surface-ram MiB] [--affinity auto] [--probe-bench] [--profile auto|off] [--afbc 0|1] [--hw-video 0|1] [--vulkan-driver PATH] [--shaders-dir DIR] [--cache-dir DIR] [--prewarm-pso 0|1] [--no-batch] [--no-frame-hint] [--driver DIR] [--adapt] SOCKET\n"
            "  SOCKET           \"@name\" is a socket in the abstract namespace\n"
            "  --surface-ram N  the IOSurfaces' memory, which the GPU uses in place: N MiB (1024; 0: none,\n"
            "                   every surface is copied)\n"
            "  --affinity auto  pin gpu-host ring/service threads to high-capacity big cores on big.LITTLE SoCs\n"
            "  --probe-bench    emit startup device-create latency telemetry for auto-benchmarking\n"
            "  --profile auto   probe Vulkan/RAM/CPU/Storage and auto-export DeviceProfile defaults\n"
            "  --afbc 0|1       enable AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT for Arm AFBC zero-copy\n"
            "  --hw-video 0|1   enable AMediaCodec zero-copy H.264/H.265 8-bit NV12 hardware video decode\n"
            "  --vulkan-driver P optional custom Vulkan ICD .so path (Turnip/PanVK; falls back to stock)\n"
            "  --shaders-dir D  directory of surgical SPIR-V replacement shaders (IDROID_SHADERS_DIR)\n"
            "  --cache-dir D    root directory for decoupled SPIR-V & atomic VkPipelineCache persistence\n"
            "  --prewarm-pso 0|1 background idle Vulkan PSO & shader blob pre-warming (default: 1)\n"
            "  --trace          -v, and a line for each command buffer the GPU completed: when it ran, how\n"
            "                   long, its encoders, each render pass's first colour, load, store and draws\n"
            "  --trace-draws    --trace, and in each render pass the fragment function of every pipeline\n"
            "                   it sets, with the draws made with it, its scissors and its fragment\n"
            "                   textures; every texture with the low bits of its object\n"
            "  --trace-frames   display request stages in monotonic ns, including failed copies\n"
            "  --env NAME=VALUE the environment variable, set before the library is loaded\n"
            "  --no-batch       the bundle's creates and destroys one a call, not held and sent together\n"
            "  --no-frame-hint  no performance hint session of this process's threads, which each frame's\n"
            "                   time from its swap to the window's picture is reported to (frame_hint.hpp)\n"
            "  --driver DIR     Vulkan through the driver in DIR (libvulkan_freedreno.so) in place of the\n"
            "                   device's own, by libidroid_vulkan.so beside this program\n"
            "  --adapt          show Vulkan 1.1 and 1.2 drivers to the runtime as 1.3\n"
            "  --display RELAY  the panel's pictures go to the app as the GPU's buffers; RELAY is the\n"
            "                   command that runs the display link's relay as the app's user\n");
    return terminal("invalid_arguments", 2);
  }
  // Shader OFF is a hard disable: --shaders-dir must not override an explicit
  // IDROID_SHADER_REPLACE=0 / IDROID_SHADERS_DIR=0 (shader_dir.h). The effective
  // state is written back so every downstream resolver sees the same answer.
  const ShaderDirDecision shader_dir = shader_dir_decide(getenv("IDROID_SHADER_REPLACE"),
                                                         getenv("IDROID_SHADERS_DIR"), shaders_dir);
  if (shader_dir.dir_enabled) {
    setenv("IDROID_SHADERS_DIR", shader_dir.dir, 1);
  } else {
    setenv("IDROID_SHADERS_DIR", "0", 1);
  }
  {
    struct stat st {};
    const int dir_present =
        shader_dir.dir_enabled && stat(shader_dir.dir, &st) == 0 && S_ISDIR(st.st_mode);
    // No caller of the replacement resolvers exists in the applied patch series
    // (metal2vulkan shader_replace.rs / reims-vgpu shader_override.rs are
    // definitions only), so calls and hits are provably zero until one is wired;
    // a zero here must not be read as "replacement ran and missed".
    say("admission shader_replace_requested=%d shader_dir_enabled=%d shader_dir_present=%d "
        "shader_dir_source=%s shader_resolver_state=not_wired shader_resolver_calls=0 "
        "shader_replace_hits=0 shader_replace_failures=0",
        shader_dir.replace_requested, shader_dir.dir_enabled, dir_present, shader_dir.source);
  }
  if (cache_dir && cache_dir[0]) setenv("IDROID_SHADER_CACHE_DIR", cache_dir, 1);
  setenv("IDROID_HW_VIDEO_DECODE", hw_video_enabled ? "1" : "0", 1);
  setenv("IDROID_IDLE_PSO_PREWARM", g_prewarm_pso ? "1" : "0", 1);

  const auto driver_begin = stage_begin("driver_selection");
  static idroid::driver::DriverLoadResult g_vulkan_driver =
      idroid::driver::init_vulkan_driver(vulkan_driver);
  stage_end("driver_selection", driver_begin,
            g_vulkan_driver.used_fallback ? "fallback" : idroid::driver::mode_name(g_vulkan_driver.mode));
  // The shim loads for a bundled driver, the adapter, or both (use_driver below).
  // Adapter requested/loaded do not prove it is active: a Vulkan 1.3 driver is left alone.
  say("admission loader=%s loader_requested=%s fallback=%d fallback_reason=%s "
      "shim_requested=%d adapter_requested=%d "
      "shim_loaded=%s adapter_loaded=%s adapter_active=%s profile=%s",
      idroid::driver::mode_name(g_vulkan_driver.mode),
      g_vulkan_driver.requested_category.c_str(), g_vulkan_driver.used_fallback,
      g_vulkan_driver.fallback_reason.empty() ? "none" : g_vulkan_driver.fallback_reason.c_str(),
      (driver != nullptr || adapt), adapt,
      (driver != nullptr || adapt) ? "pending" : "0", adapt ? "pending" : "0",
      adapt ? "unknown" : "0", profile_auto ? "auto" : "off");
  say("vulkan-driver: mode=%s name=\"%s\" fallback=%d (%s)",
      idroid::driver::mode_name(g_vulkan_driver.mode), g_vulkan_driver.driver_name.c_str(),
      g_vulkan_driver.used_fallback ? 1 : 0, g_vulkan_driver.detail.c_str());

  const auto decoder_begin = stage_begin("decoder_init");
  const idroid::video::HardwareVideoCaps hw_video_caps =
      idroid::video::probe_hardware_decoders(hw_video_enabled);
  const bool hardware_decoder = hw_video_caps.h264_hw || hw_video_caps.hevc_hw;
  stage_end("decoder_init", decoder_begin,
            !hw_video_caps.enabled ? "disabled" : hardware_decoder ? "hardware_available" : "cpu_fallback");
  say("hw-video: enabled=%d mediandk=%d h264=%d(%s) hevc=%d(%s) (%s)",
      hw_video_caps.enabled ? 1 : 0, hw_video_caps.mediandk_available ? 1 : 0,
      hw_video_caps.h264_hw ? 1 : 0,
      hw_video_caps.h264_decoder.empty() ? "-" : hw_video_caps.h264_decoder.c_str(),
      hw_video_caps.hevc_hw ? 1 : 0,
      hw_video_caps.hevc_decoder.empty() ? "-" : hw_video_caps.hevc_decoder.c_str(),
      hw_video_caps.detail.c_str());

  if (profile_auto) {
    // The profile combines a Vulkan probe with RAM, CPU, and storage detection.
    const auto profile_begin = stage_begin("device_profile_detection");
    idroid::profile::DeviceProfile detected = idroid::profile::DeviceProfile::detect_current(cache_dir);
    stage_end("device_profile_detection", profile_begin,
              detected.vulkan.probed ? "vulkan_probed" : "vulkan_unavailable");
    detected.custom_driver_mode = idroid::driver::mode_name(g_vulkan_driver.mode);
    detected.custom_driver_name = g_vulkan_driver.driver_name;
    detected.hw_video_enabled = hw_video_caps.enabled;
    detected.hw_video_h264 = hw_video_caps.h264_hw;
    detected.hw_video_hevc = hw_video_caps.hevc_hw;
    detected.export_env();
    // This is the profile's first physical device, before any --driver shim.
    const auto& vk = detected.vulkan;
    say("admission profile_probed=%d core_queried=%d reason=%.150s", vk.probed,
        vk.core_features_queried, detected.reason.c_str());
    if (vk.probed) {
      // Raw properties of the first device on the system loader, before the
      // shim. The translator's probe[device]/probe[accept] lines are the
      // effective-device evidence; the two may legitimately disagree.
      say("admission source=profile tier=%u vendor=%x device=%x driver_version=%u api=%u "
          "api_decoded=%u.%u.%u devices=%u selected_index=0 name=%.96s",
          static_cast<unsigned>(detected.gpu_tier), vk.vendor_id, vk.device_id, vk.driver_version,
          vk.api_version, (vk.api_version >> 22) & 0x7f, (vk.api_version >> 12) & 0x3ff,
          vk.api_version & 0xfff, vk.device_count, vk.device_name.c_str());
      if (vk.driver_properties_queried)
        say("admission source=profile driver_id=%u driver_name=%.96s queues_graphics=%u "
            "queues_compute=%u queue_families=%u",
            vk.driver_id, vk.driver_name.c_str(), vk.graphics_queues, vk.compute_queues,
            vk.queue_families);
      if (vk.core_features_queried) say("admission source=profile shaderInt64=%d", vk.shader_int64);
      if (vk.extended_features_queried)
        say("admission source=profile_estimate bufferDeviceAddress=%d timelineSemaphore=%d "
            "synchronization2=%d dynamicRendering=%d descriptorIndexing=%d shaderOutputLayer=%d "
            "nullDescriptor=%d feedbackLoop=%d tileImageExtension=%d rasterOrder=%d logicOp=%d "
            "dualSrcBlend=%d",
            vk.buffer_device_address, vk.timeline_semaphore, vk.synchronization2,
            vk.dynamic_rendering, vk.descriptor_indexing, vk.shader_output_layer,
            vk.null_descriptor, vk.attachment_feedback_loop_layout, vk.tile_image_extension,
            vk.rasterization_order_attachment_access, vk.logic_op, vk.dual_src_blend);
    }
    g_wait_spin_us = detected.wait_spin_us;
    if (!surface_ram_explicit && detected.recommended_surface_ram_mib > 0) {
      surface_ram_mib = detected.recommended_surface_ram_mib;
    }
    if (cache_dir && cache_dir[0]) {
      std::string json_path = std::string(cache_dir) + "/device-profile.json";
      (void)detected.write_json(json_path.c_str());
    }
    say("device-profile: %s", detected.describe().c_str());
  } else {
    say("stage name=device_profile_detection coverage=not_exercised reason=profile_off");
  }
  if (const char* env_spin = getenv("IDROID_WAIT_SPIN_US")) {
    const long v = strtol(env_spin, nullptr, 10);
    if (v >= 0 && v <= 200) g_wait_spin_us = static_cast<uint32_t>(v);
  }
  apply_big_core_affinity();
  if (g_frame_hint) g_gpu_adpf.register_current_thread();
  if (driver || adapt) {
    const auto shim_begin = stage_begin("driver_shim_load");
    const bool loaded = use_driver(driver, adapt);
    stage_end("driver_shim_load", shim_begin, loaded ? "ok" : "failed");
    say("admission shim_requested=1 shim_loaded=%d adapter_requested=%d adapter_loaded=%d "
        "adapter_active=%s",
        loaded, adapt, (loaded && adapt), (loaded && adapt) ? "unknown" : "0");
    if (!loaded) return terminal("driver_shim_failed", 1);
  }
  signal(SIGPIPE, SIG_IGN);
  sockaddr_un addr = {};
  addr.sun_family = AF_UNIX;
  const size_t len = strlen(path);
  if (len == 0 || len >= sizeof addr.sun_path) {
    say("a socket name of %zu bytes", len);
    return terminal("invalid_socket_name", 2);
  }
  memcpy(addr.sun_path, path, len);
  socklen_t addr_len = static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + len);
  if (path[0] == '@')
    addr.sun_path[0] = 0;
  else
    unlink(path);
  int listener = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
  if (listener < 0 || bind(listener, reinterpret_cast<sockaddr*>(&addr), addr_len) != 0 ||
      listen(listener, 64) != 0) {
    say("cannot listen on %s: %s", path, strerror(errno));
    return terminal("listen_failed", 1);
  }
  threads::install();
  start_binder_pool();
  static Host host;
  static DisplayOut display(say);
  display.set_pressure_callback([](uint32_t thermal, uint32_t trim, uint32_t glass_permille, uint32_t hz) {
    g_live_thermal_status.store(thermal, std::memory_order_release);
    if (glass_permille >= 250 && glass_permille <= 1000) {
      g_live_glass_permille.store(glass_permille, std::memory_order_release);
      using SetGlassFn = void (*)(uint32_t);
      static auto set_glass = reinterpret_cast<SetGlassFn>(dlsym(RTLD_DEFAULT, "rvg_set_liquid_glass_scale"));
      if (set_glass) set_glass(glass_permille);
    }
    if (trim >= 10) {
      if (Host* h = g_signal_host.load(std::memory_order_acquire)) {
        h->reclaim_free_blocks();
      }
    }
    say("pressure-update: thermal=%u trim=%u glass=%.2fx glass_scale_effective_permille=%u "
        "glass_hook=%s target_hz=%u (keeping GPU active)",
        thermal, trim, static_cast<double>(glass_permille) / 1000.0,
        g_live_glass_permille.load(std::memory_order_acquire),
        dlsym(RTLD_DEFAULT, "rvg_set_liquid_glass_scale") ? "present" : "absent", hz);
  });
  if (relay && !display.start(mode_width, mode_height, relay, afbc_enabled)) relay = nullptr;
  auto setting = [](const char* key) {
    const char* value = getenv(key);
    return value ? value : "unset";
  };
  say("admission surface_mib=%llu relay=%d prewarm=%d afbc=%d spin_us=%u "
      "env_scale=%.12s adaptive=%.5s replacement=%.5s attachment=%.24s small=%.5s tiered=%.5s",
      (unsigned long long)surface_ram_mib, relay != nullptr, g_prewarm_pso, afbc_enabled, g_wait_spin_us,
      setting("IDROID_LIQUID_GLASS_SCALE"), setting("IDROID_LIQUID_GLASS_ADAPTIVE"), setting("IDROID_SHADER_REPLACE"),
      setting("IDROID_ATTACHMENT_READ_MODE"), setting("M2V_SMALL_FLOOR"), setting("M2V_TIERED_FLOOR"));
  say("admission shader_dir_enabled=%d glass_scale_requested=%.12s glass_hook_symbol=%s kawase=%.5s "
      "transient_blur=%.5s fast_launch=%.5s thermal=%.16s",
      getenv("IDROID_SHADERS_DIR") && strcmp(setting("IDROID_SHADERS_DIR"), "0") != 0,
      setting("IDROID_LIQUID_GLASS_SCALE"),
      dlsym(RTLD_DEFAULT, "rvg_set_liquid_glass_scale") ? "present" : "absent",
      setting("IDROID_KAWASE_GLASS"), setting("IDROID_TRANSIENT_BLUR"), setting("IDROID_FAST_LAUNCH"),
      setting("IDROID_THERMAL_POLICY"));
  say("probe-start: opening Vulkan device (surface_ram=%llu MiB tiered=%s small=%s)",
      static_cast<unsigned long long>(surface_ram_mib),
      getenv("M2V_TIERED_FLOOR") ? getenv("M2V_TIERED_FLOOR") : "unset",
      getenv("M2V_SMALL_FLOOR") ? getenv("M2V_SMALL_FLOOR") : "unset");
  if (!host.start(relay ? &display : nullptr, surface_ram_mib << 20)) {
    say("probe-failed: graphics host failed to initialize on %s", path);
    return terminal("host_start_failed", 1);
  }
  g_signal_host.store(&host, std::memory_order_release);
  started.store(true, std::memory_order_release);
  if (!g_probe_bench) b1p::gpu_host_ready();
  say("ready");
  say("listening on %s", path);
  if (g_prewarm_pso && cache_dir && cache_dir[0]) {
    std::thread(run_idle_pso_prewarm, std::string(cache_dir)).detach();
  }
  for (;;) {
    int fd = accept4(listener, nullptr, nullptr, SOCK_CLOEXEC);
    if (fd < 0) {
      if (g_stopping.load(std::memory_order_acquire)) return terminal("listener_stopped", 0);
      if (errno == EINTR) continue;
      say("accept: %s", strerror(errno));
      return terminal("accept_failed", 1);
    }
    static std::atomic<uint32_t> client_seq{0};
    uint32_t id = client_seq.fetch_add(1, std::memory_order_relaxed);
    std::thread([fd, id] {
      char name[16];
      snprintf(name, sizeof name, "gpu-client-%u", id);
      pthread_setname_np(pthread_self(), name);
      host.boost_client_thread(name);
      host.serve(fd);
    }).detach();
  }
}
