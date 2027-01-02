'use strict';

// ---------------------------------------------------------------- small helpers

const SVG_NS = 'http://www.w3.org/2000/svg';

function fill(el, attrs, kids) {
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v == null || v === false) continue;
    if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
    else if (k === 'class') el.setAttribute('class', v);
    else if (k === 'value' || k === 'disabled' || k === 'selected' || k === 'hidden') el[k] = v;
    else el.setAttribute(k, v);
  }
  for (const kid of kids.flat(Infinity)) {
    if (kid == null || kid === false) continue;
    el.append(kid.nodeType ? kid : document.createTextNode(String(kid)));
  }
  return el;
}
const h = (tag, attrs, ...kids) => fill(document.createElement(tag), attrs, kids);
const s = (tag, attrs, ...kids) => fill(document.createElementNS(SVG_NS, tag), attrs, kids);
const $ = (sel) => document.querySelector(sel);
/** Replaces what an element holds, taking lists and leaving out what is absent, as h() does. */
const put = (el, ...kids) => { el.replaceChildren(); return fill(el, {}, kids); };

function dur(ms) {
  if (ms == null || ms < 0) return '-';
  if (ms < 1000) return `${Math.round(ms)} ms`;
  if (ms < 60_000) return ms < 9950 ? `${(ms / 1000).toFixed(1)} s` : `${Math.min(59, Math.round(ms / 1000))} s`;
  if (ms < 3_600_000) return `${Math.floor(ms / 60_000)}m ${String(Math.floor(ms % 60_000 / 1000)).padStart(2, '0')}s`;
  if (ms >= 172_800_000) return `${Math.floor(ms / 86_400_000)}d ${Math.floor(ms % 86_400_000 / 3_600_000)}h`;
  return `${Math.floor(ms / 3_600_000)}h ${String(Math.floor(ms % 3_600_000 / 60_000)).padStart(2, '0')}m`;
}
function ago(ts, now) {
  const d = Math.max(0, now - ts);
  if (d < 5000) return 'just now';
  if (d < 60_000) return `${Math.floor(d / 1000)}s ago`;
  if (d < 3_600_000) return `${Math.floor(d / 60_000)}m ago`;
  if (d < 86_400_000) return `${Math.floor(d / 3_600_000)}h ago`;
  return new Date(ts).toLocaleDateString();
}
const num = (n) => Number(n).toLocaleString('en-US');
/** A moment as a time of day, with the date in front once it is not today: "14:02:11" tells nothing about a run from last week. */
function at(ts) {
  const d = new Date(ts);
  return d.toDateString() === new Date().toDateString() ? d.toLocaleTimeString() : `${d.toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: d.getFullYear() === new Date().getFullYear() ? undefined : 'numeric' })}, ${d.toLocaleTimeString()}`;
}
const WORDS = { RUNNING: 'Running', WAITING: 'Waiting', RETRYING: 'Retrying', COMPLETED: 'Completed', FAILED: 'Failed', CANCELLED: 'Cancelled', PENDING: 'Not started', SKIPPED: 'Skipped',
  COMPENSATING: 'Undoing', COMPENSATED: 'Undone', COMPENSATION_FAILED: 'Undo failed' };
const pill = (status, text) => h('span', { class: `pill s-${status}` }, text || WORDS[status] || status);

// A step's undo has a state of its own, beside the step's. PENDING reads differently once the undoing has stopped.
const UNDO_WORDS = { PENDING: 'Next to undo', RUNNING: 'Undoing', RETRYING: 'Retrying undo', COMPLETED: 'Undone', FAILED: 'Undo failed' };
const undoWord = (u, run) => (u.status === 'PENDING' && run && run.status !== 'COMPENSATING' ? 'Not undone' : UNDO_WORDS[u.status] || u.status);
const undoPill = (u, run) => h('span', { class: `pill u-${u.status}` }, undoWord(u, run));
/** A run the engine is still working on: doing its steps, or undoing them. */
const inProgress = (run) => run.status === 'RUNNING' || run.status === 'COMPENSATING';
const list = (ids) => (ids.length > 12 ? `${ids.slice(0, 10).join(', then ')}, then ${ids.length - 10} more` : ids.join(', then '));
/** A step of a run by its id. An item of a map step, "resize/3", comes back as a step of its own. */
function stepOf(steps, id) {
  const [name, index] = id.split('/'), x = steps.find((y) => y.id === name), item = index && x && x.items && x.items[index];
  return index === undefined ? x : item && { ...x.each, needs: x.needs, map: x.id, value: x.resolved_params.over[index], ...item };
}
/** For a line of the history: each step that was cut off as the run ended, and why nobody knows what it did. */
const cutOffText = (e) => Object.entries(e.cut_off || {}).slice(0, 5).map(([id, why]) => `. ${id}: ${why}`).join('') + (Object.keys(e.cut_off || {}).length > 5 ? `. And ${Object.keys(e.cut_off).length - 5} more like these` : '');
/** Whether a step, or what a map step does with each item, can be undone. */
const canUndo = (x) => !!(x.undo || (x.each && x.each.undo));
/** How far a map step has got: with its items, or with undoing them. */
function itemsDone(x) {
  const undos = x.items.filter((i) => i.undo_state);
  return undos.length ? `${undos.filter((i) => i.undo_state.status === 'COMPLETED').length} of ${undos.length} undone` : `${x.items.filter((i) => i.status === 'COMPLETED').length} of ${x.items.length} done`;
}
/** The curved arrow that marks an undo, drawn 12 units square. */
const undoGlyph = (size) => s('svg', { class: 'undo-glyph', viewBox: '0 0 12 12', width: size, height: size, 'aria-hidden': 'true' }, undoIcon({ stroke: 'currentColor' }));
const undoIcon = (attrs = {}) => s('path', { d: 'M4.2 2.2 1.6 4.8l2.6 2.6M1.9 4.8h5.2a3.1 3.1 0 0 1 0 6.2H4.6', fill: 'none', 'stroke-width': 1.5, 'stroke-linecap': 'round', 'stroke-linejoin': 'round', ...attrs });

/** Said wherever work is being held back because an administrator paused the engine. */
const pausedBanner = (rest) => h('div', { class: 'banner s-WAITING' }, h('b', {}, 'The engine is paused. '), `Nothing new starts until it is resumed. ${rest} `, may('admin') && h('a', { class: 'inline', href: '#/admin' }, 'Open Admin'));

/** Said while the journal cannot be written: nothing on the page can change until it can. */
const journalBanner = (why) => h('div', { class: 'banner s-FAILED', role: 'alert' }, h('b', {}, 'The journal cannot be written. '), `${why}. No run moves on and every change is refused, so that nothing is done that is not recorded. The engine carries on by itself once there is room or the disk answers again.`);

/** What a click anywhere on a row does: go where its link goes, unless the click was on the link itself or was selecting text. */
const goTo = (hash) => (e) => {
  if (e.target.closest('a, button') || String(getSelection())) return;
  if (e.metaKey || e.ctrlKey) window.open(hash, '_blank', 'noopener'); else location.hash = hash;
};

/** Shows a run as waiting when it is only held up by a signal. */
const shown = (run) => (run.status === 'RUNNING' && run.waiting_for ? 'WAITING' : run.status);

function inputSummary(input) {
  if (input == null || typeof input !== 'object') return input == null ? '' : String(input);
  return Object.entries(input).slice(0, 3).map(([k, v]) => `${k.replace(/_/g, ' ')} ${typeof v === 'object' ? JSON.stringify(v) : v}`).join(' · ');
}

/** JSON as coloured text, built from nodes so nothing in the data is ever treated as markup. */
function jsonView(value) {
  const pre = h('pre', { class: 'json' });
  const text = JSON.stringify(value === undefined ? null : value, null, 2);
  const re = /("(?:\\.|[^"\\])*")(\s*:)?|\b(true|false|null)\b|(-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)/g;
  let last = 0, m;
  while ((m = re.exec(text))) {
    if (m.index > last) pre.append(text.slice(last, m.index));
    if (m[1]) { pre.append(h('span', { class: m[2] ? 'k' : 's' }, m[1])); if (m[2]) pre.append(m[2]); }
    else pre.append(h('span', { class: m[3] ? 'b' : 'n' }, m[0]));
    last = re.lastIndex;
  }
  pre.append(text.slice(last));
  return pre;
}

/** A heading over JSON with a button that copies the whole of it, which the box under it may not show. */
const copyButton = (value, name) => h('button', { class: 'btn ghost small copy', type: 'button', 'data-focus': `copy-${name}`, 'aria-label': `Copy ${name}`, onclick: async () => {
  try { await navigator.clipboard.writeText(JSON.stringify(value, null, 2)); toast(`Copied ${name}`); }
  catch { toast('The browser did not allow copying; select the text instead.', true); }
} }, 'Copy');
const labelled = (label, value, name) => [h('div', { class: 'section-label with-copy' }, label, copyButton(value, name)), jsonView(value)];

function toast(message, bad) {
  const t = h('div', { class: `toast${bad ? ' bad' : ''}` }, message);
  $('#toasts').append(t);
  setTimeout(() => t.remove(), bad ? 6000 : 3200);
}

let tipEl, tipFor;
/** What is taken off the page under the pointer never says that the pointer has left it. */
const dropTip = () => { if (tipEl && tipFor && !tipFor.isConnected) tipEl.hidden = true; };
function tip(target, build) {
  target.addEventListener('mousemove', (e) => {
    if (!tipEl) { tipEl = h('div', { class: 'tip' }); document.body.append(tipEl); }
    tipEl.replaceChildren(...build());
    tipEl.hidden = false;
    tipFor = target;
    tipEl.style.left = '0';   // measured where it has the whole width of the window
    const w = tipEl.offsetWidth;
    tipEl.style.left = `${Math.min(window.innerWidth - w - 8, Math.max(8, e.clientX - w / 2))}px`;
    // Above the pointer, or under it when there is no room above.
    tipEl.style.top = `${e.clientY - tipEl.offsetHeight - 12 < 8 ? e.clientY + 18 : e.clientY - tipEl.offsetHeight - 12}px`;
  });
  target.addEventListener('mouseleave', () => { if (tipEl) tipEl.hidden = true; });
}

// ---------------------------------------------------------------- talking to the engine

const state = { server: 'primary', key: sessionStorage.getItem('baton-key') || '', role: null, meta: null, page: null, visit: 0, selected: null, drafts: {} };

async function api(path, opts = {}) {
  const headers = { ...(opts.body ? { 'Content-Type': 'application/json' } : {}) };
  if (state.key) headers.Authorization = `Bearer ${state.key}`;
  let res;
  try { res = await fetch(`/api${path}`, { method: opts.method || 'GET', headers, body: opts.body ? JSON.stringify(opts.body) : undefined, signal: opts.signal }); }
  catch { throw Object.assign(new Error('The engine cannot be reached.'), { unreachable: true }); }
  noteStanding(res.headers.get('Baton-Standing') || 'primary');
  if (res.status === 401) { showGate(true); throw new Error('key needed'); }
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `the engine answered ${res.status}`);
  return data;
}

const ROLES = ['read', 'operate', 'admin'];
/** Whether the key this console is signed in with may do what takes this role. The server decides; this is only so that no button is shown that it would refuse. */
const may = (role) => !state.role || ROLES.indexOf(state.role) >= ROLES.indexOf(role);
/** Whether it may, and this server takes changes at all: only a primary does. */
const can = (role) => may(role) && state.server === 'primary';

const STANDING = {
  standby: ['This is a standby. ', 'It copies the journal of the primary and does no work. Everything can be looked at here, and nothing changed. '],
  held: ['This server is waiting for its standby. ', 'It does not know whether the standby was promoted while it was stopped, so it does no work until the standby calls or someone promotes this server. '],
  superseded: ['Another server has taken over. ', 'This one was the primary before. It does no work any more, and what it shows is as it was then. '],
};
/** Every answer says what the server is. When that changes, so do the buttons, and the page is drawn afresh. */
function noteStanding(now) {
  if (now === state.server) return;
  state.server = now;
  const said = STANDING[now];
  put($('#standing'), said && h('div', { class: `banner ${now === 'standby' ? 's-RUNNING' : 's-WAITING'}` }, h('b', {}, said[0]), said[1], may('admin') && h('a', { class: 'inline', href: '#/admin' }, 'Open Admin')));
  if (state.page) setTimeout(route, 0);
}

/** Asks what this console may do, and shows it: no Admin page to who cannot open it, and a word beside the theme button. */
async function learnRole() {
  state.role = (await api('/me')).role;
  document.querySelector('#nav a[data-r="admin"]').hidden = !may('admin');
  const badge = $('#role-badge');
  badge.hidden = may('admin');
  badge.textContent = state.role === 'read' ? 'Read only' : 'Operator';
  badge.title = state.role === 'read' ? 'This key can look at everything but the Admin page, and change nothing' : 'This key can start and steer runs, but not change workflows or open the Admin page';
}

/** As api(), for what a page is drawn from. The answer to a page the reader has since left is thrown away, not drawn over the one they are on. */
async function load(path) {
  const visit = state.visit, data = await api(path);
  if (visit !== state.visit) throw new Error('left the page');
  return data;
}

async function act(fn, done) {
  try { await fn(); if (done) toast(done); refresh(0); }
  catch (e) { if (e.message !== 'key needed') toast(e.message, true); }
}

function setLive(on) {
  const el = $('#live');
  el.classList.toggle('off', !on);
  el.querySelector('b').textContent = on ? 'Live' : 'Reconnecting';
}

/** Listens for "something changed" and refreshes the page in view. Reconnects for ever. */
async function listen() {
  while (true) {
    // The engine says something at least every 15 seconds, so a stream silent for three times as long is dead.
    const dead = new AbortController();
    let silence;
    const heard = () => { clearTimeout(silence); silence = setTimeout(() => dead.abort(), 45_000); };
    heard();
    try {
      const res = await fetch('/api/events', { signal: dead.signal, headers: state.key ? { Authorization: `Bearer ${state.key}` } : {} });
      if (!res.ok || !res.body) throw new Error('no stream');
      setLive(true);
      if (!state.role) learnRole().then(() => refresh(0)).catch(() => {});   // the engine could not be reached when the page was opened
      const reader = res.body.getReader();
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        heard();
        if (new TextDecoder().decode(value).includes('data:')) refresh(600);
      }
    } catch { /* fall through to retry */ }
    clearTimeout(silence);
    setLive(false);
    await new Promise((r) => setTimeout(r, 2000));
  }
}

// A redraw replaces buttons, so it must never land between pressing one and letting go.
let pressing = false;
document.addEventListener('pointerdown', () => { pressing = true; }, true);
for (const ev of ['pointerup', 'pointercancel']) document.addEventListener(ev, () => { pressing = false; }, true);

// A redraw also replaces the link or tab the keyboard is on, which would drop focus back to the top of the page.
// Links are found again by where they go, and anything marked data-focus by that name.
function focusKey(el) {
  if (!el || !$('#main').contains(el)) return null;
  if (el.dataset.focus) return `[data-focus="${CSS.escape(el.dataset.focus)}"]`;
  if (el.tagName === 'A' && el.getAttribute('href')) return `a[href="${CSS.escape(el.getAttribute('href'))}"]`;
  return null;
}

let refreshTimer = null, refreshing = false, again = Infinity;
function refresh(delay) {
  if (refreshTimer) { if (delay > 0) return; clearTimeout(refreshTimer); }
  refreshTimer = setTimeout(async () => {
    refreshTimer = null;
    if (pressing) { refresh(150); return; }
    if (refreshing) { again = Math.min(again, delay); return; }   // someone who asked for a change is not made to wait like a tick of the stream
    refreshing = true;
    const focused = document.activeElement, key = focusKey(focused), visit = state.visit;
    try { if (state.page && state.page.update && !document.hidden) await state.page.update(); }
    catch (e) { if (visit === state.visit && e.message !== 'key needed' && state.page && state.page.fail) state.page.fail(e); }
    dropTip();
    if (key && !focused.isConnected && document.activeElement === document.body) {
      const same = $('#main').querySelector(key);
      if (same) same.focus({ preventScroll: true });
    }
    refreshing = false;
    if (again < Infinity) { const wait = visit === state.visit ? again : 0; again = Infinity; refresh(wait); }
  }, delay);
}

// ---------------------------------------------------------------- workflow graph

/** Draws steps left to right: a step sits one column after the latest step it needs. */
function dag(steps, opts = {}) {
  const W = 156, H = 42, GX = 54, GY = 14, PAD = 8;
  const byId = new Map(steps.map((x) => [x.id, x]));
  const layer = new Map();
  const depth = (id) => {
    if (layer.has(id)) return layer.get(id);
    layer.set(id, 0);
    const d = (byId.get(id).needs || []).reduce((m, n) => Math.max(m, depth(n) + 1), 0);
    layer.set(id, d);
    return d;
  };
  steps.forEach((x) => depth(x.id));
  const cols = [];
  steps.forEach((x) => (cols[layer.get(x.id)] ||= []).push(x));
  const pos = new Map();
  const tallest = Math.max(...cols.map((c) => c.length));
  const height = tallest * H + (tallest - 1) * GY + PAD * 2;
  cols.forEach((col, ci) => {
    // Put each step near the average height of the steps it needs, to keep lines from crossing.
    if (ci > 0) col.sort((a, b) => avgY(a) - avgY(b));
    const top = (height - (col.length * H + (col.length - 1) * GY)) / 2;
    col.forEach((x, ri) => pos.set(x.id, { x: PAD + ci * (W + GX), y: top + ri * (H + GY) }));
  });
  function avgY(x) {
    const ys = (x.needs || []).map((n) => pos.get(n)).filter(Boolean).map((p) => p.y);
    return ys.length ? ys.reduce((a, b) => a + b, 0) / ys.length : 0;
  }
  const width = PAD * 2 + cols.length * W + (cols.length - 1) * GX;
  const svg = s('svg', { viewBox: `0 0 ${width} ${height}`, style: `width:100%;max-width:${width}px;min-width:${Math.min(width, 620)}px;height:auto`, role: 'img', 'aria-label': 'Steps and the order they run in' });
  for (const x of steps) {
    for (const n of x.needs || []) {
      const a = pos.get(n), b = pos.get(x.id);
      const x1 = a.x + W, y1 = a.y + H / 2, x2 = b.x, y2 = b.y + H / 2, mid = (x2 - x1) / 2;
      const from = byId.get(n).status, to = x.status;
      const cls = to === 'SKIPPED' || from === 'SKIPPED' ? 'edge off' : from === 'COMPLETED' && to && to !== 'PENDING' && to !== 'CANCELLED' ? 'edge done' : 'edge';
      svg.append(s('path', { class: cls, d: `M${x1} ${y1} C${x1 + mid} ${y1}, ${x2 - mid} ${y2}, ${x2} ${y2}` }));
    }
  }
  for (const [i, x] of steps.entries()) {
    const p = pos.get(x.id);
    // A step that can be undone carries a mark; once the run is undoing, the mark holds its place in the order.
    const u = x.undo_state, marked = u || canUndo(x), room = u ? 13 : marked ? 16 : 19;
    const undoing = u ? u.status : x.items && opts.run && opts.run.undo_progress && opts.run.undo_progress[i];
    const label = x.id.length > room ? `${x.id.slice(0, room - 1)}…` : x.id;
    const sub = u ? `${x.type} · ${undoWord(u, opts.run).toLowerCase()}`
      : x.items ? `map · ${itemsDone(x)}`
      : x.each && !x.status ? `${x.each.type} for each item`
      : x.status ? `${x.type} · ${(WORDS[x.status] || x.status).toLowerCase()}` : `${x.type}${x.when ? ' · conditional' : ''}${x.repeat ? ` · up to ${x.repeat.max_times}×` : x.max_attempts > 1 ? ` · ${x.max_attempts} tries` : ''}`;
    const mark = u ? s('g', { class: 'undo-mark', transform: `translate(${W - 40} 5)` },
        s('rect', { width: 34, height: 17, rx: 8.5 }), s('g', { transform: 'translate(5 2.5)' }, undoIcon()), s('text', { x: 25, y: 12.5, 'text-anchor': 'middle' }, u.order))
      : marked ? s('g', { class: 'undo-mark plain', transform: `translate(${W - 26} 5)` }, s('rect', { width: 20, height: 17, rx: 8.5 }), s('g', { transform: 'translate(4 2.5)' }, undoIcon())) : null;
    const g = s('g', { class: `node${x.status ? ` s-${x.status}` : ''}${undoing ? ` u-${undoing}` : ''}${opts.selected === x.id ? ' sel' : ''}`, transform: `translate(${p.x} ${p.y})`, tabindex: opts.onSelect ? 0 : null, role: opts.onSelect ? 'button' : null, 'aria-pressed': opts.onSelect ? String(opts.selected === x.id) : null, 'data-focus': opts.onSelect ? `node-${x.id}` : null },
      s('title', {}, `${x.id}${x.when ? `\nwhen ${x.when}` : ''}${x.repeat ? `\nrepeats until ${x.repeat.until}` : ''}${x.each ? `\na ${x.each.type} step for each item, ${x.max_at_once} at once` : ''}${u ? `\nundo ${u.order}: ${undoWord(u, opts.run).toLowerCase()}` : marked ? '\nhas an undo' : ''}`),
      s('rect', { width: W, height: H, rx: 10 }),
      s('circle', { cx: 14, cy: H / 2, r: 4 }),
      s('text', { x: 26, y: 18 }, label),
      s('text', { x: 26, y: 32, class: 'sub' }, sub), mark);
    if (opts.onSelect) {
      g.addEventListener('click', () => opts.onSelect(x.id));
      g.addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); opts.onSelect(x.id); } });
    }
    svg.append(g);
  }
  return h('div', { class: 'dag' }, svg);
}

// ---------------------------------------------------------------- overview

const Overview = {
  mount(main) {
    main.replaceChildren(
      h('div', { class: 'page-head' }, h('div', {}, h('h1', {}, 'Overview'), h('p', {}, 'What the engine is doing now, and what needs a person.'))),
      h('div', { id: 'paused-note' }),
      h('div', { class: 'tiles', id: 'tiles' }),
      h('div', { class: 'grid cols-2' },
        h('div', { class: 'stack' },
          h('section', { class: 'card' },
            h('div', { class: 'card-head' }, h('div', {}, h('h2', {}, 'Runs finished each minute'), h('div', { class: 'sub' }, 'Last 30 minutes')),
              h('div', { class: 'legend' }, h('span', {}, h('i', { style: 'background:var(--completed)' }), 'Completed'), h('span', {}, h('i', { style: 'background:var(--failed)' }), 'Failed'))),
            h('div', { class: 'card-body', id: 'chart' })),
          h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Workflows')), h('div', { class: 'table-wrap', id: 'wf-table' }))),
        h('div', { class: 'stack' },
          h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Waiting on a person'), h('span', { class: 'sub', id: 'wait-count' })), h('div', { class: 'list', id: 'waiting' })),
          h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Recent failures')), h('div', { class: 'list', id: 'failures' })),
          h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Steps that fail most'), h('span', { class: 'sub' }, 'failed attempts')), h('div', { class: 'list', id: 'flaky' })))),
      h('div', { class: 'foot-note', id: 'storage' }));
  },
  fail(e) { $('#paused-note').replaceChildren(h('div', { class: 'err', style: 'margin-bottom:16px' }, e.message)); },
  async update() {
    const d = await load('/stats');
    const t = d.totals, undone = t.compensated || 0, stuck = t.compensation_failed || 0, finished = t.completed + t.failed + undone + stuck;
    put($('#paused-note'), d.storage.journal_error && journalBanner(d.storage.journal_error), d.paused && pausedBanner('New runs are accepted and wait; steps that were running finish.'));
    const tile = (k, v, unit, status) => h('div', { class: 'tile' }, h('div', { class: 'k' }, status && h('span', { class: `dot s-${status}` }), k), h('div', { class: 'v' }, v, unit && h('small', {}, unit)));
    $('#tiles').replaceChildren(
      tile('Running now', num(t.running + (t.compensating || 0)), null, 'RUNNING'),
      tile('Waiting on a person', num(d.waiting_count), null, 'WAITING'),
      tile('Completed', num(t.completed), null, 'COMPLETED'),
      tile('Failed', num(t.failed + undone + stuck), undone ? `· ${num(undone)} undone` : null, 'FAILED'),
      tile('Success rate', finished ? (t.completed / finished * 100).toFixed(1) : '-', finished ? '%' : null),
      tile('Typical duration', ...(t.completed ? dur(t.p50_ms).split(' ') : ['-'])));

    const sc = d.series.completed, sf = d.series.failed, max = Math.max(1, ...sc.map((c, i) => c + sf[i]));
    const sum = (a) => a.reduce((x, y) => x + y, 0);
    const chart = h('div', { class: 'chart', role: 'img', 'aria-label': `Runs finished in the last 30 minutes: ${num(sum(sc))} completed and ${num(sum(sf))} failed, at most ${max} in one minute. ${num(sc.at(-1))} completed and ${num(sf.at(-1))} failed in this minute.` });
    sc.forEach((c, i) => {
      const col = h('div', { class: 'col' }, h('span', { class: 'ok', style: `height:${c / max * 100}%` }), h('span', { class: 'bad', style: `height:${sf[i] / max * 100}%` }));
      const minsAgo = sc.length - 1 - i;
      tip(col, () => [h('b', {}, minsAgo === 0 ? 'This minute' : `${minsAgo} min ago`), `${c} completed · ${sf[i]} failed`]);
      chart.append(col);
    });
    $('#chart').replaceChildren(chart, h('div', { class: 'chart-axis' }, h('span', {}, '30 min ago'), h('span', {}, `tallest bar: ${max} ${max === 1 ? 'run' : 'runs'}`), h('span', {}, 'now')));

    $('#wf-table').replaceChildren(h('table', {},
      h('thead', {}, h('tr', {}, h('th', {}, 'Workflow'), h('th', { class: 'num' }, 'Runs'), h('th', { class: 'num hide-s' }, 'Active'), h('th', {}, 'Succeeded'), h('th', { class: 'num hide-s' }, 'Typical'), h('th', { class: 'num hide-s' }, 'Slowest 5%'))),
      h('tbody', {}, d.workflows.map((w) => {
        const fin = w.completed + w.failed, rate = fin ? w.completed / fin * 100 : null;
        return h('tr', { class: 'link', onclick: goTo(`#/workflows/${w.name}`) },
          h('td', {}, h('a', { href: `#/workflows/${w.name}` }, h('b', {}, w.name))), h('td', { class: 'num' }, num(w.runs)), h('td', { class: 'num hide-s' }, num(w.active)),
          h('td', {}, rate == null ? h('span', { class: 'muted' }, w.runs ? 'none finished' : 'no runs yet') : h('div', { style: 'display:flex;align-items:center;gap:10px' }, h('div', { class: 'bar', style: 'flex:1' }, h('i', { style: `width:${rate}%` })), h('span', { class: 'mono' }, `${rate.toFixed(0)}%`))),
          h('td', { class: 'num hide-s' }, w.completed ? dur(w.p50_ms) : '-'), h('td', { class: 'num hide-s' }, w.completed ? dur(w.p95_ms) : '-'));
      }))));

    $('#wait-count').replaceChildren(d.waiting_count > 6 ? h('a', { class: 'inline', href: '#/runs?status=waiting', 'data-focus': 'all-waiting' }, `See all ${num(d.waiting_count)}`) : d.waiting_count ? `${d.waiting_count} open` : '');
    $('#waiting').replaceChildren(...(d.waiting.length ? d.waiting.slice(0, 6).map((w) => h('div', { class: 'row' },
      h('a', { class: 'grow', href: `#/runs/${w.run}` }, h('div', { class: 't' }, `${w.workflow} · ${w.step}`), h('div', { class: 's' }, `${inputSummary(w.input) || w.run} · waiting ${dur(d.now - w.since)}`)),
      can('operate') && h('div', { class: 'actions' }, w.signal === 'approve'
        ? [h('button', { class: 'btn small primary', type: 'button', 'data-focus': `approve-${w.run}-${w.step}`, onclick: () => act(() => api(`/runs/${w.run}/signal`, { method: 'POST', body: { name: 'approve', payload: { approved: true, by: 'console' } } }), 'Approved') }, 'Approve'),
           h('button', { class: 'btn small', type: 'button', 'data-focus': `reject-${w.run}-${w.step}`, onclick: () => act(() => api(`/runs/${w.run}/signal`, { method: 'POST', body: { name: 'approve', payload: { approved: false, by: 'console' } } }), 'Rejected') }, 'Reject')]
        : h('a', { class: 'btn small', href: `#/runs/${w.run}` }, `Send '${w.signal}'`))))
      : [h('div', { class: 'empty' }, h('b', {}, 'Nothing is waiting'), 'Runs that pause for approval appear here.')]));

    $('#failures').replaceChildren(...(d.recent_failures.length ? d.recent_failures.slice(0, 5).map((r) => {
      // A run whose undoing got stuck is the more urgent kind: something it did is still in place.
      const stuckUndo = r.status === 'COMPENSATION_FAILED', why = stuckUndo ? r.compensation.error : r.error;
      return h('div', { class: 'row' },
        h('a', { class: 'grow', href: `#/runs/${r.id}` }, h('div', { class: 't' }, r.workflow, stuckUndo && h('span', { class: 'tag bad' }, 'Undo failed')), h('div', { class: 's', title: why }, `${why || 'failed'} · ${ago(r.ended_at, d.now)}`)),
        can('operate') && h('div', { class: 'actions' }, stuckUndo
          ? h('button', { class: 'btn small', type: 'button', 'data-focus': `again-${r.id}`, onclick: () => act(() => api(`/runs/${r.id}/retry`, { method: 'POST' }), 'Undoing again from where it stopped') }, 'Resume undo')
          : h('button', { class: 'btn small', type: 'button', 'data-focus': `again-${r.id}`, onclick: () => act(() => api(`/runs/${r.id}/retry`, { method: 'POST' }), 'Retrying from the failed step') }, 'Retry')));
    })
      : [h('div', { class: 'empty' }, h('b', {}, 'No failures'), 'Runs that fail after their retries appear here.')]));

    const worst = Math.max(1, ...d.flaky_steps.map((f) => f.failed));
    $('#flaky').replaceChildren(...(d.flaky_steps.length ? d.flaky_steps.map((f) => h('div', { class: 'row' },
      h('div', { class: 'grow' }, h('div', { class: 't' }, f.step), h('div', { class: 's' }, `${f.workflow} · ${(f.failed / f.attempts * 100).toFixed(0)}% of ${num(f.attempts)} attempts`)),
      h('div', { class: 'bar bad', style: 'width:90px' }, h('i', { style: `width:${f.failed / worst * 100}%` })), h('span', { class: 'mono', style: 'width:34px;text-align:right' }, num(f.failed))))
      : [h('div', { class: 'empty' }, 'No step has failed.')]));

    const st = d.storage;
    $('#storage').replaceChildren(
      h('span', {}, `Journal ${(st.journal_bytes / 1048576).toFixed(st.journal_bytes > 10485760 ? 0 : 2)} MB · ${num(st.events)} events`),
      h('span', {}, `Keeps the last ${num(st.retained_runs_limit)} finished runs`),
      h('span', {}, `Up ${dur(d.uptime_ms)}`),
      st.recovered_runs ? h('span', {}, `Resumed ${st.recovered_runs} ${st.recovered_runs === 1 ? 'run' : 'runs'} at start-up`) : '');
  },
};

// ---------------------------------------------------------------- runs list

const Runs = {
  filter: { status: '', workflow: '', q: '' }, offset: 0, PAGE: 100,
  /**
   * The address of the list as it is being read. It is kept in the address bar, so that a reload, a bookmark or a
   * link sent to someone shows the same runs, and the way back from a run leads to the place it was opened from.
   */
  href() {
    const f = this.filter, q = new URLSearchParams();
    if (f.status) q.set('status', f.status === 'RUNNING,COMPENSATING' ? 'running' : f.status.toLowerCase());
    if (f.workflow) q.set('workflow', f.workflow);
    if (f.q.trim()) q.set('q', f.q.trim());
    if (this.offset) q.set('offset', String(this.offset));
    return `#/runs${q.size ? `?${q}` : ''}`;
  },
  /** Asks for the list again after the reader changed what they want to see, starting from the newest unless told otherwise. */
  show(offset = 0) {
    this.offset = offset;
    history.replaceState(null, '', this.href());
    refresh(0);
  },
  mount(main, params) {
    const f = this.filter, status = (params.get('status') || '').toUpperCase();
    f.status = status === 'RUNNING' ? 'RUNNING,COMPENSATING' : status;
    f.workflow = params.get('workflow') || '';
    f.q = params.get('q') || '';
    this.offset = /^\d{1,7}$/.test(params.get('offset') || '') ? Number(params.get('offset')) : 0;
    main.replaceChildren(
      h('div', { class: 'page-head' }, h('div', {}, h('h1', {}, 'Runs'), h('p', {}, 'Every run the engine remembers, newest first.'))),
      h('div', { class: 'toolbar' },
        h('div', { class: 'tabs', id: 'status-tabs', role: 'tablist', 'aria-label': 'Status', onkeydown: (e) => this.arrow(e) }),
        h('select', { id: 'wf-filter', 'aria-label': 'Workflow', onchange: (e) => { f.workflow = e.target.value; this.show(); } }, h('option', { value: '' }, 'All workflows')),
        h('input', { class: 'search', type: 'search', placeholder: 'Search id, key, input or error', 'aria-label': 'Search runs', value: f.q, oninput: (e) => { f.q = e.target.value; this.show(); } })),
      h('section', { class: 'card' }, h('div', { class: 'table-wrap', id: 'runs-table' })),
      h('div', { class: 'foot-note', id: 'runs-foot' }));
    api('/workflows').then((d) => {
      const sel = $('#wf-filter');
      if (!sel) return;
      d.workflows.forEach((w) => sel.append(h('option', { value: w.name, selected: w.name === f.workflow }, w.name)));
    }).catch(() => {});
  },
  fail(e) {
    if (e.unreachable && $('#runs-table').hasChildNodes()) return;   // what it says is a little old, which the 'Reconnecting' above it shows
    $('#runs-table').replaceChildren(h('div', { class: 'empty' }, h('b', {}, 'The runs could not be listed'), e.message, h('div', { style: 'margin-top:14px' }, h('a', { class: 'btn', href: '#/runs' }, 'Show every run'))));
    $('#runs-foot').replaceChildren();
  },
  /** The arrow keys move along the status tabs, as they do in any row of tabs; Tab itself passes over the row in one step. */
  arrow(e) {
    const tabs = [...$('#status-tabs').children], i = tabs.indexOf(document.activeElement), last = tabs.length - 1;
    const to = { ArrowRight: i === last ? 0 : i + 1, ArrowLeft: i === 0 ? last : i - 1, Home: 0, End: last }[e.key];
    if (i < 0 || to === undefined) return;
    e.preventDefault();
    tabs[to].focus();
    tabs[to].click();
  },
  async update() {
    const f = this.filter;
    const q = new URLSearchParams({ limit: String(this.PAGE) });
    if (this.offset) q.set('offset', String(this.offset));
    if (f.status) q.set('status', f.status);
    if (f.workflow) q.set('workflow', f.workflow);
    if (f.q.trim()) q.set('q', f.q.trim());
    const d = await load(`/runs?${q}`);
    // The page being read can empty out from under the reader, when runs are deleted or stop matching; step back to the last one there is.
    if (!d.runs.length && this.offset && d.matched <= this.offset) { this.offset = Math.max(0, Math.floor((d.matched - 1) / this.PAGE) * this.PAGE); history.replaceState(null, '', this.href()); return this.update(); }
    const c = d.counts;
    const undoing = c.COMPENSATING || 0, undone = c.COMPENSATED || 0, stuck = c.COMPENSATION_FAILED || 0;
    // The two tabs about undoing appear once a run has been undone, so a console that never uses it looks as it did.
    const tabs = [['', 'All', c.RUNNING + c.COMPLETED + c.FAILED + c.CANCELLED + undoing + undone + stuck], ['RUNNING,COMPENSATING', 'Running', c.RUNNING + undoing], ['WAITING', 'Waiting', c.WAITING], ['COMPLETED', 'Completed', c.COMPLETED], ['FAILED', 'Failed', c.FAILED],
      (undone || f.status === 'COMPENSATED') && ['COMPENSATED', 'Undone', undone], (stuck || f.status === 'COMPENSATION_FAILED') && ['COMPENSATION_FAILED', 'Undo failed', stuck],
      ['CANCELLED', 'Cancelled', c.CANCELLED]].filter(Boolean);
    $('#status-tabs').replaceChildren(...tabs.map(([v, label, n]) => h('button', { type: 'button', role: 'tab', tabindex: v === (tabs.some((t) => t[0] === f.status) ? f.status : '') ? 0 : -1, 'data-focus': `tab-${v || 'all'}`, 'aria-selected': f.status === v, class: f.status === v ? 'on' : '', onclick: () => { f.status = v; this.show(); } }, label, h('b', {}, num(n)))));
    if (!d.runs.length) {
      $('#runs-table').replaceChildren(h('div', { class: 'empty' }, h('b', {}, d.total ? 'No runs match' : 'No runs yet'), d.total ? 'Try another status or clear the search.' : 'Start one from a workflow\'s page.'));
    } else {
      $('#runs-table').replaceChildren(h('table', {},
        h('thead', {}, h('tr', {}, h('th', {}, 'Status'), h('th', {}, 'Run'), h('th', {}, 'Workflow'), h('th', { class: 'hide-s' }, 'Steps'), h('th', { class: 'hide-s' }, 'Now'), h('th', { class: 'num hide-s' }, 'Started'), h('th', { class: 'num' }, 'Duration'))),
        h('tbody', {}, d.runs.map((r) => h('tr', { class: 'link', onclick: goTo(`#/runs/${r.id}`) },
          h('td', {}, pill(shown(r))),
          h('td', { class: 'mono' }, h('a', { href: `#/runs/${r.id}` }, r.id)),
          h('td', {}, r.workflow, h('span', { class: 'muted' }, ` v${r.version}`)),
          h('td', { class: 'hide-s' }, h('div', { class: 'segs', title: `${r.steps_done} of ${r.steps_total} steps done` }, r.progress.map((p, i) => h('i', { class: undoSeg(r, i) || `s-${p}` })))),
          h('td', { class: 'hide-s dim' }, r.status === 'RUNNING' ? r.active.join(', ') || '-' : r.status === 'FAILED' ? h('span', { class: 'clip', title: r.error }, (r.error || '').replace(/^step '([^']+)' failed: /, '$1: '))
            : r.status === 'COMPENSATING' ? `undoing ${r.compensation.current || ''}` : r.status === 'COMPENSATED' ? h('span', { title: r.error }, `${r.compensation.total} ${r.compensation.total === 1 ? 'step' : 'steps'} undone`)
            : r.status === 'COMPENSATION_FAILED' ? h('span', { class: 'clip', title: r.compensation.error }, (r.compensation.error || '').replace(/^the undo of step '([^']+)' failed: /, 'undo of $1: ')) : '-'),
          h('td', { class: 'num hide-s muted', style: 'white-space:nowrap' }, ago(r.started_at, d.now)),
          h('td', { class: 'num mono' }, dur(r.duration_ms)))))));
    }
    const paged = d.matched > d.runs.length, from = this.offset + 1, to = this.offset + d.runs.length;
    const turn = (label, by, off) => h('button', { class: 'btn small', type: 'button', 'data-focus': `page-${label}`, disabled: off, onclick: () => { window.scrollTo(0, 0); this.show(Math.max(0, this.offset + by)); } }, label);
    put($('#runs-foot'),
      h('span', {}, paged ? (this.offset ? `Showing ${num(from)} to ${num(to)} of ${num(d.matched)} matching runs, newest first` : `Showing the newest ${d.runs.length} of ${num(d.matched)} matching runs`) : `${num(d.matched)} ${d.matched === 1 ? 'run' : 'runs'}`),
      paged && h('span', { class: 'pager' }, turn('Newer', -this.PAGE, this.offset === 0), turn('Older', this.PAGE, to >= d.matched)));
  },
};

/** The time an undo spent in its attempts, leaving out the waits between them and any time it sat stuck. */
const worked = (u, now) => u.attempts.reduce((sum, a) => sum + (a.end || now) - a.start, 0);

/** The colour of one step's segment once its undo has begun, or nothing to leave it as the step's own. */
function undoSeg(run, i) {
  const u = run.undo_progress && run.undo_progress[i];
  return !u || u === 'PENDING' ? null : u === 'COMPLETED' ? 's-COMPENSATED' : u === 'FAILED' ? 's-FAILED' : 's-COMPENSATING';
}

// ---------------------------------------------------------------- one run

const EVENT_TEXT = {
  run_started: () => ['Run started', 'RUNNING'],
  step_started: (e) => [`${e.step} started${e.attempt > 1 ? ` (attempt ${e.attempt})` : ''}`, 'RUNNING'],
  map_started: (e) => [`${e.step} ${e.attempt > 1 ? 'went on with the items it had left' : `began on ${plural(e.params.over.length, 'item')}`}`, 'RUNNING'],
  step_waiting: (e) => [e.kind === 'timer' ? `${e.step} is sleeping until ${at(e.until)}` : `${e.step} is waiting for the '${e.signal}' signal`, 'WAITING'],
  step_repeated: (e) => [`${e.step} succeeded (time ${e.time}), but its condition is not met yet - running it again in ${dur(Math.max(0, e.next_at - e.ts))}`, 'WAITING'],
  step_completed: (e) => [`${e.step} completed`, 'COMPLETED'],
  step_failed: (e) => [`${e.step} ${e.interrupted ? 'was interrupted' : 'failed'}: ${e.error}${e.retry_at ? e.interrupted ? ' - running it again' : ` - trying again in ${dur(e.retry_at - e.ts)}` : ''}`, e.retry_at ? 'RETRYING' : 'FAILED'],
  step_skipped: (e) => [`${e.step} skipped - ${e.reason}`, 'SKIPPED'],
  signal: (e) => [`Signal '${e.name}' received`, 'WAITING'],
  run_finished: (e) => [e.status === 'COMPENSATED' ? 'Run undone: every undo completed' : e.status === 'COMPENSATION_FAILED' ? (/^the undoing was stopped/.test(e.error) ? 'Undoing stopped before it finished' : `Undoing stopped: ${e.error}`) : `Run ${e.status.toLowerCase()}${e.error ? `: ${e.error}` : ''}${cutOffText(e)}`, e.status],
  run_retried: () => ['Run retried from the failed step', 'RUNNING'],
  compensation_started: (e) => [`${e.reason === 'CANCELLED' ? 'Run cancelled' : 'Run failed'}; undoing ${e.steps.length === 1 ? 'one step' : `${e.steps.length} steps, newest first`}: ${list(e.steps)}${cutOffText(e)}`, 'COMPENSATING'],
  undo_started: (e) => [`Undo of ${e.step} started${e.attempt > 1 ? ` (attempt ${e.attempt})` : ''}`, 'COMPENSATING'],
  undo_completed: (e) => [`${e.step} undone`, 'COMPENSATED'],
  undo_failed: (e) => [`Undo of ${e.step} ${e.interrupted ? 'was interrupted' : 'failed'}: ${e.error}${e.retry_at ? e.interrupted ? ' - running it again' : ` - trying again in ${dur(e.retry_at - e.ts)}` : ''}`, e.retry_at ? 'RETRYING' : 'FAILED'],
  compensation_resumed: () => ['Undoing resumed from the undo that failed', 'COMPENSATING'],
};

const RunPage = {
  id: null, data: null, tick: null,
  mount(main, params, id) {
    this.id = id; this.data = null; this.sig = null; this.form = null;
    state.selected = null;
    main.replaceChildren(h('div', { class: 'crumbs' }, h('a', { href: Runs.href() }, 'Runs'), '/', h('span', { class: 'mono' }, id)), h('div', { id: 'run' }, h('div', { class: 'empty' }, 'Loading…')));
    clearInterval(this.tick);
    this.tick = setInterval(() => { if (this.data && inProgress(this.data)) refresh(600); }, 1500);
  },
  unmount() { clearInterval(this.tick); },
  fail(e) {
    if (e.unreachable && this.data) return;
    this.sig = null;   // what is drawn is this message, so the run is drawn again even if nothing about it has changed
    $('#run').replaceChildren(h('div', { class: 'card' }, h('div', { class: 'empty' }, h('b', {}, 'This run is not available'), e.message, h('div', { style: 'margin-top:14px' }, h('a', { class: 'btn', href: Runs.href() }, 'Back to runs')))));
  },
  select(id) {
    // Choosing a step draws the page again, so what the keyboard was on is found again in the new one.
    const key = focusKey(document.activeElement);
    state.selected = id;
    this.draw();
    const same = key && $('#main').querySelector(key);
    if (same) same.focus({ preventScroll: true });
  },
  async update() {
    const d = await load(`/runs/${this.id}`);
    // A finished run only changes if someone retries it, so leave the page alone until then.
    const sig = inProgress(d) ? null : `${d.status}/${d.history.length}`;
    if (sig && sig === this.sig && this.data) return;
    this.sig = sig;
    this.data = d;
    this.draw();
  },
  draw() {
    const r = this.data;
    if (!r) return;
    const steps = r.steps;
    if (!state.selected || !stepOf(steps, state.selected)) {
      const undoIs = (...st) => steps.find((x) => x.undo_state && st.includes(x.undo_state.status));
      state.selected = (undoIs('FAILED') || undoIs('RUNNING', 'RETRYING') || steps.find((x) => x.status === 'FAILED') || steps.find((x) => x.status === 'WAITING') || steps.find((x) => ['RUNNING', 'RETRYING'].includes(x.status)) || steps[0]).id;
    }
    const sel = stepOf(steps, state.selected), onGraph = sel.map || sel.id;
    const root = $('#run');
    const auto = r.compensation_mode !== 'manual';
    const head = h('div', { class: 'run-head' },
      pill(shown(r)), h('h1', {}, r.id),
      h('div', { class: 'meta' },
        h('span', {}, r.workflow_deleted ? h('span', { title: 'This workflow has been deleted' }, h('b', {}, r.workflow), ` v${r.version} (deleted)`) : h('a', { href: `#/workflows/${r.workflow}?version=${r.version}`, title: 'The version this run started on' }, h('b', {}, r.workflow), ` v${r.version}`)),
        h('span', { title: new Date(r.started_at).toLocaleString() }, 'Started ', h('b', {}, at(r.started_at))),
        h('span', {}, inProgress(r) ? 'Running for ' : 'Took ', h('b', {}, dur(r.duration_ms))),
        h('span', {}, h('b', {}, `${r.steps_done}/${r.steps_total}`), ' steps'),
        r.deadline && h('span', { title: `The workflow gives a run ${dur(r.timeout_ms)}` }, 'Must finish in ', h('b', {}, dur(Math.max(0, r.deadline - r.now)))),
        r.key && h('span', {}, 'Key ', h('b', { class: 'mono' }, r.key))),
      can('operate') && h('div', { class: 'actions' },
        !inProgress(r) && !r.workflow_deleted && h('a', { class: 'btn', href: `#/workflows/${r.workflow}?input_of=${r.id}`, title: 'Opens the start form with this run\'s input filled in' }, 'Start another like it'),
        r.status === 'FAILED' && h('button', { class: 'btn primary', type: 'button', 'data-focus': 'run-retry', onclick: () => act(() => api(`/runs/${r.id}/retry`, { method: 'POST' }), 'Retrying from the failed step') }, 'Retry from failed step'),
        (r.status === 'FAILED' || r.status === 'CANCELLED') && r.can_undo && h('button', { class: 'btn', type: 'button', 'data-focus': 'run-undo', onclick: () => act(() => api(`/runs/${r.id}/compensate`, { method: 'POST' }), 'Undoing the completed steps') }, undoGlyph(13), 'Undo completed steps'),
        r.status === 'COMPENSATION_FAILED' && h('button', { class: 'btn primary', type: 'button', 'data-focus': 'run-resume', onclick: () => act(() => api(`/runs/${r.id}/retry`, { method: 'POST' }), 'Undoing again from where it stopped') }, 'Resume undo'),
        r.status === 'COMPENSATING' && h('button', { class: 'btn danger', type: 'button', 'data-focus': 'run-stop', onclick: () => act(() => api(`/runs/${r.id}/cancel`, { method: 'POST' }), 'Undoing stopped') }, 'Stop undoing'),
        // Cancelling does what the workflow says about undoing; the other choice sits beside it.
        r.status === 'RUNNING' && r.can_undo && h('button', { class: 'btn ghost', type: 'button', 'data-focus': 'run-cancel-other', onclick: () => act(() => api(`/runs/${r.id}/cancel`, { method: 'POST', body: { undo: !auto } }), auto ? 'Run cancelled; its steps were left as they are' : 'Run cancelled; undoing its steps') }, auto ? 'Cancel, keep steps' : 'Cancel and undo'),
        r.status === 'RUNNING' && h('button', { class: 'btn danger', type: 'button', 'data-focus': 'run-cancel', onclick: () => act(() => api(`/runs/${r.id}/cancel`, { method: 'POST' }), r.can_undo && auto ? 'Run cancelled; undoing its steps' : 'Run cancelled') }, r.can_undo && auto ? 'Cancel and undo' : 'Cancel run')));

    const c = r.compensation, cause = r.error ? r.error.replace(/^s/, 'S') : 'The run was cancelled';
    const still = c ? c.order.filter((id) => stepOf(steps, id).undo_state.status !== 'COMPLETED') : [];
    // A step that was cut off did not complete, so what is said of the undoing then speaks of what the run did.
    const cutSome = c && c.order.some((id) => stepOf(steps, id).cut_off);
    const check = steps.flatMap((x) => x.items || [x]).filter(byHand).map((x) => x.id);
    const checkNote = check.length > 0 && h('div', { class: 'why' }, `To check by hand: ${list(check)}. ${check.length === 1 ? 'It was' : 'They were'} cut off in the middle and may have taken effect, and the undo needs what ${check.length === 1 ? 'the step' : 'the steps'} did not get to return.`);
    const banner = r.status === 'COMPENSATING' ? h('div', { class: 'banner s-COMPENSATING' }, h('b', {}, 'Undoing. '), `${cause}. ${cutSome ? 'What it did is' : 'Its completed steps are'} being undone, newest first: ${c.done} of ${c.total} done.`, checkNote)
      : r.status === 'COMPENSATED' ? h('div', { class: 'banner s-COMPENSATED' }, h('b', {}, 'Undone. '), `${cause}. ${c.total === 1 ? `The step it had ${cutSome ? 'begun' : 'completed'} was undone: ${c.order[0]}.` : `What it had ${cutSome ? 'done' : 'completed'} was undone, newest first: ${list(c.order)}.`}`, checkNote)
      : r.status === 'COMPENSATION_FAILED' ? h('div', { class: 'banner s-FAILED' }, h('b', {}, 'Undo failed. '), `${c.error.replace(/^t/, 'T')}. Still in place: ${still.length > 12 ? `${still.slice(0, 10).join(', ')} and ${still.length - 10} more` : still.join(', ')}.${can('operate') ? ' Resume to carry on from where it stopped.' : ''}`, h('div', { class: 'why' }, `The run stopped because: ${cause.replace(/^[ST]/, (m) => m.toLowerCase())}.`), checkNote)
      : r.status === 'FAILED' ? h('div', { class: 'banner s-FAILED' }, h('b', {}, 'Failed. '), r.error, r.can_undo && h('div', { class: 'why' }, `Its completed steps have not been undone.${can('operate') ? ' Retry to carry on from the failure, or undo them.' : ''}`), checkNote)
      : checkNote && r.status === 'CANCELLED' ? h('div', { class: 'banner s-WAITING' }, h('b', {}, 'Cancelled. '), 'The run was stopped while a step was running.', checkNote)
      : r.waiting_for ? h('div', { class: 'banner s-WAITING' }, h('b', {}, 'Paused. '), (() => {
        const asks = steps.filter((x) => x.status === 'WAITING' && x.wait_kind === 'signal');
        return [`Waiting for ${asks.length === 1 ? 'the signal' : 'the signals'} `, asks.map((x, i) => [i > 0 && (i === asks.length - 1 ? ' and ' : ', '), h('button', { class: 'pick inline', type: 'button', 'data-focus': `ask-${x.id}`, onclick: () => this.select(x.id) }, `'${x.signal}'`)]), can('operate') ? ['. Choose ', asks.length === 1 ? 'it' : 'one', ' to send it from the step panel.'] : '.'];
      })()) : null;

    // The name in a row is a button, for the keyboard; pressing it is a click, which the row around it answers.
    const pick = (where, x) => h('button', { class: 'pick', type: 'button', 'data-focus': `${where}-${x.id}`, 'aria-pressed': String(x.id === sel.id || x.id === sel.map) }, x.id);
    const t0 = r.started_at, t1 = Math.max(r.ended_at || r.now, t0 + 1000), span = t1 - t0;
    const pct = (t) => `${Math.max(0, Math.min(100, (t - t0) / span * 100))}%`;
    const gantt = h('div', { class: 'gantt' },
      steps.map((x) => {
        const total = x.started_at ? (x.ended_at || (['RUNNING', 'WAITING', 'RETRYING'].includes(x.status) ? r.now : x.started_at)) - x.started_at : null;
        const waits = x.type === 'sleep' || x.type === 'wait';
        return h('div', { class: `g-row${x.id === onGraph ? ' sel' : ''}`, onclick: () => this.select(x.id) },
          h('div', { class: 'name', title: x.id }, h('span', { class: `dot s-${x.status}` }), pick('time', x), x.undo_state && h('span', { class: `ord u-${x.undo_state.status}`, title: `Undo ${x.undo_state.order}: ${undoWord(x.undo_state, r).toLowerCase()}` }, x.undo_state.order)),
          h('div', { class: 'track' }, x.attempts.map((a) => {
            const end = a.end || r.now, live = !a.end && r.status === 'RUNNING';
            const st = a.interrupted ? 'CANCELLED' : a.error ? 'FAILED' : live ? (waits ? 'WAITING' : 'RUNNING') : waits ? 'WAITING' : x.status === 'CANCELLED' && !a.end ? 'CANCELLED' : 'COMPLETED';
            const bar = h('i', { class: `s-${st}${waits ? ' wait' : ''}${live ? ' live' : ''}`, style: `left:${pct(a.start)};width:max(3px, calc(${pct(end)} - ${pct(a.start)}))` });
            tip(bar, () => [h('b', {}, `${x.id} · attempt ${a.n}`), `${dur(end - a.start)}${a.error ? ` · ${a.error}` : a.repeated ? ' · condition not met yet' : live ? ' so far' : ''}`]);
            return bar;
          }), (x.items || [x]).filter((y) => y.undo_state).map((y) => y.undo_state.attempts.map((a) => {
            // The undo's attempts sit on the same line as the step's, further along, ringed so they read as the way back.
            const end = a.end || r.now, live = !a.end && r.status === 'COMPENSATING';
            const st = a.error ? (a.interrupted ? 'CANCELLED' : 'FAILED') : 'COMPENSATED';
            const bar = h('i', { class: `undo s-${st}${live ? ' live' : ''}`, style: `left:${pct(a.start)};width:max(5px, calc(${pct(end)} - ${pct(a.start)}))` });
            tip(bar, () => [h('b', {}, `Undo of ${y.id} · attempt ${a.n}`), `${dur(end - a.start)}${a.error ? ` · ${a.error}` : live ? ' so far' : ''}`]);
            return bar;
          }))),
          h('div', { class: 'd' }, x.status === 'SKIPPED' ? 'skipped' : total == null ? '' : dur(total)));
      }),
      c && h('div', { class: 'g-key' }, h('span', {}, h('i', { class: 's-COMPLETED' }), 'Step'), h('span', {}, h('i', { class: 'undo s-COMPENSATED' }), 'Its undo'), h('span', {}, h('i', { class: 'undo s-FAILED' }), 'Undo attempt that failed'), h('span', {}, h('b', { class: 'ord u-COMPLETED' }, '1'), 'Place in the undo order')),
      h('div', { class: 'g-axis' }, h('span', {}), h('div', {}, [0, 0.25, 0.5, 0.75, 1].map((f) => h('span', {}, f === 0 ? '0' : dur(span * f)))), h('span', {})));

    const history = h('div', { class: 'history' }, [...r.history].reverse().map((e) => {
      const [text, status] = (EVENT_TEXT[e.t] || (() => [e.t, 'PENDING']))(e);
      return h('div', { class: 'h-row' }, h('span', { class: 'at' }, `+${dur(e.ts - t0)}`), h('span', { class: `dot s-${status}` }), h('span', {}, text));
    }));

    // The undoing, one line a step, in the order it happens: what ran, how each attempt went, and where it stands.
    const undoCard = c && h('section', { class: 'card undo-card' },
      h('div', { class: 'card-head' },
        h('div', {}, h('h2', {}, 'Undo'), h('div', { class: 'sub' }, `${c.reason === 'CANCELLED' ? 'The run was cancelled' : 'The run failed'}, so what it had ${cutSome ? 'done' : 'completed'} is undone, newest first`)),
        h('div', { class: 'undo-meter', title: `${c.done} of ${c.total} undone` }, h('span', { class: 'mono' }, `${c.done}/${c.total}`), h('div', { class: `bar${r.status === 'COMPENSATION_FAILED' ? ' bad' : ''}` }, h('i', { style: `width:${c.done / c.total * 100}%` })))),
      h('ol', { class: 'undo-list' }, c.order.map((id, n) => {
        const x = stepOf(steps, id), u = x.undo_state;
        const took = u.attempts.length ? worked(u, r.now) : null;
        const stopping = x.cut_off && u.status === 'PENDING' && r.status === 'COMPENSATING' && c.done === n;
        const note = stopping ? 'Waiting for the step itself to stop' : u.status === 'COMPLETED' ? `Undone ${dur(u.ended_at - t0)} into the run${u.attempts.length > 1 ? `, on attempt ${u.attempts.length}` : ''}${x.cut_off ? '; the step was cut off and may have taken effect' : ''}`
          : u.status === 'FAILED' ? u.error
          : u.status === 'RETRYING' ? `${u.error} - next try in ${dur(Math.max(0, u.wake_at - r.now))}`
          : u.status === 'RUNNING' ? `Attempt ${u.attempt} in progress`
          : r.status === 'COMPENSATING' ? 'Waiting for the undo before it' : 'Not reached: the undo before it did not finish';
        return h('li', { class: `undo-row u-${u.status}${x.id === sel.id ? ' sel' : ''}`, onclick: () => this.select(x.id) },
          h('span', { class: `ord big u-${u.status}` }, u.order),
          h('div', { class: 'grow' }, h('div', { class: 't' }, pick('undo', x), h('span', { class: 'kind' }, x.undo.type)), h('div', { class: 's', title: note }, note)),
          h('div', { class: 'tries', 'aria-label': plural(u.attempts.length, 'attempt') }, u.attempts.map((a) => {
            const dotEl = h('i', { class: a.error ? (a.interrupted ? 'cut' : 'bad') : a.end ? 'ok' : 'live' });
            tip(dotEl, () => [h('b', {}, `Attempt ${a.n}`), `${dur((a.end || r.now) - a.start)}${a.error ? ` · ${a.error}` : a.end ? ' · succeeded' : ' so far'}`]);
            return dotEl;
          })),
          h('span', { class: 'took' }, took == null ? '' : dur(took)),
          undoPill(u, r));
      })));

    const left = h('div', { class: 'stack' },
      h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Steps'), h('span', { class: 'sub' }, c ? 'Numbers show the order steps were undone in' : 'Select a step to inspect it')), dag(steps, { selected: onGraph, run: r, onSelect: (id) => this.select(id) })),
      undoCard,
      h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Timeline'), h('span', { class: 'sub' }, `${plural(r.attempts, 'attempt')} across ${plural(steps.length, 'step')}`)), gantt),
      h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'History'), h('span', { class: 'sub' }, `${plural(r.history.length, 'event')}, newest first`)), history));

    const side = h('div', { class: 'stack side' }, this.inspector(r, sel),
      h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Run input'), copyButton(r.input, 'the run input')), h('div', { class: 'card-body' }, jsonView(r.input))));

    const hadFocus = this.form && this.form.el.contains(document.activeElement) ? document.activeElement : null;
    const scrolled = ['.history', '.items'].map((q) => [q, root.querySelector(q) ? root.querySelector(q).scrollTop : 0]);
    root.replaceChildren(head, r.engine_paused && inProgress(r) ? pausedBanner('This run then carries on from where it is.') : '', banner || '', h('div', { class: 'run-grid' }, left, side));
    for (const [q, top] of scrolled) if (top && root.querySelector(q)) root.querySelector(q).scrollTop = top;
    if (hadFocus && hadFocus.isConnected) hadFocus.focus();
  },
  inspector(r, x) {
    const waitingSignal = x.status === 'WAITING' && x.wait_kind === 'signal' && can('operate');
    const draftKey = `${r.id}/${x.id}`;
    if (waitingSignal && state.drafts[draftKey] == null) state.drafts[draftKey] = x.signal === 'approve' ? '{\n  "approved": true,\n  "by": "console"\n}' : '{}';
    const send = (text) => act(async () => {
      let payload;
      try { payload = text.trim() ? JSON.parse(text) : null; } catch { throw new Error('The payload is not valid JSON.'); }
      await api(`/runs/${r.id}/signal`, { method: 'POST', body: { name: x.signal, payload } });
      delete state.drafts[draftKey];
      document.activeElement && document.activeElement.blur();
    }, `Sent '${x.signal}'`);
    // The form is built once per waiting step and reused on every redraw, so typing and clicks are never disturbed.
    let form = null;
    if (waitingSignal) {
      if (!this.form || this.form.key !== draftKey) {
        const area = h('textarea', { rows: 4, 'aria-label': 'Signal payload (JSON)', spellcheck: 'false', oninput: (e) => { state.drafts[draftKey] = e.target.value; } }, state.drafts[draftKey]);
        this.form = { key: draftKey, el: h('div', {},
          h('div', { class: 'section-label' }, `Send the '${x.signal}' signal`), area,
          h('div', { style: 'display:flex;gap:8px;margin-top:8px' },
            h('button', { class: 'btn primary', type: 'button', onclick: () => send(area.value) }, `Send '${x.signal}'`),
            x.signal === 'approve' && h('button', { class: 'btn', type: 'button', onclick: () => send('{"approved": false, "by": "console"}') }, 'Reject'))) };
      }
      form = this.form.el;
    }
    const total = x.started_at ? (x.ended_at || r.now) - x.started_at : null;
    return h('section', { class: 'card', id: 'inspector' },
      h('div', { class: 'card-head' }, h('h2', { class: 'mono' }, x.id), pill(x.status)),
      h('div', { class: 'card-body' },
        h('dl', { class: 'kv' },
          h('dt', {}, 'Type'), h('dd', {}, x.type),
          x.map && [h('dt', {}, 'Item of'), h('dd', {}, h('button', { class: 'pick inline', type: 'button', 'data-focus': 'item-map', onclick: () => this.select(x.map) }, x.map), `, number ${x.index} of ${stepOf(r.steps, x.map).items.length} counting from 0`)],
          !x.map && [h('dt', {}, 'Runs after'), h('dd', {}, x.needs.length ? x.needs.join(', ') : 'nothing - it starts the run')],
          x.when && [h('dt', {}, 'Only when'), h('dd', { class: 'mono' }, x.when)],
          x.each && [h('dt', {}, 'Each item'), h('dd', {}, `${x.each.type}, ${x.max_at_once} at once${x.each.max_attempts > 1 ? `, up to ${x.each.max_attempts} tries` : ''}${x.each.undo ? `; undone with ${x.each.undo.type}` : ''}`)],
          x.items && [h('dt', {}, 'Items'), h('dd', {}, itemsDone(x))],
          !x.each && [h('dt', {}, 'Attempts'), h('dd', {}, x.repeat ? x.attempts.length : `${x.attempts.length}${x.max_attempts > 1 ? ` of up to ${x.max_attempts}` : ''}`)],
          x.repeat && [h('dt', {}, 'Repeats until'), h('dd', { class: 'mono' }, x.repeat.until), h('dt', {}, 'Times'), h('dd', {}, `${x.times} of up to ${x.repeat.max_times}, ${x.repeat.delay_ms ? `${dur(x.repeat.delay_ms)} apart` : 'with no wait between'}`)],
          x.timeout_ms && [h('dt', {}, 'Time limit'), h('dd', {}, dur(x.timeout_ms))],
          total != null && [h('dt', {}, 'Time'), h('dd', {}, dur(total))],
          x.status === 'RETRYING' && [h('dt', {}, 'Next try'), h('dd', {}, `in ${dur(Math.max(0, x.wake_at - r.now))}`)],
          x.status === 'WAITING' && x.wake_at > 0 && [h('dt', {}, x.wait_kind === 'timer' ? 'Wakes' : x.wait_kind === 'repeat' ? 'Runs again' : 'Gives up'), h('dd', {}, `in ${dur(Math.max(0, x.wake_at - r.now))}`)]),
        waitingSignal && form,
        x.error && x.status !== 'COMPLETED' && [h('div', { class: 'section-label' }, x.status === 'RETRYING' ? 'Last error' : 'Error'), h('div', { class: 'err' }, x.error)],
        x.cut_off && [h('div', { class: 'section-label' }, 'Cut off'), h('p', { class: 'cut-note' }, `${x.cut_off.replace(/^./, (m) => m.toUpperCase())}.`)],
        // Once a step's undo has begun, that is what the reader came for, so it goes above the step's own details.
        x.undo_state && this.undoPanel(r, x),
        x.items && x.items.length > 0 && this.itemList(r, x),
        x.map && labelled('Item', x.value, 'the item'),
        // A step that repeats can have a thousand of them; the timeline and the history have them all.
        !x.each && x.attempts.length > 1 && [h('div', { class: 'section-label' }, x.attempts.length > 50 ? `Attempts, the last 50 of ${num(x.attempts.length)}` : 'Attempts'),
          h('div', { class: 'attempts' }, x.attempts.slice(-50).map((a) => h('div', { class: 'attempt' }, h('span', { class: 'n' }, `#${a.n}`), h('span', { class: 'm' }, a.error || (a.interrupted ? 'cut off when the run ended' : a.repeated ? 'succeeded, condition not met yet' : a.end ? 'succeeded' : 'in progress')), h('span', { class: 'muted' }, dur((a.end || r.now) - a.start)))))],
        x.resolved_params !== undefined && Object.keys(x.resolved_params || {}).length > 0 && labelled('Parameters, as this run filled them in', x.resolved_params, 'the parameters'),
        x.output !== undefined && labelled(x.repeat && x.status !== 'COMPLETED' ? 'Latest output' : 'Output', x.output, 'the output'),
        !x.undo_state && this.undoPanel(r, x),
        x.status === 'PENDING' && h('p', { class: 'muted', style: 'margin:14px 0 0' }, x.map ? 'This item has not started. It runs when an item before it has finished.' : 'This step has not started. It runs once the steps before it finish.'),
        x.status === 'SKIPPED' && h('p', { class: 'muted', style: 'margin:14px 0 0' }, 'Skipped because its condition was false. Steps after it still run.')));
  },
};

/** The items of a map step, each opening in the panel like a step. Of a long list, those not done come first, and not all are shown. */
RunPage.itemList = function (r, x) {
  const MOST = 200, many = x.items.length > MOST, rank = (i) => (i.status === 'COMPLETED' ? 1 : 0);
  const some = many ? [...x.items].sort((a, b) => rank(a) - rank(b)).slice(0, MOST) : x.items;
  return [h('div', { class: 'section-label' }, many ? `Items, ${MOST} of ${num(x.items.length)}, those not done first` : 'Items'),
    h('div', { class: 'items' }, some.map((i) => {
      const value = x.resolved_params.over[i.index], text = value !== null && typeof value === 'object' ? inputSummary(value) : String(value);
      return h('button', { class: 'item', type: 'button', 'data-focus': `item-${i.id}`, title: `${i.error || WORDS[i.status]}`, onclick: () => this.select(i.id) },
        h('span', { class: 'n' }, i.index), h('span', { class: `dot s-${i.status}` }), h('span', { class: 'm' }, text),
        h('span', { class: 'muted' }, i.undo_state ? undoWord(i.undo_state, r) : i.started_at ? `${i.attempts.length > 1 ? `${i.attempts.length} tries · ` : ''}${dur((i.ended_at || r.now) - i.started_at)}` : ''));
    }))];
};

/** Whether a step was cut off and then left, because its undo needs what the step did not get to return. */
const byHand = (x) => !!x.cut_off && !x.undo_state && /; it is not undone, because /.test(x.cut_off);

/** What the step panel says about a step's undo: how it went if it ran, or what it would do. */
RunPage.undoPanel = function (r, x) {
  if (!x.undo) return null;
  const u = x.undo_state;
  if (!u) {
    // The undo has not run. Say whether it still could, in terms of where the step and the run stand.
    const done = x.status === 'COMPLETED', live = inProgress(r);
    const [tag, text] = done && r.status === 'COMPLETED' ? ['Not needed', 'The run completed, so this step was kept.']
      : done && live ? ['Ready', `If the run fails or is cancelled, this step is reversed with a ${x.undo.type} action.`]
      : done ? ['Not undone', `The run stopped without undoing its steps, so this one is still in place.${can('operate') ? ' "Undo completed steps" reverses it.' : ''}`]
      : byHand(x) ? ['Check by hand', 'This undo needs what the step returns, which was lost when the step was cut off. Look at whether it took effect, and reverse it if it did.']
      : x.cut_off ? ['Not undone', `The step may have taken effect, and the run stopped without undoing it.${can('operate') ? ' "Undo completed steps" reverses it too.' : ''}`]
      : live ? ['Ready', `Once this step completes, a later failure or cancel reverses it with a ${x.undo.type} action.`]
      : ['Not needed', 'Only a step that completed, or was cut off while it ran, is undone; this one was neither.'];
    return h('div', { class: 'undo-box' },
      h('div', { class: 'undo-title' }, h('span', {}, undoGlyph(13), 'Undo'), h('span', { class: 'badge' }, tag)),
      h('p', { class: 'muted' }, text),
      Object.keys(x.undo.params || {}).length > 0 && [h('div', { class: 'section-label' }, 'What it would run'), jsonView(x.undo.params)]);
  }
  return h('div', { class: `undo-box u-${u.status}` },
    h('div', { class: 'undo-title' }, h('span', {}, undoGlyph(13), `Undo · ${u.order} of ${r.compensation.total}`), undoPill(u, r)),
    h('dl', { class: 'kv' },
      h('dt', {}, 'Type'), h('dd', {}, x.undo.type),
      h('dt', {}, 'Attempts'), h('dd', {}, `${u.attempts.length}${u.attempts.length > x.undo.max_attempts ? `, up to ${x.undo.max_attempts} each time it was resumed` : x.undo.max_attempts > 1 ? ` of up to ${x.undo.max_attempts}` : ''}`),
      x.undo.timeout_ms && [h('dt', {}, 'Time limit'), h('dd', {}, dur(x.undo.timeout_ms))],
      u.attempts.length > 0 && [h('dt', {}, 'Time'), h('dd', {}, dur(worked(u, r.now)))],
      u.status === 'RETRYING' && [h('dt', {}, 'Next try'), h('dd', {}, `in ${dur(Math.max(0, u.wake_at - r.now))}`)]),
    u.error && u.status !== 'COMPLETED' && [h('div', { class: 'section-label' }, u.status === 'RETRYING' ? 'Last error' : 'Error'), h('div', { class: 'err' }, u.error)],
    u.status === 'PENDING' && h('p', { class: 'muted' }, r.status === 'COMPENSATING' ? 'Its turn comes when the undos before it have finished.' : 'Not undone: an undo before it did not finish, so this step is still in place.'),
    u.attempts.length > 1 && [h('div', { class: 'section-label' }, 'Undo attempts'),
      h('div', { class: 'attempts' }, u.attempts.map((a) => h('div', { class: 'attempt' }, h('span', { class: 'n' }, `#${a.n}`), h('span', { class: 'm' }, a.error || (a.end ? 'succeeded' : 'in progress')), h('span', { class: 'muted' }, dur((a.end || r.now) - a.start)))))],
    u.resolved_params !== undefined && Object.keys(u.resolved_params || {}).length > 0 && labelled('Undo parameters, as this run filled them in', u.resolved_params, 'the undo parameters'),
    u.output !== undefined && labelled('What the undo returned', u.output, 'what the undo returned'));
};

// ---------------------------------------------------------------- workflows

const Workflows = {
  mount(main) {
    put(main,
      h('div', { class: 'page-head' }, h('div', {}, h('h1', {}, 'Workflows'), h('p', {}, 'A workflow is a set of steps and the order they depend on each other. Saving a change makes a new version; runs in progress keep theirs.')),
        can('admin') && h('a', { class: 'btn primary', href: '#/workflows/new' }, 'New workflow')),
      h('div', { class: 'wf-grid', id: 'wfs' }));
  },
  fail(e) { if (!$('#wfs').hasChildNodes()) $('#wfs').replaceChildren(h('div', { class: 'card empty', style: 'grid-column:1/-1' }, h('b', {}, 'The workflows could not be listed'), e.message)); },
  async update() {
    const d = await load('/workflows');
    $('#wfs').replaceChildren(...(d.workflows.length ? d.workflows.map((w) => h('a', { class: 'card wf-card', href: `#/workflows/${w.name}` },
      h('div', { style: 'display:flex;justify-content:space-between;align-items:center;gap:10px' }, h('h2', { style: 'font-size:15px' }, w.name), h('span', { class: 'badge' }, `v${w.version}`)),
      h('p', {}, w.description || 'No description.'),
      h('div', { class: 'chips' }, w.steps.slice(0, 7).map((x) => h('span', {}, x.id)), w.steps.length > 7 && h('span', {}, `+${w.steps.length - 7}`)),
      h('div', { class: 'foot' }, h('span', {}, h('b', {}, w.steps.length), w.steps.length === 1 ? ' step' : ' steps'), h('span', {}, h('b', {}, num(w.runs)), w.runs === 1 ? ' run' : ' runs'), w.compensation && h('span', { title: 'Steps that are undone if a run fails or is cancelled' }, h('b', {}, w.steps.filter(canUndo).length), ' with undo'), w.active > 0 && h('span', {}, h('span', { class: 'dot s-RUNNING', style: 'margin-right:6px' }), h('b', {}, w.active), ' active'))))
      : [h('div', { class: 'card empty', style: 'grid-column:1/-1' }, h('b', {}, 'No workflows yet'), can('admin') ? 'Create one to start running it.' : 'They appear here once someone with an admin key has saved one.')]));
  },
};

const WorkflowPage = {
  name: null, version: null, loaded: false,
  mount(main, params, name) {
    this.name = name; this.loaded = false;
    this.version = /^\d+$/.test(params.get('version') || '') ? Number(params.get('version')) : null;
    this.inputOf = params.get('input_of');
    main.replaceChildren(h('div', { class: 'crumbs' }, h('a', { href: '#/workflows' }, 'Workflows'), '/', h('span', {}, name)), h('div', { id: 'wf' }, h('div', { class: 'empty' }, 'Loading…')));
  },
  fail(e) { $('#wf').replaceChildren(h('div', { class: 'card' }, h('div', { class: 'empty' }, h('b', {}, 'This workflow is not available'), e.message))); },
  async update() {
    if (this.loaded) return;   // nothing here changes with runs; do not disturb the form
    const w = await load(`/workflows/${this.name}${this.version ? `?version=${this.version}` : ''}`);
    // The input of an earlier run can be started from again, as it was or changed first.
    const like = this.inputOf && await load(`/runs/${encodeURIComponent(this.inputOf)}`).catch((e) => { if (e.message === 'key needed' || e.message === 'left the page') throw e; toast(e.message, true); return null; });
    this.loaded = true;
    // An older version is shown to be read, or to be saved again as the newest; runs always start on the newest.
    const old = w.version !== w.latest_version;
    const pick = w.versions > 1 && h('select', { class: 'version-pick', 'aria-label': 'Version', onchange: (e) => { location.hash = `#/workflows/${w.name}${Number(e.target.value) === w.latest_version ? '' : `?version=${e.target.value}`}`; } },
      Array.from({ length: w.latest_version }, (_, i) => w.latest_version - i).map((v) => h('option', { value: v, selected: v === w.version }, `Version ${v}${v === w.latest_version ? ' (newest)' : ''}`)));
    const undoable = w.steps.filter(canUndo);
    const input = h('textarea', { rows: 7, spellcheck: 'false', 'aria-label': 'Input (JSON)' }, JSON.stringify(like ? like.input : w.example_input ?? {}, null, 2));
    const key = h('input', { type: 'text', placeholder: 'Optional, e.g. order-A1042' });
    const start = () => act(async () => {
      let parsed;
      try { parsed = input.value.trim() ? JSON.parse(input.value) : null; } catch { throw new Error('The input is not valid JSON.'); }
      const run = await api(`/workflows/${w.name}/runs`, { method: 'POST', body: { input: parsed, ...(key.value.trim() ? { key: key.value.trim() } : {}) } });
      if (!run.created) toast('A run with this key already exists; showing it.');
      location.hash = `#/runs/${run.id}`;
    });
    put($('#wf'),
      h('div', { class: 'page-head' }, h('div', {}, h('h1', {}, w.name, ' ', h('span', { class: 'badge', style: 'vertical-align:middle' }, `v${w.version}`)), h('p', {}, w.description || '')),
        h('div', { style: 'display:flex;gap:8px;flex-wrap:wrap' }, pick, h('a', { class: 'btn', href: `#/runs?workflow=${w.name}` }, 'See its runs'),
          can('admin') && h('a', { class: 'btn', href: `#/workflows/new?from=${w.name}${old ? `&version=${w.version}` : ''}` }, old ? `Bring back as version ${w.latest_version + 1}` : 'Edit as new version'),
          !old && can('admin') && h('button', { class: 'btn danger', type: 'button', onclick: () => ask({
            title: `Delete ${w.name}?`,
            body: h('p', {}, `No run of it can be started any more${w.versions > 1 ? `, and all ${w.versions} versions go` : ''}. Runs that have finished are kept, and can still be read, retried and undone. While a run of it is in progress it cannot be deleted.`),
            confirm: 'Delete workflow', danger: true,
            run: async () => { await api(`/workflows/${w.name}`, { method: 'DELETE' }); toast(`${w.name} deleted`); location.hash = '#/workflows'; } }) }, 'Delete…'))),
      old && h('div', { class: 'banner s-WAITING' }, h('b', {}, `This is version ${w.version}. `), `New runs start on version ${w.latest_version}; runs that began on this one finish on it. `, h('a', { class: 'inline', href: `#/workflows/${w.name}` }, 'See the newest')),
      h('div', { class: 'run-grid' },
        h('div', { class: 'stack' },
          h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Steps'), h('span', { class: 'sub' }, `${plural(w.steps.length, 'step')}, left to right${w.timeout_ms ? ` · a run may take ${dur(w.timeout_ms)}` : ''}`)), dag(w.steps),
            w.compensation && h('div', { class: 'undo-note' }, undoGlyph(14),
              h('span', {}, h('b', {}, `${undoable.length} of ${plural(w.steps.length, 'step')} can be undone. `), w.compensation === 'manual'
                ? 'A run that fails or is cancelled stops as it is; a person then retries it or asks for its completed steps to be undone.'
                : 'When a run fails for good or is cancelled, the ones that completed are undone, newest first.'))),
          h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Definition')), h('div', { class: 'card-body' }, fill(jsonView(w.definition), { style: 'max-height:520px' }, [])))),
        !old && can('operate') && h('div', { class: 'stack side' },
          h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Start a run')),
            h('div', { class: 'card-body', style: 'display:grid;gap:12px' },
              like && h('p', { class: 'hint', style: 'margin:0' }, 'Filled in with the input of ', h('a', { class: 'inline mono', href: `#/runs/${like.id}` }, like.id), like.key && `, which was started with the key ${like.key}. A new run needs a key of its own, or none`, '.'),
              h('label', { class: 'field' }, 'Input (JSON)', input),
              h('label', { class: 'field' }, 'Key - a second start with the same key returns the first run', key),
              h('button', { class: 'btn primary', type: 'button', onclick: start }, 'Start run'))))));
  },
};

const STARTER = {
  name: 'my-workflow',
  description: 'Describe what this workflow does.',
  example_input: { customer: 'Northwind', amount: 120 },
  steps: [
    { id: 'check', type: 'simulate', params: { latency_ms: [100, 400], output: { amount: '{{input.amount}}' } } },
    { id: 'approve', type: 'wait', needs: ['check'], when: 'input.amount > 100', params: { signal: 'approve', timeout_ms: 600000 } },
    { id: 'notify', type: 'http', needs: ['approve'], retry: { max_attempts: 3, backoff_ms: 1000 }, params: { method: 'POST', url: 'https://example.com/hooks/notify', body: { customer: '{{input.customer}}' } } },
  ],
};

const Editor = {
  mount(main, params) {
    const from = params.get('from'), fromVersion = /^\d+$/.test(params.get('version') || '') ? params.get('version') : null;
    const area = h('textarea', { rows: 22, spellcheck: 'false', 'aria-label': 'Workflow definition (JSON)' }, 'Loading…');
    const msg = h('div', {}), preview = h('div', {}), kept = h('div', {});
    // Kept for this tab until it is saved or discarded, so that a wrong click or a reload does not lose an hour's work.
    const draftKey = `baton-draft:${from || ''}:${fromVersion || ''}`, draft = sessionStorage.getItem(draftKey);
    const forget = () => { sessionStorage.removeItem(draftKey); kept.replaceChildren(); };
    area.addEventListener('input', () => sessionStorage.setItem(draftKey, area.value));
    const fresh = () => (from
      ? api(`/workflows/${from}${fromVersion ? `?version=${fromVersion}` : ''}`).then((w) => { area.value = JSON.stringify(w.definition, null, 2); check(); }).catch((e) => { area.value = ''; msg.replaceChildren(h('div', { class: 'err' }, e.message)); })
      : (area.value = JSON.stringify(STARTER, null, 2), check()));
    const parse = () => { try { return JSON.parse(area.value); } catch (e) { throw new Error(`This is not valid JSON: ${e.message}`); } };
    const check = async () => {
      try {
        const d = await api('/workflows/validate', { method: 'POST', body: parse() });
        msg.replaceChildren(h('div', { class: 'okmsg' }, `This workflow is valid: ${plural(d.workflow.steps.length, 'step')}.`));
        preview.replaceChildren(dag(d.workflow.steps));
        return true;
      } catch (e) { msg.replaceChildren(h('div', { class: 'err' }, e.message)); return false; }
    };
    const save = async () => {
      try {
        const w = await api('/workflows', { method: 'POST', body: parse() });
        forget();
        toast(`Saved ${w.name} as version ${w.version}`);
        location.hash = `#/workflows/${w.name}`;
      } catch (e) { msg.replaceChildren(h('div', { class: 'err' }, e.message)); }
    };
    put(main,
      h('div', { class: 'crumbs' }, h('a', { href: '#/workflows' }, 'Workflows'), '/', h('span', {}, from ? `New version of ${from}` : 'New')),
      h('div', { class: 'page-head' }, h('div', {}, h('h1', {}, from ? `Edit ${from}` : 'New workflow'), h('p', {}, 'Step types: http, sleep, wait (for a signal), map (one step for each item of a list), transform and simulate. A step reads earlier results with {{steps.ID.output.field}} and the run\'s input with {{input.field}}. {{secret.NAME}} in an http step is the server\'s BATON_SECRET_NAME, and is never stored. Give a step a "repeat" (until and max_times) to run it until what it returns is ready, or an "undo" (a type and params, like a step) to have it reversed if the run later fails or is cancelled.'))),
      fromVersion && h('div', { class: 'banner s-WAITING' }, h('b', {}, `This is version ${fromVersion}, as it was. `), 'Saving it makes it the newest version; the versions since are kept.'),
      kept,
      h('div', { class: 'stack' },
        h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Preview'), h('span', { class: 'sub' }, 'Updates when you check')), preview),
        h('section', { class: 'card' }, h('div', { class: 'card-body', style: 'display:grid;gap:12px' }, area,
          h('div', { style: 'display:flex;gap:8px' }, h('button', { class: 'btn', type: 'button', onclick: check }, 'Check'), h('button', { class: 'btn primary', type: 'button', onclick: save }, 'Save')), msg))));
    if (draft == null) { fresh(); return; }
    area.value = draft;
    put(kept, h('div', { class: 'banner s-WAITING' }, h('b', {}, 'Not saved yet. '), 'These are the changes you were making. ',
      h('button', { class: 'pick inline', type: 'button', onclick: () => { forget(); fresh(); } }, from ? 'Discard them' : 'Start again')));
    check();
  },
};

// ---------------------------------------------------------------- admin

const bytes = (n) => (n < 1024 ? `${n} bytes` : n < 1048576 ? `${(n / 1024).toFixed(1)} KB` : `${(n / 1048576).toFixed(n >= 104857600 ? 0 : 1)} MB`);
const plural = (n, one) => `${num(n)} ${one}${n === 1 ? '' : 's'}`;

/**
 * A dialog drawn in the page. With `confirm` it has a button that does `run`; an error from `run` is shown
 * in the dialog, which stays open. Without it the dialog only says something and closes.
 */
function ask({ title, body, confirm, danger, run, cancel }) {
  const msg = h('div', {});
  const ok = confirm && h('button', { class: `btn ${danger ? 'danger solid' : 'primary'}`, type: 'submit' }, confirm);
  const dlg = h('dialog', { class: 'modal', 'aria-labelledby': 'modal-title' });
  const no = h('button', { class: 'btn', type: 'button', onclick: () => dlg.close() }, cancel || (confirm ? 'Cancel' : 'Close'));
  dlg.append(h('form', { method: 'dialog', novalidate: '', onsubmit: async (e) => {
    e.preventDefault();
    if (!run) { dlg.close(); return; }
    ok.disabled = true;
    try { await run(); dlg.close(); refresh(0); }
    catch (err) {
      ok.disabled = false;
      if (err.message === 'key needed') { dlg.close(); return; }
      msg.replaceChildren(h('div', { class: 'err', role: 'alert' }, err.message));
      const field = dlg.querySelector('input');
      if (field) field.focus();
    }
  } }, h('h2', { id: 'modal-title' }, title), body, msg, h('div', { class: 'actions' }, no, ok)));
  dlg.addEventListener('close', () => dlg.remove());
  document.body.append(dlg);
  dlg.showModal();
  return dlg;
}

const Admin = {
  data: null, tick: null, bulkWf: '',
  mount(main) {
    this.data = null;
    const card = (title, sub, ...rest) => h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, title), sub), rest);
    clearInterval(this.tick);
    this.tick = setInterval(() => refresh(600), 2000);
    if (state.server !== 'primary') {
      main.replaceChildren(
        h('div', { class: 'page-head' }, h('div', {}, h('h1', {}, 'Admin'), h('p', {}, 'This server takes no changes. It can be made the primary, which does the work; the controls of the engine are on the primary.'))),
        h('div', { id: 'admin-note' }),
        h('div', { class: 'grid cols-2' },
          h('div', { class: 'stack' },
            card('This server', h('span', { id: 'standing-pill' }), h('div', { class: 'card-body', id: 'standing-body' }, h('div', { class: 'empty' }, 'Loading…'))),
            card('Audit trail', h('span', { class: 'sub', id: 'audit-count' }), h('div', { class: 'list audit', id: 'audit' }))),
          h('div', { class: 'stack' },
            card('Status', h('span', { class: 'sub', id: 'status-sub' }), h('div', { class: 'card-body', id: 'status' })),
            card('Journal and storage', h('span', { class: 'sub', id: 'storage-sub' }), h('div', { class: 'card-body' }, h('div', { id: 'storage' }))))));
      return;
    }
    main.replaceChildren(
      h('div', { class: 'page-head' }, h('div', {}, h('h1', {}, 'Admin'), h('p', {}, 'Controls that change how the engine behaves. Each change is written to the journal before it takes effect, so it is still in force after a restart, and each is listed in the audit trail.'))),
      h('div', { id: 'admin-note' }),
      h('div', { class: 'grid cols-2' },
        h('div', { class: 'stack' },
          card('Engine', h('span', { id: 'engine-pill' }), h('div', { class: 'card-body', id: 'engine-body' }, h('div', { class: 'empty' }, 'Loading…'))),
          card('Limits and workflows', h('span', { class: 'sub' }, 'Steps running at the same moment'), h('div', { class: 'list', id: 'limits' })),
          card('Bulk actions', h('span', { class: 'sub' }, 'Every run of one workflow that is in one state'),
            h('div', { class: 'card-body admin-form' },
              h('label', { class: 'field' }, 'Workflow', h('select', { id: 'bulk-wf', onchange: (e) => { this.bulkWf = e.target.value; this.drawBulk(); } })),
              h('div', { id: 'bulk-body' }))),
          card('Audit trail', h('span', { class: 'sub', id: 'audit-count' }), h('div', { class: 'list audit', id: 'audit' }))),
        h('div', { class: 'stack' },
          card('Status', h('span', { class: 'sub', id: 'status-sub' }), h('div', { class: 'card-body', id: 'status' })),
          card('Journal and storage', h('span', { class: 'sub', id: 'storage-sub' }),
            h('div', { class: 'card-body' },
              h('div', { id: 'storage' }),
              h('div', { class: 'section-label' }, 'Retention'),
              h('form', { class: 'inline-form', onsubmit: (e) => { e.preventDefault(); this.retention(); } },
                h('span', {}, 'Delete finished runs older than'),
                h('input', { type: 'number', id: 'ret-days', min: 0, max: 3650, value: '30', 'aria-label': 'Days' }),
                h('span', {}, 'days'),
                h('button', { class: 'btn', type: 'submit' }, 'Preview…')),
              h('p', { class: 'hint' }, 'You are shown how many runs that is before anything is deleted. 0 days means every finished run. Runs in progress are never deleted.'))),
          card('Access keys', h('span', { id: 'key-state' }),
            h('div', { class: 'list', id: 'keys' }),
            h('form', { class: 'card-body admin-form key-form', onsubmit: (e) => { e.preventDefault(); this.createKey(); } },
              h('label', { class: 'field' }, 'New key', h('input', { type: 'text', id: 'key-name', maxlength: 60, placeholder: 'Who or what will use it, e.g. deploy pipeline', autocomplete: 'off' })),
              h('label', { class: 'field' }, 'It may', h('select', { id: 'key-role' },
                h('option', { value: 'read' }, 'Read'), h('option', { value: 'operate' }, 'Operate'), h('option', { value: 'admin', selected: true }, 'Admin'))),
              h('button', { class: 'btn primary', type: 'submit' }, 'Create key')),
            h('p', { class: 'hint key-hint' }, 'Read sees workflows and runs. Operate also starts, signals, cancels, retries and undoes runs. Admin also changes workflows and uses this page.')))));
  },
  unmount() { clearInterval(this.tick); },
  fail(e) { const n = $('#admin-note'); if (n) n.replaceChildren(h('div', { class: 'err', style: 'margin-bottom:16px' }, e.unreachable ? e.message : `The engine could not answer: ${e.message}`)); },

  async update() {
    const d = await load('/admin');
    if (!$('#engine-body') !== (d.standing.role !== 'primary')) return;   // it has changed places just now, and the page is about to be drawn afresh
    if (d.standing.role !== 'primary') {
      put($('#admin-note'), d.storage.journal_error && journalBanner(d.storage.journal_error));
      this.drawStanding(d);
      this.drawAudit(d);
      this.drawStatus(d);
      this.drawStorage(d);
      return;
    }
    if (!this.data) $('#key-role').value = d.access.key_required ? 'read' : 'admin';   // the first key has to be an admin one; after it, the least is offered
    this.data = d;
    put($('#admin-note'), d.storage.journal_error && journalBanner(d.storage.journal_error));
    this.drawEngine(d);
    this.drawLimits(d);
    this.drawBulk();
    this.drawAudit(d);
    this.drawStatus(d);
    this.drawStorage(d);
    this.drawKeys(d);
  },

  drawStanding(d) {
    const t = d.standing, p = t.primary;
    const [word, look] = t.role === 'standby' ? (p.connected ? ['Following', 'COMPLETED'] : ['Not connected', 'FAILED']) : t.role === 'held' ? ['Waiting', 'WAITING'] : ['Superseded', 'CANCELLED'];
    $('#standing-pill').replaceChildren(pill(look, word));
    put($('#standing-body'),
      h('dl', { class: 'kv wide' },
        h('dt', {}, 'Role'), h('dd', {}, t.role === 'standby' ? 'Standby' : t.role === 'held' ? 'Primary, held until its standby calls' : 'Primary before, replaced since'),
        p && [h('dt', {}, 'Follows'), h('dd', { class: 'mono' }, p.url),
          h('dt', {}, 'Last heard'), h('dd', {}, p.heard_at ? ago(p.heard_at, d.now) : 'Not yet'),
          h('dt', {}, 'Has'), h('dd', {}, !p.heard_at ? 'Unknown' : p.behind ? `All but ${plural(p.behind, 'event')} of the primary` : p.connected ? 'Everything the primary has sent to disk' : 'Everything up to then; what came after is not known'),
          p.problem && [h('dt', {}, 'Problem'), h('dd', {}, p.problem)]],
        h('dt', {}, 'Era'), h('dd', {}, `${t.era}: ${t.era < 1 ? 'nothing has been copied yet' : t.role === 'superseded' ? 'the server that took over has begun a later one' : t.era === 1 ? 'no server has been promoted' : `${plural(t.era - 1, 'promotion')} so far`}`)),
      h('div', { class: 'ctl', style: 'margin-top:14px' },
        h('p', {}, t.role === 'standby' ? 'Promoting makes this server the primary. If the other one answers, it steps down first and nothing is lost.' : 'Promoting makes this server the primary again. Only do that if no other server is.'),
        h('button', { class: 'btn primary', type: 'button', 'data-focus': 'promote', onclick: () => this.promote(t) }, 'Promote…')));
  },

  promote(t) {
    const sure = h('input', { type: 'checkbox', id: 'other-stopped' });
    ask({
      title: 'Make this server the primary?',
      body: [
        h('p', {}, t.role === 'standby' ? 'The primary is asked to finish the steps it is running and step down, and this server carries on from there. If it cannot be reached, only you can know that it is stopped.'
          : 'This server cannot ask the other one. Make sure that it is stopped, or is not the primary.'),
        h('label', { class: 'check' }, sure, h('span', {}, 'The other server is stopped and will stay so, or is cut off from everything it calls. Two primaries would each do the same work.')),
        h('p', { class: 'hint' }, 'Whatever the other server recorded and had not sent is then missing here.')],
      confirm: 'Promote',
      run: async () => {
        const r = await api('/admin/promote', { method: 'POST', body: { other_stopped: sure.checked } });
        toast(`This server is now the primary, with ${plural(r.resumed_runs, 'run')} in progress`);
      } });
  },

  drawEngine(d) {
    const e = d.engine;
    $('#engine-pill').replaceChildren(pill(e.paused ? 'WAITING' : 'COMPLETED', e.paused ? 'Paused' : 'Running'));
    $('#engine-body').replaceChildren(h('div', { class: 'ctl' },
      h('p', {}, e.paused
        ? `Paused ${ago(e.paused_at, d.now)} by ${e.paused_by}. Nothing new starts: no step, retry or undo. Steps that were running finish, and new runs are accepted and wait.`
        : 'Steps start as soon as they are ready. Pausing lets the steps that are running finish and starts nothing new until you resume; runs are kept, not lost.'),
      e.paused
        ? h('button', { class: 'btn primary', type: 'button', 'data-focus': 'engine-toggle', onclick: () => act(() => api('/admin/engine/resume', { method: 'POST' }), 'Engine resumed') }, 'Resume engine')
        : h('button', { class: 'btn', type: 'button', 'data-focus': 'engine-toggle', onclick: () => ask({
          title: 'Pause the engine?',
          body: h('p', {}, `No step, retry or undo will start until someone resumes it, on every workflow. ${d.limits.running ? `${plural(d.limits.running, 'step')} running now will finish.` : 'No step is running right now.'} The pause survives a restart.`),
          confirm: 'Pause engine',
          run: async () => { await api('/admin/engine/pause', { method: 'POST' }); toast('Engine paused'); } }) }, 'Pause engine…')));
  },

  drawLimits(d) {
    const l = d.limits;
    const usage = (running, queued, max) => `${num(running)} running${queued ? ` · ${num(queued)} waiting for a slot` : ''} · ${max == null ? 'no limit of its own' : `limit ${num(max)}`}`;
    const meter = (running, max) => h('div', { class: `bar meter${max != null && running >= max ? ' full' : ''}`, title: max == null ? 'No limit' : `${running} of ${max}` }, h('i', { style: `width:${max == null ? 0 : Math.min(100, running / max * 100)}%` }));
    put($('#limits'),
      h('div', { class: 'row' },
        h('div', { class: 'grow' }, h('div', { class: 't' }, 'All workflows'), h('div', { class: 's' }, `${usage(l.running, l.queued, l.max_steps)}${l.overridden ? ` · started with ${num(l.default_max_steps)}` : ''}`)),
        meter(l.running, l.max_steps),
        h('div', { class: 'actions' }, h('button', { class: 'btn small', type: 'button', 'data-focus': 'limit-all', onclick: () => this.limit(null) }, 'Change limit'))),
      d.workflows.map((w) => h('div', { class: 'row' },
        h('div', { class: 'grow' },
          h('div', { class: 't' }, h('a', { href: `#/workflows/${w.name}` }, w.name), w.paused && h('span', { class: 'tag warn' }, 'Paused')),
          h('div', { class: 's', title: w.paused ? `Paused ${new Date(w.paused_at).toLocaleString()} by ${w.paused_by}` : null }, `${usage(w.running, w.queued, w.max_steps)} · ${plural(w.active_runs, 'run')} in progress${w.paused ? ' · new runs are refused' : ''}`)),
        meter(w.running, w.max_steps),
        h('div', { class: 'actions' },
          h('button', { class: 'btn small', type: 'button', 'data-focus': `limit-${w.name}`, onclick: () => this.limit(w) }, w.max_steps == null ? 'Set limit' : 'Change limit'),
          w.paused
            ? h('button', { class: 'btn small primary', type: 'button', 'data-focus': `pause-${w.name}`, onclick: () => act(() => api(`/admin/workflows/${encodeURIComponent(w.name)}/resume`, { method: 'POST' }), `${w.name} resumed`) }, 'Resume')
            : h('button', { class: 'btn small', type: 'button', 'data-focus': `pause-${w.name}`, onclick: () => ask({
              title: `Pause ${w.name}?`,
              body: h('p', {}, `New runs of ${w.name} will be refused with an error that says it is paused, until someone resumes it. ${w.active_runs ? `${plural(w.active_runs, 'run')} already in progress will carry on.` : ''} The pause survives a restart.`),
              confirm: 'Pause workflow',
              run: async () => { await api(`/admin/workflows/${encodeURIComponent(w.name)}/pause`, { method: 'POST' }); toast(`${w.name} paused`); } }) }, 'Pause…')))),
      !d.workflows.length && h('div', { class: 'empty' }, 'No workflows yet.'));
  },

  /** Asks for a new limit: for one workflow, or with none given for all of them together. */
  limit(w) {
    const l = this.data.limits, cur = w ? w.max_steps : l.max_steps;
    const input = h('input', { type: 'number', min: 1, max: 10000, value: cur == null ? '' : String(cur), placeholder: w ? 'No limit' : `${l.default_max_steps} (start-up value)`, 'aria-label': 'Most steps at once' });
    ask({
      title: w ? `Limit for ${w.name}` : 'Limit for all workflows',
      body: [
        h('p', {}, w ? `The most steps of ${w.name} that may run at the same moment. ${w.running} running now.` : `The most steps that may run at the same moment, across every workflow. ${l.running} running now.`),
        h('label', { class: 'field' }, 'Most steps at once', input),
        h('p', { class: 'hint' }, `It takes effect at once, with no restart. Lowering it stops nothing: steps already running finish, and the rest wait their turn. ${w ? 'Leave it empty for no limit of its own.' : `Leave it empty to go back to the ${l.default_max_steps} the engine was started with.`}`)],
      confirm: 'Save limit',
      run: async () => {
        const text = input.value.trim();
        let max = null;
        if (text !== '') {
          max = Number(text);
          if (!Number.isInteger(max) || max < 1 || max > 10000) throw new Error('Enter a whole number from 1 to 10,000, or leave it empty.');
        }
        await api('/admin/limits', { method: 'POST', body: w ? { workflow: w.name, max_steps: max } : { max_steps: max } });
        toast(max == null ? (w ? `Limit removed for ${w.name}` : `Limit back to ${l.default_max_steps}`) : `Limit set to ${max}${w ? ` for ${w.name}` : ''}`);
      } });
    input.focus();
    input.select();
  },

  drawBulk() {
    const d = this.data, sel = $('#bulk-wf');
    if (!d || !sel) return;
    const names = d.workflows.map((w) => w.name);
    if (!names.includes(this.bulkWf)) this.bulkWf = names[0] || '';
    if ([...sel.options].map((o) => o.value).join('\n') !== names.join('\n')) sel.replaceChildren(...names.map((n) => h('option', { value: n }, n)));
    if (sel.value !== this.bulkWf) sel.value = this.bulkWf;
    const w = d.workflows.find((x) => x.name === this.bulkWf);
    $('#bulk-body').replaceChildren(w
      ? h('div', { class: 'bulk' },
        h('div', { class: 'bulk-row' }, h('div', {}, h('b', {}, plural(w.failed_runs, 'failed run')), h('span', {}, 'Each continues from the step that failed; completed steps are not run again.')),
          h('button', { class: 'btn', type: 'button', 'data-focus': 'bulk-retry', onclick: () => this.bulk('retry_failed') }, 'Retry failed…')),
        h('div', { class: 'bulk-row' }, h('div', {}, h('b', {}, plural(w.waiting_runs, 'waiting run')), h('span', {}, 'Runs held up by a signal that has not come. Cancelling undoes their completed steps if the workflow undoes automatically.')),
          h('button', { class: 'btn danger', type: 'button', 'data-focus': 'bulk-cancel', onclick: () => this.bulk('cancel_waiting') }, 'Cancel waiting…')))
      : h('div', { class: 'muted' }, 'Save a workflow first.'));
  },

  /** Counts what the action would touch, shows the count, and only acts when that is confirmed. */
  async bulk(action) {
    const wf = this.bulkWf, retry = action === 'retry_failed';
    let n;
    try { n = (await api(`/admin/bulk?action=${action}&workflow=${encodeURIComponent(wf)}`)).count; }
    catch (e) { if (e.message !== 'key needed') toast(e.message, true); return; }
    if (!n) { ask({ title: retry ? 'No failed runs' : 'No waiting runs', body: h('p', {}, `No run of ${wf} is ${retry ? 'failed' : 'waiting for a signal'} right now, so there is nothing to do.`) }); return; }
    ask({
      title: retry ? `Retry ${plural(n, 'failed run')}?` : `Cancel ${plural(n, 'waiting run')}?`,
      body: h('p', {}, retry
        ? `${plural(n, 'run')} of ${wf} failed and will each be continued from the step that failed.`
        : `${plural(n, 'run')} of ${wf} ${n === 1 ? 'is' : 'are'} waiting for a signal and will be cancelled. A cancelled run cannot be continued.`),
      confirm: retry ? `Retry ${plural(n, 'run')}` : `Cancel ${plural(n, 'run')}`, danger: !retry, cancel: retry ? 'Cancel' : n === 1 ? 'Keep it' : 'Keep them',
      run: async () => {
        const r = await api('/admin/bulk', { method: 'POST', body: { action, workflow: wf } });
        toast(`${retry ? 'Retried' : 'Cancelled'} ${plural(r.affected, 'run')} of ${wf}`);
      } });
  },

  drawAudit(d) {
    $('#audit-count').textContent = d.audit_total ? `${plural(d.audit_total, 'action')}, newest first` : '';
    put($('#audit'), (d.audit.length ? d.audit.map((a) => h('div', { class: 'row' },
      h('span', { class: `dot ${/pause|forget|promote|revoke|purge|cancel|delete/.test(a.action) ? 's-WAITING' : 's-RUNNING'}` }),
      h('div', { class: 'grow' }, h('div', { class: 't', title: a.text }, a.text), h('div', { class: 's' }, `by ${a.by}`)),
      h('span', { class: 'when', title: new Date(a.ts).toLocaleString() }, ago(a.ts, d.now))))
      : [h('div', { class: 'empty' }, h('b', {}, 'Nothing yet'), 'Every change made on this page is listed here, with who made it.')]),
      d.audit_total > d.audit.length && h('div', { class: 'row muted' }, `Showing the newest ${d.audit.length}. GET /api/admin/audit?limit= returns more.`));
  },

  drawStatus(d) {
    const s = d.status, r = d.recovery;
    $('#status-sub').textContent = s.demo ? 'Sample data is on' : '';
    const found = `${plural(r.workflows, 'workflow')} and ${plural(r.runs, 'run')} in the journal`
      + (r.resumed_runs ? `; resumed ${r.resumed_runs} in progress${r.restarted_steps ? `, restarting ${plural(r.restarted_steps, 'step')} that had been cut off` : ''}` : '; nothing was in progress')
      + (r.damaged_file ? `; a record was damaged, and the ${bytes(r.dropped_bytes)} from it on were set aside in ${r.damaged_file}` : r.dropped_bytes ? `; dropped ${bytes(r.dropped_bytes)} of an unfinished write` : '')
      + (r.paused ? '; the engine was paused, and stayed paused' : '');
    put($('#status'), h('dl', { class: 'kv wide' },
      h('dt', {}, 'Version'), h('dd', {}, `Baton ${s.version}`),
      h('dt', {}, 'Up for'), h('dd', {}, `${dur(s.uptime_ms)}, since ${new Date(s.started_at).toLocaleString()}`),
      h('dt', {}, 'Java'), h('dd', {}, `${s.java_version}${s.java_vendor ? ` (${s.java_vendor})` : ''}`),
      h('dt', {}, 'Machine'), h('dd', {}, `${s.os}, ${plural(s.processors, 'processor')}, process ${s.pid}`),
      h('dt', {}, 'Worker threads'), h('dd', {}, `${num(s.step_threads)} in use of up to ${num(s.step_threads_max)} running at once. Each step has a virtual thread of its own; the process has ${num(s.jvm_threads)} ordinary threads.`),
      h('dt', {}, 'Memory'), h('dd', {}, `${bytes(s.heap_used_bytes)} in use of at most ${bytes(s.heap_max_bytes)}`),
      h('dt', {}, 'Last start found'), h('dd', {}, found),
      d.standing.standby ? [h('dt', {}, 'Standby'), h('dd', {}, this.standbyText(d))] : [],
      d.standing.other_not_told ? [h('dt', {}, 'Old primary'), h('dd', {}, `Has not been told yet that this server took its place: ${d.standing.other_not_told}`)] : []));
  },

  /** How the standby is, as its primary sees it, and a way to let go of one that will not come back. */
  standbyText(d) {
    const b = d.standing.standby;
    return [b.connected ? (b.behind ? `Connected, ${plural(b.behind, 'event')} behind` : 'Connected, and has everything') : b.heard_at ? `Last heard ${ago(b.heard_at, d.now)}; it lacks what was recorded since` : 'Has not called since this server started',
      !b.connected && can('admin') && [' · ', h('button', { class: 'pick inline', type: 'button', 'data-focus': 'forget-standby', onclick: () => ask({
        title: 'Let go of the standby?',
        body: h('p', {}, 'Do this only if it is gone for good and was never promoted. Another standby can then join, and this server no longer waits for the old one when it starts.'),
        confirm: 'Let go', danger: true,
        run: async () => { await api('/admin/standby', { method: 'DELETE' }); toast('The standby was let go'); } }) }, 'Let go…')]];
  },

  drawStorage(d) {
    const st = d.storage;
    $('#storage-sub').textContent = st.on_disk ? '' : 'In memory: nothing is written';
    put($('#storage'),
      h('dl', { class: 'kv wide' },
        h('dt', {}, 'Journal size'), h('dd', {}, st.on_disk ? bytes(st.journal_bytes) : 'No file'),
        h('dt', {}, 'Events'), h('dd', {}, `${num(st.events)} remembered${st.forgotten_events ? `, and ${num(st.forgotten_events)} from forgotten runs still in the file` : ''}`),
        h('dt', {}, 'Oldest record'), h('dd', {}, st.oldest_ts ? `${new Date(st.oldest_ts).toLocaleString()} (${ago(st.oldest_ts, d.now)})` : 'None yet'),
        h('dt', {}, 'Runs'), h('dd', {}, `${num(st.runs)} remembered, ${num(st.finished_runs)} of them finished. The last ${num(st.retained_runs_limit)} finished runs are kept.`),
        st.on_disk && [h('dt', {}, 'File'), h('dd', { class: 'mono' }, st.path)]),
      can('admin') && h('div', { class: 'ctl', style: 'margin-top:14px' },
        h('p', {}, 'Compacting rewrites the journal without the events of runs that have been forgotten. It happens by itself when they are more than half the file.'),
        h('button', { class: 'btn', type: 'button', 'data-focus': 'compact', disabled: !st.on_disk, onclick: () => act(async () => {
          const r = await api('/admin/compact', { method: 'POST' });
          toast(`Journal compacted: ${bytes(r.before_bytes)} to ${bytes(r.after_bytes)}`);
        }) }, 'Compact now')));
  },

  async retention() {
    const text = $('#ret-days').value.trim(), days = Number(text);
    if (text === '' || !Number.isInteger(days) || days < 0 || days > 3650) { toast('Enter a whole number of days from 0 to 3650.', true); return; }
    let p;
    try { p = await api(`/admin/retention?days=${days}`); }
    catch (e) { if (e.message !== 'key needed') toast(e.message, true); return; }
    if (!p.count) { ask({ title: 'Nothing to delete', body: h('p', {}, `None of the ${plural(p.finished, 'finished run')} ${days === 0 ? 'is left' : `ended more than ${plural(days, 'day')} ago`}.`) }); return; }
    ask({
      title: `Delete ${plural(p.count, 'run')}?`,
      body: h('p', {}, `${days === 0 ? (p.count === 1 ? 'The one finished run' : `All ${num(p.count)} finished runs`) : `${num(p.count)} of the ${plural(p.finished, 'finished run')} ended more than ${plural(days, 'day')} ago and`} will be deleted, with ${p.count === 1 ? 'its' : 'their'} steps, outputs and history. This cannot be undone. Runs in progress, and runs that finish from now on, are not touched.`),
      confirm: `Delete ${plural(p.count, 'run')}`, danger: true,
      run: async () => { const r = await api('/admin/retention', { method: 'POST', body: { days, before: p.before } }); toast(`Deleted ${plural(r.deleted, 'finished run')}`); } });
  },

  drawKeys(d) {
    const a = d.access;
    $('#key-state').replaceChildren(h('span', { class: `badge${a.key_required ? ' accent' : ''}` }, a.key_required ? 'Key required' : 'Open'));
    $('#keys').replaceChildren(...(d.keys.length ? d.keys.map((k) => h('div', { class: 'row' },
      h('div', { class: 'grow' }, h('div', { class: 't' }, k.name, h('span', { class: 'tag' }, k.role === 'read' ? 'Read' : k.role === 'operate' ? 'Operate' : 'Admin'), a.you === k.name && h('span', { class: 'tag' }, 'This console')),
        h('div', { class: 's' }, h('span', { class: 'mono' }, `${k.prefix}…`), ` · made ${ago(k.created_at, d.now)} by ${k.created_by}`)),
      h('div', { class: 'actions' }, h('button', { class: 'btn small danger', type: 'button', 'data-focus': `revoke-${k.id}`, onclick: () => this.revoke(k) }, 'Revoke…'))))
      : [h('div', { class: 'empty small' }, h('b', {}, a.start_up_key ? 'No access keys' : 'The API is open'),
        a.start_up_key ? 'The API asks for the key the server was started with. Keys made here work beside it, one for each person or system.'
          : 'Anyone who can reach this address can use the API and this console. Create a key and every call will need one.')]));
  },

  async createKey() {
    const input = $('#key-name'), name = input.value.trim(), role = $('#key-role').value, d = this.data;
    if (!name) { toast('Give the key a name first: who or what will use it.', true); input.focus(); return; }
    let made;
    try { made = await api('/admin/keys', { method: 'POST', body: { name, role } }); }
    catch (e) { if (e.message !== 'key needed') toast(e.message, true); return; }
    input.value = '';
    $('#key-role').value = 'read';
    // The first key closes the API, this console included, so the console starts using it straight away.
    const first = d && !d.access.key_required;
    if (first) { state.key = made.key; sessionStorage.setItem('baton-key', made.key); }
    const copy = h('button', { class: 'btn small', type: 'button', onclick: async () => {
      try { await navigator.clipboard.writeText(made.key); copy.textContent = 'Copied'; } catch { copy.textContent = 'Select it and copy'; }
    } }, 'Copy');
    ask({
      title: `${made.role === 'read' ? 'Read key' : made.role === 'operate' ? 'Operate key' : 'Admin key'} for ${made.name}`,
      body: [
        h('p', {}, 'Copy it now. It is not stored anywhere and cannot be shown again; only its fingerprint is kept.'),
        h('div', { class: 'secret' }, h('code', { id: 'new-key' }, made.key), copy),
        h('p', { class: 'hint' }, `Send it as "Authorization: Bearer ${made.prefix}…".${first ? ' From now on every call to the API needs a key. This console has signed in with this one for this tab.' : ''}`)],
      cancel: 'Done' });
    refresh(0);
  },

  revoke(k) {
    const d = this.data, last = d.keys.length === 1, mine = d.access.you === k.name;
    ask({
      title: `Revoke ${k.name}?`,
      body: h('p', {}, `Anything using this key is refused from the next call on. This cannot be undone; make a new key instead.${mine && !last ? ' This console is signed in with it, so you will be asked for another key.' : ''}${last ? (d.access.start_up_key ? ' It is the last access key; the key the server was started with still works.' : ' It is the last key, so the API will be open to anyone who can reach it.') : ''}`),
      confirm: 'Revoke key', danger: true,
      run: async () => { await api(`/admin/keys/${encodeURIComponent(k.id)}`, { method: 'DELETE' }); toast(`${k.name} revoked`); } });
  },
};

// ---------------------------------------------------------------- shell

/** In place of a page that this console's key may not open. */
const Refused = {
  mount(main) {
    main.replaceChildren(h('div', { class: 'card' }, h('div', { class: 'empty' }, h('b', {}, 'This page needs an admin key'),
      `The key this console is signed in with has the role ${state.role}.`,
      h('div', { style: 'margin-top:14px' }, h('button', { class: 'btn', type: 'button', onclick: () => showGate(false) }, 'Use another key')))));
  },
};

/** In place of the editor on a server that takes no changes. */
const NotHere = {
  mount(main) {
    main.replaceChildren(h('div', { class: 'card' }, h('div', { class: 'empty' }, h('b', {}, 'Workflows cannot be saved here'), 'Only the primary takes changes. This server is not the primary.')));
  },
};

function showGate(wrong) {
  if (state.page && state.page.unmount) state.page.unmount();
  state.page = null;
  state.visit++;
  const input = h('input', { type: 'password', placeholder: 'Key', autocomplete: 'off', 'aria-label': 'Key' });
  const go = async (e) => { e.preventDefault(); state.key = input.value; sessionStorage.setItem('baton-key', state.key); await enter(); };
  $('#main').replaceChildren(h('form', { class: 'card gate', onsubmit: go },
    h('h1', {}, 'This engine needs a key'), h('p', { class: 'muted', style: 'margin:0' }, 'Enter an access key made on the Admin page, or the value the server was started with (--key). It is kept for this browser tab only.'),
    wrong && state.key ? h('div', { class: 'err' }, 'That key was not accepted.') : null, input, h('button', { class: 'btn primary', type: 'submit' }, 'Continue')));
  input.focus();
}

/** Opens the page in the address as far as this console's key allows; asks for a key if it is not accepted. */
async function enter() {
  try { await learnRole(); } catch (e) { if (e.message === 'key needed') return; }
  route();
}

function route() {
  const [path, query] = (location.hash.replace(/^#\/?/, '') || 'overview').split('?');
  const parts = path.split('/').filter(Boolean).map((p) => { try { return decodeURIComponent(p); } catch { return p; } });
  const params = new URLSearchParams(query || '');
  let page = Overview, arg;
  if (parts[0] === 'runs') { page = parts[1] ? RunPage : Runs; arg = parts[1]; }
  else if (parts[0] === 'workflows') { page = parts[1] === 'new' ? Editor : parts[1] ? WorkflowPage : Workflows; arg = parts[1]; }
  else if (parts[0] === 'admin') page = Admin;
  if ((page === Admin || page === Editor) && !may('admin')) page = Refused;
  if (page === Editor && !can('admin')) page = NotHere;
  if (state.page && state.page.unmount) state.page.unmount();
  document.querySelectorAll('#nav a').forEach((a) => {
    const on = a.dataset.r === (parts[0] || 'overview');
    a.classList.toggle('on', on);
    if (on) a.setAttribute('aria-current', 'page'); else a.removeAttribute('aria-current');
  });
  document.title = `${parts[0] === 'runs' ? (arg || 'Runs') : parts[0] === 'workflows' ? (arg && arg !== 'new' ? arg : 'Workflows') : parts[0] === 'admin' ? 'Admin' : 'Overview'} · Baton`;
  if (tipEl) tipEl.hidden = true;
  state.page = page;
  state.visit++;
  page.mount($('#main'), params, arg);
  window.scrollTo(0, 0);
  refresh(0);
}

$('#theme').addEventListener('click', () => {
  const next = document.documentElement.dataset.theme === 'light' ? 'dark' : 'light';
  document.documentElement.dataset.theme = next;
  localStorage.setItem('baton-theme', next);
});
// The link that was followed is gone or behind the reader, so the keyboard goes where the new page begins.
window.addEventListener('hashchange', () => { route(); $('#main').focus({ preventScroll: true }); });
$('#skip').addEventListener('click', (e) => { e.preventDefault(); $('#main').focus(); });
// The stream speaks only when something changes, and the clock goes on without it.
setInterval(() => refresh(600), 30_000);
document.addEventListener('visibilitychange', () => { if (!document.hidden) refresh(0); });

(async function boot() {
  try {
    state.meta = await (await fetch('/api/meta')).json();
    $('#demo-badge').hidden = !state.meta.demo;
  } catch { /* the stream below keeps trying */ }
  if (state.meta && state.meta.needs_key && !state.key) showGate(false); else await enter();
  listen();
})();
