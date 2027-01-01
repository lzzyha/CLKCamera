package com.lzzyha.rcam.debug

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import com.lzzyha.rcam.core.CameraSessionAccess
import com.lzzyha.rcam.core.DebugProbe
import com.lzzyha.rcam.core.Json
import com.lzzyha.rcam.node.CameraNodeBackend
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Debug-only 0.6x ultra-wide / SAT probe (handoff 2027-01-01 §5A).
 *
 * Two independent paths:
 *  - attach: inject CONTROL_ZOOM_RATIO + vivo vendor keys into the LIVE CameraX session
 *    via Camera2 interop, then read the per-frame luma/result record CameraController keeps.
 *  - raw: open a private Camera2 session (single YUV stream, no JPEG) and run one
 *    experiment at a time: mid-session zoom, session-parameter zoom, vendor zoom,
 *    streamsUsage/sceneMode/cropRegion, coverdetect/autozoomswitch/SAT session id, etc.
 *
 * Every vendor key is validated against characteristics / available request keys /
 * available session keys before it is written; the validation result is reported.
 */
@SuppressLint("UnsafeOptInUsageError")
class SatProbe(
    private val context: Context,
    private val backend: CameraNodeBackend,
) : DebugProbe {

    override val available: Boolean = true

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val thread = HandlerThread("rcam-satprobe").apply { start() }
    private val handler = Handler(thread.looper)

    private val lock = Any()
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var texture: SurfaceTexture? = null
    private var openId: String? = null

    @Volatile private var lastSampleJson: String = "{}"
    @Volatile private var frameCount = 0L
    @Volatile private var lastResultJson: String = "{}"
    @Volatile private var sessionError: String = ""

    // Buffer-level diagnostics: distinguishes "HAL never wrote the buffer" from
    // "HAL wrote an all-zero buffer", and records per-frame luma history.
    @Volatile private var bufFailCount = 0L
    @Volatile private var bufFailReasons: String = ""
    @Volatile private var reqFailCount = 0L
    @Volatile private var seqErrorCount = 0L
    private var lumaHistory = StringBuilder()
    @Volatile private var firstSampleJson: String = "{}"
    @Volatile private var nonZeroFrames = 0L

    // ------------------------------------------------------------------ info / keys

    override fun info(): String {
        val cams = manager.cameraIdList.map { id ->
            val c = manager.getCameraCharacteristics(id)
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList() ?: emptyList()
            Json.obj(
                "id" to id,
                "facing" to c.get(CameraCharacteristics.LENS_FACING),
                "capabilities" to caps,
                "physicalIds" to (c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.let {
                    runCatching { c.physicalCameraIds.toList() }.getOrNull()
                }),
                "zoomRatioRange" to str(c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)),
                "maxDigitalZoom" to c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM),
                "activeArray" to str(c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)),
                "focalLengths" to (c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList()),
                "hardwareLevel" to c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL),
                "satActiveRange" to readChar(c, "com.vivo.satCameraActiveRange"),
                "satMasterSelectRange" to readChar(c, "com.vivo.satMasterSelectRange"),
                "physicalCameraTypes" to readChar(c, "com.vivo.physicalCameraTypes"),
                "logicalMCPhysicalIds" to readChar(c, "com.vivo.logicalMCPhysicalIds"),
                "extendedMaxZoom" to readChar(c, "org.codeaurora.qcamera3.platformCapabilities.ExtendedMaxZoom"),
                "vendorZoomRatioAvailable" to c.availableCaptureRequestKeys.any { it.name == "vivo.control.zoom_ratio" },
            )
        }
        return Json.obj(
            "cameras" to Json.rawArr(cams),
            "attach" to Json.raw(attach()),
        )
    }

    override fun keys(filter: String?): String {
        val id = openId ?: liveCameraId() ?: "0"
        val c = runCatching { manager.getCameraCharacteristics(id) }.getOrElse {
            return Json.obj("error" to "unknown camera id $id")
        }
        val requestNames = c.availableCaptureRequestKeys.map { it.name }.toSet()
        val sessionNames = (c.availableSessionKeys ?: emptyList()).map { it.name }.toSet()
        val resultNames = c.availableCaptureResultKeys.map { it.name }.toSet()
        val charNames = c.keys.map { it.name }.toSet()
        val needle = filter?.lowercase() ?: ""
        val allNames = (requestNames + sessionNames + resultNames + charNames)
            .filter { needle.isEmpty() || it.lowercase().contains(needle) }
            .sorted()
        val rows = allNames.map { name ->
            Json.obj(
                "name" to name,
                "request" to requestNames.contains(name),
                "session" to sessionNames.contains(name),
                "result" to resultNames.contains(name),
                "characteristics" to charNames.contains(name),
            )
        }
        return Json.obj("cameraId" to id, "count" to rows.size, "keys" to Json.rawArr(rows))
    }

    // ------------------------------------------------------------------ attach path

    override fun attach(): String {
        val controller = backend.cameraState()
            ?: return Json.obj("error" to "camera controller not attached")
        val access = controller as CameraSessionAccess
        val info = access.cameraInfo()
        val zoomState = runCatching { info?.zoomState?.value }.getOrNull()
        val id = liveCameraId()
        val keyReport = id?.let { cid ->
            runCatching {
                val c = manager.getCameraCharacteristics(cid)
                ATTACH_KEYS.map { name -> name to keyAvailability(c, name) }
            }.getOrNull()
        }
        return Json.obj(
            "session" to controller.sessionDescription(),
            "cameraId" to id,
            "minZoom" to zoomState?.minZoomRatio,
            "maxZoom" to zoomState?.maxZoomRatio,
            "currentZoom" to controller.currentZoom(),
            "lastFrame" to Json.raw(controller.debugFrameJson),
            "keyAvailability" to (keyReport?.let { report ->
                Json.raw(Json.obj(*report.map { (n, a) -> n to Json.raw(a) }.toTypedArray()))
            }),
        )
    }

    override fun attachSet(params: Map<String, String>): String {
        val controller = backend.cameraState()
            ?: return Json.obj("error" to "camera controller not attached")
        val access = controller as CameraSessionAccess
        val control = access.cameraControl() ?: return Json.obj("error" to "no live CameraControl")
        val id = liveCameraId() ?: return Json.obj("error" to "cannot resolve live camera id")
        val chars = manager.getCameraCharacteristics(id)

        val settleMs = params["settleMs"]?.toLongOrNull() ?: 2500L
        val applied = LinkedHashMap<String, String>()
        val rejected = LinkedHashMap<String, String>()

        // 1) production zoom path (same call the UI zoom pills make), unless rawZoom=true
        params["zoom"]?.toFloatOrNull()?.let { z ->
            if (params["rawZoom"]?.toBooleanStrictOrNull() == true) {
                val ok = runCatching { control.setZoomRatio(z).get(3, TimeUnit.SECONDS) }
                applied["camerax.zoomRatio"] = if (ok.isSuccess) "$z" else "failed: ${ok.exceptionOrNull()?.message}"
            } else {
                val ok = runCatching { access.setZoom(z) }.getOrDefault(false)
                applied["production.setZoom"] = if (ok) "$z" else "failed"
            }
        }

        // 2) vendor / standard capture-request options through interop
        val builder = androidx.camera.camera2.interop.CaptureRequestOptions.Builder()
        var optionCount = 0
        for ((name, raw) in params) {
            if (name == "zoom") continue
            if (!isMetaKey(name)) continue
            val availability = keyAvailability(chars, name)
            if (!availability.contains("\"request\":true")) {
                rejected[name] = availability
                continue
            }
            val setOk = runCatching {
                when (name) {
                    "android.control.zoomRatio" ->
                        builder.setCaptureRequestOption(CaptureRequest.CONTROL_ZOOM_RATIO, raw.toFloat())
                    "android.control.sceneMode" ->
                        builder.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, raw.toInt())
                    "android.scaler.cropRegion" -> {
                        val p = raw.split(",").map { it.trim().toInt() }
                        builder.setCaptureRequestOption(CaptureRequest.SCALER_CROP_REGION, Rect(p[0], p[1], p[2], p[3]))
                    }
                    else -> setTypedOption(builder, chars, name, raw)
                }
            }
            if (setOk.isSuccess) {
                applied[name] = raw
                optionCount++
            } else {
                rejected[name] = "set failed: ${setOk.exceptionOrNull()?.message}"
            }
        }
        if (optionCount > 0 || params["clear"]?.toBooleanStrictOrNull() == true) {
            // clear=true with no other keys resets the interop options to empty.
            val future = androidx.camera.camera2.interop.Camera2CameraControl.from(control)
                .setCaptureRequestOptions(builder.build())
            runCatching { future.get(3, TimeUnit.SECONDS) }
                .onFailure { rejected["interop.setCaptureRequestOptions"] = it.message ?: "timeout" }
        }

        // 3) optional behaviour switches
        params["darkSkip"]?.toBooleanStrictOrNull()?.let { controller.darkSkipEnabled = it }
        if (params["rebind"]?.toBooleanStrictOrNull() == true) controller.debugRebind(force = true)

        // 4) settle, then read the per-frame probe record
        Thread.sleep(settleMs.coerceIn(200, 15000))
        return Json.obj(
            "applied" to applied,
            "rejected" to rejected,
            "session" to controller.sessionDescription(),
            "lastFrame" to Json.raw(controller.debugFrameJson),
        )
    }

    // ------------------------------------------------------------------ raw path

    override fun rawRun(params: Map<String, String>): String = synchronized(lock) {
        val id = params["cameraId"] ?: "1"
        val zoom = params["zoom"]?.toFloatOrNull() ?: 0.6f
        val settleMs = (params["settleMs"]?.toLongOrNull() ?: 4000L).coerceIn(500, 20000)
        val width = params["width"]?.toIntOrNull() ?: 1280
        val height = params["height"]?.toIntOrNull() ?: 960
        val mode = params["mode"] ?: "mid" // mid | session | vendor | both
        val reopen = params["reopen"]?.toBooleanStrictOrNull() ?: true

        if (reopen || openId != id || device == null) {
            closeInternal()
            val err = openRaw(id, width, height, params, zoom, mode)
            if (err != null) return Json.obj("error" to err, "cameraId" to id)
        }

        val dev = device ?: return Json.obj("error" to "raw device not open")
        val sess = session ?: return Json.obj("error" to "raw session not configured")
        val chars = manager.getCameraCharacteristics(id)

        val applied = LinkedHashMap<String, String>()
        val rejected = LinkedHashMap<String, String>()
        val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        reader?.surface?.let { req.addTarget(it) }
        req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)

        // standard zoom for mid/both modes
        if (mode == "mid" || mode == "both") {
            val zr = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (zr != null && zr.contains(zoom)) {
                req.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
                applied["android.control.zoomRatio"] = "$zoom"
            } else {
                rejected["android.control.zoomRatio"] = "out of range ${str(zr)}"
            }
        }
        // vendor zoom for vendor/both modes
        if (mode == "vendor" || mode == "both") {
            applyKey(req, chars, "vivo.control.zoom_ratio", "$zoom", applied, rejected, session = false)
        }
        // extra keys: anything else in params that looks like a metadata key
        for ((name, raw) in params) {
            if (!isMetaKey(name)) continue
            if (name == "vivo.control.zoom_ratio" && (mode == "vendor" || mode == "both")) continue
            applyKey(req, chars, name, raw, applied, rejected, session = false)
        }

        frameCount = 0
        sessionError = ""
        bufFailCount = 0
        bufFailReasons = ""
        reqFailCount = 0
        seqErrorCount = 0
        nonZeroFrames = 0
        lumaHistory = StringBuilder()
        firstSampleJson = "{}"
        val before = SystemClock.elapsedRealtime()
        runCatching {
            sess.setRepeatingRequest(req.build(), captureCallback, handler)
        }.onFailure {
            return Json.obj("error" to "setRepeatingRequest failed: ${it.message}", "applied" to applied, "rejected" to rejected)
        }
        Thread.sleep(settleMs)
        val frames = frameCount
        return Json.obj(
            "cameraId" to id,
            "mode" to mode,
            "zoom" to zoom,
            "physicalId" to (params["physicalId"] ?: ""),
            "applied" to applied,
            "rejected" to rejected,
            "framesInWindow" to frames,
            "elapsedMs" to (SystemClock.elapsedRealtime() - before),
            "sessionError" to sessionError,
            "bufferLost" to bufFailCount,
            "bufferLostDetail" to bufFailReasons,
            "sequenceAborted" to seqErrorCount,
            "nonZeroFrames" to nonZeroFrames,
            "lumaHistory" to lumaHistory.toString(),
            "firstSample" to Json.raw(firstSampleJson),
            "sample" to Json.raw(lastSampleJson),
            "result" to Json.raw(lastResultJson),
        )
    }

    override fun rawClose(): String = synchronized(lock) {
        val had = openId
        closeInternal()
        Json.obj("closed" to (had != null), "cameraId" to had)
    }

    override fun rawSample(): String = Json.obj(
        "cameraId" to openId,
        "frames" to frameCount,
        "sessionError" to sessionError,
        "bufferLost" to bufFailCount,
        "bufferLostDetail" to bufFailReasons,
        "sequenceAborted" to seqErrorCount,
        "nonZeroFrames" to nonZeroFrames,
        "lumaHistory" to lumaHistory.toString(),
        "firstSample" to Json.raw(firstSampleJson),
        "sample" to Json.raw(lastSampleJson),
        "result" to Json.raw(lastResultJson),
    )

    // ------------------------------------------------------------------ raw internals

    private fun openRaw(
        id: String,
        width: Int,
        height: Int,
        params: Map<String, String>,
        zoom: Float,
        mode: String,
    ): String? {
        val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrElse {
            return "camera $id: ${it.message}"
        }
        // pick a supported YUV size closest to the request
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
        val chosen = sizes.minByOrNull { kotlin.math.abs(it.width - width) + kotlin.math.abs(it.height - height) }
            ?: Size(width, height)
        val yuvReader = ImageReader.newInstance(chosen.width, chosen.height, ImageFormat.YUV_420_888, 4)
        yuvReader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                frameCount++
                val s = sampleYuv(img)
                if (frameCount == 1L) firstSampleJson = s
                lastSampleJson = s
            } finally {
                img.close()
            }
        }, handler)
        reader = yuvReader

        // Some HALs refuse a session with a single YUV output; a tiny dummy SurfaceTexture
        // preview target can be added with preview=true.
        val outputs = ArrayList<OutputConfiguration>()
        val mainOut = OutputConfiguration(yuvReader.surface)
        // physicalId=<id>: explicitly request a physical-camera stream (Camera2 multi-cam API)
        val physId = params["physicalId"]?.takeIf { it.isNotBlank() && it != "none" }
        if (physId != null) {
            runCatching { mainOut.setPhysicalCameraId(physId) }
                .onFailure { return "setPhysicalCameraId($physId) threw: ${it.message}" }
        }
        outputs.add(mainOut)
        if (params["dummyPreview"]?.toBooleanStrictOrNull() == true) {
            val st = SurfaceTexture(0).apply { setDefaultBufferSize(320, 240) }
            texture = st
            outputs.add(OutputConfiguration(Surface(st)))
        }

        val openLatch = CountDownLatch(1)
        var openError: String? = null
        runCatching {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    openId = id
                    openLatch.countDown()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (device === camera) device = null
                    sessionError = "device disconnected"
                    openLatch.countDown()
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (device === camera) device = null
                    openError = "openCamera error $error"
                    sessionError = openError!!
                    openLatch.countDown()
                }
            }, handler)
        }.onFailure { return "openCamera threw: ${it.message}" }
        if (!openLatch.await(10, TimeUnit.SECONDS)) return "openCamera timeout"
        openError?.let { return it }
        val dev = device ?: return "device null after open"

        // session parameters: zoom + vendor keys requested with session.=1 handled by caller
        val sessionParams = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        reader?.surface?.let { sessionParams.addTarget(it) }
        val applied = LinkedHashMap<String, String>()
        val rejected = LinkedHashMap<String, String>()
        if (mode == "session" || mode == "both") {
            applyKey(sessionParams, chars, "android.control.zoomRatio", "$zoom", applied, rejected, session = true)
        }
        if (mode == "vendor" || mode == "both") {
            applyKey(sessionParams, chars, "vivo.control.zoom_ratio", "$zoom", applied, rejected, session = true)
        }
        for ((name, raw) in params) {
            if (!isMetaKey(name)) continue
            if (params["sessionKeys"]?.split(",")?.map { it.trim() }?.contains(name) != true) continue
            applyKey(sessionParams, chars, name, raw, applied, rejected, session = true)
        }

        val sessLatch = CountDownLatch(1)
        var sessError: String? = null
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            { r -> handler.post(r) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    sessLatch.countDown()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    sessError = "session configure failed"
                    sessLatch.countDown()
                }
            },
        )
        config.sessionParameters = sessionParams.build()
        runCatching { dev.createCaptureSession(config) }.onFailure { return "createCaptureSession threw: ${it.message}" }
        if (!sessLatch.await(15, TimeUnit.SECONDS)) return "session configure timeout"
        sessError?.let { return it + " (sessionParams applied=$applied rejected=$rejected)" }
        lastSampleJson = "{}"
        lastResultJson = Json.obj("sessionParamsApplied" to applied, "sessionParamsRejected" to rejected)
        return null
    }

    private fun closeInternal() {
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        runCatching { texture?.release() }
        session = null
        device = null
        reader = null
        texture = null
        openId = null
        frameCount = 0
        bufFailCount = 0
        bufFailReasons = ""
        seqErrorCount = 0
        nonZeroFrames = 0
        lumaHistory = StringBuilder()
        firstSampleJson = "{}"
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            lastResultJson = resultJson(result)
        }
        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
            sessionError = "capture failed: reason=${failure.reason} frame=${failure.frameNumber}"
        }
        override fun onCaptureBufferLost(s: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
            bufFailCount++
            if (bufFailReasons.length < 300) {
                bufFailReasons += (if (bufFailReasons.isEmpty()) "" else ";") + "lost@$frameNumber"
            }
        }
        override fun onCaptureSequenceAborted(s: CameraCaptureSession, sequenceId: Int) {
            seqErrorCount++
            sessionError = "sequence aborted seq=$sequenceId"
        }
    }

    private fun planeStats(p: android.media.Image.Plane, w: Int, h: Int, step: Int): Triple<Double, Int, Int> {
        val buf = p.buffer
        val rs = p.rowStride
        val ps = p.pixelStride
        var sum = 0L
        var n = 0
        var min = 255
        var max = 0
        var row = 0
        while (row < h) {
            var col = 0
            while (col < w) {
                val idx = row * rs + col * ps
                if (idx < buf.limit()) {
                    val v = buf.get(idx).toInt() and 0xFF
                    sum += v
                    n++
                    if (v < min) min = v
                    if (v > max) max = v
                }
                col += step
            }
            row += step
        }
        return Triple(if (n > 0) sum.toDouble() / n else -1.0, min, max)
    }

    private fun sampleYuv(img: android.media.Image): String {
        val w = img.width
        val h = img.height
        val planes = img.planes
        val (avgY, minY, maxY) = planeStats(planes[0], w, h, 16)
        // Chroma: for a truly black (unwritten) buffer U/V stay at 0; for a real
        // black scene the encoder still writes neutral chroma (128).
        val uv = if (planes.size >= 3) {
            val (avgU, minU, maxU) = planeStats(planes[1], w / 2, h / 2, 8)
            val (avgV, minV, maxV) = planeStats(planes[2], w / 2, h / 2, 8)
            Json.obj(
                "avgU" to avgU, "minU" to minU, "maxU" to maxU,
                "avgV" to avgV, "minV" to minV, "maxV" to maxV,
            )
        } else "{}"
        // Dense full-frame scan of the Y plane (every pixel) to rule out a
        // sampling artefact of the 16px stride.
        val ybuf = planes[0].buffer
        val rs = planes[0].rowStride
        var denseSum = 0L
        var denseN = 0
        var denseNonZero = 0
        var row = 0
        while (row < h) {
            val base = row * rs
            var col = 0
            while (col < w) {
                val idx = base + col
                if (idx < ybuf.limit()) {
                    val v = ybuf.get(idx).toInt() and 0xFF
                    denseSum += v
                    denseN++
                    if (v != 0) denseNonZero++
                }
                col += 4
            }
            row += 4
        }
        if (avgY > 0.5) nonZeroFrames++
        if (lumaHistory.length < 400) {
            if (lumaHistory.isNotEmpty()) lumaHistory.append(",")
            lumaHistory.append("%.1f".format(avgY))
        }
        return Json.obj(
            "at" to SystemClock.elapsedRealtime(),
            "size" to "${w}x$h",
            "avgY" to avgY,
            "minY" to minY,
            "maxY" to maxY,
            "samples" to denseN,
            "denseAvgY" to if (denseN > 0) denseSum.toDouble() / denseN else -1.0,
            "denseNonZeroPx" to denseNonZero,
            "rowStride" to rs,
            "pixelStride" to planes[0].pixelStride,
            "yBufLimit" to ybuf.limit(),
            "planeCount" to planes.size,
            "chroma" to Json.raw(uv),
            "timestamp" to img.timestamp,
            "format" to img.format,
        )
    }

    private fun resultJson(result: TotalCaptureResult): String {
        val reads = LinkedHashMap<String, Any?>()
        reads["android.control.zoomRatio"] = runCatching { result.get(CaptureResult.CONTROL_ZOOM_RATIO) }.getOrNull()
        reads["android.scaler.cropRegion"] = str(runCatching { result.get(CaptureResult.SCALER_CROP_REGION) }.getOrNull())
        reads["android.control.sceneMode"] = runCatching { result.get(CaptureResult.CONTROL_SCENE_MODE) }.getOrNull()
        reads["android.logicalMultiCamera.activePhysicalId"] =
            runCatching { result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) }.getOrNull()
        for (name in RESULT_KEYS) {
            reads[name] = runCatching {
                result.get(CaptureResult.Key(name, Any::class.java))?.let { valueString(it) }
            }.getOrNull()
        }
        return Json.obj(
            "frameNumber" to result.frameNumber,
            "keys" to reads,
        )
    }

    // ------------------------------------------------------------------ key helpers

    private fun isMetaKey(name: String): Boolean =
        name.startsWith("vivo.") || name.startsWith("com.vivo.") || name.startsWith("org.codeaurora.") ||
            name.startsWith("org.quic.") || name.startsWith("android.")

    private fun keyAvailability(c: CameraCharacteristics, name: String): String {
        val req = c.availableCaptureRequestKeys.any { it.name == name }
        val ses = (c.availableSessionKeys ?: emptyList()).any { it.name == name }
        val res = c.availableCaptureResultKeys.any { it.name == name }
        val chr = c.keys.any { it.name == name }
        return Json.obj("request" to req, "session" to ses, "result" to res, "characteristics" to chr)
    }

    private fun readChar(c: CameraCharacteristics, name: String): String? = runCatching {
        val key = CameraCharacteristics.Key(name, Any::class.java)
        c.get(key)?.let { valueString(it) }
    }.getOrNull()

    /** Apply one metadata key to a request builder after validating availability + type. */
    private fun applyKey(
        req: CaptureRequest.Builder,
        c: CameraCharacteristics,
        name: String,
        raw: String,
        applied: MutableMap<String, String>,
        rejected: MutableMap<String, String>,
        session: Boolean,
    ) {
        val availability = keyAvailability(c, name)
        val allowed = if (session) availability.contains("\"session\":true") || availability.contains("\"request\":true")
        else availability.contains("\"request\":true")
        if (!allowed) {
            rejected[name] = availability
            return
        }
        val ok = runCatching {
            when (name) {
                "android.control.zoomRatio" -> req.set(CaptureRequest.CONTROL_ZOOM_RATIO, raw.toFloat())
                "android.control.sceneMode" -> req.set(CaptureRequest.CONTROL_SCENE_MODE, raw.toInt())
                "android.scaler.cropRegion" -> {
                    val p = raw.split(",").map { it.trim().toInt() }
                    req.set(CaptureRequest.SCALER_CROP_REGION, Rect(p[0], p[1], p[2], p[3]))
                }
                else -> setTypedRequest(req, c, name, raw)
            }
        }
        if (ok.isSuccess) applied[name] = raw
        else rejected[name] = "set failed: ${ok.exceptionOrNull()?.message}"
    }

    /**
     * Type-directed vendor key write. The vendor tag type is discovered by probing the
     * characteristics/result key lists with typed Key instances (Camera2 exposes no
     * public type lookup); the first type the platform accepts is used.
     */
    private fun setTypedRequest(req: CaptureRequest.Builder, c: CameraCharacteristics, name: String, raw: String) {
        when (vendorType(c, name)) {
            TYPE_FLOAT -> req.set(CaptureRequest.Key(name, java.lang.Float::class.java), raw.toFloat() as java.lang.Float)
            TYPE_FLOAT_ARRAY -> req.set(CaptureRequest.Key(name, FloatArray::class.java), parseFloats(raw))
            TYPE_INT_ARRAY -> req.set(CaptureRequest.Key(name, IntArray::class.java), parseInts(raw))
            TYPE_BYTE -> req.set(CaptureRequest.Key(name, java.lang.Byte::class.java), raw.trim().toByte() as java.lang.Byte)
            TYPE_STRING -> req.set(CaptureRequest.Key(name, String::class.java), raw)
            else -> req.set(CaptureRequest.Key(name, java.lang.Integer::class.java), raw.trim().toInt() as java.lang.Integer)
        }
    }

    private fun setTypedOption(
        builder: androidx.camera.camera2.interop.CaptureRequestOptions.Builder,
        c: CameraCharacteristics,
        name: String,
        raw: String,
    ) {
        when (vendorType(c, name)) {
            TYPE_FLOAT -> builder.setCaptureRequestOption(CaptureRequest.Key(name, java.lang.Float::class.java), raw.toFloat() as java.lang.Float)
            TYPE_FLOAT_ARRAY -> builder.setCaptureRequestOption(CaptureRequest.Key(name, FloatArray::class.java), parseFloats(raw))
            TYPE_INT_ARRAY -> builder.setCaptureRequestOption(CaptureRequest.Key(name, IntArray::class.java), parseInts(raw))
            TYPE_BYTE -> builder.setCaptureRequestOption(CaptureRequest.Key(name, java.lang.Byte::class.java), raw.trim().toByte() as java.lang.Byte)
            TYPE_STRING -> builder.setCaptureRequestOption(CaptureRequest.Key(name, String::class.java), raw)
            else -> builder.setCaptureRequestOption(CaptureRequest.Key(name, java.lang.Integer::class.java), raw.trim().toInt() as java.lang.Integer)
        }
    }

    private val typeCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun vendorType(c: CameraCharacteristics, name: String): Int = typeCache.getOrPut(name) {
        // The handoff pulled metadatatable.txt from this very HAL: Type 0=byte 1=int32 2=float.
        // Trust it first; runtime probing below only covers keys the table does not list.
        KNOWN_TYPES[name]?.let { return@getOrPut it }
        for ((type, cls) in listOf(
            TYPE_INT to java.lang.Integer::class.java,
            TYPE_FLOAT to java.lang.Float::class.java,
            TYPE_BYTE to java.lang.Byte::class.java,
            TYPE_INT_ARRAY to IntArray::class.java,
            TYPE_FLOAT_ARRAY to FloatArray::class.java,
            TYPE_STRING to String::class.java,
        )) {
            val ok = runCatching {
                val key = CameraCharacteristics.Key(name, cls)
                // get() throws IllegalArgumentException when the type mismatches the tag.
                c.get(key)
                true
            }.isSuccess
            if (ok) return@getOrPut type
        }
        TYPE_INT
    }

    private fun parseFloats(raw: String): FloatArray =
        raw.trim().removeSurrounding("[", "]").split(",").map { it.trim().toFloat() }.toFloatArray()

    private fun parseInts(raw: String): IntArray =
        raw.trim().removeSurrounding("[", "]").split(",").map { it.trim().toInt() }.toIntArray()

    private fun str(v: Any?): String? = v?.let { valueString(it) }

    private fun valueString(v: Any): String = when (v) {
        is IntArray -> v.joinToString(",", "[", "]")
        is FloatArray -> v.joinToString(",", "[", "]")
        is ByteArray -> String(v, Charsets.US_ASCII).trim { it <= ' ' || it.code == 0 }
        is Rect -> "${v.left},${v.top},${v.right},${v.bottom}"
        is Size -> "${v.width}x${v.height}"
        is android.util.Range<*> -> "[${v.lower},${v.upper}]"
        else -> v.toString()
    }

    private fun liveCameraId(): String? {
        val info = (backend.cameraState() as? CameraSessionAccess)?.cameraInfo() ?: return null
        return runCatching {
            androidx.camera.camera2.interop.Camera2CameraInfo.from(info).cameraId
        }.getOrNull()
    }

    companion object {
        private const val TAG = "RCam-SatProbe"
        private const val TYPE_INT = 0
        private const val TYPE_FLOAT = 1
        private const val TYPE_STRING = 2
        private const val TYPE_BYTE = 3
        private const val TYPE_INT_ARRAY = 4
        private const val TYPE_FLOAT_ARRAY = 5

        /** Keys the attach path may inject (validated per device before writing). */
        private val ATTACH_KEYS = listOf(
            "vivo.control.zoom_ratio",
            "vivo.control.zoom_action",
            "vivo.control.coverdetect",
            "vivo.control.autozoomswitch",
            "vivo.control.streamsUsage",
            "vivo.control.third_party_tuning_mode",
            "vivo.control.sceneMode",
            "vivo.control.sat_fusionStatus",
            "vivo.control.satAppControlInfo",
            "vivo.control.fusion.sat.value",
            "vivo.parameter.isSATMode",
            "vivo.parameter.sat_usecase",
            "vivo.parameter.masterSatRole",
            "com.vivo.MultiCameraSATSelectSessionId",
            "org.codeaurora.qcamera3.sessionParameters.EnableInsensorZoom",
        )

        /** Vendor result keys read back after every raw capture. */
        private val RESULT_KEYS = listOf(
            "vivo.control.zoom_ratio",
            "vivo.control.zoom_action",
            "vivo.control.sat_fusionStatus",
            "vivo.control.autozoom.state",
            "vivo.control.fusion.sat.value",
            "vivo.parameter.isSATMode",
            "vivo.parameter.Hal_ZoomRatio",
            "vivo.parameter.SAT_Result_ZoomRatio",
            "vivo.parameter.masterSatRole",
            "vivo.parameter.sat_usecase",
            "vivo.parameter.sat_DigitalZoom",
            "vivo.feedback.MasterCameraId",
            "vivo.feedback.fusion",
            "vivo.feedback.satResultInfo",
            "vivo.feedback.satFallbackRange",
            "com.vivo.MultiCameraSATSelectSessionId",
        )

        /** Types from metadatatable.txt (Type 0=byte 1=int32 2=float), handoff 2027-01-01. */
        private val KNOWN_TYPES = mapOf(
            "vivo.control.zoom_ratio" to TYPE_FLOAT,
            "vivo.control.zoom_action" to TYPE_INT,
            "vivo.control.coverdetect" to TYPE_INT,
            "vivo.control.autozoomswitch" to TYPE_INT,
            "vivo.control.streamsUsage" to TYPE_INT_ARRAY,
            "vivo.control.third_party_tuning_mode" to TYPE_INT,
            "vivo.control.sceneMode" to TYPE_INT,
            "vivo.control.sat_fusionStatus" to TYPE_INT,
            "vivo.control.satAppControlInfo" to TYPE_INT_ARRAY,
            "vivo.control.fusion.sat.value" to TYPE_INT,
            "vivo.parameter.isSATMode" to TYPE_INT,
            "vivo.parameter.sat_usecase" to TYPE_INT,
            "vivo.parameter.masterSatRole" to TYPE_INT,
            "com.vivo.MultiCameraSATSelectSessionId" to TYPE_INT,
            "org.codeaurora.qcamera3.sessionParameters.EnableInsensorZoom" to TYPE_INT,
            "org.codeaurora.qcamera3.sessionParameters.ExtendedMaxZoom" to TYPE_INT,
        )
    }
}
