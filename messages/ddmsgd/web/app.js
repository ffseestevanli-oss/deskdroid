'use strict';
// Shared UI for the phone (WebView) and the desktop (.adpk window). Talks only to ddmsgd.

const $ = (id) => document.getElementById(id);
const hashConv = (location.hash.match(/conv=([^&]+)/) || [])[1];
const token = (() => {
  const m = location.hash.match(/token=([0-9a-f]+)/);
  if (m) { localStorage.setItem('ddmsg-token', m[1]); history.replaceState(null, '', location.pathname); }
  return localStorage.getItem('ddmsg-token') || '';
})();
// window.DeskDroidMessages exists only in the phone app's WebView.
const phone = window.DeskDroidMessages || null;

const state = { convs: new Map(), open: null, msgs: [], status: {}, typingTimer: 0 };

async function api(path, opts = {}) {
  const res = await fetch(path, { ...opts, headers: { 'Authorization': 'Bearer ' + token, 'Content-Type': 'application/json', ...(opts.headers || {}) } });
  if (!res.ok) throw new Error((await res.text()).trim() || res.statusText);
  return res.status === 204 || res.status === 202 ? null : res.json();
}

// ---------- conversations ----------
function avatar(c) {
  const el = document.createElement('div');
  el.className = 'avatar';
  el.style.background = c.color || '#7f8c8d';
  el.textContent = c.group ? '#' : (c.name.match(/[\p{L}\p{N}]/u) || ['?'])[0].toUpperCase();
  return el;
}

function when(ms) {
  const d = new Date(ms), now = new Date();
  if (d.toDateString() === now.toDateString()) return d.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
  if (now - d < 6 * 864e5) return d.toLocaleDateString([], { weekday: 'short' });
  return d.toLocaleDateString([], { month: 'short', day: 'numeric' });
}

function renderConvs() {
  const q = $('search').value.trim().toLowerCase();
  const list = [...state.convs.values()].sort((a, b) => b.time - a.time)
    .filter((c) => !q || c.name.toLowerCase().includes(q) || c.snippet.toLowerCase().includes(q));
  const ul = $('convs');
  ul.replaceChildren(...list.map((c) => {
    const li = document.createElement('li');
    li.className = (c.unread ? 'unread ' : '') + (state.open === c.id ? 'active' : '');
    const name = Object.assign(document.createElement('span'), { className: 'name', textContent: c.name });
    const time = Object.assign(document.createElement('span'), { className: 'time', textContent: when(c.time) });
    const snip = Object.assign(document.createElement('span'), { className: 'snip', textContent: c.snippet });
    li.append(avatar(c), name, time, snip);
    li.onclick = () => openConv(c.id);
    return li;
  }));
}

async function loadConvs() {
  const list = await api('/api/conversations');
  state.convs = new Map((list || []).map((c) => [c.id, c]));
  renderConvs();
  const want = state.wantConv || hashConv;
  if (want && state.convs.has(want) && state.open !== want) { state.wantConv = null; openConv(want); }
}
// The phone app calls this when Android asks to open a chat (notification, sms: link).
window.ddOpenConv = (id) => { if (state.convs.has(id)) openConv(id); else { state.wantConv = id; loadConvs().catch(() => {}); } };

// ---------- messages ----------
function renderMsgs() {
  const box = $('msgs');
  const atBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 80;
  const conv = state.convs.get(state.open) || {};
  const out = [];
  let lastDay = '';
  state.msgs.forEach((m, i) => {
    const day = new Date(m.time).toDateString();
    if (day !== lastDay) { out.push(Object.assign(document.createElement('div'), { className: 'day', textContent: new Date(m.time).toLocaleDateString([], { weekday: 'long', month: 'short', day: 'numeric' }) })); lastDay = day; }
    const b = document.createElement('div');
    b.className = 'msg' + (m.me ? ' me' : '');
    if (conv.group && !m.me) b.append(Object.assign(document.createElement('span'), { className: 'from', textContent: m.from }));
    b.append(document.createTextNode(m.text || (m.media && m.media.length ? '[' + (m.media[0].name || 'attachment') + ']' : '')));
    out.push(b);
    const next = state.msgs[i + 1];
    if (!next || next.me !== m.me || next.time - m.time > 5 * 60e3) {
      const meta = Object.assign(document.createElement('div'), { className: 'meta' + (m.me ? ' me' : '') });
      meta.textContent = new Date(m.time).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' }) + (m.me ? ' · ' + m.status : '');
      out.push(meta);
    }
  });
  box.replaceChildren(...out);
  if (atBottom || box.dataset.fresh) { box.scrollTop = box.scrollHeight; delete box.dataset.fresh; }
}

async function openConv(id) {
  state.open = id;
  const c = state.convs.get(id);
  $('chat-name').textContent = c.name;
  $('chat-kind').textContent = c.rcs ? 'RCS chat' : 'SMS/MMS';
  $('text').placeholder = c.rcs ? 'RCS message' : 'Text message';
  $('composer').hidden = false;
  $('typing').hidden = true;
  $('app').className = 'show-chat';
  renderConvs();
  state.msgs = [];
  $('msgs').dataset.fresh = '1';
  const { messages } = await api(`/api/conversations/${encodeURIComponent(id)}/messages`);
  if (state.open !== id) return;
  state.msgs = messages;
  renderMsgs();
  markRead();
  $('text').focus();
}

function markRead() {
  const c = state.convs.get(state.open);
  if (!c || !c.unread || document.hidden) return;
  const last = state.msgs[state.msgs.length - 1];
  api(`/api/conversations/${encodeURIComponent(c.id)}/read`, { method: 'POST', body: JSON.stringify({ msg: last ? last.id : '' }) }).catch(() => {});
}

function upsertMsg(m) {
  const i = state.msgs.findIndex((x) => x.id === m.id || (m.tmp && x.tmp === m.tmp));
  if (i >= 0) state.msgs[i] = m; else state.msgs.push(m);
  state.msgs.sort((a, b) => a.time - b.time);
}

$('composer').onsubmit = async (e) => {
  e.preventDefault();
  const text = $('text').value.trim();
  if (!text || !state.open) return;
  const tmp = 'tmp_' + Date.now() + '_' + Math.random().toString(36).slice(2, 8);
  upsertMsg({ id: tmp, tmp, conv: state.open, me: true, from: 'You', text, time: Date.now(), status: 'sending' });
  $('text').value = ''; autosize();
  $('msgs').dataset.fresh = '1';
  renderMsgs();
  try {
    await api(`/api/conversations/${encodeURIComponent(state.open)}/messages`, { method: 'POST', body: JSON.stringify({ text, tmp }) });
  } catch (err) {
    upsertMsg({ id: tmp, tmp, conv: state.open, me: true, from: 'You', text, time: Date.now(), status: 'failed: ' + err.message });
    renderMsgs();
  }
};
function autosize() { const t = $('text'); t.style.height = 'auto'; t.style.height = Math.min(t.scrollHeight, 140) + 'px'; }
$('text').oninput = autosize;
$('text').onkeydown = (e) => { if (e.key === 'Enter' && !e.shiftKey && !matchMedia('(pointer: coarse)').matches) { e.preventDefault(); $('composer').requestSubmit(); } };
$('back').onclick = () => { state.open = null; $('app').className = 'show-list'; renderConvs(); };
$('search').oninput = renderConvs;
document.addEventListener('visibilitychange', markRead);

// ---------- status and pairing ----------
function applyStatus(s) {
  const was = state.status;
  state.status = s;
  const pill = $('conn');
  pill.className = 'pill ' + (s.connected && s.phoneOnline ? 'ok' : s.paired ? 'bad' : '');
  pill.textContent = s.backend === 'demo' ? 'demo' : s.mode === 'sms' ? (s.connected ? 'SMS' : 'SMS offline')
    : !s.paired ? 'not paired' : !s.connected ? 'offline' : s.phoneOnline ? 'connected' : 'phone asleep';
  $('mode-row').hidden = s.mode === 'demo';
  $('mode').value = s.mode;
  const sms = s.mode === 'sms';
  $('pair').hidden = sms || s.paired;
  $('sms-setup').hidden = !sms || !(s.needsSetup === 'bridge' || s.needsSetup === 'permission');
  $('sms-bridge-hint').hidden = !!phone && s.needsSetup !== 'bridge';
  $('sms-phone-actions').hidden = !phone || s.needsSetup === 'bridge';
  $('default-banner').hidden = !(sms && s.needsSetup === 'default' && phone);
  $('sms-error').hidden = !(sms && s.error && s.needsSetup !== 'bridge');
  $('sms-error').textContent = s.error || '';
  $('emoji-box').hidden = !s.pairEmoji;
  $('emoji').textContent = s.pairEmoji || '';
  $('qr-box').hidden = !s.pairQR;
  if (s.pairQR && s.pairQR !== was.pairQR) $('qr').src = '/api/pair/qr.png?token=' + token + '&t=' + Date.now();
  $('pair-error').hidden = !s.error;
  $('pair-error').textContent = s.error || '';
  if (s.paired && s.connected && (!(was.paired && was.connected) || was.mode !== s.mode)) {
    if (was.mode && was.mode !== s.mode) { state.open = null; state.msgs = []; $('app').className = 'show-list'; $('composer').hidden = true; $('chat-name').textContent = 'Pick a conversation'; $('chat-kind').textContent = ''; renderMsgs(); }
    loadConvs().catch(showErr);
  }
  if (!s.paired) { state.convs = new Map(); renderConvs(); }
}

$('pair-google').onclick = () => { $('pair-google-steps').hidden = false; $('pair-google').hidden = true; };
// ddmsgd reads the Google sign-in from Etherium's profile; the phone then asks to confirm an emoji.
$('pair-etherium').onclick = () => {
  $('pair-error').hidden = true;
  api('/api/pair/etherium', { method: 'POST' }).catch(showErr);
};
// The new status arrives over /api/events; applying this reply too could undo a newer one.
function setMode(mode) { return api('/api/mode', { method: 'POST', body: JSON.stringify({ mode }) }).catch(showErr); }
$('use-sms').onclick = () => setMode('sms');
$('back-to-google').onclick = () => setMode('google');
$('mode').onchange = (e) => setMode(e.target.value);
$('make-default').onclick = $('make-default-2').onclick = () => phone && phone.requestSmsRole();
$('sms-perms').onclick = () => phone && phone.requestSmsPermissions();
$('pair-qr').onclick = () => api('/api/pair/qr', { method: 'POST' }).then(applyStatus).catch(showErr);

function showErr(err) { $('pair-error').hidden = false; $('pair-error').textContent = err.message; }

// ---------- live events ----------
function listen() {
  const es = new EventSource('/api/events?token=' + encodeURIComponent(token));
  es.onmessage = (ev) => {
    const e = JSON.parse(ev.data);
    if (e.type === 'status') applyStatus(e.status);
    else if (e.type === 'conversation') { state.convs.set(e.conv.id, e.conv); renderConvs(); if (e.conv.id === state.open) markRead(); }
    else if (e.type === 'message' && e.msg.conv === state.open) { upsertMsg(e.msg); renderMsgs(); }
    else if (e.type === 'refresh') { loadConvs().catch(() => {}); if (state.open) api(`/api/conversations/${encodeURIComponent(state.open)}/messages`).then((r) => { state.msgs = r.messages; renderMsgs(); }).catch(() => {}); }
    else if (e.type === 'typing' && e.convId === state.open) {
      $('typing').hidden = !e.typing;
      clearTimeout(state.typingTimer);
      if (e.typing) state.typingTimer = setTimeout(() => { $('typing').hidden = true; }, 15000);
    }
  };
  es.onerror = () => { $('conn').textContent = 'reconnecting'; $('conn').className = 'pill bad'; };
}

if (!token) showErr(new Error('Missing access token. Open Messages from DeskDroid.'));
else listen();
