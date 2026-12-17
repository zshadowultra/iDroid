// SPDX-License-Identifier: GPL-3.0-or-later
#ifndef _GNU_SOURCE
#define _GNU_SOURCE  // cpu_set_t / sched_setaffinity below
#endif

// The app's end of the display link (kernel/display_link.h): the panel's pictures arrive as
// AHardwareBuffers the GPU drew into, and each becomes the buffer of a layer over the panel's
// view, which SurfaceFlinger composes or scans out as it is. Nothing
// is copied: not into this process, not into a bitmap.
//
// Track D additions (all dynamically resolved via dlsym so Android 10+ loading never breaks):
//   - Hardware VSync via API 33+ AChoreographer_postVsyncCallback (preferred frame timeline
//     deadline) with automatic API 29-32 fallback to AChoreographer_postFrameCallback64,
//     sending 'IDVS' packets directly to gpu-host.
//   - TGID-1 ADPF (APerformanceHintManager / APerformanceHintSession, API 33+): strictly
//     single-TGID ownership registering ONLY this app process's own display/VSync threads
//     (never cross-process gpu-host TIDs, which AOSP rejects with EINVAL/EPERM). gpu-host
//     owns its own independent TGID-2 ADPF session with API 35 AWorkDuration CPU+GPU split.
//   - Native AThermalManager (API 30+) + ComponentCallbacks2.onTrimMemory() sending live
//     'IDPR' pressure packets so gpu-host scales down Liquid Glass blur & trims caches while
//     keeping hardware GPU active.
#include <android/choreographer.h>
// Java (DisplayLink) says what the layer lies on and where; a thread here serves the link.
#include <android/data_space.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/looper.h>
#include <android/native_window_jni.h>
#include <android/surface_control.h>
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <time.h>

#include <sys/un.h>
#include <unistd.h>

#include "display_queue.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "iDroid", __VA_ARGS__)

enum { kBuffers = 16, kMaxAdpfTids = 16 };
struct Buffer {
  uint64_t id;
  AHardwareBuffer* buffer;
  uint32_t width, height;
};

// The layer, held by the surface it lies on and by each transaction whose end is yet to come
// (ASurfaceControl_acquire is Android 12's; this runs from 10).
struct Layer {
  ASurfaceControl* control;
  int holds;  // guarded by g_lock
};

static void layer_drop(struct Layer* layer) {  // g_lock held
  if (--layer->holds) return;
  ASurfaceControl_release(layer->control);
  free(layer);
}

// ---- Dynamic NDK API 30-33+ function pointers (ADPF, AThermalManager, AChoreographer) -----

typedef struct APerformanceHintManager APerformanceHintManager;
typedef struct APerformanceHintSession APerformanceHintSession;
typedef struct AThermalManager AThermalManager;
typedef void (*AThermal_StatusCallback)(void* data, int32_t status);

static APerformanceHintManager* (*fn_adpf_get_manager)(void);
static APerformanceHintSession* (*fn_adpf_create_session)(APerformanceHintManager*, const int32_t*, size_t, int64_t);
static int (*fn_adpf_report_work)(APerformanceHintSession*, int64_t);
static int (*fn_adpf_update_target)(APerformanceHintSession*, int64_t);
static int (*fn_adpf_set_threads)(APerformanceHintSession*, const int32_t*, size_t);
static void (*fn_adpf_close_session)(APerformanceHintSession*);

static AThermalManager* (*fn_thermal_acquire)(void);
static void (*fn_thermal_release)(AThermalManager*);
static int (*fn_thermal_register)(AThermalManager*, AThermal_StatusCallback, void*);
static int (*fn_thermal_unregister)(AThermalManager*, AThermal_StatusCallback, void*);
static int32_t (*fn_thermal_get_status)(AThermalManager*);

typedef struct AChoreographerFrameCallbackData AChoreographerFrameCallbackData;
typedef void (*AChoreographer_vsyncCallback_fn)(const AChoreographerFrameCallbackData*, void*);

static AChoreographer* (*fn_choreo_get)(void);
static void (*fn_choreo_post64)(AChoreographer*, AChoreographer_frameCallback64, void*, uint32_t);
static void (*fn_choreo_reg_rate)(AChoreographer*, AChoreographer_refreshRateCallback, void*);
static void (*fn_choreo_post_vsync)(AChoreographer*, AChoreographer_vsyncCallback_fn, void*);
static int64_t (*fn_choreo_data_frame_time)(const AChoreographerFrameCallbackData*);
static size_t (*fn_choreo_data_pref_idx)(const AChoreographerFrameCallbackData*);
static int64_t (*fn_choreo_data_deadline)(const AChoreographerFrameCallbackData*, size_t);

static int g_ndk_resolved = 0;

static void resolve_ndk_apis(void) {
  if (g_ndk_resolved) return;
  g_ndk_resolved = 1;
  fn_adpf_get_manager = (APerformanceHintManager* (*)(void))dlsym(RTLD_DEFAULT, "APerformanceHint_getManager");
  fn_adpf_create_session = (APerformanceHintSession* (*)(APerformanceHintManager*, const int32_t*, size_t, int64_t))
      dlsym(RTLD_DEFAULT, "APerformanceHint_createSession");
  fn_adpf_report_work = (int (*)(APerformanceHintSession*, int64_t))
      dlsym(RTLD_DEFAULT, "APerformanceHint_reportActualWorkDuration");
  fn_adpf_update_target = (int (*)(APerformanceHintSession*, int64_t))
      dlsym(RTLD_DEFAULT, "APerformanceHint_updateTargetWorkDuration");
  fn_adpf_set_threads = (int (*)(APerformanceHintSession*, const int32_t*, size_t))
      dlsym(RTLD_DEFAULT, "APerformanceHint_setThreads");
  fn_adpf_close_session = (void (*)(APerformanceHintSession*))
      dlsym(RTLD_DEFAULT, "APerformanceHint_closeSession");

  fn_thermal_acquire = (AThermalManager* (*)(void))dlsym(RTLD_DEFAULT, "AThermal_acquireManager");
  fn_thermal_release = (void (*)(AThermalManager*))dlsym(RTLD_DEFAULT, "AThermal_releaseManager");
  fn_thermal_register = (int (*)(AThermalManager*, AThermal_StatusCallback, void*))
      dlsym(RTLD_DEFAULT, "AThermal_registerThermalStatusListener");
  fn_thermal_unregister = (int (*)(AThermalManager*, AThermal_StatusCallback, void*))
      dlsym(RTLD_DEFAULT, "AThermal_unregisterThermalStatusListener");
  fn_thermal_get_status = (int32_t (*)(AThermalManager*))dlsym(RTLD_DEFAULT, "AThermal_getCurrentThermalStatus");

  fn_choreo_get = (AChoreographer* (*)(void))dlsym(RTLD_DEFAULT, "AChoreographer_getInstance");
  fn_choreo_post64 = (void (*)(AChoreographer*, AChoreographer_frameCallback64, void*, uint32_t))
      dlsym(RTLD_DEFAULT, "AChoreographer_postFrameCallback64");
  fn_choreo_reg_rate = (void (*)(AChoreographer*, AChoreographer_refreshRateCallback, void*))
      dlsym(RTLD_DEFAULT, "AChoreographer_registerRefreshRateCallback");
  fn_choreo_post_vsync = (void (*)(AChoreographer*, AChoreographer_vsyncCallback_fn, void*))
      dlsym(RTLD_DEFAULT, "AChoreographer_postVsyncCallback");
  fn_choreo_data_frame_time = (int64_t (*)(const AChoreographerFrameCallbackData*))
      dlsym(RTLD_DEFAULT, "AChoreographerFrameCallbackData_getFrameTimeNanos");
  fn_choreo_data_pref_idx = (size_t (*)(const AChoreographerFrameCallbackData*))
      dlsym(RTLD_DEFAULT, "AChoreographerFrameCallbackData_getPreferredFrameTimelineIndex");
  fn_choreo_data_deadline = (int64_t (*)(const AChoreographerFrameCallbackData*, size_t))
      dlsym(RTLD_DEFAULT, "AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos");
}

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
// Changing the connection takes g_lock and then g_client_lock. The per-buffer callback only
// takes g_client_lock, since the compositor can also call it during a transaction.
static pthread_mutex_t g_client_lock = PTHREAD_MUTEX_INITIALIZER;
// Guarded by g_lock.
static ANativeWindow* g_window;      // the host window of g_parent (null when g_parent is a SurfaceView's)
static ASurfaceControl* g_parent;    // what the layer lies on
static int g_parent_owned;           // g_parent is ours (a window host layer), not the view's
static struct Layer* g_layer;
static int g_left, g_top, g_width, g_height;  // the panel's rectangle on the surface
static int32_t g_transform = ANATIVEWINDOW_TRANSFORM_IDENTITY;
static int g_shown = 1;                       // the panel is on
static int g_has_surface;                     // Android currently gave us a Surface (even if layer setup failed)
static float g_alpha = 0;                     // how much the layer shows (Java's boot animation is under it)
static struct FrameAccounting g_accounting;   // guarded by g_lock; committed is atomic
static int64_t g_frames;                      // buffer transactions submitted (never skipped frames)
static int g_client = -1;                     // the host's connection
static uint32_t g_generation;                 // of g_client
static int g_on_screen;                       // a frame of this client's is the layer's buffer
static int g_layer_shown;                     // the layer's buffer has completed its first transaction
                                              // (since the host last hid it)
static int g_hidden;                          // the host hid the layer until its next frame
static uint32_t g_on_screen_seq;
static uint32_t g_frame_width, g_frame_height;  // of the frame on the screen
static int g_size_changed;                     // the frames' size is not the one last told
static struct Buffer g_buffers[kBuffers];
static int g_started;
static float g_rate;      // the pictures a second the layer gets at most (0: not said)
static float g_rate_set;  // what the layer was last told
static ASurfaceControl* g_cursor_control;
static AHardwareBuffer* g_cursor_buffer;
static uint32_t g_cursor_img_w, g_cursor_img_h;
static int32_t g_cursor_x, g_cursor_y, g_cursor_w, g_cursor_h;
static uint32_t g_cursor_panel_w, g_cursor_panel_h;
static int g_cursor_visible;

// Track D runtime state (guarded by g_lock).
static int g_adpf_enabled = 1;
static int g_vsync_enabled = 1;
static int g_glass_base_permille = 500;
static int g_glass_adaptive = 1;
static int32_t g_thermal_status = 0;
static int32_t g_trim_level = 0;
static uint32_t g_vsync_period_ns = 16666666u;
static uint32_t g_vsync_hz = 60u;
static uint64_t g_vsync_count = 0;
static int g_vsync_active = 0;  // atomic: 1 iff g_vsync_enabled && g_client >= 0 && g_layer != NULL
static APerformanceHintManager* g_adpf_mgr = NULL;
static APerformanceHintSession* g_adpf_session = NULL;
static int32_t g_adpf_tids[kMaxAdpfTids];
static size_t g_adpf_tid_count = 0;
static int64_t g_adpf_target_ns = 8333333ll;  // 120 Hz default until guest/display updates rate
static _Atomic float g_display_rate;          // live presented display refresh rate in Hz (0: unset)
static AThermalManager* g_thermal_mgr = NULL;

static void update_vsync_active_locked(void) {  // g_lock held
  int active = (g_vsync_enabled && g_client >= 0 && g_layer != NULL) ? 1 : 0;
  __atomic_store_n(&g_vsync_active, active, __ATOMIC_RELEASE);
}

static uint32_t compute_effective_glass_permille(void) {  // g_lock held
  int base = g_glass_base_permille;
  if (base < 250) base = 250;
  if (base > 1000) base = 1000;
  if (!g_glass_adaptive) return (uint32_t)base;
  // ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN (20) reports visibility. Android
  // sends no matching unhide trim, so counting it as pressure pins blur at 0.25x.
  int pressure = g_trim_level == 20 ? 0 : g_trim_level;
  if (g_thermal_status >= 3 || pressure >= 15) return 250u;
  if (g_thermal_status == 2 || pressure >= 10) return base < 375 ? (uint32_t)base : 375u;
  return (uint32_t)base;
}

static void send_pressure_locked(void) {  // g_lock held
  if (g_client < 0) return;
  uint32_t target_hz = g_rate > 0 ? (uint32_t)(g_rate + 0.5f) : g_vsync_hz;
  struct DisplayPacket p = {kDisplayPressure, (uint32_t)g_thermal_status, (uint32_t)g_trim_level,
                            compute_effective_glass_permille(), target_hz};
  send(g_client, &p, sizeof p, MSG_NOSIGNAL);
}

// Never ask ADPF for a shorter work duration than the physical panel's period allows
// (upstream display-rate clamp, applied to the fork's single unified session).
static int64_t adpf_clamped_target_ns(int64_t target_ns) {
  return display_clamp_period_ns(
      target_ns, display_refresh_period_ns(atomic_load_explicit(&g_display_rate, memory_order_relaxed)));
}

// Clean ADPF session lifecycle: tear down stale TIDs when host disconnects and re-create on valid TIDs.
static void adpf_teardown_locked(void) {  // g_lock held
  if (g_adpf_session && fn_adpf_close_session) {
    fn_adpf_close_session(g_adpf_session);
  }
  g_adpf_session = NULL;
  g_adpf_tid_count = 0;
}

// Strict Single-TGID invariant (TGID-1): only threads belonging to THIS process (getpid()) may
// enter this APerformanceHintSession; cross-process TIDs fail with EINVAL/EPERM on Android.
static int adpf_tid_valid_same_tgid(int32_t tid) {
  if (tid <= 0) return 0;
  return syscall(SYS_tgkill, getpid(), tid, 0) == 0;
}

static void adpf_register_self_tid_locked(int32_t tid) {  // g_lock held
  if (!g_adpf_enabled || !adpf_tid_valid_same_tgid(tid) || !fn_adpf_get_manager || !fn_adpf_create_session) return;
  for (size_t i = 0; i < g_adpf_tid_count; ++i) {
    if (g_adpf_tids[i] == tid) return;
  }
  size_t write = 0;
  for (size_t i = 0; i < g_adpf_tid_count; ++i) {
    if (adpf_tid_valid_same_tgid(g_adpf_tids[i])) g_adpf_tids[write++] = g_adpf_tids[i];
  }
  g_adpf_tid_count = write;
  if (g_adpf_tid_count < kMaxAdpfTids) {
    g_adpf_tids[g_adpf_tid_count++] = tid;
  }
  if (g_adpf_tid_count == 0) {
    adpf_teardown_locked();
    return;
  }
  if (!g_adpf_mgr) g_adpf_mgr = fn_adpf_get_manager();
  if (!g_adpf_mgr) return;
  if (!g_adpf_session) {
    g_adpf_session = fn_adpf_create_session(g_adpf_mgr, g_adpf_tids, g_adpf_tid_count,
                                            adpf_clamped_target_ns(g_adpf_target_ns));
    if (!g_adpf_session) {
      // Upstream: a refused session (preferred rate -1) means the power HAL has no hint
      // sessions at all. Log once; creation is retried on the next report.
      static int refused_logged;
      if (!refused_logged) {
        refused_logged = 1;
        int64_t (*rate)(APerformanceHintManager*) = (int64_t (*)(APerformanceHintManager*))
            dlsym(RTLD_DEFAULT, "APerformanceHint_getPreferredUpdateRateNanos");
        LOGI("display link: ADPF hint session refused (preferred rate %lld ns)",
             rate ? (long long)rate(g_adpf_mgr) : 0LL);
      }
    }
  } else if (fn_adpf_set_threads) {
    fn_adpf_set_threads(g_adpf_session, g_adpf_tids, g_adpf_tid_count);
  }
}

static void adpf_report_display_locked(int64_t work_ns, int64_t target_ns) {  // g_lock held
  if (!g_adpf_enabled) return;
  target_ns = adpf_clamped_target_ns(target_ns);
  if (target_ns >= 4000000ll && target_ns <= 50000000ll && target_ns != g_adpf_target_ns) {
    g_adpf_target_ns = target_ns;
    if (g_adpf_session && fn_adpf_update_target) {
      fn_adpf_update_target(g_adpf_session, g_adpf_target_ns);
    }
  }
  // TGID-1 only: register this app process's own display thread; gpu-host owns TGID-2.
  adpf_register_self_tid_locked((int32_t)syscall(SYS_gettid));
  if (g_adpf_session && fn_adpf_report_work && work_ns > 0) {
    fn_adpf_report_work(g_adpf_session, work_ns);
  }
}

static void on_thermal_status(void* data, int32_t status) {
  (void)data;
  pthread_mutex_lock(&g_lock);
  if (status != g_thermal_status) {
    g_thermal_status = status;
    LOGI("display link: thermal status -> %d (glass=%u%%)", status, compute_effective_glass_permille() / 10);
    send_pressure_locked();
  }
  pthread_mutex_unlock(&g_lock);
}

static void on_refresh_rate(int64_t vsync_period_ns, void* data) {
  (void)data;
  if (vsync_period_ns <= 0) return;
  pthread_mutex_lock(&g_lock);
  g_vsync_period_ns = (uint32_t)vsync_period_ns;
  g_vsync_hz = (uint32_t)((1000000000ll + vsync_period_ns / 2) / vsync_period_ns);
  pthread_mutex_unlock(&g_lock);
}

static void emit_vsync_tick(int64_t frame_time_ns, int64_t deadline_ns) {
  // Zero-lock skip when no guest client or panel layer is attached.
  if (!__atomic_load_n(&g_vsync_active, __ATOMIC_ACQUIRE)) return;
  pthread_mutex_lock(&g_lock);
  ++g_vsync_count;
  if (g_vsync_enabled && g_client >= 0 && g_layer != NULL) {
    uint32_t period = g_vsync_period_ns;
    uint32_t hz = g_vsync_hz;
    if (g_rate > 0 && g_rate < (float)hz) {
      hz = (uint32_t)(g_rate + 0.5f);
      if (hz > 0) period = (uint32_t)(1000000000ull / hz);
    }
    if (deadline_ns > frame_time_ns) {
      int64_t slack_ns = deadline_ns - frame_time_ns;
      if (slack_ns >= 4000000ll && slack_ns <= 34000000ll && (uint32_t)slack_ns < period) {
        period = (uint32_t)slack_ns;
      }
    }
    struct DisplayPacket p = {kDisplayVsync, (uint32_t)(uint64_t)frame_time_ns,
                              (uint32_t)((uint64_t)frame_time_ns >> 32), period, hz};
    send(g_client, &p, sizeof p, MSG_NOSIGNAL);
  }
  pthread_mutex_unlock(&g_lock);
}

static void on_vsync_callback33(const AChoreographerFrameCallbackData* data, void* ctx) {
  AChoreographer* ch = (AChoreographer*)ctx;
  int64_t frame_time_ns = (data && fn_choreo_data_frame_time) ? fn_choreo_data_frame_time(data) : 0;
  int64_t deadline_ns = 0;
  if (data && fn_choreo_data_pref_idx && fn_choreo_data_deadline) {
    size_t idx = fn_choreo_data_pref_idx(data);
    deadline_ns = fn_choreo_data_deadline(data, idx);
  }
  emit_vsync_tick(frame_time_ns, deadline_ns);
  if (ch && fn_choreo_post_vsync) {
    fn_choreo_post_vsync(ch, on_vsync_callback33, ch);
  }
}

static void on_vsync_frame64(int64_t frame_time_ns, void* data) {
  AChoreographer* ch = (AChoreographer*)data;
  emit_vsync_tick(frame_time_ns, 0);
  if (ch && fn_choreo_post64) {
    fn_choreo_post64(ch, on_vsync_frame64, ch, 0);
  }
}

static void* vsync_main(void* arg) {
  (void)arg;
  if (fn_thermal_acquire && fn_thermal_register) {
    AThermalManager* mgr = fn_thermal_acquire();
    if (mgr) {
      int32_t st = fn_thermal_get_status ? fn_thermal_get_status(mgr) : 0;
      pthread_mutex_lock(&g_lock);
      g_thermal_mgr = mgr;
      g_thermal_status = st;
      pthread_mutex_unlock(&g_lock);
      // Register outside g_lock: AThermal_registerThermalStatusListener may invoke
      // on_thermal_status synchronously on Android 14/15, which acquires g_lock.
      fn_thermal_register(mgr, on_thermal_status, NULL);
    }
  }
  ALooper* looper = ALooper_prepare(ALOOPER_PREPARE_ALLOW_NON_CALLBACKS);
  if (!looper || !fn_choreo_get) return NULL;
  AChoreographer* ch = fn_choreo_get();
  if (!ch) return NULL;
  pthread_mutex_lock(&g_lock);
  adpf_register_self_tid_locked((int32_t)syscall(SYS_gettid));
  pthread_mutex_unlock(&g_lock);
  if (fn_choreo_reg_rate) fn_choreo_reg_rate(ch, on_refresh_rate, NULL);
  if (fn_choreo_post_vsync && fn_choreo_data_frame_time) {
    fn_choreo_post_vsync(ch, on_vsync_callback33, ch);
  } else if (fn_choreo_post64) {
    fn_choreo_post64(ch, on_vsync_frame64, ch, 0);
  } else {
    return NULL;
  }
  for (;;) {
    ALooper_pollOnce(1000, NULL, NULL, NULL);
  }
  return NULL;
}

// The layer's frame rate goes with the next transaction where it changed (g_lock held).
// Prefer Android 12's ASurfaceTransaction_setFrameRateWithChangeStrategy so the panel holds
// iOS's rate (e.g. 120 Hz) even when the picture stands still; fall back to Android 11's call.
// The app's DisplayLink, told when the pictures' size changes (the panel lays out by it, and
// under hardware rendering its frames never reach the view's bitmap to say it themselves).
static JavaVM* g_vm;
static jclass g_display_link;
static jmethodID g_on_frame_size;
static jmethodID g_on_layer_shown;

static int32_t transform_for_quarter_turns(int q) {
  switch (q & 3) {
    case 1:
      return ANATIVEWINDOW_TRANSFORM_ROTATE_270;
    case 2:
      return ANATIVEWINDOW_TRANSFORM_ROTATE_180;
    case 3:
      return ANATIVEWINDOW_TRANSFORM_ROTATE_90;
    default:
      return ANATIVEWINDOW_TRANSFORM_IDENTITY;
  }
}

static int64_t mono_ns(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

// Pair this clock read with Java timestamps for B1-P without touching the display state.
JNIEXPORT jlong JNICALL Java_dev_idroid_panel_B1Session_nativeClockMonotonicNs(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  struct timespec ts;
  if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return -1;
  return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}
// This revision uses the Android 13+ work-duration session API and omits the
// Android 16 workload-increase hint (APerformanceHint_notifyWorkloadIncrease).
// The layer's frame rate goes with the next transaction where it changed (g_lock held).
// Prefer Android 12's ASurfaceTransaction_setFrameRateWithChangeStrategy so the panel holds
// iOS's rate (e.g. 120 Hz) even when the picture stands still; fall back to Android 11's call.
static void set_rate(ASurfaceTransaction* t) {
  static void (*set_strategy)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t, int8_t);
  static void (*set_compat)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t);
  static int looked;
  if (!looked) {
    looked = 1;
    set_strategy = (void (*)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t, int8_t))
        dlsym(RTLD_DEFAULT, "ASurfaceTransaction_setFrameRateWithChangeStrategy");
    set_compat = (void (*)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t))
        dlsym(RTLD_DEFAULT, "ASurfaceTransaction_setFrameRate");
  }
  if (!g_layer || g_rate == g_rate_set) return;
  if (set_strategy) {
    set_strategy(t, g_layer->control, g_rate, 0 /* ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT */,
                 1 /* ANATIVEWINDOW_CHANGE_FRAME_RATE_ALWAYS */);
    g_rate_set = g_rate;
  } else if (set_compat) {
    set_compat(t, g_layer->control, g_rate, 0 /* ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT */);
    g_rate_set = g_rate;
  }
}

// Returns an errno value on failure. Sending a fence must not block SurfaceFlinger's callback.
static int send_released(int fd, uint32_t seq, int fence) {
  struct DisplayPacket p = {kDisplayReleased, seq, fence >= 0 ? kDisplayReleaseFence : 0, 0, 0};
  struct iovec iov = {&p, sizeof p};
  struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1};
  _Alignas(struct cmsghdr) char control[CMSG_SPACE(sizeof(int))] = {0};
  if (fence >= 0) {
    msg.msg_control = control;
    msg.msg_controllen = sizeof control;
    struct cmsghdr* c = CMSG_FIRSTHDR(&msg);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(c), &fence, sizeof fence);
  }
  ssize_t sent;
  do sent = sendmsg(fd, &msg, MSG_NOSIGNAL | MSG_DONTWAIT);
  while (sent < 0 && errno == EINTR);
  if (sent < 0) return errno;
  return sent == (ssize_t)sizeof p ? 0 : EIO;
}

typedef void (*SetBufferWithRelease)(ASurfaceTransaction*, ASurfaceControl*, AHardwareBuffer*, int,
                                     void*, ASurfaceTransaction_OnBufferRelease);

static SetBufferWithRelease buffer_release_api(void) {  // g_lock held
  static SetBufferWithRelease set;
  static int looked;
  if (!looked) {
    looked = 1;
    set = (SetBufferWithRelease)dlsym(RTLD_DEFAULT, "ASurfaceTransaction_setBufferWithRelease");
  }
  return set;
}

static void send_showing(void) {  // g_lock held
  if (g_client < 0) return;
  const uint32_t flags = (!g_layer && !g_has_surface) ? kDisplayShowingHidden : 0u;
  struct DisplayPacket p = {kDisplayShowing, g_layer != NULL, buffer_release_api() != NULL, kDisplayVersion, flags};
  ssize_t sent;
  do sent = send(g_client, &p, sizeof p, MSG_NOSIGNAL | MSG_DONTWAIT);
  while (sent < 0 && errno == EINTR);
  if (sent != (ssize_t)sizeof p) shutdown(g_client, SHUT_RDWR);
  send_pressure_locked();
}

enum { kFlowFrames = 6 };
static struct DisplayRefreshState g_display_state;  // active display refresh selection state (g_client_lock)
static int64_t g_display_sent_ns;                   // last kDisplayRefresh period sent on g_client (g_client_lock)
static int64_t g_frame_times[kFlowFrames];          // recent frame arrival timestamps (g_client_lock)
static int g_frame_idx;                             // next slot in g_frame_times (g_client_lock)

// True when frames are arriving continuously (>= kFlowFrames in 250 ms, newest within 100 ms).
static int frames_flowing_locked(int64_t now_ns) {  // g_client_lock held
  const int64_t newest = g_frame_times[(g_frame_idx + kFlowFrames - 1) % kFlowFrames];
  const int64_t oldest = g_frame_times[g_frame_idx];
  return oldest > 0 && (now_ns - newest) <= 100000000LL && (now_ns - oldest) <= 250000000LL;
}

static void send_display_refresh_locked(void) {  // g_client_lock held
  const int64_t period_ns = display_refresh_period_ns(atomic_load_explicit(&g_display_rate, memory_order_relaxed));
  if (g_client < 0 || period_ns <= 0 || period_ns == g_display_sent_ns) return;
  struct DisplayPacket p = display_make_refresh_packet(period_ns);
  ssize_t sent;
  do sent = send(g_client, &p, sizeof p, MSG_NOSIGNAL | MSG_DONTWAIT);
  while (sent < 0 && errno == EINTR);
  if (sent == (ssize_t)sizeof p) {
    g_display_sent_ns = period_ns;
  } else if (!(sent < 0 && errno == EAGAIN)) {
    shutdown(g_client, SHUT_RDWR);
  }
}

static void send_display_refresh(void) {
  pthread_mutex_lock(&g_client_lock);
  send_display_refresh_locked();
  pthread_mutex_unlock(&g_client_lock);
}

struct FrameRelease {
  uint32_t generation, seq;
  int forward_fence;
  int fence;
};

// The generation check also covers a worker completing after the socket has been replaced.
static int acknowledge(const struct FrameRelease* frame, int fence) {
  int error = 0;
  pthread_mutex_lock(&g_client_lock);
  if (frame->generation == g_generation && g_client >= 0) {
    error = send_released(g_client, frame->seq, fence);
    if (error && error != EAGAIN && !(fence >= 0 && error == ETOOMANYREFS))
      shutdown(g_client, SHUT_RDWR);
  }
  pthread_mutex_unlock(&g_client_lock);
  return error;
}

static void abort_release(const struct FrameRelease* frame) {
  pthread_mutex_lock(&g_client_lock);
  if (frame->generation == g_generation && g_client >= 0) shutdown(g_client, SHUT_RDWR);
  pthread_mutex_unlock(&g_client_lock);
}

static void free_release(struct FrameRelease* frame) {
  if (frame->fence >= 0) close(frame->fence);
  free(frame);
}

static void* release_after_fence(void* context) {
  struct FrameRelease* frame = context;
  int fd = -1;
  pthread_mutex_lock(&g_client_lock);
  if (frame->generation == g_generation && g_client >= 0) {
    fd = fcntl(g_client, F_DUPFD_CLOEXEC, 0);
    if (fd < 0) shutdown(g_client, SHUT_RDWR);
  }
  pthread_mutex_unlock(&g_client_lock);
  if (fd >= 0) {
    const short closed = POLLRDHUP | POLLHUP | POLLERR | POLLNVAL;
    struct pollfd p[] = {{fd, POLLRDHUP, 0}, {frame->fence, POLLIN, 0}};
    if (frame->fence < 0) p[0].events |= POLLOUT;
    for (;;) {
      int ready;
      do ready = poll(p, 2, -1);
      while (ready < 0 && errno == EINTR);
      if (p[0].revents & closed) break;
      if (ready < 0 || (p[1].revents & (POLLERR | POLLHUP | POLLNVAL))) {
        abort_release(frame);
        break;
      }
      if (!(p[1].revents & POLLIN) && !(p[0].revents & POLLOUT)) continue;
      if (acknowledge(frame, -1) != EAGAIN) break;
      p[1].fd = -1;
      p[0].events |= POLLOUT;
    }
    close(fd);
  }
  free_release(frame);
  return NULL;
}

// A successful or terminal ACK has nothing left for a worker to do.
static int release_now(const struct FrameRelease* frame) {
  const int fence = frame->fence;
  if (fence >= 0 && !frame->forward_fence) return 0;
  const int error = acknowledge(frame, fence);
  return error != EAGAIN && !(fence >= 0 && error == ETOOMANYREFS);
}

// Persistent deferred release worker (fork): replaces upstream's per-frame
// pthread_create() when a release fence needs polling or the socket returns EAGAIN.
#define kReleaseQueueCap 32
static pthread_mutex_t g_rel_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_rel_cond = PTHREAD_COND_INITIALIZER;
static struct FrameRelease* g_rel_queue[kReleaseQueueCap];
static size_t g_rel_head = 0, g_rel_tail = 0, g_rel_count = 0;

static void* release_worker_main(void* arg) {
  (void)arg;
  for (;;) {
    pthread_mutex_lock(&g_rel_lock);
    while (g_rel_count == 0) pthread_cond_wait(&g_rel_cond, &g_rel_lock);
    struct FrameRelease* frame = g_rel_queue[g_rel_head];
    g_rel_head = (g_rel_head + 1) % kReleaseQueueCap;
    --g_rel_count;
    pthread_mutex_unlock(&g_rel_lock);
    release_after_fence(frame);
  }
  return NULL;
}

// Takes ownership of both the heap context and the frame's release fence.
static void defer_release(struct FrameRelease* frame) {
  pthread_mutex_lock(&g_rel_lock);
  if (g_rel_count < kReleaseQueueCap) {
    g_rel_queue[g_rel_tail] = frame;
    g_rel_tail = (g_rel_tail + 1) % kReleaseQueueCap;
    ++g_rel_count;
    pthread_cond_signal(&g_rel_cond);
    pthread_mutex_unlock(&g_rel_lock);
    return;
  }
  pthread_mutex_unlock(&g_rel_lock);
  abort_release(frame);
  free_release(frame);
}

static void on_buffer_release(void* context, int fence) {
  struct FrameRelease* frame = context;
  if (!frame) {
    if (fence >= 0) close(fence);
    return;
  }
  frame->fence = fence;
  if (release_now(frame)) free_release(frame);
  else defer_release(frame);
}

// A skipped frame or a legacy transaction already has its fence. Allocate
// only if it must outlive this call, not for a synchronous acknowledgement.
static void release_frame(uint32_t generation, uint32_t seq, int fence, int forward) {
  const struct FrameRelease request = {.generation = generation, .seq = seq,
                                       .forward_fence = forward, .fence = fence};
  if (release_now(&request)) {
    if (fence >= 0) close(fence);
    return;
  }
  struct FrameRelease* frame = malloc(sizeof *frame);
  if (!frame) {
    abort_release(&request);
    if (fence >= 0) close(fence);
    return;
  }
  *frame = request;
  defer_release(frame);
}

// The app's end of a link notification: invokes a static void DisplayLink method from a
// thread of its own (this one may not be the main one).
static void tell_java(jmethodID method) {
  JNIEnv* env = NULL;
  if (!g_vm || !g_display_link || !method) return;
  if ((*g_vm)->GetEnv(g_vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK) {
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return;
    (*env)->CallStaticVoidMethod(env, g_display_link, method);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    (*g_vm)->DetachCurrentThread(g_vm);
    return;
  }
  (*env)->CallStaticVoidMethod(env, g_display_link, method);
  if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

// A transaction's end: the frame it replaced is off the screen once its release fence
// signals. The context is the frame replaced.
struct Shown {
  uint32_t generation;
  uint32_t replaced_seq;
  int replaced;
  struct Layer* layer;  // held
};

static void on_complete(void* context, ASurfaceTransactionStats* stats) {
  struct Shown* shown = context;
  if (shown->replaced) {
    int fence = ASurfaceTransactionStats_getPreviousReleaseFenceFd(stats, shown->layer->control);
    release_frame(shown->generation, shown->replaced_seq, fence, 0);
  }
  int notify_shown = 0;
  pthread_mutex_lock(&g_lock);
  if (shown->layer == g_layer && shown->generation == g_generation && g_on_screen && !g_hidden && !g_layer_shown) {
    g_layer_shown = 1;
    notify_shown = 1;
  }
  layer_drop(shown->layer);
  pthread_mutex_unlock(&g_lock);
  free(shown);
  if (notify_shown) tell_java(g_on_layer_shown);
}

// Two frames in one refresh followed by an empty refresh look like a stop. During a
// drag at matched high rates allow one refresh for a commit, through the flick at
// the same rate. Other flicks get half a refresh. Keep the compositor's default
// queue policy: a faster guest (144 on a 120 Hz screen) would fill a FIFO.
static pthread_mutex_t g_pace = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_committed = PTHREAD_COND_INITIALIZER;
static int64_t g_pace_end, g_wait_ns, g_commit_deadline;
static int g_drag, g_matched;
static uintptr_t g_ticket, g_pending;  // late commits must not unblock a newer transaction
static void (*g_on_commit)(ASurfaceTransaction*, void*, ASurfaceTransaction_OnCommit);

static void pace(int64_t period_ns, int64_t duration_ns, int drag) {
  pthread_mutex_lock(&g_pace);
  const int64_t now = mono_ns();
  // A flick at the same rate continues the live drag, including its pending commit.
  const int lift = !drag && g_drag && now < g_pace_end && period_ns == g_wait_ns;
  const int matched = (drag && period_ns) || lift;
  const int64_t wait_ns = matched ? period_ns : period_ns / 2;
  // Each MOVE extends the drag. Keep the previous frame's ticket and the listener's
  // original deadline across those renewals. A stop or a new pace cancels the wait.
  if (!wait_ns || matched != g_matched || wait_ns != g_wait_ns || now >= g_pace_end) {
    g_pending = 0;
    pthread_cond_signal(&g_committed);
  }
  g_drag = drag && period_ns;
  g_matched = matched;
  g_wait_ns = wait_ns;
  g_pace_end = wait_ns ? now + duration_ns : 0;
  pthread_mutex_unlock(&g_pace);
}

static void on_commit(void* context, ASurfaceTransactionStats* stats) {
  (void)stats;
  __atomic_add_fetch(&g_accounting.committed, 1, __ATOMIC_RELAXED);
  pthread_mutex_lock(&g_pace);
  if (g_pending == (uintptr_t)context) {
    g_pending = 0;
    pthread_cond_signal(&g_committed);
  }
  pthread_mutex_unlock(&g_pace);
}

// Leave buffer handles and acquire fences to recvmsg. Never discard the last frame.
static int next_is_frame(int fd) {
  struct DisplayPacket next;
  return recv(fd, &next, sizeof next, MSG_PEEK | MSG_DONTWAIT) == sizeof next &&
         next.magic == kDisplayFrame;
}

// Listener only. Neither the UI nor the release callbacks need to wait for a commit.
static int superseded(int fd, struct DisplayPacket* timing) {
  pthread_mutex_lock(&g_pace);
  if (!g_pace_end) {
    pthread_mutex_unlock(&g_pace);
    return 0;
  }
  const int64_t now = mono_ns();
  // At matching rates a frame that arrives during the wait is the next tick,
  // not backlog. Coalesce only frames already queued before the wait.
  const int matched = g_matched;
  const int queued = matched && newer_frame_queued(fd, timing);  // fork lookahead: past a timing packet
  if (g_pending && now < g_pace_end) {
    // Charge time spent drawing the next frame against the wait. A slow page transition
    // must not start a fresh refresh-long timeout after the previous frame's deadline.
    int64_t limit = g_commit_deadline < g_pace_end ? g_commit_deadline : g_pace_end;
    if (now >= limit) g_pending = 0;
    struct timespec until = {limit / 1000000000, limit % 1000000000};
    while (g_pending) {
      if (pthread_cond_timedwait_monotonic_np(&g_committed, &g_pace, &until) != 0) {
        g_pending = 0;  // one timeout per transaction, even when draining a burst
        break;
      }
    }
  }
  if (mono_ns() >= g_pace_end) g_pace_end = 0;
  int pacing = g_pace_end != 0;
  pthread_mutex_unlock(&g_pace);
  return pacing && (matched ? queued : newer_frame_queued(fd, timing));
}

static void report_frame_timing(struct DisplayPacket p) {
  int64_t work_ns = (int64_t)(((uint64_t)p.b << 32) | p.a);
  pthread_mutex_lock(&g_lock);
  adpf_report_display_locked(work_ns, p.c);
  pthread_mutex_unlock(&g_lock);
}

static int32_t clamp_i32(int32_t v, int32_t lo, int32_t hi) {
  return v < lo ? lo : (v > hi ? hi : v);
}

// Positions and shows or hides the hardware cursor layer (g_lock held).
static void set_cursor_state(ASurfaceTransaction* t) {
  if (!g_cursor_control) return;
  const int can_show = g_layer && g_shown && g_on_screen && g_alpha > 0 &&
                       g_cursor_visible && g_width > 0 && g_height > 0 &&
                       g_cursor_panel_w > 0 && g_cursor_panel_h > 0 &&
                       g_cursor_w > 0 && g_cursor_h > 0 &&
                       g_cursor_img_w > 0 && g_cursor_img_h > 0;
  if (!can_show) {
    ASurfaceTransaction_setVisibility(t, g_cursor_control, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
    return;
  }
  const double sx = (double)g_width / g_cursor_panel_w;
  const double sy = (double)g_height / g_cursor_panel_h;
  const double dl = g_left + (double)g_cursor_x * sx;
  const double dt = g_top + (double)g_cursor_y * sy;
  const double dr = g_left + (double)(g_cursor_x + g_cursor_w) * sx;
  const double db = g_top + (double)(g_cursor_y + g_cursor_h) * sy;
  const double pl = g_left < 0 ? 0.0 : (double)g_left;
  const double pt = g_top < 0 ? 0.0 : (double)g_top;
  const double pr = (double)(g_left + g_width);
  const double pb = (double)(g_top + g_height);
  const double cl = dl < pl ? pl : dl;
  const double ct = dt < pt ? pt : dt;
  const double cr = dr > pr ? pr : dr;
  const double cb = db > pb ? pb : db;
  const double dw = dr - dl;
  const double dh = db - dt;
  if (cr <= cl || cb <= ct || dw <= 0.0 || dh <= 0.0) {
    ASurfaceTransaction_setVisibility(t, g_cursor_control, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
    return;
  }
  const int32_t iw = (int32_t)g_cursor_img_w;
  const int32_t ih = (int32_t)g_cursor_img_h;
  const int32_t sl = clamp_i32((int32_t)(((cl - dl) / dw) * iw + 0.5), 0, iw);
  const int32_t st = clamp_i32((int32_t)(((ct - dt) / dh) * ih + 0.5), 0, ih);
  const int32_t sr = clamp_i32((int32_t)(((cr - dl) / dw) * iw + 0.5), 0, iw);
  const int32_t sb = clamp_i32((int32_t)(((cb - dt) / dh) * ih + 0.5), 0, ih);
  const int32_t dst_l = (int32_t)(cl + 0.5);
  const int32_t dst_t = (int32_t)(ct + 0.5);
  const int32_t dst_r = (int32_t)(cr + 0.5);
  const int32_t dst_b = (int32_t)(cb + 0.5);
  if (sr <= sl || sb <= st || dst_r <= dst_l || dst_b <= dst_t) {
    ASurfaceTransaction_setVisibility(t, g_cursor_control, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
    return;
  }
  ARect source = {sl, st, sr, sb};
  ARect dest = {dst_l, dst_t, dst_r, dst_b};
  ASurfaceTransaction_setGeometry(t, g_cursor_control, &source, &dest, ANATIVEWINDOW_TRANSFORM_IDENTITY);
  ASurfaceTransaction_setZOrder(t, g_cursor_control, 2);
  ASurfaceTransaction_setVisibility(t, g_cursor_control, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
  ASurfaceTransaction_setBufferAlpha(t, g_cursor_control, g_alpha);
}

// Called on a new layer or a new image (g_lock held). Until there is a cursor
// image, leave the cursor out of the panel's per-frame transactions entirely.
static void attach_cursor_image(void) {
  if (!g_layer || !g_parent || !g_cursor_buffer) return;
  if (!g_cursor_control) g_cursor_control = ASurfaceControl_create(g_parent, "iDroid cursor");
  if (!g_cursor_control) return;
  ASurfaceTransaction* t = ASurfaceTransaction_create();
  ASurfaceTransaction_setBuffer(t, g_cursor_control, g_cursor_buffer, -1);
  ASurfaceTransaction_setBufferTransparency(t, g_cursor_control,
                                            ASURFACE_TRANSACTION_TRANSPARENCY_TRANSLUCENT);
  set_cursor_state(t);
  ASurfaceTransaction_apply(t);
  ASurfaceTransaction_delete(t);
}

// Shows or hides the layer, and how much (g_lock held, g_layer there).
static void set_shown(ASurfaceTransaction* t) {
  int visible = g_shown && g_on_screen && !g_hidden && g_alpha > 0;
  ASurfaceTransaction_setVisibility(t, g_layer->control,
                                    visible ? ASURFACE_TRANSACTION_VISIBILITY_SHOW : ASURFACE_TRANSACTION_VISIBILITY_HIDE);
  if (visible) ASurfaceTransaction_setBufferAlpha(t, g_layer->control, g_alpha);
  set_cursor_state(t);
}

// Places the layer and shows or hides it (g_lock held). With a buffer, a frame of it.
static void apply(AHardwareBuffer* buffer, uint32_t width, uint32_t height, int fence, uint32_t seq,
                  uint32_t flags) {
  if (!g_layer) return;
  ASurfaceTransaction* t = ASurfaceTransaction_create();
  if (buffer) {
    pthread_mutex_lock(&g_pace);
    const int64_t now = g_pace_end ? mono_ns() : 0;
    uintptr_t ticket = now < g_pace_end ? ++g_ticket : 0;
    if (ticket) g_commit_deadline = now + g_wait_ns;
    g_pending = ticket;
    pthread_mutex_unlock(&g_pace);
    // Every buffer transaction reports its commit where the API exists, so
    // committed stays a counted stage separate from submission/presentation.
    if (g_on_commit) g_on_commit(t, (void*)ticket, on_commit);
    SetBufferWithRelease set = buffer_release_api();
    if (set) {
      struct FrameRelease* frame = malloc(sizeof *frame);
      if (frame) {
        *frame = (struct FrameRelease){.generation = g_generation, .seq = seq,
                                       .forward_fence = (flags & kDisplayReleaseFences) != 0};
      }
      set(t, g_layer->control, buffer, fence, frame, on_buffer_release);
      if (!g_on_screen || g_hidden) {  // the first frame, or the first since the host hid the layer
        struct Shown* shown = calloc(1, sizeof *shown);
        if (shown) {
          shown->generation = g_generation;
          shown->layer = g_layer;
          ++g_layer->holds;
          ASurfaceTransaction_setOnComplete(t, shown, on_complete);
        }
      }
    } else {
      ASurfaceTransaction_setBuffer(t, g_layer->control, buffer, fence);
      struct Shown* shown = calloc(1, sizeof *shown);
      if (shown) {
        shown->generation = g_generation;
        shown->replaced = g_on_screen;
        shown->replaced_seq = g_on_screen_seq;
        shown->layer = g_layer;
        ++g_layer->holds;
        ASurfaceTransaction_setOnComplete(t, shown, on_complete);
      }
    }
    ASurfaceTransaction_setBufferTransparency(t, g_layer->control, ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE);
    ASurfaceTransaction_setBufferDataSpace(t, g_layer->control, ADATASPACE_SRGB);
    ARect source = {0, 0, (int32_t)width, (int32_t)height};
    ARect dest = {g_left, g_top, g_left + g_width, g_top + g_height};
    if (g_width > 0 && g_height > 0)
      ASurfaceTransaction_setGeometry(t, g_layer->control, &source, &dest, g_transform);
    g_on_screen = 1;
    g_hidden = 0;
    g_on_screen_seq = seq;
    if (width != g_frame_width || height != g_frame_height) g_size_changed = 1;
    g_frame_width = width, g_frame_height = height;
  }
  set_shown(t);
  ASurfaceTransaction_setZOrder(t, g_layer->control, 1);
  set_rate(t);
  ASurfaceTransaction_apply(t);
  ASurfaceTransaction_delete(t);
  if (buffer) {
    ++g_accounting.submitted;
    ++g_frames;
  }
}

static void forget_buffers(void) {
  for (int i = 0; i < kBuffers; ++i) {
    if (g_buffers[i].buffer) AHardwareBuffer_release(g_buffers[i].buffer);
    g_buffers[i].buffer = NULL;
  }
}

static void serve(int fd) {
  pthread_mutex_lock(&g_lock);
  pthread_mutex_lock(&g_client_lock);
  g_client = fd;
  update_vsync_active_locked();
  ++g_generation;
  g_display_sent_ns = 0;
  memset(g_frame_times, 0, sizeof g_frame_times);
  g_frame_idx = 0;
  pthread_mutex_unlock(&g_client_lock);
  g_on_screen = 0;
  adpf_teardown_locked();  // clean slate for newly connected gpu-host process
  g_layer_shown = 0;
  g_hidden = 0;
  send_showing();
  send_display_refresh();
  pthread_mutex_unlock(&g_lock);
  LOGI("display link: the host is here");
  for (;;) {
    struct DisplayPacket p;
    _Alignas(struct cmsghdr) char control[CMSG_SPACE(sizeof(int) * 4)];
    struct iovec iov = {&p, sizeof p};
    struct msghdr msg = {0};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof control;
    ssize_t n = recvmsg(fd, &msg, MSG_CMSG_CLOEXEC);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) break;
    int fence = -1;
    size_t descriptors = 0;
    for (struct cmsghdr* c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
      if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
      int count = (int)((c->cmsg_len - CMSG_LEN(0)) / sizeof(int));
      descriptors += count;
      for (int i = 0; i < count; ++i) {
        int got;
        memcpy(&got, CMSG_DATA(c) + i * sizeof(int), sizeof got);
        if (fence < 0) fence = got; else close(got);
      }
    }
    if (n != (ssize_t)sizeof p || (msg.msg_flags & (MSG_TRUNC | MSG_CTRUNC))) {
      if (fence >= 0) close(fence);
      break;
    }
    uint64_t id = (uint64_t)p.b << 32 | p.a;
    if (p.magic == kDisplayBuffer) {
      if (fence >= 0) close(fence);
      AHardwareBuffer* buffer = NULL;
      if (AHardwareBuffer_recvHandleFromUnixSocket(fd, &buffer) != 0 || !buffer) break;
      pthread_mutex_lock(&g_lock);
      int slot = -1;
      for (int i = 0; i < kBuffers; ++i)
        if (g_buffers[i].buffer && g_buffers[i].id == id) slot = i;
      for (int i = 0; slot < 0 && i < kBuffers; ++i)
        if (!g_buffers[i].buffer) slot = i;
      if (slot < 0) slot = (int)(id % kBuffers);
      if (g_buffers[slot].buffer && g_buffers[slot].id == id) {
        // The same buffer again (the host forgets what this end knows while the panel has no
        // surface): the handle held stays. Both carry the buffer's id, which SurfaceFlinger
        // caches the layer's buffers by; releasing the held one would uncache the id while the
        // new handle is sent as cached, and each frame in it would be lost ("invalid buffer id").
        AHardwareBuffer_release(buffer);
        g_buffers[slot].width = p.c, g_buffers[slot].height = p.d;
      } else {
        if (g_buffers[slot].buffer) AHardwareBuffer_release(g_buffers[slot].buffer);
        g_buffers[slot] = (struct Buffer){id, buffer, p.c, p.d};
      }
      pthread_mutex_unlock(&g_lock);
    } else if (p.magic == kDisplayFrame) {
      if (descriptors != ((p.d & kDisplayAcquireFence) != 0)) {
        pthread_mutex_lock(&g_lock);
        ++g_accounting.received;
        ++g_accounting.invalid;
        pthread_mutex_unlock(&g_lock);
        if (fence >= 0) close(fence);
        break;
      }
      if (id == 0) {
        // The host hides the layer: the panel link's pictures under it show. Its frame stays,
        // released when the next one replaces it. The panel draws the link's pictures again
        // (DisplayLink.onScreen), and is told when the next frame is on the glass, as for the first.
        if (fence >= 0) close(fence);
        pthread_mutex_lock(&g_lock);
        g_hidden = 1;
        g_layer_shown = 0;
        apply(NULL, 0, 0, -1, 0, 0);
        pthread_mutex_unlock(&g_lock);
        continue;
      }
      struct DisplayPacket timing = {0};
      int skip = superseded(fd, &timing);
      int64_t t0 = mono_ns();
      pthread_mutex_lock(&g_lock);
      struct Buffer* b = NULL;
      for (int i = 0; i < kBuffers; ++i)
        if (g_buffers[i].buffer && g_buffers[i].id == id) b = &g_buffers[i];
      int resized = 0;
      frame_accounting_received(&g_accounting, b != NULL, g_layer != NULL, skip);
      const int had_frame = b && g_layer;
      if (had_frame && !skip) {
        apply(b->buffer, b->width, b->height, fence, p.c, p.d);
        resized = g_size_changed;
        g_size_changed = 0;
        pthread_mutex_unlock(&g_lock);
      } else {
        uint32_t generation = g_generation;
        pthread_mutex_unlock(&g_lock);
        release_frame(generation, p.c, fence, (p.d & kDisplayReleaseFences) != 0);
      }
      // Record active frame flow and retry any EAGAIN-deferred kDisplayRefresh once the socket drains.
      pthread_mutex_lock(&g_client_lock);
      if (had_frame) {
        g_frame_times[g_frame_idx] = t0;
        g_frame_idx = (g_frame_idx + 1) % kFlowFrames;
      }
      send_display_refresh_locked();
      pthread_mutex_unlock(&g_client_lock);
      // Report display-link frame work through the single unified TGID-1 ADPF session
      // (its target is clamped to the physical display period in adpf_report_display_locked).
      int64_t dt = mono_ns() - t0;
      if (dt > 0) {
        pthread_mutex_lock(&g_lock);
        int64_t target_ns = g_rate > 10.0f ? (int64_t)(1000000000.0 / g_rate) : (int64_t)g_vsync_period_ns;
        adpf_report_display_locked(dt, target_ns);
        pthread_mutex_unlock(&g_lock);
      }
      if (resized) tell_java(g_on_frame_size);
      if (timing.magic == kDisplayFrameTiming) report_frame_timing(timing);
    } else if (p.magic == kDisplayFrameTiming) {
      if (fence >= 0) close(fence);
      report_frame_timing(p);
    } else {
      if (fence >= 0) close(fence);
      break;
    }
  }
  pthread_mutex_lock(&g_lock);
  pthread_mutex_lock(&g_client_lock);
  g_client = -1;
  update_vsync_active_locked();
  ++g_generation;
  g_display_sent_ns = 0;
  memset(g_frame_times, 0, sizeof g_frame_times);
  g_frame_idx = 0;
  // Wake workers holding a duplicate of this socket before we close the connection.
  shutdown(fd, SHUT_RDWR);
  pthread_mutex_unlock(&g_client_lock);
  pace(0, 0, 0);
  if (g_layer && g_on_screen) {
    SetBufferWithRelease set = buffer_release_api();
    if (set) {
      ASurfaceTransaction* t = ASurfaceTransaction_create();
      set(t, g_layer->control, NULL, -1, NULL, on_buffer_release);
      ASurfaceTransaction_apply(t);
      ASurfaceTransaction_delete(t);
    }
  }
  g_on_screen = 0;
  g_layer_shown = 0;
  g_hidden = 0;
  // The size stays: it is the guest's panel, which a new host draws the same, and a panel laid
  // out while no frame is coming (the app coming back to the front) reads it. The next frame is
  // news either way.
  g_size_changed = 1;
  adpf_teardown_locked();
  forget_buffers();
  apply(NULL, 0, 0, -1, 0, 0);  // the layer hides: what is under it shows
  pthread_mutex_unlock(&g_lock);
  close(fd);
  LOGI("display link: the host is gone");
}

// Pins the calling thread to the performance clusters (every cpufreq policy faster than
// the slowest by 10%), when there are at least four of those CPUs; a homogeneous host is
// left alone. The mask is intersected with the thread's inherited affinity.
static void pin_to_perf_cores(void) {
  struct { long khz; cpu_set_t mask; } pols[16];
  int npol = 0;
  long min_khz = 0, max_khz = 0;
  DIR* d = opendir("/sys/devices/system/cpu/cpufreq");
  if (!d) return;
  struct dirent* e;
  while ((e = readdir(d)) != NULL && npol < 16) {
    if (strncmp(e->d_name, "policy", 6) != 0) continue;
    char path[256], buf[256];
    snprintf(path, sizeof path, "/sys/devices/system/cpu/cpufreq/%s/cpuinfo_max_freq", e->d_name);
    FILE* f = fopen(path, "r");
    if (!f) continue;
    long khz = 0;
    if (fscanf(f, "%ld", &khz) != 1) khz = 0;
    fclose(f);
    if (khz <= 0) continue;
    snprintf(path, sizeof path, "/sys/devices/system/cpu/cpufreq/%s/related_cpus", e->d_name);
    f = fopen(path, "r");
    if (!f) continue;
    size_t n = fread(buf, 1, sizeof buf - 1, f);
    fclose(f);
    buf[n] = '\0';
    pols[npol].khz = khz;
    CPU_ZERO(&pols[npol].mask);
    const char* p = buf;
    while (*p) {
      while (*p == ' ' || *p == ',' || *p == '\t' || *p == '\n' || *p == '\r') ++p;
      if (!*p) break;
      char* end = NULL;
      long a = strtol(p, &end, 10);
      if (end == p) break;
      p = end;
      long b = (*p == '-') ? strtol(p + 1, &end, 10) : a;
      if (end > p) p = end;
      for (long c = a; c <= b && c >= 0 && c < CPU_SETSIZE; ++c) CPU_SET((int)c, &pols[npol].mask);
    }
    if (CPU_COUNT(&pols[npol].mask) == 0) continue;
    if (min_khz == 0 || khz < min_khz) min_khz = khz;
    if (khz > max_khz) max_khz = khz;
    ++npol;
  }
  closedir(d);
  if (npol < 2 || max_khz <= min_khz + min_khz / 10) return;
  cpu_set_t want;
  CPU_ZERO(&want);
  for (int i = 0; i < npol; ++i)
    if (pols[i].khz > min_khz + min_khz / 20) CPU_OR(&want, &want, &pols[i].mask);
  if (CPU_COUNT(&want) < 4) return;
  cpu_set_t cur, eff;
  if (sched_getaffinity(0, sizeof cur, &cur) != 0) return;
  CPU_AND(&eff, &want, &cur);
  if (CPU_COUNT(&eff) > 0) sched_setaffinity(0, sizeof eff, &eff);
}

static void* listen_main(void* arg) {
  (void)arg;
  setpriority(PRIO_PROCESS, 0, -8);
  pin_to_perf_cores();
  pthread_mutex_lock(&g_lock);
  adpf_register_self_tid_locked((int32_t)syscall(SYS_gettid));
  pthread_mutex_unlock(&g_lock);
  struct sockaddr_un sa = {0};
  sa.sun_family = AF_UNIX;
  const size_t n = strlen(IDROID_DISPLAY_LINK_NAME);
  memcpy(sa.sun_path + 1, IDROID_DISPLAY_LINK_NAME, n);
  int ls = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
  if (ls < 0 || bind(ls, (struct sockaddr*)&sa, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n)) != 0 ||
      listen(ls, 1) != 0) {
    LOGI("display link: cannot listen: %s", strerror(errno));
    if (ls >= 0) close(ls);
    return NULL;
  }
  for (;;) {
    int fd = accept4(ls, NULL, NULL, SOCK_CLOEXEC);
    if (fd < 0) {
      if (errno == EINTR) continue;
      break;
    }
    serve(fd);
  }
  close(ls);
  return NULL;
}

static void ensure_started_locked(void) {  // g_lock held
  if (g_started) return;
  g_started = 1;
  resolve_ndk_apis();
  g_on_commit = dlsym(RTLD_DEFAULT, "ASurfaceTransaction_setOnCommit");
  pthread_t t1, t2, t3;
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  pthread_create(&t1, &attr, listen_main, NULL);
  pthread_create(&t2, &attr, vsync_main, NULL);
  pthread_create(&t3, &attr, release_worker_main, NULL);
  pthread_attr_destroy(&attr);
}

// The surface the layer lies on (null: none), from the panel's view.
JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setSurface(JNIEnv* env, jclass cls, jobject surface,
                                                                   jobject parent) {
  if (g_vm == NULL) (*env)->GetJavaVM(env, &g_vm);
  if (g_display_link == NULL) g_display_link = (jclass)(*env)->NewGlobalRef(env, cls);
  if (g_on_frame_size == NULL) {
    g_on_frame_size = (*env)->GetStaticMethodID(env, cls, "onFrameSize", "()V");
    if (g_on_frame_size == NULL) (*env)->ExceptionClear(env);  // no such method: the panel stays as it is
  }
  if (g_on_layer_shown == NULL) {
    g_on_layer_shown = (*env)->GetStaticMethodID(env, cls, "onLayerShown", "()V");
    if (g_on_layer_shown == NULL) (*env)->ExceptionClear(env);
  }
  pthread_mutex_lock(&g_lock);
  // The parent the layer lies on: the view's own control (Android 14's bridge from
  // SurfaceView.getSurfaceControl()), else a host layer of ours on the window.
  ANativeWindow* new_window = NULL;
  ASurfaceControl* new_parent = NULL;
  int new_owned = 0;
  if (surface) {
    if (parent) {
      ASurfaceControl* (*from_java)(JNIEnv*, jobject) = dlsym(RTLD_DEFAULT, "ASurfaceControl_fromJava");
      if (from_java) new_parent = from_java(env, parent);
    }
    if (!new_parent) {
      new_window = ANativeWindow_fromSurface(env, surface);
      if (new_window) new_parent = ASurfaceControl_createFromWindow(new_window, "iDroid panel host");
      if (new_parent) new_owned = 1;
      else if (new_window) { ANativeWindow_release(new_window); new_window = NULL; }
    }
  }
  if (g_layer && new_parent) {
    // Move the live buffer-bearing layer onto the new output parent atomically so an
    // active or idle frame keeps its buffer ownership and fences across display switches.
    ASurfaceTransaction* t = ASurfaceTransaction_create();
    if (new_owned) {
      ASurfaceTransaction_setVisibility(t, new_parent, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
      ASurfaceTransaction_setZOrder(t, new_parent, 1);
    }
    ASurfaceTransaction_reparent(t, g_layer->control, new_parent);
    if (g_cursor_control) ASurfaceTransaction_reparent(t, g_cursor_control, new_parent);
    if (g_parent && g_parent_owned) ASurfaceTransaction_reparent(t, g_parent, NULL);
    g_rate_set = 0;  // a new display surface may target a different refresh rate
    set_shown(t);
    set_rate(t);
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
    if (g_parent) ASurfaceControl_release(g_parent);
    if (g_window) ANativeWindow_release(g_window);
    g_parent = new_parent;
    g_window = new_window;
    g_parent_owned = new_owned;
  } else {
    if (g_layer) {
      ASurfaceTransaction* t = ASurfaceTransaction_create();
      SetBufferWithRelease set = buffer_release_api();
      if (set && g_on_screen) set(t, g_layer->control, NULL, -1, NULL, on_buffer_release);
      if (g_cursor_control) {
        ASurfaceTransaction_setVisibility(t, g_cursor_control, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
        ASurfaceTransaction_reparent(t, g_cursor_control, NULL);
        ASurfaceControl_release(g_cursor_control);
        g_cursor_control = NULL;
      }
      ASurfaceTransaction_reparent(t, g_layer->control, NULL);
      if (g_parent && g_parent_owned) ASurfaceTransaction_reparent(t, g_parent, NULL);
      if (!set && g_on_screen && g_client >= 0) {
        // Removing the layer is the transaction that releases its last buffer.
        struct Shown* shown = malloc(sizeof *shown);
        if (shown) {
          *shown = (struct Shown){g_generation, g_on_screen_seq, 1, g_layer};
          ++g_layer->holds;
          ASurfaceTransaction_setOnComplete(t, shown, on_complete);
        }
      }
      ASurfaceTransaction_apply(t);
      ASurfaceTransaction_delete(t);
      layer_drop(g_layer);
      g_layer = NULL;
    } else if (g_parent && g_parent_owned) {
      ASurfaceTransaction* t = ASurfaceTransaction_create();
      ASurfaceTransaction_reparent(t, g_parent, NULL);
      ASurfaceTransaction_apply(t);
      ASurfaceTransaction_delete(t);
    }
    if (g_parent) {
      ASurfaceControl_release(g_parent);
      g_parent = NULL;
    }
    if (g_window) {
      ANativeWindow_release(g_window);
      g_window = NULL;
    }
    g_parent_owned = 0;
    g_on_screen = 0;
    g_layer_shown = 0;
    g_hidden = 0;
    if (new_parent) {
      ASurfaceControl* control = ASurfaceControl_create(new_parent, "iDroid panel");
      if (control) {
        g_layer = calloc(1, sizeof *g_layer);
        if (!g_layer) {
          ASurfaceControl_release(control);
          ASurfaceControl_release(new_parent);
          if (new_window) ANativeWindow_release(new_window);
          g_rate_set = 0;
          g_has_surface = (surface != NULL);
          update_vsync_active_locked();
          pace(0, 0, 0);
          send_showing();
          ensure_started_locked();
          pthread_mutex_unlock(&g_lock);
          return;
        }
        g_layer->control = control;
        g_layer->holds = 1;
        g_parent = new_parent;
        g_window = new_window;
        g_parent_owned = new_owned;
        attach_cursor_image();
        if (new_owned) {
          ASurfaceTransaction* t = ASurfaceTransaction_create();
          ASurfaceTransaction_setVisibility(t, g_parent, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
          ASurfaceTransaction_setZOrder(t, g_parent, 1);
          ASurfaceTransaction_apply(t);
          ASurfaceTransaction_delete(t);
        }
      } else {
        ASurfaceControl_release(new_parent);
        if (new_window) ANativeWindow_release(new_window);
      }
    } else if (new_window) {
      ANativeWindow_release(new_window);
    }
    g_rate_set = 0;  // a new layer has no rate yet
  }
  g_has_surface = (surface != NULL);
  update_vsync_active_locked();
  pace(0, 0, 0);
  send_showing();
  ensure_started_locked();
  pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setPacing(JNIEnv* env, jclass cls, jlong period_ns,
                                                                   jlong duration_ns, jboolean drag) {
  (void)env;
  (void)cls;
  if (g_on_commit) pace(period_ns, duration_ns, drag);
}

// How many pictures a second the host sends at most.
JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setFrameRate(JNIEnv* env, jclass cls, jfloat hz) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  g_rate = hz;
  if (hz > 10.0f) {
    int64_t target_ns = (int64_t)(1000000000.0 / hz);
    if (target_ns >= 4000000ll && target_ns <= 50000000ll && target_ns != g_adpf_target_ns) {
      g_adpf_target_ns = target_ns;
      if (g_adpf_session && fn_adpf_update_target) {
        fn_adpf_update_target(g_adpf_session, g_adpf_target_ns);
      }
    }
  }
  if (g_layer && g_rate != g_rate_set) {
    ASurfaceTransaction* t = ASurfaceTransaction_create();
    set_rate(t);
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
  }
  send_pressure_locked();
  pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setPanel(JNIEnv* env, jclass cls, jint left, jint top,
                                                                   jint width, jint height, jint quarter_turns,
                                                                   jboolean on) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  g_left = left, g_top = top, g_width = width, g_height = height;
  g_transform = transform_for_quarter_turns(quarter_turns);
  g_shown = on;
  if (!on) pace(0, 0, 0);
  if (g_layer) {
    ASurfaceTransaction* t = ASurfaceTransaction_create();
    if (g_on_screen && g_width > 0 && g_height > 0) {
      ARect source = {0, 0, (int32_t)g_frame_width, (int32_t)g_frame_height};
      ARect dest = {g_left, g_top, g_left + g_width, g_top + g_height};
      ASurfaceTransaction_setGeometry(t, g_layer->control, &source, &dest, g_transform);
    }
    set_shown(t);
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
  }
  pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setAlpha(JNIEnv* env, jclass cls, jfloat alpha) {
  (void)env;
  (void)cls;
  if (alpha < 0) alpha = 0;
  if (alpha > 1) alpha = 1;
  pthread_mutex_lock(&g_lock);
  if (alpha != g_alpha) {
    g_alpha = alpha;
    if (g_layer) {
      ASurfaceTransaction* t = ASurfaceTransaction_create();
      set_shown(t);
      ASurfaceTransaction_apply(t);
      ASurfaceTransaction_delete(t);
    }
  }
  pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jlong JNICALL Java_dev_idroid_panel_DisplayLink_frameCount(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  int64_t n = g_frames;
  pthread_mutex_unlock(&g_lock);
  return n;
}

// Received, eligible, skipped, invalid, no-layer, submitted, committed and
// whether commits are observable at all (ASurfaceTransaction_setOnCommit).
// Committed is a transaction stage, never physical presentation.
JNIEXPORT jlongArray JNICALL Java_dev_idroid_panel_DisplayLink_frameAccountingNative(JNIEnv* env,
                                                                                     jclass cls) {
  (void)cls;
  jlong values[8];
  pthread_mutex_lock(&g_lock);
  values[0] = g_accounting.received;
  values[1] = g_accounting.eligible;
  values[2] = g_accounting.skipped;
  values[3] = g_accounting.invalid;
  values[4] = g_accounting.no_layer;
  values[5] = g_accounting.submitted;
  values[6] = __atomic_load_n(&g_accounting.committed, __ATOMIC_RELAXED);
  values[7] = g_on_commit != NULL;
  pthread_mutex_unlock(&g_lock);
  jlongArray out = (*env)->NewLongArray(env, 8);
  if (out) (*env)->SetLongArrayRegion(env, out, 0, 8, values);
  return out;
}

JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_nativeConfigureTuning(JNIEnv* env, jclass cls,
                                                                               jboolean adpf, jboolean vsync,
                                                                               jint glassPermille, jboolean adaptiveGlass) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  g_adpf_enabled = adpf ? 1 : 0;
  if (!g_adpf_enabled) adpf_teardown_locked();
  g_vsync_enabled = vsync ? 1 : 0;
  update_vsync_active_locked();
  g_glass_base_permille = glassPermille;
  g_glass_adaptive = adaptiveGlass ? 1 : 0;
  send_pressure_locked();
  pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_nativeReportTrimMemory(JNIEnv* env, jclass cls, jint level) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  g_trim_level = level;
  send_pressure_locked();
  pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jint JNICALL Java_dev_idroid_panel_DisplayLink_nativeThermalStatus(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  int32_t s = g_thermal_status;
  pthread_mutex_unlock(&g_lock);
  return s;
}

// The size of the picture the host's frames carry, as the last one said it, in one read: width
// in the high half, height in the low, and 0 where none has come. Under hardware rendering no
// frame reaches PanelView's bitmap, so this is what its layout reads the panel's shape from.
JNIEXPORT jlong JNICALL Java_dev_idroid_panel_DisplayLink_frameSizeNative(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  jlong size = (jlong)g_frame_width << 32 | (jlong)g_frame_height;
  pthread_mutex_unlock(&g_lock);
  return size;
}

// Whether the layer's first transaction has completed on SurfaceFlinger.
JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_DisplayLink_onScreenNative(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  jboolean shown = g_layer_shown ? JNI_TRUE : JNI_FALSE;
  pthread_mutex_unlock(&g_lock);
  return shown;
}

JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setCursorImage(
    JNIEnv* env, jclass cls, jint width, jint height, jbyteArray rgba) {
  (void)cls;
  if (!rgba || width <= 0 || height <= 0 || width > 1024 || height > 1024) return;
  const jsize need = width * height * 4;
  if ((*env)->GetArrayLength(env, rgba) < need) return;
  jbyte* bytes = (*env)->GetByteArrayElements(env, rgba, NULL);
  if (!bytes) return;

  // Allocate a fresh buffer for each bitmap change so rapid cursor changes never overwrite
  // a buffer SurfaceFlinger has not yet finished presenting.
  AHardwareBuffer* buf = NULL;
  AHardwareBuffer_Desc desc = {
      .width = (uint32_t)width,
      .height = (uint32_t)height,
      .layers = 1,
      .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
      .usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
               AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY,
  };
  int copied = 0;
  if (AHardwareBuffer_allocate(&desc, &buf) == 0 && buf) {
    AHardwareBuffer_Desc info = {0};
    AHardwareBuffer_describe(buf, &info);
    void* mapped = NULL;
    if (AHardwareBuffer_lock(buf, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &mapped) == 0 &&
        mapped) {
      const size_t row_bytes = (size_t)width * 4;
      const size_t dst_stride = (size_t)info.stride * 4;
      const uint8_t* src = (const uint8_t*)bytes;
      uint8_t* dst = (uint8_t*)mapped;
      for (jint y = 0; y < height; ++y) {
        memcpy(dst + (size_t)y * dst_stride, src + (size_t)y * row_bytes, row_bytes);
      }
      AHardwareBuffer_unlock(buf, NULL);
      copied = 1;
    }
    if (!copied) {
      AHardwareBuffer_release(buf);
      buf = NULL;
    }
  }
  (*env)->ReleaseByteArrayElements(env, rgba, bytes, JNI_ABORT);
  if (!copied) return;

  pthread_mutex_lock(&g_lock);
  if (g_cursor_buffer) AHardwareBuffer_release(g_cursor_buffer);
  g_cursor_buffer = buf;
  g_cursor_img_w = (uint32_t)width;
  g_cursor_img_h = (uint32_t)height;
  attach_cursor_image();
  pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setCursorPos(
    JNIEnv* env, jclass cls, jint x, jint y, jint w, jint h, jint panel_w, jint panel_h,
    jboolean visible) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  g_cursor_x = x;
  g_cursor_y = y;
  g_cursor_w = w;
  g_cursor_h = h;
  g_cursor_panel_w = panel_w > 0 ? (uint32_t)panel_w : 0;
  g_cursor_panel_h = panel_h > 0 ? (uint32_t)panel_h : 0;
  g_cursor_visible = visible ? 1 : 0;
  if (g_cursor_control) {
    ASurfaceTransaction* t = ASurfaceTransaction_create();
    set_cursor_state(t);
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
  }
  pthread_mutex_unlock(&g_lock);
}

// Whether a system listens at the panel link's socket (Kernel.panelAnswers): it takes the
// connection, or its queue is full (EAGAIN: a nonblocking connect to a Unix socket never
// waits for one). The socket is in the app's private directory; a peer that answers is
// checked to be this app's user all the same.
JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_DisplayLink_listeningNative(JNIEnv* env, jclass cls,
                                                                            jstring path) {
  (void)cls;
  struct sockaddr_un addr = {.sun_family = AF_UNIX};
  const char* chars = (*env)->GetStringUTFChars(env, path, NULL);
  if (!chars) return JNI_FALSE;
  const size_t n = strlen(chars);
  const int fits = n < sizeof addr.sun_path;
  if (fits) memcpy(addr.sun_path, chars, n + 1);
  (*env)->ReleaseStringUTFChars(env, path, chars);
  if (!fits) return JNI_FALSE;
  int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
  if (fd < 0) return JNI_FALSE;
  jboolean answers = JNI_FALSE;
  if (connect(fd, (struct sockaddr*)&addr, sizeof addr) == 0) {
    struct ucred peer;
    socklen_t len = sizeof peer;
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &len) == 0 && peer.uid == getuid()) answers = JNI_TRUE;
  } else if (errno == EAGAIN) {
    answers = JNI_TRUE;
  }
  close(fd);
  return answers;
}

// Live presented refresh rate of the physical Android display (bounded by its active mode),
// used to relax ADPF targets under thermal or power caps without reacting to idle LTPO dips.
JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setDisplayRefreshRate(
    JNIEnv* env, jclass cls, jint display_id, jfloat mode_hz, jfloat live_hz, jboolean capped) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_client_lock);
  int switched = 0;
  const float hz = display_update_refresh_state(&g_display_state, display_id, mode_hz, live_hz,
                                                capped ? 1 : 0, frames_flowing_locked(mono_ns()),
                                                &switched);
  if (switched) {
    memset(g_frame_times, 0, sizeof g_frame_times);
    g_frame_idx = 0;
  }
  if (display_refresh_period_ns(hz) > 0) {
    atomic_store_explicit(&g_display_rate, hz, memory_order_relaxed);
    send_display_refresh_locked();
  }
  pthread_mutex_unlock(&g_client_lock);
}
