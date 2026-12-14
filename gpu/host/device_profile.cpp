#include "device_profile.h"

#include <dlfcn.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <map>
#include <set>

namespace idroid::profile {
namespace {

constexpr uint32_t kVendorQualcomm = 0x5143;
constexpr uint32_t kVendorArm = 0x13B5;
constexpr uint32_t kVendorImgTec = 0x1010;
constexpr uint32_t kVendorAmd = 0x1002;
constexpr uint32_t kVendorSamsung = 0x144D;

constexpr uint32_t kVkApi11 = (1u << 22) | (1u << 12);
constexpr uint32_t kVkApi12 = (1u << 22) | (2u << 12);
constexpr uint32_t kVkApi13 = (1u << 22) | (3u << 12);

// Minimal Vulkan ABI types for zero-header dynamic probing via dlopen("libvulkan.so").
using VkInstance = void*;
using VkPhysicalDevice = void*;
using VkBool32 = uint32_t;
using VkResult = int32_t;

struct VkApplicationInfo {
  int32_t sType;
  const void* pNext;
  const char* pApplicationName;
  uint32_t applicationVersion;
  const char* pEngineName;
  uint32_t engineVersion;
  uint32_t apiVersion;
};

struct VkInstanceCreateInfo {
  int32_t sType;
  const void* pNext;
  uint32_t flags;
  const VkApplicationInfo* pApplicationInfo;
  uint32_t enabledLayerCount;
  const char* const* ppEnabledLayerNames;
  uint32_t enabledExtensionCount;
  const char* const* ppEnabledExtensionNames;
};

struct VkExtensionProperties {
  char extensionName[256];
  uint32_t specVersion;
};

struct VkPhysicalDeviceProperties {
  uint32_t apiVersion;
  uint32_t driverVersion;
  uint32_t vendorID;
  uint32_t deviceID;
  uint32_t deviceType;
  char deviceName[256];
  uint8_t pipelineCacheUUID[16];
  // Vulkan core ABI on arm64. VkPhysicalDeviceLimits starts at offset 296.
  alignas(8) uint8_t limits_and_sparse[528];
};

struct VkPhysicalDeviceFeatures {
  VkBool32 robustBufferAccess;
  VkBool32 fullDrawIndexUint32;
  VkBool32 imageCubeArray;
  VkBool32 independentBlend;
  VkBool32 geometryShader;
  VkBool32 tessellationShader;
  VkBool32 sampleRateShading;
  VkBool32 dualSrcBlend;
  VkBool32 logicOp;
  VkBool32 multiDrawIndirect;
  VkBool32 drawIndirectFirstInstance;
  VkBool32 depthClamp;
  VkBool32 depthBiasClamp;
  VkBool32 fillModeNonSolid;
  VkBool32 depthBounds;
  VkBool32 wideLines;
  VkBool32 largePoints;
  VkBool32 alphaToOne;
  VkBool32 multiViewport;
  VkBool32 samplerAnisotropy;
  VkBool32 textureCompressionETC2;
  VkBool32 textureCompressionASTC_LDR;
  VkBool32 textureCompressionBC;
  VkBool32 occlusionQueryPrecise;
  VkBool32 pipelineStatisticsQuery;
  VkBool32 vertexPipelineStoresAndAtomics;
  VkBool32 fragmentStoresAndAtomics;
  VkBool32 shaderTessellationAndGeometryPointSize;
  VkBool32 shaderImageGatherExtended;
  VkBool32 shaderStorageImageExtendedFormats;
  VkBool32 shaderStorageImageMultisample;
  VkBool32 shaderStorageImageReadWithoutFormat;
  VkBool32 shaderStorageImageWriteWithoutFormat;
  VkBool32 shaderUniformBufferArrayDynamicIndexing;
  VkBool32 shaderSampledImageArrayDynamicIndexing;
  VkBool32 shaderStorageBufferArrayDynamicIndexing;
  VkBool32 shaderStorageImageArrayDynamicIndexing;
  VkBool32 shaderClipDistance;
  VkBool32 shaderCullDistance;
  VkBool32 shaderFloat64;
  VkBool32 shaderInt64;
  VkBool32 shaderInt16;
  VkBool32 shaderResourceResidency;
  VkBool32 shaderResourceMinLod;
  VkBool32 sparseBinding;
  VkBool32 sparseResidencyBuffer;
  VkBool32 sparseResidencyImage2D;
  VkBool32 sparseResidencyImage3D;
  VkBool32 sparseResidency2Samples;
  VkBool32 sparseResidency4Samples;
  VkBool32 sparseResidency8Samples;
  VkBool32 sparseResidency16Samples;
  VkBool32 sparseResidencyAliased;
  VkBool32 variableMultisampleRate;
  VkBool32 inheritedQueries;
};

struct VkPhysicalDeviceFeatures2 {
  int32_t sType;
  void* pNext;
  VkPhysicalDeviceFeatures features;
};

struct VkPhysicalDeviceVulkan12Features {
  int32_t sType;
  void* pNext;
  VkBool32 samplerMirrorClampToEdge;
  VkBool32 drawIndirectCount;
  VkBool32 storageBuffer8BitAccess;
  VkBool32 uniformAndStorageBuffer8BitAccess;
  VkBool32 storagePushConstant8;
  VkBool32 shaderBufferInt64Atomics;
  VkBool32 shaderSharedInt64Atomics;
  VkBool32 shaderFloat16;
  VkBool32 shaderInt8;
  VkBool32 descriptorIndexing;
  VkBool32 shaderInputAttachmentArrayDynamicIndexing;
  VkBool32 shaderUniformTexelBufferArrayDynamicIndexing;
  VkBool32 shaderStorageTexelBufferArrayDynamicIndexing;
  VkBool32 shaderUniformBufferArrayNonUniformIndexing;
  VkBool32 shaderSampledImageArrayNonUniformIndexing;
  VkBool32 shaderStorageBufferArrayNonUniformIndexing;
  VkBool32 shaderStorageImageArrayNonUniformIndexing;
  VkBool32 shaderInputAttachmentArrayNonUniformIndexing;
  VkBool32 shaderUniformTexelBufferArrayNonUniformIndexing;
  VkBool32 shaderStorageTexelBufferArrayNonUniformIndexing;
  VkBool32 descriptorBindingUniformBufferUpdateAfterBind;
  VkBool32 descriptorBindingSampledImageUpdateAfterBind;
  VkBool32 descriptorBindingStorageImageUpdateAfterBind;
  VkBool32 descriptorBindingStorageBufferUpdateAfterBind;
  VkBool32 descriptorBindingUniformTexelBufferUpdateAfterBind;
  VkBool32 descriptorBindingStorageTexelBufferUpdateAfterBind;
  VkBool32 descriptorBindingUpdateUnusedWhilePending;
  VkBool32 descriptorBindingPartiallyBound;
  VkBool32 descriptorBindingVariableDescriptorCount;
  VkBool32 runtimeDescriptorArray;
  VkBool32 samplerFilterMinmax;
  VkBool32 scalarBlockLayout;
  VkBool32 imagelessFramebuffer;
  VkBool32 uniformBufferStandardLayout;
  VkBool32 shaderSubgroupExtendedTypes;
  VkBool32 separateDepthStencilLayouts;
  VkBool32 hostQueryReset;
  VkBool32 timelineSemaphore;
  VkBool32 bufferDeviceAddress;
  VkBool32 bufferDeviceAddressCaptureReplay;
  VkBool32 bufferDeviceAddressMultiDevice;
  VkBool32 vulkanMemoryModel;
  VkBool32 vulkanMemoryModelDeviceScope;
  VkBool32 vulkanMemoryModelAvailabilityVisibilityChains;
  VkBool32 shaderOutputViewportIndex;
  VkBool32 shaderOutputLayer;
  VkBool32 subgroupBroadcastDynamicId;
};

struct VkPhysicalDeviceVulkan13Features {
  int32_t sType;
  void* pNext;
  VkBool32 robustImageAccess;
  VkBool32 inlineUniformBlock;
  VkBool32 descriptorBindingInlineUniformBlockUpdateAfterBind;
  VkBool32 pipelineCreationCacheControl;
  VkBool32 privateData;
  VkBool32 shaderDemoteToHelperInvocation;
  VkBool32 shaderTerminateInvocation;
  VkBool32 subgroupSizeControl;
  VkBool32 computeFullSubgroups;
  VkBool32 synchronization2;
  VkBool32 textureCompressionASTC_HDR;
  VkBool32 shaderZeroInitializeWorkgroupMemory;
  VkBool32 dynamicRendering;
  VkBool32 shaderIntegerDotProduct;
  VkBool32 maintenance4;
};

struct VkPhysicalDeviceRobustness2FeaturesEXT {
  int32_t sType;
  void* pNext;
  VkBool32 robustBufferAccess2;
  VkBool32 robustImageAccess2;
  VkBool32 nullDescriptor;
};

struct VkPhysicalDeviceProperties2 {
  int32_t sType;
  void* pNext;
  VkPhysicalDeviceProperties properties;
};

struct VkPhysicalDeviceDriverProperties {
  int32_t sType;
  void* pNext;
  uint32_t driverID;
  char driverName[256];
  char driverInfo[256];
  uint8_t conformanceVersion[4];
};

struct VkQueueFamilyProperties {
  uint32_t queueFlags;
  uint32_t queueCount;
  uint32_t timestampValidBits;
  uint32_t minImageTransferGranularity[3];
};

struct VkPhysicalDeviceImageRobustnessFeatures {
  int32_t sType;
  void* pNext;
  VkBool32 robustImageAccess;
};

struct VkPhysicalDeviceAttachmentFeedbackLoopLayoutFeaturesEXT {
  int32_t sType;
  void* pNext;
  VkBool32 attachmentFeedbackLoopLayout;
};

struct VkPhysicalDeviceRasterizationOrderAttachmentAccessFeaturesEXT {
  int32_t sType;
  void* pNext;
  VkBool32 rasterizationOrderColorAttachmentAccess;
  VkBool32 rasterizationOrderDepthAttachmentAccess;
  VkBool32 rasterizationOrderStencilAttachmentAccess;
};

bool read_sysfs_long(const char* path, long* out) {
  FILE* f = fopen(path, "r");
  if (!f) return false;
  long v = 0;
  const bool ok = fscanf(f, "%ld", &v) == 1 && v > 0;
  fclose(f);
  if (ok) *out = v;
  return ok;
}

bool contains_ci(const std::string& hay, const char* needle) {
  std::string h = hay;
  std::string n = needle;
  for (char& c : h) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));
  for (char& c : n) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));
  return h.find(n) != std::string::npos;
}

uint32_t estimate_cores_from_name(const std::string& name) {
  // Parse "MC4", "MC6", "MC10", "MC12" on Arm Mali names.
  std::string lower = name;
  for (char& c : lower) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));
  size_t pos = lower.find("mc");
  if (pos != std::string::npos && pos + 2 < lower.size() && isdigit(static_cast<unsigned char>(lower[pos + 2]))) {
    return static_cast<uint32_t>(strtoul(lower.c_str() + pos + 2, nullptr, 10));
  }
  return 0;
}

cpu_set_t mask_from_list(const std::vector<int>& cpus, uint32_t online_cores) {
  cpu_set_t set;
  CPU_ZERO(&set);
  for (int c : cpus) {
    if (c >= 0 && c < CPU_SETSIZE) CPU_SET(c, &set);
  }
  if (CPU_COUNT(&set) == 0) {
    const uint32_t n = std::max<uint32_t>(1, std::min<uint32_t>(online_cores, CPU_SETSIZE));
    for (uint32_t i = 0; i < n; ++i) CPU_SET(static_cast<int>(i), &set);
  }
  if (CPU_COUNT(&set) == 0) CPU_SET(0, &set);
  return set;
}

}  // namespace

cpu_set_t CpuTopology::performance_mask() const {
  std::vector<int> perf = prime_cores;
  perf.insert(perf.end(), big_cores.begin(), big_cores.end());
  return mask_from_list(perf, online_cores);
}

cpu_set_t CpuTopology::efficiency_mask() const {
  if (!little_cores.empty()) return mask_from_list(little_cores, online_cores);
  return mask_from_list(big_cores, online_cores);
}

std::string CpuTopology::summary() const {
  char buf[128];
  if (heterogeneous) {
    if (!prime_cores.empty()) {
      snprintf(buf, sizeof buf, "%zuP+%zuB+%zuL (%u cores)", prime_cores.size(), big_cores.size(),
               little_cores.size(), online_cores);
    } else {
      snprintf(buf, sizeof buf, "%zuB+%zuL (%u cores)", big_cores.size(), little_cores.size(), online_cores);
    }
  } else {
    snprintf(buf, sizeof buf, "%u homogeneous cores", std::max<uint32_t>(1, online_cores));
  }
  return buf;
}

VulkanCapsProbe DeviceProfile::probe_vulkan() {
  VulkanCapsProbe out;
  void* lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
  if (!lib) lib = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
  if (!lib) return out;

  using PfnGetInstProc = void* (*)(VkInstance, const char*);
  using PfnCreateInst = VkResult (*)(const VkInstanceCreateInfo*, const void*, VkInstance*);
  using PfnDestroyInst = void (*)(VkInstance, const void*);
  using PfnEnumDevs = VkResult (*)(VkInstance, uint32_t*, VkPhysicalDevice*);
  using PfnGetProps = void (*)(VkPhysicalDevice, VkPhysicalDeviceProperties*);
  using PfnEnumExts = VkResult (*)(VkPhysicalDevice, const char*, uint32_t*, VkExtensionProperties*);
  using PfnGetFeats = void (*)(VkPhysicalDevice, VkPhysicalDeviceFeatures*);
  using PfnGetFeats2 = void (*)(VkPhysicalDevice, VkPhysicalDeviceFeatures2*);
  using PfnGetProps2 = void (*)(VkPhysicalDevice, VkPhysicalDeviceProperties2*);
  using PfnGetQueues = void (*)(VkPhysicalDevice, uint32_t*, VkQueueFamilyProperties*);

  auto get_proc = reinterpret_cast<PfnGetInstProc>(dlsym(lib, "vkGetInstanceProcAddr"));
  if (!get_proc) { dlclose(lib); return out; }
  auto create_inst = reinterpret_cast<PfnCreateInst>(get_proc(nullptr, "vkCreateInstance"));
  if (!create_inst) { dlclose(lib); return out; }

  VkApplicationInfo app{};
  app.sType = 0;  // VK_STRUCTURE_TYPE_APPLICATION_INFO
  app.pApplicationName = "iDroidProbe";
  app.apiVersion = kVkApi13;
  VkInstanceCreateInfo ici{};
  ici.sType = 1;  // VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO
  ici.pApplicationInfo = &app;

  VkInstance inst = nullptr;
  if (create_inst(&ici, nullptr, &inst) != 0 || !inst) {
    app.apiVersion = kVkApi11;
    if (create_inst(&ici, nullptr, &inst) != 0 || !inst) {
      dlclose(lib);
      return out;
    }
  }

  auto destroy_inst = reinterpret_cast<PfnDestroyInst>(get_proc(inst, "vkDestroyInstance"));
  auto enum_devs = reinterpret_cast<PfnEnumDevs>(get_proc(inst, "vkEnumeratePhysicalDevices"));
  auto get_props = reinterpret_cast<PfnGetProps>(get_proc(inst, "vkGetPhysicalDeviceProperties"));
  auto enum_exts = reinterpret_cast<PfnEnumExts>(get_proc(inst, "vkEnumerateDeviceExtensionProperties"));
  auto get_feats = reinterpret_cast<PfnGetFeats>(get_proc(inst, "vkGetPhysicalDeviceFeatures"));
  auto get_feats2 = reinterpret_cast<PfnGetFeats2>(get_proc(inst, "vkGetPhysicalDeviceFeatures2"));
  auto get_props2 = reinterpret_cast<PfnGetProps2>(get_proc(inst, "vkGetPhysicalDeviceProperties2"));
  auto get_queues =
      reinterpret_cast<PfnGetQueues>(get_proc(inst, "vkGetPhysicalDeviceQueueFamilyProperties"));

  uint32_t dev_count = 0;
  if (enum_devs && enum_devs(inst, &dev_count, nullptr) == 0 && dev_count > 0) {
    std::vector<VkPhysicalDevice> devs(dev_count);
    if (enum_devs(inst, &dev_count, devs.data()) == 0 && devs[0] && get_props) {
      VkPhysicalDevice dev = devs[0];
      VkPhysicalDeviceProperties props{};
      get_props(dev, &props);
      out.probed = true;
      out.device_count = dev_count;
      out.vendor_id = props.vendorID;
      out.device_id = props.deviceID;
      out.driver_version = props.driverVersion;
      out.api_version = props.apiVersion;
      out.device_name = props.deviceName;
      memcpy(out.pipeline_cache_uuid, props.pipelineCacheUUID, sizeof(out.pipeline_cache_uuid));
      out.vulkan_1_1 = props.apiVersion >= kVkApi11;
      out.estimated_shader_cores = estimate_cores_from_name(out.device_name);

      std::set<std::string> exts;
      uint32_t ext_count = 0;
      if (enum_exts && enum_exts(dev, nullptr, &ext_count, nullptr) == 0 && ext_count > 0) {
        std::vector<VkExtensionProperties> ext_list(ext_count);
        if (enum_exts(dev, nullptr, &ext_count, ext_list.data()) == 0) {
          for (const auto& e : ext_list) exts.insert(e.extensionName);
        }
      }

      const bool has_rob2 = exts.count("VK_EXT_robustness2") > 0;
      const bool has_img_rob = exts.count("VK_EXT_image_robustness") > 0;
      const bool has_afl = exts.count("VK_EXT_attachment_feedback_loop_layout") > 0;
      const bool has_roaa = exts.count("VK_EXT_rasterization_order_attachment_access") > 0 ||
                            exts.count("VK_ARM_rasterization_order_attachment_access") > 0;
      out.tile_image_extension = exts.count("VK_EXT_shader_tile_image") > 0;
      if (get_props2 && out.vulkan_1_1) {
        VkPhysicalDeviceDriverProperties drv{};
        drv.sType = 1000196000;  // VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES
        VkPhysicalDeviceProperties2 props2{};
        props2.sType = 1000059001;  // VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2
        props2.pNext = &drv;
        get_props2(dev, &props2);
        out.driver_properties_queried = true;
        out.driver_id = drv.driverID;
        drv.driverName[sizeof drv.driverName - 1] = 0;
        out.driver_name = drv.driverName;
      }
      if (get_queues) {
        uint32_t q_count = 0;
        get_queues(dev, &q_count, nullptr);
        if (q_count > 0 && q_count <= 64) {
          std::vector<VkQueueFamilyProperties> families(q_count);
          get_queues(dev, &q_count, families.data());
          out.queue_families = q_count;
          for (const auto& q : families) {
            if (q.queueFlags & 0x1) out.graphics_queues += q.queueCount;  // VK_QUEUE_GRAPHICS_BIT
            if (q.queueFlags & 0x2) out.compute_queues += q.queueCount;   // VK_QUEUE_COMPUTE_BIT
          }
        }
      }
      out.calibrated_timestamps = exts.count("VK_EXT_calibrated_timestamps") > 0 ||
                                  exts.count("VK_KHR_calibrated_timestamps") > 0;
      out.dynamic_rendering_local_read = exts.count("VK_KHR_dynamic_rendering_local_read") > 0;

      if (get_feats2 && out.vulkan_1_1) {
        VkPhysicalDeviceFeatures2 f2{};
        f2.sType = 1000059000;  // VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2
        void** tail = &f2.pNext;

        VkPhysicalDeviceVulkan12Features f12{};
        f12.sType = 51;  // VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES
        if (props.apiVersion >= kVkApi12) { *tail = &f12; tail = &f12.pNext; }

        VkPhysicalDeviceVulkan13Features f13{};
        f13.sType = 53;  // VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES
        if (props.apiVersion >= kVkApi13) { *tail = &f13; tail = &f13.pNext; }

        VkPhysicalDeviceRobustness2FeaturesEXT rob2{};
        rob2.sType = 1000286000;
        if (has_rob2) { *tail = &rob2; tail = &rob2.pNext; }

        VkPhysicalDeviceImageRobustnessFeatures img_rob{};
        img_rob.sType = 1000335000;  // VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_ROBUSTNESS_FEATURES
        if (props.apiVersion < kVkApi13 && has_img_rob) { *tail = &img_rob; tail = &img_rob.pNext; }

        VkPhysicalDeviceAttachmentFeedbackLoopLayoutFeaturesEXT afl{};
        afl.sType = 1000339000;
        if (has_afl) { *tail = &afl; tail = &afl.pNext; }

        VkPhysicalDeviceRasterizationOrderAttachmentAccessFeaturesEXT roaa{};
        roaa.sType = 1000342000;
        if (has_roaa) { *tail = &roaa; tail = &roaa.pNext; }

        get_feats2(dev, &f2);
        out.core_features_queried = out.extended_features_queried = true;
        out.shader_int64 = f2.features.shaderInt64 != 0;
        out.logic_op = f2.features.logicOp != 0;
        out.dual_src_blend = f2.features.dualSrcBlend != 0;
        out.shader_tess_geom_point_size = f2.features.shaderTessellationAndGeometryPointSize != 0;

        out.timeline_semaphore = (props.apiVersion >= kVkApi12 && f12.timelineSemaphore != 0) ||
                                 exts.count("VK_KHR_timeline_semaphore") > 0;
        out.buffer_device_address = (props.apiVersion >= kVkApi12 && f12.bufferDeviceAddress != 0) ||
                                    exts.count("VK_KHR_buffer_device_address") > 0;
        out.shader_output_viewport_index = props.apiVersion >= kVkApi12 && f12.shaderOutputViewportIndex != 0;
        out.shader_output_layer = props.apiVersion >= kVkApi12 && f12.shaderOutputLayer != 0;
        out.synchronization2 = (props.apiVersion >= kVkApi13 && f13.synchronization2 != 0) ||
                               exts.count("VK_KHR_synchronization2") > 0;
        out.dynamic_rendering = (props.apiVersion >= kVkApi13 && f13.dynamicRendering != 0) ||
                                exts.count("VK_KHR_dynamic_rendering") > 0;
        out.descriptor_indexing = props.apiVersion >= kVkApi12 && f12.descriptorIndexing != 0;
        out.null_descriptor = has_rob2 && rob2.nullDescriptor != 0;
        out.robust_image_access2 = has_rob2 && rob2.robustImageAccess2 != 0;
        out.robust_image_access = (props.apiVersion >= kVkApi13 && f13.robustImageAccess != 0) ||
                                  (has_img_rob && img_rob.robustImageAccess != 0);
        out.attachment_feedback_loop_layout = has_afl && afl.attachmentFeedbackLoopLayout != 0;
        out.rasterization_order_attachment_access = has_roaa && roaa.rasterizationOrderColorAttachmentAccess != 0;
      } else if (get_feats) {
        VkPhysicalDeviceFeatures f{};
        get_feats(dev, &f);
        out.core_features_queried = true;
        out.shader_int64 = f.shaderInt64 != 0;
        out.logic_op = f.logicOp != 0;
        out.dual_src_blend = f.dualSrcBlend != 0;
        out.shader_tess_geom_point_size = f.shaderTessellationAndGeometryPointSize != 0;
        out.timeline_semaphore = exts.count("VK_KHR_timeline_semaphore") > 0;
        out.buffer_device_address = exts.count("VK_KHR_buffer_device_address") > 0;
        out.synchronization2 = exts.count("VK_KHR_synchronization2") > 0;
      }
    }
  }

  if (destroy_inst) destroy_inst(inst, nullptr);
  dlclose(lib);
  return out;
}

uint64_t DeviceProfile::probe_ram_mb() {
  FILE* f = fopen("/proc/meminfo", "r");
  if (!f) return 8192;
  char line[256];
  uint64_t total_kb = 0;
  while (fgets(line, sizeof line, f)) {
    if (sscanf(line, "MemTotal: %llu kB", reinterpret_cast<unsigned long long*>(&total_kb)) == 1) break;
  }
  fclose(f);
  return total_kb > 0 ? (total_kb / 1024ull) : 8192;
}

CpuTopology DeviceProfile::probe_cpu_topology() {
  CpuTopology topo;
  long ncpu = sysconf(_SC_NPROCESSORS_CONF);
  if (ncpu < 1) ncpu = 1;
  if (ncpu > CPU_SETSIZE) ncpu = CPU_SETSIZE;
  topo.online_cores = static_cast<uint32_t>(ncpu);

  std::vector<std::pair<int, long>> scores;
  scores.reserve(static_cast<size_t>(ncpu));
  for (int i = 0; i < ncpu; ++i) {
    char p1[128], p2[128];
    snprintf(p1, sizeof p1, "/sys/devices/system/cpu/cpu%d/cpu_capacity", i);
    snprintf(p2, sizeof p2, "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", i);
    long score = 0;
    if (read_sysfs_long(p1, &score) || read_sysfs_long(p2, &score)) {
      scores.emplace_back(i, score);
    }
  }
  if (scores.size() < 2) {
    for (int i = 0; i < ncpu; ++i) topo.big_cores.push_back(i);
    topo.heterogeneous = false;
    return topo;
  }

  std::set<long> distinct;
  for (const auto& kv : scores) distinct.insert(kv.second);
  if (distinct.size() <= 1) {
    for (const auto& kv : scores) topo.big_cores.push_back(kv.first);
    topo.heterogeneous = false;
    return topo;
  }

  std::vector<long> levels(distinct.begin(), distinct.end());  // sorted ascending
  const long min_score = levels.front();
  const long max_score = levels.back();

  // All-Big SoC guard (e.g. Dimensity 9300/9400, Snapdragon 8 Elite): if the slowest core
  // has >= 80% capacity of the fastest core, keep all cores unpinned so Android EAS balances thermals.
  if (min_score * 100 >= max_score * 80) {
    topo.is_all_big_soc = true;
    topo.heterogeneous = false;
    for (const auto& kv : scores) topo.big_cores.push_back(kv.first);
    return topo;
  }

  topo.heterogeneous = true;
  if (levels.size() >= 3) {
    // 3-tier topology (e.g., 1+3+4 Snapdragon, 2+2+4 Tensor, 1+2+3+2 Exynos):
    // top tier = Prime, middle tiers = Big, lowest tier = Little.
    for (const auto& kv : scores) {
      if (kv.second == max_score) topo.prime_cores.push_back(kv.first);
      else if (kv.second == min_score) topo.little_cores.push_back(kv.first);
      else topo.big_cores.push_back(kv.first);
    }
  } else {
    // 2-tier topology (e.g., 2x Cortex-A715 + 6x Cortex-A510 Dimensity 7200 Pro).
    for (const auto& kv : scores) {
      if (kv.second == max_score) topo.big_cores.push_back(kv.first);
      else topo.little_cores.push_back(kv.first);
    }
  }
  return topo;
}

StorageTier DeviceProfile::probe_storage_tier(const char* probe_dir) {
  if (!probe_dir || !probe_dir[0]) return StorageTier::kFastUfs;
  char path[512];
  snprintf(path, sizeof path, "%s/.idroid-io-probe", probe_dir);
  int fd = open(path, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  if (fd < 0) return StorageTier::kFastUfs;
  std::vector<uint8_t> block(4096, 0x5A);
  for (int i = 0; i < 8; ++i) {
    if (write(fd, block.data(), block.size()) != static_cast<ssize_t>(block.size())) break;
  }
  (void)fsync(fd);
  struct timespec t0{}, t1{};
  clock_gettime(CLOCK_MONOTONIC, &t0);
  for (int i = 0; i < 8; ++i) {
    (void)pread(fd, block.data(), block.size(), static_cast<off_t>(((i * 5) % 8) * 4096));
  }
  clock_gettime(CLOCK_MONOTONIC, &t1);
  close(fd);
  unlink(path);
  const int64_t ns = (t1.tv_sec - t0.tv_sec) * 1000000000ll + (t1.tv_nsec - t0.tv_nsec);
  const int64_t avg_us = (ns / 8) / 1000;
  return avg_us > 250 ? StorageTier::kSlowFlash : StorageTier::kFastUfs;
}

uint32_t DeviceProfile::thermal_adjusted_glass_scale(uint32_t base_permille, int thermal_status, bool adaptive) {
  uint32_t clamped = std::max<uint32_t>(250, std::min<uint32_t>(1000, base_permille));
  if (!adaptive) return clamped;
  // Android AThermalManager status: 0=NONE, 1=LIGHT, 2=MODERATE, 3=SEVERE, 4=CRITICAL+
  if (thermal_status >= 3) return std::min<uint32_t>(clamped, 250);
  if (thermal_status == 2) return std::min<uint32_t>(clamped, 375);
  return clamped;
}

DeviceProfile DeviceProfile::resolve(const VulkanCapsProbe& vk, uint64_t total_ram_mb,
                                     const CpuTopology& cpu, StorageTier storage) {
  DeviceProfile p;
  p.vulkan = vk;
  p.total_ram_mb = total_ram_mb > 0 ? total_ram_mb : 8192;
  p.cpu = cpu;
  p.storage_tier = storage;
  p.ram_tier = p.total_ram_mb <= 10240 ? RamTier::kLowRam : RamTier::kStandardRam;
  p.enable_low_ram_daemons = (p.ram_tier == RamTier::kLowRam);
  p.aggressive_stat_cache = (storage == StorageTier::kSlowFlash) || (p.ram_tier == RamTier::kLowRam);

  const bool mandatory_ok = vk.probed && vk.vulkan_1_1 && vk.timeline_semaphore &&
                            vk.synchronization2 && vk.buffer_device_address && vk.shader_int64;
  if (!mandatory_ok) {
    p.gpu_tier = GpuTier::kTier0CpuFallback;
    p.attachment_read_mode = AttachmentReadMode::kTextureCopyFallback;
    p.recommended_surface_ram_mib = 0;
    p.recommended_upload_ring_mib = 64;
    p.recommended_refresh_hz = 60;
    p.liquid_glass_scale_permille = 500;
    p.use_dummy_null_descriptors = true;
    p.use_kawase_glass_replacement = false;
    p.use_transient_blur_attachments = false;
    if (!vk.probed) {
      p.reason = "Vulkan unavailable -> Tier 0 CPU";
    } else {
      std::string miss;
      auto add_miss = [&](bool ok, const char* name) {
        if (!ok) {
          if (!miss.empty()) miss += ", ";
          miss += name;
        }
      };
      add_miss(vk.vulkan_1_1, "vulkan>=1.1");
      add_miss(vk.timeline_semaphore, "timelineSemaphore");
      add_miss(vk.synchronization2, "synchronization2");
      add_miss(vk.buffer_device_address, "bufferDeviceAddress");
      add_miss(vk.shader_int64, "shaderInt64");
      p.reason = "missing mandatory Vulkan floor (" + miss + ") -> Tier 0 CPU";
    }
    return p;
  }

  p.use_dummy_null_descriptors = !vk.null_descriptor;
  // Mali-G715 v1.r54p3 shader compiler SIGSEGV mitigation (wgpu#10290): fall back to
  // Vulkan 1.3 / VK_EXT_image_robustness robustImageAccess when robustImageAccess2 is absent.
  p.use_robust_image_access_fallback = !vk.robust_image_access2 && vk.robust_image_access;

  const bool is_adreno_740 = vk.vendor_id == kVendorQualcomm && contains_ci(vk.device_name, "740");
  const bool is_mali = vk.vendor_id == kVendorArm || contains_ci(vk.device_name, "mali") ||
                       contains_ci(vk.device_name, "immortalis");
  const bool is_powervr = vk.vendor_id == kVendorImgTec || contains_ci(vk.device_name, "powervr");
  const bool is_xclipse = vk.vendor_id == kVendorAmd || vk.vendor_id == kVendorSamsung ||
                          contains_ci(vk.device_name, "xclipse");

  if (vk.attachment_feedback_loop_layout) {
    p.attachment_read_mode = AttachmentReadMode::kFeedbackLoop;
  } else if (is_mali && vk.rasterization_order_attachment_access) {
    p.attachment_read_mode = AttachmentReadMode::kRasterizationOrder;
  } else if (is_mali || is_powervr || !vk.attachment_feedback_loop_layout) {
    // Eliminates 73,662-pixel App Library corruption and luma_boost_lph aborts on Adreno 750/830, Mali, PowerVR.
    p.attachment_read_mode = AttachmentReadMode::kTextureCopyFallback;
  } else {
    p.attachment_read_mode = AttachmentReadMode::kSubpassInputDefault;
  }

  const bool missing_desktop_opt = !vk.null_descriptor || !vk.logic_op || !vk.dual_src_blend;
  const bool low_core_mobile = (vk.estimated_shader_cores > 0 && vk.estimated_shader_cores <= 4);

  if (is_powervr || low_core_mobile || missing_desktop_opt) {
    p.gpu_tier = GpuTier::kTier1ConstrainedMobile;
    p.recommended_refresh_hz = 60;
    p.liquid_glass_scale_permille = 500;
    p.wait_spin_us = 0;  // Zero-spin futex on Tier 1 to preserve thermal/power envelope.
    p.use_kawase_glass_replacement = true;
    p.use_transient_blur_attachments = true;
    // 8 GB phones share RAM with Android SystemUI/SurfaceFlinger/Vulkan driver; keeping pinned
    // surface RAM at 384 MiB and upload ring at 64 MiB prevents zRAM/LMK thrashing on boot.
    p.recommended_surface_ram_mib = (p.ram_tier == RamTier::kLowRam) ? 384 : 768;
    p.recommended_upload_ring_mib = (p.ram_tier == RamTier::kLowRam) ? 64 : 128;
    p.reason = "Constrained mobile Vulkan (missing nullDescriptor/logicOp/dualSrcBlend or <=4 cores) -> Tier 1";
  } else if (is_adreno_740 || !vk.attachment_feedback_loop_layout || is_xclipse) {
    p.gpu_tier = GpuTier::kTier2MidHighOrTurnip;
    p.prefer_turnip_loader = is_adreno_740;
    p.recommended_refresh_hz = (p.ram_tier == RamTier::kLowRam) ? 60 : 90;
    p.liquid_glass_scale_permille = is_mali ? 750 : 1000;
    p.wait_spin_us = 25;  // Bounded 25 us spin-before-futex on Tier 2.
    p.use_kawase_glass_replacement = false;
    p.use_transient_blur_attachments = true;
    p.recommended_surface_ram_mib = (p.ram_tier == RamTier::kLowRam) ? 384 : 1024;
    p.recommended_upload_ring_mib = is_xclipse ? 256 : ((p.ram_tier == RamTier::kLowRam) ? 64 : 128);
    p.reason = is_adreno_740 ? "Adreno 740 (prefer bundled Mesa Turnip) -> Tier 2"
                             : "Mid-high mobile Vulkan without feedback-loop layout -> Tier 2";
  } else {
    p.gpu_tier = GpuTier::kTier3Flagship;
    p.recommended_refresh_hz = (p.ram_tier == RamTier::kLowRam) ? 60 : 120;
    p.liquid_glass_scale_permille = 1000;
    p.wait_spin_us = 50;  // Bounded 50 us spin-before-futex on Tier 3 flagships.
    p.use_kawase_glass_replacement = false;
    p.use_transient_blur_attachments = false;
    p.recommended_surface_ram_mib = (p.ram_tier == RamTier::kLowRam) ? 512 : 1024;
    p.recommended_upload_ring_mib = 256;
    p.reason = "Flagship full-feature Vulkan -> Tier 3";
  }
  return p;
}

DeviceProfile DeviceProfile::detect_current(const char* probe_dir) {
  const VulkanCapsProbe vk = probe_vulkan();
  const uint64_t ram_mb = probe_ram_mb();
  const CpuTopology cpu = probe_cpu_topology();
  const StorageTier storage = probe_storage_tier(probe_dir);
  return resolve(vk, ram_mb, cpu, storage);
}

void DeviceProfile::export_env() const {
  // Never overwrite explicit user/Settings overrides passed on the environment.
  auto set_default = [](const char* k, const char* v) { setenv(k, v, 0); };
  char buf[32];
  snprintf(buf, sizeof buf, "%u", static_cast<unsigned>(gpu_tier));
  set_default("IDROID_GPU_TIER", buf);

  snprintf(buf, sizeof buf, "%.3f", static_cast<double>(liquid_glass_scale_permille) / 1000.0);
  set_default("IDROID_LIQUID_GLASS_SCALE", buf);

  const char* mode = "subpass";
  switch (attachment_read_mode) {
    case AttachmentReadMode::kFeedbackLoop: mode = "feedback"; break;
    case AttachmentReadMode::kRasterizationOrder: mode = "roaa"; break;
    case AttachmentReadMode::kTextureCopyFallback: mode = "copy"; break;
    case AttachmentReadMode::kSubpassInputDefault: mode = "subpass"; break;
  }
  set_default("IDROID_ATTACHMENT_READ_MODE", mode);
  set_default("IDROID_KAWASE_GLASS", use_kawase_glass_replacement ? "1" : "0");
  set_default("IDROID_TRANSIENT_BLUR", use_transient_blur_attachments ? "1" : "0");
  set_default("IDROID_CANONICAL_SAMPLERS", "1");
  set_default("IDROID_DUMMY_NULL_DESC", use_dummy_null_descriptors ? "1" : "0");
  set_default("IDROID_ROBUST_IMAGE_FALLBACK", use_robust_image_access_fallback ? "1" : "0");
  set_default("M2V_TIERED_FLOOR", "1");
  set_default("IDROID_ASYNC_PRESENT", "1");
  set_default("IDROID_ASYNC_RENDER_PSO", "1");
  set_default("IDROID_ALLOW_NON_COHERENT_IMPORT", "1");
  snprintf(buf, sizeof buf, "%u", wait_spin_us);
  set_default("IDROID_WAIT_SPIN_US", buf);
  snprintf(buf, sizeof buf, "%u", recommended_upload_ring_mib);
  set_default("IDROID_UPLOAD_RING_MIB", buf);
}

bool DeviceProfile::write_json(const char* path) const {
  if (!path || !path[0]) return false;
  char tmp_path[640];
  snprintf(tmp_path, sizeof tmp_path, "%s.%d.tmp", path, static_cast<int>(getpid()));
  int fd = open(tmp_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  if (fd < 0) return false;

  char uuid_hex[33];
  for (int i = 0; i < 16; ++i) {
    snprintf(uuid_hex + i * 2, 3, "%02x", static_cast<unsigned>(vulkan.pipeline_cache_uuid[i]));
  }
  uuid_hex[32] = '\0';

  std::string escaped_name;
  for (char c : vulkan.device_name) {
    if (c == '"' || c == '\\') escaped_name.push_back('\\');
    if (static_cast<unsigned char>(c) >= 0x20) escaped_name.push_back(c);
  }

  std::string escaped_driver;
  for (char c : custom_driver_name) {
    if (c == '"' || c == '\\') escaped_driver.push_back('\\');
    if (static_cast<unsigned char>(c) >= 0x20) escaped_driver.push_back(c);
  }

  const bool is_mali = vulkan.vendor_id == kVendorArm || contains_ci(vulkan.device_name, "mali") ||
                       contains_ci(vulkan.device_name, "immortalis");
  char json[3072];
  const int n = snprintf(
      json, sizeof json,
      "{\n"
      "  \"schema\": 3,\n"
      "  \"gpu_tier\": %u,\n"
      "  \"ram_tier\": \"%s\",\n"
      "  \"storage_tier\": \"%s\",\n"
      "  \"device_name\": \"%s\",\n"
      "  \"vendor_id\": \"0x%04x\",\n"
      "  \"driver_version\": \"0x%08x\",\n"
      "  \"api_version\": \"0x%08x\",\n"
      "  \"pipeline_cache_uuid\": \"%s\",\n"
      "  \"total_ram_mb\": %llu,\n"
      "  \"cpu_topology\": \"%s\",\n"
      "  \"is_all_big_soc\": %s,\n"
      "  \"null_descriptor\": %s,\n"
      "  \"robust_image_access2\": %s,\n"
      "  \"robust_image_access\": %s,\n"
      "  \"robust_image_access_fallback\": %s,\n"
      "  \"attachment_feedback_loop\": %s,\n"
      "  \"recommended_refresh_hz\": %u,\n"
      "  \"liquid_glass_scale_permille\": %u,\n"
      "  \"wait_spin_us\": %u,\n"
      "  \"surface_ram_mib\": %u,\n"
      "  \"upload_ring_mib\": %u,\n"
      "  \"custom_driver_mode\": \"%s\",\n"
      "  \"custom_driver_name\": \"%s\",\n"
      "  \"hw_video_enabled\": %s,\n"
      "  \"hw_video_h264\": %s,\n"
      "  \"hw_video_hevc\": %s,\n"
      "  \"p4_panvk_eligible\": %s,\n"
      "  \"p4_mediacodec_ready\": %s,\n"
      "  \"profile_device_count\": %u,\n"
      "  \"profile_driver_id\": %u,\n"
      "  \"profile_dynamic_rendering\": %s,\n"
      "  \"profile_descriptor_indexing\": %s,\n"
      "  \"profile_tile_image_extension\": %s,\n"
      "  \"profile_graphics_queues\": %u,\n"
      "  \"profile_compute_queues\": %u\n"
      "}\n",
      static_cast<unsigned>(gpu_tier),
      ram_tier == RamTier::kLowRam ? "LOW_RAM" : "STANDARD_RAM",
      storage_tier == StorageTier::kSlowFlash ? "SLOW_FLASH" : "FAST_UFS",
      escaped_name.c_str(),
      vulkan.vendor_id,
      vulkan.driver_version,
      vulkan.api_version,
      uuid_hex,
      static_cast<unsigned long long>(total_ram_mb),
      cpu.summary().c_str(),
      cpu.is_all_big_soc ? "true" : "false",
      vulkan.null_descriptor ? "true" : "false",
      vulkan.robust_image_access2 ? "true" : "false",
      vulkan.robust_image_access ? "true" : "false",
      use_robust_image_access_fallback ? "true" : "false",
      vulkan.attachment_feedback_loop_layout ? "true" : "false",
      recommended_refresh_hz,
      liquid_glass_scale_permille,
      wait_spin_us,
      recommended_surface_ram_mib,
      recommended_upload_ring_mib,
      custom_driver_mode.c_str(),
      escaped_driver.c_str(),
      hw_video_enabled ? "true" : "false",
      hw_video_h264 ? "true" : "false",
      hw_video_hevc ? "true" : "false",
      is_mali ? "true" : "false",
      (hw_video_h264 || hw_video_hevc) ? "true" : "false",
      vulkan.device_count, vulkan.driver_id,
      vulkan.dynamic_rendering ? "true" : "false",
      vulkan.descriptor_indexing ? "true" : "false",
      vulkan.tile_image_extension ? "true" : "false",
      vulkan.graphics_queues, vulkan.compute_queues);
  bool ok = false;
  if (n > 0 && static_cast<size_t>(n) < sizeof(json)) {
    const ssize_t written = write(fd, json, static_cast<size_t>(n));
    ok = (written == n) && (fsync(fd) == 0);
  }
  close(fd);
  if (!ok || rename(tmp_path, path) != 0) {
    unlink(tmp_path);
    return false;
  }
  return true;
}

std::string DeviceProfile::describe() const {
  char buf[512];
  snprintf(buf, sizeof buf,
           "tier=%u gpu=\"%s\" vendor=0x%x ram=%lluMB(%s) cpu=%s storage=%s glass=%.2fx spin=%uus surface=%uMiB hz=%u (%s)",
           static_cast<unsigned>(gpu_tier),
           vulkan.device_name.empty() ? "none" : vulkan.device_name.c_str(),
           vulkan.vendor_id,
           static_cast<unsigned long long>(total_ram_mb),
           ram_tier == RamTier::kLowRam ? "LOW_RAM" : "STD",
           cpu.summary().c_str(),
           storage_tier == StorageTier::kSlowFlash ? "SLOW_FLASH" : "FAST_UFS",
           static_cast<double>(liquid_glass_scale_permille) / 1000.0,
           wait_spin_us,
           recommended_surface_ram_mib,
           recommended_refresh_hz,
           reason.c_str());
  return buf;
}

}  // namespace idroid::profile
