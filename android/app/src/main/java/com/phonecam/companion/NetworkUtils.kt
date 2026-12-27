package com.phonecam.companion

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Lists active IPv4 addresses on Hotspot, Wi-Fi, Tailscale, and other interfaces.
 */
object NetworkUtils {
    data class LocalAddress(
        val interfaceName: String,
        val ip: String,
        val label: String,
    )

    fun listLocalIpv4Addresses(): List<LocalAddress> {
        val result = mutableListOf<LocalAddress>()
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        } catch (_: Exception) {
            return emptyList()
        }

        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            val up = try {
                iface.isUp && !iface.isLoopback
            } catch (_: Exception) {
                continue
            }
            if (!up) continue

            val name = iface.name ?: continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    val ip = addr.hostAddress ?: continue
                    result.add(LocalAddress(name, ip, labelForInterface(name, ip)))
                }
            }
        }

        return result.sortedWith(compareBy({ priorityFor(it.interfaceName, it.ip) }, { it.interfaceName }, { it.ip }))
    }

    private fun labelForInterface(name: String, ip: String): String = when {
        name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("softap") -> "Hotspot"
        name.startsWith("wlan") -> "Wi-Fi"
        name.startsWith("tailscale") || (name.startsWith("tun") && ip.startsWith("100.")) -> "Tailscale"
        name.startsWith("rmnet") || name.startsWith("ccmni") -> "Mobile"
        else -> name
    }

    private fun priorityFor(name: String, ip: String): Int = when {
        name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("softap") -> 0
        name.startsWith("wlan") -> 1
        name.startsWith("tailscale") || (name.startsWith("tun") && ip.startsWith("100.")) -> 2
        name.startsWith("rmnet") || name.startsWith("ccmni") -> 4
        else -> 3
    }
}
