// Hardware-adaptive runtime tuning for ikernel: dynamic big.LITTLE CPU cluster
// affinity, background daemon QoS, icon/wallpaper/SplashBoard/.metallib readahead
// pre-warming, temporary user-app launch-burst boost, and low-RAM flags shared
// across forked iOS processes.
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
void init(bool affinity_auto, bool low_ram, bool stat_cache_enabled, bool fast_launch_enabled = true);

bool affinity_auto_enabled();
bool low_ram_enabled();
bool stat_cache_enabled();
bool fast_launch_enabled();
const CpuTopology& topology();

// Apply CPU affinity and nice priority for the given guest executable path.
// Guaranteed never to pass an empty cpu_set_t to sched_setaffinity.
void apply_for_path(const char* guest_path);

// Settle a temporary user-app 4-second launch-burst boost back to all_mask / nice 0.
// Lock-free single-load fast path when not bursting; 100% fork-safe (no helper thread).
void maybe_settle_launch_burst();
void reset_launch_burst_after_fork();

// Reserve bytes from the RAM-safe pre-warm readahead budget (128 MiB Low-RAM / 256 MiB Standard).
bool reserve_fadvise_budget(uint64_t bytes);

// Hint the Linux page cache (posix_fadvise POSIX_FADV_WILLNEED) when opening
// SpringBoard icon caches, MappedImageCache, wallpaper assets, SplashBoard snapshots,
// or .metallib shader libraries.
void prewarm_if_icon_cache(int fd, const char* host_path);

// Hint madvise(MADV_WILLNEED) for read-only mapped icon/wallpaper/SplashBoard/.metallib files.
void prewarm_mmap_if_icon_cache(int fd, void* addr, uint64_t len);

// Classify guest executables into foreground-UI, user-app, or background daemon tiers.
bool is_foreground_ui_process(const char* guest_path);
bool is_user_app_process(const char* guest_path);
bool is_background_daemon_process(const char* guest_path);

}  // namespace idroid::profile
