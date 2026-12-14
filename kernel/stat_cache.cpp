#include "stat_cache.h"

#include <pthread.h>

#include <atomic>
#include <cstring>

#include "path.h"
#include "profile.h"
#include "shm.h"

namespace idroid::stat_cache {
namespace {

constexpr size_t kSlots = 8192;      // power of two
constexpr size_t kNegSlots = 2048;   // power of two
constexpr size_t kPathSlots = 4096;  // power of two
constexpr size_t kSigSlots = 256;    // power of two
constexpr size_t kBloomWords = 64;   // 64 * 64 = 4096 bits
constexpr size_t kMaxKeyLen = 384;

struct Slot {
  uint64_t hash;
  uint64_t gen;  // 0 for immutable system root; bundle_gen for app bundle paths
  bool used;
  bool follow;
  char key[kMaxKeyLen];
  darwin::stat64_ value;
};

struct NegSlot {
  uint64_t hash;
  bool used;
  bool follow;
  char key[kMaxKeyLen];
};

struct PathSlot {
  uint64_t hash;
  uint64_t gen;  // 0 for immutable system root; bundle_gen for app bundle paths
  bool used;
  bool follow_last;
  char guest_in[kMaxKeyLen];
  char guest_out[kMaxKeyLen];
};

struct SigSlot {
  uint64_t hash;
  uint64_t gen;  // 0 for immutable system root; bundle_gen for app bundle paths
  bool used;
  char guest_path[256];
  SharedCodeSig sig;
};

constexpr size_t kStatShards = 16;
constexpr size_t kStatPerShard = kSlots / kStatShards;        // 256 (power of two)
constexpr size_t kPathShards = 8;
constexpr size_t kPathPerShard = kPathSlots / kPathShards;    // 256 (power of two)

struct alignas(64) PaddedLock {
  shm::Lock lock;
};

// Fixed-size cross-process shared metadata arena (zero heap pointers, -fno-exceptions -fno-rtti).
// Locks are cache-line-aligned and sharded per table/partition so 100+ iOS processes do not
// serialize on one global lock during stat/path/codesig bursts.
struct SharedArena {
  PaddedLock stat_locks[kStatShards];
  PaddedLock path_locks[kPathShards];
  PaddedLock neg_lock;
  PaddedLock sig_lock;
  alignas(64) std::atomic<uint64_t> bundle_gen{1};
  Slot slots[kSlots];
  NegSlot neg_slots[kNegSlots];
  std::atomic<uint64_t> neg_bloom[kBloomWords];
  PathSlot path_slots[kPathSlots];
  SigSlot sig_slots[kSigSlots];
};

SharedArena* g_shared = nullptr;

// Fallback process-local tables if init_shared() has not been called yet.
pthread_rwlock_t g_rwlock = PTHREAD_RWLOCK_INITIALIZER;
Slot g_local_slots[2048]{};
NegSlot g_local_neg_slots[512]{};
uint64_t g_local_neg_bloom[kBloomWords]{};
std::atomic<uint64_t> g_local_bundle_gen{1};

uint64_t fnv1a_path(const char* s, bool flag) {
  uint64_t h = 0xcbf29ce484222325ull;
  h = (h ^ static_cast<uint64_t>(flag ? 1u : 0u)) * 0x100000001b3ull;
  for (const unsigned char* p = reinterpret_cast<const unsigned char*>(s); *p; ++p) {
    h ^= *p;
    h *= 0x100000001b3ull;
  }
  return h ? h : 1ull;
}

bool contains_dotdot(const char* p) {
  const char* s = p;
  while (*s) {
    if (s[0] == '.' && s[1] == '.' && (s[2] == '\0' || s[2] == '/')) {
      if (s == p || s[-1] == '/') return true;
    }
    ++s;
  }
  return false;
}

const char* relative_to_root(const char* host_path) {
  if (!host_path || host_path[0] != '/') return nullptr;
  if (contains_dotdot(host_path)) return nullptr;
  if (strncmp(host_path, "/dev", 4) == 0 && (host_path[4] == '\0' || host_path[4] == '/')) {
    return nullptr;
  }
  const char* root = path::root();
  const size_t rl = path::root_len();
  if (!root || rl == 0 || strncmp(host_path, root, rl) != 0) return nullptr;
  const char* rel = host_path + rl;
  if (rel[0] != '/') return nullptr;
  return rel;
}

bool match_prefix(const char* rel, const char* prefix, size_t n) {
  return strncmp(rel, prefix, n) == 0 && (rel[n] == '\0' || rel[n] == '/');
}

bool is_immutable_system_library(const char* host_path) {
  if (!is_cacheable_immutable_path(host_path)) return false;
  const size_t rl = path::root_len();
  const char* rel = host_path + rl;
  return strncmp(rel, "/System/Library/", 16) == 0 ||
         strncmp(rel, "/Applications/", 14) == 0;
}

bool bloom_may_contain(const uint64_t* bloom, uint64_t h) {
  const uint32_t b1 = static_cast<uint32_t>(h & 4095u);
  const uint32_t b2 = static_cast<uint32_t>((h >> 16) & 4095u);
  return ((bloom[b1 >> 6] & (1ull << (b1 & 63u))) != 0) &&
         ((bloom[b2 >> 6] & (1ull << (b2 & 63u))) != 0);
}

bool bloom_may_contain_atomic(const std::atomic<uint64_t>* bloom, uint64_t h) {
  const uint32_t b1 = static_cast<uint32_t>(h & 4095u);
  const uint32_t b2 = static_cast<uint32_t>((h >> 16) & 4095u);
  return ((bloom[b1 >> 6].load(std::memory_order_acquire) & (1ull << (b1 & 63u))) != 0) &&
         ((bloom[b2 >> 6].load(std::memory_order_acquire) & (1ull << (b2 & 63u))) != 0);
}

void bloom_set(uint64_t* bloom, uint64_t h) {
  const uint32_t b1 = static_cast<uint32_t>(h & 4095u);
  const uint32_t b2 = static_cast<uint32_t>((h >> 16) & 4095u);
  bloom[b1 >> 6] |= (1ull << (b1 & 63u));
  bloom[b2 >> 6] |= (1ull << (b2 & 63u));
}

void bloom_set_atomic(std::atomic<uint64_t>* bloom, uint64_t h) {
  const uint32_t b1 = static_cast<uint32_t>(h & 4095u);
  const uint32_t b2 = static_cast<uint32_t>((h >> 16) & 4095u);
  bloom[b1 >> 6].fetch_or(1ull << (b1 & 63u), std::memory_order_release);
  bloom[b2 >> 6].fetch_or(1ull << (b2 & 63u), std::memory_order_release);
}

bool cacheable_kind(const char* host_path, bool* is_bundle) {
  if (is_cacheable_immutable_path(host_path)) {
    *is_bundle = false;
    return true;
  }
  if (profile::fast_launch_enabled() && is_cacheable_app_bundle_path(host_path)) {
    *is_bundle = true;
    return true;
  }
  return false;
}

}  // namespace

void init_shared() {
  if (g_shared) return;
  g_shared = shm::make<SharedArena>();
  if (g_shared) {
    g_shared->bundle_gen.store(1, std::memory_order_release);
  }
}

uint64_t current_bundle_gen() {
  if (g_shared) return g_shared->bundle_gen.load(std::memory_order_acquire);
  return g_local_bundle_gen.load(std::memory_order_acquire);
}

bool is_cacheable_immutable_path(const char* host_path) {
  const char* rel = relative_to_root(host_path);
  if (!rel) return false;

  // Strictly reject mutable trees even if nested or symlinked.
  if (match_prefix(rel, "/var", 4) || match_prefix(rel, "/private", 8) ||
      match_prefix(rel, "/tmp", 4) || match_prefix(rel, "/Library", 8) ||
      match_prefix(rel, "/dev", 4)) {
    return false;
  }

  // Strictly allow ONLY immutable firmware system roots.
  return match_prefix(rel, "/System", 7) || match_prefix(rel, "/Applications", 13) ||
         match_prefix(rel, "/usr", 4) || match_prefix(rel, "/bin", 4) ||
         match_prefix(rel, "/sbin", 5);
}

bool is_cacheable_app_bundle_path(const char* host_path) {
  const char* rel = relative_to_root(host_path);
  if (!rel) return false;

  // Strictly reject mutable user data containers, tmp, Library, and dev.
  if (strstr(rel, "/Containers/Data") != nullptr ||
      match_prefix(rel, "/tmp", 4) || match_prefix(rel, "/Library", 8) ||
      match_prefix(rel, "/dev", 4)) {
    return false;
  }

  // Allow ONLY read-only installed app bundles (guarded by atomic bundle_gen).
  return match_prefix(rel, "/var/containers/Bundle/Application", 34) ||
         match_prefix(rel, "/private/var/containers/Bundle/Application", 42);
}

void invalidate_bundle_cache_if_needed(const char* host_path) {
  const char* rel = relative_to_root(host_path);
  if (!rel) return;
  if (match_prefix(rel, "/var/containers/Bundle", 22) ||
      match_prefix(rel, "/private/var/containers/Bundle", 30)) {
    if (g_shared) {
      g_shared->bundle_gen.fetch_add(1, std::memory_order_acq_rel);
    } else {
      g_local_bundle_gen.fetch_add(1, std::memory_order_acq_rel);
    }
  }
}

Lookup lookup(const char* host_path, bool follow, darwin::stat64_* out) {
  bool is_bundle = false;
  if (!out || !profile::stat_cache_enabled() || !cacheable_kind(host_path, &is_bundle)) {
    return Lookup::bypass;
  }
  const size_t len = strlen(host_path);
  if (len >= kMaxKeyLen) return Lookup::bypass;
  const uint64_t h = fnv1a_path(host_path, follow);
  const uint64_t want_gen = is_bundle ? current_bundle_gen() : 0ull;

  if (g_shared) {
    const size_t shard = static_cast<size_t>((h >> 12) & (kStatShards - 1));
    const size_t base = shard * kStatPerShard;
    const size_t idx = static_cast<size_t>(h & (kStatPerShard - 1));
    shm::Hold hold(g_shared->stat_locks[shard].lock);
    for (size_t probe = 0; probe < 4; ++probe) {
      const Slot& sl = g_shared->slots[base + ((idx + probe) & (kStatPerShard - 1))];
      if (!sl.used) break;
      if (sl.hash == h && sl.follow == follow && sl.gen == want_gen &&
          strcmp(sl.key, host_path) == 0) {
        *out = sl.value;
        return Lookup::hit;
      }
    }
    return Lookup::miss;
  }

  const size_t idx = static_cast<size_t>(h & 2047u);
  pthread_rwlock_rdlock(&g_rwlock);
  bool hit = false;
  for (size_t probe = 0; probe < 4; ++probe) {
    const Slot& sl = g_local_slots[(idx + probe) & 2047u];
    if (!sl.used) break;
    if (sl.hash == h && sl.follow == follow && sl.gen == want_gen &&
        strcmp(sl.key, host_path) == 0) {
      *out = sl.value;
      hit = true;
      break;
    }
  }
  pthread_rwlock_unlock(&g_rwlock);
  return hit ? Lookup::hit : Lookup::miss;
}

void store(const char* host_path, bool follow, const darwin::stat64_& st) {
  bool is_bundle = false;
  if (!profile::stat_cache_enabled() || !cacheable_kind(host_path, &is_bundle)) return;
  const size_t len = strlen(host_path);
  if (len >= kMaxKeyLen) return;
  const uint64_t h = fnv1a_path(host_path, follow);
  const uint64_t gen = is_bundle ? current_bundle_gen() : 0ull;

  if (g_shared) {
    const size_t shard = static_cast<size_t>((h >> 12) & (kStatShards - 1));
    const size_t base = shard * kStatPerShard;
    const size_t idx = static_cast<size_t>(h & (kStatPerShard - 1));
    shm::Hold hold(g_shared->stat_locks[shard].lock);
    size_t target = base + idx;
    for (size_t probe = 0; probe < 4; ++probe) {
      const size_t pos = base + ((idx + probe) & (kStatPerShard - 1));
      Slot& sl = g_shared->slots[pos];
      if (!sl.used ||
          (sl.hash == h && sl.follow == follow && strcmp(sl.key, host_path) == 0) ||
          (sl.gen != 0 && sl.gen != gen)) {
        target = pos;
        break;
      }
    }
    Slot& dst = g_shared->slots[target];
    dst.hash = h;
    dst.gen = gen;
    dst.used = true;
    dst.follow = follow;
    memcpy(dst.key, host_path, len + 1);
    dst.value = st;
    return;
  }

  const size_t idx = static_cast<size_t>(h & 2047u);
  pthread_rwlock_wrlock(&g_rwlock);
  size_t target = idx;
  for (size_t probe = 0; probe < 4; ++probe) {
    const size_t pos = (idx + probe) & 2047u;
    Slot& sl = g_local_slots[pos];
    if (!sl.used || (sl.hash == h && sl.follow == follow && strcmp(sl.key, host_path) == 0)) {
      target = pos;
      break;
    }
  }
  Slot& dst = g_local_slots[target];
  dst.hash = h;
  dst.gen = gen;
  dst.used = true;
  dst.follow = follow;
  memcpy(dst.key, host_path, len + 1);
  dst.value = st;
  pthread_rwlock_unlock(&g_rwlock);
}

Lookup lookup_missing(const char* host_path, bool follow) {
  if (!profile::stat_cache_enabled() || !is_immutable_system_library(host_path)) return Lookup::bypass;
  if (strlen(host_path) >= kMaxKeyLen) return Lookup::bypass;
  const uint64_t h = fnv1a_path(host_path, follow);

  if (g_shared) {
    // Lock-free Bloom reject: bits are monotonically set-only, so 0 is a guaranteed miss.
    if (!bloom_may_contain_atomic(g_shared->neg_bloom, h)) return Lookup::miss;
    shm::Hold hold(g_shared->neg_lock.lock);
    const size_t idx = static_cast<size_t>(h & (kNegSlots - 1));
    for (size_t probe = 0; probe < 4; ++probe) {
      const NegSlot& sl = g_shared->neg_slots[(idx + probe) & (kNegSlots - 1)];
      if (!sl.used) break;
      if (sl.hash == h && sl.follow == follow && strcmp(sl.key, host_path) == 0) {
        return Lookup::hit;
      }
    }
    return Lookup::miss;
  }

  pthread_rwlock_rdlock(&g_rwlock);
  bool hit = false;
  if (bloom_may_contain(g_local_neg_bloom, h)) {
    const size_t idx = static_cast<size_t>(h & 511u);
    for (size_t probe = 0; probe < 4; ++probe) {
      const NegSlot& sl = g_local_neg_slots[(idx + probe) & 511u];
      if (!sl.used) break;
      if (sl.hash == h && sl.follow == follow && strcmp(sl.key, host_path) == 0) {
        hit = true;
        break;
      }
    }
  }
  pthread_rwlock_unlock(&g_rwlock);
  return hit ? Lookup::hit : Lookup::miss;
}

void store_missing(const char* host_path, bool follow) {
  if (!profile::stat_cache_enabled() || !is_immutable_system_library(host_path)) return;
  const size_t len = strlen(host_path);
  if (len >= kMaxKeyLen) return;
  const uint64_t h = fnv1a_path(host_path, follow);

  if (g_shared) {
    const size_t idx = static_cast<size_t>(h & (kNegSlots - 1));
    shm::Hold hold(g_shared->neg_lock.lock);
    size_t target = idx;
    for (size_t probe = 0; probe < 4; ++probe) {
      const size_t pos = (idx + probe) & (kNegSlots - 1);
      NegSlot& sl = g_shared->neg_slots[pos];
      if (!sl.used || (sl.hash == h && sl.follow == follow && strcmp(sl.key, host_path) == 0)) {
        target = pos;
        break;
      }
    }
    NegSlot& dst = g_shared->neg_slots[target];
    dst.hash = h;
    dst.used = true;
    dst.follow = follow;
    memcpy(dst.key, host_path, len + 1);
    bloom_set_atomic(g_shared->neg_bloom, h);
    return;
  }

  const size_t idx = static_cast<size_t>(h & 511u);
  pthread_rwlock_wrlock(&g_rwlock);
  size_t target = idx;
  for (size_t probe = 0; probe < 4; ++probe) {
    const size_t pos = (idx + probe) & 511u;
    NegSlot& sl = g_local_neg_slots[pos];
    if (!sl.used || (sl.hash == h && sl.follow == follow && strcmp(sl.key, host_path) == 0)) {
      target = pos;
      break;
    }
  }
  NegSlot& dst = g_local_neg_slots[target];
  dst.hash = h;
  dst.used = true;
  dst.follow = follow;
  memcpy(dst.key, host_path, len + 1);
  bloom_set(g_local_neg_bloom, h);
  pthread_rwlock_unlock(&g_rwlock);
}

bool lookup_resolved_path(const char* guest_in, bool follow_last, char* guest_out, size_t cap) {
  if (!g_shared || !profile::stat_cache_enabled() || !profile::fast_launch_enabled()) return false;
  if (!guest_in || guest_in[0] != '/' || !guest_out || cap == 0) return false;
  if (contains_dotdot(guest_in)) return false;
  const size_t len = strlen(guest_in);
  if (len == 0 || len >= kMaxKeyLen) return false;

  const uint64_t h = fnv1a_path(guest_in, follow_last);
  const size_t shard = static_cast<size_t>((h >> 11) & (kPathShards - 1));
  const size_t base = shard * kPathPerShard;
  const size_t idx = static_cast<size_t>(h & (kPathPerShard - 1));
  const uint64_t bgen = g_shared->bundle_gen.load(std::memory_order_acquire);

  shm::Hold hold(g_shared->path_locks[shard].lock);
  for (size_t probe = 0; probe < 4; ++probe) {
    const PathSlot& sl = g_shared->path_slots[base + ((idx + probe) & (kPathPerShard - 1))];
    if (!sl.used) break;
    if (sl.hash == h && sl.follow_last == follow_last &&
        (sl.gen == 0 || sl.gen == bgen) &&
        strcmp(sl.guest_in, guest_in) == 0) {
      size_t out_len = strlen(sl.guest_out);
      if (out_len >= cap) return false;
      memcpy(guest_out, sl.guest_out, out_len + 1);
      return true;
    }
  }
  return false;
}

void store_resolved_path(const char* guest_in, bool follow_last, const char* guest_out,
                         const char* host_out) {
  if (!g_shared || !profile::stat_cache_enabled() || !profile::fast_launch_enabled()) return;
  if (!guest_in || guest_in[0] != '/' || !guest_out || !host_out) return;
  if (contains_dotdot(guest_in)) return;
  bool is_bundle = false;
  if (!cacheable_kind(host_out, &is_bundle)) return;
  const size_t in_len = strlen(guest_in);
  const size_t out_len = strlen(guest_out);
  if (in_len == 0 || in_len >= kMaxKeyLen || out_len == 0 || out_len >= kMaxKeyLen) return;

  const uint64_t h = fnv1a_path(guest_in, follow_last);
  const size_t shard = static_cast<size_t>((h >> 11) & (kPathShards - 1));
  const size_t base = shard * kPathPerShard;
  const size_t idx = static_cast<size_t>(h & (kPathPerShard - 1));
  const uint64_t gen = is_bundle ? g_shared->bundle_gen.load(std::memory_order_acquire) : 0ull;

  shm::Hold hold(g_shared->path_locks[shard].lock);
  size_t target = base + idx;
  for (size_t probe = 0; probe < 4; ++probe) {
    const size_t pos = base + ((idx + probe) & (kPathPerShard - 1));
    PathSlot& sl = g_shared->path_slots[pos];
    if (!sl.used ||
        (sl.hash == h && sl.follow_last == follow_last && strcmp(sl.guest_in, guest_in) == 0) ||
        (sl.gen != 0 && sl.gen != gen)) {
      target = pos;
      break;
    }
  }
  PathSlot& dst = g_shared->path_slots[target];
  dst.hash = h;
  dst.gen = gen;
  dst.used = true;
  dst.follow_last = follow_last;
  memcpy(dst.guest_in, guest_in, in_len + 1);
  memcpy(dst.guest_out, guest_out, out_len + 1);
}

bool lookup_codesig(const char* guest_path, SharedCodeSig* out) {
  if (!g_shared || !profile::stat_cache_enabled() || !profile::fast_launch_enabled()) return false;
  if (!guest_path || !out) return false;
  const size_t len = strlen(guest_path);
  if (len == 0 || len >= 256) return false;

  const uint64_t h = fnv1a_path(guest_path, true);
  const size_t idx = static_cast<size_t>(h & (kSigSlots - 1));
  const uint64_t bgen = g_shared->bundle_gen.load(std::memory_order_acquire);

  shm::Hold hold(g_shared->sig_lock.lock);
  for (size_t probe = 0; probe < 4; ++probe) {
    const SigSlot& sl = g_shared->sig_slots[(idx + probe) & (kSigSlots - 1)];
    if (!sl.used) break;
    if (sl.hash == h && (sl.gen == 0 || sl.gen == bgen) &&
        strcmp(sl.guest_path, guest_path) == 0) {
      *out = sl.sig;
      return true;
    }
  }
  return false;
}

void store_codesig(const char* guest_path, const char* host_path, const SharedCodeSig& sig) {
  if (!g_shared || !profile::stat_cache_enabled() || !profile::fast_launch_enabled()) return;
  if (!guest_path || !host_path) return;
  bool is_bundle = false;
  if (!cacheable_kind(host_path, &is_bundle)) return;
  const size_t len = strlen(guest_path);
  if (len == 0 || len >= 256) return;
  if (sig.ents_len > sizeof(sig.ents) || sig.der_len > sizeof(sig.der)) return;

  const uint64_t h = fnv1a_path(guest_path, true);
  const size_t idx = static_cast<size_t>(h & (kSigSlots - 1));
  const uint64_t gen = is_bundle ? g_shared->bundle_gen.load(std::memory_order_acquire) : 0ull;

  shm::Hold hold(g_shared->sig_lock.lock);
  size_t target = idx;
  for (size_t probe = 0; probe < 4; ++probe) {
    const size_t pos = (idx + probe) & (kSigSlots - 1);
    SigSlot& sl = g_shared->sig_slots[pos];
    if (!sl.used || (sl.hash == h && strcmp(sl.guest_path, guest_path) == 0) ||
        (sl.gen != 0 && sl.gen != gen)) {
      target = pos;
      break;
    }
  }
  SigSlot& dst = g_shared->sig_slots[target];
  dst.hash = h;
  dst.gen = gen;
  dst.used = true;
  memcpy(dst.guest_path, guest_path, len + 1);
  dst.sig = sig;
}

void reset_after_fork() {
  // Parent thread may have held the local fallback rwlock during fork; reinitialize cleanly.
  // The cross-process shm SharedArena persists across fork/exec with its own robust shm::Lock.
  pthread_rwlock_init(&g_rwlock, nullptr);
  memset(g_local_slots, 0, sizeof g_local_slots);
  memset(g_local_neg_slots, 0, sizeof g_local_neg_slots);
  memset(g_local_neg_bloom, 0, sizeof g_local_neg_bloom);
}

}  // namespace idroid::stat_cache
