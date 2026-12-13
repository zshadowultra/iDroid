// SPDX-License-Identifier: GPL-3.0-or-later
// Cross-block system model wiring GPU probe/CLI -> decoupled GPU completion -> adaptive 120 Hz presentation.

import { runModel } from './engine.mjs';

function bootGpu(s, mode) {
  if (s.phase !== 'probe') throw new Error('not in probe phase');
  if (mode === 'vulkan_ok') return { ...s, phase: 'running', gpuReady: true, detailRecorded: true };
  if (mode === 'refused_logged') return { ...s, phase: 'cpu_fallback', gpuReady: false, detailRecorded: true };
  throw new Error('invalid boot mode');
}

function submitAndComplete(s) {
  if (s.phase !== 'running' || s.completed >= 2 || s.wakeSignaled) throw new Error('cannot complete');
  return { ...s, completed: s.completed + 1, wakeSignaled: true };
}

function observeAndPresent(s, thermal) {
  if (s.phase !== 'running' || !s.wakeSignaled) throw new Error('no completion to present');
  const hz = thermal >= 3 ? 60 : thermal === 2 ? 90 : 120;
  return { ...s, presented: s.presented + 1, wakeSignaled: false, lastHz: hz };
}

const terminal = (s) => s.phase === 'cpu_fallback' || (s.phase === 'running' && s.presented === 2);

const model = {
  name: 'iDroid end-to-end seams (probe -> completion -> adaptive 120 Hz present)',
  assumptions: [
    'wires probe verdict, decoupled GPU completion wakeup, and adaptive thermal refresh pacing',
    'bounded to 2 rendered frames after Vulkan boot',
  ],
  refuses: 'throw',
  init: () => ({ phase: 'probe', gpuReady: false, detailRecorded: false, completed: 0, wakeSignaled: false, presented: 0, lastHz: 60 }),
  terminal,
  actions: [
    {
      name: 'bootGpu',
      params: () => ['vulkan_ok', 'refused_logged'],
      pre: (s) => s.phase === 'probe',
      apply: bootGpu,
      post: (b, a) => a.detailRecorded === true || 'probe/boot must always record diagnostic state',
    },
    {
      name: 'submitAndComplete',
      pre: (s) => s.phase === 'running' && s.completed < 2 && !s.wakeSignaled,
      apply: submitAndComplete,
      post: [
        (b, a) => a.completed === b.completed + 1 || 'completed count must increment',
        (b, a) => a.wakeSignaled === true || 'completion must explicitly wake guest',
      ],
    },
    {
      name: 'observeAndPresent',
      params: () => [0, 2, 3],
      pre: (s) => s.phase === 'running' && s.wakeSignaled,
      apply: observeAndPresent,
      post: [
        (b, a) => a.presented === b.presented + 1 || 'presented count must increment',
        (b, a) => a.wakeSignaled === false || 'wake flag must clear after observe',
      ],
    },
  ],
  invariants: [
    {
      name: 'present-never-precedes-completion',
      holds: (s) => s.presented <= s.completed || 'presented frame without completed GPU work',
    },
    {
      name: 'refused-always-has-detail',
      holds: (s) => s.phase !== 'cpu_fallback' || s.detailRecorded === true || 'fallback without recorded probe detail',
    },
    {
      name: 'refresh-within-120hz-cap',
      holds: (s) => (s.lastHz >= 60 && s.lastHz <= 120) || 'presented refresh rate violated 60..120 Hz envelope',
    },
  ],
  liveness: [
    {
      name: 'system-always-reaches-settled-state',
      from: (s) => s.phase === 'probe',
      to: terminal,
    },
  ],
};

process.exitCode = runModel(model) ? 0 : 1;
