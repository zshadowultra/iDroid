#include "profile.h"

#include <fcntl.h>
#include <sched.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>

#include "diagnostics/b1p_icons.h"
#include "diagnostics/b1p_shared.h"
#include "log.h"
#include "path.h"

namespace idroid::profile {
namespace {

bool g_affinity_auto = true;
bool g_low_ram = false;
bool g_stat_cache = true;
bool g_fast_launch = true;
CpuTopology g_topo{};
std::atomic<uint64_t> g_prewarm_bytes{0};

// Fork-safe launch-burst state for newly launched user apps (4-second boost on perf cores).
constexpr int64_t kLaunchBurstNs = 4ll * 1000ll * 1000ll * 1000ll;
std::atomic<bool> g_launch_burst_active{false};
int64_t g_launch_burst_deadline_ns = 0;

constexpr int kMaxTrackedCpus = 64;
constexpr uint64_t kPrewarmCapLowRam = 64ull << 20;    // 64 MiB cap on <= 10 GiB phones (avoids zRAM eviction)
constexpr uint64_t kPrewarmCapStdRam = 256ull << 20;   // 256 MiB cap on 12-16+ GiB phones

int64_t monotonic_ns() {
  struct timespec ts{};
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return static_cast<int64_t>(ts.tv_sec) * 1000000000ll + static_cast<int64_t>(ts.tv_nsec);
}

long read_sysfs_long(const char* path) {
  int fd = open(path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return -1;
  char buf[64];
  ssize_t n = read(fd, buf, sizeof buf - 1);
  close(fd);
  if (n <= 0) return -1;
  buf[n] = '\0';
  char* end = nullptr;
  long v = strtol(buf, &end, 10);
  return (end && end != buf && v > 0) ? v : -1;
}

void detect_topology() {
  g_topo = {};
  long conf = sysconf(_SC_NPROCESSORS_CONF);
  if (conf < 1) conf = 1;
  if (conf > kMaxTrackedCpus) conf = kMaxTrackedCpus;
  g_topo.total_cpus = static_cast<int>(conf);

  long scores[kMaxTrackedCpus]{};
  long max_score = 0;
  long min_score = 0;

  for (int cpu = 0; cpu < g_topo.total_cpus; ++cpu) {
    g_topo.all_mask |= (1ull << cpu);
    char p[128];
    snprintf(p, sizeof p, "/sys/devices/system/cpu/cpu%d/cpu_capacity", cpu);
    long score = read_sysfs_long(p);
    if (score < 0) {
      snprintf(p, sizeof p, "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
      score = read_sysfs_long(p);
    }
    if (score < 0) score = 1000;
    scores[cpu] = score;
    if (score > max_score) max_score = score;
    if (min_score == 0 || score < min_score) min_score = score;
  }

  // All-Big SoC guard (Dimensity 9300/9400, Snapdragon 8 Elite): if the slowest core
  // has >= 80% capacity of the fastest core, keep affinity unpinned so Android EAS balances thermals.
  if (max_score > 0 && min_score > 0 && (min_score * 100) >= (max_score * 80)) {
    g_topo.is_all_big_soc = true;
    g_topo.heterogeneous = false;
  } else if (max_score > 0 && min_score > 0 && (max_score * 100) >= (min_score * 115)) {
    g_topo.heterogeneous = true;
    // Partition into Performance (Prime + Big, >= 70% of max) and Efficiency (Little).
    const long perf_threshold = (max_score * 70) / 100;
    for (int cpu = 0; cpu < g_topo.total_cpus; ++cpu) {
      if (scores[cpu] >= perf_threshold) g_topo.perf_mask |= (1ull << cpu);
      else g_topo.eff_mask |= (1ull << cpu);
    }
  }

  // Invariant: neither mask may ever be empty when applied.
  if (g_topo.all_mask == 0) g_topo.all_mask = 1ull;
  if (g_topo.perf_mask == 0) g_topo.perf_mask = g_topo.all_mask;
  if (g_topo.eff_mask == 0) g_topo.eff_mask = g_topo.all_mask;
}

const char* base_name(const char* path) {
  if (!path) return "";
  const char* slash = strrchr(path, '/');
  return slash ? slash + 1 : path;
}

bool ends_with(const char* s, const char* suffix) {
  if (!s || !suffix) return false;
  size_t sl = strlen(s);
  size_t sufl = strlen(suffix);
  return sl >= sufl && memcmp(s + sl - sufl, suffix, sufl) == 0;
}

bool set_mask(uint64_t mask) {
  if (mask == 0) mask = g_topo.all_mask ? g_topo.all_mask : 1ull;
  cpu_set_t set;
  CPU_ZERO(&set);
  for (int cpu = 0; cpu < g_topo.total_cpus && cpu < CPU_SETSIZE; ++cpu) {
    if (mask & (1ull << cpu)) {
      CPU_SET(cpu, &set);
    }
  }
  if (CPU_COUNT(&set) == 0) {
    CPU_SET(0, &set);
  }
  return sched_setaffinity(0, sizeof set, &set) == 0;
}

bool path_matches_prewarm_asset(const char* p) {
  if (!p) return false;
  if (strstr(p, "com.apple.IconsCache") != nullptr ||
      strstr(p, "MappedImageCache") != nullptr ||
      strstr(p, "LockBackground") != nullptr ||
      strstr(p, "HomeBackground") != nullptr ||
      strstr(p, "Assets.car") != nullptr) {
    return true;
  }
  if (g_fast_launch) {
    if (strstr(p, "SplashBoard") != nullptr || ends_with(p, ".metallib")) {
      return true;
    }
  }
  return false;
}

}  // namespace

void init(bool affinity_auto, bool low_ram, bool stat_cache_enabled, bool fast_launch_enabled) {
  g_affinity_auto = affinity_auto;
  g_low_ram = low_ram;
  g_stat_cache = stat_cache_enabled;
  g_fast_launch = fast_launch_enabled;
  detect_topology();
  logf("ikernel: profile init affinity=%s low_ram=%d stat_cache=%d fast_launch=%d cpus=%d hetero=%d perf=%#llx eff=%#llx",
       g_affinity_auto ? "auto" : "off", g_low_ram ? 1 : 0, g_stat_cache ? 1 : 0, g_fast_launch ? 1 : 0,
       g_topo.total_cpus, g_topo.heterogeneous ? 1 : 0,
       static_cast<unsigned long long>(g_topo.perf_mask),
       static_cast<unsigned long long>(g_topo.eff_mask));
}

bool affinity_auto_enabled() { return g_affinity_auto; }
bool low_ram_enabled() { return g_low_ram; }
bool stat_cache_enabled() { return g_stat_cache; }
bool fast_launch_enabled() { return g_fast_launch; }
const CpuTopology& topology() { return g_topo; }

bool is_foreground_ui_process(const char* guest_path) {
  const char* b = base_name(guest_path);
  static const char* const kFg[] = {
      "SpringBoard",
      "backboardd",
      "iconservicesagent",
      "lsd",
      "runningboardd",
      "launchd",
      "mediaserverd",
      "audiomxd",
  };
  for (const char* name : kFg) {
    if (strcmp(b, name) == 0) return true;
  }
  return false;
}

bool is_user_app_process(const char* guest_path) {
  if (!guest_path) return false;
  return strstr(guest_path, "/var/containers/Bundle/Application/") != nullptr ||
         strncmp(guest_path, "/Applications/", 14) == 0;
}

bool is_background_daemon_process(const char* guest_path) {
  if (!guest_path) return false;
  if (is_foreground_ui_process(guest_path)) return false;
  // User-launched apps in /var/containers/Bundle/Application/ or /Applications/ stay unrestricted
  // (or performance-boosted during launch burst); background system daemons are steered to efficiency cores.
  if (is_user_app_process(guest_path)) {
    return false;
  }
  return strncmp(guest_path, "/usr/libexec/", 13) == 0 ||
         strncmp(guest_path, "/usr/sbin/", 10) == 0 ||
         strncmp(guest_path, "/System/Library/", 16) == 0;
}

void apply_for_path(const char* guest_path) {
  g_launch_burst_active.store(false, std::memory_order_relaxed);
  if (!g_affinity_auto || !guest_path) return;
  if (g_topo.total_cpus <= 0) detect_topology();

  // On 2+6 mid-range SoCs (e.g. Dimensity 7200-Pro: 2x A715 + 6x A510), pinning 8 multi-threaded
  // system/icon/compositor processes onto only 2 big cores starves lsd/iconservicesagent and
  // software/compositor worker threads during boot. Only hard-pin perf_mask when >=3 perf cores
  // exist; otherwise keep all_mask with elevated nice priority so Android EAS places hot threads
  // on the 2 big cores while scaling background icon/asset workers across all 8 cores.
  const int perf_cores = __builtin_popcountll(g_topo.perf_mask);
  const bool can_hard_pin_perf = g_topo.heterogeneous && !g_topo.is_all_big_soc && perf_cores >= 3;

  if (is_foreground_ui_process(guest_path)) {
    if (can_hard_pin_perf) {
      set_mask(g_topo.perf_mask);
    } else if (g_topo.heterogeneous) {
      set_mask(g_topo.all_mask);
    }
    // Best-effort higher scheduling weight (may be ignored without CAP_SYS_NICE).
    setpriority(PRIO_PROCESS, 0, -4);
    return;
  }

  if (is_background_daemon_process(guest_path)) {
    if (g_topo.heterogeneous) {
      set_mask(g_topo.eff_mask);
    }
    setpriority(PRIO_PROCESS, 0, 10);
    // Use SCHED_BATCH if permitted by Android seccomp/sandbox; ignore errors cleanly.
    struct sched_param sp{};
    sp.sched_priority = 0;
    sched_setscheduler(0, SCHED_BATCH, &sp);
    return;
  }

  // Newly launched user apps get a temporary 4-second launch-burst boost on performance
  // cores when Fast-Launch is enabled on heterogeneous big.LITTLE SoCs (respecting All-Big guard).
  if (g_fast_launch && is_user_app_process(guest_path)) {
    if (can_hard_pin_perf) {
      set_mask(g_topo.perf_mask);
    } else if (g_topo.heterogeneous) {
      set_mask(g_topo.all_mask);
    }
    setpriority(PRIO_PROCESS, 0, -4);
    g_launch_burst_deadline_ns = monotonic_ns() + kLaunchBurstNs;
    g_launch_burst_active.store(true, std::memory_order_release);
    return;
  }

  // Interactive apps get full core access so big cores can handle bursts and small cores absorb threads.
  if (g_topo.heterogeneous) {
    set_mask(g_topo.all_mask);
  }
  setpriority(PRIO_PROCESS, 0, 0);
}

void maybe_settle_launch_burst() {
  if (!g_launch_burst_active.load(std::memory_order_relaxed)) return;
  if (monotonic_ns() < g_launch_burst_deadline_ns) return;
  bool expected = true;
  if (!g_launch_burst_active.compare_exchange_strong(expected, false, std::memory_order_acq_rel)) {
    return;
  }
  if (g_affinity_auto && g_topo.heterogeneous && !g_topo.is_all_big_soc) {
    set_mask(g_topo.all_mask);
  }
  setpriority(PRIO_PROCESS, 0, 0);
}

void reset_launch_burst_after_fork() {
  g_launch_burst_active.store(false, std::memory_order_relaxed);
  g_launch_burst_deadline_ns = 0;
}

static bool reserve_prewarm_budget(uint64_t bytes) {
  if (bytes == 0) return false;
  const uint64_t cap = g_low_ram ? kPrewarmCapLowRam : kPrewarmCapStdRam;
  uint64_t cur = g_prewarm_bytes.load(std::memory_order_relaxed);
  while (cur < cap && bytes <= cap - cur) {
    if (g_prewarm_bytes.compare_exchange_weak(cur, cur + bytes, std::memory_order_relaxed)) {
      return true;
    }
  }
  return false;
}

bool reserve_fadvise_budget(uint64_t bytes) {
  if (!g_fast_launch) return false;
  return reserve_prewarm_budget(bytes);
}

void prewarm_if_icon_cache(int fd, const char* host_path) {
  if (fd < 0 || !g_stat_cache || !path_matches_prewarm_asset(host_path)) return;
  struct stat st{};
  if (fstat(fd, &st) != 0 || st.st_size <= 0) return;
  if (reserve_prewarm_budget(static_cast<uint64_t>(st.st_size))) {
    const bool observe = b1p::enabled() && b1p::icons_cache_path(host_path, path::root());
    const auto sample = observe ? b1p::sample(b1p::icons_cache_fadvise_us, 1, b1p::monotonic_us) : b1p::Sample{};
    const int result = posix_fadvise(fd, 0, st.st_size, POSIX_FADV_WILLNEED);
    if (sample.chosen) {
      b1p::finish_sample(b1p::icons_cache_fadvise_us, sample, b1p::monotonic_us);
      if (result != 0) b1p::add(b1p::icons_cache_fadvise_failed);
    }
  }
}

void prewarm_mmap_if_icon_cache(int fd, void* addr, uint64_t len) {
  if (fd < 0 || !addr || len == 0 || !g_stat_cache) return;
  char proc_path[64];
  char target[512];
  snprintf(proc_path, sizeof proc_path, "/proc/self/fd/%d", fd);
  ssize_t n = readlink(proc_path, target, sizeof target - 1);
  if (n <= 0) return;
  target[n] = '\0';
  if (path_matches_prewarm_asset(target) && reserve_prewarm_budget(len)) {
    const bool observe = b1p::enabled() && n < static_cast<ssize_t>(sizeof target - 1) &&
                         b1p::icons_cache_path(target, path::root());
    const auto sample = observe ? b1p::sample(b1p::icons_cache_madvise_us, 1, b1p::monotonic_us) : b1p::Sample{};
    const int result = madvise(addr, static_cast<size_t>(len), MADV_WILLNEED);
    if (sample.chosen) {
      b1p::finish_sample(b1p::icons_cache_madvise_us, sample, b1p::monotonic_us);
      if (result != 0) b1p::add(b1p::icons_cache_madvise_failed);
    }
  }
}

}  // namespace idroid::profile
