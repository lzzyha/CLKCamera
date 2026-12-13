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
) {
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

    @Volatile
    private var useFrontLens: Boolean = false

    @Volatile
    private var torchOn: Boolean = false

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

    /** Swaps front/back lens; returns true when the front lens is now active. */
    fun switchLens(): Boolean {
        if (isRecording) return useFrontLens
        useFrontLens = !useFrontLens
        rebindAsync(force = true)
        return useFrontLens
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

    /** Supported zoom range (1f..1f when the device exposes no zoom). */
    fun zoomRange(): Pair<Float, Float> = runCatching {
        val state = camera?.cameraInfo?.zoomState?.value ?: return@runCatching 1f to 1f
        state.minZoomRatio to state.maxZoomRatio
    }.getOrDefault(1f to 1f)

    fun currentZoom(): Float =
        runCatching { camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f }.getOrDefault(1f)

    fun setZoom(ratio: Float): Boolean = runCatching {
        val range = zoomRange()
        camera?.cameraControl?.setZoomRatio(ratio.coerceIn(range.first, range.second))
        true
    }.getOrDefault(false)

    fun start() = onCamera {
        orientation.startTracking()
        openProvider()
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
        return DeviceOrientation.surfaceRotation(if (useFrontLens) OrientationMath.mirror(chosen) else chosen)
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
        val back = infos.firstOrNull { facing(it) == CameraSelector.LENS_FACING_BACK }
        val front = infos.firstOrNull { facing(it) == CameraSelector.LENS_FACING_FRONT }
        val chosen = if (useFrontLens) {
            front ?: back ?: infos.firstOrNull()
        } else {
            back ?: front ?: infos.firstOrNull()
        } ?: return CameraSelector.DEFAULT_BACK_CAMERA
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
        }
        boundUseCases.clear()
        boundUseCases.addAll(uses)
    }

    private fun analyze(image: ImageProxy) {
        try {
            val interval = (1000L / settings.previewFps.coerceIn(1, 30)).coerceAtLeast(20L)
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameAt < interval) return
            lastFrameAt = now

            val nv21 = toNv21(image)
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
    }
}
