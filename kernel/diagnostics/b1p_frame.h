// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <stddef.h>
#include <stdint.h>

namespace b1p {

// Swap IDs are issued by one process. Keep the session-local guest PID with the ID.
constexpr uint64_t swap_key(uint32_t guest_pid, uint32_t swap_id) {
  return (uint64_t{guest_pid} << 32) | swap_id;
}

// Ordinal zero is swap ID 1. Unsigned subtraction preserves sampling across wrap.
constexpr bool sample_swap(uint32_t swap_id) { return ((swap_id - 1u) & 15u) == 0; }

// Used only while holding the shared table's nonblocking writer claim.
template <size_t Capacity> struct SwapRecords {
  struct Record { uint64_t key{}, begin_us{}; };
  Record slots[Capacity]{};

  bool insert(uint64_t key, uint64_t begin_us) {
    for (auto& slot : slots) {
      if (slot.key) continue;
      slot = {key, begin_us};
      return true;
    }
    return false;
  }

  size_t retire_process(uint32_t guest_pid) {
    size_t retired = 0;
    for (auto& slot : slots) {
      if (!slot.key || (slot.key >> 32) != guest_pid) continue;
      slot = {};
      ++retired;
    }
    return retired;
  }

  bool take(uint64_t key, uint64_t& begin_us) {
    for (auto& slot : slots) {
      if (slot.key != key) continue;
      begin_us = slot.begin_us;
      slot = {};
      return true;
    }
    return false;
  }
};

} // namespace b1p
