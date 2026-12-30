// Agentr web remote: a thin client. Everything runs on the phone; this page only shows it and sends what you do.
'use strict';

const $ = (id) => document.getElementById(id);

// Inline SVG icons (no emoji: not every system has a colour emoji font).
const ICON = {
  pin: '<svg class="ic" viewBox="0 0 24 24"><path d="M16 3l5 5-3 1-4 4 1 5-2 2-4-4-5 5-1-1 5-5-4-4 2-2 5 1 4-4z"/></svg>',
  clip: '<svg class="ic" viewBox="0 0 24 24"><path d="M16.5 6.5l-8 8a2 2 0 002.8 2.8l8-8a4 4 0 00-5.6-5.6l-8 8a6 6 0 008.5 8.5l7-7" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg>',
  folder: '<svg class="ic" viewBox="0 0 24 24"><path d="M3 6h7l2 2h9v11H3z"/></svg>',
  file: '<svg class="ic" viewBox="0 0 24 24"><path d="M6 2h9l5 5v15H6z"/></svg>',
  clock: '<svg class="ic" viewBox="0 0 24 24"><circle cx="12" cy="12" r="9" fill="none" stroke="currentColor" stroke-width="2"/><path d="M12 7v5l3 2" fill="none" stroke="currentColor" stroke-width="2"/></svg>',
  warn: '<svg class="ic" viewBox="0 0 24 24"><path d="M12 2l10 19H2z"/></svg>',
  // Safe mode: a shield = safe and clean; the warning (in red) = tainted.
  shield: '<svg class="ic" viewBox="0 0 24 24"><path d="M12 2l8 3v6c0 5-3.4 9.4-8 11-4.6-1.6-8-6-8-11V5z"/></svg>',
};
const state = {
  list: [],
  current: null,      // full conversation JSON
  draft: {},          // live model text per conversation (deltas)
  attachments: [],    // data: URLs
  todoOpen: false,
  ws: null,
  query: '',
  hits: null,         // search results [{id, snippet}]; null = not searching
};

// ---- Helpers ----------------------------------------------------------------------------------------------

/** Safe mode's mark of a conversation: shield (clean), red warning (tainted) or nothing (not safe). */
function safeIcon(c) {
  if (!c.safeMode) return '';
  return c.tainted ? `<span class="safe tainted" title="Modo seguro, contaminada">${ICON.warn}</span>`
    : `<span class="safe" title="Modo seguro, limpia">${ICON.shield}</span>`;
}

function esc(s) {
  return String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

async function api(path, body) {
  const opts = body === undefined ? {} : { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) };
  const r = await fetch(path, opts);
  if (r.status === 401) { showGate('pending'); throw new Error('not approved'); }
  return r.json();
}

function media(path) { return '/api/media?path=' + encodeURIComponent(path); }

function ago(ts) {
  const s = (Date.now() - ts) / 1000;
  if (s < 60) return 'ahora';
  if (s < 3600) return Math.floor(s / 60) + ' min';
  if (s < 86400) return Math.floor(s / 3600) + ' h';
  return new Date(ts).toLocaleDateString('es-ES', { day: 'numeric', month: 'short' });
}

// Small, safe Markdown: text is escaped first, then a few constructs are turned into tags.
function md(src) {
  const blocks = [];
  // Safe mode: untrusted values between U+E000 and U+E001, shown as they are (no Markdown) in yellow.
  const dirty = [];
  let s = String(src ?? '').replace(/\uE000([^\uE001]*)\uE001?/g, (_, v) => {
    dirty.push('<mark class="dirty" title="Contenido no fiable">' + esc(v) + '</mark>');
    return '\u0002' + (dirty.length - 1) + '\u0002';
  }).replace(/```[^\n]*\n?([\s\S]*?)(```|$)/g, (_, code) => {
    blocks.push('<pre><code>' + esc(code.replace(/\n$/, '')) + '</code></pre>');
    return '\u0000' + (blocks.length - 1) + '\u0000';
  });
  s = esc(s);
  const inline = (t) => t
    .replace(/`([^`]+)`/g, '<code>$1</code>')
    .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
    .replace(/(^|[^*])\*([^*\n]+)\*/g, '$1<em>$2</em>')
    .replace(/\[([^\]]+)\]\((https?:\/\/[^)\s]+)\)/g, '<a href="$2" target="_blank" rel="noopener">$1</a>')
    .replace(/(^|[\s(])(https?:\/\/[^\s<)]+)/g, '$1<a href="$2" target="_blank" rel="noopener">$2</a>');
  const out = [];
  const lines = s.split('\n');
  let i = 0;
  while (i < lines.length) {
    const line = lines[i];
    const block = line.match(/^\u0000(\d+)\u0000$/);
    if (block) { out.push(blocks[+block[1]]); i++; continue; }
    if (/^\s*\|.*\|\s*$/.test(line)) {
      const rows = [];
      while (i < lines.length && /^\s*\|.*\|\s*$/.test(lines[i])) rows.push(lines[i++]);
      const cells = (r) => r.trim().replace(/^\||\|$/g, '').split('|').map((c) => c.trim());
      let html = '<table>';
      rows.forEach((r, n) => {
        if (/^[\s|:-]+$/.test(r)) return;
        const tag = n === 0 ? 'th' : 'td';
        html += '<tr>' + cells(r).map((c) => `<${tag}>${inline(c)}</${tag}>`).join('') + '</tr>';
      });
      out.push(html + '</table>');
      continue;
    }
    const h = line.match(/^(#{1,4})\s+(.*)$/);
    if (h) { out.push(`<h3>${inline(h[2])}</h3>`); i++; continue; }
    if (/^\s*([-*]|\d+\.)\s+/.test(line)) {
      const ordered = /^\s*\d+\./.test(line);
      const items = [];
      while (i < lines.length && /^\s*([-*]|\d+\.)\s+/.test(lines[i])) items.push(lines[i++].replace(/^\s*([-*]|\d+\.)\s+/, ''));
      out.push((ordered ? '<ol>' : '<ul>') + items.map((t) => '<li>' + inline(t) + '</li>').join('') + (ordered ? '</ol>' : '</ul>'));
      continue;
    }
    if (line.trim() === '') { i++; continue; }
    const para = [];
    while (i < lines.length && lines[i].trim() !== '' && !/^\u0000\d+\u0000$/.test(lines[i]) && !/^(#{1,4})\s/.test(lines[i]) && !/^\s*([-*]|\d+\.)\s+/.test(lines[i]) && !/^\s*\|.*\|\s*$/.test(lines[i])) para.push(lines[i++]);
    out.push('<p>' + inline(para.join('<br>')) + '</p>');
  }
  return out.join('').replace(/\u0002(\d+)\u0002/g, (_, n) => dirty[+n] ?? '');
}

// ---- Connection gate -------------------------------------------------------------------------------------

function showGate(status, info) {
  $('app').classList.add('hidden');
  $('gate').classList.remove('hidden');
  const sub = $('gate-sub');
  sub.textContent = '';
  if (status === 'pending') {
    $('gate-text').textContent = 'Esperando aprobación en el móvil…';
    sub.textContent = 'Toca «Permitir» en la notificación de Agentr del móvil.';
  } else if (status === 'rejected') {
    $('gate-text').textContent = 'El móvil ha rechazado esta conexión.';
  } else if (status === 'blocked') {
    $('gate-text').textContent = 'Demasiados intentos rechazados desde esta red.';
  } else {
    $('gate-text').textContent = 'No se puede conectar con el móvil.';
    sub.textContent = info || 'Comprueba que el acceso web sigue encendido en Agentr.';
  }
}

async function hello() {
  let r;
  try { r = await (await fetch('/api/hello', { method: 'POST' })).json(); }
  catch (e) { showGate('error'); setTimeout(hello, 2000); return; }
  if (r.status === 'approved') { start(r); return; }
  showGate(r.status);
  if (r.status === 'pending') setTimeout(hello, 1500);
}

// ---- Live events -----------------------------------------------------------------------------------------

let reconnectTimer = null;
function connect() {
  const ws = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws');
  state.ws = ws;
  ws.onopen = () => { setConn(true); loadList(); if (state.current) openConversation(state.current.id, true); };
  ws.onclose = () => {
    setConn(false);
    clearTimeout(reconnectTimer);
    reconnectTimer = setTimeout(async () => {
      const r = await fetch('/api/hello', { method: 'POST' }).then((x) => x.json()).catch(() => null);
      if (!r) { showGate('error'); setTimeout(hello, 2000); return; }
      if (r.status === 'approved') connect(); else { showGate(r.status); if (r.status === 'pending') setTimeout(hello, 1500); }
    }, 1500);
  };
  ws.onmessage = (e) => onEvent(JSON.parse(e.data));
}

setInterval(() => { if (state.ws && state.ws.readyState === 1) state.ws.send('ping'); }, 5000);

function setConn(on) {
  $('conn').classList.toggle('on', on);
  $('conn-text').textContent = on ? 'Conectado al móvil' : 'Reconectando…';
}

let listTimer = null;
function onEvent(ev) {
  const cur = state.current;
  switch (ev.type) {
    case 'conversations':
      clearTimeout(listTimer); listTimer = setTimeout(loadList, 200);
      break;
    case 'conversation':
      if (cur && ev.id === cur.id) refreshCurrent();
      break;
    case 'run':
      if (cur && ev.id === cur.id) {
        // A new step starts with an empty draft: whatever the old one had left unread is read now.
        const had = state.draft[cur.id] || '';
        const next = ev.run ? (ev.run.draftText || '') : '';
        if (had && next.length < had.length) { readAlongDraft(cur.id, had, true); voice.readTo[cur.id] = 0; }
        cur.run = ev.run;
        state.draft[cur.id] = next;
        if (!ev.run) refreshCurrent();
        renderComposerState(); renderLive();
      }
      break;
    case 'delta':
      state.draft[ev.id] = (state.draft[ev.id] || '') + ev.text;
      if (cur && ev.id === cur.id) { renderLive(); readAlongDraft(ev.id, state.draft[ev.id], false); }
      break;
    case 'suggestion':
      if (cur && ev.id === cur.id) { cur.suggestion = ev.text; renderComposerState(); }
      break;
    case 'queued':
      if (cur) { cur.queued = ev.queued[cur.id] || null; renderComposerState(); }
      break;
  }
}

// ---- Conversation list -----------------------------------------------------------------------------------

async function loadList() {
  try { state.list = await api('/api/conversations'); } catch (e) { return; }
  renderList();
  if (state.query.trim()) runSearch();
}

/** The phone searches: titles, folder names and what was said, never tool calls. */
async function runSearch() {
  const q = state.query.trim();
  let hits = null;
  if (q) { try { hits = await api('/api/search?q=' + encodeURIComponent(q)); } catch (e) { return; } }
  if (q !== state.query.trim()) return;
  state.hits = hits;
  renderList();
}

function renderList() {
  const hits = state.hits && new Map(state.hits.map((h) => [h.id, h.snippet]));
  const items = state.list.filter((c) => !hits || hits.has(c.id));
  const pinned = items.filter((c) => c.pinned), rest = items.filter((c) => !c.pinned);
  const row = (c) => `<div class="item ${state.current && state.current.id === c.id ? 'active' : ''}" data-id="${esc(c.id)}">
      <div class="t">${c.running ? '<i class="spin"></i>' : ''}${c.pinned ? ICON.pin : ''}${safeIcon(c)}<span>${esc(c.title)}</span><span class="muted small" style="margin-left:auto">${ago(c.updatedAt)}</span></div>
      <div class="p">${esc((hits && hits.get(c.id)) || c.preview)}</div></div>`;
  let html = '';
  if (pinned.length && rest.length) html += '<div class="section">Fijadas</div>';
  html += pinned.map(row).join('');
  if (pinned.length && rest.length) html += '<div class="section">Recientes</div>';
  html += rest.map(row).join('');
  $('list').innerHTML = html || `<div class="muted small" style="padding:12px">${hits ? 'Sin resultados' : 'Sin conversaciones'}</div>`;
  $('list').querySelectorAll('.item').forEach((el) => el.onclick = () => { closeSettings(); openConversation(el.dataset.id); $('sidebar').classList.remove('open'); });
}

// ---- Chat ------------------------------------------------------------------------------------------------

async function openConversation(id, keepScroll) {
  let c;
  try { c = await api('/api/conversations/' + encodeURIComponent(id)); } catch (e) { return; }
  if (c.error) return;
  const changed = !state.current || state.current.id !== c.id;
  state.current = c;
  state.draft[c.id] = c.run ? (c.run.draftText || '') : '';
  if (changed) {
    $('input').value = c.draft || '';
    autosize();
    state.attachments = [];
    history.replaceState(null, '', '#' + c.id);
  }
  renderList();
  renderChat(!keepScroll || changed);
}

let refreshing = null;
function refreshCurrent() {
  if (!state.current || refreshing) return;
  refreshing = setTimeout(async () => { refreshing = null; if (state.current) await openConversation(state.current.id, true); }, 120);
}

function nearBottom() { const m = $('messages'); return m.scrollHeight - m.scrollTop - m.clientHeight < 120; }
function toBottom() { const m = $('messages'); m.scrollTop = m.scrollHeight; }

function renderChat(scroll) {
  const c = state.current;
  const stick = scroll || nearBottom();
  $('chat-title').textContent = c.title;
  const safe = c.safeMode ? safeIcon(c) + (c.tainted ? 'Contaminada: todo se confirma' : 'Modo seguro') + (c.workingDirectory ? ' \u00b7 ' : '') : '';
  $('chat-sub').innerHTML = safe + (c.workingDirectory ? ICON.folder + ' ' + esc(c.workingDirectory) : '');
  ['act-pin', 'act-rename', 'act-delete'].forEach((x) => $(x).classList.remove('hidden'));
  $('act-pin').textContent = c.pinned ? 'Desfijar' : 'Fijar';
  $('composer').classList.remove('hidden');
  $('messages').innerHTML = c.messages.map(renderMessage).join('') + '<div id="live"></div>';
  $('messages').querySelectorAll('img.att').forEach((img) => img.onclick = () => view(img.src));
  $('messages').querySelectorAll('.conv-link').forEach((el) => el.onclick = () => openConversation(el.dataset.id));
  addSpeakButtons();
  renderLive();
  renderComposerState();
  if (stick) toBottom();
}

function renderMessage(m) {
  if (m.role === 'user') {
    const imgs = m.parts.filter((p) => p.type === 'image').map((p) => `<img class="att" src="${media(p.path)}">`).join('');
    const text = m.parts.filter((p) => p.type === 'text').map((p) => p.text).join('\n');
    return `<div class="msg user">${imgs}${text ? `<div class="bubble">${esc(text)}</div>` : ''}</div>`;
  }
  const body = m.parts.map((p) => {
    if (p.type === 'text') return `<div class="text">${md(p.text)}</div>`;
    if (p.type === 'reasoning') return `<div class="reasoning">${esc(p.text)}</div>`;
    if (p.type === 'summary') return `<details class="summary"><summary>Contexto resumido (${p.count} mensajes)</summary><div class="text">${md(p.text)}</div></details>`;
    if (p.type === 'image') return `<img class="att" src="${media(p.path)}">`;
    if (p.type === 'tool') return renderTool(p);
    return '';
  }).join('');
  return `<div class="msg assistant">${body}${m.error ? `<div class="err">${ICON.warn} ${esc(m.error)}</div>` : ''}</div>`;
}

function renderTool(t) {
  const r = t.result;
  const st = !r ? '<i class="spin"></i>' : r.isError ? '<span class="st error">error</span>' : `<span class="st">${r.status === 'denied' ? 'denegado' : (r.durationMs / 1000).toFixed(1) + ' s'}</span>`;
  let args = t.arguments;
  try { args = JSON.stringify(JSON.parse(t.arguments), null, 2); } catch (e) {}
  // Images and delivered files stay visible under the folded tool card.
  const imgs = r ? r.images.map((p) => `<img class="att" src="${media(p)}">`).join('') : '';
  const files = r ? r.files.map((p) => `<a class="file" href="${media(p)}" target="_blank">${ICON.file} ${esc(p.split('/').pop())}</a>`).join('') : '';
  // Safe mode: content shown to the user that the agent never read (already sanitized on the phone).
  const shown = r && r.shown ? `<div class="shown dirty-box"><div class="shown-title">${ICON.warn} ${esc(r.shown.title)}</div><div class="text">${md(r.shown.text)}</div>
    <div class="muted small">Contenido no fiable (en amarillo). El agente no lo ha leído; los enlaces se han quitado.</div></div>` : '';
  // Conversations: shown by the agent they stay in the chat; found by a tool they replace its text.
  const links = ((r && r.conversations) || []).map((c) => `<button class="conv-link" data-id="${esc(c.id)}"><b>${esc(c.title)}</b>${c.detail ? `<span>${esc(c.detail)}</span>` : ''}<span class="muted small">${ago(c.updatedAt)}</span></button>`).join('');
  const fixed = t.name === 'show_conversations' ? links : '';
  return `<details class="tool"><summary><span class="name">${esc(t.title)}</span><span class="sum">${esc(t.summary)}</span>${st}</summary>
    <div class="body"><div class="label">Argumentos</div><pre>${esc(args)}</pre>
    ${r ? `<div class="label">Resultado</div>${fixed ? '' : links}${links && r.cardsOnly ? '' : `<pre${r.dirty ? ' class="dirty-box"' : ''}>${esc(r.content)}</pre>`}` : ''}</div></details>${imgs ? `<div class="tool-media">${imgs}</div>` : ''}${files}${shown}${fixed}`;
}

function renderLive() {
  const c = state.current;
  const live = $('live');
  if (!c || !live) return;
  const stick = nearBottom();
  const draft = state.draft[c.id] || '';
  const run = c.run;
  let html = '';
  if (run && run.draftReasoning && !draft) html += `<div class="reasoning">${esc(run.draftReasoning)}</div>`;
  if (draft) html += `<div class="text">${md(draft)}</div>`;
  live.className = 'msg assistant';
  live.innerHTML = html;
  if (stick) toBottom();
}

function renderComposerState() {
  const c = state.current;
  if (!c) return;
  const run = c.run;
  // Status line.
  $('status').innerHTML = run ? `<i class="spin"></i><span>${esc(run.status)}</span><button id="stop" class="btn small danger">${c.queued ? 'Detener y enviar' : 'Detener'}</button>` : '';
  if (run) $('stop').onclick = () => api(`/api/conversations/${c.id}/stop`, {});
  // Placeholder: the suggestion when idle.
  const input = $('input');
  input.placeholder = run ? 'El agente está trabajando… (lo que envíes se pone en cola)' : (c.suggestion || 'Pide algo a Agentr…');
  input.title = !run && c.suggestion ? 'Tab o → para escribir la sugerencia' : '';
  autosize();
  // Queued message.
  const q = $('queued');
  if (c.queued) {
    q.innerHTML = `${ICON.clock} <span>${esc(c.queued.split('\n')[0])}</span><button class="btn ghost small">Editar</button>`;
    q.querySelector('button').onclick = async () => { const r = await api(`/api/conversations/${c.id}/unqueue`, {}); if (r.text) { input.value = r.text; autosize(); } };
    q.classList.remove('hidden');
  } else q.classList.add('hidden');
  renderTodo(c.todo);
  renderPrompt(run);
}

function renderTodo(items) {
  const box = $('todo');
  if (!items || !items.length) { box.classList.add('hidden'); return; }
  const done = items.filter((t) => t.status === 'done').length;
  const cur = items.find((t) => t.status === 'in_progress') || items.find((t) => t.status === 'pending');
  const running = !!(state.current && state.current.run);
  const icon = (t) => t.status === 'done' ? '✓' : t.status === 'in_progress' ? (running ? '<i class="spin"></i>' : '▶') : '○';
  box.innerHTML = `<div class="head">${cur ? (running ? '<i class="spin"></i>' : '○') : '✓'}<span class="cur">${esc(cur ? cur.text : 'Todas las tareas hechas')}</span>
      <span class="muted small">${done}/${items.length}</span><span class="muted">${state.todoOpen ? '▴' : '▾'}</span></div>
    <div class="bar"><div style="width:${(100 * done / items.length).toFixed(0)}%"></div></div>
    ${state.todoOpen ? `<div class="items">${items.map((t) => `<div class="it ${t.status}">${icon(t)} ${esc(t.text)}</div>`).join('')}</div>` : ''}`;
  box.onclick = () => { state.todoOpen = !state.todoOpen; renderTodo(items); };
  box.classList.remove('hidden');
}

function renderPrompt(run) {
  const box = $('prompt');
  const c = state.current;
  if (run && run.secret) {
    // Drawn once per request: run updates must not wipe what is being typed.
    const s = run.secret;
    if (box.dataset.secret === s.id) return;
    box.dataset.secret = s.id;
    const head = `<div class="q">${ICON.shield} El agente necesita <b>${esc(s.name)}</b></div><div>${esc(s.purpose)}</div>`;
    // Over plain HTTP anyone on the network could read it.
    box.innerHTML = head + (window.isSecureContext
      ? `<textarea id="secret-value" class="secret" rows="1" autocomplete="off" spellcheck="false" placeholder="Clave"></textarea>
         <div class="muted small">${s.exists ? 'Ya hay una guardada con este nombre: la nueva la sustituye. Si dejas el campo vacío, se borra.' : 'Se guarda cifrada en el móvil. Ni el agente ni el proveedor de IA la reciben, solo su nombre.'}</div>
         <div class="opts"><button class="btn primary" id="secret-save"></button><button class="btn" id="secret-no">${s.exists ? 'Dejar la actual' : 'No darla'}</button></div>`
      : `<div class="muted small">Esta conexión no es segura (HTTP): escríbela en el móvil.</div><div class="opts"><button class="btn" id="secret-no">No darla</button></div>`);
    const answer = (body) => api(`/api/conversations/${c.id}/secret`, body);
    if ($('secret-save')) {
      const typed = () => $('secret-value').value.trim();
      const label = () => { $('secret-save').textContent = !s.exists ? 'Guardar' : typed() ? 'Sustituir' : 'Borrar la guardada'; };
      label();
      $('secret-value').oninput = label;
      // Empty only means something when there is one to delete.
      $('secret-save').onclick = () => { if (typed() || s.exists) answer({ value: typed() }); };
    }
    $('secret-no').onclick = () => answer({});
    box.classList.remove('hidden');
    return;
  }
  if (box.dataset.secret) { delete box.dataset.secret; box.innerHTML = ''; }
  if (run && run.approval) {
    const a = run.approval;
    box.innerHTML = `<div class="q">${a.safe ? 'Modo seguro · ' : ''}¿Permitir <b>${esc(a.tool)}</b>? ${esc(a.summary)}</div>${a.dirty ? '<div class="muted small">En amarillo: contenido no fiable.</div>' : ''}<pre${a.dirty ? ' class="dirty-box"' : ''}>${esc(a.arguments)}</pre>
      <div class="opts"><button class="btn primary" data-a="yes">Permitir</button>${a.safe ? '' : '<button class="btn" data-a="always">Permitir siempre</button>'}<button class="btn danger" data-a="no">Denegar</button></div>`;
    box.querySelectorAll('button').forEach((b) => b.onclick = () => api(`/api/conversations/${c.id}/approve`, { approved: b.dataset.a !== 'no', always: b.dataset.a === 'always' }));
    box.classList.remove('hidden');
  } else if (run && run.question) {
    const q = run.question;
    box.innerHTML = `<div class="q">${esc(q.question)}</div><div class="opts">${q.options.map((o, i) => `<button class="btn" data-i="${i}">${esc(o)}</button>`).join('')}</div>
      ${q.allowOther ? '<div class="muted small" style="margin-top:6px">También puedes escribir tu respuesta abajo.</div>' : ''}`;
    box.querySelectorAll('button').forEach((b) => b.onclick = () => api(`/api/conversations/${c.id}/answer`, { answer: q.options[+b.dataset.i] }));
    box.classList.remove('hidden');
  } else box.classList.add('hidden');
}

// ---- Composer --------------------------------------------------------------------------------------------

// Grows with the text (or with a long placeholder while empty), up to a limit.
function autosize() {
  const t = $('input');
  t.style.height = 'auto';
  let h = t.scrollHeight;
  if (!t.value && t.placeholder) {
    const probe = document.createElement('textarea');
    probe.className = t.className; probe.rows = 1;
    probe.style.cssText = `position:absolute;visibility:hidden;width:${t.clientWidth}px;height:auto`;
    probe.value = t.placeholder;
    t.parentNode.appendChild(probe);
    h = Math.max(h, probe.scrollHeight);
    probe.remove();
  }
  t.style.height = Math.min(h, 260) + 'px';
}

let draftTimer = null;
$('input').addEventListener('input', () => {
  autosize();
  clearTimeout(draftTimer);
  const c = state.current;
  if (c) draftTimer = setTimeout(() => api(`/api/conversations/${c.id}/draft`, { text: $('input').value }).catch(() => {}), 500);
});
$('input').addEventListener('keydown', (e) => {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); send(); return; }
  // Tab or → on the empty box writes the suggested reply (like accepting an autocompletion).
  const c = state.current;
  if ((e.key === 'Tab' || e.key === 'ArrowRight') && !e.shiftKey && !$('input').value && c && !c.run && c.suggestion) {
    e.preventDefault();
    $('input').value = c.suggestion;
    autosize();
    $('input').dispatchEvent(new Event('input'));
  }
});
$('send').onclick = send;

async function send() {
  const c = state.current;
  const text = $('input').value.trim();
  if (!c || (!text && !state.attachments.length)) return;
  $('send').disabled = true;
  try {
    await api(`/api/conversations/${c.id}/send`, { text, images: state.attachments });
    $('input').value = '';
    state.attachments = [];
    renderAttachments();
    autosize();
    c.suggestion = null;
    voice.readTo[c.id] = 0;
  } finally { $('send').disabled = false; }
}

$('attach').innerHTML = ICON.clip;
$('attach').onclick = () => $('file').click();
$('file').onchange = async () => {
  for (const f of $('file').files) {
    state.attachments.push(await new Promise((res) => { const r = new FileReader(); r.onload = () => res(r.result); r.readAsDataURL(f); }));
  }
  $('file').value = '';
  renderAttachments();
};
function renderAttachments() {
  const box = $('attachments');
  box.innerHTML = state.attachments.map((a, i) => `<div class="a"><img src="${a}"><button data-i="${i}">✕</button></div>`).join('');
  box.querySelectorAll('button').forEach((b) => b.onclick = () => { state.attachments.splice(+b.dataset.i, 1); renderAttachments(); });
  box.classList.toggle('hidden', !state.attachments.length);
}

// ---- Header actions ----------------------------------------------------------------------------------------

$('new-chat').onclick = async () => { closeSettings(); const r = await api('/api/conversations', {}); await loadList(); openConversation(r.id); $('input').focus(); };
$('act-pin').onclick = () => api(`/api/conversations/${state.current.id}/pin`, { pinned: !state.current.pinned });
$('act-rename').onclick = () => {
  const t = prompt('Nuevo título', state.current.title);
  if (t && t.trim()) api(`/api/conversations/${state.current.id}/rename`, { title: t.trim() });
};
$('act-delete').onclick = async () => {
  if (!confirm('¿Borrar esta conversación? No se puede deshacer.')) return;
  await api(`/api/conversations/${state.current.id}/delete`, {});
  state.current = null;
  $('messages').innerHTML = '';
  $('composer').classList.add('hidden');
  $('chat-title').textContent = 'Elige o crea una conversación';
  ['act-pin', 'act-rename', 'act-delete'].forEach((x) => $(x).classList.add('hidden'));
  loadList();
};
let searchTimer = null;
$('search').oninput = () => { state.query = $('search').value; clearTimeout(searchTimer); searchTimer = setTimeout(runSearch, 200); };
$('toggle-side').onclick = () => $('sidebar').classList.toggle('open');
$('logout').onclick = async () => { await api('/api/logout', {}).catch(() => {}); location.reload(); };

function view(src) { $('viewer-img').src = src; $('viewer').classList.remove('hidden'); }
$('viewer').onclick = () => $('viewer').classList.add('hidden');

// ---- Start -----------------------------------------------------------------------------------------------

function start(info) {
  state.httpsPort = info && info.httpsPort;
  $('gate').classList.add('hidden');
  $('app').classList.remove('hidden');
  connect();
  const id = location.hash.slice(1);
  if (id === 'ajustes') openSettings();
  else if (id) openConversation(id);
}

// Started from extras.js, once voice and settings are defined.
