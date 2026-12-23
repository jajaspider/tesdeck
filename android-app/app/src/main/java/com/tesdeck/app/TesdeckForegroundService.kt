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
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import rikka.shizuku.Shizuku

class TesdeckForegroundService : Service() {

    enum class EngineBackend {
        NONE,
        BUILTIN_ADB,
        SHIZUKU
    }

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
        val backend: EngineBackend = EngineBackend.NONE,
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

        /**
         * Reconciles UI state if a detached built-in ADB daemon is already running on loopback
         * (e.g., after app UI process restart while driving).
         */
        fun syncRunningDaemonState(context: Context, port: Int = TesdeckAdbManager.getActivePort(context)) {
            if (_state.value.running || _state.value.starting) return
            val infoJson = TesdeckAdbManager.queryLoopbackInfo(port) ?: return
            try {
                val obj = JSONObject(infoJson)
                if (!obj.optBoolean("running", false)) return
                val tlsActive = obj.optBoolean("tlsActive", false)
                val tlsPort = obj.optInt("tlsPort", 0)
                val w = obj.optInt("width", 1600)
                val h = obj.optInt("height", 1000)
                val fps = obj.optInt("fps", 30)
                val modeTag = if (tlsActive) "HTTP+HTTPS(TLS)" else "HTTP"
                _state.value = ServiceState(
                    running = true,
                    starting = false,
                    backend = EngineBackend.BUILTIN_ADB,
                    port = obj.optInt("port", port),
                    tlsActive = tlsActive,
                    tlsPort = tlsPort,
                    statusMessage = "실행 중 · $modeTag (${w}×${h} @${fps}fps)",
                    infoJson = infoJson,
                    lastError = null
                )
            } catch (_: Throwable) {
            }
        }
    }

    private var remoteService: ITesdeckService? = null
    private var pendingConfig: ServerConfig? = null
    private var boundToShizuku = false
    private var activeBackend: EngineBackend = EngineBackend.NONE
    private var activePort: Int = 8080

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
            if (activeBackend == EngineBackend.SHIZUKU) {
                activeBackend = EngineBackend.NONE
                _state.value = ServiceState(
                    running = false,
                    starting = false,
                    statusMessage = "권한 서비스 연결 해제됨"
                )
                stopSelf()
            }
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
                activePort = cfg.port
                startForegroundCompat(buildNotification("tesdeck 시작 중...", cfg.port, false, 0))
                _state.value = ServiceState(
                    running = false,
                    starting = true,
                    port = cfg.port,
                    statusMessage = "무선 디버깅 연결 중..."
                )
                startWithBestBackend(cfg)
            }
        }
        return START_STICKY
    }

    private fun isShizukuReady(): Boolean {
        return try {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Prefers built-in Wireless ADB (zero external apps needed).
     * Automatically falls back to Shizuku if built-in ADB is unavailable and Shizuku is granted.
     */
    private fun startWithBestBackend(cfg: ServerConfig) {
        Thread {
            try {
                // Best-effort remote TLS cert sync before launching engine
                try {
                    TlsCertManager.syncRemoteCert(applicationContext, force = false)
                } catch (_: Throwable) {
                }

                val certBytes = TlsCertManager.readCertBytes(applicationContext)
                val certPass = if (certBytes != null) TlsCertManager.getTlsPassword(applicationContext) else ""

                // 1) Try built-in Wireless ADB first (no Shizuku required!)
                val adbConnected = try {
                    TesdeckAdbManager.ensureConnected(applicationContext, 4000L)
                } catch (_: Throwable) {
                    false
                }

                if (adbConnected) {
                    val infoJson = TesdeckAdbManager.launchTesdeckDaemon(
                        applicationContext,
                        cfg,
                        certBytes,
                        certPass
                    )
                    activeBackend = EngineBackend.BUILTIN_ADB
                    markRunning(EngineBackend.BUILTIN_ADB, cfg, certBytes != null, infoJson)
                    return@Thread
                }

                // 2) Silent fallback if external privileged binder is already granted
                if (isShizukuReady()) {
                    _state.value = _state.value.copy(statusMessage = "엔진 시작 중...")
                    bindOrStartShizuku(cfg)
                    return@Thread
                }

                // 3) Neither available -> actionable error message
                val devOn = TesdeckAdbManager.isDeveloperOptionsEnabled(applicationContext)
                val wifiAdbOn = TesdeckAdbManager.isWirelessDebuggingEnabled(applicationContext)
                val reason = when {
                    !devOn -> "개발자 옵션이 꺼져 있습니다. 상단 '권한 설정' 1단계를 먼저 완료해 주세요."
                    !wifiAdbOn -> "무선 디버깅이 꺼져 있습니다. 개발자 옵션에서 '무선 디버깅'을 켜주세요."
                    else -> "무선 디버깅 페어링이 필요합니다. 상단 '무선 페어링 시작' 버튼을 눌러 6자리 코드를 입력해 주세요."
                }
                fail(reason)
            } catch (t: Throwable) {
                fail("엔진 시작 실패: ${t.message}")
            }
        }.start()
    }

    private fun bindOrStartShizuku(cfg: ServerConfig) {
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
                activeBackend = EngineBackend.SHIZUKU
                markRunning(EngineBackend.SHIZUKU, cfg, certBytes != null, infoJson)
            } catch (t: Throwable) {
                fail("엔진 시작 실패: ${t.message}")
            }
        }.start()
    }

    private fun markRunning(
        backend: EngineBackend,
        cfg: ServerConfig,
        hasCert: Boolean,
        infoJson: String
    ) {
        val tlsActive = hasCert && infoJson.contains("\"tlsActive\":true")
        val effectiveTlsPort = if (tlsActive) cfg.tlsPort else 0
        val modeTag = if (tlsActive) "HTTP+HTTPS(TLS)" else "HTTP"
        _state.value = ServiceState(
            running = true,
            starting = false,
            backend = backend,
            port = cfg.port,
            tlsActive = tlsActive,
            tlsPort = effectiveTlsPort,
            statusMessage = "실행 중 · $modeTag (${cfg.width}×${cfg.height} @${cfg.fps}fps)",
            infoJson = infoJson,
            lastError = null
        )
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(
            NOTIFICATION_ID,
            buildNotification("실행 중 · $modeTag", cfg.port, tlsActive, effectiveTlsPort)
        )
    }

    private fun fail(message: String) {
        activeBackend = EngineBackend.NONE
        _state.value = ServiceState(
            running = false,
            starting = false,
            backend = EngineBackend.NONE,
            statusMessage = "오류 발생",
            lastError = message
        )
        stopSelf()
    }

    private fun shutdownAll(preserveError: Boolean = false) {
        val backend = activeBackend
        val portToStop = activePort
        activeBackend = EngineBackend.NONE

        if (!preserveError || backend != EngineBackend.NONE) {
            Thread {
                try {
                    TesdeckAdbManager.stopDaemon(applicationContext, portToStop)
                } catch (_: Throwable) {
                }
            }.start()
        }

        if (backend == EngineBackend.SHIZUKU || remoteService != null) {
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
        }

        if (!preserveError || _state.value.lastError == null) {
            _state.value = ServiceState(
                running = false,
                starting = false,
                backend = EngineBackend.NONE,
                statusMessage = "중지됨"
            )
        }
    }

    override fun onDestroy() {
        shutdownAll(preserveError = true)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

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

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            "tesdeck 스트리밍 서버",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Android 가상 디스플레이 스트리밍 백그라운드 서비스"
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(title: String, port: Int, tlsActive: Boolean, tlsPort: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = Intent(this, TesdeckForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val endpoints = NetworkUtils.discoverIpv4Endpoints()
        val firstIp = endpoints.firstOrNull()?.ip ?: "localhost"
        val domain = TlsCertManager.getTlsDomain(applicationContext)
        val content = if (tlsActive && domain.isNotBlank()) {
            "https://$domain:$tlsPort (HTTP :$port)"
        } else {
            "http://$firstIp:$port"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("tesdeck · $title")
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, "중지", stopPending)
            .build()
    }
}
