// SPDX-License-Identifier: GPL-3.0-or-later
// Explicit-state model-checking engine adapted from 100x-engineer-skill/skills/100x/assets/property-checker.mjs.

export function runModel(model, options = {}) {
  const MAX_STATES = Number(process.env.MAX_STATES ?? options.maxStates ?? 200000);
  const MAX_DEPTH = Number(process.env.MAX_DEPTH ?? options.maxDepth ?? Infinity);
  const MAX_PINS = Number(process.env.MAX_PINS ?? 2000);
  const MAX_OFF_MODEL = Number(process.env.MAX_OFF_MODEL ?? 2000);

  const why = (error) => (error instanceof Error ? error.message : String(error));
  const canon = (value) => JSON.stringify(value, (key, item) => (item && typeof item === 'object' && !Array.isArray(item)
    ? Object.fromEntries(Object.keys(item).sort().map((name) => [name, item[name]]))
    : item));
  const say = (value) => { const text = JSON.stringify(value) ?? String(value); return text.length > 150 ? `${text.slice(0, 147)}...` : text; };
  const labelOf = (action, param) => (param === undefined ? action.name : `${action.name}(${JSON.stringify(param)})`);
  const verdict = (value) => (value === true || value === undefined ? null : typeof value === 'string' ? value : 'it is false');
  const firstBad = (post, ...args) => {
    for (const clause of [post ?? []].flat()) {
      let bad;
      try { bad = verdict(clause(...args)); } catch (error) { bad = `it threw: ${why(error)}`; }
      if (bad) return bad;
    }
    return null;
  };
  const invariantBad = (invariant, state) => {
    try { return verdict(invariant.holds(state)); } catch (error) { return `it threw: ${why(error)}`; }
  };
  const refusalOf = (action) => {
    const style = action.refuses ?? model.refuses ?? 'either';
    return style === true ? 'either' : style;
  };

  const keys = [];
  const states = [];
  const depths = [];
  const out = [];
  const parent = [];
  const off = [];
  const seen = new Map();
  let truncated = false;
  const stoppedBy = new Set();
  let offCount = 0;
  let transitions = 0;
  const results = new Map();
  const register = (name) => { if (!results.has(name)) results.set(name, { ok: true, more: 0, count: 0 }); return results.get(name); };
  const pathTo = (index) => { const labels = []; for (let at = index; parent[at]; at = parent[at][0]) labels.unshift(parent[at][1]); return labels; };
  function fail(name, message, at, extra) {
    const entry = register(name);
    if (!entry.ok) { entry.more += 1; return; }
    entry.ok = false;
    entry.message = message;
    entry.labels = at === null ? [] : [...pathTo(at), ...(extra ? [extra] : [])];
    entry.at = at;
  }

  function discover(state, from, label) {
    const key = canon(state);
    const known = seen.get(key);
    if (known !== undefined) return known;
    const outside = (typeof label === 'string' && label.startsWith('!')) || (from !== null && off[from]);
    if (outside && offCount >= MAX_OFF_MODEL) { truncated = true; stoppedBy.add('off-model'); return -1; }
    if (states.length >= MAX_STATES) { truncated = true; stoppedBy.add('states'); return -1; }
    const index = states.length;
    seen.set(key, index);
    keys.push(key);
    states.push(state);
    depths.push(from === null ? 0 : depths[from] + 1);
    out.push([]);
    off.push(outside);
    if (outside) offCount += 1;
    parent.push(from === null ? null : [from, label]);
    return index;
  }

  const initial = model.init();
  const startStates = Array.isArray(initial) ? initial : [initial];
  for (const state of startStates) discover(state, null, null);
  const fielded = startStates.every((state) => Boolean(state) && typeof state === 'object' && !Array.isArray(state));
  const isState = (value) => value !== undefined && (!fielded || (value !== null && typeof value === 'object' && !Array.isArray(value)));

  for (const invariant of model.invariants ?? []) register('inv:' + invariant.name);
  for (const action of model.actions) {
    register('guard:' + action.name);
    register('post:' + action.name);
    if (fielded) register('pinned:' + action.name);
  }
  register('pure');
  register('deadlock');
  register('coverage');

  const fired = new Set();
  const terminal = model.terminal ?? (() => false);
  const kept = new Map();
  const keep = (action, at, param, next) => {
    if (!fielded) return;
    const book = kept.get(action.name) ?? { total: 0, list: [] };
    kept.set(action.name, book);
    book.total += 1;
    if (book.list.length < MAX_PINS) book.list.push({ at, param, next });
  };

  for (let i = 0; i < states.length; i += 1) {
    let state = states[i];
    for (const invariant of model.invariants ?? []) {
      const entry = register('inv:' + invariant.name);
      entry.count += 1;
      const bad = invariantBad(invariant, state);
      if (bad) fail('inv:' + invariant.name, bad, i);
    }
    if (depths[i] >= MAX_DEPTH) { truncated = true; stoppedBy.add('depth'); continue; }
    let enabledCount = 0;
    for (const action of model.actions) {
      const guard = register('guard:' + action.name);
      const list = action.params ? action.params(state) : [undefined];
      for (const param of list) {
        const label = labelOf(action, param);
        const allowed = Boolean(action.pre(state, param));
        if (allowed) {
          enabledCount += 1;
          let next;
          try { next = action.apply(state, param); }
          catch (error) { fail('guard:' + action.name, `model allows ${label} but implementation refused: ${why(error)}`, i, label); continue; }
          fired.add(action.name);
          if (!isState(next)) { fail('post:' + action.name, `${label} returned non-state ${say(next)}`, i, label); continue; }
          guard.count += 1;
          if (canon(state) !== keys[i]) { fail('pure', `${label} mutated input state`, i, label); states[i] = JSON.parse(keys[i]); state = states[i]; }
          const post = register('post:' + action.name);
          post.count += 1;
          const bad = firstBad(action.post, state, next, param);
          if (bad) fail('post:' + action.name, bad, i, label);
          const target = discover(next, i, label);
          transitions += 1;
          if (target !== -1) out[i].push([label, target]);
          if (!off[i]) keep(action, i, param, next);
        } else if (action.refuses !== false) {
          const style = refusalOf(action);
          let applied = null;
          let raised = false;
          try { applied = action.apply(state, param); } catch { raised = true; }
          if (canon(state) !== keys[i]) { fail('pure', `${label} mutated input state on refusal`, i, label); states[i] = JSON.parse(keys[i]); state = states[i]; }
          if (raised) {
            if (style === 'unchanged') fail('guard:' + action.name, `model forbids ${label} (unchanged) but code threw`, i, label);
            else guard.count += 1;
            continue;
          }
          if (!isState(applied)) { fail('guard:' + action.name, `model forbids ${label} but code returned non-state`, i, label); continue; }
          if (canon(applied) === keys[i]) {
            if (style === 'throw') fail('guard:' + action.name, `model forbids ${label} (throw) but code returned unchanged`, i, label);
            else guard.count += 1;
          } else {
            fail('guard:' + action.name, `model forbids ${label} but code accepted and produced ${say(applied)}`, i, label);
            const target = discover(applied, i, '!' + label);
            transitions += 1;
            if (target !== -1) out[i].push(['!' + label, target]);
          }
        }
      }
    }
    if (enabledCount === 0 && !terminal(state)) fail('deadlock', 'no step is possible and state is not terminal', i);
  }

  const exhaustive = !truncated;
  const never = model.actions.filter((action) => !fired.has(action.name) && action.optional !== true).map((action) => action.name);
  if (never.length && exhaustive) fail('coverage', 'never fired: ' + never.join(', '), null);

  // Tarjan SCC for strong fairness liveness checking
  function components(allowed) {
    const index = new Array(states.length).fill(-1);
    const low = new Array(states.length).fill(0);
    const onStack = new Array(states.length).fill(false);
    const comp = new Array(states.length).fill(-1);
    const stack = [];
    const comps = [];
    let counter = 0;
    for (let root = 0; root < states.length; root += 1) {
      if (!allowed(root) || index[root] !== -1) continue;
      index[root] = low[root] = counter++;
      stack.push(root);
      onStack[root] = true;
      const work = [[root, 0]];
      while (work.length) {
        const frame = work[work.length - 1];
        const v = frame[0];
        if (frame[1] < out[v].length) {
          const w = out[v][frame[1]++][1];
          if (!allowed(w)) continue;
          if (index[w] === -1) {
            index[w] = low[w] = counter++;
            stack.push(w);
            onStack[w] = true;
            work.push([w, 0]);
          } else if (onStack[w]) low[v] = Math.min(low[v], index[w]);
        } else {
          work.pop();
          if (work.length) { const u = work[work.length - 1][0]; low[u] = Math.min(low[u], low[v]); }
          if (low[v] === index[v]) {
            const members = [];
            let w;
            do { w = stack.pop(); onStack[w] = false; comp[w] = comps.length; members.push(w); } while (w !== v);
            comps.push(members);
          }
        }
      }
    }
    return { comp, comps };
  }

  const reverse = states.map(() => []);
  states.forEach((_, i) => { for (const [, j] of out[i]) if (j >= 0) reverse[j].push(i); });
  let fullGraph = null;
  for (const property of model.liveness ?? []) {
    const name = 'live:' + property.name;
    const entry = register(name);
    if (!exhaustive) { entry.ok = false; entry.message = 'not decided (bounded)'; continue; }
    const goal = states.map((s) => Boolean(property.to(s)));
    const from = states.map((s) => Boolean(property.from(s)));
    const starts = from.map((f, idx) => f && !goal[idx]);
    entry.count = from.filter(Boolean).length;
    if (entry.count === 0) { entry.ok = false; entry.message = 'vacuous (no state satisfies from)'; continue; }
    const seeds = new Set();
    fullGraph ??= components(() => true);
    fullGraph.comps.forEach((members, id) => {
      const closed = members.every((v) => out[v].every(([, w]) => fullGraph.comp[w] === id));
      if (closed && members.every((v) => !goal[v])) for (const v of members) seeds.add(v);
    });
    const doomed = new Set(seeds);
    const queue = [...seeds];
    while (queue.length) {
      const v = queue.shift();
      for (const u of reverse[v]) if (!goal[u] && !doomed.has(u)) { doomed.add(u); queue.push(u); }
    }
    const bad = starts.findIndex((isStart, idx) => isStart && doomed.has(idx));
    if (bad !== -1) {
      entry.ok = false;
      entry.message = `from ${say(states[bad])} the run can stay away from goal forever`;
      entry.labels = pathTo(bad);
    }
  }

  const level = exhaustive ? 'exhaustive' : 'bounded';
  const deepest = depths.reduce((a, b) => Math.max(a, b), 0);
  const checks = [...results].map(([name, entry]) => ({
    name,
    ok: entry.ok,
    level,
    detail: entry.ok ? `${entry.count ?? 0} checked, ${level}` : `${entry.message}${entry.labels?.length ? ' Steps: ' + entry.labels.join(', ') : ''}`,
  }));

  console.log(`Model ${model.name}. ${states.length} states, ${transitions} transitions, deepest path ${deepest}.`);
  console.log(exhaustive
    ? 'Exhaustive. Every reachable state was visited, so a pass is a proof for this model and these bounds.'
    : 'BOUNDED. The exploration stopped at a limit.');
  for (const line of model.assumptions ?? []) console.log('  assumes ' + line);
  for (const c of checks) console.log(`${c.ok ? 'pass' : 'FAIL'}  ${c.name}. ${c.detail}`);
  return checks.every((c) => c.ok);
}
