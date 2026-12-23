package com.tesdeck.server;

import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * CLI & built-in Wireless ADB daemon entrypoint for the tesdeck Android VirtualDisplay server.
 *
 * Launch via built-in ADB or PC ADB:
 *   CLASSPATH=<apk-or-dex> app_process /system/bin com.tesdeck.server.ServerMain --config-file /data/local/tmp/.tesdeck_launch.json
 */
public final class ServerMain {
    private static ZipFile apkZip;

    public static void main(String[] args) {
        TesdeckEngine.Config config = new TesdeckEngine.Config();
        File webDir = new File("/data/local/tmp/tesdeck-web");
        String apkAssetsPath = null;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--config-file": {
                    File cfgFile = new File(args[++i]);
                    try {
                        byte[] raw = readAllBytes(cfgFile);
                        // Immediately delete temp config so TLS material & control token do not linger on disk
                        cfgFile.delete();
                        JSONObject json = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                        config.port = json.optInt("port", config.port);
                        config.tlsPort = json.optInt("tlsPort", 0);
                        String certB64 = json.optString("tlsCertBase64", "");
                        if (!certB64.isEmpty()) {
                            config.tlsPkcs12Bytes = Base64.decode(certB64, Base64.DEFAULT);
                            config.tlsPassword = json.optString("tlsPassword", "");
                        }
                        config.width = json.optInt("width", config.width);
                        config.height = json.optInt("height", config.height);
                        config.dpi = json.optInt("dpi", config.dpi);
                        config.fps = json.optInt("fps", config.fps);
                        config.bitrate = json.optInt("bitrate", config.bitrate);
                        config.mirrorMode = json.optBoolean("mirror", false);
                        config.showSystemDecorations = json.optBoolean("decor", false);
                        config.controlToken = json.optString("controlToken", "");
                        String apk = json.optString("apkPath", "");
                        if (!apk.isEmpty()) {
                            apkAssetsPath = apk;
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

        if (apkAssetsPath != null && !apkAssetsPath.isEmpty()) {
            config.assetProvider = createApkAssetProvider(apkAssetsPath);
        } else {
            config.assetProvider = WebServer.fileAssetProvider(webDir);
        }

        try {
            TesdeckEngine engine = new TesdeckEngine();
            CountDownLatch shutdownLatch = new CountDownLatch(1);
            config.onShutdownCallback = shutdownLatch::countDown;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                System.out.println("[tesdeck] Shutting down...");
                engine.stop();
                closeApkZip();
                shutdownLatch.countDown();
            }));

            engine.start(config);
            shutdownLatch.await();
            closeApkZip();
            System.exit(0);
        } catch (Throwable t) {
            System.err.println("[tesdeck] Fatal error:");
            t.printStackTrace(System.err);
            closeApkZip();
            System.exit(1);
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
        closeApkZip();
        try {
            File file = new File(apkPath);
            if (file.isFile() && file.canRead()) {
                apkZip = new ZipFile(file);
                final ZipFile zipRef = apkZip;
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
        } catch (IOException e) {
            System.err.println("[tesdeck] Failed to open APK assets (" + apkPath + "): " + e.getMessage());
        }
        return null;
    }

    private static void closeApkZip() {
        if (apkZip != null) {
            try {
                apkZip.close();
            } catch (IOException ignored) {
            }
            apkZip = null;
        }
    }
}
