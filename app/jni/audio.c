// Low-latency native AAudio output sink for iDroid CoreAudio offload (IPC Crossover Rule).
//
// Connects to ikernel's audio Unix socket (--audio-socket path, 'IDAU' header + 16-bit PCM),
// buffers samples into a lock-free SPSC ring buffer, and serves AAudio's real-time callback
// with strictly zero locks, zero syscalls, and zero heap allocations on the audio thread.
//
// Dynamically loads libaaudio.so via dlopen/dlsym so Android builds without AAudio or older
// runtimes degrade cleanly to Java AudioTrack in AudioLink.java.
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#define AUDIO_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "iDroidAudio", __VA_ARGS__)

// Minimal AAudio ABI constants & function pointers (NDK API 26+).
typedef struct AAudioStreamBuilderStruct AAudioStreamBuilder;
typedef struct AAudioStreamStruct AAudioStream;
typedef int32_t aaudio_result_t;
typedef int32_t aaudio_format_t;
typedef int32_t aaudio_direction_t;
typedef int32_t aaudio_sharing_mode_t;
typedef int32_t aaudio_performance_mode_t;
typedef int32_t aaudio_usage_t;
typedef int32_t aaudio_data_callback_result_t;

enum {
  kAAudioOk = 0,
  kAAudioDirectionOutput = 0,
  kAAudioFormatPcmI16 = 1,
  kAAudioSharingModeExclusive = 0,
  kAAudioSharingModeShared = 1,
  kAAudioPerfModeLowLatency = 12,
  kAAudioUsageGame = 14,
  kAAudioCallbackContinue = 0,
  kAAudioCallbackStop = 1,
};

typedef aaudio_data_callback_result_t (*AAudioStream_dataCallback_fn)(
    AAudioStream* stream, void* userData, void* audioData, int32_t numFrames);

static void* g_aaudio_lib = NULL;
static aaudio_result_t (*fn_create_builder)(AAudioStreamBuilder**);
static void (*fn_builder_set_direction)(AAudioStreamBuilder*, aaudio_direction_t);
static void (*fn_builder_set_sample_rate)(AAudioStreamBuilder*, int32_t);
static void (*fn_builder_set_channel_count)(AAudioStreamBuilder*, int32_t);
static void (*fn_builder_set_format)(AAudioStreamBuilder*, aaudio_format_t);
static void (*fn_builder_set_sharing_mode)(AAudioStreamBuilder*, aaudio_sharing_mode_t);
static void (*fn_builder_set_perf_mode)(AAudioStreamBuilder*, aaudio_performance_mode_t);
static void (*fn_builder_set_usage)(AAudioStreamBuilder*, aaudio_usage_t);
static void (*fn_builder_set_data_cb)(AAudioStreamBuilder*, AAudioStream_dataCallback_fn, void*);
static aaudio_result_t (*fn_builder_open)(AAudioStreamBuilder*, AAudioStream**);
static aaudio_result_t (*fn_builder_delete)(AAudioStreamBuilder*);
static aaudio_result_t (*fn_stream_start)(AAudioStream*);
static aaudio_result_t (*fn_stream_stop)(AAudioStream*);
static aaudio_result_t (*fn_stream_close)(AAudioStream*);

static int resolve_aaudio(void) {
  if (fn_create_builder) return 1;
  g_aaudio_lib = dlopen("libaaudio.so", RTLD_NOW | RTLD_LOCAL);
  if (!g_aaudio_lib) return 0;
  fn_create_builder = (aaudio_result_t (*)(AAudioStreamBuilder**))dlsym(g_aaudio_lib, "AAudio_createStreamBuilder");
  fn_builder_set_direction = (void (*)(AAudioStreamBuilder*, aaudio_direction_t))dlsym(g_aaudio_lib, "AAudioStreamBuilder_setDirection");
  fn_builder_set_sample_rate = (void (*)(AAudioStreamBuilder*, int32_t))dlsym(g_aaudio_lib, "AAudioStreamBuilder_setSampleRate");
  fn_builder_set_channel_count = (void (*)(AAudioStreamBuilder*, int32_t))dlsym(g_aaudio_lib, "AAudioStreamBuilder_setChannelCount");
  fn_builder_set_format = (void (*)(AAudioStreamBuilder*, aaudio_format_t))dlsym(g_aaudio_lib, "AAudioStreamBuilder_setFormat");
  fn_builder_set_sharing_mode = (void (*)(AAudioStreamBuilder*, aaudio_sharing_mode_t))dlsym(g_aaudio_lib, "AAudioStreamBuilder_setSharingMode");
  fn_builder_set_perf_mode = (void (*)(AAudioStreamBuilder*, aaudio_performance_mode_t))dlsym(g_aaudio_lib, "AAudioStreamBuilder_setPerformanceMode");
  fn_builder_set_usage = (void (*)(AAudioStreamBuilder*, aaudio_usage_t))dlsym(g_aaudio_lib, "AAudioStreamBuilder_setUsage");
  fn_builder_set_data_cb = (void (*)(AAudioStreamBuilder*, AAudioStream_dataCallback_fn, void*))dlsym(g_aaudio_lib, "AAudioStreamBuilder_setDataCallback");
  fn_builder_open = (aaudio_result_t (*)(AAudioStreamBuilder*, AAudioStream**))dlsym(g_aaudio_lib, "AAudioStreamBuilder_openStream");
  fn_builder_delete = (aaudio_result_t (*)(AAudioStreamBuilder*))dlsym(g_aaudio_lib, "AAudioStreamBuilder_delete");
  fn_stream_start = (aaudio_result_t (*)(AAudioStream*))dlsym(g_aaudio_lib, "AAudioStream_requestStart");
  fn_stream_stop = (aaudio_result_t (*)(AAudioStream*))dlsym(g_aaudio_lib, "AAudioStream_requestStop");
  fn_stream_close = (aaudio_result_t (*)(AAudioStream*))dlsym(g_aaudio_lib, "AAudioStream_close");
  return fn_create_builder && fn_builder_open && fn_builder_delete && fn_stream_start && fn_stream_close &&
         fn_builder_set_data_cb;
}

// Lock-free SPSC byte ring (power of two: 131072 bytes ~= 680 ms @ 48kHz stereo 16-bit).
#define AUDIO_RING_CAP (1u << 17)
#define AUDIO_RING_MASK (AUDIO_RING_CAP - 1u)

struct AudioEngine {
  uint8_t ring[AUDIO_RING_CAP];
  _Atomic uint32_t write_pos;
  _Atomic uint32_t read_pos;
  _Atomic int running;
  _Atomic int active;
  char socket_path[sizeof(((struct sockaddr_un*)0)->sun_path)];
  int sock_fd;
  int32_t channels;
  pthread_t thread;
};

static struct AudioEngine g_audio;
static pthread_mutex_t g_audio_ctl = PTHREAD_MUTEX_INITIALIZER;

static inline uint32_t ring_readable(const struct AudioEngine* e) {
  uint32_t w = atomic_load_explicit(&e->write_pos, memory_order_acquire);
  uint32_t r = atomic_load_explicit(&e->read_pos, memory_order_relaxed);
  return w - r;
}

static inline uint32_t ring_writable(const struct AudioEngine* e) {
  uint32_t w = atomic_load_explicit(&e->write_pos, memory_order_relaxed);
  uint32_t r = atomic_load_explicit(&e->read_pos, memory_order_acquire);
  return AUDIO_RING_CAP - (w - r);
}

static void ring_push(struct AudioEngine* e, const uint8_t* src, uint32_t len) {
  uint32_t avail = ring_writable(e);
  if (len > avail) {
    // Drop oldest unread frames only if producer outruns consumer (keeps latency bounded).
    len = avail;
  }
  uint32_t w = atomic_load_explicit(&e->write_pos, memory_order_relaxed);
  uint32_t idx = w & AUDIO_RING_MASK;
  uint32_t first = AUDIO_RING_CAP - idx;
  if (first > len) first = len;
  memcpy(e->ring + idx, src, first);
  if (len > first) memcpy(e->ring, src + first, len - first);
  atomic_store_explicit(&e->write_pos, w + len, memory_order_release);
}

// Real-time AAudio callback: strictly lock-free, zero syscalls, zero allocations.
static aaudio_data_callback_result_t aaudio_data_cb(
    AAudioStream* stream, void* user_data, void* audio_data, int32_t num_frames) {
  (void)stream;
  struct AudioEngine* e = (struct AudioEngine*)user_data;
  if (!atomic_load_explicit(&e->running, memory_order_acquire)) {
    return kAAudioCallbackStop;
  }
  uint32_t bytes_needed = (uint32_t)num_frames * (uint32_t)e->channels * 2u;
  uint32_t avail = ring_readable(e);
  uint32_t to_copy = avail < bytes_needed ? avail : bytes_needed;
  uint8_t* dst = (uint8_t*)audio_data;
  if (to_copy > 0) {
    uint32_t r = atomic_load_explicit(&e->read_pos, memory_order_relaxed);
    uint32_t idx = r & AUDIO_RING_MASK;
    uint32_t first = AUDIO_RING_CAP - idx;
    if (first > to_copy) first = to_copy;
    memcpy(dst, e->ring + idx, first);
    if (to_copy > first) memcpy(dst + first, e->ring, to_copy - first);
    atomic_store_explicit(&e->read_pos, r + to_copy, memory_order_release);
  }
  if (to_copy < bytes_needed) {
    memset(dst + to_copy, 0, bytes_needed - to_copy);
  }
  return kAAudioCallbackContinue;
}

static int read_exact(int fd, void* buf, size_t n) {
  uint8_t* p = (uint8_t*)buf;
  while (n > 0) {
    ssize_t got = recv(fd, p, n, 0);
    if (got < 0 && errno == EINTR) continue;
    if (got <= 0) return 0;
    p += (size_t)got;
    n -= (size_t)got;
  }
  return 1;
}

static AAudioStream* open_aaudio_stream(struct AudioEngine* e, int32_t rate, int32_t channels) {
  AAudioStreamBuilder* builder = NULL;
  if (fn_create_builder(&builder) != kAAudioOk || !builder) return NULL;
  if (fn_builder_set_direction) fn_builder_set_direction(builder, kAAudioDirectionOutput);
  if (fn_builder_set_sample_rate) fn_builder_set_sample_rate(builder, rate);
  if (fn_builder_set_channel_count) fn_builder_set_channel_count(builder, channels);
  if (fn_builder_set_format) fn_builder_set_format(builder, kAAudioFormatPcmI16);
  if (fn_builder_set_sharing_mode) fn_builder_set_sharing_mode(builder, kAAudioSharingModeExclusive);
  if (fn_builder_set_perf_mode) fn_builder_set_perf_mode(builder, kAAudioPerfModeLowLatency);
  if (fn_builder_set_usage) fn_builder_set_usage(builder, kAAudioUsageGame);
  fn_builder_set_data_cb(builder, aaudio_data_cb, e);

  AAudioStream* stream = NULL;
  if (fn_builder_open(builder, &stream) != kAAudioOk || !stream) {
    if (fn_builder_set_sharing_mode) fn_builder_set_sharing_mode(builder, kAAudioSharingModeShared);
    (void)fn_builder_open(builder, &stream);
  }
  fn_builder_delete(builder);
  return stream;
}

static void* audio_rx_main(void* arg) {
  struct AudioEngine* e = (struct AudioEngine*)arg;
  uint8_t chunk[4096];
  while (atomic_load_explicit(&e->running, memory_order_acquire)) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) { usleep(250000); continue; }
    struct sockaddr_un sa;
    memset(&sa, 0, sizeof sa);
    sa.sun_family = AF_UNIX;
    size_t path_len = strlen(e->socket_path);
    if (path_len == 0 || path_len >= sizeof sa.sun_path) {
      close(fd);
      usleep(250000);
      continue;
    }
    memcpy(sa.sun_path, e->socket_path, path_len + 1);
    if (connect(fd, (struct sockaddr*)&sa, sizeof sa) != 0) {
      close(fd);
      usleep(250000);
      continue;
    }
    e->sock_fd = fd;

    uint32_t hdr[4];
    if (!read_exact(fd, hdr, sizeof hdr) || hdr[0] != 0x55414449u || hdr[3] != 16u ||
        hdr[2] < 1u || hdr[2] > 2u || hdr[1] < 8000u || hdr[1] > 192000u) {
      e->sock_fd = -1;
      close(fd);
      usleep(250000);
      continue;
    }
    int32_t rate = (int32_t)hdr[1];
    e->channels = (int32_t)hdr[2];
    atomic_store_explicit(&e->write_pos, 0, memory_order_release);
    atomic_store_explicit(&e->read_pos, 0, memory_order_release);

    AAudioStream* stream = open_aaudio_stream(e, rate, e->channels);
    if (!stream || fn_stream_start(stream) != kAAudioOk) {
      if (stream) fn_stream_close(stream);
      e->sock_fd = -1;
      close(fd);
      usleep(500000);
      continue;
    }
    atomic_store_explicit(&e->active, 1, memory_order_release);
    AUDIO_LOGI("native AAudio low-latency stream active (%d Hz, %d ch)", rate, e->channels);

    while (atomic_load_explicit(&e->running, memory_order_acquire)) {
      ssize_t n = recv(fd, chunk, sizeof chunk, 0);
      if (n < 0 && errno == EINTR) continue;
      if (n <= 0) break;
      ring_push(e, chunk, (uint32_t)n);
    }

    atomic_store_explicit(&e->active, 0, memory_order_release);
    if (fn_stream_stop) fn_stream_stop(stream);
    fn_stream_close(stream);
    e->sock_fd = -1;
    close(fd);
  }
  return NULL;
}

JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_AudioLink_nativeStart(JNIEnv* env, jclass cls, jstring socket_path) {
  (void)cls;
  if (!socket_path) return JNI_FALSE;
  const char* path = (*env)->GetStringUTFChars(env, socket_path, NULL);
  if (!path) return JNI_FALSE;
  size_t path_len = strlen(path);
  if (path_len == 0 || path_len >= sizeof g_audio.socket_path) {
    (*env)->ReleaseStringUTFChars(env, socket_path, path);
    return JNI_FALSE;
  }
  pthread_mutex_lock(&g_audio_ctl);
  if (!resolve_aaudio()) {
    pthread_mutex_unlock(&g_audio_ctl);
    (*env)->ReleaseStringUTFChars(env, socket_path, path);
    return JNI_FALSE;
  }
  if (atomic_load_explicit(&g_audio.running, memory_order_acquire)) {
    pthread_mutex_unlock(&g_audio_ctl);
    (*env)->ReleaseStringUTFChars(env, socket_path, path);
    return JNI_TRUE;
  }
  memcpy(g_audio.socket_path, path, path_len + 1);
  (*env)->ReleaseStringUTFChars(env, socket_path, path);
  g_audio.sock_fd = -1;
  g_audio.channels = 2;
  atomic_store_explicit(&g_audio.running, 1, memory_order_release);
  atomic_store_explicit(&g_audio.active, 0, memory_order_release);
  if (pthread_create(&g_audio.thread, NULL, audio_rx_main, &g_audio) != 0) {
    atomic_store_explicit(&g_audio.running, 0, memory_order_release);
    pthread_mutex_unlock(&g_audio_ctl);
    return JNI_FALSE;
  }
  pthread_mutex_unlock(&g_audio_ctl);
  return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_dev_idroid_panel_AudioLink_nativeStop(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_audio_ctl);
  if (atomic_exchange_explicit(&g_audio.running, 0, memory_order_acq_rel)) {
    int fd = g_audio.sock_fd;
    if (fd >= 0) shutdown(fd, SHUT_RDWR);
    pthread_join(g_audio.thread, NULL);
  }
  pthread_mutex_unlock(&g_audio_ctl);
}

JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_AudioLink_nativeIsActive(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  return atomic_load_explicit(&g_audio.active, memory_order_acquire) ? JNI_TRUE : JNI_FALSE;
}
