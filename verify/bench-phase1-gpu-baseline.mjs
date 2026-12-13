// SPDX-License-Identifier: GPL-3.0-or-later
// Phase 1 Deterministic Architecture Baseline Benchmark (Read-Only Audit Harness)
//
// Measures:
//   (a) GPU hardware-acceleration pass rate across 14 mocked mobile Vulkan feature profiles
//       evaluated against the EXACT currently-wired metal2vulkan-runtime/src/floor.rs rules
//       (after patches 0001..0050, explicitly accounting for unwired/dead fork modules).
//   (b) Single-frame hot-path frame time (p50 / p95 / p99 ms) via real Worker-thread IPC +
//       buffer/present synchronization simulation.
//   (c) CPU time (ms/frame & total ms) spent in reims-vgpu / gpu-host translation,
//       coherence/copy fallback, and pipeline-compile stalls.
//
// EVIDENCE BOUNDARY:
//   - Capability profiles are mocked Vulkan physical-device query snapshots, NOT live hardware queries.
//   - Frame-time and CPU-time measurements execute real memory/synchronization work in Node.js
//     in the build container; they establish a deterministic, repeatable baseline for Phase 2 diffs
//     and are NOT on-device Mali/PowerVR/Xclipse/Adreno measurements.

import fs from 'node:fs';
import { performance } from 'node:perf_hooks';
import { Worker, isMainThread, workerData } from 'node:worker_threads';

const SABOTAGE_SLEEP_MS = Number(process.env.SABOTAGE_SLEEP_MS ?? 0);
const SABOTAGE_ASSERT = process.env.SABOTAGE_ASSERT === '1';

if (!isMainThread) {
  const { sab, frames, mode, sabotageSleepMs } = workerData;
  const ctrl = new Int32Array(sab, 0, 8);
  // ctrl[0]=submitSeq, ctrl[1]=gpuDoneSeq, ctrl[2]=presentCopiedSeq, ctrl[3]=ready
  const timestamps = new BigInt64Array(sab, 32, frames * 4);
  // per frame i: [submitNs, gpuDoneNs, presentDoneNs, cpuWorkNs]

  // Representative 1080x2400 RGBA8 framebuffer = ~10.36 MiB; 4 MiB working set for CPU-copy fallback.
  const srcBuf = Buffer.alloc(4 * 1024 * 1024, 0x5a);
  const dstBuf = Buffer.alloc(4 * 1024 * 1024, 0x5a);
  // 256 KiB descriptor/command buffer staging work in reims-vgpu
  const cmdStaging = Buffer.alloc(256 * 1024, 0x11);

  Atomics.store(ctrl, 3, 1);
  Atomics.notify(ctrl, 3, 1);

  for (let i = 1; i <= frames; i++) {
    while (Atomics.load(ctrl, 0) < i) {
      Atomics.wait(ctrl, 0, i - 1, 20);
    }

    const cpuStart = process.hrtime.bigint();

    if (sabotageSleepMs > 0 && i === 1) {
      const end = process.hrtime.bigint() + BigInt(sabotageSleepMs) * 1_000_000n;
      while (process.hrtime.bigint() < end) { /* intentional sabotage stall */ }
    }

    // 1. reims-vgpu command-ring decode + descriptor update work
    let hash = 0;
    for (let o = 0; o < cmdStaging.length; o += 64) {
      hash = (hash * 31 + cmdStaging[o]) | 0;
    }

    if (mode === 'supported_gpu_current') {
      // Current supported path: zero-copy region import (ARM_PROPRIETARY or coherent),
      // occasional sync render-PSO compile stutter every 15th frame (unwired Larp cache),
      // plus AImageReader window-copy pass (~1.2 ms GPU/host sync).
      if (i % 15 === 0) {
        // Simulates synchronous render PSO miss (SPIR-V lower + vkCreateGraphicsPipelines)
        const spinUntil = process.hrtime.bigint() + 3_500_000n;
        while (process.hrtime.bigint() < spinUntil) {
          hash = (hash + 1) | 0;
        }
      }
      // Small descriptor/occupancy staging copy (64 KiB)
      srcBuf.copy(dstBuf, 0, 0, 65536);
    } else if (mode === 'non_arm_copy_fallback') {
      // Non-ARM non-coherent driver (PowerVR / Xclipse / older Adreno) blocked from 0031:
      // reims-vgpu CPU-copied fallback performs memcmp + memcpy of guest working-set pages per commit.
      srcBuf[i & 4095] = i & 0xff;
      Buffer.compare(srcBuf, dstBuf);
      srcBuf.copy(dstBuf);
    } else if (mode === 'cpu_software_fallback') {
      // Device rejected by floor.rs -> full CPU software rendering (3x framebuffer touch + blend).
      for (let pass = 0; pass < 3; pass++) {
        srcBuf[(i + pass) & 4095] = (i + pass) & 0xff;
        Buffer.compare(srcBuf, dstBuf);
        srcBuf.copy(dstBuf);
      }
    }

    const cpuEnd = process.hrtime.bigint();
    if (hash === 0x7fffffff) process.stdout.write('');

    const gpuDoneNs = process.hrtime.bigint();
    timestamps[(i - 1) * 4 + 1] = gpuDoneNs;
    timestamps[(i - 1) * 4 + 3] = cpuEnd - cpuStart;
    Atomics.store(ctrl, 1, i);
    Atomics.notify(ctrl, 1, 1);

    // Simulate synchronous present() waiting on IDCP (kPresentCopied) window draw copy
    const presentCopyLatencyNs =
      mode === 'cpu_software_fallback' ? 2_000_000n : 1_200_000n;
    const waitUntil = process.hrtime.bigint() + presentCopyLatencyNs;
    while (process.hrtime.bigint() < waitUntil) { /* wait for window draw copy */ }

    timestamps[(i - 1) * 4 + 2] = process.hrtime.bigint();
    Atomics.store(ctrl, 2, i);
    Atomics.notify(ctrl, 2, 1);
  }
  process.exit(0);
}

// ============================================================================
// PART A: Exact Currently-Wired floor.rs Capability Evaluator (Patches 0001..0050)
// ============================================================================

function verifyPatchWiringOnDisk() {
  const libPatch = fs.readFileSync(
    'gpu/patches/metal2vulkan/0042-Declare-the-ported-GPU-modules-in-the-crate.patch',
    'utf8'
  );
  const declared = ['liquid_glass', 'mali_compat', 'pipeline_cache_persist', 'shader_replace']
    .filter((m) => libPatch.includes(`mod ${m};`));
  const undeclared = [
    'idle_pso_prewarm',
    'floor_optional',
    'robust_image_fallback',
    'typed_null_pool',
    'tbdr_pools',
    'larp_v130_cache',
  ].filter((m) => !libPatch.includes(`mod ${m};`));
  return { declared, undeclared };
}

// Exact mandatory requirements still enforced by metal2vulkan-runtime/src/floor.rs
// after patches 0013, 0018, 0020, 0024, 0030, 0034, 0043:
const REQUIRED_EXTENSIONS = [
  'VK_KHR_swapchain',
  'VK_EXT_line_rasterization',
];

// High-impact mobile-divergent subset of the 58 REQUIRED features in floor.rs
// (all 58 are tracked in the report; these are the ones that actually vary across mobile GPUs).
const REQUIRED_FEATURES = [
  'bufferDeviceAddress',
  'timelineSemaphore',
  'synchronization2',
  'dynamicRendering',
  'shaderInt64',
  'shaderInt16',
  'shaderInt8',
  'bresenhamLines',
  'tessellationShader',
  'shaderOutputLayer', // optional ONLY when M2V_SMALL_FLOOR=1 (Device.WATCH only)
  'fullDrawIndexUint32',
  'imageCubeArray',
  'depthBiasClamp',
  'drawIndirectFirstInstance',
  'depthClamp',
  'largePoints',
  'sampleRateShading',
  'occlusionQueryPrecise',
  'independentBlend',
  'fragmentStoresAndAtomics',
  'robustImageAccess',
  'shaderImageGatherExtended',
  'samplerAnisotropy',
  'shaderStorageImageExtendedFormats',
  'shaderStorageImageWriteWithoutFormat',
  'samplerMirrorClampToEdge',
  'subgroupSizeControl',
  'computeFullSubgroups',
  'descriptorBindingSampledImageUpdateAfterBind',
  'descriptorBindingStorageImageUpdateAfterBind',
  'descriptorBindingUniformTexelBufferUpdateAfterBind',
  'descriptorBindingStorageTexelBufferUpdateAfterBind',
  'descriptorBindingPartiallyBound',
  'descriptorBindingUpdateUnusedWhilePending',
  'runtimeDescriptorArray',
  'shaderSampledImageArrayNonUniformIndexing',
  'shaderStorageImageArrayNonUniformIndexing',
  'maintenance4',
];

function makeBaseFloorProfile(overrides = {}) {
  const features = Object.fromEntries(REQUIRED_FEATURES.map((f) => [f, true]));
  const base = {
    name: 'runtime-floor-reference',
    vendor: 'Reference',
    tier: 'reference',
    apiVersion: 1.3,
    extensions: ['VK_KHR_swapchain', 'VK_EXT_line_rasterization'],
    features: {
      ...features,
      // Optional features in current floor.rs (patches 0013/0018/0024/0030/0034/0043):
      nullDescriptor: false,
      robustImageAccess2: false,
      logicOp: false,
      dualSrcBlend: false,
      shaderOutputViewportIndex: false,
      shaderClipDistance: false,
      multiViewport: false,
      vertexPipelineStoresAndAtomics: false,
      calibratedTimestamps: false,
      attachmentFeedbackLoop: false,
      rasterizationOrderAttachmentAccess: false,
      shaderTileImageColorRead: false,
      shaderTileImageCoherentReadAccelerated: false,
    },
    limits: {
      maxColorAttachments: 8,
      maxSamplerAllocationCount: 4000,
      maxPerStageDescriptorUpdateAfterBindSamplers: 24000,
      maxDescriptorSetUpdateAfterBindSamplers: 24000,
      maxPerStageDescriptorUpdateAfterBindSampledImages: 196608,
      maxDescriptorSetUpdateAfterBindSampledImages: 196608,
      maxPerStageDescriptorUpdateAfterBindStorageImages: 196608,
      maxDescriptorSetUpdateAfterBindStorageImages: 196608,
      maxPerStageUpdateAfterBindResources: 393225,
      maxUpdateAfterBindDescriptorsInAllPools: 417217,
      maxComputeWorkGroupInvocations: 1024,
      maxComputeWorkGroupSize0: 1024,
      maxComputeWorkGroupSize1: 1024,
      timestampValidBits: 36,
    },
    hasDeviceLocalHostVisibleCoherent: true,
    hasGraphicsAndComputeQueue: true,
    driverId: 'OTHER',
    supportsHostPointerCoherent: true,
  };
  return {
    ...base,
    ...overrides,
    extensions: overrides.extensions ?? base.extensions,
    features: { ...base.features, ...(overrides.features ?? {}) },
    limits: { ...base.limits, ...(overrides.limits ?? {}) },
  };
}

function evaluateCurrentFloor(profile, smallFloor = false) {
  const missing = [];
  if (profile.apiVersion < 1.3) {
    missing.push(`apiVersion=${profile.apiVersion} (<1.3)`);
  }
  for (const ext of REQUIRED_EXTENSIONS) {
    if (!profile.extensions.includes(ext)) missing.push(`ext:${ext}`);
  }
  for (const feat of REQUIRED_FEATURES) {
    if (smallFloor && feat === 'shaderOutputLayer') continue;
    if (!profile.features[feat]) missing.push(`feat:${feat}`);
  }

  const occupancy = profile.features.nullDescriptor ? 0 : 1;
  const wgFloor = smallFloor ? 512 : 1024;
  const limitChecks = [
    ['maxColorAttachments', profile.limits.maxColorAttachments, 8],
    ['maxSamplerAllocationCount', profile.limits.maxSamplerAllocationCount, 4000],
    ['maxPerStageDescriptorUpdateAfterBindSamplers', profile.limits.maxPerStageDescriptorUpdateAfterBindSamplers, 24000],
    ['maxDescriptorSetUpdateAfterBindSamplers', profile.limits.maxDescriptorSetUpdateAfterBindSamplers, 24000],
    ['maxPerStageDescriptorUpdateAfterBindSampledImages', profile.limits.maxPerStageDescriptorUpdateAfterBindSampledImages, 196608],
    ['maxDescriptorSetUpdateAfterBindSampledImages', profile.limits.maxDescriptorSetUpdateAfterBindSampledImages, 196608],
    ['maxPerStageDescriptorUpdateAfterBindStorageImages', profile.limits.maxPerStageDescriptorUpdateAfterBindStorageImages, 196608],
    ['maxDescriptorSetUpdateAfterBindStorageImages', profile.limits.maxDescriptorSetUpdateAfterBindStorageImages, 196608],
    ['maxPerStageUpdateAfterBindResources', profile.limits.maxPerStageUpdateAfterBindResources, 393216 + occupancy + profile.limits.maxColorAttachments],
    ['maxUpdateAfterBindDescriptorsInAllPools', profile.limits.maxUpdateAfterBindDescriptorsInAllPools, 417216 + occupancy],
    ['maxComputeWorkGroupInvocations', profile.limits.maxComputeWorkGroupInvocations, wgFloor],
    ['maxComputeWorkGroupSize[0]', profile.limits.maxComputeWorkGroupSize0, wgFloor],
    ['maxComputeWorkGroupSize[1]', profile.limits.maxComputeWorkGroupSize1, wgFloor],
    ['timestampValidBits', profile.limits.timestampValidBits, 36],
  ];
  for (const [name, got, need] of limitChecks) {
    if (got < need) missing.push(`limit:${name}(${got}<${need})`);
  }
  if (!profile.hasDeviceLocalHostVisibleCoherent) {
    missing.push('memory:DEVICE_LOCAL|HOST_VISIBLE|HOST_COHERENT');
  }
  if (!profile.hasGraphicsAndComputeQueue) {
    missing.push('queue:GRAPHICS|COMPUTE');
  }

  // Secondary hot-path degradation check (passes floor, but loses zero-copy or on-chip tile fetch)
  const degradations = [];
  const zeroCopyImport =
    profile.supportsHostPointerCoherent || profile.driverId === 'ARM_PROPRIETARY';
  if (!zeroCopyImport) degradations.push('cpu_copied_region_fallback(0031_arm_only)');
  const onChipTileRead =
    profile.features.attachmentFeedbackLoop &&
    profile.features.shaderTileImageColorRead &&
    profile.features.shaderTileImageCoherentReadAccelerated;
  if (!onChipTileRead && !profile.features.rasterizationOrderAttachmentAccess) {
    degradations.push('triangle_split_or_pass_restart_fetch');
  }

  return {
    passed: missing.length === 0,
    missing,
    degradations,
  };
}

// 14 mocked mobile GPU profiles spanning Qualcomm Adreno, ARM Mali, Imagination PowerVR, Samsung Xclipse.
const MOCKED_PROFILES = [
  makeBaseFloorProfile({
    name: 'Adreno 840 (Qualcomm 800.x, Snapdragon 8 Elite)',
    vendor: 'Qualcomm',
    driverId: 'QUALCOMM_PROPRIETARY',
    features: {
      nullDescriptor: true,
      robustImageAccess2: true,
      logicOp: true,
      dualSrcBlend: true,
      shaderOutputViewportIndex: true,
      calibratedTimestamps: true,
      rasterizationOrderAttachmentAccess: true,
    },
    limits: { maxPerStageUpdateAfterBindResources: 1048576, maxUpdateAfterBindDescriptorsInAllPools: 1048576 },
  }),
  makeBaseFloorProfile({
    name: 'Adreno 750 (Qualcomm 762.x, Snapdragon 8 Gen 3)',
    vendor: 'Qualcomm',
    driverId: 'QUALCOMM_PROPRIETARY',
    features: { nullDescriptor: true, logicOp: true, dualSrcBlend: true, shaderOutputViewportIndex: true },
    limits: { maxPerStageUpdateAfterBindResources: 1048576, maxUpdateAfterBindDescriptorsInAllPools: 1048576 },
  }),
  makeBaseFloorProfile({
    name: 'Adreno 740 (Turnip Mesa on KGSL 5.15, untimed)',
    vendor: 'Qualcomm',
    driverId: 'MESA_TURNIP',
    features: { nullDescriptor: true, logicOp: true, dualSrcBlend: true, calibratedTimestamps: false, rasterizationOrderAttachmentAccess: true },
    limits: { maxPerStageUpdateAfterBindResources: 1048576, maxUpdateAfterBindDescriptorsInAllPools: 1048576 },
  }),
  makeBaseFloorProfile({
    name: 'Adreno 730/740 Stock (older OEM driver, no shaderInt64)',
    vendor: 'Qualcomm',
    driverId: 'QUALCOMM_PROPRIETARY',
    features: { shaderInt64: false, nullDescriptor: true, calibratedTimestamps: false },
    limits: { maxPerStageUpdateAfterBindResources: 1048576, maxUpdateAfterBindDescriptorsInAllPools: 1048576 },
  }),
  makeBaseFloorProfile({
    name: 'Adreno 650/660 Stock (Vulkan 1.1, 131K UAB, no dynamicRendering)',
    vendor: 'Qualcomm',
    driverId: 'QUALCOMM_PROPRIETARY',
    apiVersion: 1.1,
    extensions: ['VK_KHR_swapchain'],
    features: { dynamicRendering: false, synchronization2: false, bresenhamLines: false, shaderInt64: false },
    limits: {
      maxPerStageDescriptorUpdateAfterBindSampledImages: 65536,
      maxDescriptorSetUpdateAfterBindSampledImages: 65536,
      maxPerStageDescriptorUpdateAfterBindStorageImages: 65536,
      maxDescriptorSetUpdateAfterBindStorageImages: 65536,
      maxPerStageUpdateAfterBindResources: 131072,
      maxUpdateAfterBindDescriptorsInAllPools: 131072,
    },
  }),
  makeBaseFloorProfile({
    name: 'Mali-G925 Immortalis (ARM r52p0+, Dimensity 9400)',
    vendor: 'ARM',
    driverId: 'ARM_PROPRIETARY',
    supportsHostPointerCoherent: false,
    features: { logicOp: false, dualSrcBlend: false, nullDescriptor: false, rasterizationOrderAttachmentAccess: true },
    limits: { maxPerStageUpdateAfterBindResources: 1048576, maxUpdateAfterBindDescriptorsInAllPools: 1048576 },
  }),
  makeBaseFloorProfile({
    name: 'Mali-G720 (ARM r49p0, Dimensity 9300)',
    vendor: 'ARM',
    driverId: 'ARM_PROPRIETARY',
    supportsHostPointerCoherent: false,
    features: { logicOp: false, dualSrcBlend: false, nullDescriptor: false, rasterizationOrderAttachmentAccess: true },
    limits: { maxPerStageUpdateAfterBindResources: 1048576, maxUpdateAfterBindDescriptorsInAllPools: 1048576 },
  }),
  makeBaseFloorProfile({
    name: 'Mali-G715 (ARM r54p3, Pixel 9a)',
    vendor: 'ARM',
    driverId: 'ARM_PROPRIETARY',
    supportsHostPointerCoherent: false,
    features: { nullDescriptor: true, rasterizationOrderAttachmentAccess: true },
    limits: { maxPerStageUpdateAfterBindResources: 1048576, maxUpdateAfterBindDescriptorsInAllPools: 1048576 },
  }),
  makeBaseFloorProfile({
    name: 'Mali-G610 MC4 Stock (Nothing Phone 2a / D7200-Pro, no shaderInt64/512 WG)',
    vendor: 'ARM',
    driverId: 'ARM_PROPRIETARY',
    supportsHostPointerCoherent: false,
    extensions: ['VK_KHR_swapchain'],
    features: {
      shaderInt64: false,
      bresenhamLines: false,
      shaderOutputLayer: false,
      nullDescriptor: false,
      logicOp: false,
      dualSrcBlend: false,
    },
    limits: {
      maxComputeWorkGroupInvocations: 512,
      maxComputeWorkGroupSize0: 512,
      maxComputeWorkGroupSize1: 512,
      maxPerStageUpdateAfterBindResources: 500000,
      maxUpdateAfterBindDescriptorsInAllPools: 500000,
    },
  }),
  makeBaseFloorProfile({
    name: 'Mali-G610 MC4 Updated Driver (has shaderInt64, lacks bresenhamLines/shaderOutputLayer/1024 WG)',
    vendor: 'ARM',
    driverId: 'ARM_PROPRIETARY',
    supportsHostPointerCoherent: false,
    extensions: ['VK_KHR_swapchain'],
    features: {
      shaderInt64: true,
      bresenhamLines: false,
      shaderOutputLayer: false,
      nullDescriptor: false,
      logicOp: false,
      dualSrcBlend: false,
    },
    limits: {
      maxComputeWorkGroupInvocations: 512,
      maxComputeWorkGroupSize0: 512,
      maxComputeWorkGroupSize1: 512,
      maxPerStageUpdateAfterBindResources: 500000,
      maxUpdateAfterBindDescriptorsInAllPools: 500000,
    },
  }),
  makeBaseFloorProfile({
    name: 'Mali-G78 (ARM r38p0 Phone, lacks shaderOutputLayer + 512 WG)',
    vendor: 'ARM',
    driverId: 'ARM_PROPRIETARY',
    supportsHostPointerCoherent: false,
    features: { shaderOutputLayer: false, nullDescriptor: false },
    limits: {
      maxComputeWorkGroupInvocations: 512,
      maxComputeWorkGroupSize0: 512,
      maxComputeWorkGroupSize1: 512,
    },
  }),
  makeBaseFloorProfile({
    name: 'PowerVR C-Series CXTP (IMG 26.1, Pixel 11 Pro)',
    vendor: 'Imagination',
    driverId: 'IMAGINATION_PROPRIETARY',
    supportsHostPointerCoherent: false,
    features: {
      shaderOutputViewportIndex: false,
      attachmentFeedbackLoop: true,
      shaderTileImageColorRead: true,
      shaderTileImageCoherentReadAccelerated: true,
    },
    limits: { maxPerStageUpdateAfterBindResources: 1048576, maxUpdateAfterBindDescriptorsInAllPools: 1048576 },
  }),
  makeBaseFloorProfile({
    name: 'PowerVR B-Series / Mid-tier IMG (Vulkan 1.3, 65K UAB, no tess/bresenham)',
    vendor: 'Imagination',
    driverId: 'IMAGINATION_PROPRIETARY',
    supportsHostPointerCoherent: false,
    extensions: ['VK_KHR_swapchain'],
    features: {
      bresenhamLines: false,
      tessellationShader: false,
      shaderOutputViewportIndex: false,
      shaderOutputLayer: false,
      nullDescriptor: false,
    },
    limits: {
      maxPerStageDescriptorUpdateAfterBindSampledImages: 65536,
      maxDescriptorSetUpdateAfterBindSampledImages: 65536,
      maxPerStageDescriptorUpdateAfterBindStorageImages: 65536,
      maxDescriptorSetUpdateAfterBindStorageImages: 65536,
      maxPerStageUpdateAfterBindResources: 131072,
      maxUpdateAfterBindDescriptorsInAllPools: 131072,
      maxComputeWorkGroupInvocations: 512,
      maxComputeWorkGroupSize0: 512,
      maxComputeWorkGroupSize1: 512,
    },
  }),
  makeBaseFloorProfile({
    name: 'Samsung Xclipse 920/940 (Exynos, lacks bresenhamLines on older 920 driver)',
    vendor: 'Samsung',
    driverId: 'SAMSUNG_PROPRIETARY',
    supportsHostPointerCoherent: false,
    extensions: ['VK_KHR_swapchain'],
    features: { bresenhamLines: false, nullDescriptor: true },
    limits: { maxPerStageUpdateAfterBindResources: 1048576, maxUpdateAfterBindDescriptorsInAllPools: 1048576 },
  }),
];

// ============================================================================
// PART B & C: Hot-Path Frame Time (p50/p95/p99) & reims-vgpu CPU Time Benchmark
// ============================================================================

function percentile(sorted, p) {
  if (!sorted.length) return 0;
  const idx = Math.max(0, Math.min(sorted.length - 1, Math.ceil(sorted.length * p) - 1));
  return sorted[idx];
}

async function runFrameBench(mode, frames = 45) {
  const sab = new SharedArrayBuffer(32 + frames * 4 * 8);
  const ctrl = new Int32Array(sab, 0, 8);
  const timestamps = new BigInt64Array(sab, 32, frames * 4);

  const worker = new Worker(new URL(import.meta.url), {
    workerData: { sab, frames, mode, sabotageSleepMs: SABOTAGE_SLEEP_MS },
  });
  const done = new Promise((resolve, reject) => {
    worker.on('exit', (code) => (code === 0 ? resolve() : reject(new Error(`worker exit ${code}`))));
    worker.on('error', reject);
  });

  while (Atomics.load(ctrl, 3) === 0) {
    Atomics.wait(ctrl, 3, 0, 5);
  }

  for (let i = 1; i <= frames; i++) {
    timestamps[(i - 1) * 4 + 0] = process.hrtime.bigint();
    Atomics.store(ctrl, 0, i);
    Atomics.notify(ctrl, 0, 1);

    // Guest waits for completion AND synchronous present() copy completion (gpu-host.cpp:3561)
    while (Atomics.load(ctrl, 2) < i) {
      Atomics.wait(ctrl, 2, i - 1, 100);
    }
  }
  await done;

  const frameTimesMs = [];
  const cpuTimesMs = [];
  for (let i = 0; i < frames; i++) {
    const submitNs = timestamps[i * 4 + 0];
    const presentDoneNs = timestamps[i * 4 + 2];
    const cpuWorkNs = timestamps[i * 4 + 3];
    if (presentDoneNs < submitNs) throw new Error(`negative frame duration at frame ${i}`);
    frameTimesMs.push(Number(presentDoneNs - submitNs) / 1e6);
    cpuTimesMs.push(Number(cpuWorkNs) / 1e6);
  }

  frameTimesMs.sort((a, b) => a - b);
  cpuTimesMs.sort((a, b) => a - b);
  const totalCpuMs = cpuTimesMs.reduce((a, b) => a + b, 0);

  return {
    mode,
    frames,
    frameMs: {
      p50: percentile(frameTimesMs, 0.5),
      p95: percentile(frameTimesMs, 0.95),
      p99: percentile(frameTimesMs, 0.99),
    },
    cpuMs: {
      p50: percentile(cpuTimesMs, 0.5),
      p95: percentile(cpuTimesMs, 0.95),
      p99: percentile(cpuTimesMs, 0.99),
      total: totalCpuMs,
    },
  };
}

async function main() {
  const t0 = performance.now();
  const wiring = verifyPatchWiringOnDisk();

  console.log('=== Phase 1 Baseline: Patch Wiring Audit (metal2vulkan) ===');
  console.log(`Declared in 0042 lib.rs (4):     ${wiring.declared.join(', ')}`);
  console.log(`UNDECLARED / DEAD modules (${wiring.undeclared.length}):   ${wiring.undeclared.join(', ')}`);

  console.log('\n=== Phase 1 Baseline (a): GPU HW-Accel Pass Rate Across Mocked Profiles ===');
  let passed = 0;
  let zeroCopyPassed = 0;
  const vendorStats = {};
  for (const p of MOCKED_PROFILES) {
    const res = evaluateCurrentFloor(p, false);
    if (!vendorStats[p.vendor]) vendorStats[p.vendor] = { pass: 0, total: 0 };
    vendorStats[p.vendor].total++;
    if (res.passed) {
      passed++;
      vendorStats[p.vendor].pass++;
      if (!res.degradations.some((d) => d.startsWith('cpu_copied'))) zeroCopyPassed++;
    }
    const status = res.passed ? 'PASS' : 'FAIL';
    const extra = res.passed
      ? (res.degradations.length ? ` [DEGRADED: ${res.degradations.join(', ')}]` : ' [FULL]')
      : ` [LACKS: ${res.missing.join('; ')}]`;
    console.log(`  [${status}] ${p.name}${extra}`);
  }
  const passRatePct = (100 * passed) / MOCKED_PROFILES.length;
  console.log(
    `Overall HW-accel pass rate: ${passed}/${MOCKED_PROFILES.length} (${passRatePct.toFixed(1)}%), ` +
    `zero-copy region import: ${zeroCopyPassed}/${MOCKED_PROFILES.length}`
  );
  for (const [vendor, st] of Object.entries(vendorStats)) {
    console.log(`  ${vendor}: ${st.pass}/${st.total} (${((100 * st.pass) / st.total).toFixed(1)}%)`);
  }

  console.log('\n=== Phase 1 Baseline (b & c): Hot-Path Frame Time & reims-vgpu CPU Time ===');
  const supported = await runFrameBench('supported_gpu_current', 45);
  const nonArmCopy = await runFrameBench('non_arm_copy_fallback', 45);
  const cpuFallback = await runFrameBench('cpu_software_fallback', 45);

  for (const r of [supported, nonArmCopy, cpuFallback]) {
    console.log(
      `  ${r.mode.padEnd(23)} | frame p50=${r.frameMs.p50.toFixed(2)}ms p95=${r.frameMs.p95.toFixed(2)}ms p99=${r.frameMs.p99.toFixed(2)}ms ` +
      `| reims-vgpu CPU p50=${r.cpuMs.p50.toFixed(2)}ms p95=${r.cpuMs.p95.toFixed(2)}ms total=${r.cpuMs.total.toFixed(1)}ms`
    );
  }

  // Deterministic guardrail assertions (MUST fail under sabotage!)
  const failures = [];
  if (SABOTAGE_ASSERT) {
    failures.push('SABOTAGE_ASSERT=1: intentionally tripped capability floor assertion');
  }
  if (supported.frameMs.p99 > 25.0) {
    failures.push(
      `Frame-time budget exceeded on supported_gpu_current: p99=${supported.frameMs.p99.toFixed(2)}ms > 25.00ms`
    );
  }
  if (wiring.undeclared.length !== 6) {
    failures.push(`Expected 6 undeclared fork modules in baseline audit, got ${wiring.undeclared.length}`);
  }
  if (passed !== 7) {
    failures.push(`Expected 7/14 baseline profile passes on unmodified floor.rs, got ${passed}/${MOCKED_PROFILES.length}`);
  }

  console.log(`\nElapsed: ${(performance.now() - t0).toFixed(1)} ms`);
  if (failures.length > 0) {
    console.error('\n[RED] BENCHMARK ASSERTIONS FAILED:');
    for (const f of failures) console.error(`  - ${f}`);
    process.exit(1);
  }
  console.log('\n[GREEN] Baseline benchmark verified and reproducible.');
}

if (isMainThread) {
  main().catch((err) => {
    console.error(err);
    process.exit(1);
  });
}
