package com.lzzyha.rcam.node

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import com.lzzyha.rcam.core.HotspotState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Turns the phone into its own access point so a remote phone can join it without
 * any router in between. LocalOnlyHotspot needs no admin UI and no tethering plan.
 */
class HotspotController(context: Context) {

    private val appContext = context.applicationContext
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var startLatch: CountDownLatch? = null

    @Volatile
    private var state = HotspotState(false)

    fun current(): HotspotState = state

    fun start(): HotspotState {
        reservation?.let { return state }
        if (!wifiManager.isWifiEnabled) {
            // Wi-Fi must be on for softap to work even though it is not joined to a network.
            @Suppress("DEPRECATION")
            runCatching { wifiManager.isWifiEnabled = true }
        }
        val latch = CountDownLatch(1)
        startLatch = latch
        val result = AtomicReference(HotspotState(false, message = "热点启动中…"))
        val handler = Handler(Looper.getMainLooper())
        try {
            wifiManager.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                    reservation = res
                    val config = res.wifiConfiguration
                    val ssid = config?.SSID?.trim('"').orEmpty()
                    val password = config?.preSharedKey.orEmpty()
                    state = HotspotState(true, ssid, password, "", "热点已开启，请让手机连接该 Wi-Fi")
                    result.set(state)
                    latch.countDown()
                    Thread({
                        val ip = waitForHotspotIp()
                        if (ip.isNotBlank() && reservation != null) {
                            state = state.copy(ip = ip)
                        }
                    }, "rcam-hotspot-ip").start()
                }

                override fun onStopped() {
                    reservation = null
                    state = HotspotState(false, message = "热点已关闭")
                    latch.countDown()
                }

                override fun onFailed(reason: Int) {
                    state = HotspotState(false, message = "热点开启失败（$reason），可改用同一路由器连接")
                    result.set(state)
                    latch.countDown()
                }
            }, handler)
        } catch (e: SecurityException) {
            state = HotspotState(false, message = "缺少附近设备/位置权限：${e.message}")
            return state
        } catch (e: Exception) {
            state = HotspotState(false, message = "热点开启失败：${e.message}")
            return state
        }
        latch.await(25, TimeUnit.SECONDS)
        state = result.get()
        startLatch = null
        return state
    }

    fun stop(): HotspotState {
        runCatching { reservation?.close() }
        reservation = null
        state = HotspotState(false, message = "热点已关闭")
        return state
    }

    /**
     * The AP interface gets its address a moment after the callback fires. This runs on a
     * worker thread, so blocking here does not stall the main thread.
     */
    private fun waitForHotspotIp(): String {
        repeat(30) {
            val ip = NetworkUtils.hotspotIpv4(appContext)
            if (!ip.isNullOrBlank()) return ip
            Thread.sleep(300)
        }
        return ""
    }
}