#include "video_mediacodec.h"

#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <algorithm>
#include <cctype>

namespace idroid::video {
namespace {

// Android NDK MediaCodec & ImageReader ABI constants (stable across API 29..36).
constexpr int32_t kAImageFormatYuv420888 = 0x23;
constexpr uint64_t kAhbUsageGpuSampledImage = 1ull << 8;     // AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE
constexpr uint64_t kAhbUsageComposerOverlay = 1ull << 11;    // AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY
constexpr int32_t kMediaOk = 0;
constexpr uint32_t kCodecBufferFlagConfig = 2;
constexpr uint32_t kCodecBufferFlagEos = 4;

struct AMediaCodecBufferInfoAbi {
  int32_t offset;
  int32_t size;
  int64_t presentationTimeUs;
  uint32_t flags;
};

struct MediaNdkApi {
  bool loaded = false;
  void* lib = nullptr;

  AMediaCodec* (*create_decoder_by_type)(const char* mime) = nullptr;
  int32_t (*get_name)(AMediaCodec*, char** out_name) = nullptr;
  void (*release_name)(AMediaCodec*, char* name) = nullptr;
  int32_t (*configure)(AMediaCodec*, const AMediaFormat*, ANativeWindow*, void*, uint32_t) = nullptr;
  int32_t (*start)(AMediaCodec*) = nullptr;
  int32_t (*stop)(AMediaCodec*) = nullptr;
  int32_t (*del_codec)(AMediaCodec*) = nullptr;
  ssize_t (*dequeue_input)(AMediaCodec*, int64_t timeout_us) = nullptr;
  uint8_t* (*get_input_buf)(AMediaCodec*, size_t idx, size_t* out_size) = nullptr;
  int32_t (*queue_input)(AMediaCodec*, size_t idx, size_t offset, size_t size,
                         uint64_t time_us, uint32_t flags) = nullptr;
  ssize_t (*dequeue_output)(AMediaCodec*, AMediaCodecBufferInfoAbi* info, int64_t timeout_us) = nullptr;
  int32_t (*release_output)(AMediaCodec*, size_t idx, bool render) = nullptr;

  AMediaFormat* (*fmt_new)() = nullptr;
  int32_t (*fmt_delete)(AMediaFormat*) = nullptr;
  void (*fmt_set_string)(AMediaFormat*, const char* name, const char* value) = nullptr;
  void (*fmt_set_int32)(AMediaFormat*, const char* name, int32_t value) = nullptr;
  void (*fmt_set_buffer)(AMediaFormat*, const char* name, const void* data, size_t size) = nullptr;

  int32_t (*ir_new_with_usage)(int32_t width, int32_t height, int32_t format,
                               uint64_t usage, int32_t max_images, AImageReader** reader) = nullptr;
  int32_t (*ir_get_window)(AImageReader*, ANativeWindow** window) = nullptr;
  int32_t (*ir_acquire_latest)(AImageReader*, AImage** image) = nullptr;
  void (*ir_delete)(AImageReader*) = nullptr;
  int32_t (*img_get_hwbuf)(const AImage*, AHardwareBuffer** buffer) = nullptr;
  int32_t (*img_get_ts)(const AImage*, int64_t* ts_ns) = nullptr;
  void (*img_delete)(AImage*) = nullptr;
};

template <typename Fn>
bool load_sym(void* lib, const char* name, Fn* out) {
  *out = reinterpret_cast<Fn>(dlsym(lib, name));
  return *out != nullptr;
}

const MediaNdkApi& media_api() {
  static MediaNdkApi api = [] {
    MediaNdkApi a;
    a.lib = dlopen("libmediandk.so", RTLD_NOW | RTLD_LOCAL);
    if (!a.lib) return a;
    bool ok = true;
    ok &= load_sym(a.lib, "AMediaCodec_createDecoderByType", &a.create_decoder_by_type);
    ok &= load_sym(a.lib, "AMediaCodec_configure", &a.configure);
    ok &= load_sym(a.lib, "AMediaCodec_start", &a.start);
    ok &= load_sym(a.lib, "AMediaCodec_stop", &a.stop);
    ok &= load_sym(a.lib, "AMediaCodec_delete", &a.del_codec);
    ok &= load_sym(a.lib, "AMediaCodec_dequeueInputBuffer", &a.dequeue_input);
    ok &= load_sym(a.lib, "AMediaCodec_getInputBuffer", &a.get_input_buf);
    ok &= load_sym(a.lib, "AMediaCodec_queueInputBuffer", &a.queue_input);
    ok &= load_sym(a.lib, "AMediaCodec_dequeueOutputBuffer", &a.dequeue_output);
    ok &= load_sym(a.lib, "AMediaCodec_releaseOutputBuffer", &a.release_output);
    ok &= load_sym(a.lib, "AMediaFormat_new", &a.fmt_new);
    ok &= load_sym(a.lib, "AMediaFormat_delete", &a.fmt_delete);
    ok &= load_sym(a.lib, "AMediaFormat_setString", &a.fmt_set_string);
    ok &= load_sym(a.lib, "AMediaFormat_setInt32", &a.fmt_set_int32);
    ok &= load_sym(a.lib, "AMediaFormat_setBuffer", &a.fmt_set_buffer);
    ok &= load_sym(a.lib, "AImageReader_newWithUsage", &a.ir_new_with_usage);
    ok &= load_sym(a.lib, "AImageReader_getWindow", &a.ir_get_window);
    ok &= load_sym(a.lib, "AImageReader_acquireLatestImage", &a.ir_acquire_latest);
    ok &= load_sym(a.lib, "AImageReader_delete", &a.ir_delete);
    ok &= load_sym(a.lib, "AImage_getHardwareBuffer", &a.img_get_hwbuf);
    ok &= load_sym(a.lib, "AImage_delete", &a.img_delete);
    // Optional API 28+ introspection symbols.
    (void)load_sym(a.lib, "AMediaCodec_getName", &a.get_name);
    (void)load_sym(a.lib, "AMediaCodec_releaseName", &a.release_name);
    (void)load_sym(a.lib, "AImage_getTimestamp", &a.img_get_ts);
    a.loaded = ok;
    return a;
  }();
  return api;
}

const char* mime_for_codec(VideoCodec codec) {
  return codec == VideoCodec::kH265 ? "video/hevc" : "video/avc";
}

bool probe_single_codec(const MediaNdkApi& api, const char* mime, std::string* decoder_name) {
  if (!api.loaded) return false;
  AMediaCodec* c = api.create_decoder_by_type(mime);
  if (!c) return false;
  std::string name;
  if (api.get_name) {
    char* raw = nullptr;
    if (api.get_name(c, &raw) == kMediaOk && raw) {
      name = raw;
      if (api.release_name) api.release_name(c, raw);
      else free(raw);
    }
  }
  api.del_codec(c);
  if (decoder_name) *decoder_name = name;
  if (!name.empty() && is_software_codec_name(name.c_str())) {
    return false;
  }
  return true;
}

}  // namespace

bool is_software_codec_name(const char* name) {
  if (!name || !name[0]) return false;
  std::string low(name);
  for (char& ch : low) ch = static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
  return low.find("c2.android.") == 0 ||
         low.find("omx.google.") == 0 ||
         low.find(".sw.") != std::string::npos ||
         low.find("ffmpeg") != std::string::npos;
}

VkYcbcrImportSpec make_ycbcr_import_spec(ColorMatrix matrix, bool full_range) {
  VkYcbcrImportSpec spec;
  // VK_SAMPLER_YCBCR_MODEL_CONVERSION_YCBCR_709 = 2, _601 = 3.
  spec.ycbcr_model = (matrix == ColorMatrix::kBt601) ? 3u : 2u;
  // VK_SAMPLER_YCBCR_RANGE_ITU_FULL = 0, _ITU_NARROW = 1.
  spec.ycbcr_range = full_range ? 0u : 1u;
  // VK_CHROMA_LOCATION_MIDPOINT = 1.
  spec.chroma_loc = 1u;
  spec.min_filter = 1u;  // VK_FILTER_LINEAR
  spec.force_explicit_reconstruction = false;
  return spec;
}

HardwareVideoCaps probe_hardware_decoders(bool enabled_by_config) {
  HardwareVideoCaps caps;
  caps.enabled = enabled_by_config;
  const char* env_enable = getenv("IDROID_HW_VIDEO_DECODE");
  if (env_enable && strcmp(env_enable, "0") == 0) {
    caps.enabled = false;
    caps.detail = "disabled by IDROID_HW_VIDEO_DECODE=0";
    return caps;
  }
  const MediaNdkApi& api = media_api();
  caps.mediandk_available = api.loaded;
  if (!api.loaded) {
    caps.detail = "libmediandk.so unavailable -> CPU video decode fallback";
    return caps;
  }
  if (!caps.enabled) {
    caps.detail = "disabled by configuration -> CPU video decode fallback";
    return caps;
  }
  caps.h264_hw = probe_single_codec(api, "video/avc", &caps.h264_decoder);
  caps.hevc_hw = probe_single_codec(api, "video/hevc", &caps.hevc_decoder);
  if (caps.h264_hw || caps.hevc_hw) {
    caps.detail = "AMediaCodec zero-copy NV12 AHardwareBuffer ready";
  } else {
    caps.detail = "only software MediaCodec decoders found -> CPU fallback";
  }
  return caps;
}

MediaCodecNv12Session::~MediaCodecNv12Session() {
  close();
}

bool MediaCodecNv12Session::open(const VideoSessionConfig& cfg, std::string* fallback_reason) {
  close();
  config_ = cfg;

  if (cfg.bit_depth != 8) {
    cpu_fallbacks_.fetch_add(1, std::memory_order_relaxed);
    if (fallback_reason) *fallback_reason = "only 8-bit NV12 hardware decode is supported; falling back to CPU";
    return false;
  }
  if (cfg.width == 0 || cfg.height == 0 || cfg.width > 8192 || cfg.height > 8192) {
    cpu_fallbacks_.fetch_add(1, std::memory_order_relaxed);
    if (fallback_reason) *fallback_reason = "invalid video dimensions for hardware decoder";
    return false;
  }

  const MediaNdkApi& api = media_api();
  if (!api.loaded) {
    cpu_fallbacks_.fetch_add(1, std::memory_order_relaxed);
    if (fallback_reason) *fallback_reason = "libmediandk.so symbols unavailable";
    return false;
  }

  const uint64_t usage = kAhbUsageGpuSampledImage | kAhbUsageComposerOverlay;
  const int32_t ring = static_cast<int32_t>(std::max<uint32_t>(2, std::min<uint32_t>(cfg.ring_depth, 8)));
  if (api.ir_new_with_usage(static_cast<int32_t>(cfg.width), static_cast<int32_t>(cfg.height),
                            kAImageFormatYuv420888, usage, ring, &reader_) != kMediaOk ||
      !reader_) {
    cpu_fallbacks_.fetch_add(1, std::memory_order_relaxed);
    if (fallback_reason) *fallback_reason = "AImageReader_newWithUsage(YUV_420_888) failed";
    close();
    return false;
  }

  if (api.ir_get_window(reader_, &window_) != kMediaOk || !window_) {
    cpu_fallbacks_.fetch_add(1, std::memory_order_relaxed);
    if (fallback_reason) *fallback_reason = "AImageReader_getWindow failed";
    close();
    return false;
  }

  const char* mime = mime_for_codec(cfg.codec);
  codec_ = api.create_decoder_by_type(mime);
  if (!codec_) {
    cpu_fallbacks_.fetch_add(1, std::memory_order_relaxed);
    if (fallback_reason) *fallback_reason = std::string("no AMediaCodec decoder for ") + mime;
    close();
    return false;
  }

  if (api.get_name) {
    char* raw_name = nullptr;
    if (api.get_name(codec_, &raw_name) == kMediaOk && raw_name) {
      const bool sw = is_software_codec_name(raw_name);
      if (api.release_name) api.release_name(codec_, raw_name);
      else free(raw_name);
      if (sw) {
        cpu_fallbacks_.fetch_add(1, std::memory_order_relaxed);
        if (fallback_reason) *fallback_reason = "rejected software Android decoder; using CPU fallback";
        close();
        return false;
      }
    }
  }

  AMediaFormat* fmt = api.fmt_new();
  if (!fmt) {
    cpu_fallbacks_.fetch_add(1, std::memory_order_relaxed);
    if (fallback_reason) *fallback_reason = "AMediaFormat_new failed";
    close();
    return false;
  }
  api.fmt_set_string(fmt, "mime", mime);
  api.fmt_set_int32(fmt, "width", static_cast<int32_t>(cfg.width));
  api.fmt_set_int32(fmt, "height", static_cast<int32_t>(cfg.height));
  api.fmt_set_int32(fmt, "low-latency", 1);
  if (cfg.csd0 && cfg.csd0_size > 0) {
    api.fmt_set_buffer(fmt, "csd-0", cfg.csd0, cfg.csd0_size);
  }
  if (cfg.csd1 && cfg.csd1_size > 0) {
    api.fmt_set_buffer(fmt, "csd-1", cfg.csd1, cfg.csd1_size);
  }

  const int32_t cfg_rc = api.configure(codec_, fmt, window_, nullptr, 0);
  api.fmt_delete(fmt);
  if (cfg_rc != kMediaOk) {
    cpu_fallbacks_.fetch_add(1, std::memory_order_relaxed);
    if (fallback_reason) *fallback_reason = "AMediaCodec_configure rejected NV12 surface";
    close();
    return false;
  }
  if (api.start(codec_) != kMediaOk) {
    cpu_fallbacks_.fetch_add(1, std::memory_order_relaxed);
    if (fallback_reason) *fallback_reason = "AMediaCodec_start failed";
    close();
    return false;
  }

  open_ = true;
  return true;
}

bool MediaCodecNv12Session::submit_access_unit(const uint8_t* data, size_t size, int64_t pts_us,
                                               bool is_codec_config, bool end_of_stream) {
  if (!open_ || !codec_) return false;
  const MediaNdkApi& api = media_api();
  const ssize_t in_idx = api.dequeue_input(codec_, 5000 /* 5ms */);
  if (in_idx < 0) return false;

  size_t buf_cap = 0;
  uint8_t* dst = api.get_input_buf(codec_, static_cast<size_t>(in_idx), &buf_cap);
  if (!dst || size > buf_cap) return false;
  if (data && size > 0) memcpy(dst, data, size);

  uint32_t flags = 0;
  if (is_codec_config) flags |= kCodecBufferFlagConfig;
  if (end_of_stream) flags |= kCodecBufferFlagEos;

  if (api.queue_input(codec_, static_cast<size_t>(in_idx), 0, size,
                      static_cast<uint64_t>(pts_us >= 0 ? pts_us : 0), flags) != kMediaOk) {
    return false;
  }

  // Drain any immediately available output buffers and render them onto AImageReader's surface
  // so zero-copy AHardwareBuffer frames become immediately acquirable.
  for (int i = 0; i < 4; ++i) {
    AMediaCodecBufferInfoAbi info{};
    const ssize_t out_idx = api.dequeue_output(codec_, &info, 0);
    if (out_idx >= 0) {
      const bool render = info.size > 0;
      (void)api.release_output(codec_, static_cast<size_t>(out_idx), render);
    } else {
      break;
    }
  }
  return true;
}

bool MediaCodecNv12Session::acquire_latest_frame(DecodedFrame* out_frame) {
  if (!open_ || !reader_ || !out_frame) return false;
  const MediaNdkApi& api = media_api();
  AImage* img = nullptr;
  if (api.ir_acquire_latest(reader_, &img) != kMediaOk || !img) {
    return false;
  }
  AHardwareBuffer* ahb = nullptr;
  if (api.img_get_hwbuf(img, &ahb) != kMediaOk || !ahb) {
    api.img_delete(img);
    return false;
  }
  int64_t ts_ns = 0;
  if (api.img_get_ts) (void)api.img_get_ts(img, &ts_ns);

  out_frame->image = img;
  out_frame->hardware_buffer = ahb;
  out_frame->pts_us = ts_ns / 1000;
  out_frame->width = config_.width;
  out_frame->height = config_.height;
  out_frame->ycbcr = make_ycbcr_import_spec(config_.color_matrix, config_.full_range);
  hw_frames_.fetch_add(1, std::memory_order_relaxed);
  return true;
}

void MediaCodecNv12Session::release_frame(DecodedFrame* frame) {
  if (!frame) return;
  if (frame->image) {
    const MediaNdkApi& api = media_api();
    if (api.img_delete) api.img_delete(frame->image);
    frame->image = nullptr;
  }
  frame->hardware_buffer = nullptr;
}

void MediaCodecNv12Session::close() {
  const MediaNdkApi& api = media_api();
  if (codec_) {
    if (open_ && api.stop) (void)api.stop(codec_);
    if (api.del_codec) (void)api.del_codec(codec_);
    codec_ = nullptr;
  }
  if (reader_) {
    if (api.ir_delete) api.ir_delete(reader_);
    reader_ = nullptr;
  }
  window_ = nullptr;
  open_ = false;
}

}  // namespace idroid::video
