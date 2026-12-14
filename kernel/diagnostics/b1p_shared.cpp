// SPDX-License-Identifier: GPL-3.0-or-later
#include "b1p_shared.h"
#include "b1p_frame.h"

#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <initializer_list>
#include <new>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

namespace {
using namespace b1p;

struct Shared {
  Header header;
  Metric metrics[metric_slots];
  uint64_t sequences[metric_slots];
  uint64_t inventory_sequence;
  ProcessIdentity processes[process_slots];
  uint64_t swap_sequence;
  SwapRecords<correlation_capacity> swaps;
};

// One backing allocation plus one metrics copy and one inventory copy per reader.
static_assert(sizeof(Shared) + sizeof(Snapshot) + sizeof(Shared::processes) <= native_storage_limit);
static_assert(sizeof(ProcessIdentity) == 24);
static_assert(std::atomic_ref<uint32_t>::is_always_lock_free);
static_assert(std::atomic_ref<uint32_t>::required_alignment == alignof(uint32_t));
Shared* attached;

uint64_t load(uint64_t& field) {
  return std::atomic_ref<uint64_t>(field).load(std::memory_order_relaxed);
}

void store(uint64_t& field, uint64_t value) {
  std::atomic_ref<uint64_t>(field).store(value, std::memory_order_relaxed);
}

uint64_t increase(uint64_t& field, uint64_t amount, uint64_t* saturated = nullptr) {
  std::atomic_ref<uint64_t> atom(field);
  uint64_t old = atom.load(std::memory_order_relaxed);
  for (;;) {
    uint64_t next = old;
    const bool clamped = add_saturated(next, amount);
    if (atom.compare_exchange_weak(old, next, std::memory_order_relaxed)) {
      if (clamped && saturated) increase(*saturated, 1);
      return old;
    }
  }
}

void counter(Shared& shared, MetricId id) {
  Metric& metric = shared.metrics[id];
  increase(metric.counter, 1, &metric.saturated);
}

// A writer never waits. It owns the multiword part of this record until it publishes
// the next even sequence. A writer that disappears mid-update leaves an invalid record.
bool claim(uint64_t& sequence, uint64_t& previous) {
  std::atomic_ref<uint64_t> atom(sequence);
  previous = atom.load(std::memory_order_relaxed);
  return !(previous & 1) && atom.compare_exchange_strong(previous, previous + 1, std::memory_order_acq_rel);
}

void publish(uint64_t& sequence, uint64_t previous) {
  std::atomic_ref<uint64_t>(sequence).store(previous + 2, std::memory_order_release);
}

uint64_t read_sequence(uint64_t& sequence) {
  return std::atomic_ref<uint64_t>(sequence).load(std::memory_order_acquire);
}

bool unchanged(uint64_t& sequence, uint64_t previous) {
  std::atomic_thread_fence(std::memory_order_acquire);
  return load(sequence) == previous;
}

void coverage(Metric& metric, State state, Reason reason) {
  std::atomic_ref<State>(metric.state).store(state, std::memory_order_relaxed);
  std::atomic_ref<Reason>(metric.reason).store(reason, std::memory_order_relaxed);
}

bool copy_metric(Shared& shared, size_t i, Metric& out) {
  Metric& source = shared.metrics[i];
  for (int retry = 0; retry < 8; ++retry) {
    uint64_t sequence = read_sequence(shared.sequences[i]);
    if (sequence & 1) continue;
    out.state = std::atomic_ref<State>(source.state).load(std::memory_order_relaxed);
    out.reason = std::atomic_ref<Reason>(source.reason).load(std::memory_order_relaxed);
    out.counter = load(source.counter);
    out.observed = load(source.observed);
    out.eligible = load(source.eligible);
    out.dropped = load(source.dropped);
    out.saturated = load(source.saturated);
    out.count = load(source.count);
    out.total_us = load(source.total_us);
    out.min_us = load(source.min_us);
    out.max_us = load(source.max_us);
    out.over_16700 = load(source.over_16700);
    out.over_50000 = load(source.over_50000);
    out.overflow = load(source.overflow);
    for (size_t b = 0; b < bucket_count; ++b) out.buckets[b] = load(source.buckets[b]);
    if (unchanged(shared.sequences[i], sequence)) return true;
  }
  return false;
}

Shared* map(const char* path) {
  int fd = open(path, O_RDWR | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
  if (fd < 0) return nullptr;
  struct stat info{};
  void* address = MAP_FAILED;
  if (fstat(fd, &info) == 0 && S_ISREG(info.st_mode) && info.st_uid == getuid() &&
      (info.st_mode & 077) == 0 && info.st_size == sizeof(Shared)) {
    address = mmap(nullptr, sizeof(Shared), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  }
  close(fd);
  return address == MAP_FAILED ? nullptr : static_cast<Shared*>(address);
}

Shared* validated(const char* path, uint64_t msb, uint64_t lsb) {
  Shared* shared = map(path);
  if (!shared) return nullptr;
  Header& h = shared->header;
  // The creator publishes magic last, before either launch environment is installed.
  if (std::atomic_ref<uint32_t>(h.magic_value).load(std::memory_order_acquire) == magic &&
      h.schema_version == version && h.byte_size == sizeof(Shared) && h.clock_id == clock_monotonic_us &&
      h.session_msb == msb && h.session_lsb == lsb && h.snapshot_state == State::measured && !h.reserved)
    return shared;
  munmap(shared, sizeof(Shared));
  return nullptr;
}

bool parse_id(const char* text, uint64_t& msb, uint64_t& lsb) {
  if (!text || std::strlen(text) != 32) return false;
  msb = lsb = 0;
  for (int i = 0; i < 32; ++i) {
    const char c = text[i];
    const int digit = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
    if (digit < 0) return false;
    uint64_t& word = i < 16 ? msb : lsb;
    word = (word << 4) | static_cast<uint64_t>(digit);
  }
  return true;
}

void dropped(Shared& shared, Metric& metric) {
  increase(metric.dropped, 1, &metric.saturated);
  counter(shared, records_dropped);
}

void duration(Metric& metric, uint64_t us) {
  const uint64_t count = load(metric.count);
  if (count == 0 || us < load(metric.min_us)) store(metric.min_us, us);
  if (us > load(metric.max_us)) store(metric.max_us, us);
  store(metric.count, count + 1);
  increase(metric.total_us, us, &metric.saturated);
  if (us > 16700) increase(metric.over_16700, 1);
  if (us > 50000) increase(metric.over_50000, 1);
  if (us >= overflow_start_us) increase(metric.overflow, 1);
  else if (us < log_start_us) increase(metric.buckets[us / linear_width_us], 1);
  else increase(metric.buckets[linear_buckets + std::bit_width(us / log_start_us) - 1], 1);
  increase(metric.observed, 1);
}

void timed(MetricId id, uint64_t begin, uint64_t end, State state, Reason reason) {
  if (!attached) return;
  Metric& metric = attached->metrics[id];
  uint64_t& sequence = attached->sequences[id];
  uint64_t previous;
  if (begin == missing_time || end == missing_time || end < begin || !claim(sequence, previous)) {
    dropped(*attached, metric);
    return;
  }
  if (load(metric.count) == value_max || end - begin > value_max) dropped(*attached, metric);
  else {
    duration(metric, end - begin);
    coverage(metric, state, reason);
  }
  publish(sequence, previous);
}

} // namespace

int b1p_create(const char* path, uint64_t msb, uint64_t lsb) {
  int fd = open(path, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
  if (fd < 0) return 0;
  // Reserve backing storage before letting any hot-path writer touch the mapping.
#ifdef __APPLE__
  fstore_t store = {F_ALLOCATEALL, F_PEOFPOSMODE, 0, sizeof(Shared), 0};
  const bool allocated = fcntl(fd, F_PREALLOCATE, &store) == 0 && ftruncate(fd, sizeof(Shared)) == 0;
#else
  const bool allocated = posix_fallocate(fd, 0, sizeof(Shared)) == 0;
#endif
  void* p = allocated ? mmap(nullptr, sizeof(Shared), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0) : MAP_FAILED;
  close(fd);
  if (p == MAP_FAILED) {
    unlink(path);
    return 0;
  }
  auto* shared = new (p) Shared{};
  shared->header = header_for(msb, lsb);
  shared->header.magic_value = 0;
  shared->header.byte_size = sizeof(Shared);
  shared->header.snapshot_state = State::measured;
  for (MetricId id : {attach_failures, snapshot_failures, slot_exhausted, records_dropped,
                      guest_runtime_attached, gpu_host_attachments})
    coverage(shared->metrics[id], State::measured, Reason::none);
  for (MetricId id : {icon_requests, icon_completions, icon_decode, icon_cache_hits})
    coverage(shared->metrics[id], State::unavailable, Reason::guest_icon_pipeline_unobservable);
  for (MetricId id : {icons_cache_file_open_us, icons_cache_file_open_ok, icons_cache_file_open_failed,
                      icons_cache_fadvise_us, icons_cache_fadvise_failed,
                      icons_cache_madvise_us, icons_cache_madvise_failed})
    coverage(shared->metrics[id], State::measured, Reason::icons_cache_file_only);
  for (MetricId id : {icons_cache_metadata_lookup_us, icons_cache_metadata_positive_hit,
                      icons_cache_metadata_negative_hit, icons_cache_metadata_miss,
                      icons_cache_metadata_bypass})
    coverage(shared->metrics[id], State::measured, Reason::icons_cache_metadata_only);
  coverage(shared->metrics[frame_presented], State::unavailable, Reason::physical_display_unobservable);
  coverage(shared->metrics[frame_request_to_present], State::unavailable, Reason::physical_display_unobservable);
  coverage(shared->metrics[frame_present_interval], State::unavailable, Reason::physical_display_unobservable);
  coverage(shared->metrics[frame_buffer_wait], State::unavailable, Reason::separate_frame_identities);
  for (MetricId id : {frame_guest_request, frame_guest_scene_update, frame_guest_render})
    coverage(shared->metrics[id], State::unavailable, Reason::guest_render_unobservable);
  for (MetricId id : {gpu_hardware_submit_attempts, gpu_hardware_submit_success, gpu_hardware_submit_failures,
                      gpu_hardware_submit_cpu_us, gpu_hardware_submit_to_completion_us})
    coverage(shared->metrics[id], State::unavailable, Reason::vulkan_submission_unobservable);
  coverage(shared->metrics[gpu_completion_delivery], State::unavailable, Reason::separate_frame_identities);
  for (MetricId id : {gpu_hardware_completions, gpu_command_duration})
    coverage(shared->metrics[id], State::incomplete, Reason::gpu_timestamp_subset);
  std::atomic_ref<uint32_t>(shared->header.magic_value).store(magic, std::memory_order_release);
  munmap(shared, sizeof(Shared));
  return 1;
}

int b1p_attach_from_env(uintptr_t excluded_begin, uintptr_t excluded_end) {
  if (attached) return 1;
  const char* path = getenv("IDROID_B1P_PATH");
  uint64_t msb, lsb;
  if (!path || !parse_id(getenv("IDROID_B1P_SESSION"), msb, lsb)) return 0;
  Shared* shared = validated(path, msb, lsb);
  if (!shared) return 0;
  const uintptr_t address = reinterpret_cast<uintptr_t>(shared);
  if (excluded_begin < excluded_end && address < excluded_end && address + sizeof(Shared) > excluded_begin) {
    counter(*shared, attach_failures);
    munmap(shared, sizeof(Shared));
    return 0;
  }
  attached = shared;
  counter(*shared, excluded_begin < excluded_end ? guest_runtime_attached : gpu_host_attachments);
  return 1;
}

size_t b1p_snapshot_size() { return sizeof(Snapshot); }
size_t b1p_inventory_size() { return sizeof(Shared::processes); }

int b1p_read(const char* path, uint64_t msb, uint64_t lsb, void* dst, size_t size) {
  if (!dst || size != sizeof(Snapshot) || reinterpret_cast<uintptr_t>(dst) % alignof(Snapshot)) return 0;
  Shared* shared = validated(path, msb, lsb);
  if (!shared) return 0;
  auto& out = *new (dst) Snapshot;
  out.header = header_for(msb, lsb);
  int result = 1;
  for (size_t i = 0; i < metric_slots; ++i) {
    if (copy_metric(*shared, i, out.metrics[i])) continue;
    counter(*shared, snapshot_failures);
    result = -1;
    break;
  }
  // The successful copy is consistent per metric. Independent metrics have no common cut.
  if (result == 1) {
    if (!out.metrics[guest_runtime_attached].counter) result = -2;
    else out.header.snapshot_state = State::measured;
  }
  munmap(shared, sizeof(Shared));
  return result;
}

int b1p_read_inventory(const char* path, uint64_t msb, uint64_t lsb, void* dst, size_t size) {
  if (!dst || size != sizeof(Shared::processes) || reinterpret_cast<uintptr_t>(dst) % alignof(ProcessIdentity)) return 0;
  Shared* shared = validated(path, msb, lsb);
  if (!shared) return 0;
  int result = -2;
  if (load(shared->metrics[guest_runtime_attached].counter)) {
    result = -1;
    for (int retry = 0; retry < 8; ++retry) {
      uint64_t sequence = read_sequence(shared->inventory_sequence);
      if (sequence & 1) continue;
      for (size_t i = 0; i < process_slots; ++i) {
        ProcessIdentity& record = shared->processes[i];
        new (static_cast<ProcessIdentity*>(dst) + i)
            ProcessIdentity{load(record.host_pid), load(record.guest_pid), load(record.observed_start_us)};
      }
      if (unchanged(shared->inventory_sequence, sequence)) {
        result = 1;
        break;
      }
    }
    if (result == -1) counter(*shared, snapshot_failures);
  }
  munmap(shared, sizeof(Shared));
  return result;
}

namespace b1p {

bool enabled() { return attached != nullptr; }

namespace {
struct FrameMetric {
  MetricId id;
  Reason reason;
};

constexpr FrameMetric display_metrics[] = {
    {frame_gpu_control_post_cpu_us, Reason::control_ring_post_only},
    {frame_gpu_copy_ack_wait_us, Reason::source_copy_ack_only},
    {frame_gpu_image_acquire_us, Reason::image_reader_only},
    {frame_gpu_relay_send_us, Reason::relay_socket_only},
    {frame_panel_scan_us, Reason::panel_transport_only},
    {frame_panel_send_us, Reason::panel_transport_only},
    {frame_panel_send_dirty_us, Reason::panel_transport_only},
};

void swap_span(MetricId id, uint64_t begin, uint64_t end, Reason reason = Reason::swap_boundary_only) {
  add(id);
  timed(id, begin, end, State::sampled, reason);
}
} // namespace

void init_swap_frames() {
  declare(gpu_bridge_requests, State::measured, Reason::bridge_send_only);
  declare(gpu_software_frames, State::measured, Reason::renderer_selection_only);
  declare(gpu_hardware_frames, State::measured, Reason::renderer_selection_only);
  declare(gpu_display_fallbacks, State::measured, Reason::gpu_display_route_fallback);
  for (MetricId id : {frame_swap_begins, frame_swap_ends, frame_unmatched, frame_correlation_overflow,
                      frame_sampled_begins, frame_outstanding})
    declare(id, State::measured, Reason::swap_boundary_only);
  for (MetricId id : {frame_software_swap_begin_to_end_us, frame_hardware_swap_begin_to_end_us,
                      frame_software_swap_end_to_publish_us, frame_hardware_swap_end_to_publish_us,
                      frame_software_cpu_composition_us, frame_hardware_cpu_composition_us,
                      frame_gpu_present_rpc_us, frame_panel_scan_us, frame_panel_send_us,
                      frame_panel_send_dirty_us})
    declare(id, State::incomplete, Reason::no_observations);
  for (MetricId id : {frame_cpu_full_sent, frame_cpu_dirty_sent, frame_cpu_full_send_failed,
                      frame_cpu_dirty_send_failed})
    declare(id, State::measured, Reason::panel_transport_only);
}

void renderer_frame(bool hardware) {
  if (!attached) return;
  add(hardware ? gpu_hardware_frames : gpu_software_frames);
  Metric& metric = attached->metrics[hardware ? frame_hardware_swap_begin_to_end_us
                                            : frame_software_swap_begin_to_end_us];
  increase(metric.eligible, 1, &metric.saturated);
}

void frame_eligible(bool hardware, bool composition, bool bridge) {
  if (!attached) return;
  Metric& publish = attached->metrics[hardware ? frame_hardware_swap_end_to_publish_us
                                             : frame_software_swap_end_to_publish_us];
  increase(publish.eligible, 1, &publish.saturated);
  if (composition) {
    Metric& cpu = attached->metrics[hardware ? frame_hardware_cpu_composition_us
                                           : frame_software_cpu_composition_us];
    increase(cpu.eligible, 1, &cpu.saturated);
  }
  if (bridge) {
    Metric& rpc = attached->metrics[frame_gpu_present_rpc_us];
    increase(rpc.eligible, 1, &rpc.saturated);
  }
}

void gpu_display_fallback() { add(gpu_display_fallbacks); }

void frame_begin(uint64_t key, uint64_t now) {
  if (!attached) return;
  add(frame_sampled_begins);
  uint64_t previous;
  if (!claim(attached->swap_sequence, previous)) {
    add(frame_unmatched);
    return;
  }
  if (attached->swaps.insert(key, now)) add(frame_outstanding);
  else add(frame_correlation_overflow);
  publish(attached->swap_sequence, previous);
}

void frame_publish(uint64_t key, uint64_t swap_end_us, uint64_t composition_begin_us,
                   uint64_t composition_end_us, uint64_t bridge_begin_us, uint64_t bridge_end_us,
                   uint64_t published_us, bool hardware, bool published) {
  if (!attached || !key) return;
  uint64_t previous, begin_us = missing_time;
  if (!claim(attached->swap_sequence, previous)) {
    add(frame_unmatched);
    return;
  }
  const bool found = attached->swaps.take(key, begin_us);
  if (found) set(frame_outstanding, value(frame_outstanding) - 1);
  publish(attached->swap_sequence, previous);
  if (!found || !published) add(frame_unmatched);
  swap_span(hardware ? frame_hardware_swap_begin_to_end_us : frame_software_swap_begin_to_end_us,
            begin_us, swap_end_us);
  swap_span(hardware ? frame_hardware_swap_end_to_publish_us : frame_software_swap_end_to_publish_us,
            swap_end_us, published ? published_us : missing_time);
  if (composition_begin_us != missing_time)
    swap_span(hardware ? frame_hardware_cpu_composition_us : frame_software_cpu_composition_us,
              composition_begin_us, composition_end_us);
  if (hardware && bridge_begin_us != missing_time)
    swap_span(frame_gpu_present_rpc_us, bridge_begin_us, bridge_end_us, Reason::gpu_display_rpc_only);
}

void init_display_frames() {
  for (size_t i = 0; i < static_cast<size_t>(FrameStage::panel_scan); ++i)
    declare(display_metrics[i].id, State::incomplete, display_metrics[i].reason);
}

void gpu_host_ready() {
  declare(gpu_runtime_initialized, State::measured, Reason::runtime_host_initialization);
  add(gpu_runtime_initialized);
  declare(gpu_queue_publications, State::measured, Reason::control_ring_post_only);
  for (MetricId id : {gpu_completion_records, gpu_completion_errors, gpu_completion_records_lost})
    declare(id, State::measured, Reason::command_completion_ring_only);
}

void gpu_queue_published() { add(gpu_queue_publications); }

void gpu_completion_gap() { add(gpu_completion_records_lost); }

void gpu_completion(bool complete_record, bool success, uint64_t start_ns, uint64_t end_ns) {
  if (!attached) return;
  add(gpu_completion_records);
  if (!complete_record) {
    gpu_completion_gap();
    return;
  }
  if (!success) add(gpu_completion_errors);
  auto& hardware = attached->metrics[gpu_hardware_completions];
  increase(hardware.eligible, 1, &hardware.saturated);
  auto& work = attached->metrics[gpu_command_duration];
  increase(work.eligible, 1, &work.saturated);
  if (!start_ns || end_ns < start_ns) return;
  declare(gpu_hardware_completions, State::estimated, Reason::gpu_timestamp_subset);
  add(gpu_hardware_completions);
  increase(hardware.observed, 1, &hardware.saturated);
  // The end field can be start plus accumulated GPU work for split commands.
  timed(gpu_command_duration, 0, (end_ns - start_ns) / 1000, State::estimated, Reason::gpu_timestamp_subset);
}

FrameTiming display_frame_begin(FrameStage stage) {
  const Sample result = sample(display_metrics[static_cast<size_t>(stage)].id, frame_sample_stride, monotonic_us);
  return {result.chosen, result.start_us};
}

void display_frame_end(FrameStage stage, FrameTiming timing, bool observed) {
  if (timing.chosen) display_frame_span(stage, timing.begin_us, observed ? monotonic_us() : missing_time);
}

void display_frame_expected(FrameStage stage, bool chosen) {
  if (!attached) return;
  auto& metric = attached->metrics[display_metrics[static_cast<size_t>(stage)].id];
  increase(metric.eligible, 1, &metric.saturated);
  if (chosen) increase(metric.counter, 1, &metric.saturated);
}

void display_frame_span(FrameStage stage, uint64_t begin_us, uint64_t end_us) {
  const auto& metric = display_metrics[static_cast<size_t>(stage)];
  timed(metric.id, begin_us, end_us, State::sampled, metric.reason);
}

void declare(MetricId id, State state, Reason reason) {
  if (!attached) return;
  uint64_t previous;
  if (claim(attached->sequences[id], previous)) {
    coverage(attached->metrics[id], state, reason);
    publish(attached->sequences[id], previous);
  } else dropped(*attached, attached->metrics[id]);
}

uint64_t add(MetricId id, uint64_t amount) {
  if (!attached) return 0;
  Metric& metric = attached->metrics[id];
  return increase(metric.counter, amount, &metric.saturated);
}

uint64_t value(MetricId id) { return attached ? load(attached->metrics[id].counter) : 0; }

void set(MetricId id, uint64_t value) {
  if (attached) store(attached->metrics[id].counter, value);
}

void observe(MetricId id, uint64_t value) {
  if (!attached) return;
  if (value == missing_time) {
    declare(id, State::unavailable, Reason::boundary_unobservable);
    return;
  }
  uint64_t previous;
  if (!claim(attached->sequences[id], previous)) {
    dropped(*attached, attached->metrics[id]);
    return;
  }
  Metric& metric = attached->metrics[id];
  store(metric.counter, value);
  store(metric.observed, 1);
  store(metric.eligible, 1);
  coverage(metric, State::measured, Reason::none);
  publish(attached->sequences[id], previous);
}

void begin_stage(MetricId id) {
  if (!attached) return;
  increase(attached->metrics[id].eligible, 1);
  declare(id, State::incomplete, Reason::no_observations);
}

void finish_stage(MetricId id, uint64_t begin_us, uint64_t end_us) {
  timed(id, begin_us, end_us, State::measured, Reason::none);
}

uint64_t monotonic_us() {
  const int saved_errno = errno;
  timespec now;
  const int result = clock_gettime(CLOCK_MONOTONIC, &now);
  errno = saved_errno;
  if (result != 0) return missing_time;
  return static_cast<uint64_t>(now.tv_sec) * 1000000 + now.tv_nsec / 1000;
}

void process_seen(size_t slot, uint64_t host_pid, uint64_t guest_pid, uint64_t start_us) {
  if (!attached) return;
  auto& shared = *attached;
  uint64_t previous;
  if (slot >= process_slots || !claim(shared.inventory_sequence, previous)) {
    counter(shared, slot_exhausted);
    counter(shared, guest_process_slots_dropped);
    counter(shared, records_dropped);
    return;
  }
  auto& record = shared.processes[slot];
  if (load(record.host_pid) == host_pid && load(record.guest_pid) == guest_pid) {
    publish(shared.inventory_sequence, previous);
    return;
  }
  if (!load(record.host_pid)) {
    const uint64_t live = add(guest_live_observed) + 1;
    if (live > value(guest_live_peak)) set(guest_live_peak, live);
  }
  store(record.host_pid, host_pid);
  store(record.guest_pid, guest_pid);
  store(record.observed_start_us, start_us);
  publish(shared.inventory_sequence, previous);
}

void process_gone(size_t slot, uint64_t guest_pid, bool exit_observed) {
  if (!attached) return;
  if (exit_observed) add(guest_exits);
  auto& shared = *attached;
  uint64_t previous;
  if (value(frame_outstanding) && claim(shared.swap_sequence, previous)) {
    const size_t retired = shared.swaps.retire_process(guest_pid);
    set(frame_outstanding, value(frame_outstanding) - retired);
    if (retired) add(frame_unmatched, retired);
    publish(shared.swap_sequence, previous);
  }
  if (slot >= process_slots || !claim(shared.inventory_sequence, previous)) {
    counter(shared, records_dropped);
    return;
  }
  auto& record = shared.processes[slot];
  if (load(record.host_pid) && load(record.guest_pid) == guest_pid) {
    store(record.host_pid, 0);
    store(record.guest_pid, 0);
    store(record.observed_start_us, 0);
    set(guest_live_observed, value(guest_live_observed) - 1);
  }
  publish(shared.inventory_sequence, previous);
}

// A native touch travels synchronously from the socket reader to the digitizer sink.
// It has its own move ordinal because the wire carries no Android sampling identity.
static std::atomic<uint64_t> input_move_ordinal{0};
static std::atomic<unsigned> input_samples_pending{0};

Sample input_socket_sample(uint32_t phase, uint64_t received_us) {
  if (!attached || phase > 3) return {false, missing_time};
  auto& metric = attached->metrics[input_socket_to_guest_queue_us];
  increase(metric.eligible, 1, &metric.saturated);
  if (phase == 1 && !sampled(input_move_ordinal.fetch_add(1, std::memory_order_relaxed),
                             input_move_sample_stride)) return {false, missing_time};
  if (increase(metric.counter, 1, &metric.saturated) == 0)
    declare(input_socket_to_guest_queue_us, State::incomplete, Reason::panel_digitizer_queue_only);
  if (input_samples_pending.fetch_add(1, std::memory_order_relaxed) >= correlation_capacity) {
    input_samples_pending.fetch_sub(1, std::memory_order_relaxed);
    dropped(*attached, metric);
    return {false, missing_time};
  }
  return {true, received_us};
}

void finish_input_socket_sample(Sample sample, uint64_t queued_us) {
  if (!sample.chosen) return;
  timed(input_socket_to_guest_queue_us, sample.start_us, queued_us, State::sampled,
        Reason::panel_digitizer_queue_only);
  input_samples_pending.fetch_sub(1, std::memory_order_relaxed);
}

Sample sample(MetricId id, uint32_t stride, uint64_t (*clock)()) {
  if (!attached) return {false, missing_time};
  Metric& metric = attached->metrics[id];
  const uint64_t ordinal = increase(metric.eligible, 1, &metric.saturated);
  if (ordinal == value_max || !sampled(ordinal, stride)) return {false, missing_time};
  increase(metric.counter, 1, &metric.saturated);  // Selected, including handlers that never return.
  return {true, clock()};
}

void finish_sample(MetricId id, Sample sample, uint64_t (*clock)()) {
  if (!sample.chosen) return;
  const uint64_t end = clock();
  Metric& metric = attached->metrics[id];
  uint64_t previous;
  if (sample.start_us == missing_time || end == missing_time || end < sample.start_us ||
      !claim(attached->sequences[id], previous)) {
    dropped(*attached, metric);
    return;
  }
  if (load(metric.count) == value_max || end - sample.start_us > value_max) dropped(*attached, metric);
  else duration(metric, end - sample.start_us);
  publish(attached->sequences[id], previous);
}

} // namespace b1p
