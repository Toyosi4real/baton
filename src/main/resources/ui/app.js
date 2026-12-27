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

function dur(ms) {
  if (ms == null || ms < 0) return '-';
  if (ms < 1000) return `${Math.round(ms)} ms`;
  if (ms < 60_000) return `${(ms / 1000).toFixed(ms < 10_000 ? 1 : 0)} s`;
  if (ms < 3_600_000) return `${Math.floor(ms / 60_000)}m ${String(Math.floor(ms % 60_000 / 1000)).padStart(2, '0')}s`;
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
const WORDS = { RUNNING: 'Running', WAITING: 'Waiting', RETRYING: 'Retrying', COMPLETED: 'Completed', FAILED: 'Failed', CANCELLED: 'Cancelled', PENDING: 'Not started', SKIPPED: 'Skipped' };
const pill = (status, text) => h('span', { class: `pill s-${status}` }, text || WORDS[status] || status);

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

function toast(message, bad) {
  const t = h('div', { class: `toast${bad ? ' bad' : ''}` }, message);
  $('#toasts').append(t);
  setTimeout(() => t.remove(), bad ? 6000 : 3200);
}

let tipEl;
function tip(target, build) {
  target.addEventListener('mousemove', (e) => {
    if (!tipEl) { tipEl = h('div', { class: 'tip' }); document.body.append(tipEl); }
    tipEl.replaceChildren(...build());
    tipEl.hidden = false;
    const w = tipEl.offsetWidth;
    tipEl.style.left = `${Math.min(window.innerWidth - w - 8, Math.max(8, e.clientX - w / 2))}px`;
    tipEl.style.top = `${e.clientY - tipEl.offsetHeight - 12}px`;
  });
  target.addEventListener('mouseleave', () => { if (tipEl) tipEl.hidden = true; });
}

// ---------------------------------------------------------------- talking to the engine

const state = { key: sessionStorage.getItem('baton-key') || '', meta: null, page: null, selected: null, drafts: {} };

async function api(path, opts = {}) {
  const headers = { ...(opts.body ? { 'Content-Type': 'application/json' } : {}) };
  if (state.key) headers.Authorization = `Bearer ${state.key}`;
  const res = await fetch(`/api${path}`, { method: opts.method || 'GET', headers, body: opts.body ? JSON.stringify(opts.body) : undefined, signal: opts.signal });
  if (res.status === 401) { showGate(true); throw new Error('key needed'); }
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `the engine answered ${res.status}`);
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
    try {
      const res = await fetch('/api/events', { headers: state.key ? { Authorization: `Bearer ${state.key}` } : {} });
      if (!res.ok || !res.body) throw new Error('no stream');
      setLive(true);
      const reader = res.body.getReader();
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        if (new TextDecoder().decode(value).includes('data:')) refresh(600);
      }
    } catch { /* fall through to retry */ }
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

let refreshTimer = null, refreshing = false, again = false;
function refresh(delay) {
  if (refreshTimer) { if (delay > 0) return; clearTimeout(refreshTimer); }
  refreshTimer = setTimeout(async () => {
    refreshTimer = null;
    if (pressing) { refresh(150); return; }
    if (refreshing) { again = true; return; }
    refreshing = true;
    const focused = document.activeElement, key = focusKey(focused);
    try { if (state.page && state.page.update && !document.hidden) await state.page.update(); }
    catch (e) { if (e.message !== 'key needed' && state.page && state.page.fail) state.page.fail(e); }
    if (key && !focused.isConnected && document.activeElement === document.body) {
      const same = $('#main').querySelector(key);
      if (same) same.focus({ preventScroll: true });
    }
    refreshing = false;
    if (again) { again = false; refresh(600); }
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
  for (const x of steps) {
    const p = pos.get(x.id);
    const label = x.id.length > 19 ? `${x.id.slice(0, 18)}…` : x.id;
    const sub = x.status ? `${x.type} · ${(WORDS[x.status] || x.status).toLowerCase()}` : `${x.type}${x.when ? ' · conditional' : ''}${x.max_attempts > 1 ? ` · ${x.max_attempts} tries` : ''}`;
    const g = s('g', { class: `node${x.status ? ` s-${x.status}` : ''}${opts.selected === x.id ? ' sel' : ''}`, transform: `translate(${p.x} ${p.y})`, tabindex: opts.onSelect ? 0 : null, role: opts.onSelect ? 'button' : null },
      s('title', {}, `${x.id}${x.when ? `\nwhen ${x.when}` : ''}`),
      s('rect', { width: W, height: H, rx: 10 }),
      s('circle', { cx: 14, cy: H / 2, r: 4 }),
      s('text', { x: 26, y: 18 }, label),
      s('text', { x: 26, y: 32, class: 'sub' }, sub));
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
  async update() {
    const d = await api('/stats');
    const t = d.totals, finished = t.completed + t.failed;
    const tile = (k, v, unit, status) => h('div', { class: 'tile' }, h('div', { class: 'k' }, status && h('span', { class: `dot s-${status}` }), k), h('div', { class: 'v' }, v, unit && h('small', {}, unit)));
    $('#tiles').replaceChildren(
      tile('Running now', num(t.running), null, 'RUNNING'),
      tile('Waiting on a person', num(d.waiting.length), null, 'WAITING'),
      tile('Completed', num(t.completed), null, 'COMPLETED'),
      tile('Failed', num(t.failed), null, 'FAILED'),
      tile('Success rate', finished ? (t.completed / finished * 100).toFixed(1) : '-', finished ? '%' : null),
      tile('Typical duration', ...(t.completed ? dur(t.p50_ms).split(' ') : ['-'])));

    const sc = d.series.completed, sf = d.series.failed, max = Math.max(1, ...sc.map((c, i) => c + sf[i]));
    const chart = h('div', { class: 'chart' });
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
        return h('tr', { class: 'link', onclick: () => { location.hash = `#/workflows/${w.name}`; } },
          h('td', {}, h('b', {}, w.name)), h('td', { class: 'num' }, num(w.runs)), h('td', { class: 'num hide-s' }, num(w.active)),
          h('td', {}, rate == null ? h('span', { class: 'muted' }, 'no runs yet') : h('div', { style: 'display:flex;align-items:center;gap:10px' }, h('div', { class: 'bar', style: 'flex:1' }, h('i', { style: `width:${rate}%` })), h('span', { class: 'mono' }, `${rate.toFixed(0)}%`))),
          h('td', { class: 'num hide-s' }, w.completed ? dur(w.p50_ms) : '-'), h('td', { class: 'num hide-s' }, w.completed ? dur(w.p95_ms) : '-'));
      }))));

    $('#wait-count').textContent = d.waiting.length ? `${d.waiting.length} open` : '';
    $('#waiting').replaceChildren(...(d.waiting.length ? d.waiting.slice(0, 6).map((w) => h('div', { class: 'row' },
      h('a', { class: 'grow', href: `#/runs/${w.run}` }, h('div', { class: 't' }, `${w.workflow} · ${w.step}`), h('div', { class: 's' }, `${inputSummary(w.input) || w.run} · waiting ${dur(d.now - w.since)}`)),
      h('div', { class: 'actions' }, w.signal === 'approve'
        ? [h('button', { class: 'btn small primary', type: 'button', onclick: () => act(() => api(`/runs/${w.run}/signal`, { method: 'POST', body: { name: 'approve', payload: { approved: true, by: 'console' } } }), 'Approved') }, 'Approve'),
           h('button', { class: 'btn small', type: 'button', onclick: () => act(() => api(`/runs/${w.run}/signal`, { method: 'POST', body: { name: 'approve', payload: { approved: false, by: 'console' } } }), 'Rejected') }, 'Reject')]
        : h('a', { class: 'btn small', href: `#/runs/${w.run}` }, `Send '${w.signal}'`))))
      : [h('div', { class: 'empty' }, h('b', {}, 'Nothing is waiting'), 'Runs that pause for approval appear here.')]));

    $('#failures').replaceChildren(...(d.recent_failures.length ? d.recent_failures.slice(0, 5).map((r) => h('div', { class: 'row' },
      h('a', { class: 'grow', href: `#/runs/${r.id}` }, h('div', { class: 't' }, r.workflow), h('div', { class: 's', title: r.error }, `${r.error || 'failed'} · ${ago(r.ended_at, d.now)}`)),
      h('div', { class: 'actions' }, h('button', { class: 'btn small', type: 'button', onclick: () => act(() => api(`/runs/${r.id}/retry`, { method: 'POST' }), 'Retrying from the failed step') }, 'Retry'))))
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
  filter: { status: '', workflow: '', q: '' },
  mount(main, params) {
    if (params.get('workflow')) this.filter.workflow = params.get('workflow');
    if (params.get('status')) this.filter.status = params.get('status').toUpperCase();
    const f = this.filter;
    main.replaceChildren(
      h('div', { class: 'page-head' }, h('div', {}, h('h1', {}, 'Runs'), h('p', {}, 'Every run the engine remembers, newest first.'))),
      h('div', { class: 'toolbar' },
        h('div', { class: 'tabs', id: 'status-tabs', role: 'tablist' }),
        h('select', { id: 'wf-filter', 'aria-label': 'Workflow', onchange: (e) => { f.workflow = e.target.value; refresh(0); } }, h('option', { value: '' }, 'All workflows')),
        h('input', { class: 'search', type: 'search', placeholder: 'Search id, key or input', 'aria-label': 'Search runs', value: f.q, oninput: (e) => { f.q = e.target.value; refresh(0); } })),
      h('section', { class: 'card' }, h('div', { class: 'table-wrap', id: 'runs-table' })),
      h('div', { class: 'foot-note', id: 'runs-foot' }));
    api('/workflows').then((d) => {
      const sel = $('#wf-filter');
      if (!sel) return;
      d.workflows.forEach((w) => sel.append(h('option', { value: w.name, selected: w.name === f.workflow }, w.name)));
    }).catch(() => {});
  },
  async update() {
    const f = this.filter;
    const q = new URLSearchParams({ limit: '100' });
    if (f.status) q.set('status', f.status);
    if (f.workflow) q.set('workflow', f.workflow);
    if (f.q.trim()) q.set('q', f.q.trim());
    const d = await api(`/runs?${q}`);
    const c = d.counts;
    const tabs = [['', 'All', c.RUNNING + c.COMPLETED + c.FAILED + c.CANCELLED], ['RUNNING', 'Running', c.RUNNING], ['WAITING', 'Waiting', c.WAITING], ['COMPLETED', 'Completed', c.COMPLETED], ['FAILED', 'Failed', c.FAILED], ['CANCELLED', 'Cancelled', c.CANCELLED]];
    $('#status-tabs').replaceChildren(...tabs.map(([v, label, n]) => h('button', { type: 'button', role: 'tab', 'data-focus': `tab-${v || 'all'}`, 'aria-selected': f.status === v, class: f.status === v ? 'on' : '', onclick: () => { f.status = v; refresh(0); } }, label, h('b', {}, num(n)))));
    if (!d.runs.length) {
      $('#runs-table').replaceChildren(h('div', { class: 'empty' }, h('b', {}, d.total ? 'No runs match' : 'No runs yet'), d.total ? 'Try another status or clear the search.' : 'Start one from a workflow\'s page.'));
    } else {
      $('#runs-table').replaceChildren(h('table', {},
        h('thead', {}, h('tr', {}, h('th', {}, 'Status'), h('th', {}, 'Run'), h('th', {}, 'Workflow'), h('th', { class: 'hide-s' }, 'Steps'), h('th', { class: 'hide-s' }, 'Now'), h('th', { class: 'num hide-s' }, 'Started'), h('th', { class: 'num' }, 'Duration'))),
        h('tbody', {}, d.runs.map((r) => h('tr', { class: 'link', onclick: () => { location.hash = `#/runs/${r.id}`; } },
          h('td', {}, pill(shown(r))),
          h('td', { class: 'mono' }, h('a', { href: `#/runs/${r.id}` }, r.id)),
          h('td', {}, r.workflow, h('span', { class: 'muted' }, ` v${r.version}`)),
          h('td', { class: 'hide-s' }, h('div', { class: 'segs', title: `${r.steps_done} of ${r.steps_total} steps done` }, r.progress.map((p) => h('i', { class: `s-${p}` })))),
          h('td', { class: 'hide-s dim' }, r.status === 'RUNNING' ? r.active.join(', ') || '-' : r.status === 'FAILED' ? h('span', { title: r.error }, (r.error || '').replace(/^step '([^']+)' failed: /, '$1: ').slice(0, 44)) : '-'),
          h('td', { class: 'num hide-s muted' }, ago(r.started_at, d.now)),
          h('td', { class: 'num mono' }, dur(r.duration_ms)))))));
    }
    $('#runs-foot').replaceChildren(h('span', {}, d.matched > d.runs.length ? `Showing the newest ${d.runs.length} of ${num(d.matched)} matching runs` : `${num(d.matched)} ${d.matched === 1 ? 'run' : 'runs'}`));
  },
};

// ---------------------------------------------------------------- one run

const EVENT_TEXT = {
  run_started: () => ['Run started', 'RUNNING'],
  step_started: (e) => [`${e.step} started${e.attempt > 1 ? ` (attempt ${e.attempt})` : ''}`, 'RUNNING'],
  step_waiting: (e) => [e.kind === 'timer' ? `${e.step} is sleeping until ${new Date(e.until).toLocaleTimeString()}` : `${e.step} is waiting for the '${e.signal}' signal`, 'WAITING'],
  step_completed: (e) => [`${e.step} completed`, 'COMPLETED'],
  step_failed: (e) => [`${e.step} ${e.interrupted ? 'was interrupted' : 'failed'}: ${e.error}${e.retry_at ? e.interrupted ? ' - running it again' : ` - trying again in ${dur(e.retry_at - e.ts)}` : ''}`, e.retry_at ? 'RETRYING' : 'FAILED'],
  step_skipped: (e) => [`${e.step} skipped - ${e.reason}`, 'SKIPPED'],
  signal: (e) => [`Signal '${e.name}' received`, 'WAITING'],
  run_finished: (e) => [`Run ${e.status.toLowerCase()}${e.error ? `: ${e.error}` : ''}`, e.status],
  run_retried: () => ['Run retried from the failed step', 'RUNNING'],
};

const RunPage = {
  id: null, data: null, tick: null,
  mount(main, params, id) {
    this.id = id; this.data = null; this.sig = null; this.form = null;
    state.selected = null;
    main.replaceChildren(h('div', { class: 'crumbs' }, h('a', { href: '#/runs' }, 'Runs'), '/', h('span', { class: 'mono' }, id)), h('div', { id: 'run' }, h('div', { class: 'empty' }, 'Loading…')));
    clearInterval(this.tick);
    this.tick = setInterval(() => { if (this.data && this.data.status === 'RUNNING') refresh(600); }, 1500);
  },
  unmount() { clearInterval(this.tick); },
  fail(e) { $('#run').replaceChildren(h('div', { class: 'card' }, h('div', { class: 'empty' }, h('b', {}, 'This run is not available'), e.message, h('div', { style: 'margin-top:14px' }, h('a', { class: 'btn', href: '#/runs' }, 'Back to runs'))))); },
  select(id) { state.selected = id; this.draw(); },
  async update() {
    const d = await api(`/runs/${this.id}`);
    // A finished run only changes if someone retries it, so leave the page alone until then.
    const sig = d.status === 'RUNNING' ? null : `${d.status}/${d.history.length}`;
    if (sig && sig === this.sig && this.data) return;
    this.sig = sig;
    this.data = d;
    this.draw();
  },
  draw() {
    const r = this.data;
    if (!r) return;
    const steps = r.steps;
    if (!state.selected || !steps.some((x) => x.id === state.selected)) {
      state.selected = (steps.find((x) => x.status === 'FAILED') || steps.find((x) => x.status === 'WAITING') || steps.find((x) => ['RUNNING', 'RETRYING'].includes(x.status)) || steps[0]).id;
    }
    const sel = steps.find((x) => x.id === state.selected);
    const root = $('#run');
    const head = h('div', { class: 'run-head' },
      pill(shown(r)), h('h1', {}, r.id),
      h('div', { class: 'meta' },
        h('span', {}, h('a', { href: `#/workflows/${r.workflow}` }, h('b', {}, r.workflow)), ` v${r.version}`),
        h('span', {}, 'Started ', h('b', {}, new Date(r.started_at).toLocaleTimeString())),
        h('span', {}, r.status === 'RUNNING' ? 'Running for ' : 'Took ', h('b', {}, dur(r.duration_ms))),
        h('span', {}, h('b', {}, `${r.steps_done}/${r.steps_total}`), ' steps'),
        r.key && h('span', {}, 'Key ', h('b', { class: 'mono' }, r.key))),
      h('div', { class: 'actions' },
        r.status === 'FAILED' && h('button', { class: 'btn primary', type: 'button', onclick: () => act(() => api(`/runs/${r.id}/retry`, { method: 'POST' }), 'Retrying from the failed step') }, 'Retry from failed step'),
        r.status === 'RUNNING' && h('button', { class: 'btn danger', type: 'button', onclick: () => act(() => api(`/runs/${r.id}/cancel`, { method: 'POST' }), 'Run cancelled') }, 'Cancel run')));

    const banner = r.status === 'FAILED' ? h('div', { class: 'banner s-FAILED' }, h('b', {}, 'Failed. '), r.error)
      : r.waiting_for ? h('div', { class: 'banner s-WAITING' }, h('b', {}, 'Paused. '), `Waiting for the '${r.waiting_for}' signal. Send it from the step panel.`) : null;

    const t0 = r.started_at, t1 = Math.max(r.ended_at || r.now, t0 + 1000), span = t1 - t0;
    const pct = (t) => `${Math.max(0, Math.min(100, (t - t0) / span * 100))}%`;
    const gantt = h('div', { class: 'gantt' },
      steps.map((x) => {
        const total = x.started_at ? (x.ended_at || (['RUNNING', 'WAITING', 'RETRYING'].includes(x.status) ? r.now : x.started_at)) - x.started_at : null;
        const waits = x.type === 'sleep' || x.type === 'wait';
        return h('div', { class: `g-row${x.id === sel.id ? ' sel' : ''}`, onclick: () => this.select(x.id) },
          h('div', { class: 'name', title: x.id }, h('span', { class: `dot s-${x.status}` }), x.id),
          h('div', { class: 'track' }, x.attempts.map((a) => {
            const end = a.end || r.now, live = !a.end && r.status === 'RUNNING';
            const st = a.error ? (a.interrupted ? 'CANCELLED' : 'FAILED') : live ? (waits ? 'WAITING' : 'RUNNING') : waits ? 'WAITING' : x.status === 'CANCELLED' && !a.end ? 'CANCELLED' : 'COMPLETED';
            const bar = h('i', { class: `s-${st}${waits ? ' wait' : ''}${live ? ' live' : ''}`, style: `left:${pct(a.start)};width:max(3px, calc(${pct(end)} - ${pct(a.start)}))` });
            tip(bar, () => [h('b', {}, `${x.id} · attempt ${a.n}`), `${dur(end - a.start)}${a.error ? ` · ${a.error}` : live ? ' so far' : ''}`]);
            return bar;
          })),
          h('div', { class: 'd' }, x.status === 'SKIPPED' ? 'skipped' : total == null ? '' : dur(total)));
      }),
      h('div', { class: 'g-axis' }, h('span', {}), h('div', {}, [0, 0.25, 0.5, 0.75, 1].map((f) => h('span', {}, f === 0 ? '0' : dur(span * f)))), h('span', {})));

    const history = h('div', { class: 'history' }, [...r.history].reverse().map((e) => {
      const [text, status] = (EVENT_TEXT[e.t] || (() => [e.t, 'PENDING']))(e);
      return h('div', { class: 'h-row' }, h('span', { class: 'at' }, `+${dur(e.ts - t0)}`), h('span', { class: `dot s-${status}` }), h('span', {}, text));
    }));

    const left = h('div', { class: 'stack' },
      h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Steps'), h('span', { class: 'sub' }, 'Select a step to inspect it')), dag(steps, { selected: sel.id, onSelect: (id) => this.select(id) })),
      h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Timeline'), h('span', { class: 'sub' }, `${r.attempts} ${r.attempts === 1 ? 'attempt' : 'attempts'} across ${steps.length} steps`)), gantt),
      h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'History'), h('span', { class: 'sub' }, `${r.history.length} events, newest first`)), history));

    const side = h('div', { class: 'stack side' }, this.inspector(r, sel),
      h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Run input')), h('div', { class: 'card-body' }, jsonView(r.input))));

    const hadFocus = this.form && this.form.el.contains(document.activeElement) ? document.activeElement : null;
    const scroll = root.querySelector('.history') ? root.querySelector('.history').scrollTop : 0;
    root.replaceChildren(head, banner || '', h('div', { class: 'run-grid' }, left, side));
    if (scroll) root.querySelector('.history').scrollTop = scroll;
    if (hadFocus && hadFocus.isConnected) hadFocus.focus();
  },
  inspector(r, x) {
    const waitingSignal = x.status === 'WAITING' && x.wait_kind === 'signal';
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
          h('dt', {}, 'Runs after'), h('dd', {}, x.needs.length ? x.needs.join(', ') : 'nothing - it starts the run'),
          x.when && [h('dt', {}, 'Only when'), h('dd', { class: 'mono' }, x.when)],
          h('dt', {}, 'Attempts'), h('dd', {}, `${x.attempts.length}${x.max_attempts > 1 ? ` of up to ${x.max_attempts}` : ''}`),
          x.timeout_ms && [h('dt', {}, 'Time limit'), h('dd', {}, dur(x.timeout_ms))],
          total != null && [h('dt', {}, 'Time'), h('dd', {}, dur(total))],
          x.status === 'RETRYING' && [h('dt', {}, 'Next try'), h('dd', {}, `in ${dur(Math.max(0, x.wake_at - r.now))}`)],
          x.status === 'WAITING' && x.wake_at > 0 && [h('dt', {}, x.wait_kind === 'timer' ? 'Wakes' : 'Gives up'), h('dd', {}, `in ${dur(Math.max(0, x.wake_at - r.now))}`)]),
        waitingSignal && form,
        x.error && x.status !== 'COMPLETED' && [h('div', { class: 'section-label' }, x.status === 'RETRYING' ? 'Last error' : 'Error'), h('div', { class: 'err' }, x.error)],
        x.attempts.length > 1 && [h('div', { class: 'section-label' }, 'Attempts'),
          h('div', { class: 'attempts' }, x.attempts.map((a) => h('div', { class: 'attempt' }, h('span', { class: 'n' }, `#${a.n}`), h('span', { class: 'm' }, a.error || (a.end ? 'succeeded' : 'in progress')), h('span', { class: 'muted' }, dur((a.end || r.now) - a.start)))))],
        x.resolved_params !== undefined && Object.keys(x.resolved_params || {}).length > 0 && [h('div', { class: 'section-label' }, 'Parameters, as this run filled them in'), jsonView(x.resolved_params)],
        x.output !== undefined && [h('div', { class: 'section-label' }, 'Output'), jsonView(x.output)],
        x.status === 'PENDING' && h('p', { class: 'muted', style: 'margin:14px 0 0' }, 'This step has not started. It runs once the steps before it finish.'),
        x.status === 'SKIPPED' && h('p', { class: 'muted', style: 'margin:14px 0 0' }, 'Skipped because its condition was false. Steps after it still run.')));
  },
};

// ---------------------------------------------------------------- workflows

const Workflows = {
  mount(main) {
    main.replaceChildren(
      h('div', { class: 'page-head' }, h('div', {}, h('h1', {}, 'Workflows'), h('p', {}, 'A workflow is a set of steps and the order they depend on each other. Saving a change makes a new version; runs in progress keep theirs.')),
        h('a', { class: 'btn primary', href: '#/workflows/new' }, 'New workflow')),
      h('div', { class: 'wf-grid', id: 'wfs' }));
  },
  async update() {
    const d = await api('/workflows');
    $('#wfs').replaceChildren(...(d.workflows.length ? d.workflows.map((w) => h('a', { class: 'card wf-card', href: `#/workflows/${w.name}` },
      h('div', { style: 'display:flex;justify-content:space-between;align-items:center;gap:10px' }, h('h2', { style: 'font-size:15px' }, w.name), h('span', { class: 'badge' }, `v${w.version}`)),
      h('p', {}, w.description || 'No description.'),
      h('div', { class: 'chips' }, w.steps.slice(0, 7).map((x) => h('span', {}, x.id)), w.steps.length > 7 && h('span', {}, `+${w.steps.length - 7}`)),
      h('div', { class: 'foot' }, h('span', {}, h('b', {}, w.steps.length), ' steps'), h('span', {}, h('b', {}, num(w.runs)), ' runs'), w.active > 0 && h('span', {}, h('span', { class: 'dot s-RUNNING', style: 'margin-right:6px' }), h('b', {}, w.active), ' active'))))
      : [h('div', { class: 'card empty', style: 'grid-column:1/-1' }, h('b', {}, 'No workflows yet'), 'Create one to start running it.')]));
  },
};

const WorkflowPage = {
  name: null, loaded: false,
  mount(main, params, name) {
    this.name = name; this.loaded = false;
    main.replaceChildren(h('div', { class: 'crumbs' }, h('a', { href: '#/workflows' }, 'Workflows'), '/', h('span', {}, name)), h('div', { id: 'wf' }, h('div', { class: 'empty' }, 'Loading…')));
  },
  fail(e) { $('#wf').replaceChildren(h('div', { class: 'card' }, h('div', { class: 'empty' }, h('b', {}, 'This workflow is not available'), e.message))); },
  async update() {
    if (this.loaded) return;   // nothing here changes with runs; do not disturb the form
    const w = await api(`/workflows/${this.name}`);
    this.loaded = true;
    const input = h('textarea', { rows: 7, spellcheck: 'false', 'aria-label': 'Input (JSON)' }, JSON.stringify(w.example_input ?? {}, null, 2));
    const key = h('input', { type: 'text', placeholder: 'Optional, e.g. order-A1042' });
    const start = () => act(async () => {
      let parsed;
      try { parsed = input.value.trim() ? JSON.parse(input.value) : null; } catch { throw new Error('The input is not valid JSON.'); }
      const run = await api(`/workflows/${w.name}/runs`, { method: 'POST', body: { input: parsed, ...(key.value.trim() ? { key: key.value.trim() } : {}) } });
      if (!run.created) toast('A run with this key already exists; showing it.');
      location.hash = `#/runs/${run.id}`;
    });
    $('#wf').replaceChildren(
      h('div', { class: 'page-head' }, h('div', {}, h('h1', {}, w.name, ' ', h('span', { class: 'badge', style: 'vertical-align:middle' }, `v${w.version}`)), h('p', {}, w.description || '')),
        h('div', { style: 'display:flex;gap:8px' }, h('a', { class: 'btn', href: `#/runs?workflow=${w.name}` }, 'See its runs'), h('a', { class: 'btn', href: `#/workflows/new?from=${w.name}` }, 'Edit as new version'))),
      h('div', { class: 'run-grid' },
        h('div', { class: 'stack' },
          h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Steps'), h('span', { class: 'sub' }, `${w.steps.length} steps, left to right`)), dag(w.steps)),
          h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Definition')), h('div', { class: 'card-body' }, fill(jsonView(w.definition), { style: 'max-height:520px' }, [])))),
        h('div', { class: 'stack side' },
          h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Start a run')),
            h('div', { class: 'card-body', style: 'display:grid;gap:12px' },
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
    const from = params.get('from');
    const area = h('textarea', { rows: 22, spellcheck: 'false', 'aria-label': 'Workflow definition (JSON)' }, from ? 'Loading…' : JSON.stringify(STARTER, null, 2));
    const msg = h('div', {}), preview = h('div', {});
    const parse = () => { try { return JSON.parse(area.value); } catch (e) { throw new Error(`This is not valid JSON: ${e.message}`); } };
    const check = async () => {
      try {
        const d = await api('/workflows/validate', { method: 'POST', body: parse() });
        msg.replaceChildren(h('div', { class: 'okmsg' }, `This workflow is valid: ${d.workflow.steps.length} steps.`));
        preview.replaceChildren(dag(d.workflow.steps));
        return true;
      } catch (e) { msg.replaceChildren(h('div', { class: 'err' }, e.message)); return false; }
    };
    const save = async () => {
      try {
        const w = await api('/workflows', { method: 'POST', body: parse() });
        toast(`Saved ${w.name} as version ${w.version}`);
        location.hash = `#/workflows/${w.name}`;
      } catch (e) { msg.replaceChildren(h('div', { class: 'err' }, e.message)); }
    };
    main.replaceChildren(
      h('div', { class: 'crumbs' }, h('a', { href: '#/workflows' }, 'Workflows'), '/', h('span', {}, from ? `New version of ${from}` : 'New')),
      h('div', { class: 'page-head' }, h('div', {}, h('h1', {}, from ? `Edit ${from}` : 'New workflow'), h('p', {}, 'Step types: http, sleep, wait (for a signal), transform and simulate. A step reads earlier results with {{steps.ID.output.field}} and the run\'s input with {{input.field}}.'))),
      h('div', { class: 'stack' },
        h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('h2', {}, 'Preview'), h('span', { class: 'sub' }, 'Updates when you check')), preview),
        h('section', { class: 'card' }, h('div', { class: 'card-body', style: 'display:grid;gap:12px' }, area,
          h('div', { style: 'display:flex;gap:8px' }, h('button', { class: 'btn', type: 'button', onclick: check }, 'Check'), h('button', { class: 'btn primary', type: 'button', onclick: save }, 'Save')), msg))));
    if (from) api(`/workflows/${from}`).then((w) => { area.value = JSON.stringify(w.definition, null, 2); check(); }).catch((e) => { area.value = ''; msg.replaceChildren(h('div', { class: 'err' }, e.message)); });
    else check();
  },
};

// ---------------------------------------------------------------- shell

function showGate(wrong) {
  state.page = null;
  const input = h('input', { type: 'password', placeholder: 'Key', autocomplete: 'off', 'aria-label': 'Key' });
  const go = (e) => { e.preventDefault(); state.key = input.value; sessionStorage.setItem('baton-key', state.key); route(); };
  $('#main').replaceChildren(h('form', { class: 'card gate', onsubmit: go },
    h('h1', {}, 'This engine needs a key'), h('p', { class: 'muted', style: 'margin:0' }, 'Enter the value the server was started with (--key). It is kept for this browser tab only.'),
    wrong && state.key ? h('div', { class: 'err' }, 'That key was not accepted.') : null, input, h('button', { class: 'btn primary', type: 'submit' }, 'Continue')));
  input.focus();
}

function route() {
  const [path, query] = (location.hash.replace(/^#\/?/, '') || 'overview').split('?');
  const parts = path.split('/').filter(Boolean).map(decodeURIComponent);
  const params = new URLSearchParams(query || '');
  let page = Overview, arg;
  if (parts[0] === 'runs') { page = parts[1] ? RunPage : Runs; arg = parts[1]; }
  else if (parts[0] === 'workflows') { page = parts[1] === 'new' ? Editor : parts[1] ? WorkflowPage : Workflows; arg = parts[1]; }
  if (state.page && state.page.unmount) state.page.unmount();
  document.querySelectorAll('#nav a').forEach((a) => a.classList.toggle('on', a.dataset.r === (parts[0] || 'overview')));
  document.title = `${parts[0] === 'runs' ? (arg || 'Runs') : parts[0] === 'workflows' ? (arg && arg !== 'new' ? arg : 'Workflows') : 'Overview'} · Baton`;
  if (tipEl) tipEl.hidden = true;
  state.page = page;
  page.mount($('#main'), params, arg);
  window.scrollTo(0, 0);
  refresh(0);
}

$('#theme').addEventListener('click', () => {
  const next = document.documentElement.dataset.theme === 'light' ? 'dark' : 'light';
  document.documentElement.dataset.theme = next;
  localStorage.setItem('baton-theme', next);
});
window.addEventListener('hashchange', route);
document.addEventListener('visibilitychange', () => { if (!document.hidden) refresh(0); });

(async function boot() {
  try {
    state.meta = await (await fetch('/api/meta')).json();
    $('#demo-badge').hidden = !state.meta.demo;
  } catch { /* the stream below keeps trying */ }
  if (state.meta && state.meta.needs_key && !state.key) showGate(false); else route();
  listen();
})();
