// Cross-process shared-memory (shm) + fork-safe metadata cache for immutable iOS System
// volumes and generation-guarded read-only app bundles (/var/containers/Bundle/Application/).
// Cuts LaunchServices / SpringBoard / dyld / runningboardd stat(2), path::resolve lstat(2),
// and LC_CODE_SIGNATURE parsing storms while guaranteeing zero staleness for mutable trees
// (/var/mobile/Containers/Data, /tmp, /Library, /dev).
#pragma once

#include <cstddef>
#include <cstdint>

#include "darwin.h"

namespace idroid::stat_cache {

// Allocate the cross-process shared metadata arena (call once in pid 1 after shm::init()).
void init_shared();

// Strictly returns true ONLY for canonical paths under the immutable firmware System
// roots (/System, /Applications, /usr, /bin, /sbin). Rejects /var, /private/var, /tmp,
// /Library, /dev, and any path containing ".." traversal segments.
bool is_cacheable_immutable_path(const char* host_path);

// Returns true ONLY for canonical read-only app bundle paths under
// /var/containers/Bundle/Application/ or /private/var/containers/Bundle/Application/.
// Explicitly rejects /var/mobile/Containers/Data, /tmp, /Library, /dev, and "..".
bool is_cacheable_app_bundle_path(const char* host_path);

// Bumps the atomic app-bundle generation counter whenever a mutating syscall
// (open-write/create, mkdir, rmdir, unlink, rename, symlink, link, clonefile, truncate)
// touches /var/containers/Bundle or /private/var/containers/Bundle.
void invalidate_bundle_cache_if_needed(const char* host_path);
uint64_t current_bundle_gen();

// Look up / store a cached stat64 result for (host_path, follow).
enum class Lookup { bypass, miss, hit };
Lookup lookup(const char* host_path, bool follow, darwin::stat64_* out);
void store(const char* host_path, bool follow, const darwin::stat64_& st);

// Fast 4096-bit Bloom-gated exact negative lookup cache strictly for immutable
// /System/Library/ misses (.lproj / bundle probes). Zero false positives.
Lookup lookup_missing(const char* host_path, bool follow);
void store_missing(const char* host_path, bool follow);

// Cross-process resolved guest path / symlink cache for path::resolve().
// Eliminates repeated component-by-component lstat() walks on immutable & app bundle paths.
bool lookup_resolved_path(const char* guest_in, bool follow_last, char* guest_out, size_t cap);
void store_resolved_path(const char* guest_in, bool follow_last, const char* guest_out,
                         const char* host_out);

// Cross-process LC_CODE_SIGNATURE parsed metadata cache (zero heap pointers in shm).
struct SharedCodeSig {
  char ident[256];
  char team[64];
  uint32_t ents_len;
  uint32_t der_len;
  uint8_t ents[12288];
  uint8_t der[4096];
};

bool lookup_codesig(const char* guest_path, SharedCodeSig* out);
void store_codesig(const char* guest_path, const char* host_path, const SharedCodeSig& sig);

// Re-initialize process-local fallback rwlock cleanly after fork() (shared shm arena persists).
void reset_after_fork();

}  // namespace idroid::stat_cache
