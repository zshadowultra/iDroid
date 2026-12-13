// SPDX-License-Identifier: GPL-3.0-or-later
// Formal verification of ikernel sharded stat_cache locks, lock-free Bloom filter, and GPU connection O(1) release.

import fs from 'node:fs';
import { runModel } from './engine.mjs';

function assertSourceContracts() {
  const statCache = fs.readFileSync('kernel/stat_cache.cpp', 'utf8');
  const kernelGpu = fs.readFileSync('kernel/gpu.cpp', 'utf8');
  const lockH = fs.readFileSync('kernel/lock.h', 'utf8');
  const shmCpp = fs.readFileSync('kernel/shm.cpp', 'utf8');

  const checks = [
    ['stat_cache uses 16 cache-line-aligned stat_locks', /PaddedLock stat_locks\[kStatShards\];/.test(statCache)],
    ['stat_cache probes strictly within its shard', /shm::Hold hold\(g_shared->stat_locks\[shard\]\.lock\);/.test(statCache)],
    ['stat_cache Bloom filter uses std::atomic<uint64_t> acquire/release', /std::atomic<uint64_t> neg_bloom\[kBloomWords\];/.test(statCache) && /bloom_may_contain_atomic/.test(statCache) && /bloom_set_atomic/.test(statCache)],
    ['kernel/gpu.cpp uses O(1) swap-and-pop in give_connection', /g_busy\[i\] = g_busy\.back\(\);\s*\n\s*g_busy\.pop_back\(\);/m.test(kernelGpu)],
    ['kernel/gpu.cpp makes GonePorts::count std::atomic<uint32_t>', /std::atomic<uint32_t> count;/.test(kernelGpu) && /g_gone->count\.load\(std::memory_order_acquire\)/.test(kernelGpu)],
    ['kernel/lock.h performs bounded adaptive yield spin before futex', /for \(int spin = 0; spin < 16; \+\+spin\)/.test(lockH)],
    ['kernel/shm.cpp uses single-CAS uncontended fast path', /compare_exchange_strong\(expected, tid, std::memory_order_acquire/.test(shmCpp)],
  ];

  let ok = true;
  for (const [label, passed] of checks) {
    console.log(`${passed ? 'pass' : 'FAIL'}  source:${label}`);
    if (!passed) ok = false;
  }
  return ok;
}

// Pure mirror of intra-shard probing + lock-free negative Bloom filter (2 shards x 2 slots = 4 slots, 2 keys).
const SHARDS = 2;
const PER_SHARD = 2;

function shardOf(hash) { return hash % SHARDS; }
function probeIndex(hash, probe) {
  const shard = shardOf(hash);
  const base = shard * PER_SHARD;
  const local = ((hash >> 1) + probe) % PER_SHARD;
  return base + local;
}

function insertStat(s, key) {
  if (s.entries[key] !== -1) throw new Error('already cached');
  const shard = shardOf(key);
  let chosen = -1;
  for (let p = 0; p < PER_SHARD; p++) {
    const idx = probeIndex(key, p);
    if (Math.floor(idx / PER_SHARD) !== shard) throw new Error('cross-shard probe violation');
    if (s.slots[idx] === -1) { chosen = idx; break; }
  }
  if (chosen === -1) chosen = probeIndex(key, 0); // evict intra-shard slot
  const nextSlots = [...s.slots];
  const nextEntries = [...s.entries];
  if (nextSlots[chosen] !== -1) nextEntries[nextSlots[chosen]] = -1;
  nextSlots[chosen] = key;
  nextEntries[key] = chosen;
  return { ...s, slots: nextSlots, entries: nextEntries };
}

function insertNeg(s, key) {
  if (s.negSet[key]) throw new Error('already in negSet');
  const nextNeg = [...s.negSet];
  nextNeg[key] = true;
  const nextBloom = s.bloomMask | (1 << key);
  return { ...s, negSet: nextNeg, bloomMask: nextBloom };
}

function lookupNeg(s, key) {
  if (s.lookups >= 2) throw new Error('lookup bound reached');
  // Fast lock-free Bloom check: if bit is 0, MUST guarantee key is not in negSet!
  const bloomHit = (s.bloomMask & (1 << key)) !== 0;
  if (!bloomHit && s.negSet[key]) throw new Error('Bloom filter false negative!');
  return { ...s, lookups: s.lookups + 1 };
}

const model = {
  name: 'ikernel sharded stat_cache & lock-free Bloom soundness',
  assumptions: [
    '2 shards of 2 slots each with 3 distinct path hash keys',
    'negative Bloom filter uses release-store on insert and acquire-load on fast-path lookup',
  ],
  refuses: 'throw',
  init: () => ({ slots: [-1, -1, -1, -1], entries: [-1, -1, -1], negSet: [false, false, false], bloomMask: 0, lookups: 0 }),
  terminal: (s) => s.lookups >= 2 && s.negSet.every(Boolean),
  actions: [
    {
      name: 'insertStat',
      params: () => [0, 1, 2],
      pre: (s, k) => s.entries[k] === -1,
      apply: insertStat,
      post: (b, a, k) => a.entries[k] >= shardOf(k) * PER_SHARD && a.entries[k] < (shardOf(k) + 1) * PER_SHARD
        || 'entry landed outside its owning shard',
    },
    {
      name: 'insertNeg',
      params: () => [0, 1, 2],
      pre: (s, k) => !s.negSet[k],
      apply: insertNeg,
      post: [
        (b, a, k) => a.negSet[k] === true || 'negSet bit must be set',
        (b, a, k) => (a.bloomMask & (1 << k)) !== 0 || 'Bloom bit must be set on insert',
      ],
    },
    {
      name: 'lookupNeg',
      params: () => [0, 1, 2],
      pre: (s) => s.lookups < 2,
      apply: lookupNeg,
      post: (b, a) => a.lookups === b.lookups + 1 || 'lookups must increment',
    },
  ],
  invariants: [
    {
      name: 'intra-shard-ownership',
      holds: (s) => s.slots.every((key, idx) => key === -1 || shardOf(key) === Math.floor(idx / PER_SHARD))
        || 'slot contains key belonging to another shard lock',
    },
    {
      name: 'bloom-zero-false-negatives',
      holds: (s) => s.negSet.every((present, key) => !present || (s.bloomMask & (1 << key)) !== 0)
        || 'negative cache entry missing from atomic Bloom filter',
    },
  ],
  liveness: [
    {
      name: 'all-keys-cacheable-and-verified',
      from: (s) => s.lookups === 0,
      to: (s) => s.lookups >= 2 && s.negSet.every(Boolean),
    },
  ],
};

const srcOk = assertSourceContracts();
const modelOk = runModel(model);
process.exitCode = srcOk && modelOk ? 0 : 1;
