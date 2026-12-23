package com.tesdeck.app;

import android.content.Context;
import android.os.Process;
import android.os.RemoteException;

import androidx.annotation.Keep;

import com.tesdeck.server.FakeContext;
import com.tesdeck.server.TesdeckEngine;
import com.tesdeck.server.WebServer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Shizuku UserService running inside a privileged UID 2000 (shell) process.
 * Hosts TesdeckEngine directly without PC/ADB and serves bundled web-client assets from the APK.
 */
public final class TesdeckUserService extends ITesdeckService.Stub {
    private TesdeckEngine engine;
    private ZipFile apkZip;

    @Keep
    public TesdeckUserService() {
        FakeContext.get();
    }

    @Keep
    public TesdeckUserService(Context context) {
        FakeContext.initWithBase(context);
    }

    @Override
    public synchronized void startServer(
            int port,
            int tlsPort,
            byte[] tlsPkcs12Bytes,
            String tlsPassword,
            int width,
            int height,
            int dpi,
            int fps,
            int bitrate,
            boolean mirror,
            boolean decor,
            String apkPath
    ) throws RemoteException {
        try {
            stopServer();
            killStaleEngineProcesses();

            TesdeckEngine.Config cfg = new TesdeckEngine.Config();
            cfg.port = port;
            cfg.tlsPort = tlsPort;
            cfg.tlsPkcs12Bytes = tlsPkcs12Bytes;
            cfg.tlsPassword = tlsPassword != null ? tlsPassword : "";
            cfg.width = width;
            cfg.height = height;
            cfg.dpi = dpi;
            cfg.fps = fps;
            cfg.bitrate = bitrate;
            cfg.mirrorMode = mirror;
            cfg.showSystemDecorations = decor;
            cfg.assetProvider = createApkAssetProvider(apkPath);

            engine = new TesdeckEngine();
            engine.start(cfg);
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            throw new RemoteException("Failed to start tesdeck engine: " + t.getMessage());
        }
    }

    private WebServer.StaticAssetProvider createApkAssetProvider(String apkPath) {
        closeApkZip();
        if (apkPath != null && !apkPath.isEmpty()) {
            File file = new File(apkPath);
            if (file.isFile() && file.canRead()) {
                try {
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
                } catch (IOException e) {
                    System.err.println("[tesdeck] ZipFile open failed (" + apkPath + "): " + e.getMessage());
                }
            }
        }
        return WebServer.classpathAssetProvider(TesdeckUserService.class.getClassLoader(), "assets/web");
    }

    /**
     * Kills any orphaned previous tesdeck_engine Shizuku UserService processes (e.g. left over
     * after an APK upgrade/reinstall) so port binding and VirtualDisplay ownership start clean.
     */
    private void killStaleEngineProcesses() {
        int myPid = Process.myPid();
        boolean killedAny = false;
        File procDir = new File("/proc");
        File[] entries = procDir.listFiles();
        if (entries != null) {
            for (File entry : entries) {
                String name = entry.getName();
                int pid;
                try {
                    pid = Integer.parseInt(name);
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (pid == myPid) continue;
                File cmdFile = new File(entry, "cmdline");
                if (!cmdFile.isFile() || !cmdFile.canRead()) continue;
                try (java.io.FileInputStream fis = new java.io.FileInputStream(cmdFile)) {
                    byte[] buf = new byte[256];
                    int n = fis.read(buf);
                    if (n <= 0) continue;
                    String cmd = new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8)
                            .replace('\0', ' ')
                            .trim();
                    if (cmd.contains("com.tesdeck.app:tesdeck_engine")) {
                        System.out.println("[tesdeck] Killing stale engine process pid=" + pid);
                        Process.killProcess(pid);
                        killedAny = true;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (killedAny) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private void closeApkZip() {
        if (apkZip != null) {
            try {
                apkZip.close();
            } catch (IOException ignored) {
            }
            apkZip = null;
        }
    }

    @Override
    public synchronized void stopServer() {
        if (engine != null) {
            try {
                engine.stop();
            } catch (Throwable ignored) {
            }
            engine = null;
        }
        closeApkZip();
    }

    @Override
    public synchronized boolean isRunning() {
        return engine != null && engine.isRunning();
    }

    @Override
    public synchronized String getServerInfoJson() {
        if (engine == null) {
            return "{\"running\":false}";
        }
        return engine.getServerInfo().toString();
    }

    @Override
    public void destroy() {
        stopServer();
        System.exit(0);
    }
}
