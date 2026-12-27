package com.mesh.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.InetSocketAddress

/** Bounded active scan of directly attached IPv4 LANs. A silent host cannot be enumerated. */
object LanScanner {
    /** All addresses assigned to this device, not only the interface selected for scanning.
     * A second Mesh installation has a different UUID but is still this same phone. */
    fun localIpv4Addresses(): Set<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapTo(mutableSetOf()) { it.hostAddress ?: "" }
    }.getOrDefault(emptySet())

    suspend fun scan(): List<String> = withContext(Dispatchers.IO) {
        val ownAddresses = localIpv4Addresses()
        val addresses = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
            .sortedByDescending { it.name.startsWith("wlan") || it.name.startsWith("ap") }
            .flatMap { iface -> iface.interfaceAddresses }
            .filter { it.address is Inet4Address && it.networkPrefixLength < 32 }
            .map { it.address.address.map { byte -> byte.toInt() and 255 } }
            .filter { (a, b) -> a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) }
            .distinctBy { it.take(3) }
            .take(2)
        val limiter = Semaphore(24)
        coroutineScope {
            addresses.flatMap { octets ->
                (1..254).filter { last ->
                    last != octets[3] && "${octets[0]}.${octets[1]}.${octets[2]}.$last" !in ownAddresses
                }.map { last ->
                    async {
                        limiter.withPermit {
                            val ip = "${octets[0]}.${octets[1]}.${octets[2]}.$last"
                            if (responds(ip)) ip else null
                        }
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    private fun responds(ip: String): Boolean {
        if (runCatching { InetAddress.getByName(ip).isReachable(250) }.getOrDefault(false)) return true
        for (port in intArrayOf(8009, 80, 445, 554)) {
            if (runCatching { Socket().use { it.connect(InetSocketAddress(ip, port), 180) } }.isSuccess)
                return true
        }
        return false
    }
}
