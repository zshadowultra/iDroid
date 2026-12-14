// SPDX-License-Identifier: GPL-3.0-or-later
// Compile only on Android arm64 with -I. Compare the private probe to the NDK Vulkan ABI.
#include "gpu/host/device_profile.cpp"
#include <vulkan/vulkan_core.h>
#define MATCH(T) static_assert(sizeof(idroid::profile::T)==sizeof(T) && alignof(idroid::profile::T)==alignof(T))
MATCH(VkPhysicalDeviceProperties);
MATCH(VkPhysicalDeviceFeatures);
MATCH(VkPhysicalDeviceFeatures2);
MATCH(VkPhysicalDeviceVulkan12Features);
MATCH(VkPhysicalDeviceVulkan13Features);
MATCH(VkPhysicalDeviceProperties2);
MATCH(VkPhysicalDeviceDriverProperties);
MATCH(VkQueueFamilyProperties);
static_assert(offsetof(idroid::profile::VkPhysicalDeviceFeatures,shaderInt64)==offsetof(VkPhysicalDeviceFeatures,shaderInt64));
static_assert(offsetof(idroid::profile::VkPhysicalDeviceProperties, limits_and_sparse) ==
              offsetof(VkPhysicalDeviceProperties, limits));
