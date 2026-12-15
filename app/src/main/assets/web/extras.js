// Agentr web remote: voice (dictation, conversation mode, read aloud) and settings. Uses app.js's globals.
'use strict';

Object.assign(ICON, {
  mic: '<svg class="ic" viewBox="0 0 24 24"><path d="M12 15a3 3 0 003-3V6a3 3 0 00-6 0v6a3 3 0 003 3zm5-3a5 5 0 01-10 0H5a7 7 0 006 6.9V21h2v-2.1A7 7 0 0019 12z"/></svg>',
  headset: '<svg class="ic" viewBox="0 0 24 24"><path d="M12 3a9 9 0 00-9 9v6a3 3 0 003 3h2v-8H5v-1a7 7 0 0114 0v1h-3v8h2a3 3 0 003-3v-6a9 9 0 00-9-9z"/></svg>',
  speaker: '<svg class="ic" viewBox="0 0 24 24"><path d="M4 9h4l5-4v14l-5-4H4zM16 8a5 5 0 010 8M18.5 5.5a9 9 0 010 13" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg>',
});

function toast(text, ms) {
  const t = $('toast');
  t.textContent = text;
  t.classList.remove('hidden');
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => t.classList.add('hidden'), ms || 4000);
}

// ---- Microphone capture: 16 kHz mono PCM16, ~100 ms chunks, the browser's own echo cancellation -------------

const VOICE_WORKLET = `
class Pcm16 extends AudioWorkletProcessor {
  constructor() { super(); this.ratio = sampleRate / 16000; this.pos = 0; this.buf = []; }
  process(inputs) {
    const ch = inputs[0] && inputs[0][0];
    if (ch) {
      for (; this.pos < ch.length; this.pos += this.ratio) {
        const s = Math.max(-1, Math.min(1, ch[Math.floor(this.pos)]));
        this.buf.push(s < 0 ? s * 0x8000 : s * 0x7fff);
      }
      this.pos -= ch.length;
      if (this.buf.length >= 1600) {
        const out = new Int16Array(this.buf.splice(0, this.buf.length));
        this.port.postMessage(out.buffer, [out.buffer]);
      }
    }
    return true;
  }
}
registerProcessor('pcm16', Pcm16);`;

const voice = {
  mode: null,      // 'dictate' | 'talk'
  ws: null,
  ctx: null,
  stream: null,
  base: '',        // composer text before dictating
  speaking: null,  // <audio> playing
  queue: [],       // sentences waiting to be spoken
  readTo: {},      // conversation id -> chars of the live draft already queued
  partial: '',
};

function voiceSupported() {
  return window.isSecureContext && navigator.mediaDevices && window.AudioWorkletNode;
}

async function startCapture(continuous, onEvent) {
  if (!voiceSupported()) {
    const https = `https://${location.hostname}:${state.httpsPort || 8443}${location.pathname}${location.hash}`;
    toast(location.protocol === 'http:' ? 'El micrófono solo funciona por HTTPS: abre ' + https : 'Este navegador no permite usar el micrófono aquí.', 7000);
    return false;
  }
  let stream;
  try {
    stream = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true, channelCount: 1 } });
  } catch (e) {
    toast('No hay permiso para usar el micrófono.');
    return false;
  }
  const ctx = new AudioContext();
  await ctx.audioWorklet.addModule(URL.createObjectURL(new Blob([VOICE_WORKLET], { type: 'application/javascript' })));
  const src = ctx.createMediaStreamSource(stream);
  const node = new AudioWorkletNode(ctx, 'pcm16');
  src.connect(node);
  const ws = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws/voice' + (continuous ? '?continuous=1' : ''));
  ws.binaryType = 'arraybuffer';
  node.port.onmessage = (e) => { if (ws.readyState === 1) ws.send(e.data); };
  ws.onmessage = (e) => onEvent(JSON.parse(e.data));
  ws.onclose = () => { if (voice.ws === ws) stopVoice(true); };
  Object.assign(voice, { ws, ctx, stream });
  return true;
}

function releaseCapture() {
  if (voice.stream) voice.stream.getTracks().forEach((t) => t.stop());
  if (voice.ctx) voice.ctx.close().catch(() => {});
  voice.stream = voice.ctx = null;
}

function stopVoice(fromServer) {
  const ws = voice.ws;
  voice.ws = null;
  if (ws && !fromServer) { try { ws.send('stop'); } catch (e) {} if (voice.mode === 'talk') ws.close(); }
  releaseCapture();
  if (voice.mode === 'talk') stopSpeaking();
  voice.mode = null;
  renderVoice();
}

function renderVoice() {
  $('mic').classList.toggle('active', voice.mode === 'dictate');
  $('talk').classList.toggle('active', voice.mode === 'talk');
  const bar = $('voice-bar');
  if (!voice.mode) { bar.classList.add('hidden'); return; }
  const label = voice.mode === 'dictate' ? 'Dictando… (vuelve a pulsar el micrófono para terminar)'
    : voice.speaking ? 'Hablando… (habla para interrumpir)' : (state.current && state.current.run) ? 'Pensando…' : 'Te escucho…';
  bar.innerHTML = `<i class="pulse"></i><span class="txt">${esc(voice.partial || label)}</span><button class="btn small">${voice.mode === 'talk' ? 'Terminar' : 'Listo'}</button>`;
  bar.querySelector('button').onclick = () => stopVoice(false);
  bar.classList.remove('hidden');
}

// Dictation: the transcript goes into the composer after what was already written.
async function toggleDictation() {
  if (voice.mode === 'dictate') { stopVoice(false); return; }
  if (voice.mode) stopVoice(false);
  voice.base = $('input').value;
  voice.partial = '';
  const join = (t) => (voice.base && t ? voice.base.replace(/\s*$/, ' ') : voice.base) + t;
  const ok = await startCapture(false, (ev) => {
    if (ev.type === 'ready') return;
    if (ev.type === 'error') { toast(ev.text, 6000); return; }
    if (ev.type === 'partial' || ev.type === 'final') { $('input').value = join(ev.text); autosize(); }
    if (ev.type === 'final') { voice.ws = null; releaseCapture(); voice.mode = null; renderVoice(); $('input').focus(); }
  });
  if (ok) { voice.mode = 'dictate'; renderVoice(); }
}

// Conversation mode: phrases are sent (or queued while the agent works) and replies are read aloud as they arrive.
async function toggleTalk() {
  if (voice.mode === 'talk') { stopVoice(false); return; }
  if (voice.mode) stopVoice(false);
  if (!state.current) { toast('Abre una conversación primero.'); return; }
  voice.partial = '';
  const ok = await startCapture(true, (ev) => {
    if (ev.type === 'error') { toast(ev.text, 6000); return; }
    if (ev.type === 'partial') {
      voice.partial = ev.text;
      // Talking over the agent stops its voice at once.
      if (voice.speaking && ev.text.trim().split(/\s+/).length >= 2) stopSpeaking();
      renderVoice();
    }
    if (ev.type === 'phrase') {
      voice.partial = '';
      stopSpeaking();
      if (/^(para|terminar|termina|fin|salir|adi[oó]s|basta)[.!]?$/i.test(ev.text.trim())) { stopVoice(false); return; }
      const c = state.current;
      if (c) {
        voice.readTo[c.id] = 0;
        api(`/api/conversations/${c.id}/send`, { text: ev.text }).catch(() => {});
      }
      renderVoice();
    }
  });
  if (ok) { voice.mode = 'talk'; renderVoice(); }
}

// ---- Speech: the phone makes the audio, the browser plays it ------------------------------------------------

async function speakText(text) {
  const r = await fetch('/api/tts', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ text }) });
  if (!r.ok) throw new Error('tts');
  return URL.createObjectURL(await r.blob());
}

function sayQueued(text) {
  if (!text.trim()) return;
  // Fetch the audio right away so the next sentence is ready when the current one ends.
  voice.queue.push(speakText(text).catch(() => null));
  // One player at a time: `playing` is set before waiting for the audio, so a sentence arriving meanwhile only queues.
  if (!voice.playing) playNext();
}

async function playNext() {
  const gen = voice.gen;
  const next = voice.queue.shift();
  if (!next) { voice.playing = false; voice.speaking = null; renderVoice(); return; }
  voice.playing = true;
  const url = await next;
  if (gen !== voice.gen) { if (url) URL.revokeObjectURL(url); return; } // stopped meanwhile
  if (!url) { playNext(); return; }
  const audio = new Audio(url);
  voice.speaking = audio;
  renderVoice();
  audio.onended = audio.onerror = () => { URL.revokeObjectURL(url); if (voice.speaking === audio) playNext(); };
  audio.play().catch(() => { if (voice.speaking === audio) playNext(); });
}

function stopSpeaking() {
  voice.gen = (voice.gen || 0) + 1;
  voice.queue = [];
  voice.playing = false;
  if (voice.speaking) { voice.speaking.pause(); voice.speaking = null; }
  renderVoice();
}

// Complete sentences of the live draft (conversation mode), from where the last call stopped.
function readAlongDraft(id, text, done) {
  if (voice.mode !== 'talk' || !state.current || state.current.id !== id) return;
  const from = voice.readTo[id] || 0;
  if (text.length <= from) return;
  let end = from;
  if (done) end = text.length;
  else {
    const re = /[.!?…](\s|$)|\n/g;
    re.lastIndex = from;
    let m;
    while ((m = re.exec(text))) end = m.index + m[0].length;
  }
  if (end > from) { voice.readTo[id] = end; sayQueued(text.slice(from, end)); }
}

// Read-aloud button on assistant messages.
function addSpeakButtons() {
  document.querySelectorAll('.msg.assistant').forEach((m) => {
    if (m.id === 'live' || m.querySelector('.speak') || !m.querySelector('.text')) return;
    const b = document.createElement('button');
    b.className = 'btn ghost small speak';
    b.title = 'Leer en voz alta';
    b.innerHTML = ICON.speaker;
    b.onclick = () => { stopSpeaking(); sayQueued([...m.querySelectorAll(':scope > .text')].map((t) => t.innerText).join('\n')); };
    m.appendChild(b);
  });
}

// ---- Settings ---------------------------------------------------------------------------------------------

const settingsUi = { tab: 'general' };

function openSettings(tab) {
  settingsUi.tab = tab || settingsUi.tab;
  $('main').classList.add('in-settings');
  $('sidebar').classList.remove('open');
  history.replaceState(null, '', '#ajustes');
  renderSettings();
}

function closeSettings() {
  $('main').classList.remove('in-settings');
  history.replaceState(null, '', state.current ? '#' + state.current.id : '#');
}

async function renderSettings() {
  const v = $('settings-view');
  const tabs = [['general', 'Ajustes'], ['memory', 'Memoria'], ['routines', 'Rutinas'], ['tools', 'Herramientas']];
  v.innerHTML = `<div class="set-head"><button class="btn ghost small" id="set-back">← Volver</button>
    <div class="tabs">${tabs.map(([k, l]) => `<button class="tab ${settingsUi.tab === k ? 'on' : ''}" data-t="${k}">${l}</button>`).join('')}</div></div>
    <div class="set-body" id="set-body"><div class="muted">Cargando…</div></div>`;
  $('set-back').onclick = closeSettings;
  v.querySelectorAll('.tab').forEach((t) => t.onclick = () => { settingsUi.tab = t.dataset.t; renderSettings(); });
  const body = $('set-body');
  try {
    if (settingsUi.tab === 'general') renderGeneral(body, await api('/api/settings'));
    else if (settingsUi.tab === 'memory') renderMemory(body, await api('/api/memory'));
    else if (settingsUi.tab === 'routines') renderRoutines(body, await api('/api/routines'));
    else renderTools(body, await api('/api/tools'));
  } catch (e) { body.innerHTML = '<div class="muted">No se pudo cargar.</div>'; }
}

function renderGeneral(body, data) {
  body.innerHTML = data.sections.map((s) => `<div class="set-section"><h3>${esc(s.title)}</h3>${s.fields.map(fieldHtml).join('')}</div>`).join('') +
    `<div class="set-section"><h3>Cuentas</h3>${data.accounts.map((a) => `<div class="row"><div class="grow">${esc(a.label)}</div>
      <span class="badge">${a.connected ? 'conectada' : 'sin conectar'}</span></div>`).join('')}
      <div class="help muted small" style="margin-top:8px">Las cuentas y claves se conectan desde el móvil: nunca pasan por el navegador.</div></div>`;
  body.querySelectorAll('[data-key]').forEach((el) => {
    const save = async () => {
      let value = el.type === 'checkbox' ? el.checked : el.type === 'number' ? Number(el.value) : el.value;
      try {
        const r = await api('/api/settings', { key: el.dataset.key, value });
        if (r.sections) { if (['authMethod', 'model'].includes(el.dataset.key)) renderGeneral(body, r); toast('Guardado', 1200); }
      } catch (e) { toast('No se pudo guardar'); }
    };
    el.addEventListener(el.tagName === 'TEXTAREA' || el.type === 'text' || el.type === 'number' ? 'change' : 'input', save);
  });
}

function fieldHtml(f) {
  const help = f.help ? `<div class="help">${esc(f.help)}</div>` : '';
  if (f.type === 'bool') {
    return `<div class="field"><div class="lab">${esc(f.label)}${help}</div><label class="switch"><input type="checkbox" data-key="${f.key}" ${f.value ? 'checked' : ''}><span></span></label></div>`;
  }
  if (f.type === 'select') {
    const opts = (f.options || []).map((o) => `<option value="${esc(o.value)}" ${o.value === f.value ? 'selected' : ''}>${esc(o.label)}</option>`).join('');
    return `<div class="field"><div class="lab">${esc(f.label)}${help}</div><select data-key="${f.key}">${opts}</select></div>`;
  }
  if (f.type === 'int') {
    return `<div class="field"><div class="lab">${esc(f.label)}${help}</div><input type="number" data-key="${f.key}" value="${f.value}" min="${f.min}" max="${f.max}" style="width:110px"></div>`;
  }
  if (f.type === 'textarea') {
    return `<div class="field block"><div class="lab">${esc(f.label)}${help}</div><textarea data-key="${f.key}">${esc(f.value)}</textarea></div>`;
  }
  return `<div class="field"><div class="lab">${esc(f.label)}${help}</div><input type="text" data-key="${f.key}" value="${esc(f.value)}"></div>`;
}

function renderMemory(body, items) {
  body.innerHTML = `<div class="add-row"><input type="text" id="mem-new" placeholder="Algo que el agente deba recordar…"><button class="btn primary" id="mem-add">Añadir</button></div>` +
    (items.length ? items.map((m) => `<div class="row" data-id="${esc(m.id)}"><div class="grow"><div>${esc(m.text)}</div></div>
      <button class="btn ghost small" data-a="edit">Editar</button><button class="btn ghost small danger" data-a="delete">Borrar</button></div>`).join('')
      : '<div class="muted">No hay nada guardado.</div>');
  const add = async () => { const t = $('mem-new').value.trim(); if (!t) return; renderMemory(body, await api('/api/memory/add', { text: t })); };
  $('mem-add').onclick = add;
  $('mem-new').onkeydown = (e) => { if (e.key === 'Enter') add(); };
  body.querySelectorAll('.row').forEach((row) => row.querySelectorAll('button').forEach((b) => b.onclick = async () => {
    const id = row.dataset.id;
    if (b.dataset.a === 'delete') { if (confirm('¿Borrar este recuerdo?')) renderMemory(body, await api('/api/memory/delete', { id })); return; }
    const cur = items.find((m) => m.id === id);
    const t = prompt('Editar', cur.text);
    if (t && t.trim()) renderMemory(body, await api('/api/memory/edit', { id, text: t.trim() }));
  }));
}

const DAYS = ['L', 'M', 'X', 'J', 'V', 'S', 'D'];
function hhmm(min) { return String(Math.floor(min / 60)).padStart(2, '0') + ':' + String(min % 60).padStart(2, '0'); }
function localDateTime(ms) { const d = new Date(ms - new Date().getTimezoneOffset() * 60000); return d.toISOString().slice(0, 16); }

function routineSchedule(r) {
  if (r.kind === 'once') return r.at ? 'Una vez, ' + new Date(r.at).toLocaleString('es-ES', { dateStyle: 'medium', timeStyle: 'short' }) : 'Una vez';
  if (r.kind === 'interval') return `Cada ${r.intervalMinutes || 60} min`;
  return (r.days.length && r.days.length < 7 ? r.days.map((d) => DAYS[d - 1]).join(' ') : 'Todos los días') + ' a las ' + hhmm(r.minuteOfDay);
}

function renderRoutines(body, items, editing) {
  const card = (r) => {
    if (editing === r.id || (editing === 'new' && !r.id)) return routineForm(r);
    return `<div class="card" data-id="${esc(r.id)}"><div class="line"><b style="flex:1">${esc(r.name)}</b>
      <span class="badge">${r.enabled ? 'activa' : 'pausada'}</span></div>
      <div class="muted small">${esc(routineSchedule(r))}${r.nextRun ? ' · próxima: ' + new Date(r.nextRun).toLocaleString('es-ES', { dateStyle: 'short', timeStyle: 'short' }) : ''}</div>
      <div class="small" style="margin:6px 0;white-space:pre-wrap">${esc(r.prompt.slice(0, 300))}</div>
      <div class="line"><button class="btn small" data-a="run">Ejecutar ahora</button><button class="btn small" data-a="toggle">${r.enabled ? 'Pausar' : 'Activar'}</button>
      <button class="btn small" data-a="edit">Editar</button>${r.lastConversationId ? '<button class="btn small" data-a="open">Última ejecución</button>' : ''}
      <button class="btn small danger" data-a="delete">Borrar</button></div></div>`;
  };
  body.innerHTML = `<div class="line" style="margin-bottom:12px"><button class="btn primary" id="rt-new">Nueva rutina</button></div>` +
    (editing === 'new' ? routineForm({ name: '', prompt: '', kind: 'daily', minuteOfDay: 540, days: [], enabled: true, notify: true }) : '') +
    (items.length ? items.map(card).join('') : editing === 'new' ? '' : '<div class="muted">No hay rutinas.</div>');
  $('rt-new').onclick = () => renderRoutines(body, items, 'new');
  body.querySelectorAll('.card[data-id]').forEach((c) => c.querySelectorAll('button[data-a]').forEach((b) => b.onclick = async () => {
    const id = c.dataset.id, a = b.dataset.a;
    if (a === 'edit') return renderRoutines(body, items, id);
    if (a === 'open') { closeSettings(); return openConversation(items.find((r) => r.id === id).lastConversationId); }
    if (a === 'delete' && !confirm('¿Borrar esta rutina?')) return;
    const r = await api('/api/routines/' + a, { id });
    if (a === 'run' && r.conversationId) { closeSettings(); await loadList(); return openConversation(r.conversationId); }
    renderRoutines(body, r.routines);
  }));
  const form = body.querySelector('form');
  if (form) bindRoutineForm(form, body, items);
}

function routineForm(r) {
  return `<form class="card" data-id="${esc(r.id || '')}">
    <div class="line"><input type="text" name="name" placeholder="Nombre" value="${esc(r.name)}" style="flex:1" required></div>
    <textarea name="prompt" placeholder="Qué tiene que hacer el agente (como si se lo pidieras tú)" required>${esc(r.prompt)}</textarea>
    <div class="line"><select name="kind">
      <option value="daily" ${r.kind === 'daily' ? 'selected' : ''}>Diaria / semanal</option>
      <option value="once" ${r.kind === 'once' ? 'selected' : ''}>Una vez</option>
      <option value="interval" ${r.kind === 'interval' ? 'selected' : ''}>Cada cierto tiempo</option></select>
      <span data-k="daily">a las <input type="time" name="time" value="${hhmm(r.minuteOfDay || 540)}"></span>
      <span data-k="once"><input type="datetime-local" name="at" value="${r.at ? localDateTime(r.at) : localDateTime(Date.now() + 3600000)}"></span>
      <span data-k="interval">cada <input type="number" name="interval" min="15" value="${r.intervalMinutes || 60}" style="width:80px"> min</span></div>
    <div class="line days" data-k="daily">${DAYS.map((d, i) => `<label><input type="checkbox" name="d${i + 1}" ${r.days.includes(i + 1) ? 'checked' : ''}> ${d}</label>`).join('')}
      <span class="muted small">(ninguno = todos los días)</span></div>
    <div class="line"><label><input type="checkbox" name="notify" ${r.notify !== false ? 'checked' : ''}> Avisar con el resultado</label></div>
    <div class="line"><button class="btn primary" type="submit">Guardar</button><button class="btn" type="button" data-a="cancel">Cancelar</button></div></form>`;
}

function bindRoutineForm(form, body, items) {
  const showKind = () => form.querySelectorAll('[data-k]').forEach((e) => e.classList.toggle('hidden', e.dataset.k !== form.kind.value));
  form.kind.onchange = showKind;
  showKind();
  form.querySelector('[data-a=cancel]').onclick = () => renderRoutines(body, items);
  form.onsubmit = async (e) => {
    e.preventDefault();
    const [h, m] = form.time.value.split(':').map(Number);
    const r = await api('/api/routines/save', {
      id: form.dataset.id || undefined, name: form.name.value, prompt: form.prompt.value, kind: form.kind.value,
      minuteOfDay: h * 60 + m, days: DAYS.map((_, i) => i + 1).filter((d) => form['d' + d].checked),
      at: form.kind.value === 'once' ? new Date(form.at.value).getTime() : undefined,
      intervalMinutes: form.kind.value === 'interval' ? Number(form.interval.value) : undefined,
      notify: form.notify.checked,
    });
    if (r.error) { toast('Faltan el nombre o lo que tiene que hacer.'); return; }
    renderRoutines(body, r.routines);
  };
}

function renderTools(body, groups) {
  body.innerHTML = groups.map((g) => `<div class="set-section"><h3>${esc(g.category)}</h3><div class="help muted small">${esc(g.description)}</div>
    ${g.tools.map((t) => `<div class="field"><div class="lab"><code>${esc(t.name)}</code> · ${esc(t.title)}
      ${t.sensitive ? `<div class="help"><label><input type="checkbox" data-always="${esc(t.name)}" ${t.alwaysAllowed ? 'checked' : ''}> Permitir siempre sin preguntar</label></div>` : ''}</div>
      <label class="switch"><input type="checkbox" data-tool="${esc(t.name)}" ${t.enabled ? 'checked' : ''}><span></span></label></div>`).join('')}</div>`).join('');
  body.querySelectorAll('[data-tool]').forEach((el) => el.onchange = () => api('/api/tools', { name: el.dataset.tool, enabled: el.checked }));
  body.querySelectorAll('[data-always]').forEach((el) => el.onchange = () => api('/api/tools', { name: el.dataset.always, alwaysAllowed: el.checked }));
}

// ---- Wiring -----------------------------------------------------------------------------------------------

$('mic').innerHTML = ICON.mic;
$('talk').innerHTML = ICON.headset;
$('mic').onclick = toggleDictation;
$('talk').onclick = toggleTalk;
$('open-settings').onclick = () => openSettings();

hello();
