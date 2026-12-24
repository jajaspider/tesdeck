import {
  PACKET_CONFIG,
  PACKET_KEYFRAME,
  VideoPacket,
  concatBytes,
  extractAvcCodecString,
  splitAnnexBNalus,
} from './protocol';
import { YuvCanvasRenderer } from './yuvRenderer';

export type DecoderPreference = 'auto' | 'webcodecs' | 'wasm';
export type ActiveDecoderEngine = 'webcodecs' | 'wasm';

export interface DecoderCallbacks {
  onCanvasCreated: (canvas: HTMLCanvasElement) => void;
  onEngineChanged: (engine: ActiveDecoderEngine, reason: string) => void;
  onFrameRendered: (width: number, height: number) => void;
  onRequestKeyframe: () => void;
}

/**
 * 2-A Hybrid H.264 Decoder:
 * - Prefers WebCodecs VideoDecoder (hardware-accelerated) in Secure Contexts (localhost / HTTPS).
 * - Automatically falls back to TinyH264 WASM software decoder on plain HTTP or unsupported browsers.
 * - Renders exclusively onto <canvas> (zero <video> tags for Tesla Drive-mode compatibility).
 */
export class HybridH264Decoder {
  private readonly host: HTMLElement;
  private readonly callbacks: DecoderCallbacks;

  private preference: DecoderPreference = 'auto';
  private activeEngine: ActiveDecoderEngine = 'wasm';
  private canvas: HTMLCanvasElement | null = null;
  private ctx2d: CanvasRenderingContext2D | null = null;

  // WebCodecs state
  private videoDecoder: VideoDecoder | null = null;
  private webCodecsConfigured = false;
  private waitingForKeyframe = true;
  private lastConfig: Uint8Array | null = null;
  private configuredCodec = '';
  private configuredWidth = 0;
  private configuredHeight = 0;
  private pendingFrame: VideoFrame | null = null;
  private rafId: number | null = null;
  private lastKeyframeReqMs = 0;

  // WASM TinyH264 worker state
  private wasmWorker: Worker | null = null;
  private wasmReady = false;
  private wasmInFlight = 0;
  private wasmPendingNalus: Uint8Array[] = [];
  private yuvRenderer: YuvCanvasRenderer | null = null;

  constructor(host: HTMLElement, callbacks: DecoderCallbacks) {
    this.host = host;
    this.callbacks = callbacks;
    this.selectEngine('auto');
  }

  public static supportsWebCodecs(): boolean {
    return typeof window !== 'undefined' && window.isSecureContext && typeof VideoDecoder !== 'undefined';
  }

  public getActiveEngine(): ActiveDecoderEngine {
    return this.activeEngine;
  }

  public getPreference(): DecoderPreference {
    return this.preference;
  }

  public selectEngine(pref: DecoderPreference): void {
    this.preference = pref;
    const canWebCodecs = HybridH264Decoder.supportsWebCodecs();

    let next: ActiveDecoderEngine;
    let reason: string;
    if (pref === 'wasm') {
      next = 'wasm';
      reason = '사용자 지정 (WASM HTTP 호환 모드)';
    } else if (pref === 'webcodecs') {
      if (canWebCodecs) {
        next = 'webcodecs';
        reason = '사용자 지정 (WebCodecs 하드웨어 가속)';
      } else {
        next = 'wasm';
        reason = 'Secure Context(HTTPS/localhost)가 아니어서 WASM으로 자동 폴백됨';
      }
    } else {
      if (canWebCodecs) {
        next = 'webcodecs';
        reason = 'Secure Context 감지 → WebCodecs 자동 선택';
      } else {
        next = 'wasm';
        reason = '평문 HTTP 환경 → WASM H.264 자동 선택';
      }
    }

    this.teardown();
    this.activeEngine = next;
    this.mountFreshCanvas();

    if (next === 'webcodecs') {
      this.initWebCodecs();
    } else {
      this.initWasm();
    }

    this.callbacks.onEngineChanged(next, reason);

    if (this.lastConfig) {
      this.feed({
        type: PACKET_CONFIG,
        ptsUs: 0,
        width: this.configuredWidth || 1280,
        height: this.configuredHeight || 800,
        payload: this.lastConfig,
      });
    }
    this.callbacks.onRequestKeyframe();
  }

  private mountFreshCanvas(): void {
    this.host.innerHTML = '';
    const canvas = document.createElement('canvas');
    canvas.width = this.configuredWidth || 1280;
    canvas.height = this.configuredHeight || 800;
    this.host.appendChild(canvas);
    this.canvas = canvas;
    this.ctx2d = null;
    this.yuvRenderer = null;

    if (this.activeEngine === 'webcodecs') {
      this.ctx2d = canvas.getContext('2d', { alpha: false, desynchronized: true });
    } else {
      this.yuvRenderer = new YuvCanvasRenderer(canvas);
    }

    this.callbacks.onCanvasCreated(canvas);
  }

  private requestKeyframeThrottled(): void {
    const now = performance.now();
    if (now - this.lastKeyframeReqMs >= 600) {
      this.lastKeyframeReqMs = now;
      this.callbacks.onRequestKeyframe();
    }
  }

  private scheduleFramePaint(frame: VideoFrame): void {
    // Coalesce burst frames to display VSync: drop any unrendered older frame immediately
    if (this.pendingFrame) {
      try {
        this.pendingFrame.close();
      } catch {
        // ignore
      }
    }
    this.pendingFrame = frame;
    if (this.rafId !== null) return;

    this.rafId = window.requestAnimationFrame(() => {
      this.rafId = null;
      const f = this.pendingFrame;
      this.pendingFrame = null;
      if (!f) return;
      try {
        if (this.canvas && this.ctx2d) {
          const w = f.displayWidth || f.codedWidth;
          const h = f.displayHeight || f.codedHeight;
          if (this.canvas.width !== w || this.canvas.height !== h) {
            this.canvas.width = w;
            this.canvas.height = h;
          }
          this.ctx2d.drawImage(f, 0, 0, w, h);
          this.callbacks.onFrameRendered(w, h);
        }
      } finally {
        f.close();
      }
    });
  }

  private initWebCodecs(): void {
    this.webCodecsConfigured = false;
    this.waitingForKeyframe = true;
    this.videoDecoder = new VideoDecoder({
      output: (frame: VideoFrame) => {
        this.scheduleFramePaint(frame);
      },
      error: (err: DOMException) => {
        console.error('[tesdeck] WebCodecs decode error:', err);
        if (this.preference === 'auto') {
          this.selectEngine('wasm');
        } else {
          this.waitingForKeyframe = true;
          this.requestKeyframeThrottled();
        }
      },
    });
  }

  private configureWebCodecs(width: number, height: number, configBytes: Uint8Array): void {
    if (!this.videoDecoder) return;
    const codec = extractAvcCodecString(configBytes);
    if (
      this.webCodecsConfigured &&
      this.configuredCodec === codec &&
      this.configuredWidth === width &&
      this.configuredHeight === height
    ) {
      return;
    }
    this.configuredCodec = codec;
    this.configuredWidth = width;
    this.configuredHeight = height;

    try {
      this.videoDecoder.configure({
        codec,
        codedWidth: width,
        codedHeight: height,
        optimizeForLatency: true,
      });
      this.webCodecsConfigured = true;
      this.waitingForKeyframe = true;
    } catch (e) {
      console.error('[tesdeck] WebCodecs configure failed:', e);
      if (this.preference === 'auto') {
        this.selectEngine('wasm');
      }
    }
  }

  private initWasm(): void {
    this.wasmReady = false;
    this.wasmInFlight = 0;
    this.wasmPendingNalus = [];
    this.waitingForKeyframe = true;

    const worker = new Worker(new URL('./wasmWorker.ts', import.meta.url), { type: 'module' });
    worker.onmessage = (e: MessageEvent) => {
      const msg = e.data;
      if (msg.type === 'decoderReady') {
        this.wasmReady = true;
        for (const nalu of this.wasmPendingNalus) {
          this.postNaluToWasm(nalu);
        }
        this.wasmPendingNalus = [];
      } else if (msg.type === 'pictureReady') {
        if (this.wasmInFlight > 0) this.wasmInFlight--;
        if (this.yuvRenderer) {
          const yuv = new Uint8Array(msg.data);
          this.yuvRenderer.render(yuv, msg.width, msg.height);
          this.callbacks.onFrameRendered(msg.width, msg.height);
        }
      }
    };
    worker.onerror = (err) => {
      console.error('[tesdeck] WASM worker error:', err);
    };
    this.wasmWorker = worker;
  }

  private postNaluToWasm(nalu: Uint8Array): void {
    if (!this.wasmWorker) return;
    const copy = new Uint8Array(nalu.byteLength);
    copy.set(nalu);
    this.wasmWorker.postMessage(
      {
        type: 'decode',
        renderStateId: 1,
        data: copy.buffer,
        offset: 0,
        length: copy.byteLength,
      },
      [copy.buffer]
    );
  }

  public feed(packet: VideoPacket): void {
    if (packet.type === PACKET_CONFIG) {
      this.lastConfig = new Uint8Array(packet.payload);
      this.configuredWidth = packet.width;
      this.configuredHeight = packet.height;

      if (this.activeEngine === 'webcodecs') {
        this.configureWebCodecs(packet.width, packet.height, this.lastConfig);
      } else {
        const nalus = splitAnnexBNalus(this.lastConfig);
        for (const nalu of nalus) {
          if (this.wasmReady) {
            this.postNaluToWasm(nalu);
          } else {
            this.wasmPendingNalus.push(nalu);
          }
        }
      }
      return;
    }

    const isKey = packet.type === PACKET_KEYFRAME;

    if (this.activeEngine === 'webcodecs') {
      if (!this.videoDecoder || !this.webCodecsConfigured) {
        if (this.lastConfig) {
          this.configureWebCodecs(packet.width, packet.height, this.lastConfig);
        } else {
          return;
        }
      }
      if (
        packet.width !== this.configuredWidth ||
        packet.height !== this.configuredHeight
      ) {
        if (this.lastConfig) {
          this.configureWebCodecs(packet.width, packet.height, this.lastConfig);
        }
      }
      if (this.waitingForKeyframe && !isKey) {
        return;
      }
      // Hard latency guard: if decoder queue backs up (>2 frames), reset decoder to dump stale frames
      if (this.videoDecoder && this.videoDecoder.decodeQueueSize > (isKey ? 4 : 2)) {
        try {
          this.videoDecoder.reset();
          this.webCodecsConfigured = false;
          if (this.lastConfig) {
            this.configureWebCodecs(packet.width, packet.height, this.lastConfig);
          }
        } catch {
          // fall through
        }
        if (!isKey) {
          this.waitingForKeyframe = true;
          this.requestKeyframeThrottled();
          return;
        }
      }

      const data = isKey && this.lastConfig
        ? concatBytes(this.lastConfig, packet.payload)
        : packet.payload;

      try {
        this.videoDecoder!.decode(
          new EncodedVideoChunk({
            type: isKey ? 'key' : 'delta',
            timestamp: packet.ptsUs,
            data,
          })
        );
        if (isKey) {
          this.waitingForKeyframe = false;
        }
      } catch (err) {
        console.error('[tesdeck] VideoDecoder.decode error:', err);
        this.waitingForKeyframe = true;
        this.requestKeyframeThrottled();
      }
      return;
    }

    // WASM TinyH264 path with bounded in-flight frames (prevents unbounded queue growth!)
    if (this.waitingForKeyframe && !isKey) {
      return;
    }
    if (!isKey && this.wasmInFlight > 2) {
      this.waitingForKeyframe = true;
      this.requestKeyframeThrottled();
      return;
    }
    if (isKey) {
      this.waitingForKeyframe = false;
    }
    const nalus = splitAnnexBNalus(packet.payload);
    if (nalus.length > 0 && this.wasmReady) {
      this.wasmInFlight = Math.min(this.wasmInFlight + 1, 8);
    }
    for (const nalu of nalus) {
      if (this.wasmReady) {
        this.postNaluToWasm(nalu);
      } else {
        this.wasmPendingNalus.push(nalu);
      }
    }
  }

  public teardown(): void {
    if (this.rafId !== null) {
      window.cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
    if (this.pendingFrame) {
      try {
        this.pendingFrame.close();
      } catch {
        // ignore
      }
      this.pendingFrame = null;
    }
    if (this.videoDecoder) {
      try {
        this.videoDecoder.close();
      } catch {
        // ignore
      }
      this.videoDecoder = null;
      this.webCodecsConfigured = false;
    }
    if (this.wasmWorker) {
      try {
        this.wasmWorker.postMessage({ type: 'release', renderStateId: 1 });
        this.wasmWorker.terminate();
      } catch {
        // ignore
      }
      this.wasmWorker = null;
      this.wasmReady = false;
      this.wasmInFlight = 0;
      this.wasmPendingNalus = [];
    }
  }
}
