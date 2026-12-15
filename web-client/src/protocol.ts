export const PACKET_CONFIG = 0x01;
export const PACKET_KEYFRAME = 0x02;
export const PACKET_DELTA = 0x03;

export interface VideoPacket {
  type: number;
  ptsUs: number;
  width: number;
  height: number;
  payload: Uint8Array;
}

export interface ServerInfo {
  model: string;
  manufacturer: string;
  android: string;
  sdk: number;
  displayId: number;
  virtualDisplayId: number;
  width: number;
  height: number;
  dpi: number;
  fps: number;
  bitrate: number;
  mirror: boolean;
  decor: boolean;
}

export interface LaunchableApp {
  package: string;
  label: string;
}

export interface RecentApp extends LaunchableApp {
  active: boolean;
}

export function parseVideoPacket(buffer: ArrayBuffer): VideoPacket | null {
  if (buffer.byteLength <= 13) return null;
  const view = new DataView(buffer);
  const type = view.getUint8(0);
  const ptsHi = view.getUint32(1, false);
  const ptsLo = view.getUint32(5, false);
  const ptsUs = ptsHi * 4294967296 + ptsLo;
  const width = view.getUint16(9, false);
  const height = view.getUint16(11, false);
  const payload = new Uint8Array(buffer, 13);
  return { type, ptsUs, width, height, payload };
}

/**
 * Splits an Annex-B H.264 byte buffer into individual NAL units (preserving start codes).
 */
export function splitAnnexBNalus(data: Uint8Array): Uint8Array[] {
  const starts: number[] = [];
  const len = data.length;
  let i = 0;
  while (i < len - 3) {
    if (data[i] === 0 && data[i + 1] === 0) {
      if (data[i + 2] === 1) {
        starts.push(i);
        i += 3;
        continue;
      }
      if (i < len - 3 && data[i + 2] === 0 && data[i + 3] === 1) {
        starts.push(i);
        i += 4;
        continue;
      }
    }
    i++;
  }
  if (starts.length === 0) {
    return len > 0 ? [data] : [];
  }
  const nalus: Uint8Array[] = [];
  for (let s = 0; s < starts.length; s++) {
    const start = starts[s];
    const end = s + 1 < starts.length ? starts[s + 1] : len;
    if (end > start) {
      nalus.push(data.subarray(start, end));
    }
  }
  return nalus;
}

/**
 * Extracts avc1.PPCCLL codec string from an Annex-B SPS NAL unit.
 */
export function extractAvcCodecString(annexBConfig: Uint8Array): string {
  const nalus = splitAnnexBNalus(annexBConfig);
  for (const nalu of nalus) {
    const scLen = nalu[2] === 1 ? 3 : 4;
    if (nalu.length < scLen + 4) continue;
    const nalType = nalu[scLen] & 0x1f;
    if (nalType === 7) {
      // SPS: [nalHeader, profile_idc, constraint_set_flags, level_idc]
      const profile = nalu[scLen + 1].toString(16).padStart(2, '0').toUpperCase();
      const compat = nalu[scLen + 2].toString(16).padStart(2, '0').toUpperCase();
      const level = nalu[scLen + 3].toString(16).padStart(2, '0').toUpperCase();
      return `avc1.${profile}${compat}${level}`;
    }
  }
  return 'avc1.42E01F';
}

export function concatBytes(a: Uint8Array, b: Uint8Array): Uint8Array {
  const out = new Uint8Array(a.length + b.length);
  out.set(a, 0);
  out.set(b, a.length);
  return out;
}
