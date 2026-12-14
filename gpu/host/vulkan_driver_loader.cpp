#include "vulkan_driver_loader.h"

#include <dlfcn.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

namespace idroid::driver {
namespace {

constexpr uint16_t kElfTypeDyn = 3;
constexpr uint16_t kElfMachineAarch64 = 183;  // 0xB7

uint16_t read_u16_le(const uint8_t* p) {
  return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

std::string dirname_of(const std::string& path) {
  const size_t slash = path.find_last_of('/');
  if (slash == std::string::npos) return ".";
  if (slash == 0) return "/";
  return path.substr(0, slash);
}

std::string basename_of(const std::string& path) {
  const size_t slash = path.find_last_of('/');
  if (slash == std::string::npos) return path;
  return path.substr(slash + 1);
}

bool write_icd_manifest(const std::string& so_path, const std::string& tmp_dir,
                        std::string* manifest_out) {
  std::string dir = tmp_dir.empty() ? dirname_of(so_path) : tmp_dir;
  std::string out_path = dir + "/idroid_custom_icd.json";
  char tmp_path[640];
  snprintf(tmp_path, sizeof tmp_path, "%s.%d.tmp", out_path.c_str(), static_cast<int>(getpid()));
  int fd = open(tmp_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  if (fd < 0) return false;

  std::string escaped;
  for (char c : so_path) {
    if (c == '"' || c == '\\') escaped.push_back('\\');
    if (static_cast<unsigned char>(c) >= 0x20) escaped.push_back(c);
  }
  char json[1024];
  const int n = snprintf(json, sizeof json,
                         "{\n"
                         "  \"file_format_version\": \"1.0.0\",\n"
                         "  \"ICD\": {\n"
                         "    \"library_path\": \"%s\",\n"
                         "    \"api_version\": \"1.3.0\"\n"
                         "  }\n"
                         "}\n",
                         escaped.c_str());
  bool ok = false;
  if (n > 0 && static_cast<size_t>(n) < sizeof(json)) {
    ok = write(fd, json, static_cast<size_t>(n)) == n;
  }
  close(fd);
  if (!ok || rename(tmp_path, out_path.c_str()) != 0) {
    unlink(tmp_path);
    return false;
  }
  if (manifest_out) *manifest_out = out_path;
  return true;
}

// Optional dynamic lookup of libadrenotools' adrenotools_open_libvulkan symbol
// so gpu-host compiles without requiring a static adrenotools archive while
// automatically engaging Adrenotools namespace isolation when bundled.
void* try_adrenotools_open(const std::string& driver_dir, const std::string& lib_name,
                           const std::string& tmp_dir, std::string* detail_out) {
  using PfnAdrenotoolsOpen = void* (*)(int dlopen_mode, int feature_flags, const char* tmp_lib_dir,
                                       const char* hook_lib_dir, const char* custom_driver_dir,
                                       const char* custom_driver_name, const char* file_redirect_dir,
                                       void** user_mapping_handle);

  void* sym = dlsym(RTLD_DEFAULT, "adrenotools_open_libvulkan");
  void* helper_lib = nullptr;
  if (!sym) {
    helper_lib = dlopen("libadrenotools.so", RTLD_NOW | RTLD_LOCAL);
    if (helper_lib) {
      sym = dlsym(helper_lib, "adrenotools_open_libvulkan");
    }
  }
  if (!sym) {
    if (helper_lib) dlclose(helper_lib);
    return nullptr;
  }

  auto open_fn = reinterpret_cast<PfnAdrenotoolsOpen>(sym);
  // ADRENOTOOLS_DRIVER_CUSTOM = 1 << 0
  constexpr int kAdrenotoolsDriverCustom = 1;
  const char* hook_dir = getenv("IDROID_NATIVE_LIB_DIR");
  std::string dir_slash = driver_dir;
  if (!dir_slash.empty() && dir_slash.back() != '/') dir_slash.push_back('/');
  std::string tmp_slash = tmp_dir.empty() ? dir_slash : tmp_dir;
  if (!tmp_slash.empty() && tmp_slash.back() != '/') tmp_slash.push_back('/');

  void* handle = open_fn(RTLD_NOW | RTLD_LOCAL, kAdrenotoolsDriverCustom, tmp_slash.c_str(),
                         hook_dir, dir_slash.c_str(), lib_name.c_str(), nullptr, nullptr);
  if (handle && detail_out) {
    *detail_out = "loaded via libadrenotools isolated namespace";
  }
  return handle;
}

bool has_vulkan_entry_symbol(void* lib) {
  if (!lib) return false;
  return dlsym(lib, "vk_icdGetInstanceProcAddr") != nullptr ||
         dlsym(lib, "vkGetInstanceProcAddr") != nullptr;
}

}  // namespace

bool validate_elf64_aarch64(const char* so_path, std::string* reason_out) {
  if (!so_path || !so_path[0]) {
    if (reason_out) *reason_out = "empty driver library path";
    return false;
  }
  struct stat st{};
  if (stat(so_path, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size < 64) {
    if (reason_out) *reason_out = "driver library missing or truncated";
    return false;
  }
  int fd = open(so_path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) {
    if (reason_out) *reason_out = "unable to open driver library";
    return false;
  }
  uint8_t hdr[24] = {};
  const ssize_t n = read(fd, hdr, sizeof(hdr));
  close(fd);
  if (n < 20) {
    if (reason_out) *reason_out = "short ELF header";
    return false;
  }
  if (hdr[0] != 0x7f || hdr[1] != 'E' || hdr[2] != 'L' || hdr[3] != 'F') {
    if (reason_out) *reason_out = "not an ELF binary";
    return false;
  }
  if (hdr[4] != 2) {
    if (reason_out) *reason_out = "not ELF64";
    return false;
  }
  if (hdr[5] != 1) {
    if (reason_out) *reason_out = "not little-endian ELF";
    return false;
  }
  const uint16_t e_type = read_u16_le(hdr + 16);
  const uint16_t e_machine = read_u16_le(hdr + 18);
  if (e_type != kElfTypeDyn) {
    if (reason_out) *reason_out = "ELF is not a shared object (ET_DYN)";
    return false;
  }
  if (e_machine != kElfMachineAarch64) {
    if (reason_out) *reason_out = "ELF architecture is not AArch64 (0xB7)";
    return false;
  }
  return true;
}

DriverLoadResult init_vulkan_driver(const char* explicit_driver_path) {
  DriverLoadResult res;
  std::string requested_path;
  if (explicit_driver_path && explicit_driver_path[0] &&
      strcmp(explicit_driver_path, "stock") != 0) {
    requested_path = explicit_driver_path;
    res.requested_category = "explicit_path";
  } else {
    const char* env_dir = getenv("IDROID_CUSTOM_DRIVER_DIR");
    const char* env_lib = getenv("IDROID_CUSTOM_DRIVER_LIB");
    if (env_dir && env_dir[0] && env_lib && env_lib[0]) {
      requested_path = std::string(env_dir);
      if (requested_path.back() != '/') requested_path.push_back('/');
      requested_path += env_lib;
      res.requested_category = "environment";
    }
  }

  const char* env_name = getenv("IDROID_CUSTOM_DRIVER_NAME");
  if (requested_path.empty()) {
    res.mode = DriverLoadMode::kSystemStock;
    res.driver_name = "System Stock Vulkan";
    res.library_path = "libvulkan.so";
    res.detail = "stock Android Vulkan ICD";
    return res;
  }

  std::string elf_reason;
  if (!validate_elf64_aarch64(requested_path.c_str(), &elf_reason)) {
    res.mode = DriverLoadMode::kSystemStock;
    res.used_fallback = true;
    res.fallback_reason = "elf_rejected";
    res.driver_name = "System Stock Vulkan (Fallback)";
    res.library_path = "libvulkan.so";
    res.detail = "rejected custom driver: " + elf_reason;
    return res;
  }

  const std::string drv_dir = dirname_of(requested_path);
  const std::string drv_lib = basename_of(requested_path);
  const char* tmp_env = getenv("TMPDIR");
  const std::string tmp_dir = (tmp_env && tmp_env[0]) ? std::string(tmp_env) : drv_dir;

  std::string manifest_path;
  if (write_icd_manifest(requested_path, tmp_dir, &manifest_path)) {
    setenv("VK_ICD_FILENAMES", manifest_path.c_str(), 1);
    setenv("VK_DRIVER_FILES", manifest_path.c_str(), 1);
    res.icd_manifest_path = manifest_path;
  }

  std::string at_detail;
  void* handle = try_adrenotools_open(drv_dir, drv_lib, tmp_dir, &at_detail);
  if (handle && has_vulkan_entry_symbol(handle)) {
    res.mode = DriverLoadMode::kAdrenotools;
    res.driver_name = (env_name && env_name[0]) ? env_name : drv_lib;
    res.driver_dir = drv_dir;
    res.library_path = requested_path;
    res.library_handle = handle;
    res.detail = at_detail;
    return res;
  }
  if (handle) dlclose(handle);

  handle = dlopen(requested_path.c_str(), RTLD_NOW | RTLD_LOCAL);
  if (handle && has_vulkan_entry_symbol(handle)) {
    res.mode = DriverLoadMode::kNamespaceDlopen;
    res.driver_name = (env_name && env_name[0]) ? env_name : drv_lib;
    res.driver_dir = drv_dir;
    res.library_path = requested_path;
    res.library_handle = handle;
    res.detail = "loaded custom Vulkan ICD via dlopen + VK_DRIVER_FILES";
    return res;
  }
  if (handle) dlclose(handle);

  if (!manifest_path.empty()) {
    // Some ICDs depend on loader-injected symbols and initialize via VK_DRIVER_FILES.
    res.mode = DriverLoadMode::kEnvIcd;
    res.driver_name = (env_name && env_name[0]) ? env_name : drv_lib;
    res.driver_dir = drv_dir;
    res.library_path = requested_path;
    res.detail = "configured custom ICD via VK_DRIVER_FILES manifest";
    return res;
  }

  unsetenv("VK_ICD_FILENAMES");
  unsetenv("VK_DRIVER_FILES");
  res.mode = DriverLoadMode::kSystemStock;
  res.used_fallback = true;
  res.fallback_reason = "load_failed";
  res.driver_name = "System Stock Vulkan (Fallback)";
  res.library_path = "libvulkan.so";
  const char* err = dlerror();
  res.detail = err ? std::string("dlopen failed: ") + err : "custom driver load failed";
  return res;
}

const char* mode_name(DriverLoadMode mode) {
  switch (mode) {
    case DriverLoadMode::kSystemStock: return "stock";
    case DriverLoadMode::kAdrenotools: return "adrenotools";
    case DriverLoadMode::kNamespaceDlopen: return "dlopen";
    case DriverLoadMode::kEnvIcd: return "env_icd";
  }
  return "stock";
}

void close_vulkan_driver(DriverLoadResult* res) {
  if (!res) return;
  if (res->library_handle) {
    dlclose(res->library_handle);
    res->library_handle = nullptr;
  }
}

}  // namespace idroid::driver
