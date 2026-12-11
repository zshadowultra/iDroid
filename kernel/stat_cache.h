// Fork-safe bounded read-only stat64 cache strictly for immutable iOS System volume paths.
// Cuts LaunchServices / SpringBoard / dyld stat(2) syscalls while guaranteeing zero
// staleness for mutable trees (/var, /private/var, /tmp, /Library, /dev).
#pragma once

#include <cstdint>

#include "darwin.h"

namespace idroid::stat_cache {

// Strictly returns true ONLY for canonical paths under the immutable firmware System
// roots (/System, /Applications, /usr, /bin, /sbin). Rejects /var, /private/var, /tmp,
// /Library, /dev, and any path containing ".." traversal segments.
bool is_cacheable_immutable_path(const char* host_path);

// Look up a cached stat64 result for (host_path, follow). Returns true on cache hit.
bool lookup(const char* host_path, bool follow, darwin::stat64_* out);

// Store a successful stat64 result for an immutable host_path. No-op for non-immutable paths.
void store(const char* host_path, bool follow, const darwin::stat64_& st);

// Re-initialize rwlock and clear process-local cache cleanly after fork().
void reset_after_fork();

}  // namespace idroid::stat_cache
