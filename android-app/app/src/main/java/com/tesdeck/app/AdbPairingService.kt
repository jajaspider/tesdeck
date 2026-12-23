package com.tesdeck.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Foreground helper service that watches for Android 11+ Wireless Debugging pairing ports via mDNS
 * (_adb-tls-pairing._tcp) and surfaces a Direct Reply notification so the user can enter the
 * 6-digit pairing code directly from the notification shade without leaving Settings.
 */
class AdbPairingService : Service() {

    data class PairingState(
        val active: Boolean = false,
        val discoveredHost: String = "",
        val discoveredPort: Int = 0,
        val statusMessage: String = "",
        val lastError: String? = null,
        val pairedSuccess: Boolean = false
    )

    companion object {
        private const val CHANNEL_ID = "tesdeck_adb_pairing"
        private const val NOTIFICATION_ID = 1003
        private const val KEY_PAIRING_CODE = "key_pairing_code"

        const val ACTION_START = "com.tesdeck.app.action.PAIRING_START"
        const val ACTION_STOP = "com.tesdeck.app.action.PAIRING_STOP"
        const val ACTION_SUBMIT_CODE = "com.tesdeck.app.action.PAIRING_SUBMIT"

        private val _state = MutableStateFlow(PairingState())
        val state: StateFlow<PairingState> = _state.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, AdbPairingService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AdbPairingService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var pairingMdns: AdbMdns? = null
    @Volatile
    private var currentHost: String = "127.0.0.1"
    @Volatile
    private var currentPort: Int = 0

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopDiscovery()
                _state.value = PairingState(active = false)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SUBMIT_CODE -> {
                val reply = RemoteInput.getResultsFromIntent(intent)
                val code = reply?.getCharSequence(KEY_PAIRING_CODE)?.toString()?.trim().orEmpty()
                handlePairingCode(code)
                return START_NOT_STICKY
            }
            else -> {
                currentPort = 0
                _state.value = PairingState(
                    active = true,
                    statusMessage = "무선 디버깅 페어링 화면 대기 중..."
                )
                startForegroundCompat(buildWaitingNotification())
                startDiscovery()
                return START_NOT_STICKY
            }
        }
    }

    private fun startDiscovery() {
        stopDiscovery()
        try {
            val mdns = AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { hostAddress, port ->
                if (port <= 0) return@AdbMdns
                val host = hostAddress?.hostAddress ?: "127.0.0.1"
                currentHost = host
                currentPort = port
                _state.value = PairingState(
                    active = true,
                    discoveredHost = host,
                    discoveredPort = port,
                    statusMessage = "페어링 포트 감지됨 ($host:$port) — 상단 알림에 6자리 코드를 입력하세요"
                )
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIFICATION_ID, buildReplyNotification(host, port))
            }
            pairingMdns = mdns
            mdns.start()
        } catch (t: Throwable) {
            _state.value = PairingState(
                active = false,
                lastError = "페어링 탐색 시작 실패: ${t.message}"
            )
            stopSelf()
        }
    }

    private fun stopDiscovery() {
        try {
            pairingMdns?.stop()
        } catch (_: Throwable) {
        }
        pairingMdns = null
    }

    private fun handlePairingCode(code: String) {
        val port = currentPort
        val host = currentHost
        if (code.length < 6 || port <= 0) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(
                NOTIFICATION_ID,
                buildResultNotification("페어링 실패", "6자리 숫자를 정확히 입력해 주세요.", isError = true)
            )
            return
        }

        _state.value = _state.value.copy(statusMessage = "페어링 진행 중 ($host:$port)...")
        Thread {
            try {
                val paired = TesdeckAdbManager.pairDevice(applicationContext, host, port, code)
                if (paired) {
                    TesdeckAdbManager.ensureConnected(applicationContext, 3000L)
                    stopDiscovery()
                    _state.value = PairingState(
                        active = false,
                        pairedSuccess = true,
                        statusMessage = "무선 디버깅 페어링 완료! 이제 tesdeck을 바로 시작할 수 있습니다."
                    )
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(
                        NOTIFICATION_ID + 1,
                        buildResultNotification(
                            "tesdeck 무선 페어링 완료",
                            "이제 tesdeck 앱으로 돌아가 'tesdeck 시작'을 눌러주세요.",
                            isError = false
                        )
                    )
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    _state.value = _state.value.copy(
                        lastError = "페어링 코드가 일치하지 않습니다. 새 코드로 다시 시도해 주세요."
                    )
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(NOTIFICATION_ID, buildReplyNotification(host, port))
                }
            } catch (t: Throwable) {
                _state.value = _state.value.copy(
                    lastError = "페어링 오류: ${t.message}"
                )
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIFICATION_ID, buildReplyNotification(host, port))
            }
        }.start()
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

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            "tesdeck 무선 디버깅 페어링",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Android 무선 디버깅 6자리 페어링 코드 입력 알림"
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildWaitingNotification(): Notification {
        val stopPending = PendingIntent.getService(
            this,
            10,
            Intent(this, AdbPairingService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("페어링 서비스 탐색 중...")
            .setContentText("개발자 옵션 → 무선 디버깅 → '페어링 코드로 기기 페어링'을 눌러주세요")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "개발자 옵션 → 무선 디버깅 → '페어링 코드로 기기 페어링'을 누르면 여기에 6자리 입력창이 자동으로 뜹니다."
                )
            )
            .setOngoing(true)
            .addAction(0, "취소", stopPending)
            .build()
    }

    private fun buildReplyNotification(host: String, port: Int): Notification {
        val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
            .setLabel("6자리 페어링 코드")
            .build()

        val replyIntent = Intent(this, AdbPairingService::class.java).apply {
            action = ACTION_SUBMIT_CODE
        }
        val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val replyPending = PendingIntent.getService(this, 11, replyIntent, replyFlags)

        val replyAction = NotificationCompat.Action.Builder(
            0,
            "6자리 페어링 코드 입력",
            replyPending
        ).addRemoteInput(remoteInput).build()

        val stopPending = PendingIntent.getService(
            this,
            10,
            Intent(this, AdbPairingService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("페어링 서비스 발견됨 ($port)")
            .setContentText("여기를 눌러 화면의 6자리 페어링 코드를 입력하세요")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .addAction(replyAction)
            .addAction(0, "취소", stopPending)
            .build()
    }

    private fun buildResultNotification(title: String, body: String, isError: Boolean): Notification {
        val openPending = PendingIntent.getActivity(
            this,
            12,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setPriority(if (isError) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openPending)
            .build()
    }

    override fun onDestroy() {
        stopDiscovery()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
