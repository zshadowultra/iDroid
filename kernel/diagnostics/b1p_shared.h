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

#if defined(__cplusplus) && __cplusplus >= 202002L
#include "b1p_metrics.h"

namespace b1p {

bool enabled();
void declare(MetricId id, State state, Reason reason = Reason::none);
// Returns the preceding counter (the zero-based ordinal for an increment of one).
uint64_t add(MetricId id, uint64_t amount = 1);
uint64_t value(MetricId id);
void set(MetricId id, uint64_t value);
void observe(MetricId id, uint64_t value);
void begin_stage(MetricId id);
void finish_stage(MetricId id, uint64_t begin_us, uint64_t end_us);
inline constexpr uint64_t missing_time = UINT64_MAX;
uint64_t monotonic_us();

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

} // namespace b1p
#endif
