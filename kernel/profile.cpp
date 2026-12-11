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

#include "log.h"

namespace idroid::profile {
namespace {

bool g_affinity_auto = true;
bool g_low_ram = false;
bool g_stat_cache = true;
CpuTopology g_topo{};
std::atomic<uint64_t> g_prewarm_bytes{0};

constexpr int kMaxTrackedCpus = 64;
constexpr uint64_t kPrewarmCapLowRam = 128ull << 20;   // 128 MiB cap on <= 10 GiB phones
constexpr uint64_t kPrewarmCapStdRam = 256ull << 20;   // 256 MiB cap on 12-16+ GiB phones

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

bool path_matches_icon_or_wallpaper(const char* p) {
  if (!p) return false;
  return strstr(p, "com.apple.IconsCache") != nullptr ||
         strstr(p, "MappedImageCache") != nullptr ||
         strstr(p, "LockBackground") != nullptr ||
         strstr(p, "HomeBackground") != nullptr ||
         strstr(p, "Assets.car") != nullptr;
}

}  // namespace

void init(bool affinity_auto, bool low_ram, bool stat_cache_enabled) {
  g_affinity_auto = affinity_auto;
  g_low_ram = low_ram;
  g_stat_cache = stat_cache_enabled;
  detect_topology();
  logf("ikernel: profile init affinity=%s low_ram=%d stat_cache=%d cpus=%d hetero=%d perf=%#llx eff=%#llx",
       g_affinity_auto ? "auto" : "off", g_low_ram ? 1 : 0, g_stat_cache ? 1 : 0,
       g_topo.total_cpus, g_topo.heterogeneous ? 1 : 0,
       static_cast<unsigned long long>(g_topo.perf_mask),
       static_cast<unsigned long long>(g_topo.eff_mask));
}

bool affinity_auto_enabled() { return g_affinity_auto; }
bool low_ram_enabled() { return g_low_ram; }
bool stat_cache_enabled() { return g_stat_cache; }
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

bool is_background_daemon_process(const char* guest_path) {
  if (!guest_path) return false;
  if (is_foreground_ui_process(guest_path)) return false;
  // User-launched apps in /var/containers/Bundle/Application/ or /Applications/ stay unrestricted
  // (or performance-eligible); background system daemons in /usr/libexec, /System/Library/CoreServices,
  // /System/Library/PrivateFrameworks, /usr/sbin are steered to efficiency cores.
  if (strstr(guest_path, "/var/containers/Bundle/Application/") != nullptr ||
      strncmp(guest_path, "/Applications/", 14) == 0) {
    return false;
  }
  return strncmp(guest_path, "/usr/libexec/", 13) == 0 ||
         strncmp(guest_path, "/usr/sbin/", 10) == 0 ||
         strncmp(guest_path, "/System/Library/", 16) == 0;
}

void apply_for_path(const char* guest_path) {
  if (!g_affinity_auto || !guest_path) return;
  if (g_topo.total_cpus <= 0) detect_topology();

  if (is_foreground_ui_process(guest_path)) {
    if (g_topo.heterogeneous) {
      set_mask(g_topo.perf_mask);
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

  // Interactive apps get full core access so big cores can handle bursts and small cores absorb threads.
  if (g_topo.heterogeneous) {
    set_mask(g_topo.all_mask);
  }
  setpriority(PRIO_PROCESS, 0, 0);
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

void prewarm_if_icon_cache(int fd, const char* host_path) {
  if (fd < 0 || !g_stat_cache || !path_matches_icon_or_wallpaper(host_path)) return;
  struct stat st{};
  if (fstat(fd, &st) != 0 || st.st_size <= 0) return;
  if (reserve_prewarm_budget(static_cast<uint64_t>(st.st_size))) {
    posix_fadvise(fd, 0, st.st_size, POSIX_FADV_WILLNEED);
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
  if (path_matches_icon_or_wallpaper(target) && reserve_prewarm_budget(len)) {
    madvise(addr, static_cast<size_t>(len), MADV_WILLNEED);
  }
}

}  // namespace idroid::profile
