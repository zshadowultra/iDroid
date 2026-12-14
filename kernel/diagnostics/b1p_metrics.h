// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <atomic>
#include <bit>
#include <cstddef>
#include <cstdint>
#include <limits>

namespace b1p {

// Keep the little-endian snapshot layout in sync with B1Stats.java.
inline constexpr uint32_t magic = 0x4d503142; // bytes "B1PM"
inline constexpr uint32_t version = 2;
inline constexpr uint32_t clock_monotonic_us = 1;
inline constexpr uint64_t value_max = INT64_MAX;
inline constexpr uint32_t frame_sample_stride = 16;
inline constexpr uint32_t input_move_sample_stride = 16;
inline constexpr uint32_t correlation_capacity = 256;
inline constexpr size_t native_storage_limit = 1024 * 1024;

enum class State : uint32_t { unavailable, measured, sampled, estimated, not_exercised, incomplete };
enum class Reason : uint32_t {
  uninstrumented, none, boundary_unobservable, no_observations, partial_snapshot,
  process_table_exit_observations, panel_transport_only, dispatcher_return_only,
  unsupported_classification, home_ready_marker_proxy, guest_icon_pipeline_unobservable,
  icons_cache_file_only, icons_cache_metadata_only, icon_expected_count_unavailable,
  swap_boundary_only, gpu_display_rpc_only, control_ring_post_only, source_copy_ack_only,
  physical_display_unobservable, image_reader_only, relay_socket_only,
  android_boot_animation_only, canvas_post_only, guest_animation_unobservable,
  animation_correlation_unavailable, vulkan_submission_unobservable,
  command_completion_ring_only, gpu_timestamp_subset, runtime_host_initialization,
  renderer_selection_only, probe_refused, runtime_initialization_failed,
  canvas_post_failed, separate_frame_identities, guest_render_unobservable, bridge_send_only,
  gpu_display_route_fallback, android_touch_dispatch_only, android_uptime_event_clock,
  panel_writer_queue_only, panel_digitizer_queue_only, input_bridge_identity_unavailable,
  historical_touch_samples_forwarded, input_frame_causal_identity_unavailable,
  guest_input_processing_unobservable, next_cpu_panel_frame_receipt_only,
};

// Each family owns 16 stable slots. Unassigned slots stay unavailable.
enum MetricId : size_t {
  launch_prepare = 0, guest_files_prepare, gpu_start, guest_prep_join, guest_process_start,
  native_runtime_init, guest_bootstrap, native_launcher_enter, native_runtime_init_begin,
  native_runtime_init_end, shared_arena_init_begin, shared_arena_init_end,
  guest_initial_process_begin, guest_initial_process_started,
  guest_bootstrap_begin, guest_bootstrap_end,
  icon_requests = 16, icon_completions, icon_decode, icon_cache_hits,
  icons_cache_file_open_us, icons_cache_file_open_ok, icons_cache_file_open_failed,
  icons_cache_metadata_lookup_us, icons_cache_metadata_positive_hit,
  icons_cache_metadata_negative_hit, icons_cache_metadata_miss, icons_cache_metadata_bypass,
  icons_cache_fadvise_us, icons_cache_fadvise_failed, icons_cache_madvise_us, icons_cache_madvise_failed,
  frame_swap_begins = 32, frame_gpu_present_rpc_us, frame_gpu_control_post_cpu_us,
  frame_gpu_copy_ack_wait_us, frame_presented,
  frame_software_swap_begin_to_end_us, frame_hardware_swap_begin_to_end_us,
  frame_software_swap_end_to_publish_us, frame_hardware_swap_end_to_publish_us,
  frame_software_cpu_composition_us, frame_hardware_cpu_composition_us,
  frame_gpu_image_acquire_us, frame_gpu_relay_send_us,
  frame_unmatched, frame_correlation_overflow, frame_swap_ends,
  animation_ticks = 48, animation_active, animation_frames_displayed, animation_windows,
  animation_frames_produced, animation_frames_submitted, animation_frames_completed,
  animation_frames_replaced, animation_frames_dropped_explicit, animation_unmatched,
  animation_refresh_millihz, guest_animation,
  frame_guest_request = 60, frame_guest_scene_update, frame_guest_render, frame_request_to_present,
  input_events_eligible = 64, input_socket_to_guest_queue_us, input_events_delivered,
  input_event_to_android_us,
  hostlink_async_completion = 77, panel_ingress_service, panel_egress_service,
  guest_births = 80, guest_exits, trap_dispatch, trap_duration, hostlink_requests,
  guest_birth_attempts, guest_birth_failures, guest_live_observed, guest_live_peak,
  guest_process_slots_dropped, trap_dispatch_errors, trap_unknown_total,
  hostlink_completions, hostlink_errors, hostlink_bytes_in, hostlink_bytes_out,
  gpu_bridge_requests = 96, gpu_command_duration, gpu_completion_delivery,
  gpu_runtime_requested, gpu_runtime_initialized, gpu_hardware_submit_attempts,
  gpu_hardware_submit_success, gpu_hardware_submit_failures, gpu_hardware_completions,
  gpu_completion_errors, gpu_runtime_fallback_events, gpu_software_frames, gpu_hardware_frames,
  gpu_queue_publications, gpu_completion_records, gpu_completion_records_lost,
  frame_sampled_begins = 68, frame_outstanding, frame_present_interval, frame_buffer_wait,
  gpu_display_fallbacks, frame_panel_scan_us, frame_panel_send_us,
  gpu_hardware_submit_cpu_us = 75, gpu_hardware_submit_to_completion_us = 76,
  memory_samples = 112, memory_rss, memory_pss,
  input_bridge_queue_us, input_events_sampled, input_events_coalesced_observed,
  input_events_cancelled, input_correlation_dropped,
  attach_failures = 120, snapshot_failures, slot_exhausted, records_dropped,
  guest_runtime_attached, gpu_host_attachments, shared_arena_init, guest_ui_ready,
  // Schema v2: CPU panel transport split by frame type (plan Package 4).
  frame_panel_send_dirty_us = 128, frame_cpu_full_sent, frame_cpu_dirty_sent,
  frame_cpu_full_send_failed, frame_cpu_dirty_send_failed,
  metric_slots = 144,
};

inline constexpr size_t linear_buckets = 256;
inline constexpr size_t log_buckets = 14;
inline constexpr size_t bucket_count = linear_buckets + log_buckets;
inline constexpr uint64_t linear_width_us = 250;
inline constexpr uint64_t log_start_us = linear_buckets * linear_width_us;
inline constexpr uint64_t overflow_start_us = log_start_us << log_buckets;

// Eligible ordinals start at zero. Gesture starts/ends bypass the move sampler.
constexpr bool sampled(uint64_t ordinal, uint32_t power_of_two_stride) {
  return (ordinal & (power_of_two_stride - 1)) == 0;
}

constexpr bool add_saturated(uint64_t& value, uint64_t increment) {
  if (increment > value_max - value) {
    value = value_max;
    return true;
  }
  value += increment;
  return false;
}

struct Metric {
  State state{};
  Reason reason{};
  uint64_t counter{}, eligible{}, observed{}, dropped{}, saturated{};
  uint64_t count{}, total_us{}, min_us{}, max_us{}, over_16700{}, over_50000{}, overflow{};
  uint64_t buckets[bucket_count]{};

  // One writer or externally synchronized. A live cross-process publication protocol
  // must be supplied by the transport; this layout also serves as its snapshot format.
  void add(uint64_t& field, uint64_t increment) {
    if (add_saturated(field, increment)) add_saturated(saturated, 1);
  }

  void record_drop() { add(dropped, 1); }

  void record_duration(uint64_t us) {
    if (us > value_max) {
      record_drop();
      return;
    }
    if (count == value_max) {
      add_saturated(saturated, 1);
      record_drop();
      return;
    }
    if (count == 0 || us < min_us) min_us = us;
    if (us > max_us) max_us = us;
    ++count;
    add(total_us, us);
    if (us > 16700) ++over_16700;
    if (us > 50000) ++over_50000;
    if (us >= overflow_start_us) {
      ++overflow;
    } else if (us < log_start_us) {
      ++buckets[us / linear_width_us];
    } else {
      ++buckets[linear_buckets + std::bit_width(us / log_start_us) - 1];
    }
  }

  struct Interval {
    bool available;
    uint64_t lower_us, upper_us;
  };

  // Nearest rank, with inclusive bin limits. Call only on a stable snapshot.
  Interval percentile(unsigned percent) const {
    if (count == 0 || percent == 0 || percent > 100) return {};
    uint64_t rank = count / 100 * percent + (count % 100 * percent + 99) / 100;
    for (size_t i = 0; i < bucket_count; ++i) {
      if (rank > buckets[i]) {
        rank -= buckets[i];
        continue;
      }
      if (i < linear_buckets) {
        uint64_t lower = i * linear_width_us;
        return {true, lower, lower + linear_width_us - 1};
      }
      uint64_t lower = log_start_us << (i - linear_buckets);
      return {true, lower, (lower << 1) - 1};
    }
    if (rank <= overflow) return {true, overflow_start_us, max_us};
    return {};
  }
};

struct Header {
  uint32_t magic_value, schema_version, byte_size, clock_id;
  uint64_t session_msb, session_lsb;
  State snapshot_state;
  uint32_t reserved;
};

struct Snapshot {
  Header header;
  Metric metrics[metric_slots];
};

inline constexpr size_t snapshot_bytes = sizeof(Snapshot);
static_assert(std::endian::native == std::endian::little);
static_assert(std::atomic_ref<uint64_t>::is_always_lock_free);
static_assert(std::atomic_ref<uint64_t>::required_alignment == alignof(uint64_t));
static_assert(sizeof(Header) == 40 && offsetof(Header, session_msb) == 16);
static_assert(sizeof(Metric) == 2264 && offsetof(Metric, buckets) == 104);
static_assert(offsetof(Snapshot, metrics) == 40 && snapshot_bytes == 326056);
static_assert(snapshot_bytes < native_storage_limit);

constexpr Header header_for(uint64_t session_msb, uint64_t session_lsb) {
  return {magic, version, snapshot_bytes, clock_monotonic_us, session_msb, session_lsb,
          State::incomplete, 0};
}

} // namespace b1p
