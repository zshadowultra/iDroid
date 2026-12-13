// SPDX-License-Identifier: GPL-3.0-or-later
// Formal verification of Nothing Phone (2a) GPU probe CLI parser & diagnostic recording fix.

import fs from 'node:fs';
import { runModel } from './engine.mjs';

function assertSourceContracts() {
  const gpuJava = fs.readFileSync('app/src/dev/idroid/panel/Gpu.java', 'utf8');
  const gpuHost = fs.readFileSync('gpu/host/gpu-host.cpp', 'utf8');

  const checks = [
    ['Gpu.java passes IDROID_NATIVE_LIB_DIR in probe()', /probeEnv\.put\("IDROID_NATIVE_LIB_DIR",\s*libs\)/.test(gpuJava)],
    ['Gpu.java appends probe failure status line to gpu-probe.log', /appendProbeStatus\(log,\s*turnip,\s*pass == 1,\s*exitCode,\s*ended\)/.test(gpuJava)],
    ['Gpu.java puts SOCKET last in start()', /cmd\.add\(SOCKET\);\s*\n\s*long from = log\.length\(\);/m.test(gpuJava)],
    ['Gpu.java puts SOCKET + "-probe" last in probe()', /SOCKET \+ "-probe"\);\s*\n\s*long from = log\.length\(\);/m.test(gpuJava)],
    ['Gpu.java keeps rawTail fallback in probeDetail()', /if \(detail\.length\(\) == 0 && !rawTail\.isEmpty\(\)\)/.test(gpuJava)],
    ['gpu-host.cpp uses order-independent CLI parser', /if \(a\[0\] != '-'\)\s*\{[\s\S]*?path = a;/m.test(gpuHost)],
    ['gpu-host.cpp prints explicit probe-failed diagnostic on start failure', /say\("probe-failed: graphics host failed to initialize on %s",\s*path\)/.test(gpuHost)],
    ['gpu-host.cpp unifies SIGTERM handling in one start_signal_thread()', /static void start_signal_thread\(\)/.test(gpuHost) && !/exit_on_sigterm\(\)/.test(gpuHost)],
  ];

  let ok = true;
  for (const [label, passed] of checks) {
    console.log(`${passed ? 'pass' : 'FAIL'}  source:${label}`);
    if (!passed) ok = false;
  }
  return ok;
}

// Pure mirror of gpu-host.cpp order-independent parser + Gpu.probeDetail() fallback.
function parseToken(state, token) {
  if (state.status !== 'parsing') throw new Error('parser already finished');
  if (token === '--flag') {
    return { ...state, flags: state.flags + 1 };
  }
  if (token === 'SOCKET') {
    if (state.hasSocket) return { ...state, status: 'error', logLines: state.logLines + 1, matchedLines: state.matchedLines + 1 };
    return { ...state, hasSocket: true };
  }
  if (token === '--unknown') {
    return { ...state, status: 'error', logLines: state.logLines + 1, matchedLines: state.matchedLines + 1 };
  }
  if (token === 'END') {
    if (!state.hasSocket) return { ...state, status: 'error', logLines: state.logLines + 1, matchedLines: state.matchedLines + 1 };
    return { ...state, status: 'running' };
  }
  throw new Error('unknown test token');
}

function probeOutcome(state, outcome) {
  if (state.status !== 'running') throw new Error('host not running');
  if (outcome === 'ready') return { ...state, status: 'ok', logLines: state.logLines + 1, matchedLines: state.matchedLines + 1 };
  if (outcome === 'refused_unfiltered_msg') {
    // Even if driver prints a line not matching filters, appendProbeStatus records a diagnostic line
    // and rawTail preserves output so detail is NEVER empty.
    return { ...state, status: 'refused', logLines: state.logLines + 1, matchedLines: state.matchedLines };
  }
  throw new Error('bad outcome');
}

const model = {
  name: 'GPU host CLI parser & probe detail recording',
  assumptions: [
    'bounded to at most 2 option flags before/after the positional SOCKET argument',
    'probe attempt failure always appends status or captures raw tail into gpu-probe.log',
  ],
  refuses: 'throw',
  init: () => ({ status: 'parsing', flags: 0, hasSocket: false, logLines: 0, matchedLines: 0 }),
  terminal: (s) => s.status === 'ok' || s.status === 'refused' || s.status === 'error',
  actions: [
    {
      name: 'parseToken',
      params: (s) => (s.flags < 2 ? ['--flag', 'SOCKET', '--unknown', 'END'] : ['SOCKET', '--unknown', 'END']),
      pre: (s) => s.status === 'parsing',
      apply: parseToken,
      post: [
        (b, a, tok) => (tok !== '--flag' || a.flags === b.flags + 1) || 'flags must increment on --flag',
        (b, a, tok) => (tok !== 'SOCKET' || b.hasSocket || a.hasSocket === true) || 'SOCKET must be recorded regardless of option order',
        (b, a, tok) => (tok !== 'END' || !b.hasSocket || a.status === 'running') || 'END with SOCKET must transition to running',
      ],
    },
    {
      name: 'probeOutcome',
      params: () => ['ready', 'refused_unfiltered_msg'],
      pre: (s) => s.status === 'running',
      apply: probeOutcome,
      post: (b, a, out) => (out === 'ready' ? a.status === 'ok' : a.status === 'refused') || 'outcome status mismatch',
    },
  ],
  invariants: [
    {
      name: 'failed-probe-always-has-recorded-detail',
      holds: (s) => (s.status !== 'refused' && s.status !== 'error') || s.logLines > 0
        || 'REFUSED/error state has zero recorded diagnostic lines (Nothing Phone 2a bug)',
    },
    {
      name: 'running-requires-socket',
      holds: (s) => s.status !== 'running' || s.hasSocket === true || 'host entered running without SOCKET',
    },
  ],
  liveness: [
    {
      name: 'every-parse-reaches-terminal-verdict',
      from: (s) => s.status === 'parsing' || s.status === 'running',
      to: (s) => s.status === 'ok' || s.status === 'refused' || s.status === 'error',
    },
  ],
};

const srcOk = assertSourceContracts();
const modelOk = runModel(model);
process.exitCode = srcOk && modelOk ? 0 : 1;
