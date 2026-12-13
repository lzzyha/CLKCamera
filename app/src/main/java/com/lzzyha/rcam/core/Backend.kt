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
) {
    fun sanitized(): NodeSettings = copy(
        photoQuality = photoQuality.coerceIn(50, 100),
        videoQuality = when (videoQuality.uppercase()) {
            "HD", "SD", "FHD", "UHD" -> videoQuality.uppercase()
            else -> "FHD"
        },
        previewFps = previewFps.coerceIn(1, 30),
        previewWidth = previewWidth.coerceIn(480, 1920),
    )

    fun toJson(): String = Json.obj(
        "photoQuality" to photoQuality,
        "videoQuality" to videoQuality,
        "previewFps" to previewFps,
        "previewWidth" to previewWidth,
        "recordAudio" to recordAudio,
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
    fun deleteMedia(id: String): Boolean
    fun settings(): NodeSettings
    fun updateSettings(settings: NodeSettings)
    fun pairingQr(): String
    fun hotspotState(): HotspotState
    fun startHotspot(): HotspotState
    fun stopHotspot(): HotspotState
    val appVersion: String
}