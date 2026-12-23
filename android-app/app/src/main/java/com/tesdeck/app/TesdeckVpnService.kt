package com.tesdeck.app

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * On-device local-only VpnService that binds a non-RFC1918 IPv4 address (e.g., 7.7.7.7/32)
 * to a local TUN interface so Linux routing table `local` (priority 0) delivers tethered
 * Tesla browser traffic straight to tesdeck's local server socket without touching regular
 * phone internet traffic (no 0.0.0.0/0 catch-all route).
 */
class TesdeckVpnService : VpnService() {

    data class VpnState(
        val active: Boolean = false,
        val virtualIp: String = DEFAULT_VIRTUAL_IP,
        val error: String? = null
    )

    companion object {
        const val DEFAULT_VIRTUAL_IP = "7.7.7.7"
        const val ACTION_START_VPN = "com.tesdeck.app.action.START_VPN"
        const val ACTION_STOP_VPN = "com.tesdeck.app.action.STOP_VPN"
        const val EXTRA_VIRTUAL_IP = "virtual_ip"

        private val _state = MutableStateFlow(VpnState())
        val state: StateFlow<VpnState> = _state.asStateFlow()

        fun start(context: Context, virtualIp: String) {
            val intent = Intent(context, TesdeckVpnService::class.java).apply {
                action = ACTION_START_VPN
                putExtra(EXTRA_VIRTUAL_IP, virtualIp)
            }
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, TesdeckVpnService::class.java).apply {
                action = ACTION_STOP_VPN
            }
            context.startService(intent)
        }

        fun isValidPublicStyleIpv4(ip: String): Boolean {
            val parts = ip.trim().split(".")
            if (parts.size != 4) return false
            val nums = parts.map { it.toIntOrNull() ?: return false }
            if (nums.any { it !in 0..255 }) return false
            if (nums[0] == 0 || nums[0] == 127 || nums[0] >= 224) return false
            // Warn/reject RFC1918 private blocks (Tesla browser blocks these)
            if (nums[0] == 10) return false
            if (nums[0] == 172 && nums[1] in 16..31) return false
            if (nums[0] == 192 && nums[1] == 168) return false
            if (nums[0] == 169 && nums[1] == 254) return false
            return true
        }
    }

    private var tunInterface: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_VPN -> {
                closeTun()
                _state.value = VpnState(active = false, virtualIp = _state.value.virtualIp, error = null)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_VPN -> {
                val virtualIp = intent.getStringExtra(EXTRA_VIRTUAL_IP)?.trim().orEmpty()
                    .ifEmpty { DEFAULT_VIRTUAL_IP }
                if (!isValidPublicStyleIpv4(virtualIp)) {
                    _state.value = VpnState(
                        active = false,
                        virtualIp = virtualIp,
                        error = "사설 IP(10/172.16/192.168)가 아닌 유효한 IPv4 주소(예: 7.7.7.7)를 입력해 주세요."
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }
                establishLocalTunnel(virtualIp)
            }
        }
        return START_STICKY
    }

    private fun establishLocalTunnel(virtualIp: String) {
        closeTun()
        try {
            val builder = Builder()
                .setSession("tesdeck Local Route ($virtualIp)")
                .setMtu(1500)
                .addAddress(virtualIp, 32)
                // Host-only /32 route: never intercepts normal phone internet traffic
                .addRoute(virtualIp, 32)

            val pfd = builder.establish()
            if (pfd == null) {
                _state.value = VpnState(
                    active = false,
                    virtualIp = virtualIp,
                    error = "VPN 권한이 승인되지 않았습니다."
                )
                stopSelf()
                return
            }
            tunInterface = pfd
            _state.value = VpnState(active = true, virtualIp = virtualIp, error = null)
        } catch (t: Throwable) {
            closeTun()
            _state.value = VpnState(
                active = false,
                virtualIp = virtualIp,
                error = "로컬 VPN 시작 실패: ${t.message}"
            )
            stopSelf()
        }
    }

    private fun closeTun() {
        try {
            tunInterface?.close()
        } catch (_: Throwable) {
        }
        tunInterface = null
    }

    override fun onRevoke() {
        closeTun()
        _state.value = VpnState(
            active = false,
            virtualIp = _state.value.virtualIp,
            error = "다른 VPN 앱 실행 또는 시스템 설정으로 로컬 VPN이 해제되었습니다."
        )
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        closeTun()
        super.onDestroy()
    }
}
