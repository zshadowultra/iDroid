// Custom Vulkan ICD driver loader (Adrenotools / Turnip / experimental PanVK)
// for iDroid gpu-host.
//
// Validates ELF64 AArch64 shared libraries before dlopen, optionally delegates to
// libadrenotools (adrenotools_open_libvulkan) when available in the process or
// nativeLibraryDir, writes an ICD manifest JSON for standard Vulkan loader paths,
// and always falls back safely to stock Android libvulkan.so on any failure.
#pragma once

#include <stdint.h>

#include <string>

namespace idroid::driver {

enum class DriverLoadMode : uint32_t {
  kSystemStock = 0,
  kAdrenotools = 1,
  kNamespaceDlopen = 2,
  kEnvIcd = 3,
};

struct DriverLoadResult {
  DriverLoadMode mode = DriverLoadMode::kSystemStock;
  std::string driver_name = "System Stock Vulkan";
  std::string driver_dir;
  std::string library_path = "libvulkan.so";
  std::string icd_manifest_path;
  void* library_handle = nullptr;
  bool used_fallback = false;
  std::string detail;
  // Diagnostics (Phase 2 Package 3): what was asked for, and why stock won.
  // requested_category: "stock" | "explicit_path" | "environment".
  // fallback_reason is empty unless used_fallback; detail keeps the prose.
  std::string requested_category = "stock";
  std::string fallback_reason;
};

// Verifies ELF64 little-endian AArch64 ET_DYN shared object magic & machine header.
bool validate_elf64_aarch64(const char* so_path, std::string* reason_out = nullptr);

// Initializes the requested custom Vulkan ICD (from CLI --vulkan-driver or
// IDROID_CUSTOM_DRIVER_DIR / IDROID_CUSTOM_DRIVER_LIB env vars). Falls back to
// stock libvulkan.so on any validation or loader error.
DriverLoadResult init_vulkan_driver(const char* explicit_driver_path = nullptr);

// Returns a short string label for DriverLoadMode.
const char* mode_name(DriverLoadMode mode);

// Releases any dlopen handle owned by DriverLoadResult.
void close_vulkan_driver(DriverLoadResult* res);

}  // namespace idroid::driver
