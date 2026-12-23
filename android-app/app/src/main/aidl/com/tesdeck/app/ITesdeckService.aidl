package com.tesdeck.app;

interface ITesdeckService {
    void startServer(
        int port,
        int tlsPort,
        in byte[] tlsPkcs12Bytes,
        String tlsPassword,
        int width,
        int height,
        int dpi,
        int fps,
        int bitrate,
        boolean mirror,
        boolean decor,
        String apkPath
    );
    void stopServer();
    boolean isRunning();
    String getServerInfoJson();
    void destroy();
}
