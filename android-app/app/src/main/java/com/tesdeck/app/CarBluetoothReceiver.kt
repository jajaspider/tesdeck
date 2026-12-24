package com.tesdeck.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Listens for target vehicle Bluetooth connect/disconnect broadcasts across ACL, A2DP, and HFP
 * profiles and delegates automated start/stop + Galaxy network toggles to TesdeckForegroundService.
 */
class CarBluetoothReceiver : BroadcastReceiver() {

    companion object {
        private const val ALERT_CHANNEL_ID = "tesdeck_auto_alert_channel"
        private const val ALERT_NOTIF_ID = 1009
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return

        val isConnectedEvent: Boolean = when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> true
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> false
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                when (state) {
                    BluetoothProfile.STATE_CONNECTED -> true
                    BluetoothProfile.STATE_DISCONNECTED -> false
                    else -> return
                }
            }
            else -> return
        }

        val cfg = CarAutoConfig.load(context)
        if (!cfg.enabled || cfg.btAddress.isBlank()) {
            return
        }

        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

        val addr = try {
            device?.address
        } catch (_: SecurityException) {
            CarAutoConfig.saveLastAutoStatus(context, "오류: 블루투스 '근처 기기' 권한 없음")
            null
        } ?: return

        if (!addr.equals(cfg.btAddress, ignoreCase = true)) {
            return
        }

        val eventTag = action.substringAfterLast('.')
        Log.i("tesdeck", "Car Bluetooth event: $eventTag connected=$isConnectedEvent ($addr)")

        try {
            if (isConnectedEvent) {
                CarAutoConfig.saveLastAutoStatus(context, "차량 연결 감지 ($eventTag) · 자동 시작 요청")
                TesdeckForegroundService.onCarBluetoothConnected(context)
            } else {
                CarAutoConfig.saveLastAutoStatus(context, "차량 연결 해제 감지 ($eventTag)")
                TesdeckForegroundService.onCarBluetoothDisconnected(context)
            }
        } catch (t: Throwable) {
            Log.e("tesdeck", "Failed to start foreground service from BT receiver: ${t.message}", t)
            CarAutoConfig.saveLastAutoStatus(
                context,
                "백그라운드 시작 차단됨 — '배터리 최적화 제외'를 허용해 주세요 (${t.javaClass.simpleName})"
            )
            postBackgroundBlockedNotification(context)
        }
    }

    private fun postBackgroundBlockedNotification(context: Context) {
        try {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        ALERT_CHANNEL_ID,
                        "tesdeck 차량 자동화 알림",
                        NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pi = PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notif = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("차량 자동 시작이 배터리 절전에 차단됨")
                .setContentText("눌러서 tesdeck을 열고 '배터리 최적화 제외'를 허용해 주세요.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(ALERT_NOTIF_ID, notif)
        } catch (_: Throwable) {
        }
    }
}
