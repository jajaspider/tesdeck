import './styles.css';
import { DecoderPreference, HybridH264Decoder } from './decoder';
import { LaunchableApp, RecentApp, ServerInfo, parseVideoPacket } from './protocol';

const PRIORITY_PACKAGES = [
  { pkg: 'com.skt.tmap.ku', label: 'TMAP' },
  { pkg: 'com.locnall.KimGiSa', label: '카카오내비' },
  { pkg: 'com.nhn.android.nmap', label: '네이버지도' },
  { pkg: 'com.google.android.youtube', label: 'YouTube' },
  { pkg: 'com.google.android.apps.youtube.music', label: 'YT Music' },
  { pkg: 'com.android.chrome', label: 'Chrome' },
  { pkg: 'com.android.settings', label: '설정' },
];

// Android KeyEvent keycodes for direct PC keyboard forwarding
const SPECIAL_KEY_MAP: Record<string, number> = {
  Backspace: 67,
  Enter: 66,
  Tab: 61,
  Delete: 112,
  ArrowUp: 19,
  ArrowDown: 20,
  ArrowLeft: 21,
  ArrowRight: 22,
  Home: 122,
  End: 123,
  PageUp: 92,
  PageDown: 93,
};

const META_CTRL_ON = 0x1000 | 0x2000;

const canvasHost = document.getElementById('canvas-host') as HTMLDivElement;
const overlayStatus = document.getElementById('overlay-status') as HTMLDivElement;
const statusText = document.getElementById('status-text') as HTMLDivElement;
const btnRetry = document.getElementById('btn-retry') as HTMLButtonElement;

const hudDecoder = document.getElementById('hud-decoder') as HTMLSpanElement;
const hudRes = document.getElementById('hud-res') as HTMLSpanElement;
const hudFps = document.getElementById('hud-fps') as HTMLSpanElement;
const hudBps = document.getElementById('hud-bps') as HTMLSpanElement;
const hudRtt = document.getElementById('hud-rtt') as HTMLSpanElement;

const dock = document.getElementById('dock') as HTMLElement;
const btnDockToggle = document.getElementById('btn-dock-toggle') as HTMLButtonElement;
const btnRecents = document.getElementById('btn-recents') as HTMLButtonElement;
const btnApps = document.getElementById('btn-apps') as HTMLButtonElement;
const btnKeyboard = document.getElementById('btn-keyboard') as HTMLButtonElement;
const btnSettings = document.getElementById('btn-settings') as HTMLButtonElement;
const btnFullscreen = document.getElementById('btn-fullscreen') as HTMLButtonElement;

const keyboardBar = document.getElementById('keyboard-bar') as HTMLDivElement;
const kbInput = document.getElementById('kb-input') as HTMLInputElement;
const kbSend = document.getElementById('kb-send') as HTMLButtonElement;
const kbSubmit = document.getElementById('kb-submit') as HTMLButtonElement;
const kbBackspace = document.getElementById('kb-backspace') as HTMLButtonElement;
const kbEnter = document.getElementById('kb-enter') as HTMLButtonElement;
const kbClose = document.getElementById('kb-close') as HTMLButtonElement;

const panelRecents = document.getElementById('panel-recents') as HTMLDivElement;
const recentsListEl = document.getElementById('recents-list') as HTMLDivElement;
const recentsEmptyEl = document.getElementById('recents-empty') as HTMLDivElement;
const btnRecentsRefresh = document.getElementById('btn-recents-refresh') as HTMLButtonElement;

const panelApps = document.getElementById('panel-apps') as HTMLDivElement;
const btnAppsRefresh = document.getElementById('btn-apps-refresh') as HTMLButtonElement;
const panelSettings = document.getElementById('panel-settings') as HTMLDivElement;
const appSearch = document.getElementById('app-search') as HTMLInputElement;
const appQuickList = document.getElementById('app-quick-list') as HTMLDivElement;
const appListEl = document.getElementById('app-list') as HTMLDivElement;

const decoderSelector = document.getElementById('decoder-selector') as HTMLDivElement;
const decoderHint = document.getElementById('decoder-hint') as HTMLDivElement;
const dpiSelector = document.getElementById('dpi-selector') as HTMLDivElement;
const dpiHint = document.getElementById('dpi-hint') as HTMLDivElement;
const chkMirror = document.getElementById('chk-mirror') as HTMLInputElement;
const chkDecor = document.getElementById('chk-decor') as HTMLInputElement;
const btnApplyMode = document.getElementById('btn-apply-mode') as HTMLButtonElement;
const btnKeyframe = document.getElementById('btn-keyframe') as HTMLButtonElement;
const btnMatchViewport = document.getElementById('btn-match-viewport') as HTMLButtonElement;

let ws: WebSocket | null = null;
let serverInfo: ServerInfo | null = null;
let appsCache: LaunchableApp[] = [];
let recentsCache: RecentApp[] = [];
let reconnectTimer: number | null = null;
let reconnectAttempt = 0;
let lastServerActivityMs = Date.now();
let renderedFrames = 0;
let receivedBytes = 0;
let activeCanvas: HTMLCanvasElement | null = null;
const activePointers = new Set<number>();

function sendJson(obj: Record<string, unknown>): void {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(obj));
  }
}

function getApiBase(): string {
  const params = new URLSearchParams(window.location.search);
  const wsOverride = params.get('ws');
  if (wsOverride) {
    try {
      const u = new URL(wsOverride);
      return `${u.protocol === 'wss:' ? 'https:' : 'http:'}//${u.host}`;
    } catch {
      // fall through
    }
  }
  return '';
}

function getIconUrl(pkg: string, retry = 0): string {
  const base = `${getApiBase()}/api/icon?pkg=${encodeURIComponent(pkg)}`;
  return retry > 0 ? `${base}&r=${retry}` : base;
}

const FALLBACK_COLORS = ['#2563eb', '#0891b2', '#059669', '#d97706', '#dc2626', '#7c3aed', '#db2777'];

function buildMonogramSvgDataUrl(label: string, pkg: string): string {
  const ch = (label.trim() || pkg.trim() || '?').slice(0, 1).toUpperCase();
  let hash = 0;
  for (let i = 0; i < pkg.length; i++) {
    hash = ((hash << 5) - hash + pkg.charCodeAt(i)) | 0;
  }
  const bg = FALLBACK_COLORS[Math.abs(hash) % FALLBACK_COLORS.length];
  const safeCh = ch.replace(/[<>&"']/g, '?');
  const svg =
    `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 96 96">` +
    `<rect width="96" height="96" rx="22" fill="${bg}"/>` +
    `<text x="48" y="61" text-anchor="middle" fill="#ffffff" font-family="sans-serif" font-size="44" font-weight="700">${safeCh}</text>` +
    `</svg>`;
  return `data:image/svg+xml;charset=utf-8,${encodeURIComponent(svg)}`;
}

function createAppIconImg(pkg: string, label: string, className?: string): HTMLImageElement {
  const img = document.createElement('img');
  if (className) img.className = className;
  img.alt = '';
  img.loading = 'lazy';
  img.decoding = 'async';

  let retryCount = 0;
  let retryTimer: number | null = null;
  img.onerror = () => {
    if (retryCount < 2) {
      retryCount++;
      const delayMs = retryCount === 1 ? 500 : 1500;
      if (retryTimer !== null) window.clearTimeout(retryTimer);
      retryTimer = window.setTimeout(() => {
        img.src = getIconUrl(pkg, retryCount);
      }, delayMs);
    } else {
      img.onerror = null;
      img.src = buildMonogramSvgDataUrl(label, pkg);
    }
  };
  img.src = getIconUrl(pkg);
  return img;
}

let lastHudWidth = 0;
let lastHudHeight = 0;
let overlayHidden = false;

const decoder = new HybridH264Decoder(canvasHost, {
  onCanvasCreated(canvas) {
    activeCanvas = canvas;
    bindCanvasInput(canvas);
  },
  onEngineChanged(engine, reason) {
    hudDecoder.textContent = engine === 'webcodecs' ? 'WebCodecs' : 'WASM';
    hudDecoder.className = engine === 'webcodecs' ? 'badge hw' : 'badge wasm';
    decoderHint.textContent = reason;
  },
  onFrameRendered(width, height) {
    renderedFrames++;
    if (width !== lastHudWidth || height !== lastHudHeight) {
      lastHudWidth = width;
      lastHudHeight = height;
      hudRes.textContent = `${width}×${height}`;
    }
    if (!overlayHidden) {
      overlayHidden = true;
      overlayStatus.classList.remove('visible');
    }
  },
  onRequestKeyframe() {
    sendJson({ type: 'keyframe' });
  },
});

function getWsUrl(): string {
  const params = new URLSearchParams(window.location.search);
  const override = params.get('ws');
  if (override) return override;
  const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
  return `${proto}//${window.location.host}/ws`;
}

const DISPLAY_PREF_KEY = 'tesdeck_display_pref_v1';
interface SavedDisplayPref {
  mode: 'preset' | 'viewport';
  width?: number;
  height?: number;
  dpi: number;
  fps?: number;
  bitrate?: number;
}
let appliedSavedPref = false;

function loadDisplayPref(): SavedDisplayPref | null {
  try {
    const raw = window.localStorage.getItem(DISPLAY_PREF_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as SavedDisplayPref;
    if (!parsed || typeof parsed.dpi !== 'number') return null;
    return parsed;
  } catch {
    return null;
  }
}

function saveDisplayPref(pref: SavedDisplayPref): void {
  try {
    window.localStorage.setItem(DISPLAY_PREF_KEY, JSON.stringify(pref));
  } catch {
    // ignore storage errors
  }
}

function updateDpiUi(dpi: number): void {
  dpiHint.textContent = `현재 DPI: ${dpi} (${serverInfo ? `${Math.round((serverInfo.width * 160) / dpi)}×${Math.round((serverInfo.height * 160) / dpi)} dp` : '-'})`;
  dpiSelector.querySelectorAll<HTMLButtonElement>('[data-dpi]').forEach((btn) => {
    btn.classList.toggle('active', Number(btn.dataset.dpi) === dpi);
  });
}

function computeViewportResolution(): { width: number; height: number } {
  const stage = document.getElementById('stage')!;
  const dpr = Math.min(window.devicePixelRatio || 1, 2);
  const width = Math.max(800, Math.min(2200, Math.round(stage.clientWidth * dpr))) & ~1;
  const height = Math.max(480, Math.min(1400, Math.round(stage.clientHeight * dpr))) & ~1;
  return { width, height };
}

function applySavedDisplayPrefIfNeeded(info: ServerInfo): void {
  if (appliedSavedPref) return;
  appliedSavedPref = true;
  const pref = loadDisplayPref();
  if (!pref) return;

  if (pref.mode === 'viewport') {
    const vp = computeViewportResolution();
    if (Math.abs(info.width - vp.width) > 16 || Math.abs(info.height - vp.height) > 16 || info.dpi !== pref.dpi) {
      sendJson({
        type: 'resize',
        width: vp.width,
        height: vp.height,
        dpi: pref.dpi,
        fps: pref.fps ?? info.fps,
        bitrate: pref.bitrate ?? Math.max(info.bitrate, 6_000_000),
      });
    }
  } else if (pref.width && pref.height) {
    if (info.width !== pref.width || info.height !== pref.height || info.dpi !== pref.dpi) {
      sendJson({
        type: 'resize',
        width: pref.width,
        height: pref.height,
        dpi: pref.dpi,
        fps: pref.fps ?? info.fps,
        bitrate: pref.bitrate ?? info.bitrate,
      });
    }
  }
}

function connect(): void {
  if (reconnectTimer !== null) {
    window.clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
  if (ws) {
    try {
      ws.close();
    } catch {
      // ignore
    }
  }

  const url = getWsUrl();
  overlayHidden = false;
  overlayStatus.classList.add('visible');
  statusText.textContent = `연결 중... (${url})`;
  btnRetry.classList.add('hidden');

  const socket = new WebSocket(url);
  socket.binaryType = 'arraybuffer';
  ws = socket;

  socket.onopen = () => {
    reconnectAttempt = 0;
    lastServerActivityMs = Date.now();
    statusText.textContent = '스트림 대기 중...';
    sendJson({ type: 'keyframe' });
    sendJson({ type: 'list_apps' });
    sendJson({ type: 'list_recents' });
  };

  socket.onmessage = (event) => {
    lastServerActivityMs = Date.now();
    if (event.data instanceof ArrayBuffer) {
      receivedBytes += event.data.byteLength;
      const packet = parseVideoPacket(event.data);
      if (packet) {
        decoder.feed(packet);
      }
      return;
    }

    try {
      const msg = JSON.parse(String(event.data));
      if (msg.type === 'info' && msg.data) {
        serverInfo = msg.data as ServerInfo;
        chkMirror.checked = Boolean(serverInfo.mirror);
        chkDecor.checked = Boolean(serverInfo.decor);
        hudRes.textContent = `${serverInfo.width}×${serverInfo.height}`;
        updateDpiUi(serverInfo.dpi);
        applySavedDisplayPrefIfNeeded(serverInfo);
      } else if (msg.type === 'apps' && Array.isArray(msg.apps)) {
        appsCache = msg.apps as LaunchableApp[];
        renderApps();
      } else if (msg.type === 'recents' && Array.isArray(msg.apps)) {
        recentsCache = msg.apps as RecentApp[];
        renderRecents();
      } else if (msg.type === 'pong' && typeof msg.ts === 'number') {
        const rtt = Math.max(0, Math.round(performance.now() - msg.ts));
        hudRtt.textContent = `${rtt} ms`;
      } else if (msg.type === 'text_result' && msg.ok === false) {
        if (msg.status === 'device_locked') {
          showToast('폰이 잠금 상태라 한글 클립보드 입력이 제한됩니다. 폰 잠금을 해제하거나 영문/숫자를 입력해 주세요.');
        } else {
          showToast('텍스트 입력에 실패했습니다. 입력창을 먼저 터치해 포커스를 맞춰 주세요.');
        }
      }
    } catch {
      // ignore malformed JSON
    }
  };

  socket.onclose = () => {
    overlayHidden = false;
    overlayStatus.classList.add('visible');
    const delayMs = Math.min(4000, 1000 + reconnectAttempt * 500);
    reconnectAttempt++;
    statusText.textContent = `서버 연결 끊김 — ${(delayMs / 1000).toFixed(1)}초 후 재연결...`;
    btnRetry.classList.remove('hidden');
    reconnectTimer = window.setTimeout(connect, delayMs);
  };

  socket.onerror = () => {
    statusText.textContent = 'WebSocket 연결 오류';
    btnRetry.classList.remove('hidden');
  };
}

function getNormalizedCoords(canvas: HTMLCanvasElement, clientX: number, clientY: number): { x: number; y: number } {
  const rect = canvas.getBoundingClientRect();
  const x = rect.width > 0 ? (clientX - rect.left) / rect.width : 0;
  const y = rect.height > 0 ? (clientY - rect.top) / rect.height : 0;
  return {
    x: Math.max(0, Math.min(1, x)),
    y: Math.max(0, Math.min(1, y)),
  };
}

let touchEventsSent = 0;

function bindCanvasInput(canvas: HTMLCanvasElement): void {
  let lastPointerTouchMs = 0;
  const activeTouchIds = new Set<number>();
  const lastMoveSentMs = new Map<number, number>();

  const sendTouch = (action: 'down' | 'move' | 'up' | 'cancel', id: number, clientX: number, clientY: number) => {
    if (action === 'move') {
      const now = performance.now();
      const prev = lastMoveSentMs.get(id) ?? 0;
      // Coalesce high-rate touch moves (~60Hz) and shed moves if socket send buffer is backed up
      if (now - prev < 16 || (ws && ws.bufferedAmount > 32768)) {
        return;
      }
      lastMoveSentMs.set(id, now);
    } else if (action === 'up' || action === 'cancel') {
      lastMoveSentMs.delete(id);
    }
    const pt = getNormalizedCoords(canvas, clientX, clientY);
    touchEventsSent++;
    sendJson({ type: 'touch', action, id, x: pt.x, y: pt.y });
  };

  canvas.addEventListener('pointerdown', (e) => {
    if (e.button !== 0 && e.pointerType === 'mouse') return;
    if (e.pointerType === 'touch') {
      lastPointerTouchMs = performance.now();
    }
    e.preventDefault();
    closeAllPanels();
    try {
      canvas.setPointerCapture(e.pointerId);
    } catch {
      // Some embedded touch browsers (e.g. Tesla Chromium) throw NotFoundError on setPointerCapture
    }
    activePointers.add(e.pointerId);
    sendTouch('down', e.pointerId, e.clientX, e.clientY);
  });

  canvas.addEventListener('pointermove', (e) => {
    if (!activePointers.has(e.pointerId)) return;
    e.preventDefault();
    sendTouch('move', e.pointerId, e.clientX, e.clientY);
  });

  const endPointer = (e: PointerEvent, action: 'up' | 'cancel') => {
    if (!activePointers.has(e.pointerId)) return;
    e.preventDefault();
    activePointers.delete(e.pointerId);
    try {
      if (canvas.hasPointerCapture(e.pointerId)) {
        canvas.releasePointerCapture(e.pointerId);
      }
    } catch {
      // ignore
    }
    sendTouch(action, e.pointerId, e.clientX, e.clientY);
  };

  canvas.addEventListener('pointerup', (e) => endPointer(e, 'up'));
  canvas.addEventListener('pointercancel', (e) => endPointer(e, 'cancel'));
  window.addEventListener('pointerup', (e) => endPointer(e, 'up'));
  window.addEventListener('pointercancel', (e) => endPointer(e, 'cancel'));

  // TouchEvent fallback + preventDefault so Tesla browser never hijacks touch for scroll/zoom
  canvas.addEventListener(
    'touchstart',
    (e) => {
      e.preventDefault();
      // If PointerEvent already handled this touch within the last 50ms, do not double-send
      if (performance.now() - lastPointerTouchMs < 50 && activePointers.size > 0) return;
      closeAllPanels();
      for (let i = 0; i < e.changedTouches.length; i++) {
        const t = e.changedTouches[i];
        const tid = 1000 + t.identifier;
        activeTouchIds.add(tid);
        sendTouch('down', tid, t.clientX, t.clientY);
      }
    },
    { passive: false }
  );

  canvas.addEventListener(
    'touchmove',
    (e) => {
      e.preventDefault();
      if (activeTouchIds.size === 0) return;
      for (let i = 0; i < e.changedTouches.length; i++) {
        const t = e.changedTouches[i];
        const tid = 1000 + t.identifier;
        if (!activeTouchIds.has(tid)) continue;
        sendTouch('move', tid, t.clientX, t.clientY);
      }
    },
    { passive: false }
  );

  const endTouchFallback = (e: TouchEvent, action: 'up' | 'cancel') => {
    if (activeTouchIds.size === 0) return;
    e.preventDefault();
    for (let i = 0; i < e.changedTouches.length; i++) {
      const t = e.changedTouches[i];
      const tid = 1000 + t.identifier;
      if (!activeTouchIds.has(tid)) continue;
      activeTouchIds.delete(tid);
      sendTouch(action, tid, t.clientX, t.clientY);
    }
  };

  canvas.addEventListener('touchend', (e) => endTouchFallback(e, 'up'), { passive: false });
  canvas.addEventListener('touchcancel', (e) => endTouchFallback(e, 'cancel'), { passive: false });

  window.addEventListener('blur', () => {
    if (activePointers.size > 0 || activeTouchIds.size > 0) {
      activePointers.clear();
      activeTouchIds.clear();
      sendJson({ type: 'touch', action: 'cancel', id: 0, x: 0, y: 0 });
    }
  });

  canvas.addEventListener(
    'wheel',
    (e) => {
      e.preventDefault();
      const pt = getNormalizedCoords(canvas, e.clientX, e.clientY);
      const v = Math.sign(-e.deltaY) * Math.min(4, Math.max(1, Math.abs(e.deltaY) / 40));
      const h = Math.sign(-e.deltaX) * Math.min(4, Math.max(1, Math.abs(e.deltaX) / 40));
      sendJson({ type: 'scroll', x: pt.x, y: pt.y, v, h });
    },
    { passive: false }
  );

  canvas.addEventListener('contextmenu', (e) => {
    e.preventDefault();
    sendJson({ type: 'key', code: 4 }); // Right-click -> Android BACK
  });
}

function closeAllPanels(): void {
  panelRecents.classList.add('hidden');
  panelApps.classList.add('hidden');
  panelSettings.classList.add('hidden');
}

function renderRecents(): void {
  recentsListEl.innerHTML = '';
  if (recentsCache.length === 0) {
    recentsEmptyEl.classList.remove('hidden');
    return;
  }
  recentsEmptyEl.classList.add('hidden');

  for (const app of recentsCache) {
    const card = document.createElement('div');
    card.className = app.active ? 'recent-card active' : 'recent-card';

    const closeBtn = document.createElement('button');
    closeBtn.className = 'recent-close';
    closeBtn.textContent = '✕';
    closeBtn.title = '앱 종료';
    closeBtn.onclick = (e) => {
      e.stopPropagation();
      sendJson({ type: 'close_app', package: app.package });
    };

    const img = createAppIconImg(app.package, app.label, 'recent-icon');

    const label = document.createElement('div');
    label.className = 'recent-label';
    label.textContent = app.label;

    const status = document.createElement('div');
    status.className = 'recent-status';
    status.textContent = app.active ? '● 실행 중' : '최근 실행';

    card.appendChild(closeBtn);
    card.appendChild(img);
    card.appendChild(label);
    card.appendChild(status);

    card.onclick = () => {
      sendJson({ type: 'launch', package: app.package });
      closeAllPanels();
    };
    recentsListEl.appendChild(card);
  }
}

let lastAppsRenderKey = '';

function renderApps(): void {
  const query = appSearch.value.trim().toLowerCase();
  const filtered = appsCache.filter(
    (a) => !query || a.label.toLowerCase().includes(query) || a.package.toLowerCase().includes(query)
  );
  const renderKey = `${query}::${appsCache.map((a) => `${a.package}=${a.label}`).join('|')}`;
  if (renderKey === lastAppsRenderKey) {
    return;
  }
  lastAppsRenderKey = renderKey;

  const installedSet = new Set(appsCache.map((a) => a.package));
  appQuickList.innerHTML = '';
  for (const qp of PRIORITY_PACKAGES) {
    if (!installedSet.has(qp.pkg)) continue;
    const chip = document.createElement('button');
    chip.className = 'quick-chip';

    const img = createAppIconImg(qp.pkg, qp.label);

    const span = document.createElement('span');
    span.textContent = qp.label;

    chip.appendChild(img);
    chip.appendChild(span);
    chip.onclick = () => {
      sendJson({ type: 'launch', package: qp.pkg });
      closeAllPanels();
    };
    appQuickList.appendChild(chip);
  }

  appListEl.innerHTML = '';
  for (const app of filtered) {
    const btn = document.createElement('button');
    btn.className = 'app-item';

    const img = createAppIconImg(app.package, app.label, 'app-icon');

    const meta = document.createElement('div');
    meta.className = 'app-meta';
    const nameEl = document.createElement('div');
    nameEl.className = 'name';
    nameEl.textContent = app.label;
    const pkgEl = document.createElement('div');
    pkgEl.className = 'pkg';
    pkgEl.textContent = app.package;

    meta.appendChild(nameEl);
    meta.appendChild(pkgEl);
    btn.appendChild(img);
    btn.appendChild(meta);

    btn.onclick = () => {
      sendJson({ type: 'launch', package: app.package });
      closeAllPanels();
    };
    appListEl.appendChild(btn);
  }
}

let toastTimer: number | null = null;
function showToast(message: string): void {
  let el = document.getElementById('toast');
  if (!el) {
    el = document.createElement('div');
    el.id = 'toast';
    document.body.appendChild(el);
  }
  el.textContent = message;
  el.classList.add('visible');
  if (toastTimer !== null) window.clearTimeout(toastTimer);
  toastTimer = window.setTimeout(() => el?.classList.remove('visible'), 3600);
}

function submitKeyboardInput(submitEnter: boolean): void {
  const text = kbInput.value;
  if (!text && !submitEnter) return;
  sendJson({ type: 'text', text, submit: submitEnter });
  kbInput.value = '';
  kbInput.focus();
}

// Dock controls
btnDockToggle.addEventListener('click', () => {
  dock.classList.toggle('collapsed');
});

document.querySelectorAll<HTMLButtonElement>('[data-key]').forEach((btn) => {
  btn.addEventListener('click', () => {
    const code = Number(btn.dataset.key);
    if (code > 0) sendJson({ type: 'key', code });
  });
});

btnRecents.addEventListener('click', () => {
  if (serverInfo && (serverInfo.mirror || serverInfo.decor)) {
    sendJson({ type: 'key', code: 187 });
    return;
  }
  const opening = panelRecents.classList.contains('hidden');
  closeAllPanels();
  if (opening) {
    panelRecents.classList.remove('hidden');
    sendJson({ type: 'list_recents' });
  }
});

btnRecentsRefresh.addEventListener('click', () => {
  sendJson({ type: 'list_recents' });
});

btnApps.addEventListener('click', () => {
  const opening = panelApps.classList.contains('hidden');
  closeAllPanels();
  if (opening) {
    panelApps.classList.remove('hidden');
    // Always re-query installed apps so newly installed apps appear without reloading the page
    sendJson({ type: 'list_apps' });
    appSearch.focus();
  }
});

btnAppsRefresh.addEventListener('click', () => {
  lastAppsRenderKey = '';
  sendJson({ type: 'list_apps' });
});

btnKeyboard.addEventListener('click', () => {
  const opening = keyboardBar.classList.contains('hidden');
  if (opening) {
    keyboardBar.classList.remove('hidden');
    kbInput.focus();
  } else {
    keyboardBar.classList.add('hidden');
  }
});

kbSend.addEventListener('click', () => submitKeyboardInput(false));
kbSubmit.addEventListener('click', () => submitKeyboardInput(true));
kbBackspace.addEventListener('click', () => sendJson({ type: 'key', code: 67 }));
kbEnter.addEventListener('click', () => sendJson({ type: 'key', code: 66 }));
kbClose.addEventListener('click', () => keyboardBar.classList.add('hidden'));

kbInput.addEventListener('keydown', (e) => {
  if (e.key === 'Enter' && !e.isComposing) {
    e.preventDefault();
    submitKeyboardInput(true);
  } else if (e.key === 'Escape') {
    keyboardBar.classList.add('hidden');
  }
});

btnSettings.addEventListener('click', () => {
  const opening = panelSettings.classList.contains('hidden');
  closeAllPanels();
  if (opening) panelSettings.classList.remove('hidden');
});

document.querySelectorAll<HTMLButtonElement>('[data-close]').forEach((btn) => {
  btn.addEventListener('click', closeAllPanels);
});

btnFullscreen.addEventListener('click', () => {
  if (!document.fullscreenElement) {
    document.documentElement.requestFullscreen?.().catch(() => {});
  } else {
    document.exitFullscreen?.().catch(() => {});
  }
});

appSearch.addEventListener('input', renderApps);

// Decoder selector (2-A hybrid toggle)
decoderSelector.querySelectorAll<HTMLButtonElement>('[data-decoder]').forEach((btn) => {
  btn.addEventListener('click', () => {
    const pref = btn.dataset.decoder as DecoderPreference;
    decoderSelector.querySelectorAll('.seg-btn').forEach((b) => b.classList.remove('active'));
    btn.classList.add('active');
    decoder.selectEngine(pref);
  });
});

// Quality presets
document.querySelectorAll<HTMLButtonElement>('.preset-btn[data-w]').forEach((btn) => {
  btn.addEventListener('click', () => {
    const width = Number(btn.dataset.w);
    const height = Number(btn.dataset.h);
    const dpi = Number(btn.dataset.dpi);
    const fps = Number(btn.dataset.fps);
    const bitrate = Number(btn.dataset.br);
    saveDisplayPref({ mode: 'preset', width, height, dpi, fps, bitrate });
    sendJson({ type: 'resize', width, height, dpi, fps, bitrate });
    closeAllPanels();
  });
});

btnMatchViewport.addEventListener('click', () => {
  const vp = computeViewportResolution();
  const dpi = serverInfo?.dpi ?? 200;
  const fps = serverInfo?.fps ?? 30;
  const bitrate = vp.width >= 1800 ? 8_000_000 : 6_000_000;
  saveDisplayPref({ mode: 'viewport', dpi, fps, bitrate });
  sendJson({ type: 'resize', width: vp.width, height: vp.height, dpi, fps, bitrate });
  closeAllPanels();
});

// DPI / UI scale selector (lower DPI = more map real estate for Naver Map / TMAP)
dpiSelector.querySelectorAll<HTMLButtonElement>('[data-dpi]').forEach((btn) => {
  btn.addEventListener('click', () => {
    const dpi = Number(btn.dataset.dpi);
    const prev = loadDisplayPref();
    const w = serverInfo?.width ?? 1600;
    const h = serverInfo?.height ?? 1000;
    const fps = serverInfo?.fps ?? 30;
    const bitrate = serverInfo?.bitrate ?? 6_000_000;
    if (prev?.mode === 'viewport') {
      saveDisplayPref({ ...prev, dpi });
    } else {
      saveDisplayPref({ mode: 'preset', width: w, height: h, dpi, fps, bitrate });
    }
    updateDpiUi(dpi);
    sendJson({ type: 'resize', width: w, height: h, dpi, fps, bitrate });
  });
});

btnApplyMode.addEventListener('click', () => {
  sendJson({
    type: 'mode',
    mirror: chkMirror.checked,
    decor: chkDecor.checked,
  });
  closeAllPanels();
});

btnKeyframe.addEventListener('click', () => {
  sendJson({ type: 'keyframe' });
  closeAllPanels();
});

btnRetry.addEventListener('click', connect);

// Direct PC keyboard forwarding when no input box is focused
window.addEventListener('keydown', (e) => {
  const active = document.activeElement;
  if (active === appSearch || active === kbInput) return;

  if (e.key === 'Escape') {
    if (
      !panelApps.classList.contains('hidden') ||
      !panelRecents.classList.contains('hidden') ||
      !panelSettings.classList.contains('hidden')
    ) {
      closeAllPanels();
    } else if (!keyboardBar.classList.contains('hidden')) {
      keyboardBar.classList.add('hidden');
    } else {
      sendJson({ type: 'key', code: 4 });
    }
    return;
  }

  // Ctrl+A / Ctrl+C / Ctrl+V shortcuts
  if ((e.ctrlKey || e.metaKey) && !e.altKey) {
    const lower = e.key.toLowerCase();
    if (lower === 'a') {
      e.preventDefault();
      sendJson({ type: 'key', code: 29, meta: META_CTRL_ON });
      return;
    }
    if (lower === 'c') {
      e.preventDefault();
      sendJson({ type: 'key', code: 31, meta: META_CTRL_ON });
      return;
    }
    if (lower === 'v') {
      e.preventDefault();
      sendJson({ type: 'key', code: 279 }); // KEYCODE_PASTE
      return;
    }
    return;
  }

  const special = SPECIAL_KEY_MAP[e.key];
  if (special) {
    e.preventDefault();
    sendJson({ type: 'key', code: special });
    return;
  }

  // Printable single ASCII characters -> instant forward
  if (!e.ctrlKey && !e.metaKey && !e.altKey && e.key.length === 1 && e.key.charCodeAt(0) >= 0x20 && e.key.charCodeAt(0) <= 0x7e) {
    e.preventDefault();
    sendJson({ type: 'text', text: e.key, submit: false });
  }
});

// Telemetry, RTT heartbeat, and Tesla Wi-Fi stall watchdog
window.setInterval(() => {
  hudFps.textContent = `${renderedFrames} fps`;
  const mbps = (receivedBytes * 8) / 1_000_000;
  hudBps.textContent = `${mbps.toFixed(1)} Mbps`;
  renderedFrames = 0;
  receivedBytes = 0;

  if (ws && ws.readyState === WebSocket.OPEN) {
    if (Date.now() - lastServerActivityMs > 8000) {
      try {
        ws.close();
      } catch {
        // ignore
      }
      return;
    }
    sendJson({ type: 'ping', ts: performance.now() });
  }
}, 1000);

// Recover immediately when returning to Tesla browser tab or after Wi-Fi blip (P -> D)
document.addEventListener('visibilitychange', () => {
  if (document.visibilityState !== 'visible') return;
  if (!ws || ws.readyState !== WebSocket.OPEN) {
    reconnectAttempt = 0;
    connect();
  } else {
    sendJson({ type: 'keyframe' });
  }
});

window.addEventListener('online', () => {
  if (!ws || ws.readyState !== WebSocket.OPEN) {
    reconnectAttempt = 0;
    connect();
  }
});

// URL query support for automated testing (?decoder=wasm|webcodecs)
const initDec = new URLSearchParams(window.location.search).get('decoder') as DecoderPreference | null;
if (initDec === 'wasm' || initDec === 'webcodecs' || initDec === 'auto') {
  decoderSelector.querySelectorAll<HTMLButtonElement>('[data-decoder]').forEach((b) => {
    b.classList.toggle('active', b.dataset.decoder === initDec);
  });
  decoder.selectEngine(initDec);
}

// Expose debug handle for automated E2E verification
(window as unknown as Record<string, unknown>).__tesdeck = {
  getEngine: () => decoder.getActiveEngine(),
  getCanvas: () => activeCanvas,
  getServerInfo: () => serverInfo,
  getTouchEventsSent: () => touchEventsSent,
  sendJson,
};

connect();
