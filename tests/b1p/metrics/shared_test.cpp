// SPDX-License-Identifier: GPL-3.0-or-later
#include "diagnostics/b1p_frame.h"
#include "diagnostics/b1p_icons.h"
#include "diagnostics/b1p_shared.h"

#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

using namespace b1p;

static void frames_and_gpu(const char* path) {
  init_swap_frames();
  for (uint32_t id = 1; id <= 32; ++id) {
    add(frame_swap_begins);
    if (sample_swap(id)) frame_begin(swap_key(7, id), id == 1 ? 100 : 120);
  }
  frame_begin(swap_key(8, 1), 140);
  // Finish overlapping swaps out of order, including an ID reused in another process.
  frame_publish(swap_key(7, 17), 180, 200, 220, 240, 270, 280, true, true);
  frame_publish(swap_key(8, 1), 185, missing_time, missing_time, missing_time, missing_time,
                missing_time, false, false);
  frame_publish(swap_key(7, 1), 190, 205, 215, missing_time, missing_time, 230, false, true);
  frame_publish(swap_key(9, 1), 200, missing_time, missing_time, missing_time, missing_time,
                290, false, true);
  for (uint32_t pid = 1; pid <= correlation_capacity + 1; ++pid)
    frame_begin(swap_key(pid, 33), 300);
  for (int i = 0; i < 32; ++i) {
    renderer_frame(false);
    frame_eligible(false, false, false);
  }
  Snapshot snapshot{};
  assert(b1p_read(path, 1, 2, &snapshot, sizeof(snapshot)) == 1);
  const auto& m = snapshot.metrics;
  assert(m[frame_swap_begins].counter == 32);
  assert(m[frame_sampled_begins].counter == 3 + correlation_capacity + 1);
  assert(m[frame_hardware_swap_begin_to_end_us].count == 1);
  assert(m[frame_hardware_swap_begin_to_end_us].total_us == 60);
  assert(m[frame_software_swap_begin_to_end_us].total_us == 135);
  assert(m[frame_software_swap_begin_to_end_us].eligible == 32);
  assert(m[frame_software_swap_begin_to_end_us].dropped == 1);
  assert(m[frame_software_swap_end_to_publish_us].eligible == 32);
  assert(m[frame_software_swap_end_to_publish_us].count == 2);
  assert(m[frame_software_swap_end_to_publish_us].total_us == 130);
  assert(m[frame_software_swap_end_to_publish_us].dropped == 1);
  assert(m[frame_hardware_swap_end_to_publish_us].total_us == 100);
  assert(m[frame_hardware_cpu_composition_us].total_us == 20);
  assert(m[frame_software_cpu_composition_us].total_us == 10);
  assert(m[frame_gpu_present_rpc_us].total_us == 30);
  assert(m[frame_presented].state == State::unavailable && m[frame_presented].count == 0);
  assert(m[frame_unmatched].counter == 2 && m[frame_correlation_overflow].counter == 1);
  assert(m[frame_outstanding].counter == correlation_capacity);
  process_gone(0, 1, false);
  assert(b1p_read(path, 1, 2, &snapshot, sizeof(snapshot)) == 1);
  assert(m[frame_outstanding].counter == correlation_capacity - 1 && m[frame_unmatched].counter == 3);
  assert(m[gpu_software_frames].counter == 32 && m[gpu_hardware_frames].counter == 0);
  assert(m[gpu_runtime_initialized].counter == 0 && m[gpu_runtime_initialized].state != State::measured);
  assert(m[gpu_hardware_submit_success].state == State::unavailable);

  gpu_host_ready();
  gpu_queue_published();
  assert(b1p_read(path, 1, 2, &snapshot, sizeof(snapshot)) == 1);
  assert(m[gpu_runtime_initialized].counter == 1 && m[gpu_queue_publications].counter == 1);
  assert(m[gpu_completion_records].state == State::measured && m[gpu_completion_records].counter == 0);
  assert(m[gpu_hardware_completions].state == State::incomplete && m[gpu_hardware_completions].counter == 0);
  gpu_completion(true, false, 0, 0);
  gpu_completion(true, true, 1000000, 1020000);
  gpu_completion(false, false, 0, 0);
  assert(b1p_read(path, 1, 2, &snapshot, sizeof(snapshot)) == 1);
  assert(m[gpu_completion_records].counter == 3 && m[gpu_completion_errors].counter == 1);
  assert(m[gpu_completion_records_lost].counter == 1);
  assert(m[gpu_hardware_completions].counter == 1 && m[gpu_hardware_completions].eligible == 2);
  assert(m[gpu_command_duration].total_us == 20 && m[gpu_command_duration].count == 1);
  assert(m[gpu_hardware_submit_success].state == State::unavailable);
}

static void native_input(const char* path) {
  for (unsigned i = 0; i <= 16; ++i) {
    const auto move = input_socket_sample(1, 100);
    assert(move.chosen == (i == 0 || i == 16));
    finish_input_socket_sample(move, 120);
  }
  finish_input_socket_sample(input_socket_sample(0, 100), 130);
  finish_input_socket_sample(input_socket_sample(2, 100), missing_time);
  finish_input_socket_sample(input_socket_sample(3, 100), 99);
  Sample pending[correlation_capacity];
  for (auto& sample : pending) {
    sample = input_socket_sample(0, 100);
    assert(sample.chosen);
  }
  assert(!input_socket_sample(0, 100).chosen);
  for (auto sample : pending) finish_input_socket_sample(sample, 110);
  Snapshot snapshot{};
  assert(b1p_read(path, 1, 2, &snapshot, sizeof(snapshot)) == 1);
  const auto& metric = snapshot.metrics[input_socket_to_guest_queue_us];
  assert(metric.state == State::sampled && metric.reason == Reason::panel_digitizer_queue_only);
  assert(metric.eligible == 21 + correlation_capacity && metric.dropped == 3);
  assert(metric.count == 3 + correlation_capacity && metric.total_us == 70 + 10 * correlation_capacity);
}

int main(int argc, char** argv) {
  if (argc == 2 && std::strcmp(argv[1], "gpu-attach") == 0)
    return b1p_attach_from_env(0, 0) ? 0 : 1;

  assert(!enabled() && add(guest_births) == 0);
  static_assert(icons_cache_path("/root/private/var/mobile/Library/Caches/com.apple.IconsCache/store.index", "/root"));
  static_assert(icons_cache_path("/root/var/mobile/Library/Caches/com.apple.IconsCache", "/root"));
  static_assert(!icons_cache_path("/root/var/mobile/Library/Caches/com.apple.IconsCacheBackup/a", "/root"));
  static_assert(!icons_cache_path("/root/var/mobile/Library/Caches/MappedImageCache/a", "/root"));
  static_assert(!icons_cache_path("/root/System/Library/Assets.car", "/root"));
  static_assert(!icons_cache_path("/root/var/mobile/Library/Caches/com.apple.IconsCache/store.index", ""));
  static_assert(!icons_cache_path("/other/var/mobile/Library/Caches/com.apple.IconsCache", "/root"));
  char dir[] = "/tmp/b1p-transport-XXXXXX";
  assert(mkdtemp(dir));
  char path[128];
  snprintf(path, sizeof(path), "%s/store", dir);
  assert(b1p_create(path, 1, 2));
  struct stat info{};
  assert(stat(path, &info) == 0);
  assert(info.st_size + b1p_snapshot_size() + b1p_inventory_size() <= native_storage_limit);
  Snapshot snapshot{};
  assert(b1p_read(path, 1, 2, &snapshot, sizeof(snapshot)) == -2);
  assert(!b1p_read(path, 2, 2, &snapshot, sizeof(snapshot)));
  assert(!b1p_read(path, 1, 2, &snapshot, sizeof(snapshot) - 1));
  assert(setenv("IDROID_B1P_PATH", path, 1) == 0);
  assert(setenv("IDROID_B1P_SESSION", "00000000000000010000000000000003", 1) == 0);
  assert(!b1p_attach_from_env(1, 2));
  assert(setenv("IDROID_B1P_SESSION", "00000000000000010000000000000002", 1) == 0);
  pid_t gpu = fork();
  assert(gpu >= 0);
  if (gpu == 0) {
    execl(argv[0], argv[0], "gpu-attach", static_cast<char*>(nullptr));
    _exit(127);
  }
  int gpu_status;
  assert(waitpid(gpu, &gpu_status, 0) == gpu && WIFEXITED(gpu_status) && WEXITSTATUS(gpu_status) == 0);
  assert(b1p_read(path, 1, 2, &snapshot, sizeof(snapshot)) == -2);
  assert(b1p_attach_from_env(1, 2));
  assert(b1p_attach_from_env(1, 2));
  native_input(path);
  begin_stage(native_runtime_init);
  begin_stage(shared_arena_init);
  finish_stage(shared_arena_init, 7, 7);
  process_seen(0, getpid(), 1, 7);
  auto icon_begin = []() -> uint64_t { return 20; };
  auto icon_end = []() -> uint64_t { return 30; };
  for (unsigned i = 0; i < 10; ++i) {
    auto open = sample(icons_cache_file_open_us, 1, icon_begin);
    finish_sample(icons_cache_file_open_us, open, icon_end);
    add(icons_cache_file_open_ok);
  }
  auto lookup = sample(icons_cache_metadata_lookup_us, 1, icon_begin);
  finish_sample(icons_cache_metadata_lookup_us, lookup, icon_end);
  add(icons_cache_metadata_bypass);
  const int iterations = 30000;
  pid_t pid = fork();
  assert(pid >= 0);
  if (pid == 0) {
    for (int i = 0; i < iterations; ++i) {
      add(guest_births);
      finish_stage(guest_bootstrap, 10, 13);
    }
    _exit(0);
  }
  for (int i = 0; i < 32; ++i) {
    int result = b1p_read(path, 1, 2, &snapshot, sizeof(snapshot));
    assert(result == 1 || result == -1);
    if (result == 1) {
      const auto& m = snapshot.metrics[guest_bootstrap];
      assert(m.total_us == 3 * m.count && m.buckets[0] == m.count && m.observed == m.count);
    }
  }
  int result;
  assert(waitpid(pid, &result, 0) == pid && WIFEXITED(result) && WEXITSTATUS(result) == 0);
  assert(b1p_read(path, 1, 2, &snapshot, sizeof(snapshot)) == 1);
  assert(snapshot.metrics[guest_runtime_attached].counter == 1);
  assert(snapshot.metrics[gpu_host_attachments].counter == 1);
  const auto& opens = snapshot.metrics[icons_cache_file_open_us];
  assert(opens.state == State::measured && opens.reason == Reason::icons_cache_file_only);
  assert(opens.eligible == 10 && opens.observed == 10 && opens.count == 10 && opens.total_us == 100);
  assert(snapshot.metrics[icons_cache_file_open_ok].counter == 10);
  assert(snapshot.metrics[icon_completions].state == State::unavailable);
  assert(snapshot.metrics[icon_completions].reason == Reason::guest_icon_pipeline_unobservable);
  assert(snapshot.metrics[icons_cache_metadata_lookup_us].count == 1);
  assert(snapshot.metrics[icons_cache_metadata_bypass].counter == 1);
  assert(snapshot.metrics[icons_cache_metadata_miss].counter == 0);
  assert(!snapshot.metrics[icons_cache_fadvise_us].percentile(50).available);
  assert(snapshot.metrics[guest_births].counter == iterations);
  assert(snapshot.metrics[guest_bootstrap].count == iterations);
  assert(snapshot.metrics[native_runtime_init].state == State::incomplete);
  assert(snapshot.metrics[native_runtime_init].eligible == 1 && snapshot.metrics[native_runtime_init].count == 0);
  assert(snapshot.metrics[shared_arena_init].state == State::measured);
  assert(snapshot.metrics[shared_arena_init].count == 1 && snapshot.metrics[shared_arena_init].min_us == 0);

  ProcessIdentity inventory[process_slots];
  process_seen(1, 77, 2, 10);
  process_gone(1, 2, true);
  process_seen(1, 77, 3, 12);  // Host PID and table-slot reuse must carry a new identity.
  process_seen(1, 77, 3, 13);  // Parent and child can publish the same birth.
  process_gone(1, 2, false);
  assert(b1p_read_inventory(path, 1, 2, inventory, sizeof(inventory)) == 1);
  assert(inventory[0].host_pid == static_cast<uint64_t>(getpid()));
  assert(inventory[1].host_pid == 77 && inventory[1].guest_pid == 3 && inventory[1].observed_start_us == 12);
  process_gone(1, 3, true);
  assert(b1p_read_inventory(path, 1, 2, inventory, sizeof(inventory)) == 1);
  assert(inventory[1].host_pid == 0);

  auto clock = []() -> uint64_t { return 10; };
  auto missing = []() -> uint64_t { return missing_time; };
  declare(trap_duration, State::sampled, Reason::dispatcher_return_only);
  for (unsigned i = 0; i < 1024; ++i) {
    auto s = sample(trap_duration, 256, clock);
    assert(s.chosen == (i % 256 == 0));
    finish_sample(trap_duration, s, i == 256 ? +missing : +clock);
  }
  assert(b1p_read(path, 1, 2, &snapshot, sizeof(snapshot)) == 1);
  const auto& timing = snapshot.metrics[trap_duration];
  assert(timing.eligible == 1024 && timing.counter == 4 && timing.count == 3 && timing.dropped == 1);
  assert(timing.observed == 3 && timing.total_us == 0);
  assert(snapshot.metrics[guest_live_observed].counter == 1);
  assert(snapshot.metrics[guest_live_peak].counter == 2);
  assert(snapshot.metrics[guest_exits].counter == 2);
  frames_and_gpu(path);
  int fd = open(path, O_RDWR);
  assert(fd >= 0);
  uint32_t bad = 42;
  assert(pwrite(fd, &bad, sizeof(bad), offsetof(Header, schema_version)) == sizeof(bad));
  assert(!b1p_read(path, 1, 2, &snapshot, sizeof(snapshot)));
  uint32_t schema = version;
  assert(pwrite(fd, &schema, sizeof(schema), offsetof(Header, schema_version)) == sizeof(schema));
  assert(pwrite(fd, &bad, sizeof(bad), offsetof(Header, magic_value)) == sizeof(bad));
  assert(!b1p_read(path, 1, 2, &snapshot, sizeof(snapshot)));
  uint32_t signature = magic;
  assert(pwrite(fd, &signature, sizeof(signature), offsetof(Header, magic_value)) == sizeof(signature));
  assert(ftruncate(fd, info.st_size - 1) == 0);
  assert(!b1p_read(path, 1, 2, &snapshot, sizeof(snapshot)));
  assert(close(fd) == 0);
  assert(unlink(path) == 0 && rmdir(dir) == 0);
  printf("B1-P transport passed (mapping %lld bytes, metrics copy %zu bytes, inventory copy %zu bytes)\n",
         static_cast<long long>(info.st_size), b1p_snapshot_size(), b1p_inventory_size());
}
