// SPDX-License-Identifier: GPL-3.0-or-later
// Formal verification of decoupled GPU completion publication & wakeup (gpu/host/gpu-host.cpp, display_out.hpp).

import fs from 'node:fs';
import { runModel } from './engine.mjs';

function assertSourceContracts() {
  const gpuHost = fs.readFileSync('gpu/host/gpu-host.cpp', 'utf8');
  const displayOut = fs.readFileSync('gpu/host/display_out.hpp', 'utf8');

  const checks = [
    ['per-client cache-line wake mutex & atomic', /alignas\(64\)\s+std::mutex wake_lock;[\s\S]*?std::atomic<uint64_t> wakes_atomic\{0\};/m.test(gpuHost)],
    ['shared_ptr client table for safe wake outside Host::lock_', /std::map<uint64_t,\s*std::shared_ptr<Client>> clients_;/.test(gpuHost)],
    ['wakes_atomic published with memory_order_release', /wakes_atomic\.store\(c->wakes,\s*std::memory_order_release\)/.test(gpuHost)],
    ['wait fast-path reads wakes_atomic with memory_order_acquire', /wakes_atomic\.load\(std::memory_order_acquire\)/.test(gpuHost)],
    ['clients woken outside Host::lock_ using shared_ptr vector', /std::vector<std::shared_ptr<Client>> to_wake;[\s\S]*?for \(const std::shared_ptr<Client>& c : to_wake\)/m.test(gpuHost)],
    ['verbose note_posted deferred to g_trace after wakeups', /if \(g_trace\) \{[\s\S]*?note_posted\(\*c, q\)/m.test(gpuHost)],
    ['5-stage CLOCK_MONOTONIC completion-stages histogram logged', /say\("completion-stages /.test(gpuHost)],
    ['ADPF report_frame runs after present_lock_ unlock', /hold\.unlock\(\);[\s\S]*?g_gpu_adpf\.report_frame\(/m.test(gpuHost)],
    ['display_out uses fixed zero-alloc inline arrays', /std::array<uint64_t,\s*kSentCap> sent_ids_\{\};/.test(displayOut)],
    ['display_out invokes on_pressure_ callback outside lock_', /if \(cb\) cb\(p\.a, p\.b, p\.c, p\.d\);/.test(displayOut)],
  ];

  let ok = true;
  for (const [label, passed] of checks) {
    console.log(`${passed ? 'pass' : 'FAIL'}  source:${label}`);
    if (!passed) ok = false;
  }
  return ok;
}

// Pure transition functions mirroring decoupled gpu-host completion delivery (max 3 command buffers).
const MAX_BUFS = 3;

function submit(s) {
  if (s.closed || s.submitted >= MAX_BUFS) throw new Error('cannot submit');
  return { ...s, submitted: s.submitted + 1 };
}

function gpuFenceDone(s) {
  if (s.gpuDone >= s.submitted) throw new Error('no pending gpu work');
  return { ...s, gpuDone: s.gpuDone + 1, memoryVisible: s.gpuDone + 1 };
}

function hostPublishAndWake(s) {
  if (s.closed || s.published >= s.gpuDone) throw new Error('nothing completed by GPU');
  // Release store: memoryVisible must already cover the newly published sequence.
  const nextPub = s.published + 1;
  if (s.memoryVisible < nextPub) throw new Error('memory visibility violated');
  return { ...s, published: nextPub, wakesAtomic: nextPub, wakePending: true };
}

function guestObserve(s) {
  if (s.closed || s.observed >= s.wakesAtomic) throw new Error('no new completion published');
  // Acquire load observes all completions up to wakesAtomic in monotonic order without duplicates.
  return { ...s, observed: s.wakesAtomic, wakePending: false };
}

function presentFrame(s) {
  if (s.closed || s.presented >= s.observed) throw new Error('nothing observed to present');
  return { ...s, presented: s.presented + 1 };
}

function detachClient(s) {
  if (s.closed) throw new Error('already closed');
  return { ...s, closed: true, wakePending: false };
}

const settled = (s) => s.closed || (s.submitted === MAX_BUFS && s.presented === MAX_BUFS);

const model = {
  name: 'decoupled GPU completion delivery (3 buffers)',
  assumptions: [
    'bounded to 3 sequential command buffers on one client queue',
    'GPU fence completes buffers in submission order and commits output writes before signaling',
    'strong fairness: enabled host publish, guest wake, and present steps are eventually taken',
  ],
  refuses: 'throw',
  init: () => ({
    submitted: 0,
    gpuDone: 0,
    memoryVisible: 0,
    published: 0,
    wakesAtomic: 0,
    observed: 0,
    presented: 0,
    wakePending: false,
    closed: false,
  }),
  terminal: settled,
  actions: [
    {
      name: 'submit',
      pre: (s) => !s.closed && s.submitted < MAX_BUFS,
      apply: submit,
      post: (b, a) => a.submitted === b.submitted + 1 || 'submitted must advance by 1',
    },
    {
      name: 'gpuFenceDone',
      pre: (s) => s.gpuDone < s.submitted,
      apply: gpuFenceDone,
      post: [
        (b, a) => a.gpuDone === b.gpuDone + 1 || 'gpuDone must advance by 1',
        (b, a) => a.memoryVisible === a.gpuDone || 'GPU writes must be visible upon fence completion',
      ],
    },
    {
      name: 'hostPublishAndWake',
      pre: (s) => !s.closed && s.published < s.gpuDone,
      apply: hostPublishAndWake,
      post: [
        (b, a) => a.published === b.published + 1 || 'published must advance by 1',
        (b, a) => a.wakesAtomic === a.published || 'wakesAtomic must mirror published sequence',
        (b, a) => a.wakePending === true || 'host publish must explicitly signal wake',
      ],
    },
    {
      name: 'guestObserve',
      pre: (s) => !s.closed && s.observed < s.wakesAtomic,
      apply: guestObserve,
      post: [
        (b, a) => a.observed === b.wakesAtomic || 'guest must observe latest published sequence',
        (b, a) => a.observed > b.observed || 'observed must strictly increase (no duplicates)',
        (b, a) => a.wakePending === false || 'wakePending clears upon observation',
      ],
    },
    {
      name: 'presentFrame',
      pre: (s) => !s.closed && s.presented < s.observed,
      apply: presentFrame,
      post: (b, a) => a.presented === b.presented + 1 || 'presented must advance by 1',
    },
    {
      name: 'detachClient',
      pre: (s) => !s.closed,
      apply: detachClient,
      post: [
        (b, a) => a.closed === true || 'detach must close client',
        (b, a) => a.wakePending === false || 'detach must unblock waiters',
      ],
    },
  ],
  invariants: [
    {
      name: 'no-early-completion',
      holds: (s) => (s.published <= s.gpuDone && s.gpuDone <= s.submitted) || 'completion published before GPU fence',
    },
    {
      name: 'monotonic-ordering-no-reorder',
      holds: (s) => (s.presented <= s.observed && s.observed <= s.wakesAtomic && s.wakesAtomic === s.published)
        || 'present/observe/publish ordering broke',
    },
    {
      name: 'release-acquire-memory-visibility',
      holds: (s) => s.published <= s.memoryVisible || 'completion became visible before GPU memory writes',
    },
  ],
  liveness: [
    {
      name: 'gpu-done-eventually-observed-or-closed',
      from: (s) => !s.closed && s.gpuDone > s.observed,
      to: (s) => s.closed || s.observed >= s.gpuDone,
    },
    {
      name: 'no-lost-wakeup-before-settlement',
      from: (s) => !s.closed && s.submitted > 0,
      to: settled,
    },
  ],
};

const srcOk = assertSourceContracts();
const modelOk = runModel(model);
process.exitCode = srcOk && modelOk ? 0 : 1;
