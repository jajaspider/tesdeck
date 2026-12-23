package com.tesdeck.app

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * Listens for target vehicle Bluetooth ACL connect/disconnect broadcasts and delegates
 * automated start/stop + Galaxy network toggles to TesdeckForegroundService.
 */
class CarBluetoothReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != BluetoothDevice.ACTION_ACL_CONNECTED &&
            action != BluetoothDevice.ACTION_ACL_DISCONNECTED
        ) {
            return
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
            null
        } ?: return

        if (!addr.equals(cfg.btAddress, ignoreCase = true)) {
            return
        }

        Log.i("tesdeck", "Car Bluetooth event: $action ($addr)")
        if (action == BluetoothDevice.ACTION_ACL_CONNECTED) {
            TesdeckForegroundService.onCarBluetoothConnected(context)
        } else {
            TesdeckForegroundService.onCarBluetoothDisconnected(context)
        }
    }
}
