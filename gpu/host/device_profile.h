// Universal 4-axis hardware profiler and auto-tier engine for iDroid (Track G.1).
//
// Probes any Android device dynamically at startup along four independent axes:
//   1. GPU Vendor & Capability Tier (Tier 3 Flagship / Tier 2 Mid-High or Turnip /
//      Tier 1 Constrained Mobile such as Mali-G610 / Tier 0 CPU Fallback)
//   2. RAM Tier (LOW_RAM for <= 10 GiB vs STANDARD_RAM for > 10 GiB)
//   3. CPU Cluster Topology (Prime / Big / Little via sysfs cpu_capacity & cpuinfo_max_freq)
//   4. Storage Speed Tier (UFS 2.2/eMMC vs UFS 3.1/4.0 random-read latency micro-probe)
//
// Zero hardcoded phone models: DeviceProfile::resolve() is total, never panics, never
// emits an empty CPU affinity mask, and never enables an unsupported Vulkan feature bit.
#pragma once

#include <sched.h>
#include <stdint.h>

#include <string>
#include <vector>

namespace idroid::profile {

enum class GpuTier : uint32_t {
  kTier0CpuFallback = 0,
  kTier1ConstrainedMobile = 1,
  kTier2MidHighOrTurnip = 2,
  kTier3Flagship = 3,
};

enum class RamTier : uint32_t {
  kLowRam = 0,       // <= 10 GiB (e.g., 8 GB Nothing Phone 2a)
  kStandardRam = 1,  // > 10 GiB (12–24 GB flagships)
};

enum class StorageTier : uint32_t {
  kSlowFlash = 0,  // eMMC / UFS 2.2 (> 250 us 4K random read)
  kFastUfs = 1,    // UFS 3.1 / 4.0
};

enum class AttachmentReadMode : uint32_t {
  kFeedbackLoop = 0,
  kRasterizationOrder = 1,
  kTextureCopyFallback = 2,
  kSubpassInputDefault = 3,
};

struct VulkanCapsProbe {
  bool probed = false;
  bool core_features_queried = false, extended_features_queried = false;
  uint32_t vendor_id = 0;        // 0x5143 Qualcomm, 0x13B5 Arm Mali, 0x1010 PowerVR, 0x1002/0x144D Xclipse
  uint32_t device_id = 0;
  uint32_t driver_id = 0;        // VkDriverId
  uint32_t driver_version = 0;
  uint32_t api_version = 0;
  uint8_t pipeline_cache_uuid[16] = {};
  std::string device_name;
  // Diagnostics (Phase 2 Package 3). This probe reads the FIRST physical device
  // through the system loader, before any --driver/--adapt shim: it is profile
  // evidence, not proof of the translator's selected device.
  uint32_t device_count = 0;
  std::string driver_name;  // VkPhysicalDeviceDriverProperties, when queried
  bool driver_properties_queried = false;
  bool dynamic_rendering = false;
  bool descriptor_indexing = false;
  bool tile_image_extension = false;  // VK_EXT_shader_tile_image listed (feature unqueried)
  uint32_t queue_families = 0;
  uint32_t graphics_queues = 0;
  uint32_t compute_queues = 0;

  // Mandatory floor bits.
  bool vulkan_1_1 = false;
  bool timeline_semaphore = false;
  bool synchronization2 = false;
  bool buffer_device_address = false;
  bool shader_int64 = false;

  // Optional mobile-divergent bits.
  bool logic_op = false;
  bool dual_src_blend = false;
  bool null_descriptor = false;
  bool robust_image_access2 = false;
  bool robust_image_access = false;
  bool shader_output_viewport_index = false;
  bool shader_output_layer = false;
  bool shader_tess_geom_point_size = false;
  bool calibrated_timestamps = false;
  bool attachment_feedback_loop_layout = false;
  bool rasterization_order_attachment_access = false;
  bool dynamic_rendering_local_read = false;

  // Heuristic core budget (0 if unknown).
  uint32_t estimated_shader_cores = 0;
};

struct CpuTopology {
  uint32_t online_cores = 0;
  std::vector<int> prime_cores;
  std::vector<int> big_cores;
  std::vector<int> little_cores;
  bool heterogeneous = false;
  bool is_all_big_soc = false;

  // Returns a guaranteed non-empty cpu_set_t for performance threads (Prime+Big, else all online, else CPU 0).
  cpu_set_t performance_mask() const;
  // Returns a guaranteed non-empty cpu_set_t for background daemons (Little, else all online, else CPU 0).
  cpu_set_t efficiency_mask() const;
  std::string summary() const;
};

struct DeviceProfile {
  GpuTier gpu_tier = GpuTier::kTier1ConstrainedMobile;
  RamTier ram_tier = RamTier::kLowRam;
  StorageTier storage_tier = StorageTier::kFastUfs;
  AttachmentReadMode attachment_read_mode = AttachmentReadMode::kTextureCopyFallback;

  uint64_t total_ram_mb = 8192;
  uint32_t recommended_surface_ram_mib = 512;
  uint32_t recommended_upload_ring_mib = 128;
  uint32_t recommended_refresh_hz = 60;
  uint32_t liquid_glass_scale_permille = 500;  // 500 = 0.5x, 750 = 0.75x, 1000 = 1.0x
  uint32_t wait_spin_us = 0;                   // 50 us Tier 3, 25 us Tier 2, 0 us Tier 1/0
  bool use_dummy_null_descriptors = false;
  bool use_robust_image_access_fallback = false;
  bool prefer_turnip_loader = false;
  bool use_kawase_glass_replacement = false;
  bool use_transient_blur_attachments = true;
  bool aggressive_stat_cache = true;
  bool enable_low_ram_daemons = true;

  VulkanCapsProbe vulkan;
  CpuTopology cpu;
  std::string custom_driver_mode = "stock";
  std::string custom_driver_name = "System Stock Vulkan";
  bool hw_video_enabled = true;
  bool hw_video_h264 = false;
  bool hw_video_hevc = false;
  std::string reason;

  // Pure, total resolver: maps any probed hardware inputs to a valid, invariant-preserving profile.
  static DeviceProfile resolve(const VulkanCapsProbe& vk, uint64_t total_ram_mb,
                               const CpuTopology& cpu, StorageTier storage);

  // Live probes for the current Android device.
  static VulkanCapsProbe probe_vulkan();
  static uint64_t probe_ram_mb();
  static CpuTopology probe_cpu_topology();
  static StorageTier probe_storage_tier(const char* probe_dir);
  static DeviceProfile detect_current(const char* probe_dir = nullptr);

  // Computes clamped Liquid Glass scale (permille) given Android AThermalManager status (0..6).
  static uint32_t thermal_adjusted_glass_scale(uint32_t base_permille, int thermal_status, bool adaptive);

  // Exports resolved profile parameters as environment variables before libreims_vgpu loads.
  void export_env() const;
  // Atomically persists resolved probe telemetry to JSON (e.g. files/device-profile.json).
  bool write_json(const char* path) const;
  std::string describe() const;
};

}  // namespace idroid::profile
