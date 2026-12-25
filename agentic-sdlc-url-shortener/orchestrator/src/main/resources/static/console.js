// Approval console for the SDLC orchestrator. Talks only to the oversight API (/runs...).
// Everything that comes from a run (model output, reports, findings, code) is inserted as text, never as HTML.
'use strict';

const view = document.getElementById('view');
const reviewer = document.getElementById('reviewer');
const reviewerBox = document.getElementById('reviewer-box');
reviewer.value = localStorage.getItem('reviewer') || '';
const syncReviewer = () => {
  localStorage.setItem('reviewer', reviewer.value.trim());
  reviewerBox.classList.toggle('missing', !reviewer.value.trim());
};
reviewer.addEventListener('input', syncReviewer);
syncReviewer();

const BASE_TITLE = 'SDLC orchestrator';
let timer = null;

// Opus 5.5 list prices, USD per million tokens (cache writes: 5-minute TTL, 1.25x input). Estimates only.
// Ollama runs on this machine and claude-code uses a Claude subscription's plan limits: no per-token charge.
const PRICES = { 'anthropic': { in: 4, out: 20, cacheRead: 0.2, cacheWrite: 5 },
  'ollama': { in: 0, out: 0, cacheRead: 0, cacheWrite: 0 },
  'claude-code': { in: 0, out: 0, cacheRead: 0, cacheWrite: 0 } };

// ---- small helpers ---------------------------------------------------------------------------------

function el(tag, attrs, ...children) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (k === 'class') node.className = v;
    else if (k.startsWith('on')) node.addEventListener(k.slice(2), v);
    else if (v !== undefined && v !== null && v !== false) node.setAttribute(k, v === true ? '' : v);
  }
  for (const c of children.flat()) {
    if (c === null || c === undefined || c === false) continue;
    node.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
  return node;
}

const words = s => String(s || '').replaceAll('_', ' ').toLowerCase();
const badge = status => el('span', { class: 'badge s-' + status }, words(status));
const fmt = n => Number(n || 0).toLocaleString();
const modelChanges = c => Object.entries(c || {}).map(([r, m]) => r + ' → ' + (m || 'default')).join(', ');
const money = n => n < 0.005 ? '<$0.01' : '$' + n.toFixed(2);

function ago(iso) {
  if (!iso) return '';
  const s = Math.max(0, (Date.now() - new Date(iso).getTime()) / 1000);
  if (s < 60) return 'just now';
  if (s < 3600) return Math.round(s / 60) + ' min ago';
  if (s < 86400) return Math.round(s / 3600) + ' h ago';
  return new Date(iso).toLocaleDateString();
}

async function api(path, options) {
  const res = await fetch(path, options);
  const type = res.headers.get('content-type') || '';
  const body = type.includes('json') ? await res.json() : await res.text();
  if (!res.ok) throw new Error((body && body.error) || (typeof body === 'string' && body) || res.status + ' ' + res.statusText);
  return body;
}

function who() {
  const name = reviewer.value.trim();
  if (!name) {
    reviewer.focus();
    throw new Error('Enter your name under "Reviewing as" (top right) first: every decision is attributed.');
  }
  return name;
}

function cost(row) {
  const p = PRICES[row.provider];
  if (!p) return null;
  return (row.in * p.in + row.out * p.out + row.cacheRead * p.cacheRead + row.cacheWrite * p.cacheWrite) / 1e6;
}

// ---- which model, paid how ----------------------------------------------------------------------------

// How each provider is paid for: what a person most needs to see next to a model's name.
const PROVIDERS = {
  'anthropic': { label: 'API · billed per token', cls: 'p-api' },
  'claude-code': { label: 'Claude subscription', cls: 'p-sub' },
  'github': { label: 'GitHub Models', cls: 'p-gh' },
  'ollama': { label: 'Local · Ollama', cls: 'p-local' }
};
// Which agent role a stage's model comes from; other stages are deterministic and use no model.
const stageRole = id => id === 'requirements' ? 'requirements-analyst' : id === 'design' ? 'architect'
  : id === 'plan' ? 'planner' : (id === 'implement' || String(id).startsWith('task-')) ? 'implementer' : null;

function modelName(model) {
  const m = /^claude-(opus|sonnet|haiku|fable|mythos)-(\d+)(?:-(\d+))?$/.exec(model);
  return m ? m[1][0].toUpperCase() + m[1].slice(1) + ' ' + m[2] + (m[3] ? '.' + m[3] : '') : model;
}

function modelChip(ref, note) {
  const text = String(ref || '');
  const i = text.indexOf(':');
  const provider = i > 0 ? text.slice(0, i) : '';
  const p = PROVIDERS[provider] || { label: provider || 'unknown provider', cls: 'p-other' };
  return el('span', { class: 'model-chip ' + p.cls, title: text + (note ? ' · ' + note : '') },
    el('strong', {}, modelName(i > 0 ? text.slice(i + 1) : text)), el('span', { class: 'via' }, p.label),
    note ? el('span', { class: 'via' }, note) : null);
}

// The model an agent is using, from its own notes ('Asking anthropic:claude-sonnet-5-5 ...').
function feedModel(feed) {
  let found = null;
  for (const e of feed.entries || []) {
    if (e.kind !== 'model') continue;
    const m = /\b(anthropic|claude-code|github|ollama):[^\s)]+/.exec(e.text || '');
    if (m) found = m[0];
  }
  return found;
}

// ---- file viewer -------------------------------------------------------------------------------------

const dialog = document.getElementById('file-dialog');
document.getElementById('file-dialog-close').addEventListener('click', () => dialog.close());

async function openFile(runId, path) {
  document.getElementById('file-dialog-path').textContent = path;
  const body = document.getElementById('file-dialog-body');
  body.textContent = 'Loading...';
  if (!dialog.open) dialog.showModal();
  try {
    body.textContent = await api('/runs/' + runId + '/files?path=' + encodeURIComponent(path));
  } catch (e) {
    body.textContent = 'Could not load: ' + e.message;
  }
}

function fileLink(runId, path, label) {
  return el('button', { class: 'file-link', type: 'button', onclick: () => openFile(runId, path) }, label || path);
}

// ---- markdown (headings, lists, tables, code, paragraphs; inline code and bold), built as DOM -----------

function inline(text) {
  const out = [];
  const re = /(`[^`]+`|\*\*[^*]+\*\*)/g;
  let last = 0, m;
  while ((m = re.exec(text))) {
    if (m.index > last) out.push(text.slice(last, m.index));
    out.push(m[0].startsWith('`') ? el('code', {}, m[0].slice(1, -1)) : el('strong', {}, m[0].slice(2, -2)));
    last = m.index + m[0].length;
  }
  if (last < text.length) out.push(text.slice(last));
  return out;
}

function markdown(src) {
  const root = el('div', { class: 'markdown' });
  const lines = String(src).replace(/\r/g, '').split('\n');
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (line.startsWith('```')) {
      const code = [];
      for (i++; i < lines.length && !lines[i].startsWith('```'); i++) code.push(lines[i]);
      root.append(el('pre', {}, code.join('\n')));
    } else if (/^#{1,4} /.test(line)) {
      const level = Math.min(3, line.indexOf(' '));
      root.append(el('h' + level, {}, inline(line.slice(line.indexOf(' ') + 1))));
    } else if (line.startsWith('|')) {
      const rows = [];
      for (; i < lines.length && lines[i].startsWith('|'); i++) rows.push(lines[i]);
      i--;
      const cells = r => r.replace(/^\||\|$/g, '').split('|').map(c => c.trim());
      const body = rows.filter(r => !/^\|[\s:|-]+\|$/.test(r));
      const [head, ...rest] = body;
      root.append(el('table', {}, el('thead', {}, el('tr', {}, cells(head).map(c => el('th', {}, inline(c))))),
        el('tbody', {}, rest.map(r => el('tr', {}, cells(r).map(c => el('td', {}, inline(c))))))));
    } else if (/^\s*[-*] /.test(line)) {
      const ul = el('ul', { class: 'tight' });
      for (; i < lines.length && /^\s*[-*] /.test(lines[i]); i++) ul.append(el('li', {}, inline(lines[i].replace(/^\s*[-*] /, ''))));
      i--;
      root.append(ul);
    } else if (line.trim()) {
      root.append(el('p', {}, inline(line)));
    }
  }
  return root;
}

// ---- runs list and new request ----------------------------------------------------------------------

async function showList() {
  document.title = BASE_TITLE;
  const message = el('div', { class: 'small' });
  const request = el('textarea', {
    'aria-label': 'Request',
    placeholder: 'Describe what to build or change, e.g. "Build a URL shortener service with core APIs, analytics and reliability features"'
  });
  const repository = el('input', { placeholder: 'owner/name', size: 32, 'aria-label': 'Repository' });
  const repoHint = el('span', { class: 'muted small' }, 'An existing repository is changed from its main branch; a new name is created (private) when you approve its first release.');
  const target = el('input', { placeholder: 'local folder instead of a repository', size: 36, 'aria-label': 'Target folder' });
  const modelInputs = {};
  const models = el('div', { class: 'stack small' }, el('span', { class: 'muted' }, 'Loading model options...'));
  // Shown next to Start: the models this request will use, as picked below or by default.
  const uses = el('span', { class: 'role-model' });
  const showUses = () => {
    const picked = Object.values(modelInputs).map(i => i.value.trim() || i.placeholder);
    uses.replaceChildren(el('span', { class: 'muted small' }, 'Uses'), ...[...new Set(picked)].map(v => modelChip(v)));
  };
  api('/runs/models').then(m => {
    if (m.repository && !repository.value) repository.value = m.repository;
    const list = el('datalist', { id: 'model-suggestions' },
      [...new Set(Object.values(m.defaults))].map(v => el('option', { value: v })),
      m.allowedProviders.includes('github') ? el('option', { value: 'github:openai/gpt-4.1' }) : null,
      m.allowedProviders.includes('claude-code') ? el('option', { value: 'claude-code:claude-sonnet-5-5', label: 'Claude subscription, via Claude Code' }) : null,
      (m.localModels || []).map(v => el('option', { value: v, label: v + ' (local)' })));
    const local = !m.allowedProviders.includes('ollama') ? ''
      : (m.localModels || []).length ? ' Local (Ollama, offline): ' + m.localModels.length + ' model(s) installed.'
      : ' Ollama: not running or no models pulled.';
    const every = el('input', { list: 'model-suggestions', placeholder: 'sets every agent below', size: 34, 'aria-label': 'Model for every agent',
      oninput: () => { Object.values(modelInputs).forEach(i => { i.value = every.value; }); showUses(); } });
    const plan = m.allowedProviders.includes('claude-code')
      ? ' claude-code:<model> uses your Claude subscription through Claude Code (plan usage limits, no API charge; personal use).' : '';
    models.replaceChildren(list,
      el('div', { class: 'muted' }, 'provider:model per agent; leave blank for the default. Allowed providers: ' + m.allowedProviders.join(', ') + '.' + local + plan),
      el('div', { class: 'row' }, el('strong', { style: 'min-width: 150px' }, 'every agent'), every),
      ...m.roles.map(role => {
        modelInputs[role] = el('input', { list: 'model-suggestions', placeholder: m.defaults[role], size: 34, 'aria-label': role + ' model', oninput: showUses });
        return el('div', { class: 'row' }, el('span', { style: 'min-width: 150px' }, role), modelInputs[role]);
      }));
    showUses();
  }).catch(e => models.replaceChildren(el('span', { class: 'error' }, 'Model options unavailable: ' + e.message)));

  const start = el('button', {
    onclick: async () => {
      message.className = 'small';
      try {
        if (!request.value.trim()) throw new Error('Describe what to build first.');
        start.disabled = true;
        message.textContent = 'Starting...';
        const chosen = Object.fromEntries(Object.entries(modelInputs).map(([r, i]) => [r, i.value.trim()]).filter(([, v]) => v));
        const r = await api('/runs/build', {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            request: request.value, models: chosen,
            target: target.value.trim() || null,
            repository: target.value.trim() ? null : (repository.value.trim() || null)
          })
        });
        location.hash = '#/run/' + r.runId;
      } catch (e) {
        message.className = 'small error';
        message.textContent = e.message;
        start.disabled = false;
      }
    }
  }, 'Start build');

  const runs = el('div', {}, el('p', { class: 'muted' }, 'Loading...'));
  const deployed = el('div', { class: 'small' }, el('span', { class: 'muted' }, 'Checking...'));
  api('/deployment').then(d => {
    if (!d.running) {
      deployed.replaceChildren(el('span', { class: 'muted' }, 'Nothing is running (' + (d.detail || 'stopped') + '). ',
        'Start it with "docker compose up -d shortener".'));
      return;
    }
    const fromCi = d.revision && d.revision !== 'local' && d.revision !== 'unknown';
    deployed.replaceChildren(el('div', { class: 'row' },
      el('span', { class: 'badge ' + (d.health === 'healthy' ? 's-SUCCEEDED' : 's-FAILED') }, d.health),
      el('strong', {}, 'shortener-service ' + d.version),
      el('span', { class: 'muted' }, fromCi ? 'commit ' + d.revision.slice(0, 7) : 'built from the local folder, not from a merged release'),
      el('span', { class: 'muted' }, '· up since ' + ago(d.startedAt)),
      el('span', { class: 'muted mono' }, d.image)));
  }).catch(e => deployed.replaceChildren(el('span', { class: 'error' }, e.message)));
  view.replaceChildren(
    el('section', { class: 'panel' }, el('h2', {}, 'Deployed'), deployed),
    el('section', { class: 'panel' },
      el('h2', {}, 'New request'),
      el('p', { class: 'muted small' }, 'Agents write the spec, design, a task plan and the code. You approve the spec, design and plan, ' +
        'any change policy flags (migrations, new dependencies, large changes) and the release, which opens a pull request on the ' +
        'service\'s repository. Merging it on GitHub completes the run.'),
      request,
      el('div', { class: 'row', style: 'margin-top: 10px' }, el('label', {}, 'Repository ', repository), repoHint),
      el('details', {}, el('summary', {}, 'Models per agent'), models),
      el('details', {}, el('summary', {}, 'Build in a local folder instead'), el('div', { class: 'stack small' },
        el('div', { class: 'muted' }, 'Released by copying into the folder (or as a pull request if the folder is inside a git repository). The repository above is then ignored.'),
        target)),
      el('div', { class: 'row', style: 'margin-top: 10px' }, start, uses, message)),
    el('section', { class: 'panel' }, el('h2', {}, 'Runs'), runs));

  let listDefaults = null;
  async function refresh() {
    try {
      if (!listDefaults) listDefaults = await api('/runs/models').then(m => m.defaults).catch(() => ({}));
      const list = await api('/runs');
      const waiting = list.filter(r => r.status === 'PAUSED_FOR_APPROVAL').length;
      document.title = (waiting ? '● ' : '') + BASE_TITLE;
      runs.replaceChildren(...(list.length ? list.map(r => el('div', {
        class: 'run-item', tabindex: 0, role: 'link',
        onclick: () => location.hash = '#/run/' + r.runId,
        onkeydown: e => { if (e.key === 'Enter') location.hash = '#/run/' + r.runId; }
      },
        badge(r.status),
        el('div', { class: 'grow' },
          el('div', { class: 'run-title' }, r.title || r.runId),
          el('div', { class: 'muted small' }, r.runId, r.reason ? ' · ' + r.reason.slice(0, 140) : ''),
          // What the run uses from its next stage on: its own choices, else today's defaults. Finished runs: see their Usage tab.
          r.live && r.status !== 'COMPLETED' ? el('div', { class: 'run-models' },
            [...new Set(Object.values({ ...listDefaults, ...(r.models || {}) }))].map(m => modelChip(m))) : null)))
        : [el('p', { class: 'muted' }, 'No runs yet. Describe what to build above.')]));
    } catch (e) {
      runs.replaceChildren(el('p', { class: 'error' }, e.message));
    }
  }
  await refresh();
  timer = setInterval(refresh, 4000);
}

// ---- one run ----------------------------------------------------------------------------------------

const PHASES = [
  ['Understand', s => ['clarification', 'requirements'].includes(s)],
  ['Analyse', s => ['impact', 'test-plan'].includes(s)],
  ['Design', s => s === 'design'],
  ['Plan', s => s === 'plan'],
  ['Build', s => s.startsWith('task-') || s === 'implement'],
  ['Verify', s => ['verify', 'security', 'docs'].includes(s)],
  ['Release', s => s === 'release'],
  ['Merge', s => s === 'merge']
];
const ICONS = { SUCCEEDED: '✓', RUNNING: '●', AWAITING_APPROVAL: '◆', FAILED: '✕', SKIPPED: '–', PENDING: '○' };

const taskTitles = artifacts => Object.fromEntries(((artifacts.plan || {}).tasks || []).map(t => [t.id, t.title]));

function stageLabel(id, tasks) {
  return id.startsWith('task-') ? id.slice(5) + ' ' + (tasks[id.slice(5)] || '')
    : id === 'implement' && Object.keys(tasks).length ? 'integration' : id;
}

// ---- what each agent is doing ------------------------------------------------------------------------

const STEP_MARK = { start: '▸', model: '✦', read: '◦', search: '⌕', write: '✎', delete: '✕', tests: '⚑',
  blocked: '!', error: '!', done: '✓', note: '·', thinking: '◐' };
const clock = iso => new Date(iso).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });

function steps(entries) {
  const list = el('ul', { class: 'steps' }, entries.map(e => el('li', { class: 'k-' + e.kind },
    el('span', { class: 'time', title: e.ts }, clock(e.ts)),
    el('span', { class: 'k', 'aria-label': e.kind }, STEP_MARK[e.kind] || '·'),
    el('span', { class: 't' }, e.text))));
  requestAnimationFrame(() => { list.scrollTop = list.scrollHeight; });
  return list;
}

function agentCard(feed, tasks, runId) {
  const running = feed.status === 'RUNNING';
  return el('div', { class: 'agent-card ' + feed.status },
    el('div', { class: 'head' }, running ? el('span', { class: 'pulse', 'aria-hidden': 'true' }) : null,
      el('strong', { title: feed.stage }, stageLabel(feed.stage, tasks)),
      el('span', { class: 'muted small' }, 'attempt ' + feed.attempt + (feed.execution > 1 ? ' · run ' + feed.execution : '')),
      feedModel(feed) ? modelChip(feedModel(feed)) : null,
      runId && stageRole(feed.stage) ? el('button', { class: 'secondary small-button', title: 'Everything this agent exchanged with its model',
        onclick: () => showTranscript(runId, feed.stage, feed.execution) }, 'Transcript') : null,
      running ? null : badge(feed.status)),
    steps(feed.entries));
}

function pipeline(state, artifacts, activity) {
  const tasks = taskTitles(artifacts);
  const latest = Object.fromEntries((activity || []).map(f => [f.stage, f.entries[f.entries.length - 1]]));
  const stages = Object.values(state.stages);
  const used = new Set();
  const phases = PHASES.map(([name, match]) => {
    const own = stages.filter(st => match(st.id));
    own.forEach(st => used.add(st.id));
    return [name, own];
  });
  const other = stages.filter(st => !used.has(st.id));
  if (other.length) phases.push(['Other', other]);
  return el('div', { class: 'pipeline' }, phases.filter(([, own]) => own.length).map(([name, own]) =>
    el('div', { class: 'phase' }, el('div', { class: 'phase-name' }, name),
      own.sort((a, b) => order(a.id) - order(b.id)).map(st => {
        const label = stageLabel(st.id, tasks);
        const now = st.status === 'RUNNING' && latest[st.id] ? latest[st.id].text : null;
        return el('div', { class: 'stage ' + st.status, title: words(st.status) },
          el('span', { class: 'icon', 'aria-hidden': 'true' }, ICONS[st.status] || '○'),
          el('div', { class: 'label' }, el('div', {}, label),
            el('div', { class: 'sub' }, words(st.status) + (st.executions > 1 ? ' · run ' + st.executions + 'x' : '')
              + (st.usedFallback ? ' · fallback agent' : '')),
            now ? el('div', { class: 'now', title: now }, now) : null,
            st.lastError && st.status === 'FAILED' ? el('div', { class: 'err' }, String(st.lastError).slice(0, 220)) : null));
      }))));
}

function order(id) {
  const m = id.match(/^task-T?(\d+)/);
  return m ? Number(m[1]) : 0;
}

// ---- dependency graph --------------------------------------------------------------------------------
// The run's stages as a top-to-bottom graph: each row holds the stages that can start once the rows above are
// done, so stages side by side may run in parallel. Drawn without a library: rows by longest path, order within
// a row by the average position of what each stage depends on, edges as curves between the boxes.

const G = { w: 200, h: 46, vw: 8, gapX: 22, gapY: 34, padX: 44, padY: 10 };
const SVG = 'http://www.w3.org/2000/svg';
const svgEl = (tag, attrs) => {
  const n = document.createElementNS(SVG, tag);
  Object.entries(attrs || {}).forEach(([k, v]) => n.setAttribute(k, v));
  return n;
};

function layoutGraph(nodes) {
  const byId = Object.fromEntries(nodes.map(n => [n.id, n]));
  const deps = Object.fromEntries(nodes.map(n => [n.id, (n.dependsOn || []).filter(d => byId[d])]));
  const anc = {};
  const layer = {};
  nodes.forEach(n => {   // the API lists stages in execution order, so every dependency comes first
    anc[n.id] = new Set(deps[n.id].flatMap(d => [d, ...anc[d]]));
    layer[n.id] = deps[n.id].length ? Math.max(...deps[n.id].map(d => layer[d])) + 1 : 0;
  });
  // Draw a dependency only when no other dependency already implies it: 'implement' needs every task and the plan,
  // but its arrow from the last task says so. The hover highlight and the tooltip still give the full list.
  let implied = 0;
  const edges = [];
  nodes.forEach(n => deps[n.id].forEach(d => {
    if (deps[n.id].some(o => o !== d && anc[o].has(d))) implied++;
    else edges.push({ from: d, to: n.id });
  }));
  const rows = Array.from({ length: Math.max(0, ...Object.values(layer)) + 1 }, () => []);
  nodes.forEach(n => rows[layer[n.id]].push({ key: n.id, node: n }));
  // An edge that skips rows passes through a placeholder in each, so it runs between the boxes, not across them.
  edges.forEach((e, i) => {
    e.path = [e.from];
    for (let l = layer[e.from] + 1; l < layer[e.to]; l++) {
      rows[l].push({ key: '~' + i + '~' + l });
      e.path.push('~' + i + '~' + l);
    }
    e.path.push(e.to);
  });
  const up = {};
  const down = {};
  edges.forEach(e => e.path.slice(1).forEach((k, j) => {
    (up[k] = up[k] || []).push(e.path[j]);
    (down[e.path[j]] = down[e.path[j]] || []).push(k);
  }));
  const pos = {};
  const place = row => row.forEach((it, i) => { pos[it.key] = i; });
  rows.forEach(place);
  const bary = (it, nb) => {
    const ns = nb[it.key] || [];
    return ns.length ? ns.reduce((s, k) => s + pos[k], 0) / ns.length : pos[it.key];
  };
  for (let sweep = 0; sweep < 6; sweep++) {   // down, up, down...: fewer crossings each time
    const nb = sweep % 2 ? down : up;
    (sweep % 2 ? rows.slice().reverse() : rows).forEach(row => {
      const key = Object.fromEntries(row.map(it => [it.key, bary(it, nb)]));
      row.sort((a, b) => key[a.key] - key[b.key]);
      place(row);
    });
  }
  const width = it => it.node ? G.w : G.vw;
  const rowWidth = row => row.reduce((s, it) => s + width(it), 0) + G.gapX * Math.max(0, row.length - 1);
  const W = Math.max(...rows.map(rowWidth)) + 2 * G.padX;
  const xy = {};
  rows.forEach((row, l) => {
    let x = (W - rowWidth(row)) / 2;
    row.forEach(it => {
      xy[it.key] = { x, y: G.padY + l * (G.h + G.gapY), w: width(it) };
      x += width(it) + G.gapX;
    });
  });
  return { edges, xy, W, H: 2 * G.padY + rows.length * (G.h + G.gapY) - G.gapY, implied, anc, byId, deps };
}

function edgePath(path, xy) {
  const pts = [];
  path.forEach((k, i) => {
    const p = xy[k];
    const cx = p.x + p.w / 2;
    if (i > 0) pts.push([cx, p.y, true]);
    if (i < path.length - 1) pts.push([cx, p.y + G.h, false]);
  });
  let d = 'M' + pts[0][0] + ',' + pts[0][1];
  for (let i = 1; i < pts.length; i++) {
    const [x1, y1] = pts[i - 1];
    const [x2, y2, arriving] = pts[i];
    const m = (y2 - y1) / 2;
    d += arriving ? ' C' + x1 + ',' + (y1 + m) + ' ' + x2 + ',' + (y2 - m) + ' ' + x2 + ',' + y2 : ' L' + x2 + ',' + y2;
  }
  return d;
}

const APPROVAL_TEXT = { ALWAYS: 'Checkpoint: a person approves its result', ON_HIGH_IMPACT: 'Checkpoint when the change is high impact' };

function nodeDetails(n, label) {
  const lines = [label + (label === n.id ? '' : ' (' + n.id + ')'), 'Agent: ' + n.agent, 'Status: ' + words(n.status)
    + (n.executions ? ' · run ' + n.executions + 'x · attempt ' + n.attempts + ' of ' + n.maxAttempts : '')];
  lines.push('Depends on: ' + ((n.dependsOn || []).join(', ') || 'nothing (starts first)'));
  if (n.reopens) lines.push('On failure: reopens ' + n.reopens + ' with the findings');
  if (APPROVAL_TEXT[n.approval]) lines.push(APPROVAL_TEXT[n.approval]);
  if ((n.gates.entry || []).length) lines.push('Entry gates: ' + n.gates.entry.join(', '));
  if ((n.gates.exit || []).length) lines.push('Exit gates: ' + n.gates.exit.join(', '));
  if (n.addedByReplanning) lines.push('Added during the run by re-planning');
  if (n.usedFallback) lines.push('Ran on its fallback agent');
  if (n.lastError && n.status === 'FAILED') lines.push('Last error: ' + n.lastError.slice(0, 300));
  return lines.join('\n');
}

// focus: the stage being hovered or focused, kept across the refresh every few seconds.
function graphView(g, artifacts, activity, focus) {
  const tasks = taskTitles(artifacts);
  const L = layoutGraph(g.nodes);
  const latest = Object.fromEntries((activity || []).map(f => [f.stage, f.entries[f.entries.length - 1]]));
  const svg = svgEl('svg', { width: L.W, height: L.H, class: 'graph-edges', 'aria-hidden': 'true' });
  const defs = svgEl('defs');
  ['arrow', 'arrow-back'].forEach(id => {
    const m = svgEl('marker', { id: 'g-' + id, viewBox: '0 0 10 10', refX: 9, refY: 5, markerWidth: 7, markerHeight: 7,
      orient: 'auto-start-reverse' });
    m.append(svgEl('path', { d: 'M0,0 L10,5 L0,10 z', class: id }));
    defs.append(m);
  });
  svg.append(defs);
  const edgeEls = L.edges.map(e => {
    const p = svgEl('path', { d: edgePath(e.path, L.xy), class: 'edge', 'marker-end': 'url(#g-arrow)' });
    p.dataset.from = e.from;
    p.dataset.to = e.to;
    svg.append(p);
    return p;
  });
  // Failure loops: a gate that fails sends its findings back up to the stage it names, which runs again.
  g.nodes.filter(n => n.reopens && L.xy[n.reopens]).forEach(n => {
    const s = L.xy[n.id];
    const t = L.xy[n.reopens];
    // Leave from the side away from the target's centre, so the loop goes round the boxes, not through them.
    const left = s.x + s.w / 2 < t.x + t.w / 2 - 1;
    const sx = left ? s.x : s.x + s.w;
    const sy = s.y + G.h / 2;
    const tx = left ? t.x : t.x + t.w;
    const ty = t.y + G.h / 2;
    const bulge = (left ? -1 : 1) * Math.min(G.gapX + 6, 14 + Math.abs(sy - ty) / 10);   // stays in the gap beside it
    const p = svgEl('path', { d: 'M' + sx + ',' + sy + ' C' + (sx + bulge) + ',' + sy + ' ' + (tx + bulge) + ',' + ty + ' ' + tx + ',' + ty,
      class: 'edge back', 'marker-end': 'url(#g-arrow-back)' });
    p.dataset.from = n.id;
    p.dataset.to = n.reopens;
    svg.append(p);
    edgeEls.push(p);
  });

  const boxes = {};
  const canvas = el('div', { class: 'graph-canvas', style: 'width:' + L.W + 'px;height:' + L.H + 'px' }, svg);
  g.nodes.forEach(n => {
    const p = L.xy[n.id];
    const label = stageLabel(n.id, tasks);
    const now = n.status === 'RUNNING' && latest[n.id] ? latest[n.id].text : '';
    const sub = [n.agent, n.executions > 1 ? 'run ' + n.executions + 'x' : null].filter(Boolean).join(' · ');
    const box = el('div', { class: 'gnode ' + n.status + (n.addedByReplanning ? ' replanned' : ''), tabindex: 0,
      role: 'img', 'aria-label': nodeDetails(n, label).replaceAll('\n', '. '),
      title: nodeDetails(n, label) + (now ? '\nNow: ' + now : ''),
      style: 'left:' + p.x + 'px;top:' + p.y + 'px;width:' + G.w + 'px;height:' + G.h + 'px' },
      el('span', { class: 'icon', 'aria-hidden': 'true' }, n.status === 'RUNNING' ? el('span', { class: 'pulse' }) : ICONS[n.status] || '○'),
      el('div', { class: 'label' }, el('div', { class: 'name' }, label), el('div', { class: 'sub' }, now || sub)),
      APPROVAL_TEXT[n.approval] ? el('span', { class: 'gate', title: APPROVAL_TEXT[n.approval], 'aria-hidden': 'true' },
        n.approval === 'ALWAYS' ? '◆' : '◇') : null);
    box.dataset.id = n.id;
    boxes[n.id] = box;
    canvas.append(box);
  });

  // Hover or focus a stage: light up everything it waits for and everything waiting for it.
  const highlight = id => {
    focus.id = id;
    const related = id ? new Set([id, ...L.anc[id], ...g.nodes.filter(n => L.anc[n.id].has(id)).map(n => n.id)]) : null;
    canvas.classList.toggle('focused', !!id);
    Object.entries(boxes).forEach(([k, b]) => {
      b.classList.toggle('related', !!related && related.has(k));
      b.classList.toggle('current', k === id);
    });
    edgeEls.forEach(p => p.classList.toggle('related', !!related && related.has(p.dataset.from) && related.has(p.dataset.to)));
  };
  Object.entries(boxes).forEach(([id, b]) => {
    b.addEventListener('mouseenter', () => highlight(id));
    b.addEventListener('focus', () => highlight(id));
  });
  canvas.addEventListener('mouseleave', () => highlight(null));
  canvas.addEventListener('focusout', e => { if (!canvas.contains(e.relatedTarget)) highlight(null); });
  if (focus.id && boxes[focus.id]) highlight(focus.id);

  const parallel = new Set(g.nodes.map(n => L.xy[n.id].y)).size < g.nodes.length;
  return el('div', {},
    el('div', { class: 'graph-scroll' }, canvas),
    el('p', { class: 'muted small graph-legend' },
      el('span', {}, '↓ must finish first'), el('span', { class: 'leg-back' }, '⤴ dashed: reopened when a later gate fails'),
      el('span', {}, '◆ a person approves'), el('span', {}, '◇ a person approves if the change is high impact'),
      el('span', { class: 'leg-replanned' }, 'dashed box: added by re-planning'),
      parallel ? el('span', {}, 'side by side: may run in parallel') : null,
      L.implied ? el('span', {}, L.implied + ' implied dependenc' + (L.implied === 1 ? 'y' : 'ies') + ' not drawn; hover a stage for all') : null));
}

async function showRun(runId) {
  const header = el('div');
  const banner = el('div');
  const checkpoints = el('div');
  const stages = el('div');
  const working = el('div');
  const tabBody = el('div');
  let pendingKey = null;
  let tab = 'activity';
  let title = runId;
  api('/runs').then(list => { const r = list.find(x => x.runId === runId); if (r) title = r.title; }).catch(() => {});

  const tabs = ['activity', 'agents', 'usage', 'files', 'report'];
  const tabButtons = tabs.map(t => el('button', {
    class: 'tab', role: 'tab', 'aria-selected': String(t === tab),
    onclick: () => { tab = t; tabButtons.forEach(b => b.setAttribute('aria-selected', String(b.dataset.tab === tab))); renderTab(); }
  }, { activity: 'Activity', agents: 'Agent log', usage: 'Usage & cost', files: 'Files', report: 'Report' }[t]));
  tabButtons.forEach((b, i) => { b.dataset.tab = tabs[i]; });

  // Progress as the dependency graph (default) or grouped by phase; the choice is remembered.
  let progressView = localStorage.getItem('progressView') === 'phases' ? 'phases' : 'graph';
  const focus = { id: null };
  let lastActivity = [];
  const viewButtons = [['graph', 'Dependency graph'], ['phases', 'Phases']].map(([v, text]) => el('button', {
    class: 'secondary small-button', 'aria-pressed': String(v === progressView), onclick: () => {
      progressView = v;
      localStorage.setItem('progressView', v);
      viewButtons.forEach(b => b.setAttribute('aria-pressed', String(b.dataset.view === v)));
      renderProgress();
    }
  }, text));
  viewButtons.forEach((b, i) => { b.dataset.view = ['graph', 'phases'][i]; });

  async function renderProgress() {
    if (progressView === 'phases' || !state) {
      if (state) stages.replaceChildren(pipeline(state, artifacts, lastActivity));
      return;
    }
    try {
      const g = await api('/runs/' + runId + '/graph');
      const before = stages.querySelector('.graph-scroll');
      const left = before ? before.scrollLeft : 0;
      const focused = stages.contains(document.activeElement) && document.activeElement.dataset.id;
      stages.replaceChildren(graphView(g, artifacts, lastActivity, focus));
      const after = stages.querySelector('.graph-scroll');
      if (after) after.scrollLeft = left;
      const again = focused && [...stages.querySelectorAll('.gnode')].find(b => b.dataset.id === focused);
      if (again) again.focus({ preventScroll: true });
    } catch (e) {
      stages.replaceChildren(el('p', { class: 'muted small' }, 'The graph is not available for this run (' + e.message
        + '); showing phases.'), pipeline(state, artifacts, lastActivity));
    }
  }

  const chat = runChat(runId);
  view.replaceChildren(
    el('section', { class: 'panel' }, header),
    banner,
    checkpoints,
    el('section', { class: 'panel' }, el('div', { class: 'row progress-head' }, el('h2', { class: 'grow' }, 'Progress'),
      el('div', { class: 'view-switch', role: 'group', 'aria-label': 'Show progress as' }, viewButtons)), stages),
    working,
    el('section', { class: 'panel' }, el('div', { class: 'tabs', role: 'tablist' }, tabButtons), tabBody),
    chat.node);

  let state = null;
  let artifacts = {};
  let runModels = null;

  async function renderTab() {
    try {
      if (tab === 'activity') {
        const audit = await api('/runs/' + runId + '/audit?limit=200');
        // A fixed-size box that scrolls, newest first. The page refreshes every few seconds: keep the reader's
        // place, unless they are at the top, where new events appear.
        const previous = tabBody.querySelector('.activity-log');
        const offset = previous ? previous.scrollTop : 0;
        const log = el('div', { class: 'activity-log', role: 'log', 'aria-label': 'Activity, newest first', tabindex: 0 },
          ...audit.slice().reverse().map(eventRow));
        tabBody.replaceChildren(el('p', { class: 'muted small' }, 'Latest ' + audit.length + ' events, newest first.'), log);
        log.scrollTop = offset;
      } else if (tab === 'agents') {
        const feeds = await api('/runs/' + runId + '/activity?limit=300');
        const tasks = taskTitles(artifacts);
        tabBody.replaceChildren(feeds.length
          ? el('div', {}, el('p', { class: 'muted small' }, 'Every step of each stage\'s latest run: model calls, files read and ' +
              'written, searches and test runs. Contents and prompts are not shown here; open a file from the Files tab.'),
            el('div', { class: 'agents' }, feeds.map(f => agentCard(f, tasks, runId))))
          : el('p', { class: 'muted' }, 'No agent has run yet in this version of the console.'));
      } else if (tab === 'usage') {
        tabBody.replaceChildren(usageTable(await api('/runs/' + runId + '/usage')));
      } else if (tab === 'files') {
        const files = await api('/runs/' + runId + '/tree');
        const viewer = el('pre', {}, files.length ? 'Choose a file.' : 'The workspace is empty so far.');
        const list = el('div', { class: 'file-list' });
        files.forEach(f => {
          const link = el('button', {
            class: 'file-link', type: 'button', onclick: async () => {
              list.querySelectorAll('.active').forEach(a => a.classList.remove('active'));
              link.classList.add('active');
              viewer.textContent = 'Loading...';
              try { viewer.textContent = await api('/runs/' + runId + '/files?path=' + encodeURIComponent(f.path)); }
              catch (e) { viewer.textContent = e.message; }
            }
          }, f.path);
          list.append(link);
        });
        tabBody.replaceChildren(el('p', { class: 'muted small' }, files.length + ' files in the run\'s staging workspace. ' +
          'Nothing reaches the target folder until the release is approved.'), el('div', { class: 'files' }, list, viewer));
      } else {
        tabBody.replaceChildren(markdown(await api('/runs/' + runId + '/report')));
      }
    } catch (e) {
      tabBody.replaceChildren(el('p', { class: 'error' }, e.message));
    }
  }

  async function refresh() {
    try {
      [state, artifacts, runModels] = await Promise.all([api('/runs/' + runId), api('/runs/' + runId + '/artifacts').catch(() => ({})),
        api('/runs/' + runId + '/models').catch(() => null)]);
      useSpec(artifacts.spec);
    } catch (e) {
      header.replaceChildren(el('p', { class: 'error' }, e.message));
      return;
    }
    renderHeader();
    const activity = await api('/runs/' + runId + '/activity?limit=14').catch(() => []);
    lastActivity = activity;
    await renderProgress();
    const live = activity.filter(f => f.status === 'RUNNING');
    const tasks = taskTitles(artifacts);
    working.replaceChildren(...(live.length ? [el('section', { class: 'panel' },
      el('h2', {}, 'Agents at work (' + live.length + ')'),
      el('div', { class: 'agents' }, live.map(f => agentCard(f, tasks, runId))))] : []));
    const pending = await api('/runs/' + runId + '/approvals').catch(() => []);
    document.title = (pending.length ? '● Decision needed · ' : '') + BASE_TITLE;
    banner.replaceChildren(...statusBanner(state, pending));
    chat.update(state, pending);
    const key = pending.map(p => p.stage + ':' + JSON.stringify(p.reasons)).join('|');
    if (key !== pendingKey) {
      pendingKey = key;
      checkpoints.replaceChildren(...pending.map(p => checkpoint(runId, p, Object.keys(state.stages), refresh, chat.askAbout)));
    }
    if (tab === 'activity' || tab === 'usage' || tab === 'agents') renderTab();
  }

  function renderHeader() {
    const actions = [];
    if (['RUNNING', 'CREATED', 'PAUSED_FOR_APPROVAL'].includes(state.status)) {
      actions.push(el('button', {
        class: 'danger', onclick: async () => {
          try {
            const by = who();
            const reason = prompt('Why stop this run? It is recorded in the audit log. The run can be resumed later.', 'manual stop');
            if (reason === null) return;
            await api('/runs/' + runId + '/stop?by=' + encodeURIComponent(by) + '&reason=' + encodeURIComponent(reason), { method: 'POST' });
            refresh();
          } catch (e) { alert(e.message); }
        }
      }, 'Stop safely'));
    }
    if (['SAFE_STOPPED', 'FAILED'].includes(state.status)) {
      actions.push(el('button', {
        onclick: async () => {
          try {
            await api('/runs/' + runId + '/resume?by=' + encodeURIComponent(who()), { method: 'POST' });
            setTimeout(refresh, 800);
          } catch (e) { alert(e.message); }
        }
      }, state.status === 'FAILED' ? 'Recover and resume' : 'Resume'));
    }
    if (state.live && state.status !== 'COMPLETED') {
      actions.push(el('button', { class: 'secondary', onclick: () => changeModels(runId) }, 'Change models'));
    }
    header.replaceChildren(
      el('div', { class: 'muted small' }, el('a', { href: '#/' }, '← All runs')),
      el('div', { class: 'row', style: 'margin: 6px 0' }, el('h1', { class: 'grow' }, title), badge(state.status), ...actions),
      el('div', { class: 'muted small' }, runId, ' · started ', ago(state.startedAt), ' · ',
        state.repository ? el('a', { href: 'https://github.com/' + state.repository, target: '_blank', rel: 'noopener' }, state.repository)
          : 'target ' + state.targetPath,
        ' · releases by ', state.releaseMode === 'pull-request' ? 'pull request' : 'copying to the folder',
        state.promotion && state.promotion.url ? el('span', {}, ' · ', el('a', { href: state.promotion.url, target: '_blank', rel: 'noopener' },
          'PR #' + state.promotion.number)) : null),
      modelsStrip(state, runModels));
  }

  await refresh();
  renderTab();
  timer = setInterval(refresh, 3000);
}

// Changing models while a run is under way: stages started from now on use the new choice, retries included.
async function changeModels(runId) {
  let by;
  try { by = who(); } catch (e) { alert(e.message); return; }
  let current, options;
  try {
    [current, options] = await Promise.all([api('/runs/' + runId + '/models'), api('/runs/models')]);
  } catch (e) { alert('Model options unavailable: ' + e.message); return; }
  const box = el('dialog', { class: 'model-dialog', 'aria-label': 'Change models' });
  const message = el('div', { class: 'small' });
  const list = el('datalist', { id: 'run-model-suggestions' },
    [...new Set([...Object.values(options.defaults), ...Object.values(current.models)])].map(v => el('option', { value: v })),
    options.allowedProviders.includes('github') ? el('option', { value: 'github:openai/gpt-4.1' }) : null,
    options.allowedProviders.includes('claude-code') ? el('option', { value: 'claude-code:claude-sonnet-5-5', label: 'Claude subscription, via Claude Code' }) : null,
    (options.localModels || []).map(v => el('option', { value: v, label: v + ' (local)' })));
  const inputs = {};
  const rows = options.roles.map(role => {
    const waiting = current.pending[role];
    inputs[role] = el('input', { list: 'run-model-suggestions', size: 34, 'aria-label': role + ' model',
      value: waiting !== undefined ? waiting : (current.chosen[role] || ''), placeholder: 'default: ' + current.defaults[role] });
    return el('div', { class: 'row' }, el('span', { style: 'min-width: 150px' }, role), inputs[role],
      waiting !== undefined ? el('span', { class: 'muted small' }, 'change waiting') : null);
  });
  const every = el('input', { list: 'run-model-suggestions', size: 34, placeholder: 'sets every agent below', 'aria-label': 'Model for every agent',
    oninput: () => Object.values(inputs).forEach(i => { i.value = every.value; }) });
  const save = el('button', { onclick: async () => {
    const changes = {};
    for (const role of options.roles) {
      const was = current.pending[role] !== undefined ? current.pending[role] : (current.chosen[role] || '');
      const now = inputs[role].value.trim();
      if (now !== was) changes[role] = now;
    }
    if (!Object.keys(changes).length) { box.close(); return; }
    try {
      await api('/runs/' + runId + '/models?by=' + encodeURIComponent(by), { method: 'PUT',
        headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(changes) });
      box.close();
    } catch (e) { message.className = 'small error'; message.textContent = e.message; }
  } }, 'Save');
  box.append(el('div', { class: 'stack' },
    el('h2', {}, 'Change models for this run'),
    el('p', { class: 'muted small' }, 'Stages that start from now on use these models, retries included. A stage that is running ' +
      'keeps the model it started with, and approved work (requirements, design, plan, finished tasks) is not redone. ' +
      'Leave a field empty for the default. Allowed providers: ' + options.allowedProviders.join(', ') + '. The change is recorded in the audit log.'),
    list, el('div', { class: 'row' }, el('strong', { style: 'min-width: 150px' }, 'every agent'), every), ...rows, message,
    el('div', { class: 'row' }, save, el('button', { class: 'secondary', onclick: () => box.close() }, 'Cancel'))));
  box.addEventListener('close', () => box.remove());
  document.body.append(box);
  box.showModal();
}

// The run's model per agent, prominently: name and how it is paid for, plus changes waiting for the next stage.
function modelsStrip(state, info) {
  if (!state.live) return el('div', { class: 'models-strip' }, el('span', { class: 'muted small' }, 'Replay run: recorded output, no model is called.'));
  if (!info) return el('div', { class: 'models-strip' }, el('span', { class: 'muted small' }, 'Models: ', Object.values(state.models || {}).join(', ') || 'configured defaults'));
  const roles = Object.keys(info.models);
  const distinct = [...new Set(Object.values(info.models))];
  const pending = info.pending || {};
  const waiting = Object.keys(pending).length ? el('div', { class: 'small notice' }, 'Change waiting, applies to the next stage: ',
    Object.entries(pending).map(([r, m]) => el('span', { class: 'role-model' }, words(r).replace('-', ' ') + ' → ',
      m ? modelChip(m) : el('em', {}, 'default ' + modelName(String(info.defaults[r] || '').split(':').slice(1).join(':'))))))
    : null;
  if (distinct.length === 1) {
    return el('div', { class: 'models-strip' }, el('span', { class: 'label' }, 'Every agent uses'), modelChip(distinct[0]),
      Object.keys(info.chosen || {}).length ? null : el('span', { class: 'muted small' }, '(configured default)'), waiting);
  }
  return el('div', { class: 'models-strip' }, el('span', { class: 'label' }, 'Models'),
    roles.map(r => el('span', { class: 'role-model' }, el('span', { class: 'muted small' }, r.replace('-', ' ')), modelChip(info.models[r],
      info.chosen && info.chosen[r] ? null : 'default'))), waiting);
}

function statusBanner(state, pending) {
  const pr = state.promotion && state.promotion.url ? state.promotion : null;
  if (pending.length === 1 && pending[0].stage === 'merge' && pr) {
    return [el('div', { class: 'banner', role: 'status' }, el('span', { class: 'dot' }),
      el('div', { class: 'grow' }, el('strong', {}, 'Waiting for pull request #' + pr.number + ' to be merged on GitHub'),
        el('div', { class: 'small muted' }, 'CI runs on the PR. Merging it releases ' + (pr.version || 'the change') +
          ' and completes the run; closing it stops the release. This page updates on its own.')),
      el('a', { class: 'button', href: pr.url, target: '_blank', rel: 'noopener' }, 'Open on GitHub'))];
  }
  if (pending.length) {
    return [el('div', { class: 'banner', role: 'status' }, el('span', { class: 'dot' }),
      el('div', { class: 'grow' }, el('strong', {}, 'Waiting for your decision: ' + pending.map(p => p.stage).join(', ')),
        el('div', { class: 'small muted' }, 'The run is paused at this checkpoint until a person decides.')),
      el('button', { class: 'secondary', onclick: () => document.getElementById('cp-' + pending[0].stage)?.scrollIntoView() }, 'Review'))];
  }
  if (state.status === 'FAILED' || state.status === 'SAFE_STOPPED') {
    return [el('div', { class: 'banner bad', role: 'status' }, el('span', { class: 'dot' }),
      el('div', {}, el('strong', {}, state.status === 'FAILED' ? 'The run failed' : 'The run is stopped'),
        el('div', { class: 'small' }, state.statusReason || ''),
        el('div', { class: 'small muted' }, state.status === 'FAILED'
          ? 'Fix the cause, then "Recover and resume": failed stages run again, everything that succeeded is kept.'
          : 'Resume continues from where it stopped.')))];
  }
  if (state.status === 'COMPLETED') {
    return [el('div', { class: 'banner ok', role: 'status' }, el('span', { class: 'dot' }),
      el('div', {}, el('strong', {}, pr ? 'Released: pull request #' + pr.number + ' was merged' : 'Completed'),
        el('div', { class: 'small' }, pr
          ? 'The deploy workflow publishes the image for ' + (pr.version || 'this version') + ' from ' + (pr.repository || 'the repository') + '.'
          : 'The release was approved and written to ' + state.targetPath)),
      pr ? el('a', { class: 'button secondary', href: pr.url, target: '_blank', rel: 'noopener' }, 'Pull request') : null)];
  }
  return [];
}

// ---- activity and usage -----------------------------------------------------------------------------

const EVENT_TEXT = {
  'run.created': () => 'Run created',
  'models.change_requested': e => 'Model change requested by ' + String(e.actor || '').replace('human:', '') + ': ' + modelChanges(e.details.changes),
  'models.changed': e => 'Models changed for the next stages: ' + modelChanges(e.details.changes), 'run.started': () => 'Run started', 'run.resumed': () => 'Run resumed',
  'run.recovered': e => 'Run recovered: ' + (e.details.stages || []).length + ' stage(s) reopened',
  'stage.started': e => e.stage + ' started' + (e.details.attempt > 1 ? ' (attempt ' + e.details.attempt + ')' : ''),
  'stage.output': e => e.stage + ': ' + (e.details.summary || ''),
  'stage.succeeded': e => e.stage + ' succeeded',
  'stage.agent_error': e => e.stage + ' error: ' + (e.details.error || ''),
  'stage.attempt_failed': e => e.stage + ' attempt failed: ' + (e.details.reason || ''),
  'gate.exit_passed': e => e.stage + ' passed its checks', 'gate.exit_failed': e => e.stage + ' failed its checks: ' + (e.details.failures || []).join('; '),
  'policy.evaluated': e => 'Policy on ' + e.stage + ': ' + (e.details.findings || []).join('; '),
  'change.blocked': e => 'Policy blocked a change in ' + e.stage, 'change.conflict': e => e.stage + ': edits conflicted with a parallel task; retrying on current code',
  'approval.requested': e => e.stage + ' is waiting for a decision',
  'approval.approve': e => e.stage + ' approved' + (e.details.comment ? ': "' + e.details.comment + '"' : ''),
  'approval.reject': e => e.stage + ' rejected: "' + (e.details.comment || '') + '"',
  'approval.amend': e => e.stage + ' amended: "' + (e.details.amendment || '') + '"',
  'replan.inserted': e => 'Re-plan: inserted ' + e.details.inserted + ' before ' + e.stage,
  'replan.expanded': e => 'Plan expanded into ' + (e.details.tasks || []).length + ' task stage(s)',
  'replan.reopened': e => 'Re-plan: reopened ' + e.stage, 'replan.stale': e => e.stage + ' will re-run: its inputs changed',
  'workspace.changed': e => e.stage + ' changed ' + (e.details.files || []).length + ' file(s)',
  'workspace.rolled_back': e => e.stage + ' rolled back: ' + (e.details.reason || ''),
  'run.safe_stop': e => 'Safe stop: ' + (e.details.reason || ''), 'killswitch.engaged': () => 'Kill switch engaged',
  'killswitch.cleared': () => 'Kill switch cleared', 'provider.unavailable': e => 'Model provider unavailable: ' + (e.details.reason || ''),
  'fallback.refused': e => e.stage + ': recorded fallback refused (upstream ran live)',
  'release.promoted': e => e.details.url ? 'Release proposed as pull request #' + e.details.number + ' (' + e.details.branch + ')'
    : 'Release copied to ' + (e.details.target || 'the target'),
  'release.promotion_refused': e => 'Release refused: ' + (e.details.reason || ''),
  'retry.scheduled': e => e.stage + ': retrying (attempt ' + e.details.nextAttempt + ')'
};

function eventRow(e) {
  const actor = String(e.actor || '');
  const kind = actor.startsWith('human:') ? 'human' : actor.startsWith('agent:') ? 'agent' : 'system';
  const text = (EVENT_TEXT[e.action] || (() => e.action + (e.stage ? ' · ' + e.stage : '')))(e);
  const bad = /failed|error|blocked|safe_stop|unavailable|refused|reject/.test(e.action);
  return el('div', { class: 'event ' + kind + (bad ? ' bad' : '') },
    el('span', { class: 'time', title: e.ts }, new Date(e.ts).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })),
    el('span', { class: 'mark', 'aria-hidden': 'true' }, kind === 'human' ? '◆' : kind === 'agent' ? '●' : '·'),
    el('div', {}, String(text).slice(0, 400), el('div', { class: 'who' }, actor.replace('human:', 'you · ').replace('agent:', 'agent · '))));
}

function usageTable(rows) {
  if (!rows.length) return el('p', { class: 'muted' }, 'No model calls yet.');
  let total = 0, priced = true;
  const body = rows.map(r => {
    const c = cost(r);
    if (c === null) priced = false; else total += c;
    return el('tr', {}, el('td', {}, r.stage), el('td', { class: 'muted small' }, r.model),
      el('td', { class: 'num' }, fmt(r.turns)), el('td', { class: 'num' }, fmt(r.in)), el('td', { class: 'num' }, fmt(r.cacheRead)),
      el('td', { class: 'num' }, fmt(r.cacheWrite)), el('td', { class: 'num' }, fmt(r.out)), el('td', { class: 'num' }, c === null ? '—' : money(c)));
  });
  return el('div', {},
    el('table', {}, el('thead', {}, el('tr', {}, ['Stage', 'Model', 'Turns', 'Input', 'Cache read', 'Cache write', 'Output', '≈ Cost']
      .map((h, i) => el('th', { class: i > 1 ? 'num' : '' }, h)))), el('tbody', {}, body),
      el('tfoot', {}, el('tr', {}, el('td', { colspan: 7 }, el('strong', {}, 'Total')), el('td', { class: 'num' }, el('strong', {}, money(total)))))),
    el('p', { class: 'muted small' }, 'Estimate from recorded tokens at Claude Opus 5.5 list prices (input $4, output $20, cache read $0.20, ' +
      'cache write $5 per million tokens); local Ollama models cost $0' + (priced ? '' : '; GitHub Models usage is not priced') + '. Failed attempts that ' +
      'produced no output are not included. Your Console shows the exact amount.'));
}

// ---- an agent's transcript --------------------------------------------------------------------------

// Everything one stage execution exchanged with its model, in order: what it was asked, how it reasoned
// (summaries, where the provider gives them), each tool call and its result, and what it answered.
async function showTranscript(runId, stage, execution) {
  const box = el('dialog', { class: 'transcript-dialog', 'aria-label': 'Transcript of ' + stage });
  const body = el('div', { class: 'transcript' }, el('p', { class: 'muted' }, 'Loading...'));
  const picker = el('select', { 'aria-label': 'Which run of this stage' });
  const load = async which => {
    try {
      const t = await api('/runs/' + runId + '/transcript?stage=' + encodeURIComponent(stage) + '&execution=' + which);
      picker.replaceChildren(...Array.from({ length: t.executions }, (_, i) => el('option', { value: i + 1, selected: i + 1 === t.execution }, 'run ' + (i + 1))));
      body.replaceChildren(...(t.entries.length ? t.entries.map(transcriptEntry)
        : [el('p', { class: 'muted' }, 'No transcript for this run of the stage. Runs from before transcripts existed, and stages that use no model, have none.')]));
    } catch (e) { body.replaceChildren(el('p', { class: 'error' }, e.message)); }
  };
  picker.addEventListener('change', () => load(picker.value));
  box.append(el('div', { class: 'head' }, el('strong', { class: 'grow' }, 'Transcript · ' + stage), picker,
    el('button', { class: 'secondary', onclick: () => box.close() }, 'Close')), body);
  box.addEventListener('close', () => box.remove());
  document.body.append(box);
  box.showModal();
  await load(execution);
}

function transcriptEntry(e) {
  const when = el('span', { class: 'time' }, e.ts ? clock(e.ts) : '');
  const long = (label, text, open) => el('details', open ? { open: true } : {}, el('summary', {}, label), el('pre', {}, text || ''));
  switch (e.kind) {
    case 'request': return el('div', { class: 't-entry t-request' }, when, el('strong', {}, 'Asked ' + (e.model || 'the model')),
      e.replyShape ? el('span', { class: 'muted small' }, ' for a ' + e.replyShape) : null,
      e.tools ? el('div', { class: 'muted small' }, 'Tools: ' + e.tools.join(', ') + (e.maxTurns ? ' · up to ' + e.maxTurns + ' turns' : '')) : null,
      long('Role prompt', e.system), long('Brief', e.brief, true));
    case 'thinking': return el('div', { class: 't-entry t-thinking' }, when, el('strong', {}, 'Reasoning summary' + (e.turn ? ', turn ' + e.turn : '')),
      el('div', { class: 'text' }, e.text));
    case 'turn': return el('div', { class: 't-entry t-turn' }, when, el('strong', {}, 'Turn ' + e.turn), el('div', { class: 'text' }, e.text));
    case 'tool_call': {
      const args = Object.entries(e.args || {});
      const short = args.filter(([, v]) => String(v).length <= 160);
      const big = args.filter(([, v]) => String(v).length > 160);
      return el('div', { class: 't-entry t-call' }, when, el('strong', {}, '→ ' + e.tool),
        short.length ? el('span', { class: 'mono small' }, ' ' + short.map(([k, v]) => k + '=' + v).join('  ')) : null,
        ...big.map(([k, v]) => long(k + ' (' + String(v).split('\n').length + ' lines)', v)));
    }
    case 'tool_result': {
      const text = String(e.text || '');
      const first = text.split('\n')[0];
      return el('div', { class: 't-entry t-result' + (/^(ERROR|REJECTED)/.test(text) ? ' bad' : '') }, when,
        el('span', { class: 'small' }, '← ' + e.tool + ': ' + first.slice(0, 200)),
        text.includes('\n') || text.length > 200 ? long('Full result (' + text.split('\n').length + ' lines)', text) : null);
    }
    case 'reply': return el('div', { class: 't-entry t-reply' }, when, el('strong', {}, 'Reply from ' + e.model),
      el('span', { class: 'muted small' }, ' · ' + fmt(e.inputTokens) + ' in / ' + fmt(e.outputTokens) + ' out'), long('Content', e.text, true));
    case 'done': return el('div', { class: 't-entry t-reply' }, when, el('strong', {}, 'Finished after ' + e.turns + ' turn(s)'),
      el('span', { class: 'muted small' }, ' · ' + e.model + ' · ' + fmt(e.inputTokens) + ' in / ' + fmt(e.outputTokens) + ' out'),
      e.text ? el('div', { class: 'text' }, e.text) : null);
    case 'error': return el('div', { class: 't-entry t-result bad' }, when, el('strong', {}, 'Failed: '), e.message);
    default: return el('div', { class: 't-entry' }, when, e.kind);
  }
}

// ---- requirement ids, with the requirement on hover ------------------------------------------------

// The open run's requirements by id (functional and non-functional), from its approved specification.
let REQUIREMENTS = {};
function useSpec(spec) {
  if (!spec || typeof spec !== 'object') return;
  REQUIREMENTS = {};
  (spec.requirements || []).forEach(r => { REQUIREMENTS[r.id] = r; });
  (spec.nonFunctional || []).forEach(n => { REQUIREMENTS[n.id] = { id: n.id, type: 'non-functional', statement: n.statement, target: n.target }; });
}

// One requirement id; hovering it or focusing it with the keyboard shows the requirement.
function reqRef(id) {
  const r = REQUIREMENTS[id];
  if (!r) return el('span', { class: 'mono', title: 'Not in the approved specification' }, id);
  const meta = [r.type, r.priority].filter(Boolean).join(' · ');
  return el('span', { class: 'req-ref', tabindex: 0, 'aria-label': id + ': ' + r.statement },
    id,
    el('span', { class: 'req-card', role: 'tooltip' },
      el('span', { class: 'req-card-head' }, el('strong', {}, id), meta ? el('span', { class: 'muted' }, meta) : null),
      el('span', { class: 'req-card-text' }, r.statement),
      r.target ? el('span', { class: 'req-card-text muted' }, 'Target: ' + r.target) : null,
      (r.acceptance || []).length ? el('span', { class: 'req-card-list' },
        el('span', { class: 'muted' }, 'Acceptance criteria'),
        el('ul', {}, r.acceptance.map(c => el('li', {}, c)))) : null));
}

function reqRefs(ids) {
  const list = ids || [];
  return list.length ? list.flatMap((id, i) => i ? [' ', reqRef(id)] : [reqRef(id)]) : ['—'];
}

// ---- a pending checkpoint ---------------------------------------------------------------------------

function section(title, ...content) {
  return el('div', {}, el('h3', {}, title), ...content);
}

function renderSpec(spec) {
  return el('div', {},
    section('Requirements (' + (spec.requirements || []).length + ')', ...(spec.requirements || []).map(r => el('div', { class: 'req' },
      el('div', {}, el('span', { class: 'req-id' }, r.id), r.statement, ' ', r.priority ? el('span', { class: 'muted small' }, '(' + r.priority + ')') : null),
      (r.acceptance || []).length ? el('details', {}, el('summary', {}, (r.acceptance || []).length + ' acceptance criteria'),
        el('ul', { class: 'tight small' }, r.acceptance.map(a => el('li', {}, a)))) : null))),
    (spec.nonFunctional || []).length ? section('Non-functional', el('table', {}, el('tbody', {},
      spec.nonFunctional.map(n => el('tr', {}, el('td', { class: 'mono' }, n.id), el('td', {}, n.statement), el('td', { class: 'muted' }, n.target)))))) : null,
    (spec.assumptions || []).length ? el('details', {}, el('summary', {}, (spec.assumptions || []).length + ' assumptions'),
      el('ul', { class: 'tight small' }, spec.assumptions.map(a => el('li', {}, a)))) : null,
    (spec.outOfScope || []).length ? el('details', {}, el('summary', {}, (spec.outOfScope || []).length + ' out of scope'),
      el('ul', { class: 'tight small' }, spec.outOfScope.map(a => el('li', {}, a)))) : null);
}

function renderDesign(design) {
  const flagged = d => /NEEDS REVIEWER APPROVAL|deviation/i.test(d.choice + ' ' + d.topic);
  return el('div', {},
    section('Decisions', el('div', { class: 'cards' }, (design.decisions || []).map(d => el('div', { class: 'card' },
      el('div', {}, el('strong', {}, d.topic), ' ', flagged(d) ? el('span', { class: 'flag' }, 'deviation: your call') : null),
      el('div', { class: 'small' }, d.choice),
      d.rationale ? el('div', { class: 'small muted' }, d.rationale) : null)))),
    section('Components (' + (design.components || []).length + ')', el('table', {}, el('tbody', {},
      (design.components || []).map(c => el('tr', {}, el('td', {}, el('strong', {}, c.name), el('div', { class: 'small muted' }, c.responsibility)),
        el('td', { class: 'small' }, ...reqRefs(c.realizes))))))),
    (design.apiContract || []).length ? el('details', {}, el('summary', {}, design.apiContract.length + ' API lines'),
      el('ul', { class: 'tight small mono' }, design.apiContract.map(a => el('li', {}, a)))) : null,
    (design.dataModel || []).length ? el('details', {}, el('summary', {}, 'Data model'),
      el('ul', { class: 'tight small' }, design.dataModel.map(a => el('li', {}, a)))) : null,
    (design.risks || []).length ? el('details', {}, el('summary', {}, design.risks.length + ' risks'),
      el('table', {}, el('tbody', {}, design.risks.map(r => el('tr', {}, el('td', {}, r.risk), el('td', { class: 'muted small' },
        r.likelihood + ' / ' + r.impact), el('td', { class: 'small' }, r.mitigation)))))) : null);
}

const IN_SCOPE = f => /^(src\/|pom\.xml$|\.gitignore$)/.test(f);

function renderPlan(plan) {
  const filesCell = t => {
    const files = t.files || [];
    const outside = files.filter(f => !IN_SCOPE(f));
    return el('td', { class: 'small' }, files.length + ' file(s)', outside.length ? el('div', {},
      el('span', { class: 'flag', title: 'Outside the implementer\'s write scope: policy will reject: ' + outside.join(', ') },
        outside.length + ' outside write scope')) : null);
  };
  return el('div', {},
    plan.summary ? el('p', { class: 'small' }, plan.summary) : null,
    el('table', {}, el('thead', {}, el('tr', {}, ['Task', 'After', 'Delivers', 'Files'].map(h => el('th', {}, h)))),
      el('tbody', {}, (plan.tasks || []).map(t => el('tr', {},
        el('td', {}, el('strong', {}, t.id + ' ' + t.title), el('div', { class: 'small muted' }, t.description || '')),
        el('td', { class: 'mono small' }, (t.dependsOn || []).join(' ') || '—'),
        el('td', { class: 'small' }, ...reqRefs(t.requirements)),
        filesCell(t))))));
}

function renderChange(runId, key, value) {
  const files = (value.files || []).map(f => [f.slice(0, 1), f.slice(2)]);
  return el('div', {},
    value.note ? el('p', { class: 'small' }, value.note) : null,
    (value.needsApproval || []).length ? section('Flagged by policy', el('ul', { class: 'tight small' },
      value.needsApproval.map(n => el('li', {}, n)))) : null,
    files.length ? section('Files (' + files.length + ')', el('ul', { class: 'tight small' }, files.map(([op, path]) =>
      el('li', {}, el('span', { class: 'mono muted' }, { A: 'added ', M: 'changed ', D: 'deleted ' }[op] || ''), op === 'D' ? path : fileLink(runId, path))))) : null);
}

function renderReadiness(r) {
  return el('div', {},
    section('Release ' + (r.version || ''), el('table', {}, el('tbody', {}, (r.checks || []).map(c => el('tr', {},
      el('td', {}, el('span', { class: c.passed ? 'check-ok' : 'check-bad' }, c.passed ? '✓' : '✕')), el('td', {}, c.name),
      el('td', { class: 'muted small' }, c.detail)))))),
    r.rollbackPlan ? el('p', { class: 'small' }, el('strong', {}, 'Rollback: '), r.rollbackPlan) : null,
    r.releaseNotes ? el('details', {}, el('summary', {}, 'Release notes'), markdown(r.releaseNotes)) : null);
}

function renderDetails(runId, details) {
  const out = [];
  for (const [key, value] of Object.entries(details || {})) {
    if (!value || typeof value !== 'object') continue;
    if (key === 'spec') useSpec(value);
    if (key === 'spec' && !(value.openQuestions || []).length) out.push(renderSpec(value));
    else if (key === 'design') out.push(renderDesign(value));
    else if (key === 'plan') out.push(renderPlan(value));
    else if (key === 'releaseReadiness') out.push(renderReadiness(value));
    else if (key === 'diff') out.push(el('p', { class: 'small muted' }, 'Change: ' + value.filesChanged + ' file(s), +' + value.linesAdded +
      ' / −' + value.linesRemoved + ' lines'));
    else if (key === 'implementation' || key.startsWith('task.')) out.push(renderChange(runId, key, value));
  }
  return out;
}

const CHECKS_TEXT = { passing: 'CI passing', failing: 'CI failing', pending: 'CI running', none: 'no CI checks reported', unknown: 'CI status unknown' };

/** The merge checkpoint is decided on GitHub: show the pull request and its CI, not decision controls. */
function mergeCheckpoint(runId, request) {
  const pr = (request.details || {}).pullRequest || {};
  const status = el('div', { class: 'small' }, 'Reading the pull request from GitHub...');
  const load = () => api('/runs/' + runId + '/pull-request').then(p => {
    status.replaceChildren(
      el('span', { class: 'badge ' + (p.checks === 'failing' ? 's-FAILED' : p.checks === 'passing' ? 's-SUCCEEDED' : 's-RUNNING') },
        CHECKS_TEXT[p.checks] || p.checks || ''),
      ' ', String(p.state || '').toLowerCase(),
      (p.failedChecks || []).length ? el('div', { class: 'error' }, 'Failed: ' + p.failedChecks.join(', ')) : null,
      p.error ? el('div', { class: 'error' }, p.error) : null);
  }).catch(e => status.replaceChildren(el('span', { class: 'error' }, e.message)));
  load();
  const poll = setInterval(() => document.body.contains(status) ? load() : clearInterval(poll), 15000);
  return el('section', { class: 'panel attention', id: 'cp-' + request.stage },
    el('div', { class: 'row' }, el('h2', { class: 'grow', style: 'margin: 0' }, 'Release checkpoint: merge pull request #' + (pr.number || '')),
      el('a', { class: 'button', href: pr.url, target: '_blank', rel: 'noopener' }, 'Review on GitHub')),
    el('p', { class: 'small' }, pr.instructions || ''),
    el('p', { class: 'small muted' }, 'Branch ', el('span', { class: 'mono' }, pr.branch || ''), ' → ', el('span', { class: 'mono' }, pr.base || ''),
      ' · commit ', el('span', { class: 'mono' }, String(pr.commit || '').slice(0, 7))),
    status,
    el('p', { class: 'small muted' }, 'The decision is recorded from GitHub: the person who merges is the approver in the audit log.'));
}

// The run's chat: ask about the run at any time, working, waiting at a checkpoint, stopped or finished. A model
// that can read the run's artifacts, history and code answers; it changes nothing, and the run never reads the
// answers: only decisions move the run. Docked to the side of the run page, open or closed as last left.
function runChat(runId) {
  const base = '/runs/' + runId + '/questions';
  const list = el('div', { class: 'qa-list', 'aria-live': 'polite', tabindex: 0, role: 'log', 'aria-label': 'Questions and answers' });
  const input = el('textarea', { rows: 2, 'aria-label': 'Question about this run',
    placeholder: 'Ask about this run, e.g. "Why did verify fail?" or "Can REQ-5 be proven by a test?"' });
  const status = el('span', { class: 'small' });
  const context = el('div', { class: 'chat-context small' });
  let poll = null;
  let loaded = false;
  // Stuck to the bottom while the reader is there, like a chat; scrolling up to read unsticks it.
  let stick = true;
  list.addEventListener('scroll', () => { stick = list.scrollHeight - list.scrollTop - list.clientHeight < 40; });
  const sizes = new ResizeObserver(() => { if (stick) list.scrollTop = list.scrollHeight; });

  async function load() {
    try {
      const qs = await api(base);
      // Like a chat: stay at the newest message unless the reader has scrolled up to read an earlier one.
      const atBottom = list.scrollHeight - list.scrollTop - list.clientHeight < 40;
      const offset = list.scrollTop;
      const before = list.children.length;
      list.replaceChildren(...(qs.length ? [] : [el('p', { class: 'muted small qa-empty' },
        'No questions yet. Ask anything about this run: what it is doing, why something failed, what a decision would lead to.')]),
        // Each exchange as two messages: the person's question on the right, the assistant's answer on the left.
        ...qs.map(q => el('div', { class: 'qa ' + q.status },
          el('div', { class: 'msg human', role: 'group', 'aria-label': 'Question from ' + (q.by || 'reviewer') },
            el('div', { class: 'msg-meta' }, el('strong', {}, q.by || 'reviewer'), el('span', {}, clock(q.askedAt)),
              q.checkpoint ? el('span', {}, 'while ' + q.checkpoint + ' waited') : null),
            el('div', { class: 'bubble' }, q.question)),
          el('div', { class: 'msg ai' + (q.status === 'failed' ? ' failed' : ''), role: 'group', 'aria-label': 'Answer from the assistant' },
            el('div', { class: 'msg-meta' }, el('span', { class: 'ai-mark', 'aria-hidden': 'true' }, '✦'),
              el('strong', {}, 'Assistant'), modelChip(q.model), q.answeredAt ? el('span', {}, clock(q.answeredAt)) : null),
            el('div', { class: 'bubble' }, q.status === 'pending'
              ? el('span', { class: 'muted small' }, el('span', { class: 'pulse', 'aria-hidden': 'true' }), ' ',
                  'Looking into it (reading the run can take a minute)…')
              : q.status === 'failed'
                ? el('span', { class: 'small' }, 'Not answered: ' + (q.error || 'unknown error'))
                : markdown(q.answer || '')),
            q.status === 'answered' ? el('div', { class: 'msg-note muted small' }, 'Read-only: it changed nothing.') : null))));
      const toBottom = !loaded || atBottom || list.children.length !== before;
      if (toBottom) stick = true;
      list.scrollTop = toBottom ? list.scrollHeight : offset;
      sizes.disconnect();   // answers settle their height after layout (fonts, badges): follow them while stuck
      [list, ...list.children].forEach(c => sizes.observe(c));
      loaded = true;
      clearTimeout(poll);
      if (qs.some(q => q.status === 'pending')) {
        poll = setTimeout(() => { if (document.body.contains(list)) load(); }, 2500);
      }
    } catch (e) {
      status.className = 'small error';
      status.textContent = e.message;
    }
  }

  const ask = el('button', {
    onclick: async () => {
      const question = input.value.trim();
      if (!question) { input.focus(); return; }
      status.className = 'small';
      status.textContent = '';
      ask.disabled = true;
      try {
        await api(base, { method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ question, by: who() }) });
        input.value = '';
        await load();
      } catch (e) {
        status.className = 'small error';
        status.textContent = e.message;
      } finally {
        ask.disabled = false;
      }
    }
  }, 'Ask');
  input.addEventListener('keydown', e => { if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) ask.click(); });

  const panel = el('aside', { class: 'run-chat', 'aria-label': 'Ask about this run', hidden: true },
    el('div', { class: 'chat-head' },
      el('div', { class: 'grow' }, el('strong', {}, 'Ask about this run'),
        el('div', { class: 'muted small' }, 'Answers read the run\'s artifacts, history and code. Read-only; kept with the run.')),
      el('button', { class: 'ghost chat-close', 'aria-label': 'Close the chat', title: 'Close', onclick: () => setOpen(false) }, '×')),
    context, list,
    el('div', { class: 'qa-compose' }, input,
      el('div', { class: 'row' }, ask, el('span', { class: 'muted small' }, 'Ctrl+Enter'), status)));
  const launcher = el('button', { class: 'chat-launcher', 'aria-label': 'Ask about this run', onclick: () => setOpen(true) },
    el('span', { 'aria-hidden': 'true' }, '?'), ' Ask about this run');

  function setOpen(open) {
    panel.hidden = !open;
    launcher.hidden = open;
    document.body.classList.toggle('chat-open', open);
    localStorage.setItem('runChat', open ? 'open' : 'closed');
    if (open) {
      load();
      input.focus({ preventScroll: true });
    }
  }

  // Keeps the line under the title current: what the answers will take into account right now.
  function update(state, pending) {
    if (pending && pending.length) {
      context.className = 'chat-context small waiting';
      context.textContent = 'Waiting for your decision on ' + pending.map(p => p.stage).join(', ')
        + ': answers take it into account.';
    } else {
      context.className = 'chat-context small';
      context.textContent = 'The run is ' + words(state.status)
        + (state.status === 'RUNNING' ? ': answers describe it as it stands when they are read.' : '.');
    }
  }

  setOpen(localStorage.getItem('runChat') === 'open');
  return {
    node: el('div', {}, panel, launcher),
    update,
    // Opens the chat with the start of a question about a checkpoint, for the person to finish.
    askAbout(stage) {
      setOpen(true);
      if (!input.value.trim()) input.value = 'About the ' + stage + ' checkpoint: ';
      input.focus();
      input.setSelectionRange(input.value.length, input.value.length);
    }
  };
}

function checkpoint(runId, request, stageIds, refresh, askAbout) {
  if (request.stage === 'merge' && ((request.details || {}).pullRequest || {}).url) return mergeCheckpoint(runId, request);
  const message = el('div', { class: 'small' });
  const name = 'd-' + request.stage;
  const choice = (value, label, hint) => el('label', { class: 'choice' },
    el('input', { type: 'radio', name, value }), el('strong', {}, label), el('span', { class: 'hint' }, hint));
  const questionsOnly = request.stage === 'clarification';
  const decision = el('div', { class: 'decision', role: 'radiogroup', 'aria-label': 'Decision' },
    choice('APPROVE', 'Approve', questionsOnly ? 'Answer the questions below and continue' : 'Continue the run'),
    choice('REJECT', 'Reject', questionsOnly ? 'The requirements agent rethinks the questions, using your comment' : 'Redo this stage with your feedback'),
    choice('AMEND', 'Amend', questionsOnly ? 'Add a requirement the agent must build in; questions it settles are dropped'
      : 'Add a requirement; reopen an earlier stage'));
  const selected = () => (decision.querySelector('input:checked') || {}).value;
  const comment = el('textarea', { placeholder: 'Comment (when rejecting: what must change; the agent works from your words)', 'aria-label': 'Comment' });
  const amendment = el('textarea', { placeholder: 'Amendment: a requirement that must hold, e.g. "Expired links must return 410"', 'aria-label': 'Amendment' });
  // Which stage re-runs with the amendment is a required choice: re-running only the stage under review cannot act
  // on a new requirement when that stage is, say, the release, and a silent default made amendments look ignored.
  const upstream = stageIds.filter(s => s !== request.stage && !s.startsWith('task-'));
  const reopen = el('select', { 'aria-label': 'Stage to re-run with the amendment', required: true },
    el('option', { value: '', disabled: true, selected: true }, 'Choose the stage that re-runs with this amendment…'),
    upstream.map(s => el('option', { value: s }, s === 'requirements'
      ? 'requirements: rewrite the spec (usual for a new or changed requirement); everything after it is redone'
      : s + ': redo from here; everything after it is redone')),
    el('option', { value: request.stage }, 'only ' + request.stage + ': redo this stage alone'));
  const amendBox = el('div', { class: 'stack', hidden: true }, amendment, questionsOnly ? null : el('label', { class: 'small' },
    'Re-run from ', reopen));
  decision.addEventListener('change', () => { amendBox.hidden = selected() !== 'AMEND'; });

  const questions = [];
  const seen = new Set();
  for (const artifact of Object.values(request.details || {})) {
    for (const q of (artifact && artifact.openQuestions) || []) {
      if (!seen.has(q.id)) { seen.add(q.id); questions.push(q); }
    }
  }
  const answers = questions.map(q => {
    const group = 'q-' + request.stage + '-' + q.id;
    const own = el('input', { placeholder: 'your own answer', size: 60, hidden: true, 'aria-label': 'Own answer to ' + q.id });
    const options = (q.options || []).map(o => el('label', { class: 'option' },
      el('input', { type: 'radio', name: group, value: o.id, checked: o.id === q.recommended }), ' ', el('strong', {}, o.label),
      o.id === q.recommended ? el('span', { class: 'rec' }, 'recommended') : null, el('span', { class: 'impact' }, o.impact || '')));
    const ownOption = el('label', { class: 'option' }, el('input', { type: 'radio', name: group, value: '__own' }), ' My own answer');
    const node = el('div', { class: 'question' }, el('div', {}, el('span', { class: 'req-id' }, q.id), el('strong', {}, q.question)),
      ...options, ownOption, own);
    node.addEventListener('change', () => { own.hidden = (node.querySelector('input[type=radio]:checked') || {}).value !== '__own'; });
    const value = () => {
      const v = (node.querySelector('input[type=radio]:checked') || {}).value;
      return v === '__own' ? own.value.trim() : v;
    };
    return { q, node, value };
  });

  const submit = el('button', {
    onclick: async () => {
      message.className = 'small';
      try {
        const kind = selected();
        if (!kind) throw new Error('Choose approve, reject or amend.');
        if (kind === 'REJECT' && !comment.value.trim()) throw new Error('Say what must change: the agent works from your words.');
        if (kind === 'AMEND' && !amendment.value.trim()) throw new Error('Write the amendment.');
        if (kind === 'AMEND' && !questionsOnly && !reopen.value) throw new Error('Choose the stage that re-runs with the amendment.');
        const body = {
          decision: kind, approver: who(), comment: comment.value.trim(),
          amendment: kind === 'AMEND' ? amendment.value.trim() : null,
          reopen: kind === 'AMEND' && reopen.value && reopen.value !== request.stage ? reopen.value : null,
          answers: Object.fromEntries(answers.map(a => [a.q.id, a.value() || '']))
        };
        submit.disabled = true;
        await api('/runs/' + runId + '/approvals/' + encodeURIComponent(request.stage), {
          method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body)
        });
        message.className = 'small notice';
        message.textContent = kind === 'AMEND' && !questionsOnly
          ? 'Amendment recorded; the run re-runs from ' + reopen.value + '.'
          : 'Decision recorded; the run continues.';
        setTimeout(refresh, 1000);
      } catch (e) {
        message.className = 'small error';
        message.textContent = e.message;
        submit.disabled = false;
      }
    }
  }, 'Record decision');

  const raw = el('pre', { hidden: true }, JSON.stringify(request.details, null, 2));
  return el('section', { class: 'panel attention', id: 'cp-' + request.stage },
    el('div', { class: 'row' }, el('h2', { class: 'grow', style: 'margin: 0' }, 'Your decision: ' + request.stage),
      askAbout ? el('button', { class: 'secondary', title: 'Ask a question about this checkpoint before you decide',
        onclick: () => askAbout(request.stage) }, 'Ask about this') : null,
      el('button', { class: 'ghost', onclick: () => { raw.hidden = !raw.hidden; } }, 'Raw detail')),
    el('p', { class: 'muted small' }, (request.reasons || []).join(' · ')),
    answers.length ? section('Clarification questions', ...answers.map(a => a.node)) : null,
    ...renderDetails(runId, request.details), raw,
    decision, comment, amendBox,
    el('div', { class: 'row', style: 'margin-top: 10px' }, submit, message));
}

// ---- routing ------------------------------------------------------------------------------------------

function route() {
  if (timer) clearInterval(timer);
  document.body.classList.remove('chat-open');   // the run page's chat sets it again when it opens
  const m = location.hash.match(/^#\/run\/([A-Za-z0-9._-]+)$/);
  if (m) showRun(m[1]); else showList();
  window.scrollTo(0, 0);
}
window.addEventListener('hashchange', route);
route();
