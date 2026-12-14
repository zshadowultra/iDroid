// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Environment is used only at host startup. Children inherit the guest mapping across fork.
int b1p_create(const char* path, uint64_t msb, uint64_t lsb);
int b1p_attach_from_env(uintptr_t excluded_begin, uintptr_t excluded_end);
size_t b1p_snapshot_size(void);
size_t b1p_inventory_size(void);
// A positive result is a stable copy, zero means there is no valid mapping, and -1 means
// a writer prevented a complete copy. -2 means the guest runtime has yet to attach.
int b1p_read(const char* path, uint64_t msb, uint64_t lsb, void* dst, size_t size);
int b1p_read_inventory(const char* path, uint64_t msb, uint64_t lsb, void* dst, size_t size);

#ifdef __cplusplus
}
#endif

#ifdef __cplusplus
namespace b1p {
// Also consumed by the C++17 GPU host. The snapshot implementation stays C++20.
enum class FrameStage { gpu_control_post, gpu_copy_ack, gpu_image_acquire, gpu_relay_send,
                        panel_scan, panel_send, panel_send_dirty };
struct FrameTiming { bool chosen; uint64_t begin_us; };
FrameTiming display_frame_begin(FrameStage stage);
void display_frame_end(FrameStage stage, FrameTiming timing, bool observed = true);
void display_frame_span(FrameStage stage, uint64_t begin_us, uint64_t end_us);
void display_frame_expected(FrameStage stage, bool chosen);
void init_display_frames();
bool enabled();
void gpu_host_ready();
void gpu_queue_published();
void gpu_completion_gap();
void gpu_completion(bool complete_record, bool success, uint64_t start_ns, uint64_t end_ns);
inline constexpr uint64_t missing_time = UINT64_MAX;
uint64_t monotonic_us();
} // namespace b1p
#endif

#if defined(__cplusplus) && __cplusplus >= 202002L
#include "b1p_metrics.h"

namespace b1p {

void declare(MetricId id, State state, Reason reason = Reason::none);
// Returns the preceding counter (the zero-based ordinal for an increment of one).
uint64_t add(MetricId id, uint64_t amount = 1);
uint64_t value(MetricId id);
void set(MetricId id, uint64_t value);
void observe(MetricId id, uint64_t value);
void begin_stage(MetricId id);
void finish_stage(MetricId id, uint64_t begin_us, uint64_t end_us);
void init_swap_frames();
void frame_begin(uint64_t key, uint64_t now);
void renderer_frame(bool hardware);
void frame_eligible(bool hardware, bool composition, bool bridge);
void gpu_display_fallback();
void frame_publish(uint64_t key, uint64_t swap_end_us, uint64_t composition_begin_us,
                   uint64_t composition_end_us, uint64_t bridge_begin_us, uint64_t bridge_end_us,
                   uint64_t published_us, bool hardware, bool published);

inline constexpr size_t process_slots = 512;
struct ProcessIdentity {
  uint64_t host_pid;
  uint64_t guest_pid;
  uint64_t observed_start_us;
};

// Updates are serialized by the existing process-table lock. A guest PID is a
// session-local birth generation. Empty slots have host_pid == 0.
void process_seen(size_t slot, uint64_t host_pid, uint64_t guest_pid, uint64_t start_us);
void process_gone(size_t slot, uint64_t guest_pid, bool exit_observed);

struct Sample {
  bool chosen;
  uint64_t start_us;
};
Sample sample(MetricId id, uint32_t stride, uint64_t (*clock)());
void finish_sample(MetricId id, Sample sample, uint64_t (*clock)());
Sample input_socket_sample(uint32_t phase, uint64_t received_us);
void finish_input_socket_sample(Sample sample, uint64_t queued_us);

} // namespace b1p
#endif
