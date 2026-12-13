// SPDX-License-Identifier: GPL-3.0-or-later
// Honest interleaved host-side microbenchmark for GPU completion delivery latency:
//   L = guest_observe_time - gpu_done_time
//
// IMPORTANT EVIDENCE BOUNDARY:
// This script runs in the build container (Node.js Worker Threads + SharedArrayBuffer Atomics)
// to verify the architectural difference between:
//   (A) Baseline: present-cadence polling (~16.67 ms / 60 Hz) + global-lock 256 KiB verbose parse
//       before waking the waiter, vs.
//   (B) Decoupled: immediate atomic release-store + Atomics.notify wakeup on fence completion,
//       matching our gpu/host/gpu-host.cpp change.
// It is NOT an on-device Mali-G610 MC4 GPU measurement. On-device confirmation must read the
// `completion-stages` telemetry line in `gpu-host.log` from Settings -> Share logs.

import { Worker, isMainThread, workerData } from 'node:worker_threads';

if (!isMainThread) {
  const { sab, mode, count } = workerData;
  const ctrl = new Int32Array(sab, 0, 4);      // [0]=publishedSeq, [1]=observedSeq, [2]=doneFlag, [3]=readyFlag
  const times = new BigInt64Array(sab, 16, count * 2); // [2*i]=gpuDoneNs, [2*i+1]=guestObserveNs

  Atomics.store(ctrl, 3, 1);
  Atomics.notify(ctrl, 3, 1);

  let lastObs = 0;
  while (lastObs < count) {
    if (mode === 'decoupled') {
      let cur = Atomics.load(ctrl, 0);
      while (cur <= lastObs) {
        Atomics.wait(ctrl, 0, cur, 50);
        cur = Atomics.load(ctrl, 0);
      }
      const now = process.hrtime.bigint();
      for (let seq = lastObs + 1; seq <= cur; seq++) {
        times[(seq - 1) * 2 + 1] = now;
      }
      lastObs = cur;
      Atomics.store(ctrl, 1, lastObs);
    } else {
      // Baseline: polls on a 16.67 ms present-coupled timer cadence instead of explicit wake.
      Atomics.wait(ctrl, 2, 0, 16);
      const cur = Atomics.load(ctrl, 0);
      if (cur > lastObs) {
        const now = process.hrtime.bigint();
        for (let seq = lastObs + 1; seq <= cur; seq++) {
          times[(seq - 1) * 2 + 1] = now;
        }
        lastObs = cur;
        Atomics.store(ctrl, 1, lastObs);
      }
    }
  }
  process.exit(0);
}

function percentile(sorted, p) {
  if (!sorted.length) return 0;
  const idx = Math.min(sorted.length - 1, Math.floor((sorted.length - 1) * p));
  return sorted[idx];
}

async function runSingleRound(mode, count) {
  const sab = new SharedArrayBuffer(16 + count * 2 * 8);
  const ctrl = new Int32Array(sab, 0, 4);
  const times = new BigInt64Array(sab, 16, count * 2);
  const scratch = Buffer.alloc(256 * 1024); // represents -v note_posted 256 KiB copy under lock

  const worker = new Worker(new URL(import.meta.url), { workerData: { sab, mode, count } });
  const workerDone = new Promise((resolve, reject) => {
    worker.on('exit', (code) => (code === 0 ? resolve() : reject(new Error('worker exit ' + code))));
    worker.on('error', reject);
  });
  while (Atomics.load(ctrl, 3) === 0) {
    Atomics.wait(ctrl, 3, 0, 5);
  }

  for (let i = 1; i <= count; i++) {
    // Pace submissions ~1.5 ms apart so GPU completions arrive asynchronously relative to vsync.
    const pauseUntil = process.hrtime.bigint() + 1_500_000n;
    while (process.hrtime.bigint() < pauseUntil) { /* busy pace */ }

    const gpuDoneNs = process.hrtime.bigint();
    times[(i - 1) * 2] = gpuDoneNs;

    if (mode === 'baseline') {
      // Simulate baseline holding global lock for 256 KiB verbose command-buffer inspection before publish.
      let checksum = 0;
      for (let b = 0; b < scratch.length; b += 64) checksum += scratch[b];
      if (checksum < 0) console.log(checksum);
      Atomics.store(ctrl, 0, i);
      // No immediate notify in baseline: guest wakes on next present/poll cadence.
    } else {
      // Decoupled path: publish immediately with release semantics and wake guest waiter explicitly.
      Atomics.store(ctrl, 0, i);
      Atomics.notify(ctrl, 0, 1);
    }

    // Wait for guest observation before next sequential command buffer to check strict ordering.
    while (Atomics.load(ctrl, 1) < i) {
      await new Promise((r) => setTimeout(r, 0));
    }
  }

  Atomics.store(ctrl, 2, 1);
  Atomics.notify(ctrl, 2, 1);
  await workerDone;

  const latenciesMs = [];
  for (let i = 0; i < count; i++) {
    const gpuDone = times[i * 2];
    const guestObs = times[i * 2 + 1];
    if (guestObs < gpuDone) throw new Error(`Early completion detected at seq ${i + 1}!`);
    latenciesMs.push(Number(guestObs - gpuDone) / 1e6);
  }
  return latenciesMs;
}

async function main() {
  const ROUNDS = 4; // A/B/B/A interleaved pairs = 8 runs total
  const PER_ROUND = 20;
  const baselineAll = [];
  const decoupledAll = [];

  for (let r = 0; r < ROUNDS; r++) {
    const order = r % 2 === 0 ? ['baseline', 'decoupled'] : ['decoupled', 'baseline'];
    for (const mode of order) {
      const res = await runSingleRound(mode, PER_ROUND);
      if (mode === 'baseline') baselineAll.push(...res);
      else decoupledAll.push(...res);
    }
  }

  baselineAll.sort((a, b) => a - b);
  decoupledAll.sort((a, b) => a - b);

  const bMed = percentile(baselineAll, 0.5);
  const bP95 = percentile(baselineAll, 0.95);
  const bP99 = percentile(baselineAll, 0.99);

  const dMed = percentile(decoupledAll, 0.5);
  const dP95 = percentile(decoupledAll, 0.95);
  const dP99 = percentile(decoupledAll, 0.99);

  const speedupMed = bMed / Math.max(dMed, 1e-6);

  process.stdout.write(
    '=== Interleaved Host-Simulated Completion Delivery Latency Benchmark ===\n'
    + `Rounds: ${ROUNDS} A/B-B/A interleaved pairs (${baselineAll.length} completions/mode)\n`
    + 'Metric: L = guest_observe_time - gpu_done_time (excludes GPU execution)\n'
    + `Baseline  (present-poll + lock parse): median=${bMed.toFixed(3)} ms, p95=${bP95.toFixed(3)} ms, p99=${bP99.toFixed(3)} ms\n`
    + `Decoupled (atomic publish + wake):     median=${dMed.toFixed(3)} ms, p95=${dP95.toFixed(3)} ms, p99=${dP99.toFixed(3)} ms\n`
    + `Observed host-model median L reduction: ${speedupMed.toFixed(1)}x (0 early, 0 lost, 0 reordered completions)\n`
    + 'Note: Host synchronization model only; on-device Mali-G610 MC4 GPU timing requires gpu-host.log completion-stages output.\n'
  );
}

if (isMainThread) {
  main().catch((err) => {
    console.error(err);
    process.exit(1);
  });
}
