/*
 * Classify, Route, Resolve — the bundled UI. Plain JavaScript, no framework, no build step.
 *
 *   1. start()        reads GET /v1/app (title, what a record is called), then opens the app if this
 *                     tab is signed in, otherwise shows sign-in.
 *   2. signIn()       POST /v1/auth/login → keeps the token for this tab → openApp().
 *   3. Customers get the Assistant: issue chips and free text go to the Chat API; replies stream
 *      back as message / chips / button / handoff / notice / debug events. Trees answer without an
 *      LLM; open questions go to the LLM agents. The bot never acts: its buttons name an app screen.
 *   4. Business users get the Flow builder: compose a flow in product words, check it, try it on a
 *      demo customer, publish it — live from the next conversation, no restart.
 * A 401 from any call signs the user out.
 */

/** Everything the page knows right now. */
const state = {
  app: null,         // GET /v1/app: title, tagline, login hint, record noun and kinds
  token: null,       // bearer token from sign-in
  role: null,        // CUSTOMER or BUSINESS
  displayName: null,
  tab: 'assistant',  // 'assistant' or 'builder'
  me: null,          // GET /v1/me: { accountId, name }
  chat: null,        // Assistant, see chatInitial()
  fb: null,          // Flow builder, see fbInitial()
};

const $ = (id) => document.getElementById(id);

// ------------------------------------------------------------------ formatting

function num(n) {
  return Number(n).toLocaleString();
}

function dateTime(instant) {
  return new Date(instant).toLocaleString(undefined, {
    day: 'numeric', month: 'short', year: 'numeric', hour: 'numeric', minute: '2-digit',
  });
}

/** 1 → "1 problem", 3 → "3 problems". */
function plural(n, word) {
  return `${n} ${word}${n === 1 ? '' : 's'}`;
}

/** Escapes text before it goes into innerHTML. */
function esc(text) {
  return String(text ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

// ------------------------------------------------------------------ API

/**
 * Calls a /v1 path with the bearer token; throws the API error message on failure.
 * A 401 means the token is no longer valid, so the user is sent back to sign-in.
 */
async function api(path, options = {}) {
  const res = await fetch(path, { ...options, headers: { ...options.headers, Authorization: `Bearer ${state.token}` } });
  if (res.status === 401) {
    signOut('Please sign in again.');
    throw new Error('Signed out');
  }
  if (!res.ok) {
    const body = await res.json().catch(() => ({}));
    throw Object.assign(new Error(body.message || `Request failed (${res.status})`), { code: body.code, details: body.details });
  }
  return res;
}

async function getJson(path) {
  return (await api(path)).json();
}

/** Shows an error banner with a Retry button that runs {@code retry}. */
function showError(message, retry) {
  if (!state.token) return;
  const box = $('error');
  box.innerHTML = `<span>${esc(message)}</span><button type="button">Retry</button>`;
  box.querySelector('button').onclick = () => { box.hidden = true; retry(); };
  box.hidden = false;
}

function toast(message, variant = 'success') {
  const el = document.createElement('div');
  el.className = `ui-toast ui-toast-${variant}`;
  el.setAttribute('role', 'status');
  el.innerHTML = `${icon(variant === 'success' ? 'circleCheck' : 'circleAlert')}<span>${esc(message)}</span>`;
  $('toaster').append(el);
  setTimeout(() => { el.classList.add('ui-toast-out'); setTimeout(() => el.remove(), 250); }, 4000);
}

// ------------------------------------------------------------------ sign in / out

/** The session (token, role, name) in sessionStorage: kept for this tab only. */
const session = {
  load() {
    try { return JSON.parse(sessionStorage.getItem('crr-session')) || {}; } catch (e) { return {}; }
  },
  save(value) {
    try { sessionStorage.setItem('crr-session', JSON.stringify(value)); } catch (e) { /* storage blocked */ }
  },
  clear() {
    try { sessionStorage.removeItem('crr-session'); } catch (e) { /* ignore */ }
  },
};

/** Entry point: dresses the page for the domain, wires the buttons, opens the app if signed in. */
async function start() {
  $('loginForm').onsubmit = signIn;
  $('signOut').onclick = () => signOut();
  $('tabs').querySelectorAll('[data-tab]').forEach((b) => { b.onclick = () => showTab(b.dataset.tab); });
  try {
    state.app = await (await fetch('/v1/app')).json();
  } catch (e) {
    state.app = { title: 'Assistant', tagline: '', loginHint: '', recordNoun: 'record', recordNounPlural: 'records', recordKinds: [] };
  }
  document.title = state.app.title;
  $('appTitle').textContent = state.app.title;
  $('chatTitle').textContent = state.app.title;
  $('chatTagline').textContent = state.app.tagline;
  $('loginHint').textContent = state.app.loginHint;
  const saved = session.load();
  if (saved.token) {
    Object.assign(state, { token: saved.token, role: saved.role, displayName: saved.displayName });
    openApp();
  } else {
    showLogin();
  }
}

function showLogin(message) {
  $('loginView').hidden = false;
  $('assistantView').hidden = $('builderView').hidden = $('tabs').hidden = $('who').hidden = true;
  $('error').hidden = true;
  $('loginError').hidden = !message;
  $('loginError').textContent = message || '';
  $('username').focus();
}

async function signIn(event) {
  event.preventDefault();
  const button = $('loginForm').querySelector('button');
  button.disabled = true;
  try {
    const res = await fetch('/v1/auth/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username: $('username').value.trim(), password: $('password').value }),
    });
    const body = await res.json().catch(() => ({}));
    if (!res.ok) {
      showLogin(body.message || `Sign-in failed (${res.status})`);
      return;
    }
    Object.assign(state, { token: body.token, role: body.role, displayName: body.name });
    session.save({ token: state.token, role: state.role, displayName: state.displayName });
    $('password').value = '';
    openApp();
  } catch (e) {
    showLogin(`Sign-in failed: ${e.message}`);
  } finally {
    button.disabled = false;
  }
}

function signOut(message) {
  session.clear();
  Object.assign(state, { token: null, role: null, displayName: null, me: null, chat: null, fb: null });
  $('chatLog').innerHTML = '';
  $('debugTurns').innerHTML = '';
  showLogin(message);
}

/** Customers see the Assistant; business users see only the Flow builder (the API enforces both). */
function openApp() {
  $('loginView').hidden = true;
  $('tabs').hidden = $('who').hidden = false;
  const business = state.role === 'BUSINESS';
  $('tabs').querySelectorAll('[data-tab]').forEach((b) => { b.hidden = business !== (b.dataset.tab === 'builder'); });
  $('whoName').textContent = state.displayName || '';
  showTab(business ? 'builder' : 'assistant');
}

function showTab(tab) {
  state.tab = tab;
  $('tabs').querySelectorAll('[data-tab]').forEach((b) => b.classList.toggle('active', b.dataset.tab === tab));
  $('assistantView').hidden = tab !== 'assistant';
  $('builderView').hidden = tab !== 'builder';
  $('error').hidden = true;
  if (tab === 'builder') loadBuilder();
  else loadAssistant();
}

/** Who is signed in (once per sign-in). */
async function loadMe() {
  if (!state.me) state.me = await getJson('/v1/me');
  $('whoName').textContent = state.me.name;
}

// ------------------------------------------------------------------ icons (Lucide, the set shadcn uses)

/** Lucide icons (the set shadcn uses), inlined so there is nothing to load. */
const ICONS = {
  upload: '<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="17 8 12 3 7 8"/><line x1="12" x2="12" y1="3" y2="15"/>',
  download: '<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" x2="12" y1="15" y2="3"/>',
  file: '<path d="M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7Z"/><path d="M14 2v4a2 2 0 0 0 2 2h4"/><path d="M10 9H8"/><path d="M16 13H8"/><path d="M16 17H8"/>',
  eye: '<path d="M2.062 12.348a1 1 0 0 1 0-.696 10.75 10.75 0 0 1 19.876 0 1 1 0 0 1 0 .696 10.75 10.75 0 0 1-19.876 0"/><circle cx="12" cy="12" r="3"/>',
  x: '<path d="M18 6 6 18"/><path d="m6 6 12 12"/>',
  check: '<path d="M20 6 9 17l-5-5"/>',
  chevronDown: '<path d="m6 9 6 6 6-6"/>',
  loader: '<path d="M21 12a9 9 0 1 1-6.219-8.56"/>',
  phone: '<rect width="14" height="20" x="5" y="2" rx="2" ry="2"/><path d="M12 18h.01"/>',
  layers: '<path d="m12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0l8.58-3.9a1 1 0 0 0 0-1.83Z"/><path d="m22 17.65-9.17 4.16a2 2 0 0 1-1.66 0L2 17.65"/><path d="m22 12.65-9.17 4.16a2 2 0 0 1-1.66 0L2 12.65"/>',
  circleCheck: '<circle cx="12" cy="12" r="10"/><path d="m9 12 2 2 4-4"/>',
  circleAlert: '<circle cx="12" cy="12" r="10"/><line x1="12" x2="12" y1="8" y2="12"/><line x1="12" x2="12.01" y1="16" y2="16"/>',
  copy: '<rect width="14" height="14" x="8" y="8" rx="2" ry="2"/><path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2"/>',
  refresh: '<path d="M3 12a9 9 0 0 1 9-9 9.75 9.75 0 0 1 6.74 2.74L21 8"/><path d="M21 3v5h-5"/><path d="M21 12a9 9 0 0 1-9 9 9.75 9.75 0 0 1-6.74-2.74L3 16"/><path d="M8 16H3v5"/>',
  card: '<rect width="20" height="14" x="2" y="5" rx="2"/><line x1="2" x2="22" y1="10" y2="10"/>',
  bank: '<line x1="3" x2="21" y1="22" y2="22"/><line x1="6" x2="6" y1="18" y2="11"/><line x1="10" x2="10" y1="18" y2="11"/><line x1="14" x2="14" y1="18" y2="11"/><line x1="18" x2="18" y1="18" y2="11"/><polygon points="12 2 20 7 4 7"/>',
  wallet: '<path d="M19 7V4a1 1 0 0 0-1-1H5a2 2 0 0 0 0 4h15a1 1 0 0 1 1 1v4h-3a2 2 0 0 0 0 4h3a1 1 0 0 0 1-1v-2a1 1 0 0 0-1-1"/><path d="M3 5v14a2 2 0 0 0 2 2h15a1 1 0 0 0 1-1v-4"/>',
  calendar: '<path d="M8 2v4"/><path d="M16 2v4"/><rect width="18" height="18" x="3" y="4" rx="2"/><path d="M3 10h18"/>',
  arrowDown: '<path d="M12 5v14"/><path d="m19 12-7 7-7-7"/>',
  plus: '<path d="M5 12h14"/><path d="M12 5v14"/>',
  arrowUp: '<path d="m5 12 7-7 7 7"/><path d="M12 19V5"/>',
  trash: '<path d="M3 6h18"/><path d="M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6"/><path d="M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2"/>',
  play: '<polygon points="6 3 20 12 6 21 6 3"/>',
  save: '<path d="M15.2 3a2 2 0 0 1 1.4.6l3.8 3.8a2 2 0 0 1 .6 1.4V19a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z"/><path d="M17 21v-7a1 1 0 0 0-1-1H8a1 1 0 0 0-1 1v7"/><path d="M7 3v4a1 1 0 0 0 1 1h7"/>',
  rocket: '<path d="M4.5 16.5c-1.5 1.26-2 5-2 5s3.74-.5 5-2c.71-.84.7-2.13-.09-2.91a2.18 2.18 0 0 0-2.91-.09z"/><path d="m12 15-3-3a22 22 0 0 1 2-3.95A12.88 12.88 0 0 1 22 2c0 2.72-.78 7.5-6 11a22.35 22.35 0 0 1-4 2z"/>',
  search: '<circle cx="11" cy="11" r="8"/><path d="m21 21-4.3-4.3"/>',
  wifi: '<path d="M12 20h.01"/><path d="M2 8.82a15 15 0 0 1 20 0"/><path d="M5 12.859a10 10 0 0 1 14 0"/><path d="M8.5 16.429a5 5 0 0 1 7 0"/>',
  phoneCall: '<path d="M22 16.92v3a2 2 0 0 1-2.18 2 19.79 19.79 0 0 1-8.63-3.07 19.5 19.5 0 0 1-6-6 19.79 19.79 0 0 1-3.07-8.67A2 2 0 0 1 4.11 2h3a2 2 0 0 1 2 1.72 12.84 12.84 0 0 0 .7 2.81 2 2 0 0 1-.45 2.11L8.09 9.91a16 16 0 0 0 6 6l1.27-1.27a2 2 0 0 1 2.11-.45 12.84 12.84 0 0 0 2.81.7A2 2 0 0 1 22 16.92z"/>',
  message: '<path d="M7.9 20A9 9 0 1 0 4 16.1L2 22Z"/>',
  clock: '<circle cx="12" cy="12" r="10"/><polyline points="12 6 12 12 16 14"/>',
  repeat: '<path d="m17 2 4 4-4 4"/><path d="M3 11v-1a4 4 0 0 1 4-4h14"/><path d="m7 22-4-4 4-4"/><path d="M21 13v1a4 4 0 0 1-4 4H3"/>',
  globe: '<circle cx="12" cy="12" r="10"/><path d="M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20"/><path d="M2 12h20"/>',
  columns: '<rect width="18" height="18" x="3" y="3" rx="2"/><path d="M9 3v18"/><path d="M15 3v18"/>',
  tv: '<rect width="20" height="15" x="2" y="7" rx="2" ry="2"/><polyline points="17 2 12 7 7 2"/>',
  zap: '<path d="M4 14a1 1 0 0 1-.78-1.63l9.9-10.2a.5.5 0 0 1 .86.46l-1.92 6.02A1 1 0 0 0 13 10h7a1 1 0 0 1 .78 1.63l-9.9 10.2a.5.5 0 0 1-.86-.46l1.92-6.02A1 1 0 0 0 11 14z"/>',
  inbox: '<polyline points="22 12 16 12 14 15 10 15 8 12 2 12"/><path d="M5.45 5.11 2 12v6a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-6l-3.45-6.89A2 2 0 0 0 16.76 4H7.24a2 2 0 0 0-1.79 1.11z"/>',
};

/** One icon as inline SVG; decorative, so hidden from screen readers. */
function icon(name, extraClass = '') {
  return `<svg class="ui-icon ${extraClass}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"
    stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${ICONS[name]}</svg>`;
}

// ------------------------------------------------------------------ Assistant
//
// Tab lifecycle:
//   loadAssistant()  GET /v1/chat/issues once, then shows the welcome + issue chips.
//   sendChat()       creates the session lazily (POST /sessions, with the entry context if the
//                    chat was opened from a card button), then POSTs the turn and reads the
//                    SSE reply: message / chips / button / handoff / done.
// The bot's buttons only open app screens: in a real app the user confirms every action there;
// this generic UI shows which screen would open. "New chat" starts a fresh session.

function chatInitial() {
  return {
    sessionId: null,   // created on the first send
    issues: [],        // GET /chat/issues
    entry: null,       // {intent, record, screen} when opened from a screen's button
    prefill: '',       // composer text suggested by an entry button (the user sends it)
    busy: false,
    started: false,    // a first message exists, so the welcome is gone
    debugAvailable: false, // the server allows debug mode (crr.debug.enabled)
  };
}

/** The Debug switch's state, remembered per browser (a convenience; the server decides availability). */
const chatDebugPref = {
  get() { try { return localStorage.getItem('chatDebug') === '1'; } catch (e) { return false; } },
  set(on) { try { localStorage.setItem('chatDebug', on ? '1' : '0'); } catch (e) { /* storage blocked */ } },
};

function chatDebugOn() {
  return Boolean(state.chat?.debugAvailable && chatDebugPref.get());
}

/** Opens the tab: fetches the chips once and shows the welcome. */
async function loadAssistant() {
  if (!state.chat) state.chat = chatInitial();
  const chat = state.chat;
  try {
    await loadMe();
    if (!chat.issues.length) {
      const res = await getJson('/v1/chat/issues');
      chat.issues = res.issues;
      chat.debugAvailable = Boolean(res.debugAvailable);
    }
  } catch (e) {
    showError(`Could not load the assistant: ${e.message}`, loadAssistant);
    return;
  }
  wireChat();
  applyDebugLayout();
  if (!chat.started) renderChatWelcome();
  if (chat.prefill) {
    $('chatInput').value = chat.prefill;
    chat.prefill = '';
    $('chatInput').focus();
  }
}

function wireChat() {
  $('chatForm').onsubmit = (e) => {
    e.preventDefault();
    const text = $('chatInput').value.trim();
    if (!text || state.chat.busy) return;
    $('chatInput').value = '';
    sendChat({ text });
  };
  $('chatNew').onclick = () => {
    state.chat = chatInitial();
    $('chatLog').innerHTML = '';
    $('debugTurns').innerHTML = '';
    loadAssistant();
  };
  $('debugToggle').onchange = (e) => { chatDebugPref.set(e.target.checked); applyDebugLayout(); };
  $('debugCheck').onclick = (e) => checkConnections(e.currentTarget);
  $('debugClear').onclick = () => { $('debugTurns').innerHTML = ''; $('debugHealth').innerHTML = ''; };
}

/** Shows the switch when the server allows debug mode, and the panel when it is on. */
function applyDebugLayout() {
  const available = state.chat?.debugAvailable;
  $('debugToggleWrap').hidden = !available;
  $('debugToggle').checked = chatDebugOn();
  $('debugCard').hidden = !chatDebugOn();
  $('assistantView').classList.toggle('ui-debugging', chatDebugOn());
  if (chatDebugOn() && !$('debugTurns').children.length && !$('debugHealth').children.length) {
    $('debugTurns').innerHTML = `<p class="ui-muted ui-text-sm" style="margin:0">Send a message: each turn's steps appear here.</p>`;
  }
}

function renderChatWelcome() {
  $('chatLog').innerHTML = '';
  chatBubble('bot', `Hi ${esc(state.me.name.split(' ')[0])} — what do you need help with?`);
  chatChips(state.chat.issues.map((i) => ({ id: i.chipId, label: i.label })), 'chip');
}

/**
 * Opens the Assistant from another screen's button, with that screen's record and a suggested first
 * message (an embedding app calls this, e.g. "Explain this invoice").
 */
function openAssistant(intent, record, screen, prefill) {
  state.chat = chatInitial();                       // a new entry point starts a new context
  state.chat.entry = { intent, record, screen };
  state.chat.prefill = prefill;
  showTab('assistant');
}

// ---------------------------------------------------------------- rendering

function chatBubble(who, text, aiTag = false) {
  const el = document.createElement('div');
  el.className = `ui-msg ui-msg-${who}`;
  // Escaped first, then only **bold** is honoured (Gemini writes Markdown); nothing else becomes HTML.
  el.innerHTML = esc(text).replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>');
  if (aiTag) el.innerHTML += '<span class="ui-msg-tag">AI-generated</span>';
  $('chatLog').append(el);
  el.scrollIntoView({ block: 'end' });
  return el;
}

/** A row of tappable chips; {@code kind} decides what a tap sends (chipId or optionId). */
function chatChips(chips, kind) {
  const row = document.createElement('div');
  row.className = 'ui-chat-chips';
  chips.forEach((c) => {
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'ui-btn ui-btn-outline ui-btn-sm';
    b.textContent = c.label;
    b.onclick = () => {
      if (state.chat.busy) return;
      row.remove();
      sendChat(kind === 'chip' ? { chipId: c.id, label: c.label } : { optionId: c.id, label: c.label });
    };
    row.append(b);
  });
  $('chatLog').append(row);
  row.scrollIntoView({ block: 'end' });
}

/** The bot's action button: opens the named screen; the user confirms there. */
function chatActionButton(label, screen, params) {
  const wrap = document.createElement('div');
  wrap.className = 'ui-chat-action';
  const b = document.createElement('button');
  b.type = 'button';
  b.className = 'ui-btn ui-btn-sm';
  b.innerHTML = `${icon('zap')} ${esc(label)}`;
  b.onclick = () => openChatScreen(screen, params || {});
  wrap.append(b);
  $('chatLog').append(wrap);
  wrap.scrollIntoView({ block: 'end' });
}

/**
 * The bot never acts: its buttons open an app screen where the user confirms. This engine has no
 * app screens of its own, so it shows which screen (and parameters) the host app would open.
 */
function openChatScreen(screen, params) {
  const entries = Object.entries(params || {});
  const dialog = $('screenDialog');
  dialog.innerHTML = `<div class="ui-dialog-inner">
    <div class="ui-dialog-header"><h2 class="ui-dialog-title" id="screenDialogTitle">Opens the “${esc(screen)}” screen</h2></div>
    <div class="crr-screen">
      <p class="ui-muted ui-text-sm" style="margin:0">In your app, this button opens the <code>${esc(screen)}</code> screen${entries.length ? ' with' : ''}
        ${entries.map(([k, v]) => `<code>${esc(k)}=${esc(v)}</code>`).join(' ')}. The user confirms any action there —
        the assistant never pays, buys or changes anything itself.</p>
    </div>
    <div class="ui-dialog-footer"><button type="button" class="ui-btn" id="screenClose">OK</button></div></div>`;
  $('screenClose').onclick = () => dialog.close();
  dialog.showModal();
}

// ---------------------------------------------------------------- one turn

/** Sends one turn ({text} | {chipId} | {optionId}) and renders the SSE reply. */
async function sendChat(turn) {
  const chat = state.chat;
  chat.busy = true;
  chat.started = true;
  $('chatSend').disabled = true;
  chatBubble('user', turn.label || turn.text);
  const typing = document.createElement('div');
  typing.className = 'ui-chat-typing';
  typing.innerHTML = '<span></span><span></span><span></span>';
  $('chatLog').append(typing);
  try {
    if (!chat.sessionId) {
      const res = await api('/v1/chat/sessions', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(chat.entry ? { intent: chat.entry.intent, record: chat.entry.record, screen: chat.entry.screen } : {}),
      });
      chat.sessionId = (await res.json()).sessionId;
    }
    const res = await api(`/v1/chat/sessions/${chat.sessionId}/messages`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ text: turn.text, chipId: turn.chipId, optionId: turn.optionId, debug: chatDebugOn() }),
    });
    await readChatStream(res, typing);
  } catch (e) {
    typing.remove();
    if (state.token) chatBubble('note', `Something went wrong: ${e.message}. Try again.`);
  } finally {
    typing.remove();
    chat.busy = false;
    $('chatSend').disabled = false;
  }
}

/** Parses the SSE body (event: name / data: json) and renders each reply event. */
async function readChatStream(res, typing) {
  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    let cut;
    while ((cut = buffer.indexOf('\n\n')) >= 0) {
      const block = buffer.slice(0, cut);
      buffer = buffer.slice(cut + 2);
      const name = (block.match(/^event: (.*)$/m) || [])[1];
      const data = (block.match(/^data: (.*)$/m) || [])[1];
      if (name && name !== 'done') renderChatEvent(name, JSON.parse(data || '{}'), typing);
    }
  }
}

function renderChatEvent(name, data, typing) {
  typing.remove();
  if (name === 'message') {
    chatBubble('bot', data.text, Boolean(data.ai));
  } else if (name === 'chips') {
    chatChips(data.chips, 'option');
  } else if (name === 'button') {
    chatActionButton(data.label, data.screen, data.params);
  } else if (name === 'notice') {
    const el = document.createElement('div');
    el.className = 'ui-msg-notice';
    el.textContent = data.text;
    $('chatLog').append(el);
  } else if (name === 'debug') {
    renderDebugTurn(data);
  } else if (name === 'handoff') {
    chatBubble('bot', data.text);
    const note = document.createElement('div');
    note.className = 'ui-alert ui-alert-warning ui-handoff';
    note.innerHTML = `${icon('circleAlert')}<div class="ui-alert-title">Ticket ${esc(data.ticketId)} raised</div>
      <div class="ui-alert-description"><p>A person will take it from here (mocked in this demo).</p></div>`;
    $('chatLog').append(note);
    note.scrollIntoView({ block: 'end' });
  }
}


// ------------------------------------------------------------------ Assistant debug panel
//
// Each turn sent with debug on ends with a "debug" SSE event: the turn's steps (ChatTrace) and the
// server log lines it produced (LogTail). They render here as a collapsible timeline per turn;
// a step with a payload (classifier request/response, tool args/result, LLM usage, root cause)
// opens on click. "Check connections" asks GET /v1/chat/diagnostics whether the Jev and Gemini keys work.

function renderDebugTurn(d) {
  const box = $('debugTurns');
  if (box.firstElementChild?.tagName === 'P') box.innerHTML = '';
  box.querySelectorAll('details[open]').forEach((x) => { x.open = false; });
  const errors = d.steps.filter((s) => s.status === 'error').length;
  const warns = d.steps.filter((s) => s.status === 'warn').length;
  const turn = document.createElement('details');
  turn.className = 'ui-debug-turn';
  turn.open = true;
  turn.innerHTML = `
    <summary>
      <span class="ui-badge ui-badge-secondary">Turn ${d.turn}</span>
      <span class="ui-debug-turn-input">${esc(d.input)}</span>
      ${errors ? `<span class="ui-badge ui-badge-destructive">${errors} error${errors > 1 ? 's' : ''}</span>` : ''}
      ${warns ? `<span class="ui-badge ui-badge-warning">${warns} warning${warns > 1 ? 's' : ''}</span>` : ''}
      <span class="ui-muted ui-num">${num(d.totalMs)} ms</span>
    </summary>
    <div class="ui-debug-body">
      <div class="ui-debug-tabs" role="tablist">
        <button type="button" class="ui-btn ui-btn-sm" data-dtab="steps">Steps (${d.steps.length})</button>
        <button type="button" class="ui-btn ui-btn-outline ui-btn-sm" data-dtab="logs">Server log (${d.logs.length})</button>
      </div>
      <div data-dpanel="steps" class="ui-debug-steps">${d.steps.map(debugStepHtml).join('')}</div>
      <div data-dpanel="logs" class="ui-debug-logs" hidden>${d.logs.map((l) =>
        `<div class="lv-${esc(l.level)}">${esc(l.time)} ${esc(l.level.padEnd(5))} <span class="lg">${esc(l.logger)} [${esc(l.thread)}]</span> ${esc(l.message)}</div>`).join('')
        || '<span class="lg">No log lines in this turn\'s window.</span>'}</div>
    </div>`;
  turn.querySelectorAll('[data-dtab]').forEach((b) => {
    b.onclick = () => {
      turn.querySelectorAll('[data-dtab]').forEach((x) => x.classList.toggle('ui-btn-outline', x !== b));
      turn.querySelectorAll('[data-dpanel]').forEach((p) => { p.hidden = p.dataset.dpanel !== b.dataset.dtab; });
    };
  });
  turn.querySelectorAll('[data-has-detail]').forEach((row) => {
    row.onclick = () => {
      const next = row.nextElementSibling;
      if (next?.classList.contains('ui-debug-detail')) { next.remove(); return; }
      const pre = document.createElement('pre');
      pre.className = 'ui-debug-detail';
      pre.textContent = JSON.stringify(JSON.parse(row.dataset.detail), null, 2);
      row.after(pre);
    };
  });
  box.prepend(turn);
}

function debugStepHtml(s) {
  const detail = s.detail == null ? '' : `data-has-detail data-detail="${esc(JSON.stringify(s.detail))}"`;
  return `
    <div class="ui-debug-step is-${esc(s.status)}" ${detail} title="${s.detail == null ? '' : 'Click for details'}">
      <span class="ui-debug-step-at">+${num(s.atMs)}ms</span>
      <span class="ui-stage ui-stage-${esc(s.stage)}">${esc(s.stage)}</span>
      <span class="ui-debug-step-title">${s.status === 'error' ? '✕ ' : s.status === 'warn' ? '! ' : ''}${esc(s.title)}</span>
      <span class="ui-debug-step-ms">${s.ms == null ? '' : `${num(s.ms)} ms`}</span>
    </div>`;
}

/** "Are the keys working?" — Jev with a tiny classification, Gemini by its model metadata (no quota). */
async function checkConnections(button) {
  button.disabled = true;
  const label = button.innerHTML;
  button.innerHTML = `${icon('loader', 'ui-spin')} Checking…`;
  try {
    const r = await getJson('/v1/chat/diagnostics');
    const card = (title, ok, lines) => `
      <div class="ui-alert ${ok ? 'ui-alert-success' : 'ui-alert-destructive'}">${icon(ok ? 'circleCheck' : 'circleAlert')}
        <div class="ui-alert-title">${esc(title)}</div>
        <div class="ui-alert-description">${lines.filter(Boolean).map((l) => `<p>${esc(l)}</p>`).join('')}</div></div>`;
    const j = r.jev;
    const g = r.gemini;
    const last = g.lastFailureSeen;
    $('debugHealth').innerHTML = `<div class="ui-debug-health">
      ${card(`Jev ${j.ok ? 'working' : 'not working'}`, j.ok, [
        `${j.model} · HTTP ${j.httpStatus ?? '—'}${j.latencyMs != null ? ` · ${j.latencyMs} ms` : ''}`,
        j.probe, j.error])}
      ${card(`Gemini key ${g.keyValid ? 'valid' : 'not working'}${last ? ' · last call failed' : ''}`, g.keyValid && !last, [
        `${g.model} · model ${g.modelAvailable ? 'available' : 'unavailable'}${g.metadataLatencyMs != null ? ` · ${g.metadataLatencyMs} ms` : ''}`,
        last ? `Last failure (${last.code}): ${last.summary}` : 'No Gemini failure seen since startup.',
        g.freeTierNote, g.error])}
    </div>`;
  } catch (e) {
    $('debugHealth').innerHTML = `<div class="ui-alert ui-alert-destructive">${icon('circleAlert')}
      <div class="ui-alert-title">Diagnostics failed</div><div class="ui-alert-description"><p>${esc(e.message)}</p></div></div>`;
  } finally {
    button.disabled = false;
    button.innerHTML = label;
  }
}

// ------------------------------------------------------------------ Flow builder (business users)
//
// A business user builds a flow in product words; the server turns it into a decision tree.
//   loadBuilder()   GET /admin/flows/catalog (issues, checks, details, buttons, demo customers) + the flow list
//   openFlow(id)    the editor: issues → records → checks in order → otherwise
//   every edit      updates fb.draft; problems are re-checked after a short pause (POST …/validate)
//   Save / Try it / Publish / Take off / Restore — all live at once, no restart.

const FB_AFTER = [
  { value: 'DONE', label: 'End here' },
  { value: 'ASK_IF_HELPED', label: 'Ask "Did this help?"' },
  { value: 'HAND_TO_PERSON', label: 'Hand over to a person' },
];
/** "For which records?": all, or one record kind from the domain (catalog.recordKinds). */
function fbRecordOptions() {
  const c = state.fb.catalog;
  const kinds = c.recordKinds || [];
  return [
    { value: 'ALL', label: `All ${c.recordNounPlural}`, sub: kinds.map((k) => k.label).join(' and ') || 'Every one' },
    ...kinds.map((k) => ({ value: k.id, label: `${cap(k.label)} only`, sub: 'Others keep today’s answer' })),
  ];
}

function kindLabel(kind) {
  return state.fb.catalog.recordKinds.find((k) => k.id === kind)?.label || String(kind || '').toLowerCase();
}

function cap(s) {
  return s ? s[0].toUpperCase() + s.slice(1) : s;
}
let fbValidateTimer = null;

function fbInitial() {
  return { catalog: null, flows: [], samples: [], current: null, draft: null, dirty: false, problems: null, tryResult: null,
    tryAccount: null, tryRecord: null, busy: null };
}

/** A blank flow: everything business must fill in, with a friendly default for "Otherwise". */
function fbBlank() {
  return { name: '', description: '', issues: [], records: 'ALL', checks: [],
    otherwise: { message: '', button: '', after: 'ASK_IF_HELPED' } };
}

async function loadBuilder() {
  if (!state.fb) state.fb = fbInitial();
  const fb = state.fb;
  try {
    const [catalog, flows, samples] = await Promise.all([
      getJson('/v1/admin/flows/catalog'), getJson('/v1/admin/flows'), getJson('/v1/admin/flows/samples')]);
    fb.catalog = catalog;
    fb.flows = flows;
    fb.samples = samples;
    fb.tryAccount ||= catalog.customers[0]?.accountId;
    renderFlowList();
    if (fb.current) renderEditor(); else renderBuilderWelcome();
  } catch (e) {
    showError(`Could not load the Flow builder: ${e.message}`, loadBuilder);
  }
}

function issueName(key) {
  return state.fb.catalog.issues.find((i) => i.key === key)?.name || key;
}

function flowStatusBadge(f) {
  if (f.status === 'LIVE') return `<span class="ui-badge ui-badge-success">Live · v${f.liveVersion}</span>`;
  if (f.status === 'OFF') return '<span class="ui-badge ui-badge-secondary">Off</span>';
  return '<span class="ui-badge ui-badge-warning">Draft</span>';
}

// ---------------------------------------------------------------- left: flows + who answers what today

function renderFlowList() {
  const fb = state.fb;
  $('fbList').innerHTML = `
    <div class="ui-card-header">
      <h2 class="ui-card-title" id="fbListTitle">Flows</h2>
      <p class="ui-card-description">How the assistant answers each customer issue.</p>
      <div class="ui-card-action"><button type="button" class="ui-btn ui-btn-sm" id="fbNew">${icon('plus')} New flow</button></div>
    </div>
    <div class="ui-card-content" style="padding-bottom:0">
      <button type="button" class="ui-btn ui-btn-outline ui-btn-sm" id="fbSample" style="width:100%">${icon('zap')} Start from a sample</button>
    </div>
    <div class="ui-card-content ui-stack" style="gap:.5rem">
      ${fb.flows.length ? fb.flows.map((f) => `
        <button type="button" class="fb-flow ${fb.current?.id === f.id ? 'is-open' : ''}" data-flow="${esc(f.id)}">
          <span class="fb-flow-top"><strong>${esc(f.draft.name || 'Untitled flow')}</strong>${flowStatusBadge(f)}</span>
          <span class="ui-muted ui-text-xs">${f.draft.issues.length ? esc(f.draft.issues.map(issueName).join(' · ')) : 'No issues yet'}</span>
        </button>`).join('')
        : '<p class="ui-muted ui-text-sm" style="margin:0">No flows yet. Create one to change how the assistant answers an issue.</p>'}
      <div class="fb-section-label">Answering customers today</div>
      ${fb.catalog.issues.map((i) => `
        <div class="fb-today">
          <span class="ui-text-sm" style="font-weight:500">${esc(i.name)}</span>
          ${i.answeredBy.map((a) => `<span class="ui-muted ui-text-xs">${esc(a.records)}: ${esc(a.by)}</span>`).join('')}
        </div>`).join('')}
    </div>`;
  $('fbNew').onclick = newFlow;
  // One sample: load it. Several: show the sample cards to pick from.
  $('fbSample').onclick = () => {
    if (fb.samples.length === 1) { newFlowFromSample(fb.samples[0].id); return; }
    if (!fbConfirmDiscard()) return;
    fb.current = null; fb.dirty = false;
    renderFlowList(); renderBuilderWelcome();
  };
  $('fbList').querySelectorAll('[data-flow]').forEach((b) => { b.onclick = () => openFlow(b.dataset.flow); });
}

function renderBuilderWelcome() {
  $('fbEditor').innerHTML = `
    <div class="ui-card-content">
      <div class="ui-empty" style="padding:3rem 1rem">
        <span class="ui-dropzone-icon">${icon('layers')}</span>
        <div class="ui-empty-title" id="fbEditorTitle">Build how the assistant answers</div>
        <div class="ui-muted ui-text-sm" style="max-width:30rem">Pick the customer issues, say what to check in order —
          in product words, picked from a list — and write the reply. Check it, try it on a demo customer, publish.
          It is live for new conversations at once.</div>
        <span class="ui-row" style="margin-top:1rem;justify-content:center">
          <button type="button" class="ui-btn ui-btn-outline" id="fbNew2">${icon('plus')} New blank flow</button>
        </span>
      </div>
      <div class="fb-section-label">Or start from a ready-made sample</div>
      ${state.fb.samples.map((s) => `
        <button type="button" class="fb-flow fb-sample" data-sample="${esc(s.id)}">
          <span class="fb-flow-top"><strong>${icon('zap')} ${esc(s.title)}</strong><span class="ui-badge ui-badge-secondary">Sample</span></span>
          <span class="ui-muted ui-text-sm">${esc(s.summary)}</span>
          <span class="ui-muted ui-text-xs">Fills in every part of the form — review it, try it on a demo customer, then publish.</span>
        </button>`).join('')}
    </div>`;
  $('fbNew2').onclick = newFlow;
  $('fbEditor').querySelectorAll('[data-sample]').forEach((b) => { b.onclick = () => newFlowFromSample(b.dataset.sample); });
}

/** A new draft pre-filled from a sample: nothing goes live until Publish. */
async function newFlowFromSample(sampleId) {
  if (!fbConfirmDiscard()) return;
  const sample = state.fb.samples.find((s) => s.id === sampleId);
  const flow = await (await api('/v1/admin/flows', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(sample.content),
  })).json();
  state.fb.flows.push(flow);
  await openFlow(flow.id, flow);
  toast(`Sample "${sample.title}" loaded as a draft — nothing is live until you publish`);
}

async function newFlow() {
  if (!fbConfirmDiscard()) return;
  const flow = await (await api('/v1/admin/flows', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(fbBlank()),
  })).json();
  state.fb.flows.push(flow);
  openFlow(flow.id, flow);
}

function fbConfirmDiscard() {
  return !state.fb.dirty || confirm('You have unsaved changes. Discard them?');
}

async function openFlow(id, known) {
  const fb = state.fb;
  if (fb.current?.id !== id && !fbConfirmDiscard()) return;
  fb.current = known || await getJson(`/v1/admin/flows/${id}`);
  fb.draft = structuredClone(fb.current.draft);
  fb.draft.otherwise ||= { message: '', button: '', after: 'ASK_IF_HELPED' };
  Object.assign(fb, { dirty: false, problems: null, tryResult: null });
  renderFlowList();
  renderEditor();
  fbCheckSoon(0);
}

// ---------------------------------------------------------------- right: the editor

/** <select> of checks, grouped by area, in product words. */
function checkSelect(value, attrs) {
  const groups = {};
  state.fb.catalog.checks.forEach((c) => { (groups[c.group] ||= []).push(c); });
  return `<select class="ui-input fb-select" ${attrs}>
    <option value="" ${value ? '' : 'selected'} disabled>Choose what to check…</option>
    ${Object.entries(groups).map(([g, cs]) => `<optgroup label="${esc(g)}">${cs.map((c) =>
      `<option value="${esc(c.id)}" ${c.id === value ? 'selected' : ''}>${esc(c.label)}${c.appliesTo !== 'ANY' ? ` (${esc(kindLabel(c.appliesTo))})` : ''}</option>`).join('')}</optgroup>`).join('')}
  </select>`;
}

/** "Insert detail" picker: inserts {Label} at the cursor of the reply box. */
function detailSelect(attrs) {
  const groups = {};
  state.fb.catalog.details.forEach((d) => { (groups[d.group] ||= []).push(d); });
  return `<select class="ui-input fb-select fb-insert" ${attrs} aria-label="Insert a customer detail">
    <option value="" selected>Insert detail…</option>
    ${Object.entries(groups).map(([g, ds]) => `<optgroup label="${esc(g)}">${ds.map((d) =>
      `<option value="${esc(d.label)}">${esc(d.label)}</option>`).join('')}</optgroup>`).join('')}
  </select>`;
}

/** The answer editor used by every check and by "Otherwise". {@code path} addresses it in fb.draft. */
function outcomeEditor(o, path) {
  return `
    <div class="fb-outcome">
      <label class="ui-label" for="fb-msg-${path}">Reply to the customer</label>
      <textarea id="fb-msg-${path}" class="ui-input ui-textarea" rows="3" data-msg="${path}"
        placeholder="Write the reply. Use “Insert detail” to quote the customer’s own data, e.g. {${esc(state.fb.catalog.details[0]?.label || 'Detail')}}.">${esc(o.message || '')}</textarea>
      <div class="fb-row">
        ${detailSelect(`data-insert="${path}"`)}
        <select class="ui-input fb-select" data-button="${path}" aria-label="Button">
          <option value="" ${o.button ? '' : 'selected'}>No button</option>
          ${state.fb.catalog.buttons.map((b) => `<option value="${esc(b.id)}" ${b.id === o.button ? 'selected' : ''}>Button: ${esc(b.label)}</option>`).join('')}
        </select>
      </div>
      <div class="fb-pills" role="radiogroup" aria-label="After replying">
        ${FB_AFTER.map((a) => `
          <label class="fb-pill"><input type="radio" name="fb-after-${path}" value="${a.value}" data-after="${path}"
            ${(o.after || 'DONE') === a.value ? 'checked' : ''}>${esc(a.label)}</label>`).join('')}
      </div>
    </div>`;
}

function renderEditor() {
  const fb = state.fb;
  const d = fb.draft;
  const f = fb.current;
  const live = f.status === 'LIVE';
  $('fbEditor').innerHTML = `
    <div class="ui-card-content fb-editor">
      <div class="fb-head" id="fb-sec-flow">
        <input class="ui-input fb-name" id="fbEditorTitle" data-field="name" value="${esc(d.name)}" placeholder="Name this flow" aria-label="Flow name">
        <span class="ui-row" style="flex-wrap:nowrap">${flowStatusBadge(f)}${fb.dirty ? '<span class="ui-badge ui-badge-secondary">Unsaved</span>' : ''}</span>
      </div>
      <input class="ui-input" data-field="description" value="${esc(d.description)}" placeholder="What is this flow for? (optional, for your team)" aria-label="Description">

      <section class="fb-section" id="fb-sec-issues">
        <h3>1. Which customer issues should this flow answer?</h3>
        <div class="fb-issues">
          ${fb.catalog.issues.map((i) => `
            <label class="fb-issue ${d.issues.includes(i.key) ? 'is-on' : ''}">
              <input type="checkbox" class="ui-checkbox" data-issue="${esc(i.key)}" ${d.issues.includes(i.key) ? 'checked' : ''}>
              <span><strong>${esc(i.name)}</strong>
                <span class="ui-muted ui-text-xs">Customers say: “${esc(i.examples[0])}”</span>
                <span class="ui-muted ui-text-xs">Today: ${esc(i.answeredBy.map((a) => a.by).join(' · '))}</span></span>
            </label>`).join('')}
        </div>
      </section>

      <section class="fb-section">
        <h3>2. For which ${esc(fb.catalog.recordNounPlural)}?</h3>
        <div class="ui-radio-cards ui-radio-cards-row" role="radiogroup">
          ${fbRecordOptions().map((n) => `
            <label class="ui-radio-card ui-radio-card-tile">
              <input type="radio" class="ui-radio" name="fbRecords" value="${n.value}" ${d.records === n.value ? 'checked' : ''}>
              <span><strong>${n.label}</strong><span class="ui-muted ui-text-xs" style="display:block">${n.sub}</span></span>
            </label>`).join('')}
        </div>
      </section>

      <section class="fb-section">
        <h3>3. Check these, in order — the first one that is true decides the answer</h3>
        ${d.checks.map((r, i) => {
          const c = fb.catalog.checks.find((x) => x.id === r.check);
          return `
          <div class="fb-rule" id="fb-check-${i + 1}">
            <div class="fb-rule-head">
              <span class="fb-step">Check ${i + 1}</span>
              <span class="ui-row" style="flex-wrap:nowrap">
                <button type="button" class="ui-btn ui-btn-ghost ui-btn-icon" data-move="${i}:-1" ${i === 0 ? 'disabled' : ''} aria-label="Move up">${icon('arrowUp')}</button>
                <button type="button" class="ui-btn ui-btn-ghost ui-btn-icon" data-move="${i}:1" ${i === d.checks.length - 1 ? 'disabled' : ''} aria-label="Move down">${icon('arrowDown')}</button>
                <button type="button" class="ui-btn ui-btn-ghost ui-btn-icon" data-remove="${i}" aria-label="Remove check">${icon('trash')}</button>
              </span>
            </div>
            <div class="fb-row"><span class="fb-if">If</span>${checkSelect(r.check, `data-check="${i}"`)}
              ${c?.daysLabel ? `<span class="fb-days"><input type="number" min="1" max="60" class="ui-input" data-days="${i}" value="${r.days ?? ''}" placeholder="3"> ${esc(c.daysLabel)}</span>` : ''}
            </div>
            <div class="fb-then">Then</div>
            ${outcomeEditor(r.then || {}, `c${i}`)}
          </div>`;
        }).join('')}
        <button type="button" class="ui-btn ui-btn-outline" id="fbAddCheck">${icon('plus')} Add a check</button>
      </section>

      <section class="fb-section" id="fb-sec-otherwise">
        <h3>4. Otherwise — when none of the checks is true</h3>
        ${outcomeEditor(d.otherwise, 'else')}
      </section>

      <div id="fbProblems"></div>
      <div id="fbTry"></div>
      ${f.versions.length ? `
        <section class="fb-section">
          <h3>Published versions</h3>
          <ul class="ui-list-plain">${[...f.versions].reverse().map((v) => `
            <li><span>v${v.version} · ${dateTime(v.publishedAt)} · ${esc(v.publishedBy.replace('STAFF-', ''))}
              ${f.liveVersion === v.version ? '<span class="ui-badge ui-badge-success">Live</span>' : ''}</span>
              ${f.liveVersion === v.version ? '' : `<button type="button" class="ui-btn ui-btn-outline ui-btn-sm" data-restore="${v.version}">Make live again</button>`}
            </li>`).join('')}</ul>
        </section>` : ''}

      <div class="fb-actions">
        <span class="ui-muted ui-text-xs">${f.updatedAt ? `Saved ${dateTime(f.updatedAt)}` : ''}</span>
        <span class="ui-row">
          ${live ? `<button type="button" class="ui-btn ui-btn-ghost" id="fbOff">Take off</button>` : `<button type="button" class="ui-btn ui-btn-ghost" id="fbDelete">${icon('trash')} Delete</button>`}
          <button type="button" class="ui-btn ui-btn-outline" id="fbSave" ${fb.dirty ? '' : 'disabled'}>${icon('save')} Save draft</button>
          <button type="button" class="ui-btn ui-btn-outline" id="fbTryOpen">${icon('play')} Try it</button>
          <button type="button" class="ui-btn" id="fbPublish">${icon('rocket')} ${live ? 'Publish changes' : 'Publish'}</button>
        </span>
      </div>
    </div>`;
  wireEditor();
  renderProblems();
  renderTry();
}

/** Text edits update the draft without redrawing (focus stays); structural edits redraw. */
function wireEditor() {
  const fb = state.fb;
  const d = fb.draft;
  const ed = $('fbEditor');
  const changed = (redraw) => { fb.dirty = true; if (redraw) renderEditor(); else markUnsaved(); fbCheckSoon(); };
  const outcome = (path) => (path === 'else' ? d.otherwise : (d.checks[+path.slice(1)].then ||= {}));
  ed.querySelectorAll('[data-field]').forEach((el) => { el.oninput = () => { d[el.dataset.field] = el.value; changed(false); }; });
  ed.querySelectorAll('[data-issue]').forEach((el) => {
    el.onchange = () => {
      d.issues = el.checked ? [...d.issues, el.dataset.issue] : d.issues.filter((k) => k !== el.dataset.issue);
      changed(true);
    };
  });
  ed.querySelectorAll('[name=fbRecords]').forEach((el) => { el.onchange = () => { d.records = el.value; changed(true); }; });
  ed.querySelectorAll('[data-check]').forEach((el) => {
    el.onchange = () => { const r = d.checks[+el.dataset.check]; r.check = el.value; r.days = null; changed(true); };
  });
  ed.querySelectorAll('[data-days]').forEach((el) => {
    el.oninput = () => { d.checks[+el.dataset.days].days = el.value === '' ? null : Number(el.value); changed(false); };
  });
  ed.querySelectorAll('[data-msg]').forEach((el) => { el.oninput = () => { outcome(el.dataset.msg).message = el.value; changed(false); }; });
  ed.querySelectorAll('[data-insert]').forEach((el) => {
    el.onchange = () => {
      if (!el.value) return;
      const box = ed.querySelector(`[data-msg="${el.dataset.insert}"]`);
      const at = box.selectionStart ?? box.value.length;
      box.value = `${box.value.slice(0, at)}{${el.value}}${box.value.slice(box.selectionEnd ?? at)}`;
      outcome(el.dataset.insert).message = box.value;
      el.value = '';
      box.focus();
      changed(false);
    };
  });
  ed.querySelectorAll('[data-button]').forEach((el) => { el.onchange = () => { outcome(el.dataset.button).button = el.value; changed(false); }; });
  ed.querySelectorAll('[data-after]').forEach((el) => { el.onchange = () => { outcome(el.dataset.after).after = el.value; changed(false); }; });
  ed.querySelectorAll('[data-move]').forEach((el) => {
    el.onclick = () => {
      const [i, step] = el.dataset.move.split(':').map(Number);
      [d.checks[i], d.checks[i + step]] = [d.checks[i + step], d.checks[i]];
      changed(true);
    };
  });
  ed.querySelectorAll('[data-remove]').forEach((el) => { el.onclick = () => { d.checks.splice(+el.dataset.remove, 1); changed(true); }; });
  $('fbAddCheck').onclick = () => {
    d.checks.push({ check: '', days: null, then: { message: '', button: '', after: 'DONE' } });
    changed(true);
    $(`fb-check-${d.checks.length}`)?.scrollIntoView({ behavior: 'smooth', block: 'center' });
  };
  ed.querySelectorAll('[data-restore]').forEach((el) => { el.onclick = () => restoreFlow(+el.dataset.restore); });
  $('fbSave').onclick = saveFlow;
  $('fbPublish').onclick = publishFlow;
  $('fbTryOpen').onclick = () => { fb.tryResult ||= { open: true }; fb.tryResult.open = true; renderTry(); $('fbTry').scrollIntoView({ behavior: 'smooth' }); };
  if ($('fbOff')) $('fbOff').onclick = unpublishFlow;
  if ($('fbDelete')) $('fbDelete').onclick = deleteFlow;
}

function markUnsaved() {
  $('fbSave').disabled = false;
  const head = $('fbEditor').querySelector('.fb-head .ui-row');
  if (head && !head.textContent.includes('Unsaved')) head.insertAdjacentHTML('beforeend', '<span class="ui-badge ui-badge-secondary">Unsaved</span>');
}

// ---------------------------------------------------------------- problems (the validation layer)

/** Re-checks the draft after a short pause, so problems follow the edits. */
function fbCheckSoon(delay = 600) {
  clearTimeout(fbValidateTimer);
  fbValidateTimer = setTimeout(async () => {
    const fb = state.fb;
    if (!fb?.current) return;
    try {
      const { problems } = await (await api(`/v1/admin/flows/${fb.current.id}/validate`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(fb.draft),
      })).json();
      fb.problems = problems;
      renderProblems();
    } catch (e) { /* the next edit tries again */ }
  }, delay);
}

function whereAnchor(where) {
  if (where.startsWith('Check ')) return `fb-check-${where.slice(6)}`;
  return { Issues: 'fb-sec-issues', Otherwise: 'fb-sec-otherwise' }[where] || 'fb-sec-flow';
}

function renderProblems() {
  const p = state.fb.problems;
  if (!p) { $('fbProblems').innerHTML = ''; return; }
  const errors = p.filter((x) => x.severity === 'ERROR');
  const warnings = p.filter((x) => x.severity === 'WARNING');
  $('fbProblems').innerHTML = `
    <section class="fb-section">
      <h3>${errors.length ? `${plural(errors.length, 'problem')} to fix before publishing` : 'Ready to publish'}</h3>
      ${!p.length ? `<div class="ui-alert ui-alert-success">${icon('circleCheck')}<div class="ui-alert-title">No problems found</div></div>` : ''}
      <ul class="fb-problems">
        ${[...errors, ...warnings].map((x) => `
          <li class="is-${x.severity.toLowerCase()}">
            ${icon(x.severity === 'ERROR' ? 'circleAlert' : 'circleAlert')}
            <button type="button" class="fb-where" data-where="${esc(x.where)}">${esc(x.where)}</button>
            <span>${esc(x.message)}</span>
          </li>`).join('')}
      </ul>
    </section>`;
  $('fbProblems').querySelectorAll('[data-where]').forEach((b) => {
    b.onclick = () => $(whereAnchor(b.dataset.where))?.scrollIntoView({ behavior: 'smooth', block: 'center' });
  });
  $('fbPublish').disabled = errors.length > 0;
  $('fbPublish').title = errors.length ? 'Fix the problems first' : '';
}

// ---------------------------------------------------------------- Try it

function renderTry() {
  const fb = state.fb;
  if (!fb.tryResult?.open) { $('fbTry').innerHTML = ''; return; }
  const customer = fb.catalog.customers.find((c) => c.accountId === fb.tryAccount) || fb.catalog.customers[0];
  if (!customer.records.some((r) => r.id === fb.tryRecord)) {
    // Start on a record this flow is for (a kind-only flow never runs for another kind).
    const fits = customer.records.find((r) => fb.draft.records === 'ALL' || r.kind === fb.draft.records);
    fb.tryRecord = (fits || customer.records[0])?.id;
  }
  const r = fb.tryResult.result;
  $('fbTry').innerHTML = `
    <section class="fb-section">
      <h3>Try it on a demo customer</h3>
      <div class="fb-row">
        <select class="ui-input fb-select" id="fbTryWho" aria-label="Customer">
          ${fb.catalog.customers.map((c) => `<option value="${c.accountId}" ${c.accountId === customer.accountId ? 'selected' : ''}>${esc(c.name)}</option>`).join('')}
        </select>
        <select class="ui-input fb-select" id="fbTryRecord" aria-label="${esc(cap(fb.catalog.recordNoun))}">
          ${customer.records.map((r) => `<option value="${esc(r.id)}" ${r.id === fb.tryRecord ? 'selected' : ''}>${esc(r.display)}${r.kind ? ` · ${esc(kindLabel(r.kind))}` : ''}</option>`).join('')}
        </select>
        <button type="button" class="ui-btn" id="fbTryRun">${icon('play')} Run</button>
      </div>
      ${fb.tryResult.error ? `<div class="ui-alert ui-alert-warning" style="margin-top:.75rem">${icon('circleAlert')}<div class="ui-alert-title">${esc(fb.tryResult.error)}</div></div>` : ''}
      ${r ? `
        <div class="fb-try-out">
          <div class="ui-muted ui-text-xs">Answered by: <strong>${esc(r.matched)}</strong></div>
          ${r.lines.map((l) => {
            if (l.kind === 'CHECK' || l.kind === 'SKIP') {
              const yes = l.result === 'yes';
              return `<div class="fb-try-check"><span class="ui-badge ${yes ? 'ui-badge-success' : 'ui-badge-secondary'}">${yes ? 'Yes' : l.kind === 'SKIP' ? 'Skipped' : l.result === 'no' ? 'No' : 'Not checked'}</span><span>${esc(l.text)}${l.result && !['yes', 'no'].includes(l.result) ? ` — ${esc(l.result)}` : ''}</span></div>`;
            }
            if (l.kind === 'REPLY') return `<div class="ui-msg ui-msg-bot">${esc(l.text)}</div>`;
            if (l.kind === 'BUTTON') return `<div><span class="ui-btn ui-btn-sm" style="pointer-events:none">${icon('zap')} ${esc(l.text)}</span></div>`;
            return `<div class="ui-muted ui-text-xs">${esc(l.text)}${l.result ? ` — ${esc(l.result)}` : ''}</div>`;
          }).join('')}
        </div>` : ''}
    </section>`;
  $('fbTryWho').onchange = (e) => { fb.tryAccount = e.target.value; fb.tryRecord = null; renderTry(); };
  $('fbTryRecord').onchange = (e) => { fb.tryRecord = e.target.value; };
  $('fbTryRun').onclick = async () => {
    try {
      fb.tryResult = { open: true, result: await (await api(`/v1/admin/flows/${fb.current.id}/try`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ content: fb.draft, accountId: fb.tryAccount || customer.accountId, record: fb.tryRecord }),
      })).json() };
    } catch (e) {
      fb.tryResult = { open: true, error: e.code === 'FLOW_HAS_PROBLEMS' ? 'Fix the problems above first, then try again.' : e.message };
    }
    renderTry();
  };
}

// ---------------------------------------------------------------- save, publish, take off, restore, delete

async function saveFlow() {
  const fb = state.fb;
  fb.current = await (await api(`/v1/admin/flows/${fb.current.id}`, {
    method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(fb.draft),
  })).json();
  fb.dirty = false;
  fb.flows = fb.flows.map((f) => (f.id === fb.current.id ? fb.current : f));
  renderFlowList();
  renderEditor();
  toast('Draft saved — customers still see the published version');
}

async function publishFlow() {
  const fb = state.fb;
  const issues = fb.draft.issues.map(issueName).join(', ');
  if (!confirm(`Publish "${fb.draft.name}"?\n\nIt will answer: ${issues}\nfor ${fbRecordOptions().find((n) => n.value === fb.draft.records).label.toLowerCase()}, starting with the next conversation.`)) return;
  try {
    if (fb.dirty) await saveFlow();
    fb.current = await (await api(`/v1/admin/flows/${fb.current.id}/publish`, { method: 'POST' })).json();
    toast(`"${fb.current.draft.name}" is live (v${fb.current.liveVersion})`);
    await loadBuilder();
  } catch (e) {
    if (e.details?.problems) { fb.problems = e.details.problems; renderProblems(); }
    toast(e.message, 'warning');
  }
}

async function unpublishFlow() {
  if (!confirm('Take this flow off? Its issues go back to how they were answered before.')) return;
  state.fb.current = await (await api(`/v1/admin/flows/${state.fb.current.id}/unpublish`, { method: 'POST' })).json();
  toast('Flow taken off');
  await loadBuilder();
}

async function restoreFlow(version) {
  if (!confirm(`Make version ${version} live again? The current version stays in the history.`)) return;
  try {
    state.fb.current = await (await api(`/v1/admin/flows/${state.fb.current.id}/restore`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ version }),
    })).json();
    state.fb.draft = structuredClone(state.fb.current.draft);
    state.fb.dirty = false;
    toast(`Version ${version} is live again`);
    await loadBuilder();
  } catch (e) {
    toast(e.message, 'warning');
  }
}

async function deleteFlow() {
  if (!confirm('Delete this flow? This cannot be undone.')) return;
  await api(`/v1/admin/flows/${state.fb.current.id}`, { method: 'DELETE' });
  state.fb = Object.assign(fbInitial(), { tryAccount: state.fb.tryAccount });
  toast('Flow deleted');
  await loadBuilder();
}

start();
