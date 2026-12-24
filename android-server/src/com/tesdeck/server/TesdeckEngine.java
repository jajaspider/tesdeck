package com.tesdeck.server;

import android.os.Build;
import android.view.KeyEvent;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reusable core streaming engine shared by both:
 *  - Phase 1 CLI daemon (ServerMain via adb app_process)
 *  - Phase 2 Android APK (Shizuku UserService)
 */
public final class TesdeckEngine implements WebServer.ControlHandler {
    public static final class Config {
        public int port = 8080;
        public int tlsPort = 8443;
        public byte[] tlsPkcs12Bytes = null;
        public String tlsPassword = "";
        public int width = 1280;
        public int height = 800;
        public int dpi = 240;
        public int fps = 30;
        public int bitrate = 4_000_000;
        public boolean mirrorMode = false;
        public boolean showSystemDecorations = false;
        public String initialLaunchPackage = null;
        public WebServer.StaticAssetProvider assetProvider = null;
        public String controlToken = "";
        public Runnable onShutdownCallback = null;
    }

    private int port = 8080;
    private int width = 1280;
    private int height = 800;
    private int dpi = 240;
    private int fps = 30;
    private int bitrate = 4_000_000;
    private boolean mirrorMode = false;
    private boolean showSystemDecorations = false;

    private final VirtualDisplayController displayController = new VirtualDisplayController();
    private final InputController inputController;
    private final VideoEncoder encoder;
    private WebServer webServer;
    private ExecutorService controlExecutor;
    private ScheduledExecutorService keepAwakeExecutor;
    private final Object pipelineLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile long lastWakeMs = 0L;
    private volatile long lastCongestionMs = 0L;
    private volatile Runnable onShutdownCallback;

    public TesdeckEngine() {
        FakeContext.get();
        this.inputController = new InputController();
        this.encoder = new VideoEncoder((packetType, ptsUs, w, h, payload) -> {
            WebServer srv = webServer;
            if (srv == null || srv.getClientCount() == 0) {
                return;
            }
            byte[] wire = VideoEncoder.buildWirePacket(packetType, ptsUs, w, h, payload);
            boolean important = (packetType == VideoEncoder.PACKET_CONFIG || packetType == VideoEncoder.PACKET_KEYFRAME);
            srv.broadcastBinary(wire, important);
        });
    }

    public synchronized void start(Config cfg) throws Exception {
        stop();

        try {
            this.port = cfg.port;
            this.onShutdownCallback = cfg.onShutdownCallback;
            controlExecutor = Executors.newSingleThreadExecutor();
            keepAwakeExecutor = Executors.newSingleThreadScheduledExecutor();

            startPipeline(cfg.width, cfg.height, cfg.dpi, cfg.fps, cfg.bitrate, cfg.mirrorMode, cfg.showSystemDecorations);

            WebServer.TlsConfig tlsCfg = null;
            if (cfg.tlsPkcs12Bytes != null && cfg.tlsPkcs12Bytes.length > 0 && cfg.tlsPort > 0) {
                tlsCfg = new WebServer.TlsConfig(cfg.tlsPort, cfg.tlsPkcs12Bytes, cfg.tlsPassword);
            }
            webServer = new WebServer(this.port, cfg.assetProvider, this, tlsCfg, cfg.controlToken);
            webServer.start();
            running.set(true);
        } catch (Throwable t) {
            stop();
            if (t instanceof Exception) {
                throw (Exception) t;
            }
            throw new RuntimeException(t);
        }

        keepAwakeExecutor.scheduleAtFixedRate(() -> {
            try {
                WebServer srv = webServer;
                if (running.get() && srv != null && srv.getClientCount() > 0) {
                    if (!mirrorMode) {
                        ensureDisplayAwake(true);
                    }
                    // Smoothly recover ABR bitrate toward target after 10s without congestion
                    long sinceCongestion = System.currentTimeMillis() - lastCongestionMs;
                    int curBr = encoder.getDynamicBitrate();
                    int targetBr = encoder.getBitrate();
                    if (sinceCongestion > 10_000L && curBr < targetBr) {
                        int stepped = Math.min(targetBr, (int) (curBr * 1.25f));
                        encoder.setDynamicBitrate(stepped);
                    }
                }
            } catch (Throwable ignored) {
            }
        }, 5, 5, TimeUnit.SECONDS);

        if (!mirrorMode) {
            final String launchPkg = cfg.initialLaunchPackage;
            controlExecutor.submit(() -> {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ignored) {
                }
                if (!running.get()) return;
                if (launchPkg != null && !launchPkg.isEmpty()) {
                    inputController.launchApp(launchPkg, displayController.getDisplayId());
                } else {
                    inputController.launchSecondaryHome(displayController.getDisplayId());
                }
            });
        }

        System.out.println("[tesdeck] Engine ready. Model=" + Build.MODEL
                + " Android=" + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
    }

    public synchronized void stop() {
        running.set(false);
        if (webServer != null) {
            webServer.stop();
            webServer = null;
        }
        synchronized (pipelineLock) {
            displayController.release();
            encoder.stop();
        }
        if (controlExecutor != null) {
            controlExecutor.shutdownNow();
            controlExecutor = null;
        }
        if (keepAwakeExecutor != null) {
            keepAwakeExecutor.shutdownNow();
            keepAwakeExecutor = null;
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    private void startPipeline(
            int w, int h, int d, int targetFps, int targetBitrate,
            boolean mirror, boolean decor
    ) throws Exception {
        synchronized (pipelineLock) {
            this.width = VirtualDisplayController.alignEven(w);
            this.height = VirtualDisplayController.alignEven(h);
            this.dpi = Math.max(120, Math.min(480, d));
            this.fps = Math.max(5, Math.min(60, targetFps));
            this.bitrate = Math.max(300_000, Math.min(20_000_000, targetBitrate));
            this.mirrorMode = mirror;
            this.showSystemDecorations = decor;

            displayController.release();
            encoder.stop();

            Surface surface = encoder.start(this.width, this.height, this.fps, this.bitrate);
            displayController.create(this.width, this.height, this.dpi, this.fps, this.mirrorMode, this.showSystemDecorations, surface);
            if (!this.mirrorMode) {
                inputController.wakeDisplay(displayController.getDisplayId());
                lastWakeMs = System.currentTimeMillis();
            }
        }
    }

    private void reconfigureEncoderOnly(int w, int h, int d, int targetFps, int targetBitrate) throws Exception {
        synchronized (pipelineLock) {
            this.width = VirtualDisplayController.alignEven(w);
            this.height = VirtualDisplayController.alignEven(h);
            this.dpi = Math.max(120, Math.min(480, d));
            this.fps = Math.max(5, Math.min(60, targetFps));
            this.bitrate = Math.max(300_000, Math.min(20_000_000, targetBitrate));

            displayController.setSurface(null);
            encoder.stop();
            Surface surface = encoder.start(this.width, this.height, this.fps, this.bitrate);
            displayController.resize(this.width, this.height, this.dpi);
            displayController.setSurface(surface);
        }
    }

    private void ensureDisplayAwake(boolean force) {
        if (mirrorMode) return;
        long now = System.currentTimeMillis();
        if (force || now - lastWakeMs > 10_000L) {
            lastWakeMs = now;
            inputController.wakeDisplay(displayController.getDisplayId());
        }
    }

    @Override
    public void onClientConnected(WebServer.WsClient client) {
        try {
            inputController.resetPointers(displayController.getDisplayId());
            ensureDisplayAwake(true);
            JSONObject hello = new JSONObject();
            hello.put("type", "info");
            hello.put("data", getServerInfo());
            client.enqueueText(hello.toString());

            sendCachedInitialFrames(client);
            encoder.requestSyncFrame();
        } catch (Throwable t) {
            System.err.println("[tesdeck] onClientConnected error: " + t.getMessage());
        }
    }

    private void sendCachedInitialFrames(WebServer.WsClient client) {
        byte[] cfg = encoder.getLastConfigData();
        if (cfg != null) {
            byte[] wire = VideoEncoder.buildWirePacket(
                    VideoEncoder.PACKET_CONFIG, 0L, encoder.getWidth(), encoder.getHeight(), cfg
            );
            client.enqueueBinary(wire, true);
        }
        byte[] key = encoder.getLastKeyframeData();
        if (key != null) {
            byte[] wire = VideoEncoder.buildWirePacket(
                    VideoEncoder.PACKET_KEYFRAME, encoder.getLastKeyframePtsUs(),
                    encoder.getWidth(), encoder.getHeight(), key
            );
            client.enqueueBinary(wire, true);
        }
    }

    @Override
    public void onTextMessage(WebServer.WsClient client, String text) {
        ExecutorService exec = controlExecutor;
        if (exec == null || exec.isShutdown()) return;

        try {
            ensureDisplayAwake(false);
            JSONObject msg = new JSONObject(text);
            String type = msg.optString("type", "");
            switch (type) {
                case "touch": {
                    String action = msg.optString("action", "");
                    int id = msg.optInt("id", 0);
                    float x = (float) msg.optDouble("x", 0.0);
                    float y = (float) msg.optDouble("y", 0.0);
                    inputController.handleTouch(
                            displayController.getDisplayId(),
                            displayController.getWidth(),
                            displayController.getHeight(),
                            action, id, x, y
                    );
                    break;
                }
                case "scroll": {
                    float x = (float) msg.optDouble("x", 0.5);
                    float y = (float) msg.optDouble("y", 0.5);
                    float v = (float) msg.optDouble("v", 0.0);
                    float h = (float) msg.optDouble("h", 0.0);
                    inputController.handleScroll(
                            displayController.getDisplayId(),
                            displayController.getWidth(),
                            displayController.getHeight(),
                            x, y, v, h
                    );
                    break;
                }
                case "key": {
                    int code = msg.optInt("code", 0);
                    int meta = msg.optInt("meta", 0);
                    if (code == KeyEvent.KEYCODE_HOME && !displayController.isMirrorMode()) {
                        exec.submit(() -> {
                            boolean ok = inputController.launchSecondaryHome(displayController.getDisplayId());
                            if (!ok) {
                                inputController.injectKey(displayController.getDisplayId(), code, meta);
                            }
                            encoder.requestSyncFrame();
                        });
                    } else if (code > 0) {
                        inputController.injectKey(displayController.getDisplayId(), code, meta);
                    }
                    break;
                }
                case "text": {
                    String value = msg.optString("text", "");
                    boolean submit = msg.optBoolean("submit", false);
                    exec.submit(() -> {
                        String status = inputController.injectText(displayController.getDisplayId(), value, submit);
                        encoder.requestSyncFrame();
                        try {
                            JSONObject res = new JSONObject();
                            res.put("type", "text_result");
                            res.put("ok", "ok".equals(status));
                            res.put("status", status);
                            client.enqueueText(res.toString());
                        } catch (Throwable ignored) {
                        }
                    });
                    break;
                }
                case "keyframe": {
                    sendCachedInitialFrames(client);
                    encoder.requestSyncFrame();
                    break;
                }
                case "ping": {
                    JSONObject pong = new JSONObject();
                    pong.put("type", "pong");
                    pong.put("ts", msg.optLong("ts", 0L));
                    client.enqueueText(pong.toString());
                    break;
                }
                case "launch": {
                    String pkg = msg.optString("package", "");
                    exec.submit(() -> {
                        boolean ok = inputController.launchApp(pkg, displayController.getDisplayId());
                        encoder.requestSyncFrame();
                        try {
                            JSONObject res = new JSONObject();
                            res.put("type", "launch_result");
                            res.put("package", pkg);
                            res.put("ok", ok);
                            client.enqueueText(res.toString());
                        } catch (Throwable ignored) {
                        }
                    });
                    break;
                }
                case "list_apps": {
                    exec.submit(() -> {
                        try {
                            JSONArray apps = inputController.listLaunchableApps();
                            JSONObject res = new JSONObject();
                            res.put("type", "apps");
                            res.put("apps", apps);
                            client.enqueueText(res.toString());
                        } catch (Throwable ignored) {
                        }
                    });
                    break;
                }
                case "list_recents": {
                    exec.submit(() -> {
                        try {
                            JSONArray recents = inputController.listRecentApps(displayController.getDisplayId());
                            JSONObject res = new JSONObject();
                            res.put("type", "recents");
                            res.put("apps", recents);
                            client.enqueueText(res.toString());
                        } catch (Throwable ignored) {
                        }
                    });
                    break;
                }
                case "close_app": {
                    String pkg = msg.optString("package", "");
                    exec.submit(() -> {
                        inputController.forceStopApp(pkg);
                        try {
                            JSONArray recents = inputController.listRecentApps(displayController.getDisplayId());
                            JSONObject res = new JSONObject();
                            res.put("type", "recents");
                            res.put("apps", recents);
                            client.enqueueText(res.toString());
                        } catch (Throwable ignored) {
                        }
                        encoder.requestSyncFrame();
                    });
                    break;
                }
                case "resize": {
                    int w = msg.optInt("width", width);
                    int h = msg.optInt("height", height);
                    int d = msg.optInt("dpi", dpi);
                    int newFps = msg.optInt("fps", fps);
                    int newBitrate = msg.optInt("bitrate", bitrate);
                    exec.submit(() -> {
                        try {
                            reconfigureEncoderOnly(w, h, d, newFps, newBitrate);
                            broadcastInfo();
                        } catch (Throwable t) {
                            System.err.println("[tesdeck] resize error: " + t.getMessage());
                        }
                    });
                    break;
                }
                case "mode": {
                    boolean newMirror = msg.optBoolean("mirror", mirrorMode);
                    boolean newDecor = msg.optBoolean("decor", showSystemDecorations);
                    int w = msg.optInt("width", width);
                    int h = msg.optInt("height", height);
                    int d = msg.optInt("dpi", dpi);
                    exec.submit(() -> {
                        try {
                            startPipeline(w, h, d, fps, bitrate, newMirror, newDecor);
                            broadcastInfo();
                        } catch (Throwable t) {
                            System.err.println("[tesdeck] mode switch error: " + t.getMessage());
                        }
                    });
                    break;
                }
                default:
                    break;
            }
        } catch (Throwable t) {
            System.err.println("[tesdeck] Control message error: " + t.getMessage());
        }
    }

    private void broadcastInfo() {
        WebServer srv = webServer;
        if (srv == null) return;
        try {
            JSONObject info = new JSONObject();
            info.put("type", "info");
            info.put("data", getServerInfo());
            srv.broadcastText(info.toString());
            encoder.requestSyncFrame();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onClientCongestion(WebServer.WsClient client, long writeDurationMs) {
        long now = System.currentTimeMillis();
        lastCongestionMs = now;
        int curBr = encoder.getDynamicBitrate();
        int reduced = Math.max(1_000_000, (int) (curBr * 0.72f));
        if (reduced < curBr) {
            encoder.setDynamicBitrate(reduced);
        }
        encoder.requestSyncFrame();
    }

    @Override
    public JSONObject getServerInfo() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("running", running.get());
            obj.put("port", port);
            obj.put("tlsActive", webServer != null && webServer.isTlsActive());
            obj.put("tlsPort", webServer != null ? webServer.getTlsPort() : 0);
            obj.put("clients", webServer != null ? webServer.getClientCount() : 0);
            obj.put("model", Build.MODEL);
            obj.put("manufacturer", Build.MANUFACTURER);
            obj.put("android", Build.VERSION.RELEASE);
            obj.put("sdk", Build.VERSION.SDK_INT);
            obj.put("displayId", displayController.getDisplayId());
            obj.put("virtualDisplayId", displayController.getVirtualDisplayId());
            obj.put("width", displayController.getWidth());
            obj.put("height", displayController.getHeight());
            obj.put("dpi", displayController.getDpi());
            obj.put("fps", encoder.getFps());
            obj.put("bitrate", encoder.getBitrate());
            obj.put("mirror", displayController.isMirrorMode());
            obj.put("decor", displayController.isShowSystemDecorations());
        } catch (Throwable ignored) {
        }
        return obj;
    }

    @Override
    public byte[] getAppIconPng(String packageName) {
        return inputController.getAppIconPng(packageName);
    }

    @Override
    public void onShutdownRequested() {
        System.out.println("[tesdeck] Loopback shutdown requested");
        stop();
        Runnable cb = onShutdownCallback;
        if (cb != null) {
            cb.run();
        }
    }

    @Override
    public JSONObject onDeviceControlRequested(String wifi, String data, String hotspot) {
        System.out.println("[tesdeck] Loopback device control: wifi=" + wifi + " data=" + data + " hotspot=" + hotspot);
        return DeviceNetworkController.apply(wifi, data, hotspot);
    }
}
