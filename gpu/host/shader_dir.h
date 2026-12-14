// SPDX-License-Identifier: GPL-3.0-or-later
// Shader-replacement directory precedence for gpu-host (Phase 2 Package 3).
//
// An explicit OFF in the environment (IDROID_SHADER_REPLACE=0 or
// IDROID_SHADERS_DIR=0) is a hard disable: a --shaders-dir argument must never
// re-enable replacement over it. That conflict made the OFF setting a no-op at
// the native boundary, so no shader A/B result could be trusted. Only when
// replacement is not disabled may the argument (or a non-"0" environment
// directory) enable the override directory.
//
// Pure and header-only so tests/host/shaderdirtest.c can pin every combination
// without a Vulkan driver. This decides configuration only; whether a resolver
// ever consumes the directory is reported separately by the caller.
#pragma once

#include <string.h>

#ifdef __cplusplus
extern "C" {
#endif

struct ShaderDirDecision {
  int replace_requested;  // IDROID_SHADER_REPLACE is not an explicit "0"
  int dir_enabled;        // an override directory is in effect
  const char* dir;        // the enabled directory, or NULL when disabled/absent
  const char* source;     // "disabled_env" | "argument" | "environment" | "absent"
};

static inline struct ShaderDirDecision shader_dir_decide(const char* replace_env,
                                                         const char* dir_env,
                                                         const char* dir_arg) {
  struct ShaderDirDecision d;
  d.replace_requested = !(replace_env && strcmp(replace_env, "0") == 0);
  d.dir_enabled = 0;
  d.dir = 0;
  d.source = "absent";
  if (!d.replace_requested || (dir_env && strcmp(dir_env, "0") == 0)) {
    d.source = "disabled_env";
    return d;
  }
  if (dir_arg && dir_arg[0]) {
    d.dir_enabled = 1;
    d.dir = dir_arg;
    d.source = "argument";
  } else if (dir_env && dir_env[0]) {
    d.dir_enabled = 1;
    d.dir = dir_env;
    d.source = "environment";
  }
  return d;
}

#ifdef __cplusplus
}
#endif
