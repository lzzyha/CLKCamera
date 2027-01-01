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