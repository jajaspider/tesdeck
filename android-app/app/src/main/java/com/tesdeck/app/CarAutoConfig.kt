package com.tesdeck.app

import android.content.Context

/**
 * Persists Car Bluetooth Automation preferences and the user's last-used display preset
 * so automatic car-connect launches match their preferred resolution/DPI.
 */
object CarAutoConfig {
    private const val PREFS_NAME = "tesdeck_prefs"

    private const val KEY_AUTO_ENABLED = "car_auto_enabled"
    private const val KEY_BT_ADDRESS = "car_bt_address"
    private const val KEY_BT_NAME = "car_bt_name"
    private const val KEY_DISABLE_WIFI = "car_disable_wifi"
    private const val KEY_ENABLE_DATA = "car_enable_data"
    private const val KEY_ENABLE_HOTSPOT = "car_enable_hotspot"
    private const val KEY_ENABLE_VPN = "car_enable_vpn"
    private const val KEY_RESTORE_WIFI = "car_restore_wifi"
    private const val KEY_DISCONNECT_DELAY_SEC = "car_disconnect_delay_sec"
    private const val KEY_LAST_AUTO_STATUS = "car_last_auto_status"

    private const val KEY_PRESET_INDEX = "server_preset_index"
    private const val KEY_PORT = "server_port"
    private const val KEY_WIDTH = "server_width"
    private const val KEY_HEIGHT = "server_height"
    private const val KEY_DPI = "server_dpi"
    private const val KEY_FPS = "server_fps"
    private const val KEY_BITRATE = "server_bitrate"
    private const val KEY_MIRROR = "server_mirror"
    private const val KEY_DECOR = "server_decor"

    data class Config(
        val enabled: Boolean = false,
        val btAddress: String = "",
        val btName: String = "",
        val disableWifiOnConnect: Boolean = true,
        val enableDataOnConnect: Boolean = true,
        val enableHotspotOnConnect: Boolean = true,
        val enableVpnOnConnect: Boolean = true,
        val restoreWifiOnDisconnect: Boolean = true,
        val disconnectDelaySec: Int = 10
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(context: Context): Config {
        val p = prefs(context)
        return Config(
            enabled = p.getBoolean(KEY_AUTO_ENABLED, false),
            btAddress = p.getString(KEY_BT_ADDRESS, "") ?: "",
            btName = p.getString(KEY_BT_NAME, "") ?: "",
            disableWifiOnConnect = p.getBoolean(KEY_DISABLE_WIFI, true),
            enableDataOnConnect = p.getBoolean(KEY_ENABLE_DATA, true),
            enableHotspotOnConnect = p.getBoolean(KEY_ENABLE_HOTSPOT, true),
            enableVpnOnConnect = p.getBoolean(KEY_ENABLE_VPN, true),
            restoreWifiOnDisconnect = p.getBoolean(KEY_RESTORE_WIFI, true),
            disconnectDelaySec = p.getInt(KEY_DISCONNECT_DELAY_SEC, 10).coerceIn(3, 60)
        )
    }

    fun save(context: Context, cfg: Config) {
        prefs(context).edit()
            .putBoolean(KEY_AUTO_ENABLED, cfg.enabled)
            .putString(KEY_BT_ADDRESS, cfg.btAddress.trim())
            .putString(KEY_BT_NAME, cfg.btName.trim())
            .putBoolean(KEY_DISABLE_WIFI, cfg.disableWifiOnConnect)
            .putBoolean(KEY_ENABLE_DATA, cfg.enableDataOnConnect)
            .putBoolean(KEY_ENABLE_HOTSPOT, cfg.enableHotspotOnConnect)
            .putBoolean(KEY_ENABLE_VPN, cfg.enableVpnOnConnect)
            .putBoolean(KEY_RESTORE_WIFI, cfg.restoreWifiOnDisconnect)
            .putInt(KEY_DISCONNECT_DELAY_SEC, cfg.disconnectDelaySec.coerceIn(3, 60))
            .apply()
    }

    fun saveLastServerConfig(context: Context, presetIndex: Int, cfg: TesdeckForegroundService.ServerConfig) {
        prefs(context).edit()
            .putInt(KEY_PRESET_INDEX, presetIndex)
            .putInt(KEY_PORT, cfg.port)
            .putInt(KEY_WIDTH, cfg.width)
            .putInt(KEY_HEIGHT, cfg.height)
            .putInt(KEY_DPI, cfg.dpi)
            .putInt(KEY_FPS, cfg.fps)
            .putInt(KEY_BITRATE, cfg.bitrate)
            .putBoolean(KEY_MIRROR, cfg.mirror)
            .putBoolean(KEY_DECOR, cfg.decor)
            .apply()
    }

    fun loadLastPresetIndex(context: Context): Int =
        prefs(context).getInt(KEY_PRESET_INDEX, 0)

    fun saveLastAutoStatus(context: Context, message: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        prefs(context).edit().putString(KEY_LAST_AUTO_STATUS, "[$ts] $message").apply()
    }

    fun getLastAutoStatus(context: Context): String =
        prefs(context).getString(KEY_LAST_AUTO_STATUS, "") ?: ""

    fun loadLastServerConfig(context: Context): TesdeckForegroundService.ServerConfig {
        val p = prefs(context)
        return TesdeckForegroundService.ServerConfig(
            port = p.getInt(KEY_PORT, 8080),
            tlsPort = TlsCertManager.getTlsPort(context),
            width = p.getInt(KEY_WIDTH, 1600),
            height = p.getInt(KEY_HEIGHT, 1000),
            dpi = p.getInt(KEY_DPI, 200),
            fps = p.getInt(KEY_FPS, 30),
            bitrate = p.getInt(KEY_BITRATE, 4_000_000),
            mirror = p.getBoolean(KEY_MIRROR, false),
            decor = p.getBoolean(KEY_DECOR, false)
        )
    }
}
