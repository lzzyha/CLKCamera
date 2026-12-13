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
 * Idle:  ImageAnalysis (MJPEG source) + ImageCapture (still photos)
 * Busy : VideoCapture only, because recording and analysis do not always coexist
 *        on limited hardware.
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
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    @Volatile
    var settings: NodeSettings = NodeSettings()

    private var provider: ProcessCameraProvider? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var camera: androidx.camera.core.Camera? = null
    private var recording: Recording? = null
    private var recordingStartedAt = 0L
    private val finalizeLatch = AtomicReference<CountDownLatch?>(null)
    @Volatile
    private var finalizeEvent: VideoRecordEvent.Finalize? = null

    @Volatile
    var isRecording: Boolean = false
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
        if (!isRecording) bindIdle()
    }

    fun detachPreview() {
        previewProvider = null
        if (!isRecording) bindIdle()
    }

    /** Swaps front/back lens; returns true when the front lens is now active. */
    fun switchLens(): Boolean {
        useFrontLens = !useFrontLens
        if (!isRecording) bindIdle()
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

    fun start() = onCamera {
        openProvider()
        bindIdle()
    }

    fun stop() = onCamera {
        recording?.close()
        recording = null
        isRecording = false
        onMain { provider?.unbindAll() }
        provider = null
        imageAnalysis = null
        imageCapture = null
        videoCapture = null
    }

    fun shutdown() {
        runCatching { stop() }
        cameraExecutor.shutdownNow()
    }

    fun applySettings(updated: NodeSettings) = onCamera {
        settings = updated
        if (!isRecording) bindIdle()
    }

    fun capturePhoto(target: File) = onCamera {
        val capture = imageCapture ?: throw IllegalStateException("camera is busy (recording)")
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
            .setExecutor(cameraExecutor)
            .build()
        val video = VideoCapture.withOutput(recorder)

        onMain {
            cameraProvider.unbindAll()
            val uses = ArrayList<androidx.camera.core.UseCase>()
            buildPreview()?.let { uses.add(it) }
            uses.add(video)
            camera = cameraProvider.bindToLifecycle(lifecycleOwner, selector(cameraProvider), *uses.toTypedArray())
        }
        videoCapture = video
        imageAnalysis = null
        imageCapture = null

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
        current.stop()
        val latch = finalizeLatch.get()
        latch?.await(10, TimeUnit.SECONDS)
        isRecording = false
        recording = null
        val duration = SystemClock.elapsedRealtime() - recordingStartedAt
        val event = finalizeEvent
        videoCapture = null
        bindIdle()
        if (event != null && event.hasError() && event.error != VideoRecordEvent.Finalize.ERROR_NONE) {
            throw IllegalStateException("recording finalize error ${event.error}")
        }
        duration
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

    private fun buildPreview(): Preview? {
        val surface = previewProvider ?: return null
        return Preview.Builder().build().also { it.setSurfaceProvider(surface) }
    }

    private fun facing(info: CameraInfo): Int? = runCatching { info.lensFacing }.getOrNull()

    private fun buildAnalysis(width: Int, height: Int): ImageAnalysis {
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        runCatching { analysis.setTargetResolution(Size(width, height)) }
        return analysis.build().also { it.setAnalyzer(cameraExecutor) { image -> analyze(image) } }
    }

    private fun bindIdle() {
        val cameraProvider = openProvider()
        val width = settings.previewWidth.coerceIn(480, 1920)
        val height = (width * 3) / 4

        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setJpegQuality(settings.photoQuality)
            .build()

        val analysis = buildAnalysis(width, height)
        val preview = buildPreview()

        // CameraX requires bind/unbind on the main thread.
        val bound = runCatching {
            onMain {
                val cameraSelector = selector(cameraProvider)
                cameraProvider.unbindAll()
                val uses = ArrayList<androidx.camera.core.UseCase>()
                preview?.let { uses.add(it) }
                uses.add(analysis)
                uses.add(capture)
                camera = cameraProvider.bindToLifecycle(lifecycleOwner, cameraSelector, *uses.toTypedArray())
            }
        }.isSuccess || runCatching {
            onMain {
                val cameraSelector = selector(cameraProvider)
                cameraProvider.unbindAll()
                // Retry without a requested resolution when the size is unsupported.
                val fallbackAnalysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build()
                fallbackAnalysis.setAnalyzer(cameraExecutor) { image -> analyze(image) }
                val retryPreview = buildPreview()
                val uses = ArrayList<androidx.camera.core.UseCase>()
                retryPreview?.let { uses.add(it) }
                uses.add(fallbackAnalysis)
                uses.add(capture)
                camera = cameraProvider.bindToLifecycle(lifecycleOwner, cameraSelector, *uses.toTypedArray())
                imageAnalysis = fallbackAnalysis
            }
        }.isSuccess

        if (!bound) {
            lastError = "无法绑定相机（设备不支持所需用例）"
            errorSink(lastError)
            return
        }
        if (imageAnalysis == null) imageAnalysis = analysis
        imageCapture = capture
        videoCapture = null
        lastError = ""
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