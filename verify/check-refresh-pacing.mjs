// SPDX-License-Identifier: GPL-3.0-or-later
// Formal verification of 60 / 90 / 120 / Adaptive ProMotion refresh pacing & JNI display bridge.

import fs from 'node:fs';
import { runModel } from './engine.mjs';

function assertSourceContracts() {
  const panelView = fs.readFileSync('app/src/dev/idroid/panel/PanelView.java', 'utf8');
  const deviceProfile = fs.readFileSync('app/src/dev/idroid/panel/DeviceProfile.java', 'utf8');
  const mainActivity = fs.readFileSync('app/src/dev/idroid/panel/MainActivity.java', 'utf8');
  const settingsActivity = fs.readFileSync('app/src/dev/idroid/panel/SettingsActivity.java', 'utf8');
  const displayC = fs.readFileSync('app/jni/display.c', 'utf8');

  const checks = [
    ['PanelView defines pure computeTargetHz policy', /static int computeTargetHz\(int guestRequestedHz,\s*int devicePeakHz,\s*int refreshCapHz/.test(panelView)],
    ['PanelView triggers adaptive touch boost in onTouchEvent', /noteAdaptiveTouchBoost\(\);/.test(panelView)],
    ['DeviceProfile loads refresh_cap_hz even under Preset.AUTO', /cfg\.refreshCapHz = sp\.getInt\("refresh_cap_hz",\s*def\.refreshCapHz\);/.test(deviceProfile)],
    ['MainActivity calls panel.refreshDisplayRate() onResume', /if \(panel != null\) panel\.refreshDisplayRate\(\);/.test(mainActivity)],
    ['SettingsActivity exposes top-level 60/90/120/Adaptive toggle', /new String\[\] \{"0", "60", "90", "120"\}/.test(settingsActivity)],
    ['display.c uses persistent release_worker_main instead of per-frame pthread_create', /static void\* release_worker_main\(void\* arg\)/.test(displayC) && !/pthread_create\(&t,\s*NULL,\s*release_main/.test(displayC)],
    ['display.c removes duplicate legacy g_hint_session', !/g_hint_session/.test(displayC)],
    ['display.c updates atomic g_vsync_active in nativeConfigureTuning', /g_vsync_enabled = vsync \? 1 : 0;\s*\n\s*update_vsync_active_locked\(\);/m.test(displayC)],
  ];

  let ok = true;
  for (const [label, passed] of checks) {
    console.log(`${passed ? 'pass' : 'FAIL'}  source:${label}`);
    if (!passed) ok = false;
  }
  return ok;
}

// Direct mirror of PanelView.computeTargetHz(...)
function computeTargetHz(guestRequestedHz, devicePeakHz, refreshCapHz, saver, thermalStatus, touchBoostActive) {
  const peak = devicePeakHz >= 10 ? devicePeakHz : 60;
  const base = guestRequestedHz > 0 ? Math.min(guestRequestedHz, peak) : peak;
  if (saver) return Math.min(base, 60);
  if (refreshCapHz > 0) return Math.max(10, Math.min(base, refreshCapHz));
  let adaptiveCeiling = base;
  if (thermalStatus >= 3) adaptiveCeiling = Math.min(adaptiveCeiling, 60);
  else if (thermalStatus === 2) adaptiveCeiling = Math.min(adaptiveCeiling, 90);
  if (!touchBoostActive) adaptiveCeiling = Math.min(adaptiveCeiling, 60);
  return Math.max(10, adaptiveCeiling);
}

function recalc(s) {
  return {
    ...s,
    targetHz: computeTargetHz(s.guestHz, s.peakHz, s.capHz, s.saver, s.thermal, s.boosted),
  };
}

const model = {
  name: '60 / 90 / 120 / Adaptive ProMotion refresh pacing',
  assumptions: [
    'hardware panel peak is 120 Hz (Nothing Phone 2a / flagship) and guest requests 120 Hz',
    'user toggles among Adaptive (0), 60, 90, and 120 Hz; thermal status ranges 0..3',
  ],
  refuses: 'throw',
  init: () => recalc({ peakHz: 120, guestHz: 120, capHz: 0, saver: false, thermal: 0, boosted: false, targetHz: 60 }),
  terminal: () => false,
  actions: [
    {
      name: 'setCap',
      params: () => [0, 60, 90, 120],
      pre: (s, cap) => s.capHz !== cap,
      apply: (s, cap) => {
        if (![0, 60, 90, 120].includes(cap)) throw new Error('invalid cap');
        if (s.capHz === cap) throw new Error('same cap');
        return recalc({ ...s, capHz: cap });
      },
      post: (b, a, cap) => a.capHz === cap || 'capHz must update',
    },
    {
      name: 'touchBoost',
      pre: (s) => !s.boosted,
      apply: (s) => { if (s.boosted) throw new Error('already boosted'); return recalc({ ...s, boosted: true }); },
      post: (b, a) => a.boosted === true || 'boosted must become true',
    },
    {
      name: 'idleStepDown',
      pre: (s) => s.boosted,
      apply: (s) => { if (!s.boosted) throw new Error('not boosted'); return recalc({ ...s, boosted: false }); },
      post: (b, a) => a.boosted === false || 'boosted must clear on idle',
    },
    {
      name: 'setThermal',
      params: () => [0, 2, 3],
      pre: (s, t) => s.thermal !== t,
      apply: (s, t) => { if (s.thermal === t) throw new Error('same thermal'); return recalc({ ...s, thermal: t }); },
      post: (b, a, t) => a.thermal === t || 'thermal must update',
    },
    {
      name: 'toggleSaver',
      pre: () => true,
      apply: (s) => recalc({ ...s, saver: !s.saver }),
      post: (b, a) => a.saver === !b.saver || 'saver must toggle',
    },
  ],
  invariants: [
    {
      name: 'never-exceeds-120hz-or-device-peak',
      holds: (s) => (s.targetHz >= 10 && s.targetHz <= Math.min(120, s.peakHz)) || 'targetHz out of hardware bounds',
    },
    {
      name: 'battery-saver-caps-at-60hz',
      holds: (s) => !s.saver || s.targetHz <= 60 || 'battery saver allowed >60 Hz',
    },
    {
      name: 'fixed-cap-honored',
      holds: (s) => s.capHz === 0 || s.targetHz <= s.capHz || 'fixed refresh cap exceeded',
    },
    {
      name: 'adaptive-idle-drops-to-60hz',
      holds: (s) => !(s.capHz === 0 && !s.boosted) || s.targetHz <= 60 || 'Adaptive mode stayed above 60 Hz while idle',
    },
    {
      name: 'adaptive-thermal-stepdown',
      holds: (s) => !(s.capHz === 0 && s.thermal === 2 && s.targetHz > 90)
        && !(s.capHz === 0 && s.thermal >= 3 && s.targetHz > 60)
        || 'Adaptive mode failed to step down under thermal load',
    },
    {
      name: 'adaptive-boost-hits-120hz-when-cool',
      holds: (s) => !(s.capHz === 0 && s.boosted && !s.saver && s.thermal < 2) || s.targetHz === 120
        || 'Adaptive boost did not reach 120 Hz on cool 120 Hz panel',
    },
  ],
  liveness: [
    {
      name: 'boosted-eventually-steps-down-when-idle',
      from: (s) => s.boosted === true,
      to: (s) => s.boosted === false,
    },
  ],
};

const srcOk = assertSourceContracts();
const modelOk = runModel(model);
process.exitCode = srcOk && modelOk ? 0 : 1;
