package com.tesdeck.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

class TesdeckForegroundService : Service() {

    data class ServerConfig(
        val port: Int = 8080,
        val tlsPort: Int = 8443,
        val width: Int = 1600,
        val height: Int = 1000,
        val dpi: Int = 200,
        val fps: Int = 30,
        val bitrate: Int = 4_000_000,
        val mirror: Boolean = false,
        val decor: Boolean = false,
        val enableLocalVpn: Boolean = true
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
        const val ACTION_CAR_CONNECTED = "com.tesdeck.app.action.CAR_CONNECTED"
        const val ACTION_CAR_DISCONNECTED = "com.tesdeck.app.action.CAR_DISCONNECTED"

        const val EXTRA_PORT = "port"
        const val EXTRA_TLS_PORT = "tls_port"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_DPI = "dpi"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_MIRROR = "mirror"
        const val EXTRA_DECOR = "decor"
        const val EXTRA_ENABLE_VPN = "enable_vpn"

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
                putExtra(EXTRA_ENABLE_VPN, config.enableLocalVpn)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, TesdeckForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun onCarBluetoothConnected(context: Context) {
            val intent = Intent(context, TesdeckForegroundService::class.java).apply {
                action = ACTION_CAR_CONNECTED
            }
            context.startForegroundService(intent)
        }

        fun onCarBluetoothDisconnected(context: Context) {
            val intent = Intent(context, TesdeckForegroundService::class.java).apply {
                action = ACTION_CAR_DISCONNECTED
            }
            try {
                context.startService(intent)
            } catch (_: Throwable) {
                context.startForegroundService(intent)
            }
        }

        /**
         * Reconciles UI state if a detached daemon is already running on loopback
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

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingDisconnectRunnable: Runnable? = null
    private var activePort: Int = 8080
    @Volatile
    private var daemonActive: Boolean = false
    @Volatile
    private var carNetworkApplied: Boolean = false
    @Volatile
    private var lastCarConnectTriggerMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                cancelPendingDisconnect()
                shutdownAll(preserveError = false)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                cancelPendingDisconnect()
                val cfg = ServerConfig(
                    port = intent.getIntExtra(EXTRA_PORT, 8080),
                    tlsPort = intent.getIntExtra(EXTRA_TLS_PORT, 8443),
                    width = intent.getIntExtra(EXTRA_WIDTH, 1600),
                    height = intent.getIntExtra(EXTRA_HEIGHT, 1000),
                    dpi = intent.getIntExtra(EXTRA_DPI, 200),
                    fps = intent.getIntExtra(EXTRA_FPS, 30),
                    bitrate = intent.getIntExtra(EXTRA_BITRATE, 6_000_000),
                    mirror = intent.getBooleanExtra(EXTRA_MIRROR, false),
                    decor = intent.getBooleanExtra(EXTRA_DECOR, false),
                    enableLocalVpn = intent.getBooleanExtra(EXTRA_ENABLE_VPN, true)
                )
                activePort = cfg.port
                startForegroundCompat(buildNotification("tesdeck 시작 중...", cfg.port, false, 0))
                _state.value = ServiceState(
                    running = false,
                    starting = true,
                    port = cfg.port,
                    statusMessage = "무선 디버깅 연결 중..."
                )
                launchBuiltinDaemon(cfg, carAutoConnect = false)
            }
            ACTION_CAR_CONNECTED -> {
                cancelPendingDisconnect()
                val cfg = CarAutoConfig.loadLastServerConfig(applicationContext)
                activePort = cfg.port
                val now = System.currentTimeMillis()
                val cur = _state.value
                if (cur.running && carNetworkApplied) {
                    startForegroundCompat(buildNotification("실행 중", cfg.port, cur.tlsActive, cur.tlsPort))
                    CarAutoConfig.saveLastAutoStatus(applicationContext, "차량 재연결 감지 · 이미 실행 중")
                    return START_STICKY
                }
                if (cur.starting && (now - lastCarConnectTriggerMs) < 12_000L) {
                    startForegroundCompat(buildNotification("차량 연결 감지 · 자동 시작 중...", cfg.port, false, 0))
                    return START_STICKY
                }
                lastCarConnectTriggerMs = now
                startForegroundCompat(buildNotification("차량 연결 감지 · 자동 시작 중...", cfg.port, false, 0))
                _state.value = ServiceState(
                    running = false,
                    starting = true,
                    port = cfg.port,
                    statusMessage = "차량 연결 감지 · 자동 시작 중..."
                )
                launchBuiltinDaemon(cfg, carAutoConnect = true)
            }
            ACTION_CAR_DISCONNECTED -> {
                val autoCfg = CarAutoConfig.load(applicationContext)
                val cur = _state.value
                val anythingRunning = daemonActive || cur.running || cur.starting || TesdeckVpnService.state.value.active
                if (!anythingRunning) {
                    startForegroundCompat(buildNotification("대기 중", activePort, false, 0))
                    stopSelf()
                    return START_NOT_STICKY
                }
                val delayMs = autoCfg.disconnectDelaySec * 1000L
                cancelPendingDisconnect()
                startForegroundCompat(
                    buildNotification("차량 연결 해제 · ${autoCfg.disconnectDelaySec}초 후 자동 종료", activePort, false, 0)
                )
                val r = Runnable {
                    pendingDisconnectRunnable = null
                    performCarDisconnectCleanup(autoCfg)
                }
                pendingDisconnectRunnable = r
                mainHandler.postDelayed(r, delayMs)
            }
        }
        return START_STICKY
    }

    private fun cancelPendingDisconnect() {
        val r = pendingDisconnectRunnable
        if (r != null) {
            mainHandler.removeCallbacks(r)
            pendingDisconnectRunnable = null
        }
    }

    private fun launchBuiltinDaemon(cfg: ServerConfig, carAutoConnect: Boolean) {
        Thread {
            try {
                // Best-effort remote TLS cert sync before launching engine (while Wi-Fi/internet is up)
                try {
                    TlsCertManager.syncRemoteCert(applicationContext, force = false)
                } catch (_: Throwable) {
                }

                val certBytes = TlsCertManager.readCertBytes(applicationContext)
                val certPass = if (certBytes != null) TlsCertManager.getTlsPassword(applicationContext) else ""

                // If daemon is already alive on loopback, reuse it instead of requiring Wireless ADB again
                var infoJson = TesdeckAdbManager.queryLoopbackInfo(cfg.port)
                if (infoJson == null || !infoJson.contains("\"running\":true")) {
                    // Fast-path: resume UID 2000 Standby helper (works offline on cellular LTE/5G!)
                    infoJson = TesdeckAdbManager.resumeStandbyEngine(
                        applicationContext,
                        cfg,
                        certBytes,
                        certPass
                    )
                }
                if (infoJson == null || !infoJson.contains("\"running\":true")) {
                    val adbConnected = try {
                        TesdeckAdbManager.ensureConnected(applicationContext, 4500L)
                    } catch (_: Throwable) {
                        false
                    }

                    if (!adbConnected) {
                        val devOn = TesdeckAdbManager.isDeveloperOptionsEnabled(applicationContext)
                        val wifiAdbOn = TesdeckAdbManager.isWirelessDebuggingEnabled(applicationContext)
                        val reason = when {
                            !devOn -> "개발자 옵션이 꺼져 있습니다. 상단 '기기 연결 권한' 1단계를 먼저 완료해 주세요."
                            !wifiAdbOn -> "무선 디버깅이 꺼져 있습니다. Wi-Fi 연결 상태에서 'tesdeck 시작'을 1회 실행하면 이후 오프라인에서도 자동 시작됩니다."
                            else -> "무선 디버깅 페어링이 필요합니다. 상단 '무선 페어링 시작' 버튼을 눌러 6자리 코드를 입력해 주세요."
                        }
                        if (carAutoConnect) {
                            CarAutoConfig.saveLastAutoStatus(applicationContext, "자동 시작 실패: $reason")
                        }
                        fail(reason)
                        return@Thread
                    }

                    // Step 1: Launch UID 2000 daemon FIRST (while Wi-Fi / Wireless Debugging is still active!)
                    infoJson = TesdeckAdbManager.launchTesdeckDaemon(
                        applicationContext,
                        cfg,
                        certBytes,
                        certPass
                    )
                }

                daemonActive = true

                // Step 2: If triggered by Car Bluetooth, toggle Wi-Fi OFF / Mobile Data ON / Hotspot ON
                if (carAutoConnect) {
                    val autoCfg = CarAutoConfig.load(applicationContext)
                    val wifiAct = if (autoCfg.disableWifiOnConnect) "off" else null
                    val dataAct = if (autoCfg.enableDataOnConnect) "on" else null
                    val hotspotAct = if (autoCfg.enableHotspotOnConnect) "on" else null
                    if (wifiAct != null || dataAct != null || hotspotAct != null) {
                        val netRes = TesdeckAdbManager.applyDeviceNetwork(
                            applicationContext,
                            wifi = wifiAct,
                            data = dataAct,
                            hotspot = hotspotAct,
                            port = cfg.port
                        )
                        Log.i("tesdeck", "Car connect network apply: $netRes")
                        val netOk = netRes != null && netRes.contains("\"ok\":true")
                        carNetworkApplied = true
                        CarAutoConfig.saveLastAutoStatus(
                            applicationContext,
                            if (netOk) {
                                "승차 자동화 완료 (Wi-Fi/데이터/핫스팟 적용됨)"
                            } else {
                                "승차 자동화 일부 오류: ${netRes ?: "응답 없음"}"
                            }
                        )
                    } else {
                        carNetworkApplied = true
                        CarAutoConfig.saveLastAutoStatus(applicationContext, "승차 자동화 완료 (엔진 시작됨)")
                    }
                }

                // Step 3: Automatically turn on local VPN (7.7.7.7/32) whenever tesdeck starts
                val shouldEnableVpn = if (carAutoConnect) {
                    CarAutoConfig.load(applicationContext).enableVpnOnConnect
                } else {
                    cfg.enableLocalVpn
                }
                if (shouldEnableVpn && !TesdeckVpnService.state.value.active &&
                    VpnService.prepare(applicationContext) == null
                ) {
                    val vip = TlsCertManager.getVirtualIp(applicationContext)
                    TesdeckVpnService.start(applicationContext, vip)
                }

                markRunning(cfg, certBytes != null, infoJson)
            } catch (t: Throwable) {
                if (carAutoConnect) {
                    CarAutoConfig.saveLastAutoStatus(applicationContext, "자동 시작 오류: ${t.message}")
                }
                fail("엔진 시작 실패: ${t.message}")
            }
        }.start()
    }

    private fun performCarDisconnectCleanup(autoCfg: CarAutoConfig.Config) {
        Thread {
            try {
                // 1) Stop local VPN first
                if (TesdeckVpnService.state.value.active) {
                    TesdeckVpnService.stop(applicationContext)
                }
                // 2) Turn Hotspot OFF and restore Wi-Fi ON via UID 2000 daemon on loopback!
                val hotspotAct = if (autoCfg.enableHotspotOnConnect) "off" else null
                val wifiAct = if (autoCfg.restoreWifiOnDisconnect) "on" else null
                if (hotspotAct != null || wifiAct != null) {
                    val netRes = TesdeckAdbManager.applyDeviceNetwork(
                        applicationContext,
                        wifi = wifiAct,
                        hotspot = hotspotAct,
                        port = activePort
                    )
                    Log.i("tesdeck", "Car disconnect network restore: $netRes")
                }
                CarAutoConfig.saveLastAutoStatus(applicationContext, "하차 자동 복구 완료 (대기 모드 전환)")
            } catch (t: Throwable) {
                Log.w("tesdeck", "Car disconnect cleanup warning: ${t.message}")
            } finally {
                // 3) Put daemon into 0%-CPU Standby mode and stop foreground service cleanly
                shutdownAll(preserveError = false)
                mainHandler.post { stopSelf() }
            }
        }.start()
    }

    private fun markRunning(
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
        daemonActive = false
        _state.value = ServiceState(
            running = false,
            starting = false,
            statusMessage = "오류 발생",
            lastError = message
        )
        stopSelf()
    }

    private fun shutdownAll(preserveError: Boolean = false) {
        val wasActive = daemonActive
        val portToStop = activePort
        daemonActive = false
        carNetworkApplied = false

        // Always stop local VPN together when stopping tesdeck manually
        if (!preserveError && TesdeckVpnService.state.value.active) {
            TesdeckVpnService.stop(applicationContext)
        }

        if (!preserveError || wasActive) {
            Thread {
                try {
                    // Enter 0%-CPU Standby mode so offline Bluetooth automation works without Wi-Fi/ADB
                    TesdeckAdbManager.standbyDaemon(applicationContext, portToStop)
                } catch (_: Throwable) {
                }
            }.start()
        }

        if (!preserveError || _state.value.lastError == null) {
            _state.value = ServiceState(
                running = false,
                starting = false,
                statusMessage = "중지됨"
            )
        }
    }

    override fun onDestroy() {
        cancelPendingDisconnect()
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
