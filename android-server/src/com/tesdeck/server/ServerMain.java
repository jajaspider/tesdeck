package com.tesdeck.server;

import android.util.Base64;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * CLI & built-in Wireless ADB daemon entrypoint for the tesdeck Android VirtualDisplay server.
 *
 * When launched with a controlToken, also runs a lightweight loopback-only Standby Control Server
 * (127.0.0.1:18080 by default) so stopping the VirtualDisplay/MediaCodec engine puts the UID 2000
 * helper into 0%-CPU Standby. That allows Car Bluetooth Automation to resume streaming and toggle
 * Wi-Fi/Data/Hotspot completely offline (cellular LTE/5G, no Wi-Fi / no Wireless ADB needed).
 */
public final class ServerMain {
    public static final int DEFAULT_CONTROL_PORT = 18080;

    private static final Object ENGINE_LOCK = new Object();
    private static ZipFile apkZip;
    private static String currentApkPath = null;
    private static String launchedApkPath = "";
    private static TesdeckEngine engine;
    private static String activeControlToken = "";
    private static final CountDownLatch EXIT_LATCH = new CountDownLatch(1);

    public static void main(String[] args) {
        TesdeckEngine.Config config = new TesdeckEngine.Config();
        File webDir = new File("/data/local/tmp/tesdeck-web");
        String apkAssetsPath = null;
        int controlPort = DEFAULT_CONTROL_PORT;
        boolean startEngineImmediately = true;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--config-file": {
                    File cfgFile = new File(args[++i]);
                    try {
                        byte[] raw = readAllBytes(cfgFile);
                        // Immediately delete temp config so TLS material & control token do not linger on disk
                        cfgFile.delete();
                        JSONObject json = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                        applyJsonToConfig(json, config);
                        controlPort = json.optInt("controlPort", DEFAULT_CONTROL_PORT);
                        startEngineImmediately = json.optBoolean("startEngine", true);
                        String apk = json.optString("apkPath", "");
                        if (!apk.isEmpty()) {
                            apkAssetsPath = apk;
                            launchedApkPath = apk;
                        }
                    } catch (Throwable t) {
                        System.err.println("[tesdeck] Failed to load --config-file: " + t.getMessage());
                        System.exit(1);
                    }
                    break;
                }
                case "--port":
                    config.port = Integer.parseInt(args[++i]);
                    break;
                case "--tls-port":
                    config.tlsPort = Integer.parseInt(args[++i]);
                    break;
                case "--tls-p12": {
                    File p12File = new File(args[++i]);
                    try {
                        config.tlsPkcs12Bytes = readAllBytes(p12File);
                    } catch (Exception e) {
                        System.err.println("[tesdeck] Failed to read --tls-p12: " + e.getMessage());
                    }
                    break;
                }
                case "--tls-password":
                    config.tlsPassword = args[++i];
                    break;
                case "--width":
                    config.width = Integer.parseInt(args[++i]);
                    break;
                case "--height":
                    config.height = Integer.parseInt(args[++i]);
                    break;
                case "--dpi":
                    config.dpi = Integer.parseInt(args[++i]);
                    break;
                case "--fps":
                    config.fps = Integer.parseInt(args[++i]);
                    break;
                case "--bitrate":
                    config.bitrate = Integer.parseInt(args[++i]);
                    break;
                case "--mirror":
                    config.mirrorMode = true;
                    break;
                case "--decor":
                    config.showSystemDecorations = true;
                    break;
                case "--launch":
                    config.initialLaunchPackage = args[++i];
                    break;
                case "--web-dir":
                    webDir = new File(args[++i]);
                    break;
                case "--apk-assets":
                    apkAssetsPath = args[++i];
                    break;
                default:
                    break;
            }
        }

        final File defaultWebDir = webDir;
        activeControlToken = config.controlToken != null ? config.controlToken : "";

        LoopbackControlServer controlServer = null;
        try {
            engine = new TesdeckEngine();
            config.onShutdownCallback = () -> {
                if (activeControlToken.isEmpty()) {
                    EXIT_LATCH.countDown();
                } else {
                    synchronized (ENGINE_LOCK) {
                        engine.stop();
                    }
                    System.out.println("[tesdeck] Engine entered standby mode (UID 2000 helper alive)");
                }
            };

            if (!activeControlToken.isEmpty() && controlPort > 0) {
                controlServer = new LoopbackControlServer(controlPort, activeControlToken, defaultWebDir);
                controlServer.start();
            }

            final LoopbackControlServer controlRef = controlServer;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                System.out.println("[tesdeck] Shutting down...");
                if (controlRef != null) {
                    controlRef.stop();
                }
                synchronized (ENGINE_LOCK) {
                    if (engine != null) {
                        engine.stop();
                    }
                    closeApkZip();
                }
                EXIT_LATCH.countDown();
            }));

            if (startEngineImmediately) {
                startEngineWithAssets(config, apkAssetsPath, defaultWebDir);
            } else {
                System.out.println("[tesdeck] Started in standby mode on 127.0.0.1:" + controlPort);
            }

            EXIT_LATCH.await();
            if (controlServer != null) {
                controlServer.stop();
            }
            synchronized (ENGINE_LOCK) {
                if (engine != null) {
                    engine.stop();
                }
                closeApkZip();
            }
            System.exit(0);
        } catch (Throwable t) {
            System.err.println("[tesdeck] Fatal error:");
            t.printStackTrace(System.err);
            if (controlServer != null) {
                controlServer.stop();
            }
            synchronized (ENGINE_LOCK) {
                if (engine != null) {
                    engine.stop();
                }
                closeApkZip();
            }
            System.exit(1);
        }
    }

    private static void applyJsonToConfig(JSONObject json, TesdeckEngine.Config config) {
        config.port = json.optInt("port", config.port);
        config.tlsPort = json.optInt("tlsPort", 0);
        String certB64 = json.optString("tlsCertBase64", "");
        if (!certB64.isEmpty()) {
            config.tlsPkcs12Bytes = Base64.decode(certB64, Base64.DEFAULT);
            config.tlsPassword = json.optString("tlsPassword", "");
        } else {
            config.tlsPkcs12Bytes = null;
            config.tlsPassword = "";
        }
        config.width = json.optInt("width", config.width);
        config.height = json.optInt("height", config.height);
        config.dpi = json.optInt("dpi", config.dpi);
        config.fps = json.optInt("fps", config.fps);
        config.bitrate = json.optInt("bitrate", config.bitrate);
        config.mirrorMode = json.optBoolean("mirror", false);
        config.showSystemDecorations = json.optBoolean("decor", false);
        if (json.has("controlToken")) {
            config.controlToken = json.optString("controlToken", "");
        }
    }

    private static void startEngineWithAssets(
            TesdeckEngine.Config config,
            String apkAssetsPath,
            File defaultWebDir
    ) throws Exception {
        synchronized (ENGINE_LOCK) {
            if (apkAssetsPath != null && !apkAssetsPath.isEmpty()) {
                config.assetProvider = createApkAssetProvider(apkAssetsPath);
            } else if (currentApkPath != null && !currentApkPath.isEmpty()) {
                config.assetProvider = createApkAssetProvider(currentApkPath);
            } else {
                config.assetProvider = WebServer.fileAssetProvider(defaultWebDir);
            }
            engine.start(config);
        }
    }

    /**
     * Minimal loopback-only (127.0.0.1) HTTP control server authenticated with X-Tesdeck-Control.
     * Remains alive with near-zero resource usage when TesdeckEngine is stopped (Standby mode)
     * so offline Bluetooth car automation can resume streaming and toggle Wi-Fi/Data/Hotspot
     * without requiring Wi-Fi or Wireless ADB.
     */
    private static final class LoopbackControlServer {
        private final int controlPort;
        private final String token;
        private final File defaultWebDir;
        private final AtomicBoolean active = new AtomicBoolean(false);
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private ServerSocket serverSocket;

        LoopbackControlServer(int controlPort, String token, File defaultWebDir) {
            this.controlPort = controlPort;
            this.token = token;
            this.defaultWebDir = defaultWebDir;
        }

        void start() throws IOException {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress("127.0.0.1", controlPort), 32);
            active.set(true);
            pool.submit(() -> {
                System.out.println("[tesdeck] Standby control listening on 127.0.0.1:" + controlPort);
                while (active.get()) {
                    try {
                        Socket sock = serverSocket.accept();
                        sock.setSoTimeout(10_000);
                        pool.submit(() -> handle(sock));
                    } catch (IOException e) {
                        if (active.get()) {
                            System.err.println("[tesdeck] Control accept error: " + e.getMessage());
                        }
                    }
                }
            });
        }

        void stop() {
            active.set(false);
            if (serverSocket != null) {
                try {
                    serverSocket.close();
                } catch (IOException ignored) {
                }
            }
            pool.shutdownNow();
        }

        private void handle(Socket sock) {
            try (Socket s = sock) {
                if (s.getInetAddress() == null || !s.getInetAddress().isLoopbackAddress()) {
                    return;
                }
                BufferedInputStream in = new BufferedInputStream(s.getInputStream());
                OutputStream out = s.getOutputStream();

                String requestLine = readLine(in);
                if (requestLine == null || requestLine.isEmpty()) return;
                String[] parts = requestLine.split(" ");
                if (parts.length < 2) return;
                String method = parts[0];
                String rawPath = parts[1];

                Map<String, String> headers = new HashMap<>();
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        headers.put(
                                line.substring(0, colon).trim().toLowerCase(Locale.US),
                                line.substring(colon + 1).trim()
                        );
                    }
                }

                String suppliedToken = headers.getOrDefault("x-tesdeck-control", "");
                if (!token.equals(suppliedToken)) {
                    writeJson(out, 403, "{\"ok\":false,\"error\":\"forbidden\"}");
                    return;
                }

                int contentLength = 0;
                try {
                    contentLength = Integer.parseInt(headers.getOrDefault("content-length", "0"));
                } catch (NumberFormatException ignored) {
                }
                byte[] bodyBytes = new byte[0];
                if (contentLength > 0 && contentLength <= 2_000_000) {
                    bodyBytes = readExact(in, contentLength);
                }

                String path = rawPath;
                String query = "";
                int q = rawPath.indexOf('?');
                if (q >= 0) {
                    path = rawPath.substring(0, q);
                    query = rawPath.substring(q + 1);
                }

                if ("GET".equals(method) && "/api/status".equals(path)) {
                    JSONObject resp = new JSONObject();
                    resp.put("ok", true);
                    resp.put("standbyAlive", true);
                    resp.put("apkPath", launchedApkPath);
                    boolean engRunning = engine != null && engine.isRunning();
                    resp.put("engineRunning", engRunning);
                    if (engRunning) {
                        resp.put("info", engine.getServerInfo());
                    }
                    writeJson(out, 200, resp.toString());
                } else if ("POST".equals(method) && "/api/engine/start".equals(path)) {
                    try {
                        String bodyStr = new String(bodyBytes, StandardCharsets.UTF_8);
                        JSONObject json = bodyStr.isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
                        TesdeckEngine.Config cfg = new TesdeckEngine.Config();
                        applyJsonToConfig(json, cfg);
                        cfg.controlToken = activeControlToken;
                        cfg.onShutdownCallback = () -> {
                            synchronized (ENGINE_LOCK) {
                                engine.stop();
                            }
                            System.out.println("[tesdeck] Engine entered standby mode");
                        };
                        String apkPath = json.optString("apkPath", "");
                        startEngineWithAssets(cfg, apkPath, defaultWebDir);
                        JSONObject info = engine.getServerInfo();
                        writeJson(out, 200, info.toString());
                    } catch (Throwable t) {
                        JSONObject err = new JSONObject();
                        err.put("ok", false);
                        err.put("error", t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                        writeJson(out, 500, err.toString());
                    }
                } else if ("POST".equals(method) && "/api/engine/stop".equals(path)) {
                    synchronized (ENGINE_LOCK) {
                        if (engine != null) {
                            engine.stop();
                        }
                    }
                    System.out.println("[tesdeck] Engine stopped into standby mode via loopback control");
                    writeJson(out, 200, "{\"ok\":true,\"standby\":true}");
                } else if ("POST".equals(method) && "/api/device".equals(path)) {
                    Map<String, String> params = parseQuery(query);
                    JSONObject res = DeviceNetworkController.apply(
                            params.get("wifi"),
                            params.get("data"),
                            params.get("hotspot")
                    );
                    writeJson(out, 200, res.toString());
                } else if ("POST".equals(method) && "/api/kill".equals(path)) {
                    writeJson(out, 200, "{\"ok\":true,\"killing\":true}");
                    EXIT_LATCH.countDown();
                } else {
                    writeJson(out, 404, "{\"ok\":false,\"error\":\"not_found\"}");
                }
            } catch (Throwable ignored) {
            }
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
            int prev = -1;
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    byte[] arr = baos.toByteArray();
                    int len = (prev == '\r' && arr.length > 0) ? arr.length - 1 : arr.length;
                    return new String(arr, 0, len, StandardCharsets.UTF_8);
                }
                baos.write(b);
                prev = b;
            }
            if (baos.size() == 0) return null;
            return baos.toString(StandardCharsets.UTF_8.name());
        }

        private static byte[] readExact(InputStream in, int len) throws IOException {
            byte[] buf = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(buf, off, len - off);
                if (n < 0) break;
                off += n;
            }
            return buf;
        }

        private static Map<String, String> parseQuery(String query) {
            Map<String, String> out = new HashMap<>();
            if (query == null || query.isEmpty()) return out;
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    try {
                        String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                        String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                        out.put(k, v);
                    } catch (Throwable ignored) {
                    }
                }
            }
            return out;
        }

        private static void writeJson(OutputStream out, int code, String body) throws IOException {
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            String reason = code == 200 ? "OK" : (code == 403 ? "Forbidden" : (code == 404 ? "Not Found" : "Error"));
            String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "Content-Length: " + data.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.UTF_8));
            out.write(data);
            out.flush();
        }
    }

    private static byte[] readAllBytes(File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream baos = new ByteArrayOutputStream((int) Math.max(256, file.length()))) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        }
    }

    private static WebServer.StaticAssetProvider createApkAssetProvider(String apkPath) {
        if (apkZip != null && apkPath.equals(currentApkPath)) {
            final ZipFile zipRef = apkZip;
            return createZipProvider(zipRef);
        }
        closeApkZip();
        try {
            File file = new File(apkPath);
            if (file.isFile() && file.canRead()) {
                apkZip = new ZipFile(file);
                currentApkPath = apkPath;
                return createZipProvider(apkZip);
            }
        } catch (IOException e) {
            System.err.println("[tesdeck] Failed to open APK assets (" + apkPath + "): " + e.getMessage());
        }
        return null;
    }

    private static WebServer.StaticAssetProvider createZipProvider(final ZipFile zipRef) {
        return relativePath -> {
            try {
                ZipEntry entry = zipRef.getEntry("assets/web/" + relativePath);
                if (entry == null) return null;
                try (InputStream is = zipRef.getInputStream(entry)) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream((int) Math.max(4096, entry.getSize()));
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        baos.write(buf, 0, n);
                    }
                    return baos.toByteArray();
                }
            } catch (IOException e) {
                return null;
            }
        };
    }

    private static void closeApkZip() {
        if (apkZip != null) {
            try {
                apkZip.close();
            } catch (IOException ignored) {
            }
            apkZip = null;
            currentApkPath = null;
        }
    }
}
