package com.lzzyha.rcam.node

import android.content.Context
import android.net.ConnectivityManager
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

object NetworkUtils {

    private data class Candidate(val name: String, val ip: String, val priority: Int)

    /**
     * IPv4 clients should use: the station (Wi-Fi) interface when connected, else
     * any private IPv4. The active network must win over interface enumeration
     * order — vivo keeps a stale address on the old hotspot interface (wlan2)
     * after switching back to station mode, and enumeration would pick it first.
     */
    fun localIpv4(context: Context? = null): String? {
        if (context != null) {
            stationIpv4(context)?.let { return it }
        }
        return pick(stationInterface = null, preferHotspot = false)
    }

    /** IPv4 of the active network's interface, straight from LinkProperties. */
    private fun stationIpv4(context: Context): String? = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val lp = cm?.getLinkProperties(cm.activeNetwork)
        lp?.linkAddresses
            ?.map { it.address }
            ?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress
    } catch (ignored: Exception) {
        null
    }

    /**
     * IPv4 address of the softap interface, which is what hotspot clients must use.
     * On many phones the AP lives on a second wlan interface (e.g. wlan2) while the
     * station connection stays on wlan0, so the station interface has to be skipped.
     */
    fun hotspotIpv4(context: Context? = null): String? =
        pick(stationInterface = context?.let { stationInterface(it) }, preferHotspot = true)

    private fun stationInterface(context: Context): String? = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm?.let { it.getLinkProperties(it.activeNetwork)?.interfaceName }
    } catch (ignored: Exception) {
        null
    }

    /** Every private IPv4 on the device, station interface first. */
    fun allIpv4(context: Context? = null): List<String> {
        val station = context?.let { stationInterface(it) }
        val candidates = collect()
        val ranked = candidates.sortedWith(
            compareBy<Candidate> { if (station != null && it.name == station) 0 else 1 }
                .thenBy { it.priority },
        )
        return ranked.map { it.ip }.distinct()
    }

    private fun collect(): List<Candidate> {
        val candidates = ArrayList<Candidate>()
        try {
            for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                val priority = when {
                    name.startsWith("ap") || name.startsWith("softap") -> 0
                    name.startsWith("wlan") -> 1
                    name.startsWith("swlan") -> 2
                    name.startsWith("eth") -> 4
                    else -> 3
                }
                for (address in Collections.list(nif.inetAddresses)) {
                    if (address is Inet4Address && !address.isLoopbackAddress && address.isSiteLocalAddress) {
                        candidates.add(Candidate(name, address.hostAddress.orEmpty(), priority))
                    }
                }
            }
        } catch (ignored: Exception) {
        }
        return candidates
    }

    private fun pick(stationInterface: String?, preferHotspot: Boolean): String? {
        val candidates = collect()
        if (candidates.isEmpty()) return null

        val ranked = candidates.sortedWith(
            compareBy<Candidate> { if (preferHotspot && stationInterface != null && it.name == stationInterface) 1 else 0 }
                .thenBy { it.priority },
        )
        return ranked.first().ip
    }
}