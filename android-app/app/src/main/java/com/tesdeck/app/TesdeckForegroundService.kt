package com.tesdeck.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku

class TesdeckForegroundService : Service() {

    data class ServerConfig(
        val port: Int = 8080,
        val tlsPort: Int = 8443,
        val width: Int = 1600,
        val height: Int = 1000,
        val dpi: Int = 200,
        val fps: Int = 30,
        val bitrate: Int = 6_000_000,
        val mirror: Boolean = false,
        val decor: Boolean = false
    )

    data class ServiceState(
        val running: Boolean = false,
        val starting: Boolean = false,
        val statusMessage: String = "중지됨",
        val port: Int = 8080,
        val tlsActive: Boolean = false,
        val tlsPort: Int = 0,
        val infoJson: String = "",
        val lastError: String? = null
    )

    companion object {
        private const val CHANNEL_ID = "tesdeck_server_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.tesdeck.app.action.START"
        const val ACTION_STOP = "com.tesdeck.app.action.STOP"

        const val EXTRA_PORT = "port"
        const val EXTRA_TLS_PORT = "tls_port"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_DPI = "dpi"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_MIRROR = "mirror"
        const val EXTRA_DECOR = "decor"

        private val _state = MutableStateFlow(ServiceState())
        val state: StateFlow<ServiceState> = _state.asStateFlow()

        fun start(context: Context, config: ServerConfig) {
            val intent = Intent(context, TesdeckForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_PORT, config.port)
                putExtra(EXTRA_TLS_PORT, config.tlsPort)
                putExtra(EXTRA_WIDTH, config.width)
                putExtra(EXTRA_HEIGHT, config.height)
                putExtra(EXTRA_DPI, config.dpi)
                putExtra(EXTRA_FPS, config.fps)
                putExtra(EXTRA_BITRATE, config.bitrate)
                putExtra(EXTRA_MIRROR, config.mirror)
                putExtra(EXTRA_DECOR, config.decor)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, TesdeckForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var remoteService: ITesdeckService? = null
    private var pendingConfig: ServerConfig? = null
    private var boundToShizuku = false

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(packageName, TesdeckUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("tesdeck_engine")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val shizukuConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) {
                fail("Shizuku UserService 바인더 연결 실패")
                return
            }
            remoteService = ITesdeckService.Stub.asInterface(binder)
            boundToShizuku = true
            val cfg = pendingConfig
            if (cfg != null) {
                launchEngineOnShizuku(cfg)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remoteService = null
            boundToShizuku = false
            _state.value = ServiceState(
                running = false,
                starting = false,
                statusMessage = "Shizuku 서비스 연결 해제됨"
            )
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdownAll()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val cfg = ServerConfig(
                    port = intent.getIntExtra(EXTRA_PORT, 8080),
                    tlsPort = intent.getIntExtra(EXTRA_TLS_PORT, 8443),
                    width = intent.getIntExtra(EXTRA_WIDTH, 1600),
                    height = intent.getIntExtra(EXTRA_HEIGHT, 1000),
                    dpi = intent.getIntExtra(EXTRA_DPI, 200),
                    fps = intent.getIntExtra(EXTRA_FPS, 30),
                    bitrate = intent.getIntExtra(EXTRA_BITRATE, 6_000_000),
                    mirror = intent.getBooleanExtra(EXTRA_MIRROR, false),
                    decor = intent.getBooleanExtra(EXTRA_DECOR, false)
                )
                pendingConfig = cfg
                startForegroundCompat(buildNotification("tesdeck 시작 중...", cfg.port, false, 0))
                _state.value = ServiceState(
                    running = false,
                    starting = true,
                    port = cfg.port,
                    statusMessage = "Shizuku 권한 프로세스 바인딩 중..."
                )
                bindOrStart(cfg)
            }
        }
        return START_STICKY
    }

    private fun bindOrStart(cfg: ServerConfig) {
        if (!Shizuku.pingBinder()) {
            fail("Shizuku가 실행 중이 아닙니다. Shizuku 앱에서 먼저 서비스를 시작해 주세요.")
            return
        }
        if (Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            fail("Shizuku 권한이 허용되지 않았습니다.")
            return
        }
        val svc = remoteService
        if (svc != null && boundToShizuku) {
            launchEngineOnShizuku(cfg)
        } else {
            try {
                Shizuku.bindUserService(userServiceArgs, shizukuConnection)
            } catch (t: Throwable) {
                fail("Shizuku 바인딩 오류: ${t.message}")
            }
        }
    }

    private fun launchEngineOnShizuku(cfg: ServerConfig) {
        Thread {
            try {
                val svc = remoteService ?: throw IllegalStateException("Shizuku 서비스 미연결")
                val apkPath = applicationInfo.sourceDir
                try {
                    TlsCertManager.syncRemoteCert(applicationContext, force = false)
                } catch (_: Throwable) {
                    // Best-effort auto-renewal; fall back to cached certificate if offline
                }
                val certBytes = TlsCertManager.readCertBytes(applicationContext)
                val certPass = if (certBytes != null) TlsCertManager.getTlsPassword(applicationContext) else ""
                val effectiveTlsPort = if (certBytes != null) cfg.tlsPort else 0

                svc.startServer(
                    cfg.port,
                    effectiveTlsPort,
                    certBytes,
                    certPass,
                    cfg.width,
                    cfg.height,
                    cfg.dpi,
                    cfg.fps,
                    cfg.bitrate,
                    cfg.mirror,
                    cfg.decor,
                    apkPath
                )
                val infoJson = svc.serverInfoJson ?: ""
                val tlsActive = certBytes != null && infoJson.contains("\"tlsActive\":true")
                val modeTag = if (tlsActive) "HTTP+HTTPS(TLS)" else "HTTP"
                _state.value = ServiceState(
                    running = true,
                    starting = false,
                    port = cfg.port,
                    tlsActive = tlsActive,
                    tlsPort = if (tlsActive) effectiveTlsPort else 0,
                    statusMessage = "실행 중 · $modeTag (${cfg.width}×${cfg.height} @${cfg.fps}fps)",
                    infoJson = infoJson,
                    lastError = null
                )
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(
                    NOTIFICATION_ID,
                    buildNotification("실행 중 · $modeTag", cfg.port, tlsActive, effectiveTlsPort)
                )
            } catch (t: Throwable) {
                fail("엔진 시작 실패: ${t.message}")
            }
        }.start()
    }

    private fun fail(message: String) {
        _state.value = ServiceState(
            running = false,
            starting = false,
            statusMessage = "오류 발생",
            lastError = message
        )
        stopSelf()
    }

    private fun shutdownAll() {
        try {
            remoteService?.stopServer()
        } catch (_: Throwable) {
        }
        if (boundToShizuku) {
            try {
                Shizuku.unbindUserService(userServiceArgs, shizukuConnection, true)
            } catch (_: Throwable) {
            }
            boundToShizuku = false
        }
        remoteService = null
        _state.value = ServiceState(running = false, starting = false, statusMessage = "중지됨")
    }

    override fun onDestroy() {
        shutdownAll()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "tesdeck 스트리밍 서버",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "가상 디스플레이 H.264 스트리밍 서버 유지"
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String, port: Int, tlsActive: Boolean, tlsPort: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, TesdeckForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val vpnState = TesdeckVpnService.state.value
        val host = if (vpnState.active) vpnState.virtualIp
            else NetworkUtils.discoverIpv4Endpoints().firstOrNull()?.ip ?: "localhost"
        val urlText = if (tlsActive) "https://$host:$tlsPort" else "http://$host:$port"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("tesdeck")
            .setContentText("$text · $urlText")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "중지", stopIntent)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
