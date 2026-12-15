package com.tesdeck.app

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {
    data class Endpoint(val label: String, val ip: String)

    fun discoverIpv4Endpoints(): List<Endpoint> {
        val result = mutableListOf<Endpoint>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val label = when {
                            name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> "Hotspot ($name)"
                            name.startsWith("wlan") -> "Wi-Fi ($name)"
                            name.startsWith("tun") -> "VPN/Tailscale ($name)"
                            else -> name
                        }
                        result.add(Endpoint(label, ip))
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return result
    }
}
