package com.lzzyha.rcam.node

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.lzzyha.rcam.core.NodeSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * CameraX wrapper that turns the phone into a headless camera node.
 *
 * Idle:  Preview + ImageAnalysis (MJPEG source) + ImageCapture (still photos)
 * Busy : Preview + VideoCapture, because recording and analysis do not always coexist
 *        on limited hardware.
 *
 * The [Preview] use case is created once and never unbound while the app is alive, so
 * switching between idle and recording only swaps the other use cases. Rebuilding the
 * whole session (unbindAll + bind) closes the camera and freezes the viewfinder for
 * seconds on some tablets; keeping the preview bound avoids that gap entirely.
 */
class CameraController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val frameSink: (ByteArray) -> Unit,
    private val errorSink: (String) -> Unit,
) : com.lzzyha.rcam.core.CameraSessionAccess {

    // ---- debug probe access (see src/debug SatProbe); no production behaviour change ----
    override fun cameraControl(): androidx.camera.core.CameraControl? = camera?.cameraControl
    override fun cameraInfo(): CameraInfo? = camera?.cameraInfo
    override fun sessionDescription(): String =
        "lens=${lensLabel()} effectiveZoom=$effectiveZoom recording=$isRecording saving=$isSaving bound=${boundUseCases.size}"

    /** Debug: suspend the automatic black-frame lens hopping so a 0.6x experiment is not disturbed. */
    @Volatile
    var darkSkipEnabled: Boolean = true

    /** Debug: latest analysis-frame luma stats + selected result metadata, sampled in [analyze]. */
    @Volatile
    var debugFrameJson: String = "{}"

    /** Debug: rebind the idle use cases (forces a fresh session when [force]). */
    fun debugRebind(force: Boolean) = rebindAsync(force)
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "rcam-camera").apply { isDaemon = true }
    }

    /**
     * The video pipeline must not share [cameraExecutor]: stopRecording() waits on this thread
     * for the Finalize event, so putting Recorder on the same executor deadlocks the stop for
     * the whole timeout (measured 8s before this split).
     */
    private val videoExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "rcam-video").apply { isDaemon = true }
    }
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val orientation = DeviceOrientation(context)

    @Volatile
    var settings: NodeSettings = NodeSettings()

    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var camera: androidx.camera.core.Camera? = null
    private var recording: Recording? = null
    private var recordingStartedAt = 0L
    private val finalizeLatch = AtomicReference<CountDownLatch?>(null)

    private val boundUseCases = ArrayList<UseCase>()

    @Volatile
    private var finalizeEvent: VideoRecordEvent.Finalize? = null

    @Volatile
    var isRecording: Boolean = false
        private set

    /** True between "stop pressed" and "file finalized"; the UI shows a saving state. */
    @Volatile
    var isSaving: Boolean = false
        private set

    @Volatile
    private var lastFrameAt = 0L

    @Volatile
    var lastError: String = ""
        private set

    /** Live viewfinder surface, provided by the on-device camera UI. */
    @Volatile
    private var previewProvider: Preview.SurfaceProvider? = null

    /**
     * Index into [ProcessCameraProvider.availableCameraInfos], not "front or back".
     * Modded / foldable devices expose several rear cameras and the first one is not
     * always the lens that actually sees light, so the button cycles through all of them.
     */
    @Volatile
    private var lensIndex: Int = 0

    @Volatile
    private var torchOn: Boolean = false

    /** System clock of the last bind, used to give a fresh lens time to deliver light before judging it. */
    @Volatile
    private var bindAt: Long = 0L

    /** Remaining automatic "this lens is black, try the next" hops for this session. */
    @Volatile
    private var probeBudget: Int = 0

    /** Last lens that actually produced light, so the next launch opens straight onto it. */
    private val prefs = context.getSharedPreferences("rcam", Context.MODE_PRIVATE)

    fun attachPreview(surfaceProvider: Preview.SurfaceProvider) {
        previewProvider = surfaceProvider
        preview?.let { runCatching { it.setSurfaceProvider(surfaceProvider) } }
        if (!isRecording && !isSaving) rebindAsync(force = false)
    }

    fun detachPreview() {
        previewProvider = null
        if (!isRecording && !isSaving) rebindAsync(force = false)
    }

    /**
     * Rebinding needs the main thread, so it can never be awaited from the main thread
     * itself (that would deadlock for the whole timeout). UI callers use this fire-and-forget
     * variant; the camera thread does the waiting.
     */
    private fun rebindAsync(force: Boolean) {
        cameraExecutor.execute {
            runCatching { bindIdleInternal(force) }.onFailure {
                lastError = it.message ?: "camera bind failed"
                errorSink(lastError)
            }
        }
    }

    /** Cycles to the next physical/logical camera; returns a human label for the UI. */
    fun switchLens(): String {
        if (isRecording) return lensLabel()
        val list = cameraInfos()
        if (list.isNotEmpty()) {
            lensIndex = (lensIndex + 1) % list.size
            android.util.Log.i("RCam-Camera", "lens -> ${lensLabel()}")
            rebindAsync(force = true)
        }
        return lensLabel()
    }

    fun lensLabel(): String {
        val list = cameraInfos()
        if (list.isEmpty()) return "镜头 0/0"
        val i = lensIndex % list.size
        val name = when (facing(list[i])) {
            CameraSelector.LENS_FACING_BACK -> "后置"
            CameraSelector.LENS_FACING_FRONT -> "前置"
            else -> "外接"
        }
        val id = cameraIdOf(list[i])?.let { " #$it" } ?: ""
        return "镜头 ${i + 1}/${list.size} · $name$id"
    }

    /**
     * Lenses that actually see light on this modded unit come first.
     *
     * The folding phone this app was tuned on has its inner screen removed and only the
     * cover panel alive; its main rear sensor (logical id 0) opens but hands back black
     * frames plus ERROR_CAMERA_DEVICE, while id 4 works. Ordering the working ones first
     * keeps the app usable without the user having to cycle blindly.
     */
    private fun cameraInfos(): List<CameraInfo> =
        runCatching { provider?.availableCameraInfos ?: emptyList() }.getOrDefault(emptyList())

    /** Index of the lens that last produced real frames, so a restart opens straight onto it. */
    private fun savedLensIndex(size: Int): Int =
        runCatching { prefs.getInt(KEY_GOOD_LENS, 0) }.getOrDefault(0).let { if (size == 0) 0 else it.mod(size) }

    private fun rememberLens(index: Int) {
        if (runCatching { prefs.getInt(KEY_GOOD_LENS, -1) }.getOrDefault(-1) == index) return
        runCatching { prefs.edit().putInt(KEY_GOOD_LENS, index).apply() }
    }

    private fun cameraIdOf(info: CameraInfo): String? =
        runCatching { Camera2CameraInfo.from(info).cameraId }.getOrNull()

    private fun currentInfo(): CameraInfo? {
        val list = cameraInfos()
        return if (list.isEmpty()) null else list[lensIndex % list.size]
    }

    fun hasFlash(): Boolean = runCatching { camera?.cameraInfo?.hasFlashUnit() == true }.getOrDefault(false)

    fun setTorch(on: Boolean): Boolean {
        torchOn = on
        val ok = runCatching { camera?.cameraControl?.enableTorch(on) }.isSuccess
        if (!ok) torchOn = false
        return ok
    }

    fun isTorchOn(): Boolean = torchOn

    fun lensCount(): Int = runCatching { provider?.availableCameraInfos?.size ?: 0 }.getOrDefault(0)

    /**
     * Supported zoom range, floored at 1x on this unit.
     *
     * The X Flip's ultra-wide (physical id 3, f=2.28) is healthy: the stock vivo camera shows a
     * real 0.6x picture. But every third-party client gets all-black frames from it. Verified with
     * raw Camera2 on logical camera "1": avgY 107 at 1x, 0 at 0.6x — mid-session switch, zoom set in
     * session parameters, vendor tag `vivo.control.zoom_ratio` alone or together with
     * `CONTROL_ZOOM_RATIO`, and even a clone of the stock camera's whole 119-key request (scene mode,
     * streamsUsage, crop region, JPEG stream included) all stay black. The block is per client inside
     * the vivo camera stack, not in our request, so 0.6x is not offered. [setVendorZoom] is kept for
     * the day that restriction is lifted.
     */
    fun zoomRange(): Pair<Float, Float> = runCatching {
        val state = camera?.cameraInfo?.zoomState?.value ?: return@runCatching 1f to 1f
        maxOf(state.minZoomRatio, MIN_USABLE_ZOOM) to state.maxZoomRatio
    }.getOrDefault(1f to 1f)

    /** Effective zoom, including the vendor-driven ultra-wide step that CameraX cannot report. */
    @Volatile
    private var effectiveZoom: Float = 1f

    fun currentZoom(): Float = effectiveZoom

    /** System clock of the last zoom change; the stream can stay black briefly while the lens hands off. */
    @Volatile
    private var zoomChangedAt: Long = 0L

    private val vendorZoomKey = android.hardware.camera2.CaptureRequest.Key<Float>(
        "vivo.control.zoom_ratio", Float::class.javaObjectType,
    )

    /** Push a zoom value into the vivo HAL's own zoom pipeline (applies to every bound use case). */
    private fun setVendorZoom(value: Float): Boolean {
        val control = camera?.cameraControl ?: return false
        return runCatching {
            val options = androidx.camera.camera2.interop.CaptureRequestOptions.Builder()
                .setCaptureRequestOption(vendorZoomKey, value)
                .build()
            androidx.camera.camera2.interop.Camera2CameraControl.from(control)
                .setCaptureRequestOptions(options)
            true
        }.getOrElse {
            android.util.Log.w("RCam-Camera", "vendor zoom $value failed: $it")
            false
        }
    }

    fun setZoom(ratio: Float): Boolean = runCatching {
        val range = zoomRange()
        val target = ratio.coerceIn(range.first, range.second)
        zoomChangedAt = SystemClock.elapsedRealtime()
        val control = camera?.cameraControl ?: return@runCatching false
        if (target < 0.95f && setVendorZoom(target)) {
            // Ultra-wide: leave CameraX at 1x, the vivo HAL does the lens switch itself.
            control.setZoomRatio(1f)
        } else {
            setVendorZoom(1f)
            control.setZoomRatio(target.coerceAtLeast(1f))
        }
        effectiveZoom = target
        true
    }.getOrDefault(false)

    fun start() = onCamera {
        orientation.startTracking()
        openProvider()
        val list = cameraInfos()
        android.util.Log.i(
            "RCam-Camera",
            "available cameras: " + list.joinToString { "id=${cameraIdOf(it)} facing=${facing(it)} zoom=${runCatching { it.zoomState.value?.minZoomRatio }.getOrNull()}..${runCatching { it.zoomState.value?.maxZoomRatio }.getOrNull()}" },
        )
        lensIndex = savedLensIndex(list.size)
        probeBudget = list.size
        bindIdleInternal(force = true)
    }

    fun stop() = onCamera {
        runCatching { recording?.close() }
        recording = null
        isRecording = false
        isSaving = false
        onMain {
            provider?.unbindAll()
            boundUseCases.clear()
        }
        preview = null
        provider = null
        imageAnalysis = null
        imageCapture = null
        videoCapture = null
        camera = null
    }

    fun shutdown() {
        runCatching { stop() }
        orientation.stopTracking()
        cameraExecutor.shutdownNow()
        videoExecutor.shutdownNow()
    }

    /** Accelerometer orientation, mirrored for the front lens. */
    private fun captureRotation(): Int {
        val device = orientation.rotation
        // Lying flat makes the accelerometer useless, so fall back to how the UI is rotated.
        val chosen = if (orientation.reliable) device else displayRotation().takeIf { it >= 0 } ?: device
        val mirror = currentInfo()?.let { facing(it) == CameraSelector.LENS_FACING_FRONT } == true
        return DeviceOrientation.surfaceRotation(if (mirror) OrientationMath.mirror(chosen) else chosen)
    }

    private fun displayRotation(): Int = runCatching {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            (context as? android.app.Activity)?.display?.rotation ?: -1
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(android.view.WindowManager::class.java))?.defaultDisplay?.rotation ?: -1
        }
    }.getOrDefault(-1)

    fun applySettings(updated: NodeSettings) = onCamera {
        settings = updated
        if (!isRecording && !isSaving) bindIdleInternal(force = true)
    }

    fun capturePhoto(target: File) = onCamera {
        if (isRecording) throw IllegalStateException("cannot take a photo while recording")
        val capture = imageCapture ?: throw IllegalStateException("camera is busy")
        // Orientation may have changed since the use case was bound (and the display may
        // be rotation-locked), so read the sensor right before the shot.
        capture.targetRotation = captureRotation()
        android.util.Log.i("RCam-Camera", "photo targetRotation=${capture.targetRotation}, sensor=${orientation.sensorDegrees}")
        val options = ImageCapture.OutputFileOptions.Builder(target).build()
        val latch = CountDownLatch(1)
        var failure: String? = null
        capture.takePicture(options, mainExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                latch.countDown()
            }

            override fun onError(exception: ImageCaptureException) {
                failure = exception.message ?: "capture error ${exception.imageCaptureError}"
                latch.countDown()
            }
        })
        if (!latch.await(20, TimeUnit.SECONDS)) throw IllegalStateException("photo capture timed out")
        failure?.let {
            target.delete()
            throw IllegalStateException(it)
        }
        if (!target.exists() || target.length() == 0L) {
            target.delete()
            throw IllegalStateException("photo capture produced no data")
        }
    }

    fun startRecording(target: File) = onCamera {
        if (isRecording) throw IllegalStateException("already recording")
        val cameraProvider = openProvider()
        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.from(qualityOf(settings.videoQuality), FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)),
            )
            .setExecutor(videoExecutor)
            .build()
        val video = VideoCapture.withOutput(recorder)
        video.targetRotation = captureRotation()
        android.util.Log.i("RCam-Camera", "record targetRotation=${video.targetRotation}, sensor=${orientation.sensorDegrees}")

        // Swap ImageAnalysis/ImageCapture for VideoCapture; the preview keeps running.
        onMain {
            val uses = ArrayList<UseCase>()
            ensurePreview()?.let { uses.add(it) }
            uses.add(video)
            bindLocked(cameraProvider, uses, force = false)
        }
        videoCapture = video

        val pending = video.output.prepareRecording(context, FileOutputOptions.Builder(target).build())
        val prepared = if (settings.recordAudio && hasAudioPermission()) pending.withAudioEnabled() else pending
        val latch = CountDownLatch(1)
        finalizeLatch.set(latch)
        finalizeEvent = null
        recordingStartedAt = SystemClock.elapsedRealtime()
        recording = prepared.start(mainExecutor) { event ->
            if (event is VideoRecordEvent.Finalize) {
                finalizeEvent = event
                latch.countDown()
            }
        }
        isRecording = true
    }

    fun stopRecording(): Long = onCamera {
        val current = recording ?: throw IllegalStateException("not recording")
        isSaving = true
        val t0 = SystemClock.elapsedRealtime()
        try {
            current.stop()
            // Finalize may take a moment on slow storage, but the preview stays live
            // because the Preview use case is never unbound.
            val event = finalizeLatch.get()?.let { latch ->
                latch.await(8, TimeUnit.SECONDS)
                finalizeEvent
            }
            val stoppedAt = SystemClock.elapsedRealtime()
            val duration = stoppedAt - recordingStartedAt
            isRecording = false
            recording = null
            videoCapture = null
            finalizeLatch.set(null)
            bindIdleInternal(force = false, fromStop = true)
            android.util.Log.i(
                "RCam-Camera",
                "record stop: stop()=${stoppedAt - t0}ms, rebind=${SystemClock.elapsedRealtime() - stoppedAt}ms",
            )
            if (event != null && event.hasError() && event.error != VideoRecordEvent.Finalize.ERROR_NONE) {
                throw IllegalStateException("recording finalize error ${event.error}")
            }
            duration
        } finally {
            isSaving = false
        }
    }

    private fun openProvider(): ProcessCameraProvider {
        provider?.let { return it }
        val future = ProcessCameraProvider.getInstance(context)
        val created = future.get(15, TimeUnit.SECONDS)
        provider = created
        return created
    }

    /**
     * Some tablets (e.g. Lenovo TB322FC on Android 16) do not report LENS_FACING in camera
     * characteristics, which makes CameraX reject DEFAULT_BACK_CAMERA. Pick the concrete
     * CameraInfo instead and match it with a CameraFilter, so binding never depends on
     * lens-facing metadata.
     */
    private fun selector(cameraProvider: ProcessCameraProvider): CameraSelector {
        val infos = runCatching { cameraProvider.availableCameraInfos }.getOrDefault(emptyList())
        val chosen = infos.getOrNull(lensIndex % (infos.size.coerceAtLeast(1)))
            ?: infos.firstOrNull { facing(it) == CameraSelector.LENS_FACING_BACK }
            ?: infos.firstOrNull()
            ?: return CameraSelector.DEFAULT_BACK_CAMERA
        android.util.Log.i("RCam-Camera", "bind ${lensLabel()}")
        return CameraSelector.Builder()
            .addCameraFilter { candidates -> candidates.filter { it == chosen } }
            .build()
    }

    /** The preview use case is created once and reused for the whole session. */
    private fun ensurePreview(): Preview? {
        val surface = previewProvider ?: return preview
        val existing = preview
        if (existing != null) {
            runCatching { existing.setSurfaceProvider(surface) }
            return existing
        }
        return Preview.Builder().build().also {
            it.setSurfaceProvider(surface)
            preview = it
        }
    }

    private fun facing(info: CameraInfo): Int? = runCatching { info.lensFacing }.getOrNull()

    private fun buildAnalysis(width: Int, height: Int): ImageAnalysis {
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        runCatching { analysis.setTargetResolution(Size(width, height)) }
        return analysis.build().also { it.setAnalyzer(cameraExecutor) { image -> analyze(image) } }
    }

    fun bindIdle(force: Boolean = false) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            rebindAsync(force)
            return
        }
        onCamera { bindIdleInternal(force) }
    }

    private fun bindIdleInternal(force: Boolean, fromStop: Boolean = false) {
        if (isRecording) return
        if (isSaving && !fromStop) return
        val cameraProvider = openProvider()
        val width = settings.previewWidth.coerceIn(480, 1920)
        val height = (width * 3) / 4

        val capture = imageCapture ?: ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setJpegQuality(settings.photoQuality)
            // Cap stills at the ultra-wide's native maximum (4032x3024). The logical camera also
            // offers 4096x3072 (main sensor only); with a 4096-wide JPEG stream bound, zooming
            // below 1x to the ultra-wide on this HAL yields black frames for the whole session.
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(ULTRAWIDE_MAX_WIDTH, ULTRAWIDE_MAX_HEIGHT),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                        ),
                    )
                    .build(),
            )
            .build()
        capture.targetRotation = captureRotation()
        val analysis = imageAnalysis ?: buildAnalysis(width, height)

        val bound = runCatching {
            onMain {
                val uses = ArrayList<UseCase>()
                ensurePreview()?.let { uses.add(it) }
                uses.add(analysis)
                uses.add(capture)
                bindLocked(cameraProvider, uses, force)
            }
        }.isSuccess

        val ok = bound || runCatching {
            onMain {
                // Retry without a requested resolution when the size is unsupported.
                val fallbackAnalysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build()
                fallbackAnalysis.setAnalyzer(cameraExecutor) { image -> analyze(image) }
                val uses = ArrayList<UseCase>()
                ensurePreview()?.let { uses.add(it) }
                uses.add(fallbackAnalysis)
                uses.add(capture)
                bindLocked(cameraProvider, uses, force = true)
                imageAnalysis = fallbackAnalysis
            }
        }.isSuccess

        if (!ok) {
            lastError = "无法绑定相机（设备不支持所需用例）"
            errorSink(lastError)
            return
        }
        imageCapture = capture
        videoCapture = null
        lastError = ""
    }

    /**
     * Diffs the requested use cases against what is already bound and only adds/removes the
     * difference, so a shared [Preview] survives every idle <-> recording switch.
     * Must run on the main thread.
     */
    private fun bindLocked(provider: ProcessCameraProvider, uses: List<UseCase>, force: Boolean) {
        if (force) {
            provider.unbindAll()
        } else {
            val stale = boundUseCases.filter { old -> uses.none { it === old } }
            if (stale.isNotEmpty()) provider.unbind(*stale.toTypedArray())
        }
        val added = if (force) uses else uses.filter { new -> boundUseCases.none { it === new } }
        if (added.isNotEmpty()) {
            camera = provider.bindToLifecycle(lifecycleOwner, selector(provider), *added.toTypedArray())
            // A fresh Camera object loses the vendor capture-request options; re-apply the ultra-wide step.
            if (effectiveZoom < 0.95f) setVendorZoom(effectiveZoom)
        }
        boundUseCases.clear()
        boundUseCases.addAll(uses)
        bindAt = SystemClock.elapsedRealtime()
    }

    /**
     * A dead, covered or display-locked sensor still opens and streams frames — they are just
     * all black. Instead of leaving a black viewfinder, hop to the next lens once per lens.
     */
    private fun skipIfDark(nv21: ByteArray, ySize: Int, now: Long): Boolean {
        if (!darkSkipEnabled) return false
        if (isRecording || isSaving) return false
        if (now - bindAt < 1200) return false
        // Below 1x the logical camera hands off to its ultra-wide lens; black frames there are
        // a zoom problem, not a dead lens, so never hop lenses (or reset zoom) because of them.
        if (currentZoom() < 0.95f) return false
        // Handing the stream back from the ultra-wide to the main lens can take a moment and
        // show black frames meanwhile; only a lens that stays dark is actually dead.
        if (now - zoomChangedAt < ZOOM_SETTLE_MS) return false
        var sum = 0L
        var samples = 0
        var i = 0
        while (i < ySize) {
            sum += nv21[i].toInt() and 0xFF
            samples++
            i += 257
        }
        if (samples == 0) return false
        val avg = (sum / samples).toInt()
        if (avg >= DARK_LEVEL) {
            // This lens sees light; start straight on it next time.
            rememberLens(lensIndex)
            return false
        }
        if (probeBudget <= 0) return false
        probeBudget--
        android.util.Log.i("RCam-Camera", "black frames on ${lensLabel()} (avgY=$avg), trying next lens")
        val list = cameraInfos()
        if (list.isEmpty()) return false
        lensIndex = (lensIndex + 1) % list.size
        rebindAsync(force = true)
        return true
    }

    private fun analyze(image: ImageProxy) {
        try {
            val interval = (1000L / settings.previewFps.coerceIn(1, 30)).coerceAtLeast(20L)
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameAt < interval) return
            lastFrameAt = now

            val nv21 = toNv21(image)
            sampleDebugFrame(image, nv21, now)
            if (skipIfDark(nv21, image.width * image.height, now)) return
            val yuv = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
            val raw = ByteArrayOutputStream(96 * 1024)
            yuv.compressToJpeg(Rect(0, 0, image.width, image.height), PREVIEW_QUALITY, raw)
            val frame = transform(raw.toByteArray(), image.imageInfo.rotationDegrees, settings.previewWidth)
            frameSink(frame)
        } catch (t: Throwable) {
            lastError = "analysis: ${t.message}"
            errorSink(lastError)
        } finally {
            image.close()
        }
    }

    /**
     * Cheap per-frame probe record: mean luma over a stride sample plus the zoom/SAT
     * related result keys. Runs for every analyzed frame; costs one pass over ~1/257
     * of the Y plane and a handful of metadata reads.
     */
    private fun sampleDebugFrame(image: ImageProxy, nv21: ByteArray, now: Long) {
        runCatching {
            val ySize = image.width * image.height
            var sum = 0L
            var samples = 0
            var i = 0
            while (i < ySize) {
                sum += nv21[i].toInt() and 0xFF
                samples++
                i += 257
            }
            val avgY = if (samples > 0) (sum.toDouble() / samples) else -1.0
            val info = image.imageInfo
            // CameraX 1.3.4 hides the TotalCaptureResult behind an internal bridge; it can
            // legitimately be null for synthetic frames, so every read stays optional.
            val result: android.hardware.camera2.CaptureResult? = runCatching {
                androidx.camera.core.impl.CameraCaptureResults
                    .retrieveCameraCaptureResult(info)?.captureResult
            }.getOrNull()
            val zoomResult = runCatching {
                result?.get(android.hardware.camera2.CaptureResult.CONTROL_ZOOM_RATIO)
            }.getOrNull()
            val crop = runCatching {
                result?.get(android.hardware.camera2.CaptureResult.SCALER_CROP_REGION)
            }.getOrNull()
            val vendorReads = LinkedHashMap<String, Any?>()
            if (result != null) {
                for (name in DEBUG_RESULT_KEYS) {
                    vendorReads[name] = runCatching {
                        result.get(debugResultKey(name))
                    }.getOrNull()?.let { debugValueString(it) }
                }
            }
            debugFrameJson = com.lzzyha.rcam.core.Json.obj(
                "at" to now,
                "frameNumber" to runCatching { result?.frameNumber }.getOrNull(),
                "timestamp" to info.timestamp,
                "size" to "${image.width}x${image.height}",
                "avgY" to avgY,
                "zoomResult" to zoomResult,
                "cropRegion" to (crop?.let { "${it.left},${it.top},${it.right},${it.bottom}" }),
                "vendor" to vendorReads,
                "effectiveZoom" to effectiveZoom,
            )
        }
    }

    private fun toNv21(image: ImageProxy): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val chromaHeight = (height + 1) / 2
        val chromaWidth = (width + 1) / 2
        val out = ByteArray(ySize + chromaHeight * chromaWidth * 2)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        var pos = 0
        for (row in 0 until height) {
            var offset = row * yPlane.rowStride
            for (col in 0 until width) {
                out[pos++] = yBuffer.get(minOf(offset, yBuffer.limit() - 1))
                offset += yPlane.pixelStride
            }
        }
        for (row in 0 until chromaHeight) {
            var uOffset = row * uPlane.rowStride
            var vOffset = row * vPlane.rowStride
            for (col in 0 until chromaWidth) {
                out[pos++] = vBuffer.get(minOf(vOffset, vBuffer.limit() - 1))
                out[pos++] = uBuffer.get(minOf(uOffset, uBuffer.limit() - 1))
                uOffset += uPlane.pixelStride
                vOffset += vPlane.pixelStride
            }
        }
        return out
    }

    private fun transform(jpeg: ByteArray, rotationDegrees: Int, maxWidth: Int): ByteArray {
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
        val rotated: Bitmap = if (rotationDegrees % 360 != 0) {
            val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        } else {
            src
        }
        val scaled: Bitmap = if (rotated.width > maxWidth) {
            val ratio = maxWidth.toFloat() / rotated.width
            Bitmap.createScaledBitmap(rotated, maxWidth, (rotated.height * ratio).toInt().coerceAtLeast(1), true)
        } else {
            rotated
        }
        if (rotated === src && scaled === rotated) return jpeg
        val out = ByteArrayOutputStream(96 * 1024)
        scaled.compress(Bitmap.CompressFormat.JPEG, PREVIEW_QUALITY, out)
        if (scaled !== src) scaled.recycle()
        if (rotated !== src) rotated.recycle()
        src.recycle()
        return out.toByteArray()
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun qualityOf(name: String): Quality = when (name.uppercase()) {
        "SD" -> Quality.SD
        "HD" -> Quality.HD
        "UHD" -> Quality.UHD
        else -> Quality.FHD
    }

    private fun <T> onCamera(block: () -> T): T {
        val future = cameraExecutor.submit(Callable { block() })
        return try {
            future.get(45, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            val cause = e.cause
            if (cause is IllegalStateException) throw cause
            if (cause is RuntimeException) throw cause
            throw IllegalStateException(cause?.message ?: "camera operation failed", cause)
        }
    }

    /** Runs [block] on the main thread and waits for the result, as CameraX binding requires. */
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var value: T? = null
        var failure: Throwable? = null
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                value = block()
            } catch (t: Throwable) {
                failure = t
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(30, TimeUnit.SECONDS)) throw IllegalStateException("main thread timeout")
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    companion object {
        private const val PREVIEW_QUALITY = 72

        /**
         * Camera ids known to deliver light on this folded, cover-only unit, used only as a
         * fallback ordering hint; the remembered working lens wins over it.
         */
        private val PREFERRED_IDS = listOf("4")

        /** Mean luma below this counts as "no picture at all" (JPEG-black is 0..4). */
        private const val DARK_LEVEL = 6

        /** Grace period after a zoom change before black frames may be blamed on the lens. */
        private const val ZOOM_SETTLE_MS = 2000L

        /** Largest still this camera can output (also bounds the 1x preview bound). */
        private const val ULTRAWIDE_MAX_WIDTH = 4032
        private const val ULTRAWIDE_MAX_HEIGHT = 3024

        /** Smallest zoom step offered. 0.6x is hidden: the vivo HAL hands third-party clients black
         *  ultra-wide frames (the stock camera gets a picture with the very same request). */
        private const val MIN_USABLE_ZOOM = 1f

        /** Preference key holding the camera id that last produced a real picture. */
        private const val KEY_GOOD_LENS = "goodLens"

        /** Vendor result keys sampled per analysis frame for the SAT probe. */
        private val DEBUG_RESULT_KEYS = listOf(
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
            "vivo.feedback.MasterCameraId",
            "vivo.feedback.fusion",
            "vivo.feedback.satResultInfo",
            "vivo.feedback.satFallbackRange",
            "com.vivo.MultiCameraSATSelectSessionId",
            "com.vivo.satCameraActiveRange",
            "com.vivo.satMasterSelectRange",
            "android.logicalMultiCamera.activePhysicalId",
        )

        private val debugKeyCache = java.util.concurrent.ConcurrentHashMap<String, android.hardware.camera2.CaptureResult.Key<Any>>()

        @Suppress("UNCHECKED_CAST")
        private fun debugResultKey(name: String): android.hardware.camera2.CaptureResult.Key<Any> =
            debugKeyCache.getOrPut(name) {
                // Type-erased key: CaptureResult.get() looks values up by name, the class
                // token is only used for the generic cast which we immediately stringify.
                android.hardware.camera2.CaptureResult.Key(name, Any::class.java) as android.hardware.camera2.CaptureResult.Key<Any>
            }

        private fun debugValueString(v: Any): String = when (v) {
            is IntArray -> v.joinToString(",", "[", "]")
            is FloatArray -> v.joinToString(",", "[", "]")
            is ByteArray -> String(v, Charsets.US_ASCII).trim { it <= ' ' || it.code == 0 }
            is android.graphics.Rect -> "${v.left},${v.top},${v.right},${v.bottom}"
            is android.util.Size -> "${v.width}x${v.height}"
            is android.util.Range<*> -> "[${v.lower},${v.upper}]"
            else -> v.toString()
        }
    }
}
