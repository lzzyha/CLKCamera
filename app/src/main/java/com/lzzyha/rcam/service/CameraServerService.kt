package com.lzzyha.rcam.service

import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.lzzyha.rcam.ble.BleControlServer
import com.lzzyha.rcam.ble.BleProtocol
import com.lzzyha.rcam.core.ApiRoutes
import com.lzzyha.rcam.core.HttpServer
import com.lzzyha.rcam.core.MediaEntry
import com.lzzyha.rcam.node.CameraNodeBackend
import com.lzzyha.rcam.node.HotspotController
import com.lzzyha.rcam.node.MediaRepository
import com.lzzyha.rcam.node.NetworkUtils
import com.lzzyha.rcam.node.NodeState
import com.lzzyha.rcam.node.NsdAdvertiser
import com.lzzyha.rcam.node.Prefs
import com.lzzyha.rcam.node.TrashItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Foreground service that owns the camera, the HTTP server, mDNS and the softap.
 * Keeping all of this in one service means the node keeps running with the screen off.
 */
class CameraServerService : LifecycleService() {

    private lateinit var prefs: Prefs
    private var backend: CameraNodeBackend? = null
    private var server: HttpServer? = null
    private var nsd: NsdAdvertiser? = null
    private var ble: BleControlServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var started = false

    init {
        current = this
    }

    /** Live viewfinder hook used by [MainActivity]; null while the camera is busy recording. */
    fun attachPreview(surfaceProvider: androidx.camera.core.Preview.SurfaceProvider) {
        backend?.cameraState()?.attachPreview(surfaceProvider)
    }

    fun detachPreview() {
        backend?.cameraState()?.detachPreview()
    }

    fun takePhoto(): MediaEntry? = runCatching { backend?.capturePhoto() }.getOrNull()

    fun settings(): com.lzzyha.rcam.core.NodeSettings? = runCatching { backend?.settings() }.getOrNull()

    fun updateSettings(settings: com.lzzyha.rcam.core.NodeSettings) {
        runCatching { backend?.updateSettings(settings) }
    }

    /**
     * Explicit start/stop for the in-app shutter. A toggle that re-reads
     * [com.lzzyha.rcam.node.NodeState.recording] cannot work here: the UI clears that
     * flag first for instant feedback, so the service would see "not recording" and
     * start a second clip instead of stopping the running one (measured 2027-01-02:
     * tapping 停止 spawned a 60 s recording). HTTP and BLE already call
     * backend.startRecording()/stopRecording() directly; the cover UI does the same now.
     */
    fun startRecording(): Boolean = runCatching { backend?.startRecording() == true }.getOrDefault(false)

    fun stopRecording(): MediaEntry? = runCatching { backend?.stopRecording() }.getOrNull()

    fun switchLens(): String = runCatching { backend?.cameraState()?.switchLens() ?: "" }.getOrDefault("")

    fun hasFlash(): Boolean = runCatching { backend?.cameraState()?.hasFlash() == true }.getOrDefault(false)

    fun flashMode(): String = runCatching {
        backend?.cameraState()?.flashMode()?.key ?: "OFF"
    }.getOrDefault("OFF")

    fun nextFlashMode(): String = runCatching {
        backend?.cameraState()?.nextFlashMode()?.key ?: "OFF"
    }.getOrDefault("OFF")

    /** Direct selection from the on-camera flash menu (no cycling). */
    fun setFlashMode(key: String): String = runCatching {
        backend?.cameraState()?.setFlashMode(com.lzzyha.rcam.node.FlashMode.from(key))?.key ?: "OFF"
    }.getOrDefault("OFF")

    fun lastMedia(): MediaEntry? = runCatching { backend?.listMedia(0, 1)?.second?.firstOrNull() }.getOrNull()

    fun mediaFileOf(entry: MediaEntry): File? = runCatching { backend?.mediaFile(entry.id) }.getOrNull()

    fun mediaThumbOf(entry: MediaEntry): File? = runCatching { backend?.mediaThumb(entry.id) }.getOrNull()

    // ---- in-app gallery (GalleryPanel): list, open-by-uri, delete ----

    fun listMedia(offset: Int, limit: Int): Pair<Int, List<MediaEntry>> =
        runCatching { backend?.listMedia(offset, limit) }.getOrNull() ?: (0 to emptyList())

    /**
     * Uri the gallery can decode/render: a MediaStore content uri for system items,
     * a FileProvider uri for our own captures (also when the gallery permission is off).
     */
    fun mediaUri(entry: MediaEntry): android.net.Uri? {
        com.lzzyha.rcam.node.GalleryRepository.contentUri(entry.id)?.let { return it }
        val file = mediaFileOf(entry) ?: return null
        return runCatching {
            androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", file)
        }.getOrNull()
    }

    fun deleteMedia(entry: MediaEntry): Boolean =
        runCatching { backend?.deleteMedia(entry.id) ?: false }.getOrDefault(false)

    /** Collection-scoped uri for the system delete-consent dialog (see GalleryRepository). */
    fun deleteRequestUri(entry: MediaEntry): android.net.Uri? =
        com.lzzyha.rcam.node.GalleryRepository.deleteRequestUri(entry)

    // ---- recycle bin for the in-app gallery ----

    fun deleteForTrash(entry: MediaEntry): Boolean =
        runCatching { backend?.deleteForTrash(entry.id) ?: false }.getOrDefault(false)

    /** Copies [entry] into the bin (pending); returns null when the bytes cannot be read. */
    fun trashPrepare(entry: MediaEntry): TrashItem? =
        runCatching { backend?.trashPrepare(entry) }.getOrNull()

    fun trashCommit(item: TrashItem) { runCatching { backend?.trashCommit(item) } }

    fun trashAbort(item: TrashItem) { runCatching { backend?.trashAbort(item) } }

    fun listTrash(): List<TrashItem> =
        runCatching { backend?.listTrash() }.getOrNull() ?: emptyList()

    fun trashThumb(item: TrashItem): File? =
        runCatching { backend?.trashThumb(item) }.getOrNull()

    fun trashFile(item: TrashItem): File? =
        runCatching { backend?.trashFile(item) }.getOrNull()

    fun restoreTrash(item: TrashItem): Boolean =
        runCatching { backend?.restoreTrash(item) == true }.getOrDefault(false)

    fun restoreAllTrash(): Pair<Int, Int> =
        runCatching { backend?.restoreAllTrash() }.getOrNull() ?: (0 to 0)

    fun emptyTrash(): Int =
        runCatching { backend?.emptyTrash() }.getOrNull() ?: 0

    fun lensCount(): Int = runCatching { backend?.cameraState()?.lensCount() ?: 0 }.getOrDefault(0)

    fun zoomRange(): Pair<Float, Float>? = runCatching { backend?.cameraState()?.zoomRange() }.getOrNull()

    /** UI mode sync: "photo" | "video"; only video enables the 4K lens pin. */
    fun setCaptureKind(kind: String) { runCatching { backend?.setCaptureKind(kind) } }

    fun zoomRatio(): Float = runCatching { backend?.cameraState()?.currentZoom() ?: 1f }.getOrDefault(1f)

    fun setZoom(ratio: Float): Boolean =
        runCatching { backend?.cameraState()?.setZoom(ratio) == true }.getOrDefault(false)

    fun focusAt(x: Float, y: Float, lock: Boolean, viewW: Int = 0, viewH: Int = 0): Boolean =
        runCatching { backend?.cameraState()?.focusAt(x, y, lock, viewW, viewH) == true }.getOrDefault(false)

    /** UI path: the activity builds the point from PreviewView's own factory. */
    fun focusAtPoint(point: androidx.camera.core.MeteringPoint, lock: Boolean): Boolean =
        runCatching { backend?.cameraState()?.focusAtPoint(point, lock) == true }.getOrDefault(false)

    fun cancelFocus(): Boolean =
        runCatching { backend?.cameraState()?.cancelFocus() == true }.getOrDefault(false)

    fun focusLocked(): Boolean =
        runCatching { backend?.cameraState()?.focusLocked == true }.getOrDefault(false)

    fun evRange(): Pair<Float, Float> =
        runCatching { backend?.cameraState()?.evRange() }.getOrNull() ?: (0f to 0f)

    fun currentEv(): Float = runCatching { backend?.cameraState()?.currentEv() ?: 0f }.getOrDefault(0f)

    fun setEv(ev: Float): Boolean =
        runCatching { backend?.cameraState()?.setEv(ev) == true }.getOrDefault(false)

    // ---- node-driven interval / loop (shared by web, BLE and the on-device UI) ----

    fun startInterval(sec: Int): Boolean =
        runCatching { backend?.startInterval(sec) == true }.getOrDefault(false)

    fun stopInterval() { runCatching { backend?.stopInterval() } }

    fun intervalActive(): Boolean = runCatching { backend?.intervalActive() == true }.getOrDefault(false)

    fun startLoop(): Boolean = runCatching { backend?.startLoop() == true }.getOrDefault(false)

    fun stopLoop() { runCatching { backend?.stopLoop() } }

    fun loopActive(): Boolean = runCatching { backend?.loopActive() == true }.getOrDefault(false)

    // Wi-Fi switches (hotspot ↔ home router) change the address clients must use;
    // republish on any default-network change so the IP line/QR never go stale.
    private var netCallback: android.net.ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        Notifications.ensureChannel(this)
        startForegroundSafely(android.R.drawable.ic_menu_camera, "正在启动…")
        acquireWakeLock()
        runCatching {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) { refreshAddress() }
                override fun onLost(network: android.net.Network) { refreshAddress() }
                override fun onLinkPropertiesChanged(
                    network: android.net.Network,
                    lp: android.net.LinkProperties,
                ) { refreshAddress() }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        }
        lifecycleScope.launch { boot() }
    }

    private fun refreshAddress() {
        if (!started) return
        lifecycleScope.launch {
            delay(300)   // let LinkProperties settle before reading the new address
            publishState()
            updateNotification()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return Service.START_NOT_STICKY
            }
            ACTION_REFRESH_PIN -> {
                backend?.refreshPin()
                publishState()
            }
            ACTION_HOTSPOT_ON -> lifecycleScope.launch {
                withContext(Dispatchers.Default) { backend?.startHotspot() }
                publishState()
                updateNotification()
            }
            ACTION_HOTSPOT_OFF -> lifecycleScope.launch {
                withContext(Dispatchers.Default) { backend?.stopHotspot() }
                publishState()
                updateNotification()
            }
            ACTION_RESTART_SERVER -> if (started) {
                lifecycleScope.launch { restartServer() }
            }
        }
        return Service.START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    private suspend fun boot() = withContext(Dispatchers.Default) {
        try {
            NodeState.starting.value = true
            NodeState.running.value = false
            NodeState.error.value = ""

            val media = MediaRepository(File(externalMediaDir()))
            val hotspot = HotspotController(this@CameraServerService)
            val node = CameraNodeBackend(this@CameraServerService, prefs, media, hotspot)
            backend = node

            try {
                node.attachCamera(this@CameraServerService)
            } catch (t: Throwable) {
                Log.e(TAG, "camera start failed", t)
                NodeState.error.value = "相机启动失败：${t.message}"
            }

            val api = ApiRoutes(node, node.auth)
            val httpServer = startServer(node, api)
            node.setPort(httpServer.boundPort)
            server = httpServer

            nsd = NsdAdvertiser(this@CameraServerService).also { it.start(node.deviceName, httpServer.boundPort) }

            val bleServer = BleControlServer(this@CameraServerService, BleProtocol(node, node.auth))
            ble = bleServer
            val bleOk = runCatching { bleServer.start() }.getOrDefault(false)
            NodeState.bleOn.value = bleOk
            NodeState.bleError.value = if (bleOk) "" else bleServer.lastError
            if (!bleOk) Log.w(TAG, "BLE control unavailable: ${bleServer.lastError}")

            if (prefs.autoHotspot() && canUseWifiDirect()) {
                val state = hotspot.start()
                if (state.enabled) Log.i(TAG, "hotspot ${state.ssid} up at ${state.ip}")
            }

            started = true
            NodeState.starting.value = false
            NodeState.running.value = true
            NodeState.port.value = httpServer.boundPort
            publishState()
            updateNotification()
            // The softap interface may receive its address a moment later.
            lifecycleScope.launch {
                delay(2500)
                publishState()
                updateNotification()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startup failed", t)
            NodeState.error.value = t.message ?: t.javaClass.simpleName
            NodeState.starting.value = false
            NodeState.running.value = false
            updateNotification()
        }
    }

    private fun startServer(node: CameraNodeBackend, api: ApiRoutes): HttpServer {
        var lastError: Exception? = null
        val preferred = prefs.serverPort()
        for (candidate in preferred until preferred + 6) {
            val httpServer = if (candidate == preferred) {
                HttpServer(candidate) { request -> api.handle(request) }
            } else {
                val alternate = ApiRoutes(node, node.auth)
                HttpServer(candidate) { request -> alternate.handle(request) }
            }
            httpServer.logger = { message -> Log.d(TAG, message) }
            try {
                httpServer.start()
                return httpServer
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "port $candidate busy: ${e.message}")
            }
        }
        throw IllegalStateException("端口 $preferred 附近没有可用端口", lastError)
    }

    private suspend fun restartServer() = withContext(Dispatchers.Default) {
        runCatching { server?.stop() }
        val node = backend ?: return@withContext
        try {
            val api = ApiRoutes(node, node.auth)
            val httpServer = startServer(node, api)
            server = httpServer
            node.setPort(httpServer.boundPort)
        } catch (e: Exception) {
            NodeState.error.value = "端口占用：${e.message}"
        }
        publishState()
        updateNotification()
    }

    private fun publishState() {
        val node = backend ?: return
        NodeState.pin.value = node.auth.currentPin()
        NodeState.port.value = node.port
        NodeState.ip.value = NetworkUtils.localIpv4(this) ?: "-"
        NodeState.ips.value = NetworkUtils.allIpv4(this)
        val hot = node.hotspotState()
        NodeState.hotspotOn.value = hot.enabled
        NodeState.hotspotIp.value = hot.ip
        NodeState.ssid.value = hot.ssid
        NodeState.hotspotPassword.value = hot.password
        NodeState.qr.value = node.pairingQr()
        NodeState.qrWeb.value = node.webUiUrl()
        NodeState.qrWifi.value = node.wifiQrPayload()
        if (hot.message.isNotBlank() && !hot.enabled) NodeState.error.value = hot.message
    }

    private fun updateNotification() {
        val node = backend ?: return
        val text = if (NodeState.running.value) {
            val hot = node.hotspotState()
            val address = if (hot.enabled) "${hot.ip}:${node.port}" else "${NetworkUtils.localIpv4(this) ?: "-"}:${node.port}"
            "地址 $address · 配对码 ${node.auth.currentPin()}" + if (hot.enabled) " · 热点 ${hot.ssid}" else ""
        } else {
            "未运行：${NodeState.error.value}"
        }
        startForegroundSafely(android.R.drawable.ic_menu_camera, text)
    }

    private fun startForegroundSafely(icon: Int, text: String) {
        val notification = Notifications.build(
            this,
            getString(com.lzzyha.rcam.R.string.notification_title),
            text,
            allowStop = true,
        )
        notificationManager().notify(NOTIFICATION_ID, notification)
        val types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // 只声明 camera 类型：开机自启时 microphone 类型会被系统拒绝（要求前台eligibility），
            // 而录像配音默认关闭，录音权限有就够用。
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, types)
            clearForegroundError()
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: ${e.message}")
            // Android 15+ 对 microphone 类型要求很严，退回纯 camera 类型再来一次
            val retry = runCatching {
                ServiceCompat.startForeground(
                    this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
                )
            }
            if (retry.isSuccess) {
                clearForegroundError()
            } else {
                NodeState.error.value = "前台服务启动失败：${e.message}"
            }
        }
    }

    private fun clearForegroundError() {
        if (NodeState.error.value.startsWith("前台服务启动失败")) NodeState.error.value = ""
    }

    private fun notificationManager() = NotificationManagerCompat.from(this)

    private fun acquireWakeLock() {
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rcam:service").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun canUseWifiDirect(): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
            ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        else ->
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun externalMediaDir(): String {
        val dir = getExternalFilesDir("media") ?: File(filesDir, "media")
        dir.mkdirs()
        return dir.absolutePath
    }

    override fun onDestroy() {
        // 关闭 HTTP / 相机 / 热点都可能卡住主线程（点开关关服务时曾触发 ANR），放到后台线程拆。
        val http = server
        val mdns = nsd
        val bleServer = ble
        val node = backend
        server = null
        nsd = null
        ble = null
        backend = null
        started = false
        NodeState.running.value = false
        NodeState.recording.value = false
        NodeState.recordingSaving.value = false
        NodeState.bleOn.value = false
        NodeState.remoteCount.value = 0
        NodeState.remoteOn.value = false
        if (current === this) current = null
        runCatching {
            netCallback?.let {
                getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(it)
            }
        }
        netCallback = null
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
        Thread({
            runCatching { node?.shutdownWorkers() }
            runCatching { http?.stop() }
            runCatching { mdns?.stop() }
            runCatching { bleServer?.stop() }
            runCatching { node?.cameraState()?.shutdown() }
            runCatching { node?.stopHotspot() }
        }, "rcam-teardown").start()
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
    }

    companion object {
        private const val TAG = "RCam-Service"
        const val NOTIFICATION_ID = 1001

        @Volatile
        var current: CameraServerService? = null
            private set
        const val ACTION_STOP = "com.lzzyha.rcam.action.STOP"
        const val ACTION_REFRESH_PIN = "com.lzzyha.rcam.action.REFRESH_PIN"
        const val ACTION_RESTART_SERVER = "com.lzzyha.rcam.action.RESTART_SERVER"
        const val ACTION_HOTSPOT_ON = "com.lzzyha.rcam.action.HOTSPOT_ON"
        const val ACTION_HOTSPOT_OFF = "com.lzzyha.rcam.action.HOTSPOT_OFF"

        fun hotspot(context: Context, enable: Boolean) {
            val action = if (enable) ACTION_HOTSPOT_ON else ACTION_HOTSPOT_OFF
            runCatching { context.startService(Intent(context, CameraServerService::class.java).setAction(action)) }
        }

        fun refreshPin(context: Context) {
            runCatching { context.startService(Intent(context, CameraServerService::class.java).setAction(ACTION_REFRESH_PIN)) }
        }

        fun start(context: Context) {
            val intent = Intent(context, CameraServerService::class.java).setAction(ACTION_REFRESH_PIN)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, CameraServerService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }
    }
}