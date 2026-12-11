#include "stat_cache.h"

#include <pthread.h>

#include <cstring>

#include "path.h"
#include "profile.h"

namespace idroid::stat_cache {
namespace {

constexpr size_t kSlots = 2048;  // power of two
constexpr size_t kMaxKeyLen = 384;

struct Slot {
  uint64_t hash;
  bool used;
  bool follow;
  char key[kMaxKeyLen];
  darwin::stat64_ value;
};

pthread_rwlock_t g_rwlock = PTHREAD_RWLOCK_INITIALIZER;
Slot g_slots[kSlots]{};

uint64_t fnv1a_path(const char* s, bool follow) {
  uint64_t h = 0xcbf29ce484222325ull;
  h = (h ^ static_cast<uint64_t>(follow ? 1u : 0u)) * 0x100000001b3ull;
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

}  // namespace

bool is_cacheable_immutable_path(const char* host_path) {
  if (!host_path || host_path[0] != '/') return false;
  if (contains_dotdot(host_path)) return false;
  // Never cache /dev nodes.
  if (strncmp(host_path, "/dev", 4) == 0 && (host_path[4] == '\0' || host_path[4] == '/')) {
    return false;
  }

  const char* root = path::root();
  const size_t rl = path::root_len();
  if (!root || rl == 0 || strncmp(host_path, root, rl) != 0) return false;
  const char* rel = host_path + rl;
  if (rel[0] != '/') return false;

  auto match = [&](const char* prefix, size_t n) {
    return strncmp(rel, prefix, n) == 0 && (rel[n] == '\0' || rel[n] == '/');
  };

  // Strictly reject mutable trees even if nested or symlinked.
  if (match("/var", 4) || match("/private", 8) || match("/tmp", 4) || match("/Library", 8) ||
      match("/dev", 4)) {
    return false;
  }

  // Strictly allow ONLY immutable firmware system roots.
  return match("/System", 7) || match("/Applications", 13) || match("/usr", 4) ||
         match("/bin", 4) || match("/sbin", 5);
}

bool lookup(const char* host_path, bool follow, darwin::stat64_* out) {
  if (!out || !profile::stat_cache_enabled() || !is_cacheable_immutable_path(host_path)) {
    return false;
  }
  size_t len = strlen(host_path);
  if (len >= kMaxKeyLen) return false;
  const uint64_t h = fnv1a_path(host_path, follow);
  const size_t idx = static_cast<size_t>(h & (kSlots - 1));

  pthread_rwlock_rdlock(&g_rwlock);
  bool hit = false;
  // 4-way linear probe within bounded fixed table
  for (size_t probe = 0; probe < 4; ++probe) {
    const Slot& sl = g_slots[(idx + probe) & (kSlots - 1)];
    if (!sl.used) break;
    if (sl.hash == h && sl.follow == follow && strcmp(sl.key, host_path) == 0) {
      *out = sl.value;
      hit = true;
      break;
    }
  }
  pthread_rwlock_unlock(&g_rwlock);
  return hit;
}

void store(const char* host_path, bool follow, const darwin::stat64_& st) {
  if (!profile::stat_cache_enabled() || !is_cacheable_immutable_path(host_path)) return;
  size_t len = strlen(host_path);
  if (len >= kMaxKeyLen) return;
  const uint64_t h = fnv1a_path(host_path, follow);
  const size_t idx = static_cast<size_t>(h & (kSlots - 1));

  pthread_rwlock_wrlock(&g_rwlock);
  size_t target = idx;
  for (size_t probe = 0; probe < 4; ++probe) {
    const size_t pos = (idx + probe) & (kSlots - 1);
    Slot& sl = g_slots[pos];
    if (!sl.used || (sl.hash == h && sl.follow == follow && strcmp(sl.key, host_path) == 0)) {
      target = pos;
      break;
    }
  }
  Slot& dst = g_slots[target];
  dst.hash = h;
  dst.used = true;
  dst.follow = follow;
  memcpy(dst.key, host_path, len + 1);
  dst.value = st;
  pthread_rwlock_unlock(&g_rwlock);
}

void reset_after_fork() {
  // Parent thread may have held the rwlock during fork; reinitialize cleanly in child.
  pthread_rwlock_init(&g_rwlock, nullptr);
  memset(g_slots, 0, sizeof g_slots);
}

}  // namespace idroid::stat_cache
