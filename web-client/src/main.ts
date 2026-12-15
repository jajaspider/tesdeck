import './styles.css';
import { DecoderPreference, HybridH264Decoder } from './decoder';
import { LaunchableApp, ServerInfo, parseVideoPacket } from './protocol';

const PRIORITY_PACKAGES = [
  { pkg: 'com.skt.tmap.ku', label: 'TMAP' },
  { pkg: 'com.locnall.KimGiSa', label: '카카오내비' },
  { pkg: 'com.nhn.android.nmap', label: '네이버지도' },
  { pkg: 'com.google.android.youtube', label: 'YouTube' },
  { pkg: 'com.google.android.apps.youtube.music', label: 'YT Music' },
  { pkg: 'com.android.chrome', label: 'Chrome' },
  { pkg: 'com.android.settings', label: '설정' },
];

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
const btnApps = document.getElementById('btn-apps') as HTMLButtonElement;
const btnSettings = document.getElementById('btn-settings') as HTMLButtonElement;
const btnFullscreen = document.getElementById('btn-fullscreen') as HTMLButtonElement;

const panelApps = document.getElementById('panel-apps') as HTMLDivElement;
const panelSettings = document.getElementById('panel-settings') as HTMLDivElement;
const appSearch = document.getElementById('app-search') as HTMLInputElement;
const appQuickList = document.getElementById('app-quick-list') as HTMLDivElement;
const appListEl = document.getElementById('app-list') as HTMLDivElement;

const decoderSelector = document.getElementById('decoder-selector') as HTMLDivElement;
const decoderHint = document.getElementById('decoder-hint') as HTMLDivElement;
const chkMirror = document.getElementById('chk-mirror') as HTMLInputElement;
const chkDecor = document.getElementById('chk-decor') as HTMLInputElement;
const btnApplyMode = document.getElementById('btn-apply-mode') as HTMLButtonElement;
const btnKeyframe = document.getElementById('btn-keyframe') as HTMLButtonElement;
const btnMatchViewport = document.getElementById('btn-match-viewport') as HTMLButtonElement;

let ws: WebSocket | null = null;
let serverInfo: ServerInfo | null = null;
let appsCache: LaunchableApp[] = [];
let reconnectTimer: number | null = null;
let renderedFrames = 0;
let receivedBytes = 0;
let activeCanvas: HTMLCanvasElement | null = null;
const activePointers = new Set<number>();

function sendJson(obj: Record<string, unknown>): void {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(obj));
  }
}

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
    hudRes.textContent = `${width}×${height}`;
    overlayStatus.classList.remove('visible');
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
  overlayStatus.classList.add('visible');
  statusText.textContent = `연결 중... (${url})`;
  btnRetry.classList.add('hidden');

  const socket = new WebSocket(url);
  socket.binaryType = 'arraybuffer';
  ws = socket;

  socket.onopen = () => {
    statusText.textContent = '스트림 대기 중...';
    sendJson({ type: 'keyframe' });
    sendJson({ type: 'list_apps' });
  };

  socket.onmessage = (event) => {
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
      } else if (msg.type === 'apps' && Array.isArray(msg.apps)) {
        appsCache = msg.apps as LaunchableApp[];
        renderApps();
      } else if (msg.type === 'pong' && typeof msg.ts === 'number') {
        const rtt = Math.max(0, Math.round(performance.now() - msg.ts));
        hudRtt.textContent = `${rtt} ms`;
      }
    } catch {
      // ignore malformed JSON
    }
  };

  socket.onclose = () => {
    overlayStatus.classList.add('visible');
    statusText.textContent = '서버 연결 끊김 — 자동 재연결 대기 중...';
    btnRetry.classList.remove('hidden');
    reconnectTimer = window.setTimeout(connect, 2000);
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

function bindCanvasInput(canvas: HTMLCanvasElement): void {
  canvas.addEventListener('pointerdown', (e) => {
    if (e.button !== 0 && e.pointerType === 'mouse') return;
    e.preventDefault();
    closeAllPanels();
    canvas.setPointerCapture(e.pointerId);
    activePointers.add(e.pointerId);
    const pt = getNormalizedCoords(canvas, e.clientX, e.clientY);
    sendJson({ type: 'touch', action: 'down', id: e.pointerId, x: pt.x, y: pt.y });
  });

  canvas.addEventListener('pointermove', (e) => {
    if (!activePointers.has(e.pointerId)) return;
    e.preventDefault();
    const pt = getNormalizedCoords(canvas, e.clientX, e.clientY);
    sendJson({ type: 'touch', action: 'move', id: e.pointerId, x: pt.x, y: pt.y });
  });

  const endPointer = (e: PointerEvent, action: 'up' | 'cancel') => {
    if (!activePointers.has(e.pointerId)) return;
    e.preventDefault();
    activePointers.delete(e.pointerId);
    const pt = getNormalizedCoords(canvas, e.clientX, e.clientY);
    sendJson({ type: 'touch', action, id: e.pointerId, x: pt.x, y: pt.y });
  };

  canvas.addEventListener('pointerup', (e) => endPointer(e, 'up'));
  canvas.addEventListener('pointercancel', (e) => endPointer(e, 'cancel'));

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
  panelApps.classList.add('hidden');
  panelSettings.classList.add('hidden');
}

function renderApps(): void {
  const installedSet = new Set(appsCache.map((a) => a.package));
  appQuickList.innerHTML = '';
  for (const qp of PRIORITY_PACKAGES) {
    if (!installedSet.has(qp.pkg)) continue;
    const chip = document.createElement('button');
    chip.className = 'quick-chip';
    chip.textContent = qp.label;
    chip.onclick = () => {
      sendJson({ type: 'launch', package: qp.pkg });
      closeAllPanels();
    };
    appQuickList.appendChild(chip);
  }

  const query = appSearch.value.trim().toLowerCase();
  const filtered = appsCache.filter(
    (a) => !query || a.label.toLowerCase().includes(query) || a.package.toLowerCase().includes(query)
  );

  appListEl.innerHTML = '';
  for (const app of filtered) {
    const btn = document.createElement('button');
    btn.className = 'app-item';
    btn.innerHTML = `<div class="name"></div><div class="pkg"></div>`;
    (btn.querySelector('.name') as HTMLDivElement).textContent = app.label;
    (btn.querySelector('.pkg') as HTMLDivElement).textContent = app.package;
    btn.onclick = () => {
      sendJson({ type: 'launch', package: app.package });
      closeAllPanels();
    };
    appListEl.appendChild(btn);
  }
}

// Dock controls
btnDockToggle.addEventListener('click', () => {
  dock.classList.toggle('collapsed');
});

document.querySelectorAll<HTMLButtonElement>('[data-key]').forEach((btn) => {
  btn.addEventListener('click', () => {
    const code = Number(btn.dataset.key);
    // In pure VirtualDisplay mode (mirror=false, decor=false), Android has no SecondaryHome
    // launcher on the virtual display, so Home (KEYCODE_HOME=3) opens the tesdeck App Launcher.
    if (code === 3 && serverInfo && !serverInfo.mirror && !serverInfo.decor) {
      const opening = panelApps.classList.contains('hidden');
      closeAllPanels();
      if (opening) {
        panelApps.classList.remove('hidden');
        if (appsCache.length === 0) sendJson({ type: 'list_apps' });
      }
      return;
    }
    if (code > 0) sendJson({ type: 'key', code });
  });
});

btnApps.addEventListener('click', () => {
  const opening = panelApps.classList.contains('hidden');
  closeAllPanels();
  if (opening) {
    panelApps.classList.remove('hidden');
    if (appsCache.length === 0) sendJson({ type: 'list_apps' });
    appSearch.focus();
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
    sendJson({
      type: 'resize',
      width: Number(btn.dataset.w),
      height: Number(btn.dataset.h),
      dpi: Number(btn.dataset.dpi),
      fps: Number(btn.dataset.fps),
      bitrate: Number(btn.dataset.br),
    });
    closeAllPanels();
  });
});

btnMatchViewport.addEventListener('click', () => {
  const stage = document.getElementById('stage')!;
  const dpr = Math.min(window.devicePixelRatio || 1, 1.5);
  const w = Math.max(640, Math.min(1920, Math.round(stage.clientWidth * dpr))) & ~1;
  const h = Math.max(480, Math.min(1200, Math.round(stage.clientHeight * dpr))) & ~1;
  sendJson({ type: 'resize', width: w, height: h, dpi: 240 });
  closeAllPanels();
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

window.addEventListener('keydown', (e) => {
  if (document.activeElement === appSearch) return;
  if (e.key === 'Escape') {
    if (!panelApps.classList.contains('hidden') || !panelSettings.classList.contains('hidden')) {
      closeAllPanels();
    } else {
      sendJson({ type: 'key', code: 4 });
    }
  }
});

// Telemetry & RTT heartbeat loop
window.setInterval(() => {
  hudFps.textContent = `${renderedFrames} fps`;
  const mbps = (receivedBytes * 8) / 1_000_000;
  hudBps.textContent = `${mbps.toFixed(1)} Mbps`;
  renderedFrames = 0;
  receivedBytes = 0;

  if (ws && ws.readyState === WebSocket.OPEN) {
    sendJson({ type: 'ping', ts: performance.now() });
  }
}, 1000);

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
  sendJson,
};

connect();
