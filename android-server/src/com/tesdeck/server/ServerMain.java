package com.tesdeck.server;

import android.os.Build;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Entrypoint for the tesdeck Android VirtualDisplay streaming daemon.
 *
 * Launch on device via ADB:
 *   adb shell CLASSPATH=/data/local/tmp/tesdeck-server.dex \
 *       app_process / com.tesdeck.server.ServerMain --port 8080 --width 1280 --height 800 --dpi 240
 */
public final class ServerMain implements WebServer.ControlHandler {
    private int port = 8080;
    private int width = 1280;
    private int height = 800;
    private int dpi = 240;
    private int fps = 30;
    private int bitrate = 4_000_000;
    private boolean mirrorMode = false;
    private boolean showSystemDecorations = false;
    private String initialLaunchPackage = null;
    private File webDir = new File("/data/local/tmp/tesdeck-web");

    private final VirtualDisplayController displayController = new VirtualDisplayController();
    private final InputController inputController;
    private final VideoEncoder encoder;
    private WebServer webServer;
    private final ExecutorService controlExecutor = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService keepAwakeExecutor = Executors.newSingleThreadScheduledExecutor();
    private final Object pipelineLock = new Object();
    private volatile long lastWakeMs = 0L;

    private ServerMain() {
        FakeContext.get();
        this.inputController = new InputController();
        this.encoder = new VideoEncoder((packetType, ptsUs, w, h, payload) -> {
            if (webServer == null || webServer.getClientCount() == 0) {
                return;
            }
            byte[] wire = VideoEncoder.buildWirePacket(packetType, ptsUs, w, h, payload);
            boolean important = (packetType == VideoEncoder.PACKET_CONFIG || packetType == VideoEncoder.PACKET_KEYFRAME);
            webServer.broadcastBinary(wire, important);
        });
    }

    public static void main(String[] args) {
        ServerMain app = new ServerMain();
        app.parseArgs(args);
        try {
            app.run();
        } catch (Throwable t) {
            System.err.println("[tesdeck] Fatal error:");
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private void parseArgs(String[] args) {
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port":
                    port = Integer.parseInt(args[++i]);
                    break;
                case "--width":
                    width = Integer.parseInt(args[++i]);
                    break;
                case "--height":
                    height = Integer.parseInt(args[++i]);
                    break;
                case "--dpi":
                    dpi = Integer.parseInt(args[++i]);
                    break;
                case "--fps":
                    fps = Integer.parseInt(args[++i]);
                    break;
                case "--bitrate":
                    bitrate = Integer.parseInt(args[++i]);
                    break;
                case "--mirror":
                    mirrorMode = true;
                    break;
                case "--decor":
                    showSystemDecorations = true;
                    break;
                case "--launch":
                    initialLaunchPackage = args[++i];
                    break;
                case "--web-dir":
                    webDir = new File(args[++i]);
                    break;
                default:
                    break;
            }
        }
    }

    private void run() throws Exception {
        CountDownLatch shutdownLatch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("[tesdeck] Shutting down...");
            shutdown();
            shutdownLatch.countDown();
        }));

        startPipeline(width, height, dpi, fps, bitrate, mirrorMode, showSystemDecorations);

        webServer = new WebServer(port, webDir, this);
        webServer.start();

        // Keep VirtualDisplay awake independently while a client is connected
        keepAwakeExecutor.scheduleAtFixedRate(() -> {
            try {
                if (!mirrorMode && webServer != null && webServer.getClientCount() > 0) {
                    ensureDisplayAwake(true);
                }
            } catch (Throwable ignored) {
            }
        }, 15, 15, TimeUnit.SECONDS);

        if (!mirrorMode) {
            controlExecutor.submit(() -> {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ignored) {
                }
                if (initialLaunchPackage != null && !initialLaunchPackage.isEmpty()) {
                    inputController.launchApp(initialLaunchPackage, displayController.getDisplayId());
                } else {
                    inputController.launchSecondaryHome(displayController.getDisplayId());
                }
            });
        }

        System.out.println("[tesdeck] Ready. Model=" + Build.MODEL
                + " Android=" + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        shutdownLatch.await();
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

    private void ensureDisplayAwake(boolean force) {
        if (mirrorMode) return;
        long now = System.currentTimeMillis();
        if (force || now - lastWakeMs > 10_000L) {
            lastWakeMs = now;
            inputController.wakeDisplay(displayController.getDisplayId());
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

    private void shutdown() {
        if (webServer != null) {
            webServer.stop();
        }
        synchronized (pipelineLock) {
            displayController.release();
            encoder.stop();
        }
        controlExecutor.shutdownNow();
        keepAwakeExecutor.shutdownNow();
    }

    @Override
    public void onClientConnected(WebServer.WsClient client) {
        try {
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
                    if (code == android.view.KeyEvent.KEYCODE_HOME && !displayController.isMirrorMode()) {
                        controlExecutor.submit(() -> {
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
                    controlExecutor.submit(() -> {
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
                    controlExecutor.submit(() -> {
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
                    controlExecutor.submit(() -> {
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
                    controlExecutor.submit(() -> {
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
                    controlExecutor.submit(() -> {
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
                    controlExecutor.submit(() -> {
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
                    controlExecutor.submit(() -> {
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
        if (webServer == null) return;
        try {
            JSONObject info = new JSONObject();
            info.put("type", "info");
            info.put("data", getServerInfo());
            webServer.broadcastText(info.toString());
            encoder.requestSyncFrame();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public JSONObject getServerInfo() {
        JSONObject obj = new JSONObject();
        try {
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
}
