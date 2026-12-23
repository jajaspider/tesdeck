package com.tesdeck.server;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.concurrent.CountDownLatch;

/**
 * CLI entrypoint for the Phase 1 tesdeck Android VirtualDisplay daemon.
 *
 * Launch on device via ADB:
 *   adb shell CLASSPATH=/data/local/tmp/tesdeck-server.dex \
 *       app_process / com.tesdeck.server.ServerMain --port 8080 --width 1280 --height 800 --dpi 240
 */
public final class ServerMain {
    public static void main(String[] args) {
        TesdeckEngine.Config config = new TesdeckEngine.Config();
        File webDir = new File("/data/local/tmp/tesdeck-web");

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port":
                    config.port = Integer.parseInt(args[++i]);
                    break;
                case "--tls-port":
                    config.tlsPort = Integer.parseInt(args[++i]);
                    break;
                case "--tls-p12": {
                    File p12File = new File(args[++i]);
                    try (FileInputStream fis = new FileInputStream(p12File);
                         ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
                        config.tlsPkcs12Bytes = baos.toByteArray();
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
                default:
                    break;
            }
        }
        config.assetProvider = WebServer.fileAssetProvider(webDir);

        try {
            TesdeckEngine engine = new TesdeckEngine();
            CountDownLatch shutdownLatch = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                System.out.println("[tesdeck] Shutting down...");
                engine.stop();
                shutdownLatch.countDown();
            }));

            engine.start(config);
            shutdownLatch.await();
        } catch (Throwable t) {
            System.err.println("[tesdeck] Fatal error:");
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }
}
