package com.tvlink.tv

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object NetworkUtils {

    data class NetInfo(
        val primaryIp: String?,
        val allIps: List<String>,
        val broadcastAddresses: List<InetAddress>
    )

    fun getLocalNetworkInfo(): NetInfo {
        val ips = mutableListOf<String>()
        val broadcasts = LinkedHashSet<InetAddress>()

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val name = nif.name.lowercase()
                // Prefer wlan / eth / ap / tether interfaces, skip mobile data rmnet/ccmni if wifi exists
                val isPreferred = name.startsWith("wlan") ||
                    name.startsWith("eth") ||
                    name.startsWith("ap") ||
                    name.startsWith("swlan") ||
                    name.startsWith("en")

                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val hostAddr = addr.hostAddress ?: continue
                        if (isPreferred) {
                            ips.add(0, hostAddr)
                        } else {
                            ips.add(hostAddr)
                        }
                        ia.broadcast?.let { broadcasts.add(it) }
                    }
                }
            }
        } catch (_: Exception) {
        }

        try {
            broadcasts.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }

        return NetInfo(
            primaryIp = ips.firstOrNull(),
            allIps = ips.distinct(),
            broadcastAddresses = broadcasts.toList()
        )
    }
}
