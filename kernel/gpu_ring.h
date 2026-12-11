// Track G.3: Lock-free SPSC shared-memory async GPU command submission ring.
// Decouples iOS guest Metal command encoding from host Vulkan submission latency
// (e.g., triple-buffered frames on Mali / Adreno / Xclipse / PowerVR) without
// introducing mutex contention or blocking IPC round-trips on non-sync packets.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace idroid::gpu {

struct AsyncSubmitEntry {
  uint32_t op = 0;
  uint32_t selector = 0;
  uint64_t client_id = 0;
  uint64_t arg0 = 0;
  uint64_t arg1 = 0;
  uint64_t timestamp_ns = 0;
};

template <size_t Capacity>
struct AsyncSubmitRing {
  static_assert(Capacity >= 2 && (Capacity & (Capacity - 1)) == 0,
                "AsyncSubmitRing capacity must be a power of two >= 2");

  static constexpr size_t kMask = Capacity - 1;

  alignas(64) std::atomic<uint32_t> head{0};  // producer write index
  alignas(64) std::atomic<uint32_t> tail{0};  // consumer read index
  AsyncSubmitEntry slots[Capacity]{};

  void reset() noexcept {
    head.store(0, std::memory_order_relaxed);
    tail.store(0, std::memory_order_relaxed);
  }

  uint32_t size() const noexcept {
    const uint32_t h = head.load(std::memory_order_acquire);
    const uint32_t t = tail.load(std::memory_order_acquire);
    return h - t;
  }

  bool empty() const noexcept { return size() == 0; }
  bool full() const noexcept { return size() >= Capacity; }

  // Producer-only non-blocking push. Returns false if the ring is full.
  bool try_push(const AsyncSubmitEntry& entry) noexcept {
    const uint32_t h = head.load(std::memory_order_relaxed);
    const uint32_t t = tail.load(std::memory_order_acquire);
    if (static_cast<uint32_t>(h - t) >= Capacity) {
      return false;
    }
    slots[h & kMask] = entry;
    head.store(h + 1, std::memory_order_release);
    return true;
  }

  // Consumer-only non-blocking pop. Returns false if the ring is empty.
  bool try_pop(AsyncSubmitEntry* out) noexcept {
    const uint32_t t = tail.load(std::memory_order_relaxed);
    const uint32_t h = head.load(std::memory_order_acquire);
    if (h == t) {
      return false;
    }
    if (out) {
      *out = slots[t & kMask];
    }
    tail.store(t + 1, std::memory_order_release);
    return true;
  }
};

// Default triple-buffered async submission queue (64 in-flight descriptors).
using DefaultAsyncSubmitRing = AsyncSubmitRing<64>;

}  // namespace idroid::gpu
