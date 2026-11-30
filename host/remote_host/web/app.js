'use strict';

const $ = (s) => document.querySelector(s);
const $$ = (s) => Array.from(document.querySelectorAll(s));
// 중계 서버로 열 때는 경로(/r/pc/<id>/)가 기기마다 달라서 기기별로 따로 저장
const TOKEN_KEY = 'wv_token' + (location.pathname.length > 1 ? location.pathname : '');
const SETTINGS_KEY = 'wv_settings';

function lsGet(k) { try { return localStorage.getItem(k); } catch { return null; } }
function lsSet(k, v) { try { localStorage.setItem(k, v); } catch {} }
function lsDel(k) { try { localStorage.removeItem(k); } catch {} }
function parse(s) { try { return JSON.parse(s) || {}; } catch { return {}; } }
const clamp = (v, a, b) => Math.min(b, Math.max(a, v));

const settings = Object.assign(
  { mode: 'trackpad', sensitivity: 1.3, quality: 'medium', fps: 24, monitor: 0 },
  parse(lsGet(SETTINGS_KEY)));
if (!settings.v2) { if (settings.fps === 15) settings.fps = 24; settings.v2 = true; }
const saveSettings = () => lsSet(SETTINGS_KEY, JSON.stringify(settings));

const stage = $('#stage');
const canvas = $('#screen');
const ctx = canvas.getContext('2d');
const statusEl = $('#status');
const statsEl = $('#stats');

// ------------------------------------------------------------------ 연결
let ws = null;
let wantConnected = false;
let reconnectTimer = null;
let reconnectDelay = 1000;
let pendingInfo = null;
let frameW = 0, frameH = 0;
let cursor = null;
let decodeChain = Promise.resolve();
let gotFirstFrame = false;
let frameCount = 0, byteCount = 0;

function send(obj) {
  if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(obj));
}

function setStatus(text) {
  statusEl.textContent = text || '';
  statusEl.hidden = !text;
}

function connect(firstMessage) {
  clearTimeout(reconnectTimer);
  if (ws) { try { ws.close(); } catch {} }
  wantConnected = true;
  gotFirstFrame = false;
  const wsUrl = new URL('ws', location.href);
  wsUrl.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const sock = new WebSocket(wsUrl.href);
  sock.binaryType = 'blob';
  ws = sock;
  if (!firstMessage) showMain();
  setStatus('PC에 연결 중…');

  sock.onopen = () => {
    sock.send(JSON.stringify(firstMessage || { type: 'hello', token: lsGet(TOKEN_KEY) }));
  };
  sock.onmessage = (ev) => {
    if (sock !== ws) return;
    if (typeof ev.data === 'string') onJson(JSON.parse(ev.data));
    else onFrame(ev.data);
  };
  sock.onclose = () => {
    if (sock !== ws) return;
    ws = null;
    if (!wantConnected) return;
    setStatus('연결이 끊겼어요. 다시 연결 중…');
    reconnectTimer = setTimeout(() => connect(), reconnectDelay);
    reconnectDelay = Math.min(reconnectDelay * 2, 10000);
  };
}

function disconnect() {
  wantConnected = false;
  clearTimeout(reconnectTimer);
  if (ws) { const s = ws; ws = null; try { s.close(); } catch {} }
}

let monitors = [];
function onJson(m) {
  switch (m.type) {
    case 'paired':
      lsSet(TOKEN_KEY, m.token);
      break;
    case 'welcome':
      reconnectDelay = 1000;
      monitors = m.monitors || [];
      if (settings.monitor >= monitors.length) settings.monitor = 0;
      fillMonitorSelect();
      showMain();
      setStatus(`${m.host} 화면 받는 중…`);
      send({ type: 'settings', monitor: settings.monitor, quality: settings.quality, fps: settings.fps });
      requestWakeLock();
      break;
    case 'auth_fail':
      wantConnected = false;
      if (m.reason === 'unknown_device') lsDel(TOKEN_KEY);
      showPair(m.message);
      break;
    case 'error':
      setStatus(m.message);
      break;
    case 'frame':
      pendingInfo = m;
      break;
    case 'cursor':
      onServerCursor(m);
      break;
    case 'power':
      renderPower(m);
      break;
  }
}

function onFrame(blob) {
  const info = pendingInfo;
  pendingInfo = null;
  byteCount += blob.size;
  decodeChain = decodeChain.then(async () => {
    const bmp = await createImageBitmap(blob);
    // 서버는 바뀐 부분만 보낼 수 있음: info.w/h = 전체 크기, info.x/y = 이 조각의 위치
    const W = (info && info.w) || bmp.width, H = (info && info.h) || bmp.height;
    if (canvas.width !== W || canvas.height !== H) {
      canvas.width = W;
      canvas.height = H;
      frameW = W;
      frameH = H;
      applyView();
    }
    ctx.drawImage(bmp, (info && info.x) || 0, (info && info.y) || 0);
    bmp.close && bmp.close();
    frameCount++;
    if (info) onServerCursor({ cx: info.cx, cy: info.cy });
    if (!gotFirstFrame) { gotFirstFrame = true; setStatus(''); }
  }).catch(() => {}).then(() => send({ type: 'ack' }));
}

setInterval(() => {
  statsEl.textContent = ws && gotFirstFrame
    ? `${frameCount} fps · ${Math.round(byteCount / 1024)} KB/s` : '';
  frameCount = 0; byteCount = 0;
}, 1000);

// --------------------------------------------------------------- 화면 전환
function showPair(err) {
  $('#main-screen').hidden = true;
  $('#pair-screen').hidden = false;
  $('#pair-error').textContent = err || '';
  if (!$('#pair-name').value) $('#pair-name').value = lsGet('wv_name') || guessName();
}
function showMain() {
  $('#pair-screen').hidden = true;
  $('#main-screen').hidden = false;
  applyView();
}
function guessName() {
  const m = navigator.userAgent.match(/Android [\d.]+; ([^;)]+)/);
  return m ? m[1].replace(/ Build.*/, '').trim() : 'Android 폰';
}

$('#pair-form').addEventListener('submit', (e) => {
  e.preventDefault();
  const code = $('#pair-code').value.replace(/\D/g, '');
  const name = $('#pair-name').value.trim() || 'Android 폰';
  if (code.length !== 6) { $('#pair-error').textContent = '6자리 코드를 입력하세요.'; return; }
  lsSet('wv_name', name);
  $('#pair-error').textContent = '';
  connect({ type: 'pair', code, name });
  showMain();
});

// ---------------------------------------------------------------- 보기 변환
const view = { z: 1, ox: 0, oy: 0 };
function stageRect() { return stage.getBoundingClientRect(); }
function baseScale() {
  const r = stageRect();
  if (!frameW || !frameH) return 1;
  return Math.min(r.width / frameW, r.height / frameH);
}
function scale() { return baseScale() * view.z; }
function applyView() {
  if (!frameW) return;
  const r = stageRect();
  const s = scale();
  const w = frameW * s, h = frameH * s;
  view.ox = w <= r.width ? (r.width - w) / 2 : clamp(view.ox, r.width - w, 0);
  view.oy = h <= r.height ? (r.height - h) / 2 : clamp(view.oy, r.height - h, 0);
  canvas.style.transform = `translate(${view.ox}px, ${view.oy}px) scale(${s})`;
  drawCursor();
}
function zoomAt(p, newZ) {
  const s0 = scale();
  const ix = (p.x - view.ox) / s0, iy = (p.y - view.oy) / s0;
  view.z = clamp(newZ, 1, 8);
  const s1 = scale();
  view.ox = p.x - ix * s1;
  view.oy = p.y - iy * s1;
  applyView();
}
function followCursor() {
  if (settings.mode !== 'trackpad' || view.z <= 1.01 || !cursor) return;
  const r = stageRect(), s = scale(), m = 40;
  const px = view.ox + cursor.x * frameW * s, py = view.oy + cursor.y * frameH * s;
  if (px < m) view.ox += m - px; else if (px > r.width - m) view.ox -= px - (r.width - m);
  if (py < m) view.oy += m - py; else if (py > r.height - m) view.oy -= py - (r.height - m);
  applyView();
}
// ---- 커서: 화면 사진을 기다리지 않고 바로 그림 (터치패드 모드는 손가락 움직임으로 미리 예측)
const cursorEl = $('#cursor');
let moveSeq = 0;          // 보낸 mouse_rel 번호
let lastLocalMove = 0;
function drawCursor() {
  if (!cursor || !frameW || cursor.x < 0 || cursor.x > 1 || cursor.y < 0 || cursor.y > 1) { cursorEl.style.display = 'none'; return; }
  const s = scale();
  cursorEl.style.display = 'block';
  cursorEl.style.transform = `translate(${view.ox + cursor.x * frameW * s}px, ${view.oy + cursor.y * frameH * s}px)`;
}
function onServerCursor(m) {
  if (m.cx == null) return;
  if (m.seq != null) { if (m.seq !== moveSeq) return; }            // 아직 반영 안 된 움직임이 있음
  else if (performance.now() - lastLocalMove < 300) return;          // 손가락 움직이는 중엔 예측 우선
  cursor = { x: m.cx, y: m.cy };
  drawCursor();
  followCursor();
}
function predictCursor(nx, ny) {
  if (!cursor) return;
  cursor = { x: clamp(cursor.x + nx, 0, 1), y: clamp(cursor.y + ny, 0, 1) };
  lastLocalMove = performance.now();
  drawCursor();
  followCursor();
}

function toNorm(p) {
  const s = scale();
  return {
    x: clamp((p.x - view.ox) / s / frameW, 0, 1),
    y: clamp((p.y - view.oy) / s / frameH, 0, 1),
  };
}
window.addEventListener('resize', applyView);

// ---------------------------------------------------------------- 마우스 전송
let relAcc = { x: 0, y: 0 }, relRaf = 0;
function flushRel() {
  if (relRaf) { cancelAnimationFrame(relRaf); relRaf = 0; }
  if (!relAcc.x && !relAcc.y) return;
  const s = scale(), k = settings.sensitivity;
  const nx = relAcc.x * k / s / frameW, ny = relAcc.y * k / s / frameH;
  send({ type: 'mouse_rel', dx: nx, dy: ny, seq: ++moveSeq });
  predictCursor(nx, ny);
  relAcc = { x: 0, y: 0 };
}
function queueRel(dx, dy) {
  relAcc.x += dx; relAcc.y += dy;
  if (!relRaf) relRaf = requestAnimationFrame(() => { relRaf = 0; flushRel(); });
}
let absPending = null, absRaf = 0;
function flushAbs() {
  if (absRaf) { cancelAnimationFrame(absRaf); absRaf = 0; }
  if (absPending) {
    send({ type: 'mouse_move', ...absPending, seq: ++moveSeq });
    cursor = { x: absPending.x, y: absPending.y }; lastLocalMove = performance.now(); drawCursor();
    absPending = null;
  }
}
function queueAbs(n) {
  absPending = n;
  if (!absRaf) absRaf = requestAnimationFrame(() => { absRaf = 0; flushAbs(); });
}
const vibrate = (ms) => { try { navigator.vibrate && navigator.vibrate(ms); } catch {} };

// ---------------------------------------------------------------- 제스처
const pointers = new Map();
let g = null;             // 현재 제스처
let tapTimer = null;      // 터치패드: 지연된 클릭
let tapPending = false;
const TAP_MS = 280, MOVE_PX = 8, LONG_MS = 550;

function pt(e) { const r = stageRect(); return { x: e.clientX - r.left, y: e.clientY - r.top }; }
const dist = (a, b) => Math.hypot(a.x - b.x, a.y - b.y);
const mid = (a, b) => ({ x: (a.x + b.x) / 2, y: (a.y + b.y) / 2 });

stage.addEventListener('pointerdown', (e) => {
  if (!frameW) return;
  e.preventDefault();
  try { stage.setPointerCapture(e.pointerId); } catch {}
  pointers.set(e.pointerId, pt(e));
  if (pointers.size === 1) startOne(pt(e));
  else if (pointers.size === 2) startTwo();
});
stage.addEventListener('pointermove', (e) => {
  if (!pointers.has(e.pointerId)) return;
  e.preventDefault();
  pointers.set(e.pointerId, pt(e));
  if (!g) return;
  if (g.kind === 'one') moveOne(pt(e));
  else if (g.kind === 'two' && pointers.size >= 2) moveTwo();
});
function onUp(e) {
  if (!pointers.has(e.pointerId)) return;
  const p = pt(e);
  pointers.delete(e.pointerId);
  if (!g) return;
  if (g.kind === 'one') { endOne(p, e.type === 'pointercancel'); g = null; }
  else if (g.kind === 'two' && pointers.size === 0) { endTwo(); g = null; }
}
stage.addEventListener('pointerup', onUp);
stage.addEventListener('pointercancel', onUp);
stage.addEventListener('contextmenu', (e) => e.preventDefault());

function startOne(p) {
  g = { kind: 'one', start: p, last: p, t: performance.now(), moved: false,
        held: false, longFired: false, secondTap: false, longTimer: null };
  if (settings.mode === 'trackpad') {
    if (tapPending) { clearTimeout(tapTimer); tapPending = false; g.secondTap = true; }
  }
  const gg = g;
  gg.longTimer = setTimeout(() => {
    if (g !== gg || gg.moved || gg.secondTap) return;
    gg.longFired = true;
    vibrate(30);
    if (settings.mode === 'trackpad') send({ type: 'click', button: 'right' });
    else send({ type: 'click', button: 'right', ...toNorm(gg.start) });
  }, LONG_MS);
}

function moveOne(p) {
  const dx = p.x - g.last.x, dy = p.y - g.last.y;
  g.last = p;
  if (!g.moved && dist(p, g.start) > MOVE_PX) {
    g.moved = true;
    clearTimeout(g.longTimer);
  }
  if (!g.moved || g.longFired) return;
  if (settings.mode === 'trackpad') {
    if (g.secondTap && !g.held) {
      flushRel();
      send({ type: 'button', button: 'left', down: true });
      g.held = true;
      vibrate(15);
    }
    queueRel(dx, dy);
  } else {
    if (!g.held) {
      send({ type: 'button', button: 'left', down: true, ...toNorm(g.start) });
      g.held = true;
    }
    queueAbs(toNorm(p));
  }
}

function endOne(p, cancelled) {
  clearTimeout(g.longTimer);
  if (settings.mode === 'trackpad') {
    flushRel();
    if (g.held) { send({ type: 'button', button: 'left', down: false }); return; }
    if (cancelled || g.moved || g.longFired) return;
    if (performance.now() - g.t > 350) return;
    if (g.secondTap) { send({ type: 'click', button: 'left', count: 2 }); return; }
    tapPending = true;
    tapTimer = setTimeout(() => { tapPending = false; send({ type: 'click', button: 'left' }); }, TAP_MS);
  } else {
    if (g.held) { flushAbs(); send({ type: 'button', button: 'left', down: false, ...toNorm(p) }); return; }
    if (cancelled || g.longFired || g.moved) return;
    send({ type: 'click', button: 'left', ...toNorm(g.start) });
  }
}

function startTwo() {
  // 한 손가락 제스처 정리
  if (g && g.kind === 'one') {
    clearTimeout(g.longTimer);
    if (g.held) {
      flushRel(); flushAbs();
      send({ type: 'button', button: 'left', down: false });
    }
  }
  const [a, b] = [...pointers.values()];
  g = { kind: 'two', d0: dist(a, b), lastD: dist(a, b), m0: mid(a, b), lastM: mid(a, b),
        t: performance.now(), cls: null, scrollY: 0, scrollX: 0 };
}

function moveTwo() {
  const [a, b] = [...pointers.values()];
  const d = dist(a, b), m = mid(a, b);
  if (!g.cls) {
    if (Math.abs(d - g.d0) > 24) g.cls = 'zoom';
    else if (dist(m, g.m0) > 12) {
      g.cls = 'scroll';
      if (settings.mode === 'direct') send({ type: 'mouse_move', ...toNorm(g.m0) });
    }
  }
  if (g.cls === 'zoom') {
    zoomAt(m, view.z * (d / (g.lastD || d)));
    view.ox += m.x - g.lastM.x;
    view.oy += m.y - g.lastM.y;
    applyView();
  } else if (g.cls === 'scroll') {
    g.scrollY += m.y - g.lastM.y;
    g.scrollX += m.x - g.lastM.x;
    const PX_PER_NOTCH = 45;
    if (Math.abs(g.scrollY) >= 8 || Math.abs(g.scrollX) >= 8) {
      const dy = g.scrollY / PX_PER_NOTCH;
      const dx = Math.abs(g.scrollX) > Math.abs(g.scrollY) * 1.5 ? -g.scrollX / PX_PER_NOTCH : 0;
      send({ type: 'scroll', dy: Math.round(dy * 100) / 100, dx: Math.round(dx * 100) / 100 });
      g.scrollY = 0; g.scrollX = 0;
    }
  }
  g.lastD = d; g.lastM = m;
}

function endTwo() {
  if (!g.cls && performance.now() - g.t < 350) {
    vibrate(20);
    if (settings.mode === 'trackpad') send({ type: 'click', button: 'right' });
    else send({ type: 'click', button: 'right', ...toNorm(g.m0) });
  }
}

// ---------------------------------------------------------------- 도구모음
const panels = $$('.panel');
function togglePanel(id) {
  panels.forEach((p) => { p.hidden = p.id !== id || !p.hidden; });
  $$('#toolbar [data-panel]').forEach((b) => b.classList.toggle('on', b.dataset.panel === id && !$('#' + id).hidden));
  if (id === 'panel-text' && !$('#panel-text').hidden) setTimeout(() => $('#text-input').focus(), 50);
  requestAnimationFrame(applyView);
}
$$('#toolbar [data-panel]').forEach((b) => b.addEventListener('click', () => togglePanel(b.dataset.panel)));

function renderMode() {
  $('#btn-mode').textContent = settings.mode === 'trackpad' ? '🖱 패드' : '👆 직접';
}
$('#btn-mode').addEventListener('click', () => {
  settings.mode = settings.mode === 'trackpad' ? 'direct' : 'trackpad';
  saveSettings(); renderMode();
});
renderMode();

$('#btn-hide').addEventListener('click', () => {
  $('#toolbar').hidden = true; panels.forEach((p) => (p.hidden = true));
  $('#btn-show').hidden = false; requestAnimationFrame(applyView);
});
$('#btn-show').addEventListener('click', () => {
  $('#toolbar').hidden = false; $('#btn-show').hidden = true; requestAnimationFrame(applyView);
});

// 수식키 (Ctrl/Alt/Shift/Win) — 누른 다음 키와 조합
const mods = new Set();
$$('[data-mod]').forEach((b) => b.addEventListener('click', () => {
  const m = b.dataset.mod;
  if (mods.has(m)) mods.delete(m); else mods.add(m);
  b.classList.toggle('on', mods.has(m));
}));
function clearMods() { mods.clear(); $$('[data-mod]').forEach((b) => b.classList.remove('on')); }
function pressKey(key) {
  if (mods.size) { send({ type: 'combo', keys: [...mods, key] }); clearMods(); }
  else send({ type: 'key', key });
}
$$('[data-key]').forEach((b) => b.addEventListener('click', () => pressKey(b.dataset.key)));
$$('[data-combo]').forEach((b) => b.addEventListener('click', () => send({ type: 'combo', keys: b.dataset.combo.split('+') })));
$$('[data-click]').forEach((b) => b.addEventListener('click', () => {
  const button = b.dataset.click;
  if (mods.size) {   // Ctrl+클릭 같은 조합
    const ks = [...mods];
    ks.forEach((k) => send({ type: 'key', key: k, down: true }));
    send({ type: 'click', button });
    ks.reverse().forEach((k) => send({ type: 'key', key: k, down: false }));
    clearMods();
  } else send({ type: 'click', button });
}));

// 단축키 직접 입력: Ctrl/Shift 등을 켠 상태에서 글자를 치면 바로 조합키로 보냄 (한글 자판이어도 같은 자리 키로)
const HANGUL_QWERTY = { 'ㅂ': 'q', 'ㅈ': 'w', 'ㄷ': 'e', 'ㄱ': 'r', 'ㅅ': 't', 'ㅛ': 'y', 'ㅕ': 'u', 'ㅑ': 'i', 'ㅐ': 'o', 'ㅔ': 'p',
  'ㅁ': 'a', 'ㄴ': 's', 'ㅇ': 'd', 'ㄹ': 'f', 'ㅎ': 'g', 'ㅗ': 'h', 'ㅓ': 'j', 'ㅏ': 'k', 'ㅣ': 'l',
  'ㅋ': 'z', 'ㅌ': 'x', 'ㅊ': 'c', 'ㅍ': 'v', 'ㅠ': 'b', 'ㅜ': 'n', 'ㅡ': 'm',
  'ㅃ': 'q', 'ㅉ': 'w', 'ㄸ': 'e', 'ㄲ': 'r', 'ㅆ': 't', 'ㅒ': 'o', 'ㅖ': 'p' };
const KEY_ALIAS = { control: 'ctrl', ctl: 'ctrl', '컨트롤': 'ctrl', '쉬프트': 'shift', '시프트': 'shift', '알트': 'alt',
  windows: 'win', window: 'win', cmd: 'win', super: 'win', '윈도우': 'win', escape: 'esc', return: 'enter', del: 'delete',
  bksp: 'backspace', pgup: 'pageup', pgdn: 'pagedown', ins: 'insert', ' ': 'space', '한영': 'hangul' };
const MOD_NAMES = new Set(['ctrl', 'alt', 'shift', 'win']);
function keyName(t) {
  const raw = t.toLowerCase();
  if (raw === ' ') return 'space';
  const k = raw.trim();
  if (!k) return null;
  return HANGUL_QWERTY[k] || KEY_ALIAS[k] || k;
}
function sendCombo(keys) {
  const main = keys.filter((k) => !MOD_NAMES.has(k));
  if (!main.length) return false;
  send({ type: 'combo', keys });
  return true;
}
const comboInput = $('#combo-input');
comboInput.addEventListener('input', () => {
  if (!mods.size || !comboInput.value || comboInput.value.includes('+')) return;
  const k = keyName(comboInput.value.slice(-1));
  if (k && sendCombo([...mods, k])) {
    vibrate(15);
    clearMods();
    comboInput.value = '';
  }
});
$('#combo-form').addEventListener('submit', (e) => {
  e.preventDefault();
  const parts = comboInput.value.split('+').map(keyName).filter(Boolean);
  if (!parts.length) return;
  const keys = [...new Set([...mods, ...parts])];
  if (sendCombo(keys)) { clearMods(); comboInput.value = ''; vibrate(15); }
});

// 글자 입력
$('#text-form').addEventListener('submit', (e) => {
  e.preventDefault();
  const input = $('#text-input');
  if (input.value) { send({ type: 'text', text: input.value }); input.value = ''; }
  else send({ type: 'key', key: 'enter' });
});

// 설정
function fillMonitorSelect() {
  const sel = $('#set-monitor');
  sel.innerHTML = '';
  monitors.forEach((m, i) => {
    const o = document.createElement('option');
    o.value = i; o.textContent = `모니터 ${i + 1} (${m.width}×${m.height})`;
    sel.appendChild(o);
  });
  sel.value = settings.monitor;
}
function pushSettings() {
  saveSettings();
  send({ type: 'settings', monitor: settings.monitor, quality: settings.quality, fps: settings.fps });
}
$('#set-monitor').addEventListener('change', (e) => { settings.monitor = +e.target.value; view.z = 1; pushSettings(); });
$('#set-quality').value = settings.quality;
$('#set-quality').addEventListener('change', (e) => { settings.quality = e.target.value; pushSettings(); });
$('#set-fps').value = String(settings.fps);
$('#set-fps').addEventListener('change', (e) => { settings.fps = +e.target.value; pushSettings(); });
$('#set-sens').value = settings.sensitivity;
$('#set-sens').addEventListener('input', (e) => { settings.sensitivity = +e.target.value; saveSettings(); });
$('#btn-zoom-reset').addEventListener('click', () => { view.z = 1; applyView(); });
$('#btn-fullscreen').addEventListener('click', () => {
  const el = document.documentElement;
  if (document.fullscreenElement) document.exitFullscreen();
  else if (el.requestFullscreen) el.requestFullscreen({ navigationUI: 'hide' }).catch(() => {});
});
$('#btn-forget').addEventListener('click', () => {
  if (!confirm('이 폰의 등록 정보를 지울까요? 다시 쓰려면 페어링해야 해요.\n(PC 관리 페이지에서도 해제해주세요)')) return;
  disconnect(); lsDel(TOKEN_KEY); showPair();
});

// PC 전원 설정 (PC에 저장됨)
function renderPower(p) {
  $('#power-box').hidden = p.supported === false;
  $('#pw-awake').checked = !!p.stay_awake;
  $('#pw-display').checked = !!p.display_on;
  $('#pw-nudge').value = String(p.nudge_min || 0);
}
function pushPower() {
  send({ type: 'power_set', stay_awake: $('#pw-awake').checked, display_on: $('#pw-display').checked,
         nudge_min: +$('#pw-nudge').value });
}
['#pw-awake', '#pw-display', '#pw-nudge'].forEach((s) => $(s).addEventListener('change', pushPower));
$('#pw-now').addEventListener('click', () => {
  send({ type: 'power_nudge' });
  vibrate(20);
  $('#pw-now').textContent = '깨웠어요 ✓';
  setTimeout(() => { $('#pw-now').textContent = '지금 PC 깨우기'; }, 1500);
});

// 화면 꺼짐 방지
let wakeLock = null;
async function requestWakeLock() {
  try { if ('wakeLock' in navigator && !wakeLock) { wakeLock = await navigator.wakeLock.request('screen'); wakeLock.addEventListener('release', () => (wakeLock = null)); } } catch {}
}
document.addEventListener('visibilitychange', () => {
  if (document.visibilityState === 'visible') {
    requestWakeLock();
    if (wantConnected && !ws) connect();
    else send({ type: 'refresh' });
  }
});

// ---------------------------------------------------------------- 시작
{
  // 안드로이드 앱(WebView)이 #token=... 으로 토큰을 넘겨줌
  const m = location.hash.match(/token=([\w-]+)/);
  if (m) { lsSet(TOKEN_KEY, m[1]); history.replaceState(null, '', location.pathname); }
}
if (lsGet(TOKEN_KEY)) connect();
else showPair();
