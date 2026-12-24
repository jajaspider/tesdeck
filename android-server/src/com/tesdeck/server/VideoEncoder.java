package com.tesdeck.server;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hardware-accelerated H.264 encoder reading directly from a VirtualDisplay Surface.
 * Emits raw Annex-B NAL units framed with a compact 13-byte header for WebSocket delivery.
 */
public final class VideoEncoder {
    public static final byte PACKET_CONFIG = 0x01;
    public static final byte PACKET_KEYFRAME = 0x02;
    public static final byte PACKET_DELTA = 0x03;

    public interface FrameListener {
        void onFrame(byte packetType, long ptsUs, int width, int height, byte[] payload);
    }

    private final FrameListener listener;
    private MediaCodec codec;
    private Surface inputSurface;
    private Thread drainThread;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile byte[] lastConfigData;
    private volatile byte[] lastKeyframeData;
    private volatile long lastKeyframePtsUs;
    private volatile int width;
    private volatile int height;
    private volatile int fps;
    private volatile int bitrate;
    private volatile int dynamicBitrate;

    public VideoEncoder(FrameListener listener) {
        this.listener = listener;
    }

    public synchronized Surface start(int width, int height, int fps, int bitrate) throws IOException {
        stop();

        this.width = VirtualDisplayController.alignEven(width);
        this.height = VirtualDisplayController.alignEven(height);
        this.fps = Math.max(5, Math.min(60, fps));
        this.bitrate = Math.max(300_000, Math.min(20_000_000, bitrate));
        this.dynamicBitrate = this.bitrate;
        this.lastConfigData = null;
        this.lastKeyframeData = null;
        this.lastKeyframePtsUs = 0L;

        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);

        boolean configured = false;
        // First try Constrained Baseline + CBR (no B-frames, smooth bitrate without map-scroll bursts)
        try {
            MediaFormat fmt = createFormat(this.width, this.height, this.fps, this.bitrate, true, true);
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            configured = true;
        } catch (Throwable t) {
            System.err.println("[tesdeck] Baseline+CBR configure failed, retrying Baseline+VBR: " + t.getMessage());
            codec.reset();
        }

        if (!configured) {
            try {
                MediaFormat fmt = createFormat(this.width, this.height, this.fps, this.bitrate, true, false);
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                configured = true;
            } catch (Throwable t) {
                System.err.println("[tesdeck] Baseline+VBR configure failed, retrying default profile: " + t.getMessage());
                codec.reset();
            }
        }

        if (!configured) {
            MediaFormat fmt = createFormat(this.width, this.height, this.fps, this.bitrate, false, false);
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }

        inputSurface = codec.createInputSurface();
        codec.start();
        running.set(true);

        drainThread = new Thread(this::drainLoop, "tesdeck-encoder");
        drainThread.start();

        System.out.println("[tesdeck] VideoEncoder started: " + codec.getName()
                + " " + this.width + "x" + this.height
                + " @" + this.fps + "fps " + (this.bitrate / 1000) + "kbps");
        return inputSurface;
    }

    private static MediaFormat createFormat(int width, int height, int fps, int bitrate, boolean forceBaseline, boolean preferCbr) {
        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3);
        // Repeat static frame every 500ms (2fps idle) instead of 100ms (10fps) to cut heat & Wi-Fi traffic
        fmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000L);
        fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
        fmt.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                preferCbr
                        ? MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                        : MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        );
        try {
            fmt.setInteger(MediaFormat.KEY_LATENCY, 1);
        } catch (Throwable ignored) {
        }
        if (forceBaseline) {
            fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            int level = (width * height > 1920 * 1080)
                    ? MediaCodecInfo.CodecProfileLevel.AVCLevel51
                    : MediaCodecInfo.CodecProfileLevel.AVCLevel42;
            fmt.setInteger(MediaFormat.KEY_LEVEL, level);
        }
        return fmt;
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running.get()) {
            MediaCodec current = codec;
            if (current == null) {
                break;
            }
            try {
                int outIndex = current.dequeueOutputBuffer(info, 25_000L);
                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    continue;
                }
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    System.out.println("[tesdeck] Encoder output format: " + current.getOutputFormat());
                    continue;
                }
                if (outIndex < 0) {
                    continue;
                }

                try {
                    ByteBuffer buf = current.getOutputBuffer(outIndex);
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        byte[] data = new byte[info.size];
                        buf.get(data);

                        boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;

                        if (isConfig) {
                            lastConfigData = data;
                            listener.onFrame(PACKET_CONFIG, info.presentationTimeUs, width, height, data);
                        } else {
                            if (isKey) {
                                lastKeyframeData = data;
                                lastKeyframePtsUs = info.presentationTimeUs;
                            }
                            byte type = isKey ? PACKET_KEYFRAME : PACKET_DELTA;
                            listener.onFrame(type, info.presentationTimeUs, width, height, data);
                        }
                    }
                } finally {
                    current.releaseOutputBuffer(outIndex, false);
                }
            } catch (IllegalStateException e) {
                if (running.get()) {
                    System.err.println("[tesdeck] Encoder drain IllegalState: " + e.getMessage());
                }
                break;
            } catch (Throwable t) {
                if (running.get()) {
                    System.err.println("[tesdeck] Encoder drain error: " + t.getMessage());
                }
            }
        }
    }

    public void requestSyncFrame() {
        MediaCodec current = codec;
        if (current != null && running.get()) {
            try {
                Bundle params = new Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                current.setParameters(params);
            } catch (Throwable t) {
                System.err.println("[tesdeck] requestSyncFrame error: " + t.getMessage());
            }
        }
    }

    /**
     * Dynamically adjusts H.264 encoder bitrate in-flight without restarting the encoder
     * (WebRTC-style adaptive bitrate on top of low-latency WebSocket).
     */
    public void setDynamicBitrate(int newBitrate) {
        int clamped = Math.max(800_000, Math.min(this.bitrate, newBitrate));
        if (Math.abs(clamped - this.dynamicBitrate) < 150_000) {
            return;
        }
        MediaCodec current = codec;
        if (current != null && running.get()) {
            try {
                Bundle params = new Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped);
                current.setParameters(params);
                this.dynamicBitrate = clamped;
                System.out.println("[tesdeck] ABR bitrate -> " + (clamped / 1000) + "kbps");
            } catch (Throwable t) {
                System.err.println("[tesdeck] setDynamicBitrate error: " + t.getMessage());
            }
        }
    }

    public int getDynamicBitrate() {
        return dynamicBitrate;
    }

    public byte[] getLastConfigData() {
        return lastConfigData;
    }

    public byte[] getLastKeyframeData() {
        return lastKeyframeData;
    }

    public long getLastKeyframePtsUs() {
        return lastKeyframePtsUs;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public int getFps() {
        return fps;
    }

    public int getBitrate() {
        return bitrate;
    }

    public synchronized void stop() {
        running.set(false);
        if (drainThread != null) {
            drainThread.interrupt();
            try {
                drainThread.join(1000);
            } catch (InterruptedException ignored) {
            }
            drainThread = null;
        }
        if (codec != null) {
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
            codec = null;
        }
        if (inputSurface != null) {
            try {
                inputSurface.release();
            } catch (Throwable ignored) {
            }
            inputSurface = null;
        }
    }

    public static byte[] buildWirePacket(byte packetType, long ptsUs, int width, int height, byte[] payload) {
        byte[] out = new byte[13 + payload.length];
        out[0] = packetType;
        out[1] = (byte) ((ptsUs >>> 56) & 0xFF);
        out[2] = (byte) ((ptsUs >>> 48) & 0xFF);
        out[3] = (byte) ((ptsUs >>> 40) & 0xFF);
        out[4] = (byte) ((ptsUs >>> 32) & 0xFF);
        out[5] = (byte) ((ptsUs >>> 24) & 0xFF);
        out[6] = (byte) ((ptsUs >>> 16) & 0xFF);
        out[7] = (byte) ((ptsUs >>> 8) & 0xFF);
        out[8] = (byte) (ptsUs & 0xFF);
        out[9] = (byte) ((width >>> 8) & 0xFF);
        out[10] = (byte) (width & 0xFF);
        out[11] = (byte) ((height >>> 8) & 0xFF);
        out[12] = (byte) (height & 0xFF);
        System.arraycopy(payload, 0, out, 13, payload.length);
        return out;
    }
}
