package com.tesdeck.server;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;

/**
 * Lightweight zero-dependency HTTP + RFC 6455 WebSocket server embedded in the Android daemon.
 * Uses per-client bounded send queues that drop stale delta frames under backpressure
 * so glass-to-glass latency never accumulates.
 */
public final class WebServer {
    private static final String WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    public interface StaticAssetProvider {
        byte[] readAsset(String relativePath);
    }

    public interface ControlHandler {
        void onClientConnected(WsClient client);
        void onTextMessage(WsClient client, String text);
        JSONObject getServerInfo();
        byte[] getAppIconPng(String packageName);
        default void onShutdownRequested() {}
        default void onClientCongestion(WsClient client, long writeDurationMs) {}
        default JSONObject onDeviceControlRequested(String wifi, String data, String hotspot) {
            return new JSONObject();
        }
    }

    public static final class TlsConfig {
        public final int port;
        public final byte[] pkcs12Bytes;
        public final String password;

        public TlsConfig(int port, byte[] pkcs12Bytes, String password) {
            this.port = port;
            this.pkcs12Bytes = pkcs12Bytes;
            this.password = password != null ? password : "";
        }
    }

    private final int port;
    private final StaticAssetProvider assetProvider;
    private final ControlHandler handler;
    private final TlsConfig tlsConfig;
    private final String controlToken;

    private ServerSocket serverSocket;
    private SSLServerSocket tlsServerSocket;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean tlsActive = false;
    private final Set<WsClient> clients = new CopyOnWriteArraySet<>();
    private final ExecutorService executor = Executors.newCachedThreadPool();

    public WebServer(int port, File webRoot, ControlHandler handler) {
        this(port, fileAssetProvider(webRoot), handler, null, "");
    }

    public WebServer(int port, StaticAssetProvider assetProvider, ControlHandler handler) {
        this(port, assetProvider, handler, null, "");
    }

    public WebServer(int port, StaticAssetProvider assetProvider, ControlHandler handler, TlsConfig tlsConfig) {
        this(port, assetProvider, handler, tlsConfig, "");
    }

    public WebServer(int port, StaticAssetProvider assetProvider, ControlHandler handler, TlsConfig tlsConfig, String controlToken) {
        this.port = port;
        this.assetProvider = assetProvider;
        this.handler = handler;
        this.tlsConfig = tlsConfig;
        this.controlToken = controlToken != null ? controlToken : "";
    }

    public static StaticAssetProvider fileAssetProvider(File webRoot) {
        if (webRoot == null || !webRoot.isDirectory()) {
            return null;
        }
        return relativePath -> {
            File target = new File(webRoot, relativePath);
            if (!target.isFile()) {
                return null;
            }
            try {
                return readFileBytes(target);
            } catch (IOException e) {
                return null;
            }
        };
    }

    public static StaticAssetProvider classpathAssetProvider(ClassLoader loader, String prefix) {
        final String base = prefix.endsWith("/") ? prefix : (prefix + "/");
        return relativePath -> {
            try (InputStream is = loader.getResourceAsStream(base + relativePath)) {
                if (is == null) return null;
                ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                    baos.write(buf, 0, n);
                }
                return baos.toByteArray();
            } catch (IOException e) {
                return null;
            }
        };
    }

    public void start() throws IOException {
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress("0.0.0.0", port), 256);
        running.set(true);

        executor.submit(() -> {
            System.out.println("[tesdeck] HTTP/WS server listening on 0.0.0.0:" + port);
            while (running.get()) {
                try {
                    Socket sock = serverSocket.accept();
                    sock.setTcpNoDelay(true);
                    try {
                        // Cap kernel TCP send buffer to avoid multi-second video queue bloat on Wi-Fi hiccups
                        sock.setSendBufferSize(65536);
                    } catch (Throwable ignored) {
                    }
                    executor.submit(() -> handleConnection(sock));
                } catch (IOException e) {
                    if (running.get()) {
                        System.err.println("[tesdeck] Accept error: " + e.getMessage());
                    }
                }
            }
        });

        if (tlsConfig != null && tlsConfig.pkcs12Bytes != null && tlsConfig.pkcs12Bytes.length > 0 && tlsConfig.port > 0) {
            startTlsListener(tlsConfig);
        }
    }

    private void startTlsListener(TlsConfig cfg) throws IOException {
        try {
            char[] pass = cfg.password.toCharArray();
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (ByteArrayInputStream bais = new ByteArrayInputStream(cfg.pkcs12Bytes)) {
                ks.load(bais, pass);
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, pass);

            SSLContext sslCtx = SSLContext.getInstance("TLS");
            sslCtx.init(kmf.getKeyManagers(), null, null);
            SSLServerSocketFactory ssf = sslCtx.getServerSocketFactory();

            SSLServerSocket sslSock = (SSLServerSocket) ssf.createServerSocket();
            sslSock.setReuseAddress(true);
            sslSock.bind(new InetSocketAddress("0.0.0.0", cfg.port), 256);
            tlsServerSocket = sslSock;
            tlsActive = true;

            executor.submit(() -> {
                System.out.println("[tesdeck] HTTPS/WSS TLS server listening on 0.0.0.0:" + cfg.port);
                while (running.get()) {
                    try {
                        Socket sock = sslSock.accept();
                        sock.setTcpNoDelay(true);
                        try {
                            sock.setSendBufferSize(65536);
                        } catch (Throwable ignored) {
                        }
                        executor.submit(() -> handleConnection(sock));
                    } catch (IOException e) {
                        if (running.get()) {
                            System.err.println("[tesdeck] TLS accept error: " + e.getMessage());
                        }
                    }
                }
            });
        } catch (Exception e) {
            tlsActive = false;
            throw new IOException("Failed to start HTTPS/WSS TLS listener: " + e.getMessage(), e);
        }
    }

    public boolean isTlsActive() {
        return tlsActive;
    }

    public int getTlsPort() {
        return (tlsActive && tlsConfig != null) ? tlsConfig.port : 0;
    }

    public void stop() {
        running.set(false);
        tlsActive = false;
        for (WsClient client : clients) {
            client.close();
        }
        clients.clear();
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }
        if (tlsServerSocket != null) {
            try {
                tlsServerSocket.close();
            } catch (IOException ignored) {
            }
            tlsServerSocket = null;
        }
        executor.shutdownNow();
    }

    public void broadcastBinary(byte[] payload, boolean important) {
        for (WsClient client : clients) {
            client.enqueueBinary(payload, important);
        }
    }

    public void broadcastText(String text) {
        for (WsClient client : clients) {
            client.enqueueText(text);
        }
    }

    public int getClientCount() {
        return clients.size();
    }

    private void handleConnection(Socket socket) {
        try {
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) {
                socket.close();
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                socket.close();
                return;
            }
            String method = parts[0];
            String rawPath = parts[1];
            int qIdx = rawPath.indexOf('?');
            String path = (qIdx >= 0) ? rawPath.substring(0, qIdx) : rawPath;
            String query = (qIdx >= 0) ? rawPath.substring(qIdx + 1) : "";

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                    String v = line.substring(colon + 1).trim();
                    headers.put(k, v);
                }
            }

            if ("websocket".equalsIgnoreCase(headers.get("upgrade")) && headers.containsKey("sec-websocket-key")) {
                handleWebSocket(socket, in, out, headers.get("sec-websocket-key"));
                return;
            }

            if ("OPTIONS".equalsIgnoreCase(method)) {
                sendHttp(out, 204, "No Content", "text/plain", new byte[0]);
                socket.close();
                return;
            }

            if ("/api/info".equals(path)) {
                byte[] body = handler.getServerInfo().toString().getBytes(StandardCharsets.UTF_8);
                sendHttp(out, 200, "OK", "application/json; charset=utf-8", body, "no-cache");
                socket.close();
                return;
            }

            if ("POST".equalsIgnoreCase(method) && "/api/shutdown".equals(path)) {
                if (isAuthorizedLoopback(socket, headers)) {
                    byte[] okBody = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                    sendHttp(out, 200, "OK", "application/json; charset=utf-8", okBody, "no-cache");
                    socket.close();
                    executor.submit(handler::onShutdownRequested);
                } else {
                    sendHttp(out, 403, "Forbidden", "text/plain", new byte[0], "no-cache");
                    socket.close();
                }
                return;
            }

            if ("POST".equalsIgnoreCase(method) && "/api/device".equals(path)) {
                if (isAuthorizedLoopback(socket, headers)) {
                    String wifi = getQueryParam(query, "wifi");
                    String data = getQueryParam(query, "data");
                    String hotspot = getQueryParam(query, "hotspot");
                    JSONObject result = handler.onDeviceControlRequested(wifi, data, hotspot);
                    byte[] body = result.toString().getBytes(StandardCharsets.UTF_8);
                    sendHttp(out, 200, "OK", "application/json; charset=utf-8", body, "no-cache");
                } else {
                    sendHttp(out, 403, "Forbidden", "text/plain", new byte[0], "no-cache");
                }
                socket.close();
                return;
            }

            if ("/api/icon".equals(path)) {
                String pkg = getQueryParam(query, "pkg");
                byte[] png = handler.getAppIconPng(pkg);
                if (png != null && png.length > 0) {
                    sendHttp(out, 200, "OK", "image/png", png, "public, max-age=86400");
                } else {
                    sendHttp(out, 404, "Not Found", "text/plain", new byte[0], "no-cache");
                }
                socket.close();
                return;
            }

            serveStatic(out, path);
            socket.close();
        } catch (Throwable t) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private boolean isAuthorizedLoopback(Socket socket, Map<String, String> headers) {
        String hdrToken = headers.get("x-tesdeck-control");
        boolean isLoopback = socket.getInetAddress() != null && socket.getInetAddress().isLoopbackAddress();
        return isLoopback && !controlToken.isEmpty() && hdrToken != null
                && MessageDigest.isEqual(
                        controlToken.getBytes(StandardCharsets.UTF_8),
                        hdrToken.getBytes(StandardCharsets.UTF_8)
                );
    }

    private void handleWebSocket(Socket socket, InputStream in, OutputStream out, String wsKey) throws Exception {
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] digest = sha1.digest((wsKey + WS_MAGIC_GUID).getBytes(StandardCharsets.US_ASCII));
        String accept = Base64.getEncoder().encodeToString(digest);

        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        WsClient client = new WsClient(socket, out, handler);
        clients.add(client);
        executor.submit(client::writeLoop);
        System.out.println("[tesdeck] WebSocket client connected (total=" + clients.size() + ")");
        handler.onClientConnected(client);

        try {
            DataInputStream dis = new DataInputStream(in);
            while (client.isOpen() && running.get()) {
                int b0 = dis.read();
                if (b0 < 0) break;
                int b1 = dis.read();
                if (b1 < 0) break;

                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = dis.readUnsignedShort();
                } else if (len == 127) {
                    len = dis.readLong();
                }
                if (len > 4 * 1024 * 1024) {
                    break;
                }
                byte[] maskKey = new byte[4];
                if (masked) {
                    dis.readFully(maskKey);
                }
                byte[] payload = new byte[(int) len];
                dis.readFully(payload);
                if (masked) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] ^= maskKey[i & 3];
                    }
                }

                if (opcode == 0x08) { // Close
                    break;
                } else if (opcode == 0x09) { // Ping -> Pong
                    client.enqueueRaw(0x0A, payload, true);
                } else if (opcode == 0x01) { // Text
                    String text = new String(payload, StandardCharsets.UTF_8);
                    handler.onTextMessage(client, text);
                }
            }
        } catch (IOException ignored) {
        } finally {
            clients.remove(client);
            client.close();
            System.out.println("[tesdeck] WebSocket client disconnected (total=" + clients.size() + ")");
        }
    }

    private void serveStatic(OutputStream out, String reqPath) throws IOException {
        if (assetProvider == null) {
            byte[] fallback = ("<!doctype html><html><body><h2>tesdeck server running</h2>"
                    + "<p>WebSocket endpoint: <code>/ws</code> | Info: <a href='/api/info'>/api/info</a></p>"
                    + "</body></html>").getBytes(StandardCharsets.UTF_8);
            sendHttp(out, 200, "OK", "text/html; charset=utf-8", fallback);
            return;
        }
        String clean = reqPath.equals("/") ? "/index.html" : reqPath;
        if (clean.contains("..")) {
            sendHttp(out, 403, "Forbidden", "text/plain", "Forbidden".getBytes(StandardCharsets.UTF_8));
            return;
        }
        String rel = clean.startsWith("/") ? clean.substring(1) : clean;
        String resolvedName = rel;
        byte[] data = assetProvider.readAsset(rel);
        if (data == null) {
            resolvedName = "index.html";
            data = assetProvider.readAsset("index.html");
        }
        if (data == null) {
            sendHttp(out, 404, "Not Found", "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        sendHttp(out, 200, "OK", guessMimeType(resolvedName), data);
    }

    private static void sendHttp(OutputStream out, int code, String status, String contentType, byte[] body) throws IOException {
        sendHttp(out, code, status, contentType, body, "no-cache");
    }

    private static void sendHttp(OutputStream out, int code, String status, String contentType, byte[] body, String cacheControl) throws IOException {
        String header = "HTTP/1.1 " + code + " " + status + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Headers: *\r\n"
                + "Cache-Control: " + cacheControl + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        if (body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private static String getQueryParam(String query, String key) {
        if (query == null || query.isEmpty()) return null;
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq > 0 && key.equals(pair.substring(0, eq))) {
                String raw = pair.substring(eq + 1);
                try {
                    return java.net.URLDecoder.decode(raw, "UTF-8");
                } catch (Exception ignored) {
                    return raw;
                }
            }
        }
        return null;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return baos.toString("UTF-8");
    }

    private static byte[] readFileBytes(File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream((int) file.length());
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        }
    }

    private static String guessMimeType(String name) {
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".html")) return "text/html; charset=utf-8";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript; charset=utf-8";
        if (lower.endsWith(".css")) return "text/css; charset=utf-8";
        if (lower.endsWith(".wasm")) return "application/wasm";
        if (lower.endsWith(".json")) return "application/json; charset=utf-8";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    public static final class WsClient {
        private static final class Frame {
            final int opcode;
            final byte[] payload;
            final boolean important;
            final long createdNs;

            Frame(int opcode, byte[] payload, boolean important) {
                this.opcode = opcode;
                this.payload = payload;
                this.important = important;
                this.createdNs = System.nanoTime();
            }
        }

        private static final int MAX_VIDEO_QUEUE = 4;
        private static final long SLOW_WRITE_CONGESTION_MS = 120L;

        private final Socket socket;
        private final OutputStream out;
        private final ControlHandler handler;
        private final ArrayBlockingQueue<Frame> controlQueue = new ArrayBlockingQueue<>(32);
        private final ArrayBlockingQueue<Frame> videoQueue = new ArrayBlockingQueue<>(MAX_VIDEO_QUEUE);
        private final Object queueSignal = new Object();
        private final AtomicBoolean open = new AtomicBoolean(true);
        private volatile boolean awaitingKeyframe = false;
        private volatile long lastCongestionNotifyMs = 0L;

        WsClient(Socket socket, OutputStream out, ControlHandler handler) {
            this.socket = socket;
            this.out = out;
            this.handler = handler;
        }

        public boolean isOpen() {
            return open.get();
        }

        public void enqueueBinary(byte[] payload, boolean important) {
            if (!open.get()) return;
            // Drop delta frames cleanly while waiting for a fresh keyframe after congestion
            if (!important && awaitingKeyframe) {
                return;
            }
            if (important) {
                // Config (0x01) or Keyframe (0x02): clear any stale queued frames if queue is backing up
                boolean isKeyframe = payload.length > 0 && payload[0] == VideoEncoder.PACKET_KEYFRAME;
                if (isKeyframe) {
                    awaitingKeyframe = false;
                    if (videoQueue.size() >= 2) {
                        videoQueue.clear();
                    }
                }
                if (!videoQueue.offer(new Frame(0x02, payload, true))) {
                    videoQueue.clear();
                    videoQueue.offer(new Frame(0x02, payload, true));
                }
            } else {
                if (!videoQueue.offer(new Frame(0x02, payload, false))) {
                    // Queue full (>4 frames): flush stale video frames immediately & ask encoder for a clean IDR!
                    videoQueue.clear();
                    awaitingKeyframe = true;
                    notifyCongestion(0L);
                    return;
                }
            }
            synchronized (queueSignal) {
                queueSignal.notifyAll();
            }
        }

        public void enqueueText(String text) {
            if (!open.get()) return;
            Frame f = new Frame(0x01, text.getBytes(StandardCharsets.UTF_8), true);
            if (!controlQueue.offer(f)) {
                controlQueue.poll();
                controlQueue.offer(f);
            }
            synchronized (queueSignal) {
                queueSignal.notifyAll();
            }
        }

        void enqueueRaw(int opcode, byte[] payload, boolean important) {
            if (opcode == 0x02) {
                enqueueBinary(payload, important);
                return;
            }
            if (!open.get()) return;
            Frame f = new Frame(opcode, payload, important);
            if (!controlQueue.offer(f)) {
                controlQueue.poll();
                controlQueue.offer(f);
            }
            synchronized (queueSignal) {
                queueSignal.notifyAll();
            }
        }

        private void notifyCongestion(long writeMs) {
            long now = System.currentTimeMillis();
            if (now - lastCongestionNotifyMs >= 800L) {
                lastCongestionNotifyMs = now;
                if (handler != null) {
                    handler.onClientCongestion(this, writeMs);
                }
            }
        }

        void writeLoop() {
            try {
                while (open.get()) {
                    // Always drain high-priority control frames (pong, touch/app responses) before video!
                    Frame f = controlQueue.poll();
                    boolean isVideo = false;
                    if (f == null) {
                        f = videoQueue.poll();
                        isVideo = (f != null);
                    }
                    if (f == null) {
                        synchronized (queueSignal) {
                            if (open.get() && controlQueue.isEmpty() && videoQueue.isEmpty()) {
                                queueSignal.wait(200);
                            }
                        }
                        continue;
                    }
                    // If a non-important video frame sat in queue >180ms, drop to next keyframe
                    if (isVideo && !f.important) {
                        long ageMs = (System.nanoTime() - f.createdNs) / 1_000_000L;
                        if (ageMs > 180L) {
                            videoQueue.clear();
                            awaitingKeyframe = true;
                            notifyCongestion(ageMs);
                            continue;
                        }
                    }
                    long t0 = System.nanoTime();
                    writeWsFrame(f.opcode, f.payload);
                    if (isVideo) {
                        long writeMs = (System.nanoTime() - t0) / 1_000_000L;
                        if (writeMs >= SLOW_WRITE_CONGESTION_MS) {
                            notifyCongestion(writeMs);
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                close();
            }
        }

        /**
         * Packs WebSocket frame header + payload into a single contiguous buffer so SSLSocket/TCP
         * emits ONE TLS record per frame instead of 3-4 tiny fragmented records.
         */
        private void writeWsFrame(int opcode, byte[] payload) throws IOException {
            int len = payload.length;
            int headerLen = (len <= 125) ? 2 : (len <= 65535 ? 4 : 10);
            byte[] packet = new byte[headerLen + len];
            packet[0] = (byte) (0x80 | (opcode & 0x0F));
            if (len <= 125) {
                packet[1] = (byte) len;
            } else if (len <= 65535) {
                packet[1] = 126;
                packet[2] = (byte) ((len >>> 8) & 0xFF);
                packet[3] = (byte) (len & 0xFF);
            } else {
                packet[1] = 127;
                for (int i = 0; i < 8; i++) {
                    packet[2 + i] = (byte) (((long) len >>> (8 * (7 - i))) & 0xFF);
                }
            }
            System.arraycopy(payload, 0, packet, headerLen, len);
            out.write(packet);
            out.flush();
        }

        public void close() {
            if (open.compareAndSet(true, false)) {
                controlQueue.clear();
                videoQueue.clear();
                synchronized (queueSignal) {
                    queueSignal.notifyAll();
                }
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
