// Hardware-adaptive runtime tuning for ikernel: dynamic big.LITTLE CPU cluster
// affinity, background daemon QoS, icon/wallpaper readahead pre-warming, and
// low-RAM flags shared across forked iOS processes.
#pragma once

#include <cstdint>

namespace idroid::profile {

struct CpuTopology {
  int total_cpus = 0;
  uint64_t perf_mask = 0;   // Prime + Big cores (highest capacity/frequency tiers)
  uint64_t eff_mask = 0;    // Efficiency (Little) cores
  uint64_t all_mask = 0;    // Fallback mask of all detected CPUs
  bool heterogeneous = false;
  bool is_all_big_soc = false;
};

// Initialize once in pid 1 / main before the first fork.
void init(bool affinity_auto, bool low_ram, bool stat_cache_enabled);

bool affinity_auto_enabled();
bool low_ram_enabled();
bool stat_cache_enabled();
const CpuTopology& topology();

// Apply CPU affinity and nice priority for the given guest executable path.
// Guaranteed never to pass an empty cpu_set_t to sched_setaffinity.
void apply_for_path(const char* guest_path);

// Hint the Linux page cache (posix_fadvise POSIX_FADV_WILLNEED) when opening
// SpringBoard icon caches, MappedImageCache, or wallpaper assets.
void prewarm_if_icon_cache(int fd, const char* host_path);

// Hint madvise(MADV_WILLNEED) for read-only mapped icon/wallpaper cache files.
void prewarm_mmap_if_icon_cache(int fd, void* addr, uint64_t len);

// Classify whether a guest executable is foreground-UI critical or background.
bool is_foreground_ui_process(const char* guest_path);
bool is_background_daemon_process(const char* guest_path);

}  // namespace idroid::profile
