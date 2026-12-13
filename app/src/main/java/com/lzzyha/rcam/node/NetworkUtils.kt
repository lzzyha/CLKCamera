package com.lzzyha.rcam.node

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

object NetworkUtils {

    /** Best-effort IPv4 address of the interface that is currently serving clients. */
    fun localIpv4(): String? {
        val candidates = ArrayList<Pair<Int, String>>()
        try {
            for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                val priority = when {
                    name.startsWith("ap") -> 0   // softap interface
                    name.startsWith("wlan") -> 1
                    name.startsWith("swlan") -> 2
                    name.startsWith("eth") -> 4
                    else -> 3
                }
                for (address in Collections.list(nif.inetAddresses)) {
                    if (address is Inet4Address && !address.isLoopbackAddress && address.isSiteLocalAddress) {
                        candidates.add(priority to address.hostAddress.orEmpty())
                    }
                }
            }
        } catch (ignored: Exception) {
        }
        return candidates.sortedBy { it.first }.firstOrNull()?.second
    }
}