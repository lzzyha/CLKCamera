package com.lzzyha.rcam.node

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.lifecycle.LifecycleOwner
import com.lzzyha.rcam.BuildConfig
import com.lzzyha.rcam.core.AuthManager
import com.lzzyha.rcam.core.DeviceInfo
import com.lzzyha.rcam.core.Frame
import com.lzzyha.rcam.core.HotspotState
import com.lzzyha.rcam.core.MediaEntry
import com.lzzyha.rcam.core.NodeBackend
import com.lzzyha.rcam.core.NodeSettings
import com.lzzyha.rcam.core.StatusInfo
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicLong

class CameraNodeBackend(
    private val context: Context,
    val prefs: Prefs,
    val media: MediaRepository,
    private val hotspot: HotspotController,
) : NodeBackend {

    val auth = AuthManager(prefs)

    private val frameSeq = AtomicLong(0)
    private val frameCounter = AtomicLong(0)

    /** Copies finished clips into MediaStore without blocking the capture path. */
    private val publishExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "rcam-gallery").apply { isDaemon = true }
    }

    @Volatile
    private var frame: Frame? = null

    @Volatile
    private var camera: CameraController? = null

    @Volatile
    private var recordingFile: File? = null

    @Volatile
    private var recordingStartedAt = 0L

    @Volatile
    var port: Int = prefs.serverPort()
        private set

    private var settingsCache: NodeSettings = prefs.loadSettings()

    val deviceId: String = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        ?: "unknown"

    val deviceName: String = (Build.MODEL ?: "RCam").replace(' ', '_')

    fun attachCamera(owner: LifecycleOwner) {
        val controller = CameraController(
            context = context,
            lifecycleOwner = owner,
            frameSink = { bytes ->
                frameSeq.incrementAndGet()
                frameCounter.incrementAndGet()
                frame = Frame(bytes, frameSeq.get())
                NodeState.frameCount.value = frameCounter.get()
            },
            errorSink = { message -> NodeState.error.value = message },
        )
        controller.settings = settingsCache
        camera = controller
        controller.start()
    }

    fun setPort(newPort: Int) {
        port = newPort
    }

    fun cameraState(): CameraController? = camera

    /** Debug builds override this via [createDebugProbe]; release keeps the 404 stub. */
    override fun debugProbe(): com.lzzyha.rcam.core.DebugProbe =
        com.lzzyha.rcam.debug.DebugProbeFactory.create(context, this)

    override val appVersion: String = BuildConfig.VERSION_NAME

    override fun deviceInfo(): DeviceInfo {
        val hot = hotspot.current()
        return DeviceInfo(
            deviceId = deviceId,
            deviceName = deviceName,
            model = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            androidVersion = Build.VERSION.RELEASE ?: "?",
            appVersion = appVersion,
            port = port,
            ip = hot.ip.ifBlank { NetworkUtils.localIpv4(context) ?: "0.0.0.0" },
            wifiMode = if (hot.enabled) "hotspot" else "wifi",
            ssid = hot.ssid,
        )
    }

    override fun status(): StatusInfo {
        val controller = camera
        // Judge by the user-visible recording state and require a live start timestamp,
        // so a stale recordingStartedAt can never turn into a bogus multi-hour value.
        val recording = NodeState.recording.value && controller?.isRecording == true
        return StatusInfo(
            state = if (recording) "recording" else "idle",
            recordingMs = if (recording && recordingStartedAt > 0)
                SystemClock.elapsedRealtime() - recordingStartedAt else 0,
            batteryPercent = batteryPercent(),
            storageFreeBytes = storageFreeBytes(),
            previewFrames = frameCounter.get(),
            lastError = controller?.lastError ?: NodeState.error.value,
            remoteCount = NodeState.remoteCount.value,
            loopActive = loopJob != null,
            loopSegments = loopFinished,
            loopSec = settingsCache.loopSec,
            previewLive = controller?.remotePreviewLive ?: true,
        )
    }

    /** Stops background capture jobs; called from service teardown. */
    fun shutdownWorkers() {
        stopLoop()
        stopInterval()
        workerExecutor.shutdownNow()
        publishExecutor.shutdownNow()
    }

    override fun currentFrame(): Frame? = frame

    override fun capturePhoto(): MediaEntry {
        val controller = camera ?: throw IllegalStateException("camera is not ready")
        if (controller.isRecording) throw IllegalStateException("cannot take a photo while recording")
        if (loopJob != null) throw IllegalStateException("循环录像中不能拍照")
        // Tell the on-device preview to flash, whoever pressed the shutter.
        NodeState.photoTick.value = NodeState.photoTick.value + 1
        val file = media.newPhotoFile()
        controller.capturePhoto(file)
        media.refresh()
        // Photos are small: publish synchronously so the system gallery has it by the
        // time the remote side shows the thumbnail.
        runCatching { GalleryPublisher.publish(context, file) }
        return media.entry(file.name) ?: throw IllegalStateException("photo written but not readable")
    }

    override fun startRecording(): Boolean {
        val controller = camera ?: throw IllegalStateException("camera is not ready")
        if (loopJob != null) throw IllegalStateException("循环录像进行中，先停止循环录像")
        if (NodeState.recording.value && controller.isRecording) return true
        stopInterval()
        val file = media.newVideoFile()
        controller.startRecording(file)
        recordingFile = file
        recordingStartedAt = SystemClock.elapsedRealtime()
        NodeState.recordingSaving.value = false
        NodeState.recording.value = true
        return true
    }

    override fun stopRecording(): MediaEntry? {
        val controller = camera ?: throw IllegalStateException("camera is not ready")
        if (loopJob != null) throw IllegalStateException("循环录像中，请用循环录像停止")
        // Flip the UI immediately: the badge disappears and the button shows "saving"
        // while CameraX finalizes the file, instead of looking frozen.
        NodeState.recording.value = false
        NodeState.recordingSaving.value = true
        try {
            val duration = controller.stopRecording()
            val file = recordingFile ?: return null
            recordingFile = null
            recordingStartedAt = 0L
            media.refresh()
            val entry = media.entry(file.name) ?: return null
            // Clips can be large; copy into the gallery off the request path.
            publishExecutor.execute { runCatching { GalleryPublisher.publish(context, file) } }
            return entry.copy(durationMs = if (entry.durationMs > 0) entry.durationMs else duration)
        } finally {
            NodeState.recordingSaving.value = false
        }
    }

    private val gallery = GalleryRepository(context, media.thumbDir())

    /** In-app recycle bin: deleted items land here first and can be restored. */
    private val trash = TrashRepository(File(context.filesDir, "trash"))

    override fun listMedia(offset: Int, limit: Int): Pair<Int, List<MediaEntry>> =
        if (gallery.available()) gallery.list(offset, limit) else media.list(offset, limit)

    override fun mediaEntry(id: String): MediaEntry? =
        if (id.startsWith(GalleryRepository.PREFIX)) gallery.entry(id) else media.entry(id)

    override fun mediaFile(id: String): File? =
        if (id.startsWith(GalleryRepository.PREFIX)) null else media.file(id)

    override fun mediaThumb(id: String): File? =
        if (id.startsWith(GalleryRepository.PREFIX)) gallery.thumb(id) else media.thumb(id)

    override fun mediaLength(id: String): Long? =
        if (id.startsWith(GalleryRepository.PREFIX)) gallery.length(id) else media.file(id)?.length()

    override fun mediaStream(id: String): java.io.InputStream? =
        if (id.startsWith(GalleryRepository.PREFIX)) gallery.openStream(id) else media.file(id)?.inputStream()

    override fun mediaEtag(id: String): String? =
        if (id.startsWith(GalleryRepository.PREFIX)) gallery.etag(id) else null

    override fun isSystemMedia(id: String): Boolean = id.startsWith(GalleryRepository.PREFIX)

    override fun galleryAvailable(): Boolean = gallery.available()

    override fun lastCapture(): MediaEntry? = media.list(0, 1).second.firstOrNull()

    override fun deleteMedia(id: String): Boolean {
        if (id.startsWith(GalleryRepository.PREFIX)) {
            val entry = gallery.entry(id)
            if (!gallery.ownedByUs(id)) return false
            val removed = gallery.delete(id)
            // Our own captures also have a private copy; drop it so the album stays honest.
            if (removed && entry != null) runCatching { media.delete(entry.name) }
            return removed
        }
        val removed = media.delete(id)
        // Keep the system gallery in sync: drop the copy we published for this capture.
        if (removed) runCatching { GalleryPublisher.remove(context, id) }
        return removed
    }

    /**
     * Removal used by the on-device gallery (into the recycle bin). Same as [deleteMedia]
     * for our own captures, but it also deletes MediaStore rows created by other apps
     * when the MANAGE_MEDIA app-op has been granted — the kiosk watchdog sets it, because
     * the stock delete-consent dialog cannot be operated on the flipped cover panel.
     * Without the app-op MediaProvider refuses and the caller falls back to that dialog.
     */
    fun deleteForTrash(id: String): Boolean {
        if (!id.startsWith(GalleryRepository.PREFIX)) return deleteMedia(id)
        if (gallery.ownedByUs(id)) return deleteMedia(id)
        return gallery.delete(id)
    }

    // ---------------------------------------------------------------- recycle bin

    /**
     * Step 1 of a trashed delete: copy the item's bytes into the recycle bin without
     * touching the original yet. The copy stays pending (".part") until [trashCommit];
     * call [trashAbort] if the original could not be removed.
     */
    fun trashPrepare(entry: MediaEntry): TrashItem? {
        val system = entry.id.startsWith(GalleryRepository.PREFIX)
        val source = if (system) gallery.openStream(entry.id) else media.file(entry.id)?.inputStream()
        // For system rows remember where the file lived so a restore can put it back.
        val relativePath = if (system) gallery.relativePath(entry.id).orEmpty() else ""
        val privateName = when {
            system -> if (gallery.ownedByUs(entry.id) && media.file(entry.name) != null) entry.name else null
            else -> entry.id
        }
        return trash.prepare(entry, source, relativePath, privateName)
    }

    fun trashCommit(item: TrashItem): Boolean = trash.commit(item)

    fun trashAbort(item: TrashItem) {
        trash.abort(item)
    }

    fun listTrash(): List<TrashItem> = trash.list()

    fun trashThumb(item: TrashItem): File? = trash.thumb(item)

    /** Full-size payload of a bin item (viewer preview). */
    fun trashFile(item: TrashItem): File? = trash.fileOf(item)

    /** Puts a trashed item back; only drops the bin entry once the restore succeeded. */
    fun restoreTrash(item: TrashItem): Boolean {
        val file = trash.fileOf(item)
        if (file == null) {
            trash.remove(item)
            return false
        }
        val restored = if (item.privateName != null) {
            restorePrivateCapture(item, file)
        } else {
            restoreSystemItem(item, file)
        }
        if (restored) trash.remove(item)
        return restored
    }

    fun restoreAllTrash(): Pair<Int, Int> {
        var ok = 0
        var failed = 0
        for (item in trash.list()) {
            if (runCatching { restoreTrash(item) }.getOrDefault(false)) ok++ else failed++
        }
        return ok to failed
    }

    fun emptyTrash(): Int = trash.clear()

    /** Our own capture: write the private copy back, then republish it to the gallery. */
    private fun restorePrivateCapture(item: TrashItem, file: File): Boolean {
        val name = item.privateName ?: return false
        val target = media.restoreTarget(name) ?: return false
        val copied = runCatching {
            file.inputStream().use { i -> target.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
        }.isSuccess && target.length() > 0
        if (!copied) {
            runCatching { target.delete() }
            return false
        }
        media.refresh()
        // The system-gallery copy is best effort: the private file is the source of truth.
        runCatching { GalleryPublisher.publish(context, target) }
        return true
    }

    /** Someone else's MediaStore item: insert it again where it used to live. */
    private fun restoreSystemItem(item: TrashItem, file: File): Boolean {
        val isVideo = item.type == "video"
        val mime = item.mime.ifBlank { if (isVideo) "video/mp4" else "image/jpeg" }
        val original = item.relativePath.trim().takeIf { it.isNotEmpty() }?.trimEnd('/')?.plus("/")
        val destinations = listOfNotNull(original, GalleryPublisher.albumRelativePath(isVideo))
        for (dir in destinations) {
            val uri = runCatching {
                GalleryPublisher.publishInto(context, file, item.name, dir, mime, isVideo)
            }.getOrNull()
            if (uri != null) return true
        }
        return false
    }

    override fun settings(): NodeSettings = settingsCache

    override fun updateSettings(settings: NodeSettings) {
        settingsCache = settings.sanitized()
        prefs.saveSettings(settingsCache)
        camera?.applySettings(settingsCache)
    }

    // ---------------------------------------------------------------- remote camera controls

    override fun zoomRange(): Pair<Float, Float> =
        runCatching { camera?.zoomRange() }.getOrNull() ?: (1f to 1f)

    override fun setCaptureKind(kind: String) {
        camera?.setCaptureKind(kind)
    }

    override fun currentZoom(): Float =
        runCatching { camera?.currentZoom() ?: 1f }.getOrDefault(1f)

    override fun setZoom(ratio: Float): Boolean =
        runCatching { camera?.setZoom(ratio) == true }.getOrDefault(false)

    override fun focusAt(x: Float, y: Float, lock: Boolean): Boolean =
        runCatching { camera?.focusAt(x, y, lock, 0, 0) == true }.getOrDefault(false)

    override fun cancelFocus(): Boolean =
        runCatching { camera?.cancelFocus() == true }.getOrDefault(false)

    override fun focusLocked(): Boolean =
        runCatching { camera?.focusLocked == true }.getOrDefault(false)

    override fun evRange(): Pair<Float, Float> =
        runCatching { camera?.evRange() }.getOrNull() ?: (0f to 0f)

    override fun currentEv(): Float =
        runCatching { camera?.currentEv() ?: 0f }.getOrDefault(0f)

    override fun setEv(ev: Float): Boolean =
        runCatching { camera?.setEv(ev) == true }.getOrDefault(false)

    override fun gridOn(): Boolean = prefs.gridOn()
    override fun setGridOn(on: Boolean) { prefs.setGridOn(on) }
    override fun levelOn(): Boolean = prefs.levelOn()
    override fun setLevelOn(on: Boolean) { prefs.setLevelOn(on) }

    // ---------------------------------------------------------------- interval shooting (node-driven)

    private val workerExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "rcam-worker").apply { isDaemon = true }
    }

    @Volatile
    private var intervalJob: java.util.concurrent.Future<*>? = null

    @Volatile
    private var intervalShots = 0

    override fun intervalActive(): Boolean = intervalJob != null
    override fun intervalCount(): Int = intervalShots

    override fun startInterval(sec: Int): Boolean {
        val period = sec.coerceIn(2, 3600)
        stopInterval()
        intervalShots = 0
        NodeState.intervalCount.value = 0
        NodeState.intervalActive.value = true
        intervalJob = workerExecutor.submit {
            try {
                while (!Thread.currentThread().isInterrupted) {
                    Thread.sleep(period * 1000L)
                    if (camera?.isRecording == true) continue
                    val shot = runCatching { capturePhoto() }.getOrNull()
                    if (shot != null) {
                        intervalShots++
                        NodeState.intervalCount.value = intervalShots
                    }
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                NodeState.intervalActive.value = false
            }
        }
        return true
    }

    override fun stopInterval() {
        intervalJob?.cancel(true)
        intervalJob = null
        NodeState.intervalActive.value = false
    }

    // ---------------------------------------------------------------- loop recording (dashcam-style)

    @Volatile
    private var loopJob: java.util.concurrent.Future<*>? = null

    @Volatile
    private var loopFinished = 0

    override fun loopActive(): Boolean = loopJob != null
    override fun loopSegments(): Int = loopFinished

    override fun startLoop(): Boolean {
        if (loopJob != null) return true
        val controller = camera ?: return false
        if (controller.isRecording) return false
        val segSec = settingsCache.loopSec.coerceAtLeast(10)
        loopFinished = 0
        NodeState.loopSegments.value = 0
        NodeState.loopActive.value = true
        loopJob = workerExecutor.submit {
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val file = media.newLoopFile()
                    controller.startRecording(file)
                    recordingFile = file
                    recordingStartedAt = SystemClock.elapsedRealtime()
                    NodeState.recording.value = true
                    // Sleep in small slices so stopLoop() interrupts promptly.
                    val deadline = SystemClock.elapsedRealtime() + segSec * 1000L
                    while (SystemClock.elapsedRealtime() < deadline) {
                        Thread.sleep(200)
                    }
                    NodeState.recording.value = false
                    NodeState.recordingSaving.value = true
                    val duration = controller.stopRecording()
                    NodeState.recordingSaving.value = false
                    recordingFile = null
                    media.refresh()
                    loopFinished++
                    NodeState.loopSegments.value = loopFinished
                    // Loop segments stay in app storage: publishing every 1-5 min clip into
                    // MediaStore would flood the system gallery with soon-evicted files.
                    enforceLoopQuota()
                }
            } catch (t: Throwable) {
                if (t !is InterruptedException) {
                    NodeState.error.value = "循环录像中断：${t.message}"
                }
            } finally {
                // A stop may land mid-segment: finalize whatever is rolling. Clear the
                // interrupt flag first — stopRecording awaits latches and would bail out
                // immediately on an interrupted thread, leaking a half-written clip.
                Thread.interrupted()
                runCatching {
                    if (controller.isRecording) {
                        NodeState.recording.value = false
                        NodeState.recordingSaving.value = true
                        controller.stopRecording()
                        media.refresh()
                    }
                }
                NodeState.recordingSaving.value = false
                NodeState.recording.value = false
                NodeState.loopActive.value = false
                recordingFile = null
            }
        }
        return true
    }

    override fun stopLoop() {
        loopJob?.cancel(true)
        loopJob = null
        NodeState.loopActive.value = false
    }

    /** Evict oldest LOOP_ segments once they exceed the budget; also honour free space. */
    private fun enforceLoopQuota() {
        val budget = settingsCache.loopMaxMb.toLong() * 1024 * 1024
        val files = media.loopFilesOldestFirst().toMutableList()
        var total = files.sumOf { it.length() }
        // Keep at least the newest segment; never evict the file currently being written.
        while (files.size > 1 && (total > budget || storageFreeBytes() < 512L * 1024 * 1024)) {
            val oldest = files.removeAt(0)
            val size = oldest.length()
            if (media.delete(oldest.name)) {
                total -= size
                runCatching { GalleryPublisher.remove(context, oldest.name) }
            } else break
        }
    }

    override fun pairingQr(): String {
        val hot = hotspot.current()
        val ip = hot.ip.ifBlank { NetworkUtils.localIpv4(context) ?: "" }
        val builder = StringBuilder("rcam://pair")
        builder.append("?h=").append(enc(ip))
        builder.append("&p=").append(port)
        builder.append("&d=").append(enc(deviceId))
        builder.append("&c=").append(auth.currentPin())
        builder.append("&n=").append(enc(deviceName))
        if (hot.ssid.isNotBlank()) builder.append("&s=").append(enc(hot.ssid))
        if (hot.password.isNotBlank()) builder.append("&k=").append(enc(hot.password))
        builder.append("&v=").append(enc(appVersion))
        return builder.toString()
    }

    override fun hotspotState(): HotspotState = hotspot.current()

    /** Address the phone should open in Safari when it is already on the camera hotspot. */
    fun webUiUrl(): String {
        val hot = hotspot.current()
        val ip = hot.ip.ifBlank { NetworkUtils.localIpv4(context) ?: "" }
        // 带上当前配对码：扫码打开就直接进控制页，不用手输数字。页面登录成功后会清掉地址里的码。
        // 根路径就是控制页（用户要求链接不带 /ui）；/ui 仍保留兼容旧书签。
        return if (ip.isBlank()) "" else "http://$ip:$port/?c=${auth.currentPin()}"
    }

    /** WiFi QR payload that iOS Camera can scan to join the hotspot directly. */
    fun wifiQrPayload(): String {
        val hot = hotspot.current()
        if (!hot.enabled || hot.ssid.isBlank()) return ""
        val auth = if (hot.password.isBlank()) "nopass" else "WPA"
        return "WIFI:T:$auth;S:${escapeWifi(hot.ssid)};P:${escapeWifi(hot.password)};;"
    }

    private fun escapeWifi(value: String): String =
        value.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace(":", "\\:")

    override fun startHotspot(): HotspotState = hotspot.start()

    override fun stopHotspot(): HotspotState = hotspot.stop()

    fun refreshPin(): String = auth.newPinNow()

    private fun batteryPercent(): Int {
        return try {
            val manager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val direct = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (direct in 0..100) return direct
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        } catch (e: Exception) {
            -1
        }
    }

    private fun storageFreeBytes(): Long = try {
        android.os.StatFs(mediaDirPath()).availableBytes
    } catch (e: Exception) {
        0L
    }

    private fun mediaDirPath(): String =
        context.getExternalFilesDir("media")?.absolutePath ?: context.filesDir.absolutePath

    private fun enc(value: String): String = try {
        URLEncoder.encode(value, "UTF-8")
    } catch (e: Exception) {
        value
    }
}