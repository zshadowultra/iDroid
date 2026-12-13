// SPDX-License-Identifier: GPL-3.0-or-later

#include "diagnostics/b1p_metrics.h"

#include <cassert>
#include <cstdio>
#include <initializer_list>

int main() {
  using namespace b1p;
  static Snapshot snapshot{};
  snapshot.header = header_for(0x0102030405060708, 0x1112131415161718);
  auto& metric = snapshot.metrics[frame_gpu_present_rpc_us];
  assert(!metric.percentile(50).available);
  metric.record_duration(0);
  auto single = metric.percentile(95);
  assert(single.available && single.lower_us == 0 && single.upper_us == 249);
  for (uint64_t us : {249ULL, 250ULL, 16699ULL, 16700ULL, 16701ULL, 16701ULL, 49999ULL,
                      50000ULL, 50001ULL, 63999ULL, 64000ULL, 127999ULL, 128000ULL,
                      600000000ULL, 1048575999ULL, 1048576000ULL}) {
    metric.record_duration(us);
  }
  metric.record_duration(value_max);
  metric.record_duration(value_max + 1);
  assert(metric.count == 18 && metric.total_us == value_max && metric.saturated == 1);
  assert(metric.min_us == 0 && metric.max_us == value_max && metric.dropped == 1);
  assert(metric.over_16700 == 13 && metric.over_50000 == 9 && metric.overflow == 2);
  assert(metric.percentile(50).lower_us == 50000);
  assert(metric.percentile(95).lower_us == overflow_start_us);
  assert(metric.percentile(95).upper_us == value_max);
  auto& tail = snapshot.metrics[gpu_command_duration];
  tail.record_duration(600000000);
  assert(tail.percentile(50).lower_us == 524288000 && tail.percentile(50).upper_us == 1048575999);
  metric.state = State::sampled;
  metric.reason = Reason::none;
  for (unsigned i = 0; i < 256; ++i) {
    metric.add(metric.eligible, 1);
    if (sampled(i, frame_sample_stride)) metric.add(metric.observed, 1);
  }
  metric.add(metric.counter, 12);
  assert(metric.eligible == 256 && metric.observed == 16);
  snapshot.header.snapshot_state = State::measured;
  return std::fwrite(&snapshot, sizeof snapshot, 1, stdout) == 1 ? 0 : 1;
}
