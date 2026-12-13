package com.lzzyha.rcam.node

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log

/** Advertises `_rcam._tcp` so program B can find the camera by name on the same Wi-Fi. */
class NsdAdvertiser(context: Context) {

    private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var listener: NsdManager.RegistrationListener? = null

    fun start(serviceName: String, port: Int) {
        stop()
        val info = NsdServiceInfo().apply {
            this.serviceName = serviceName.take(40)
            this.serviceType = "_rcam._tcp"
            this.port = port
        }
        val registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed: $errorCode")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS unregistration failed: $errorCode")
            }
        }
        listener = registration
        runCatching { nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration) }
            .onFailure { Log.w(TAG, "mDNS unavailable: ${it.message}") }
    }

    fun stop() {
        val current = listener ?: return
        listener = null
        runCatching { nsdManager.unregisterService(current) }
    }

    companion object {
        private const val TAG = "RCam-Nsd"
    }
}