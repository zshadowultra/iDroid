// SPDX-License-Identifier: GPL-3.0-or-later
// Shader OFF precedence (Phase 2 Package 3 mandatory regression):
// cc -std=gnu11 tests/host/shaderdirtest.c -o build/host/shaderdirtest
#include <assert.h>
#include <stdio.h>
#include <string.h>

#include "../../gpu/host/shader_dir.h"

int main(void) {
  // The confirmed conflict: OFF in the environment, a valid directory on the
  // command line. OFF wins; the directory stays disabled.
  struct ShaderDirDecision d = shader_dir_decide("0", "0", "/some/valid/directory");
  assert(d.replace_requested == 0 && d.dir_enabled == 0 && d.dir == NULL);
  assert(strcmp(d.source, "disabled_env") == 0);

  // Either OFF spelling alone disables, even with installed assets present.
  d = shader_dir_decide("0", "/files/gpu/shaders", "/files/gpu/shaders");
  assert(d.replace_requested == 0 && d.dir_enabled == 0);
  d = shader_dir_decide("1", "0", "/files/gpu/shaders");
  assert(d.replace_requested == 1 && d.dir_enabled == 0);
  assert(strcmp(d.source, "disabled_env") == 0);

  // Replacement enabled with a valid directory: the argument is in effect.
  d = shader_dir_decide("1", "/files/gpu/shaders", "/files/gpu/shaders");
  assert(d.replace_requested == 1 && d.dir_enabled == 1);
  assert(strcmp(d.dir, "/files/gpu/shaders") == 0 && strcmp(d.source, "argument") == 0);

  // Enabled, no argument (the Setup probe's shape): the environment directory
  // is in effect, so probe and runtime agree on the effective state.
  d = shader_dir_decide("1", "/files/gpu/shaders", NULL);
  assert(d.dir_enabled == 1 && strcmp(d.source, "environment") == 0);

  // Enabled with an absent directory: enabled-but-absent is distinct from
  // disabled; the caller reports presence separately and rendering falls back
  // to the normal shaders (no override is a lookup miss, never a failure).
  d = shader_dir_decide("1", NULL, NULL);
  assert(d.replace_requested == 1 && d.dir_enabled == 0 && strcmp(d.source, "absent") == 0);
  d = shader_dir_decide(NULL, "", "");
  assert(d.replace_requested == 1 && d.dir_enabled == 0 && strcmp(d.source, "absent") == 0);

  printf("shaderdirtest: OFF precedence and enablement cases passed\n");
  return 0;
}
