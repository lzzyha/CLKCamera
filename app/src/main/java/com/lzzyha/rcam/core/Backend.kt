package com.lzzyha.rcam.core

import java.io.File

/** One encoded preview frame plus a monotonic sequence number. */
class Frame(val data: ByteArray, val seq: Long)

data class MediaEntry(
    val id: String,
    val name: String,
    val type: String,
    val mime: String,
    val size: Long,
    val createdAt: Long,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0,
) {
    fun toJson(): String = Json.obj(
        "id" to id,
        "name" to name,
        "type" to type,
        "mime" to mime,
        "size" to size,
        "createdAt" to createdAt,
        "width" to width,
        "height" to height,
        "durationMs" to durationMs,
        "thumbUrl" to "/api/v1/media/$id/thumb",
        "fileUrl" to "/api/v1/media/$id/file",
    )
}

data class NodeSettings(
    val photoQuality: Int = 92,
    val videoQuality: String = "FHD",
    val previewFps: Int = 10,
    val previewWidth: Int = 960,
    val recordAudio: Boolean = false,
    /** Recording frame rate: 30 or 60 (action-cam style). HAL offers both at HD/FHD/UHD. */
    val videoFps: Int = 30,
    /** Video stabilization (EIS). HAL supports it on every lens at every quality. */
    val stabilization: Boolean = true,
    /** White balance preset: AUTO / DAYLIGHT / CLOUDY / INCANDESCENT / FLUORESCENT. */
    val whiteBalance: String = "AUTO",
    /** Interval shooting (time-lapse): seconds between shots, 0 = off. */
    val intervalSec: Int = 0,
    /** Loop (dashcam-style) recording: seconds per segment, 0 = off. */
    val loopSec: Int = 0,
    /** Storage budget for loop segments in MB; oldest segments are overwritten past it. */
    val loopMaxMb: Int = 2048,
    /** Pre-record (dashcam buffer): keep the last [prerecSec] seconds rolling while idle. */
    val prerecOn: Boolean = false,
    /** Seconds of footage kept before the shutter press; only meaningful when [prerecOn]. */
    val prerecSec: Int = 10,
) {
    fun sanitized(): NodeSettings = copy(
        photoQuality = photoQuality.coerceIn(50, 100),
        videoQuality = when (videoQuality.uppercase()) {
            "HD", "SD", "FHD", "UHD" -> videoQuality.uppercase()
            else -> "FHD"
        },
        previewFps = previewFps.coerceIn(1, 30),
        previewWidth = previewWidth.coerceIn(480, 1920),
        videoFps = if (videoFps == 60) 60 else 30,
        whiteBalance = when (whiteBalance.uppercase()) {
            "AUTO", "DAYLIGHT", "CLOUDY", "INCANDESCENT", "FLUORESCENT" -> whiteBalance.uppercase()
            else -> "AUTO"
        },
        intervalSec = intervalSec.coerceIn(0, 3600),
        loopSec = loopSec.coerceIn(0, 3600),
        loopMaxMb = loopMaxMb.coerceIn(256, 32768),
        prerecSec = prerecSec.coerceIn(5, 30),
    )

    fun toJson(): String = Json.obj(
        "photoQuality" to photoQuality,
        "videoQuality" to videoQuality,
        "previewFps" to previewFps,
        "previewWidth" to previewWidth,
        "recordAudio" to recordAudio,
        "videoFps" to videoFps,
        "stabilization" to stabilization,
        "whiteBalance" to whiteBalance,
        "intervalSec" to intervalSec,
        "loopSec" to loopSec,
        "loopMaxMb" to loopMaxMb,
        "prerecOn" to prerecOn,
        "prerecSec" to prerecSec,
    )
}

data class StatusInfo(
    val state: String = "idle",
    val recordingMs: Long = 0,
    val batteryPercent: Int = -1,
    val storageFreeBytes: Long = 0,
    val previewFrames: Long = 0,
    val lastError: String = "",
    /** 已授权的 BLE 遥控端（小程序）数量。 */
    val remoteCount: Int = 0,
    /** True while dashcam-style loop recording is rolling segments. */
    val loopActive: Boolean = false,
    /** Finished loop segments in the current run (the rolling one not counted). */
    val loopSegments: Int = 0,
    /** Seconds per loop segment, 0 when loop is off. */
    val loopSec: Int = 0,
    /** True while the pre-record buffer is rolling (idle dashcam standby). */
    val prerecActive: Boolean = false,
    /**
     * False while the HAL cannot feed the remote JPEG stream (this device pauses it during
     * recording). The web UI shows a notice instead of pretending the still frame is live.
     */
    val previewLive: Boolean = true,
)

data class DeviceInfo(
    val deviceId: String,
    val deviceName: String,
    val model: String,
    val androidVersion: String,
    val appVersion: String,
    val port: Int,
    val ip: String,
    val wifiMode: String,
    val ssid: String,
)

data class HotspotState(
    val enabled: Boolean,
    val ssid: String = "",
    val password: String = "",
    val ip: String = "",
    val message: String = "",
)

/** Everything the HTTP layer needs from the camera / storage / network layer. */
interface NodeBackend {
    fun deviceInfo(): DeviceInfo
    fun status(): StatusInfo
    fun currentFrame(): Frame?
    fun capturePhoto(): MediaEntry
    fun startRecording(): Boolean
    fun stopRecording(): MediaEntry?
    fun listMedia(offset: Int, limit: Int): Pair<Int, List<MediaEntry>>
    fun mediaEntry(id: String): MediaEntry?
    fun mediaFile(id: String): File?
    fun mediaThumb(id: String): File?
    /** Byte length of a media item, for items that are not plain files (system gallery). */
    fun mediaLength(id: String): Long? = mediaFile(id)?.length()
    fun mediaStream(id: String): java.io.InputStream? = mediaFile(id)?.inputStream()
    fun mediaEtag(id: String): String? = null
    /** True for items that came from the device gallery rather than our own captures. */
    fun isSystemMedia(id: String): Boolean = false
    /** Whether the gallery as a whole is readable (media permission granted). */
    fun galleryAvailable(): Boolean = false
    /** Newest item this camera produced, used for the on-screen thumbnail. */
    fun lastCapture(): MediaEntry? = listMedia(0, 1).second.firstOrNull()
    fun deleteMedia(id: String): Boolean
    fun settings(): NodeSettings
    fun updateSettings(settings: NodeSettings)

    // ---- remote camera controls (web / BLE parity with the on-device UI) ----
    // Defaults keep fake backends in JVM tests source-compatible.

    /** Zoom range including the ultra-wide step; (1,1) when unavailable. */
    fun zoomRange(): Pair<Float, Float> = 1f to 1f
    fun currentZoom(): Float = 1f
    fun setZoom(ratio: Float): Boolean = false

    /** Tap-to-focus at normalized preview coordinates (0..1); [lock] holds AE/AF. */
    fun focusAt(x: Float, y: Float, lock: Boolean): Boolean = false
    fun cancelFocus(): Boolean = false
    fun focusLocked(): Boolean = false

    /** EV compensation range in stops; (0,0) when unsupported. */
    fun evRange(): Pair<Float, Float> = 0f to 0f
    fun currentEv(): Float = 0f
    fun setEv(ev: Float): Boolean = false

    /** On-screen overlays, persisted on the node so every remote sees the same state. */
    fun gridOn(): Boolean = false
    fun setGridOn(on: Boolean) {}
    fun levelOn(): Boolean = false
    fun setLevelOn(on: Boolean) {}

    /** Interval shooting (time-lapse) driven by the node, independent of any screen. */
    fun startInterval(sec: Int): Boolean = false
    fun stopInterval() {}
    fun intervalActive(): Boolean = false
    fun intervalCount(): Int = 0

    /** Dashcam-style loop recording: fixed-length segments, oldest overwritten at quota. */
    fun startLoop(): Boolean = false
    fun stopLoop() {}
    fun loopActive(): Boolean = false
    fun loopSegments(): Int = 0

    /**
     * Pre-record buffer: short rolling segments kept while idle; pressing the video
     * shutter promotes the buffered footage into the clip. No-op when disabled.
     */
    fun startPrerec(): Boolean = false
    fun stopPrerec() {}
    fun prerecActive(): Boolean = false

    fun pairingQr(): String
    fun hotspotState(): HotspotState
    fun startHotspot(): HotspotState
    fun stopHotspot(): HotspotState
    val appVersion: String

    /** Debug-only SAT/0.6x probe; release builds keep the 404 stub. */
    fun debugProbe(): DebugProbe = NoDebugProbe()
}

/**
 * Lets the debug probe borrow the live CameraX session without touching production code.
 * Implemented by CameraController; null means the camera is not bound yet.
 */
interface CameraSessionAccess {
    fun cameraControl(): androidx.camera.core.CameraControl?
    fun cameraInfo(): androidx.camera.core.CameraInfo?
    fun sessionDescription(): String

    /** Production zoom entry, so the debug probe exercises the exact UI path. */
    fun setZoom(ratio: Float): Boolean = cameraControl()?.setZoomRatio(ratio) != null

    /** Effective zoom as the production code tracks it. */
    fun currentZoom(): Float =
        cameraInfo()?.zoomState?.value?.zoomRatio ?: 1f
}