package com.lzzyha.rcam.node

import kotlinx.coroutines.flow.MutableStateFlow

/** Single source of truth shared by the foreground service and the on-screen status page. */
object NodeState {
    val running = MutableStateFlow(false)
    val starting = MutableStateFlow(false)
    val pin = MutableStateFlow("------")
    val ip = MutableStateFlow("-")
    val port = MutableStateFlow(8765)
    val ssid = MutableStateFlow("")
    val hotspotPassword = MutableStateFlow("")
    val hotspotOn = MutableStateFlow(false)
    val hotspotIp = MutableStateFlow("")
    val ips = MutableStateFlow<List<String>>(emptyList())
    val qr = MutableStateFlow("")
    val qrWeb = MutableStateFlow("")
    val qrWifi = MutableStateFlow("")
    val error = MutableStateFlow("")
    val frameCount = MutableStateFlow(0L)
    /** Bumped on every shutter release, local or remote, so the preview can flash. */
    val photoTick = MutableStateFlow(0)
    val recording = MutableStateFlow(false)

    /** True while a just-stopped clip is being finalized, so the UI can show "saving". */
    val recordingSaving = MutableStateFlow(false)
    val bleOn = MutableStateFlow(false)
    val bleError = MutableStateFlow("")

    /** 已通过 AUTH 的 BLE 遥控端（小程序）数量。 */
    val remoteCount = MutableStateFlow(0)
    val remoteOn = MutableStateFlow(false)

    /** One-shot capability notice (e.g. "this lens tops out at 1080p"); UI toasts then clears. */
    val notice = MutableStateFlow("")

    /** Node-driven interval shooting (time-lapse): active flag + shots taken this run. */
    val intervalActive = MutableStateFlow(false)
    val intervalCount = MutableStateFlow(0)

    /** Node-driven loop recording: active flag + finished segments this run. */
    val loopActive = MutableStateFlow(false)
    val loopSegments = MutableStateFlow(0)

    /**
     * Device orientation from the accelerometer, -1 until the first sensor reading
     * (OrientationMath.ROT_* otherwise). Drives the in-place UI glyph rotation and
     * mirrors the node's photo rotation so the viewfinder matches the saved stills.
     */
    val deviceRotation = MutableStateFlow(-1)

    /** False while the device lies nearly flat, where the roll angle is meaningless. */
    val deviceReliable = MutableStateFlow(true)
}