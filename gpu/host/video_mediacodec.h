// Zero-copy Android hardware video decode bridge (AMediaCodec -> AImageReader -> AHardwareBuffer NV12)
// for iDroid gpu-host.
//
// Scope:
//   - H.264 (video/avc) and H.265 (video/hevc), 8-bit 4:2:0 NV12 (AIMAGE_FORMAT_YUV_420_888)
//   - Zero-copy output to AHardwareBuffer with AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
//     AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY for direct Vulkan import via
//     VK_ANDROID_external_memory_android_hardware_buffer + VkSamplerYcbcrConversion
//   - Rejects software Android decoders (c2.android.*, OMX.google.*) and 10-bit profiles,
//     signaling an immediate safe fallback to reims-vgpu CPU decode.
#pragma once

#include <stdint.h>

#include <atomic>
#include <string>

struct AHardwareBuffer;
struct AImage;
struct AImageReader;
struct AMediaCodec;
struct AMediaFormat;
struct ANativeWindow;

namespace idroid::video {

enum class VideoCodec : uint32_t {
  kH264 = 0,
  kH265 = 1,
};

enum class ColorMatrix : uint32_t {
  kBt601 = 0,
  kBt709 = 1,
};

struct HardwareVideoCaps {
  bool mediandk_available = false;
  bool enabled = true;
  bool h264_hw = false;
  bool hevc_hw = false;
  std::string h264_decoder;
  std::string hevc_decoder;
  std::string detail;
};

struct VkYcbcrImportSpec {
  // Matches VK_ANDROID_external_memory_android_hardware_buffer + VkSamplerYcbcrConversionCreateInfo.
  uint32_t ycbcr_model = 2;   // VK_SAMPLER_YCBCR_MODEL_CONVERSION_YCBCR_709 (2) or 601 (3)
  uint32_t ycbcr_range = 1;   // VK_SAMPLER_YCBCR_RANGE_ITU_NARROW (1) or ITU_FULL (0)
  uint32_t chroma_loc = 1;    // VK_CHROMA_LOCATION_MIDPOINT (1)
  uint32_t min_filter = 1;    // VK_FILTER_LINEAR
  bool force_explicit_reconstruction = false;
};

struct DecodedFrame {
  AImage* image = nullptr;
  AHardwareBuffer* hardware_buffer = nullptr;  // Borrowed from image; valid until release_frame().
  int64_t pts_us = 0;
  uint32_t width = 0;
  uint32_t height = 0;
  VkYcbcrImportSpec ycbcr;
};

struct VideoSessionConfig {
  VideoCodec codec = VideoCodec::kH264;
  uint32_t width = 1280;
  uint32_t height = 720;
  uint32_t bit_depth = 8;
  uint32_t ring_depth = 4;
  ColorMatrix color_matrix = ColorMatrix::kBt709;
  bool full_range = false;
  const uint8_t* csd0 = nullptr;
  size_t csd0_size = 0;
  const uint8_t* csd1 = nullptr;
  size_t csd1_size = 0;
};

// Returns true if a MediaCodec name is a known software decoder that should be bypassed
// in favor of reims-vgpu's direct CPU fallback path.
bool is_software_codec_name(const char* name);

// Probes libmediandk.so availability and hardware H.264 / H.265 8-bit NV12 decoder readiness.
HardwareVideoCaps probe_hardware_decoders(bool enabled_by_config = true);

// Builds a Vulkan VkSamplerYcbcrConversion import specification for an NV12 AHardwareBuffer.
VkYcbcrImportSpec make_ycbcr_import_spec(ColorMatrix matrix, bool full_range);

class MediaCodecNv12Session {
 public:
  MediaCodecNv12Session() = default;
  ~MediaCodecNv12Session();

  MediaCodecNv12Session(const MediaCodecNv12Session&) = delete;
  MediaCodecNv12Session& operator=(const MediaCodecNv12Session&) = delete;

  // Opens an 8-bit NV12 hardware decoder session bound to an AImageReader surface.
  // Returns false (with fallback_reason) when hardware decode is unavailable or unsupported
  // (e.g. 10-bit HEVC Main10), signaling the caller to fall back cleanly to CPU decode.
  bool open(const VideoSessionConfig& cfg, std::string* fallback_reason = nullptr);

  // Submits one Annex-B access unit (NALU frame) to the hardware decoder.
  bool submit_access_unit(const uint8_t* data, size_t size, int64_t pts_us,
                          bool is_codec_config = false, bool end_of_stream = false);

  // Acquires the latest decoded zero-copy AHardwareBuffer NV12 frame if ready.
  bool acquire_latest_frame(DecodedFrame* out_frame);

  // Releases a previously acquired DecodedFrame back to the AImageReader ring.
  void release_frame(DecodedFrame* frame);

  // Stops and destroys AMediaCodec and AImageReader cleanly.
  void close();

  bool is_open() const { return open_; }
  uint64_t hw_frames() const { return hw_frames_.load(std::memory_order_relaxed); }
  uint64_t cpu_fallbacks() const { return cpu_fallbacks_.load(std::memory_order_relaxed); }

 private:
  AMediaCodec* codec_ = nullptr;
  AImageReader* reader_ = nullptr;
  ANativeWindow* window_ = nullptr;
  VideoSessionConfig config_{};
  bool open_ = false;
  std::atomic<uint64_t> hw_frames_{0};
  std::atomic<uint64_t> cpu_fallbacks_{0};
};

}  // namespace idroid::video
