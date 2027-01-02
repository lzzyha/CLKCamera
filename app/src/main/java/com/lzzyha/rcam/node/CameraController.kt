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
import android.os.Build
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
    /**
     * The analyzer must not share [cameraExecutor] either: startRecording() runs on that
     * thread and polls for analyzed frames, so an analyzer queued behind it can never run
     * and every candidate would look "starved" (self-deadlock, not a HAL limit).
     */
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "rcam-analysis").apply { isDaemon = true }
    }
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val orientation = DeviceOrientation(context)

    init {
        // Publish the live pose so the UI can rotate its glyphs in place (same source as
        // the still/record targetRotation, so screen and saved files always agree).
        orientation.onChanged = { rotation, reliable ->
            NodeState.deviceRotation.value = rotation
            NodeState.deviceReliable.value = reliable
        }
    }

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

    /**
     * Whether the remote JPEG/MJPEG stream keeps producing frames during recording.
     * False when the HAL refused the extra YUV stream next to VideoCapture; the web UI
     * then shows the last frame plus a notice instead of pretending to be live.
     */
    @Volatile
    var remotePreviewLive: Boolean = true
        private set

    @Volatile
    private var lastFrameAt = 0L
    private var lastAnalysisRotation = -1

    /** Frames delivered to the remote sink; used to verify a stream is really flowing. */
    @Volatile
    private var analyzedFrames = 0L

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

    /** Latest stride-sampled luma (0..255) and ISO from the analysis stream, for AUTO flash. */
    @Volatile
    private var ambientAvgY: Double = -1.0

    @Volatile
    private var ambientIso: Int = 0

    /** System clock of the last bind, used to give a fresh lens time to deliver light before judging it. */
    @Volatile
    private var bindAt: Long = 0L

    /** Remaining automatic "this lens is black, try the next" hops for this session. */
    @Volatile
    private var probeBudget: Int = 0

    /** Last lens that actually produced light, so the next launch opens straight onto it. */
    private val prefs = context.getSharedPreferences("rcam", Context.MODE_PRIVATE)

    /** Four-state flash selection, persisted across restarts; drives the root LED watcher flag. */
    @Volatile
    private var flashMode: FlashMode =
        FlashMode.from(runCatching { prefs.getString(KEY_FLASH_MODE, "OFF") }.getOrDefault("OFF"))

    init {
        // A leftover "1" in torch_on from a previous session would keep the LED on while the
        // UI says OFF; re-sync the flag from the persisted mode on every start.
        writeTorchFlag(if (FlashMode.continuousTorch(flashMode)) "1" else "0")
    }

    /**
     * 4K policy (user decision 2027-01-01): UHD recording runs on the main logical lens
     * (cam0, minZoom 1x) even though the default ultra-wide lens (cam1) owns the 0.6x step.
     * While videoQuality == UHD the session pins to the first rear lens whose encoder list
     * includes UHD; dropping back to FHD/HD restores the remembered lens and 0.6x.
     */
    @Volatile
    private var uhdLensIndex: Int? = null

    /** True while the 4K policy has the session pinned to the UHD-capable lens. */
    @Volatile
    var uhdPinned: Boolean = false
        private set

    /** Lens that was live before the 4K pin, restored verbatim on unpin (0.6x comes back). */
    @Volatile
    private var preUhdLensIndex: Int = -1

    /**
     * UI capture mode the 4K policy must respect: "photo" or "video".
     * Photo and time-lapse modes only ever take stills (the interval shot loop calls
     * capturePhoto), so the ultra-wide lens and its 0.6x step stay available there even
     * when videoQuality == UHD. Only real video recording needs the UHD-capable lens.
     */
    @Volatile
    private var captureKind: String = "photo"

    /** Latest kind the UI asked for; the queued switch reads it so rapid taps coalesce. */
    @Volatile
    private var requestedKind: String = "photo"

    private fun wantsUhd(): Boolean = settings.videoQuality.uppercase() == "UHD"

    /** The 4K pin only applies when actual video recording is the selected mode. */
    private fun wantsUhdPin(): Boolean = wantsUhd() && captureKind == "video"

    /**
     * UI mode changed ("photo" | "video"). Time-lapse reports "photo": its interval
     * shots are stills, so 0.6x keeps working there regardless of video quality.
     *
     * Fire-and-forget on purpose. Callers run on the main thread (mode strip tap,
     * onResume, loop-state refresh), while a lens change rebinds through
     * bindIdleInternal -> onMain, which needs the main thread to run bindToLifecycle.
     * Waiting on the camera executor from main deadlocks both threads for 30 s and the
     * ROM kills the app for ANR (measured 2027-01-02: 4K set, photo -> video,
     * "MainActivity is not responding. Waited 5000ms for MotionEvent").
     */
    fun setCaptureKind(kind: String) {
        requestedKind = if (kind == "video") "video" else "photo"
        runCatching {
            cameraExecutor.execute {
                runCatching { applyCaptureKind(requestedKind) }.onFailure {
                    lastError = it.message ?: "capture kind switch failed"
                    errorSink(lastError)
                }
            }
        }
    }

    /** Camera thread only: reconcile the session with the newest requested kind. */
    private fun applyCaptureKind(target: String) {
        if (captureKind == target) return
        captureKind = target
        if (!isRecording && !isSaving) {
            val pinned = applyUhdLensPolicy()
            val widened = applyEverydayLensPolicy()
            if (pinned || widened) bindIdleInternal(force = true)
        }
    }

    /** Index of a rear lens that can actually encode UHD, or null if none can. */
    private fun findUhdLensIndex(): Int? {
        val list = cameraInfos()
        for (i in list.indices) {
            val info = list[i]
            if (facing(info) != CameraSelector.LENS_FACING_BACK) continue
            val ok = runCatching { Quality.UHD in QualitySelector.getSupportedQualities(info) }.getOrDefault(false)
            if (ok) return i
        }
        return null
    }

    /**
     * Applies the 4K lens policy. Returns true when the lens changed, so the caller knows
     * a forced rebind is required. Pinning clamps zoom to the lens floor (no 0.6x on cam0);
     * unpinning restores the remembered working lens and its zoom range.
     */
    private fun applyUhdLensPolicy(): Boolean {
        if (isRecording || isSaving) return false
        if (wantsUhdPin()) {
            if (uhdPinned) return false
            val idx = findUhdLensIndex() ?: return false
            uhdLensIndex = idx
            if (lensIndex != idx) {
                preUhdLensIndex = lensIndex
                lensIndex = idx
                effectiveZoom = effectiveZoom.coerceAtLeast(1f)
                zoomChangedAt = SystemClock.elapsedRealtime()
                uhdPinned = true
                NodeState.notice.value = "4K 录像使用主摄（1x 起），0.6x 暂不可用"
                android.util.Log.i("RCam-Camera", "UHD policy: pinned to lens #$idx (${cameraIdOf(cameraInfos()[idx])})")
                return true
            }
            uhdPinned = true
            return false
        }
        if (!uhdPinned) return false
        uhdPinned = false
        uhdLensIndex = null
        val list = cameraInfos()
        // Prefer the lens that was live before the pin: the goodLens preference can have
        // been overwritten by the pinned main lens meanwhile, which would leave 0.6x gone.
        val restored = preUhdLensIndex.takeIf { it in list.indices } ?: savedLensIndex(list.size)
        preUhdLensIndex = -1
        val changed = lensIndex != restored
        lensIndex = restored
        zoomChangedAt = SystemClock.elapsedRealtime()
        NodeState.notice.value = "已切回超广角镜头，0.6x 恢复"
        android.util.Log.i("RCam-Camera", "UHD policy: restored lens #$restored")
        return changed
    }

    /** Zoom range of an unbound lens from Camera2 characteristics, or null when unreadable. */
    private fun lensZoomMin(info: CameraInfo): Float? =
        runCatching {
            Camera2CameraInfo.from(info)
                .getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                ?.lower
        }.getOrNull()

    /** Index of a back lens that offers a real sub-1x (0.6x) step, or null. */
    private fun findSub1xLensIndex(): Int? {
        val list = cameraInfos()
        for (i in list.indices) {
            val info = list[i]
            if (facing(info) != CameraSelector.LENS_FACING_BACK) continue
            val min = lensZoomMin(info) ?: continue
            if (min < 0.95f) return i
        }
        return null
    }

    /**
     * Everyday-lens policy (user decision 2027-01-02): photo/time-lapse must always be
     * able to reach 0.6x. If the session lens cannot do sub-1x while another back lens
     * can (a stale goodLens memory or a dark-room hop landed us on the main lens),
     * switch to the sub-1x lens. Only runs outside video mode — video legitimately
     * trades 0.6x away for UHD on the main lens.
     */
    private fun applyEverydayLensPolicy(): Boolean {
        if (isRecording || isSaving) return false
        if (captureKind == "video") return false
        val info = currentInfo() ?: return false
        val curMin = lensZoomMin(info)
        if (curMin != null && curMin < 0.95f) return false
        val wide = findSub1xLensIndex() ?: return false
        if (wide == lensIndex) return false
        lensIndex = wide
        effectiveZoom = effectiveZoom.coerceAtLeast(1f)
        zoomChangedAt = SystemClock.elapsedRealtime()
        NodeState.notice.value = "已切回支持 0.6x 的镜头"
        android.util.Log.i("RCam-Camera", "everyday policy: switched to sub-1x lens #$wide")
        return true
    }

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
        if (uhdPinned) {
            NodeState.notice.value = "4K 模式固定主摄，切回 1080p 后可换镜头"
            return lensLabel()
        }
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

    /**
     * Index of the lens that last produced real frames, so a restart opens straight onto it.
     * With no memory yet (fresh install, or a new applicationId whose prefs are empty) start
     * on the last back camera: on this folded unit that is logical id 1, the lens that
     * actually sees light and offers 0.6x. Index 0 is the main sensor that returns black.
     * `skipIfDark` still corrects the choice on any other device.
     */
    private fun savedLensIndex(size: Int): Int {
        if (size == 0) return 0
        val remembered = runCatching { prefs.getInt(KEY_GOOD_LENS, -1) }.getOrDefault(-1)
        if (remembered >= 0) return remembered.mod(size)
        val list = cameraInfos()
        for (i in list.indices.reversed()) {
            if (facing(list[i]) == CameraSelector.LENS_FACING_BACK) return i
        }
        return size - 1
    }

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

    fun flashMode(): FlashMode = flashMode

    /** Cycles OFF -> TORCH -> ON -> AUTO -> OFF. */
    fun nextFlashMode(): FlashMode = setFlashMode(flashMode.next())

    fun setFlashMode(mode: FlashMode): FlashMode {
        flashMode = mode
        runCatching { prefs.edit().putString(KEY_FLASH_MODE, mode.key).apply() }
        val steady = FlashMode.continuousTorch(mode)
        // Continuous TORCH holds the flag high; ON/AUTO keep it low until a still fires.
        // The superxflip_cover module's torch-watch.sh drives the LED directly via sysfs
        // because the vivo HAL resets FLASH_MODE_TORCH ~20-90 ms after each repeating request.
        writeTorchFlag(if (steady) "1" else "0")
        cameraExecutor.execute {
            runCatching { camera?.cameraControl?.enableTorch(steady) }
        }
        android.util.Log.i("RCam-Camera", "flashMode -> ${mode.key}")
        return mode
    }

    fun isTorchOn(): Boolean = FlashMode.continuousTorch(flashMode)

    /**
     * Signal file read by the root watcher; lives in the app's own external files dir.
     * Shared by continuous TORCH (flag held at "1") and capture flash (pulsed to "1"
     * across [capturePhotoOnce], then released to "0" in its finally block).
     */
    internal fun writeTorchFlag(value: String) {
        runCatching {
            java.io.File(context.getExternalFilesDir(null), "torch_on").writeText(value)
        }
    }

    fun lensCount(): Int = runCatching { provider?.availableCameraInfos?.size ?: 0 }.getOrDefault(0)

    /**
     * Supported zoom range, including the 0.6x ultra-wide step.
     *
     * The X Flip's vivo HAL gates the ultra-wide (physical id 3) on the caller's *package name*:
     * under `com.lzzyha.rcam` every sub-1x frame is painted black (Y=0, UV=128) while the metadata
     * still reports activePhysicalId=3; under a whitelisted identity (`com.vivo.camera2pd`,
     * appType=17) the very same standard `CONTROL_ZOOM_RATIO=0.6` request yields a real picture
     * (avgY≈133, verified 2027-01-01, see docs/交接.md §8).
     * So the floor follows the camera's reported minZoomRatio — no extra clamp. On a non-whitelisted
     * identity 0.6x will still be black; that is a HAL policy, not something the request can fix.
     */
    fun zoomRange(): Pair<Float, Float> = runCatching {
        val state = camera?.cameraInfo?.zoomState?.value ?: return@runCatching 1f to 1f
        state.minZoomRatio to state.maxZoomRatio
    }.getOrDefault(1f to 1f)

    /** Effective zoom, including the vendor-driven ultra-wide step that CameraX cannot report. */
    @Volatile
    private var effectiveZoom: Float = 1f

    override fun currentZoom(): Float = effectiveZoom

    /** System clock of the last zoom change; the stream can stay black briefly while the lens hands off. */
    @Volatile
    private var zoomChangedAt: Long = 0L

    override fun setZoom(ratio: Float): Boolean = runCatching {
        val range = zoomRange()
        val target = ratio.coerceIn(range.first, range.second)
        zoomChangedAt = SystemClock.elapsedRealtime()
        val control = camera?.cameraControl ?: return@runCatching false
        // Plain CameraX zoom for the whole range, 0.6x included: this maps to the standard
        // CONTROL_ZOOM_RATIO request, the exact path verified to produce a real ultra-wide
        // picture under the whitelisted identity. The old vendor-key detour never worked —
        // `vivo.control.zoom_ratio` is not in this HAL's available request keys.
        control.setZoomRatio(target)
        effectiveZoom = target
        true
    }.getOrDefault(false)

    // ---------------------------------------------------------------- focus / exposure / WB
    //
    // Tap-to-focus is standard CameraX FocusMeteringAction (AF+AE+AWB regions). The HAL on
    // this device exposes maxRegionsAe/Af/Awb >= 1 and awbAvailableModes incl. AUTO, so all
    // three flags are safe; on hardware without a region budget the action degrades to
    // whatever flags the device supports.

    /** True while a long-press AE/AF lock is held; a plain tap releases it. */
    @Volatile
    var focusLocked: Boolean = false
        private set

    /**
     * Tap-to-focus + metering on a [MeteringPoint] built by the UI from
     * `PreviewView.meteringPointFactory` (view-local pixels, crop/rotation aware).
     * [lock] = long press: disables auto-cancel so AE/AF stay where the user pointed.
     */
    fun focusAtPoint(point: androidx.camera.core.MeteringPoint, lock: Boolean): Boolean = runCatching {
        val control = camera?.cameraControl ?: return@runCatching false
        val builder = androidx.camera.core.FocusMeteringAction.Builder(
            point,
            androidx.camera.core.FocusMeteringAction.FLAG_AF or
                androidx.camera.core.FocusMeteringAction.FLAG_AE or
                androidx.camera.core.FocusMeteringAction.FLAG_AWB,
        )
        if (lock) builder.disableAutoCancel() else builder.setAutoCancelDuration(4, TimeUnit.SECONDS)
        control.cancelFocusAndMetering()
        control.startFocusAndMetering(builder.build())
        focusLocked = lock
        true
    }.getOrDefault(false)

    /** Headless fallback (web/BLE): focus at normalized coordinates via the preview surface. */
    fun focusAt(x: Float, y: Float, lock: Boolean, viewW: Int, viewH: Int): Boolean = runCatching {
        val p = preview ?: return@runCatching false
        val vw = if (viewW > 0) viewW else (p.resolutionInfo?.resolution?.width ?: 1)
        val vh = if (viewH > 0) viewH else (p.resolutionInfo?.resolution?.height ?: 1)
        val factory = androidx.camera.core.SurfaceOrientedMeteringPointFactory(
            vw.toFloat(), vh.toFloat(), p,
        )
        focusAtPoint(factory.createPoint(x.coerceIn(0f, 1f) * vw, y.coerceIn(0f, 1f) * vh), lock)
    }.getOrDefault(false)

    /** Releases any AE/AF lock and returns to continuous auto. */
    fun cancelFocus(): Boolean = runCatching {
        val control = camera?.cameraControl ?: return@runCatching false
        control.cancelFocusAndMetering()
        focusLocked = false
        true
    }.getOrDefault(false)

    /** EV range in stops, e.g. (-2f, 2f); (0,0) when the HAL offers no compensation. */
    fun evRange(): Pair<Float, Float> = runCatching {
        val info = camera?.cameraInfo ?: return@runCatching 0f to 0f
        val state = info.exposureState
        if (!state.isExposureCompensationSupported) return@runCatching 0f to 0f
        val step = state.exposureCompensationStep.toFloat()
        state.exposureCompensationRange.lower * step to state.exposureCompensationRange.upper * step
    }.getOrDefault(0f to 0f)

    /** Current EV offset in stops. */
    fun currentEv(): Float = runCatching {
        val state = camera?.cameraInfo?.exposureState ?: return@runCatching 0f
        state.exposureCompensationIndex * state.exposureCompensationStep.toFloat()
    }.getOrDefault(0f)

    /** Sets exposure compensation in EV stops; snaps to the nearest HAL step. */
    fun setEv(ev: Float): Boolean = runCatching {
        val control = camera?.cameraControl ?: return@runCatching false
        val info = camera?.cameraInfo ?: return@runCatching false
        val state = info.exposureState
        if (!state.isExposureCompensationSupported) return@runCatching false
        val step = state.exposureCompensationStep.toFloat()
        if (step <= 0f) return@runCatching false
        val index = Math.round(ev / step)
            .coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper)
        control.setExposureCompensationIndex(index)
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
        applyUhdLensPolicy()
        applyEverydayLensPolicy()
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
        analysisExecutor.shutdownNow()
    }

    /**
     * Accelerometer orientation, mirrored for the front lens.
     *
     * On this cover-only foldable the accelerometer axes are remapped by the SuperXflip
     * sensor patch, so the stock accelerometer -> rotation table runs one quarter turn
     * ahead of the camera's mounting: with the panel held upright the sensor reads ~90
     * (table: ROTATION_270) while the HAL needs ROTATION_180 for an upright still
     * (verified 2027-01-02: targetRotation 270 wrote EXIF orientation 3 and every saved
     * photo came out 90° CCW off the real scene). Subtract one quarter turn before
     * handing the rotation to CameraX.
     */
    private fun captureRotation(): Int {
        val device = orientation.rotation
        // Lying flat makes the accelerometer useless, so fall back to how the UI is rotated.
        val chosen = if (orientation.reliable) device else displayRotation().takeIf { it >= 0 } ?: device
        val mirror = currentInfo()?.let { facing(it) == CameraSelector.LENS_FACING_FRONT } == true
        return DeviceOrientation.surfaceRotation(OrientationMath.captureTargetRotation(chosen, mirror))
    }

    /**
     * True when the active logical camera hands back horizontally mirrored frames.
     *
     * Per-lens, measured: on this V2256A camera id 0 (the main lens the 4K policy pins)
     * mirrors, camera id 1 (multi-camera with 0.6x, the everyday FHD lens) does not. Other
     * devices' back cameras never mirror, so the quirk is guarded by model.
     */
    private fun activeLensMirrored(): Boolean {
        if (!Build.MODEL.contains("V2256A", ignoreCase = true)) return false
        val info = currentInfo() ?: return false
        return cameraIdOf(info) == "0"
    }

    private fun publishLensTraits() {
        val mirrored = activeLensMirrored()
        if (NodeState.lensMirrored.value != mirrored) NodeState.lensMirrored.value = mirrored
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
        val jpegChanged = settings.photoQuality != updated.photoQuality
        settings = updated
        if (!isRecording && !isSaving) {
            // JPEG quality is baked into ImageCapture at build time; reusing the old
            // use case would silently ignore a photo-quality change until restart.
            if (jpegChanged) imageCapture = null
            applyUhdLensPolicy()
            applyEverydayLensPolicy()
            bindIdleInternal(force = true)
        }
    }

    fun capturePhoto(target: File) = onCamera {
        if (isRecording) throw IllegalStateException("cannot take a photo while recording")
        try {
            capturePhotoOnce(target)
        } catch (first: IllegalStateException) {
            // Known HAL quirk: after the process was force-killed, the first shot can
            // hang until the 20s timeout. Force a fresh session and retry exactly once
            // instead of surfacing an error the user can only fix by restarting the app.
            android.util.Log.w("RCam-Camera", "photo attempt failed (${first.message}); rebinding and retrying once")
            target.delete()
            runCatching { bindIdleInternal(force = true) }
            capturePhotoOnce(target)
        }
    }

    /** Single shutter attempt; throws on timeout, callback error or empty output. */
    private fun capturePhotoOnce(target: File) {
        val capture = imageCapture ?: throw IllegalStateException("camera is busy")
        // Orientation may have changed since the use case was bound (and the display may
        // be rotation-locked), so read the sensor right before the shot.
        capture.targetRotation = captureRotation()
        val fireFlash = FlashMode.shouldFlashOnCapture(flashMode, ambientAvgY, ambientIso)
        android.util.Log.i(
            "RCam-Camera",
            "photo targetRotation=${capture.targetRotation}, sensor=${orientation.sensorDegrees}, " +
                "flashMode=${flashMode.key}, fireFlash=$fireFlash (avgY=${ambientAvgY.toInt()}, iso=$ambientIso)",
        )
        if (fireFlash) {
            // "F" tells the root watcher to drive the system flashlight nodes at full
            // scale (torch_1/2/3 = 65/65, switch_2 = 1) plus the auxiliary nodes, not
            // TORCH's steady 20/65. Writing 8 sysfs nodes costs a few hundred ms per
            // watcher tick, so hold the flag before opening the shutter and again after
            // it to guarantee at least two full-power ticks are actually emitted.
            writeTorchFlag("F")
            Thread.sleep(250)
        }
        try {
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
            unmirrorPhoto(target, activeLensMirrored())
        } finally {
            // TORCH is never affected: shouldFlashOnCapture(TORCH) is false, so fireFlash
            // is false there and the steady flag stays at "1". For ON/AUTO hold the full-
            // power burst another 900 ms after the shutter so it is clearly visible even
            // with the multi-node sysfs watcher (a ~0.1 s pulse was reported as no light).
            if (fireFlash) {
                Thread.sleep(900)
                writeTorchFlag("0")
            }
        }
    }

    /**
     * Applies the EXIF orientation to a saved still and — only for a lens that streams
     * mirrored frames — undoes the mirror, re-encoding the JPEG (orientation tag gone
     * because the pixels are now upright).
     *
     * ★ The mirroring is per logical camera, not a device-wide HAL trait (2027-01-02
     * evening, measured on the V2256A): camera id 0 mirrors, camera id 1 (0.6x everyday
     * lens) does not. An unconditional flip keeps lens 1 mirrored — that was the "preview
     * still mirrored" regression. And the flip has to happen in DISPLAY space, i.e. after
     * the EXIF rotation (`postScale` last): for mirrored lenses CameraX's rotated output is
     * upright + horizontally mirrored in every pose, so one display-space flip fixes it
     * for 0°/90°/180°/270° alike. Flipping the raw buffer before rotating (the previous
     * attempt) turned portrait stills into a vertical reflection. On any failure the
     * original file is left untouched — never lost.
     */
    private fun unmirrorPhoto(target: File, mirrored: Boolean) {
        val orientation = runCatching {
            android.media.ExifInterface(target.absolutePath).getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)
        val src = runCatching { BitmapFactory.decodeFile(target.absolutePath) }.getOrNull() ?: return
        try {
            val matrix = Matrix()
            when (orientation) {
                android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                android.media.ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                android.media.ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f)
                    matrix.postScale(-1f, 1f)
                }
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            }
            if (mirrored) {
                // Undo the mirror in display space, after the EXIF rotation (camera 0).
                matrix.postScale(-1f, 1f)
            } else {
                // Camera 1's JPEG comes out half a turn off once CameraX has applied its own
                // EXIF rotation (measured: upright scene saved upside down, label readable
                // only after a 180° turn). Its sensor mount is 180° opposite camera 0's, which
                // is why the shot targetRotation calibrated on camera 0 lands inverted here.
                matrix.postRotate(180f)
            }
            val fixed = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
            try {
                val tmp = File(target.parentFile, target.name + ".flip")
                runCatching {
                    java.io.FileOutputStream(tmp).use { out ->
                        fixed.compress(Bitmap.CompressFormat.JPEG, 95, out)
                    }
                    if (tmp.length() > 0 && tmp.renameTo(target)) return
                }
                tmp.delete()
            } finally {
                if (fixed !== src) fixed.recycle()
            }
        } finally {
            src.recycle()
        }
    }

    fun startRecording(target: File) = onCamera {
        if (isRecording) throw IllegalStateException("already recording")
        // A recording started from the web UI while the UI mode was photo/timelapse:
        // video needs the UHD lens, so apply the pin here (the rebind below picks up
        // the new lensIndex before the Recorder is built). Switching lenses leaves the
        // shared Preview bound to the old LifecycleCamera, so the bind below must be a
        // full unbindAll + bind; an incremental bind would die with "Multiple
        // LifecycleCameras with use cases are registered to the same LifecycleOwner".
        captureKind = "video"
        val pinChangedLens = applyUhdLensPolicy()
        val cameraProvider = openProvider()
        // Capability honesty: the ultra-wide logical lens (cam1) tops out at FHD in
        // CameraX's encoder-backed quality list; never pretend UHD was recorded.
        // Read the list from the lens we are ABOUT to record on: `camera` can still be
        // the old photo lens (cam1, FHD-only) when the pin just switched lenses, which
        // would silently downgrade a 4K request to 1080p.
        val supported = currentInfo()?.let { QualitySelector.getSupportedQualities(it) } ?: emptyList()
        var requested = qualityOf(settings.videoQuality)
        if (supported.isNotEmpty() && requested !in supported) {
            requested = when {
                Quality.UHD in supported -> Quality.UHD
                Quality.FHD in supported -> Quality.FHD
                Quality.HD in supported -> Quality.HD
                else -> Quality.SD
            }
            com.lzzyha.rcam.node.NodeState.notice.value =
                "当前镜头最高 ${qualityLabel(requested)}，已按上限录制"
        }
        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.from(requested, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)),
            )
            .setExecutor(videoExecutor)
            .build()
        val videoBuilder = VideoCapture.Builder(recorder)
        // The HAL's standard fps table tops out at 30 on both logical lenses; a fixed
        // [60,60] request fails stream negotiation and silently drops the quality to
        // HD. Ask for a flexible [30,60] range instead: the HAL picks its best standard
        // range (30) and the negotiated quality is preserved.
        runCatching {
            videoBuilder.setTargetFrameRate(
                android.util.Range(30, settings.videoFps.coerceAtLeast(30)),
            )
        }
        val video = videoBuilder.build()
        video.targetRotation = captureRotation()
        android.util.Log.i("RCam-Camera", "record targetRotation=${video.targetRotation}, sensor=${orientation.sensorDegrees}")

        // Swap ImageAnalysis/ImageCapture for VideoCapture; the local preview keeps running.
        // Measured on this HAL (V2256A, cam0/cam1): adding any ImageAnalysis stream next to
        // VideoCapture binds successfully but delivers ZERO analyzed frames — at 960/640/480
        // wide, with or without Preview. Dropping Preview did not help either, and the
        // 3-stream variant aborted a clip. So the remote JPEG/MJPEG preview legitimately
        // pauses while recording; [remotePreviewLive] tells the web UI to say so instead of
        // silently showing a stale frame.
        onMain {
            val uses = ArrayList<UseCase>()
            ensurePreview()?.let { uses.add(it) }
            uses.add(video)
            bindLocked(cameraProvider, uses, force = pinChangedLens)
        }
        remotePreviewLive = false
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
        var stoppedAt = t0
        var duration = 0L
        var event: VideoRecordEvent.Finalize? = null
        try {
            current.stop()
            // Finalize may take a moment on slow storage, but the preview stays live
            // because the Preview use case is never unbound.
            event = finalizeLatch.get()?.let { latch ->
                latch.await(8, TimeUnit.SECONDS)
                finalizeEvent
            }
            stoppedAt = SystemClock.elapsedRealtime()
            duration = stoppedAt - recordingStartedAt
        } finally {
            isRecording = false
            recording = null
            videoCapture = null
            remotePreviewLive = true
            finalizeLatch.set(null)
            isSaving = false
        }
        // Back to the kind the UI actually sits in: a clip started from the web while the
        // UI was in photo mode must not leave the session pinned to the 4K main lens,
        // which would silently remove 0.6x until the next resume.
        captureKind = requestedKind
        val pinned = applyUhdLensPolicy()
        val widened = applyEverydayLensPolicy()
        bindIdleInternal(force = pinned || widened, fromStop = true)
        android.util.Log.i(
            "RCam-Camera",
            "record stop: stop()=${stoppedAt - t0}ms, rebind=${SystemClock.elapsedRealtime() - stoppedAt}ms",
        )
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
        return analysis.build().also { it.setAnalyzer(analysisExecutor) { image -> analyze(image) } }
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
            // offers 4096x3072 (main sensor only); a 4096-wide JPEG stream cannot be served by
            // the ultra-wide when zoomed below 1x, so keep the still stream within its reach.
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
                fallbackAnalysis.setAnalyzer(analysisExecutor) { image -> analyze(image) }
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
        publishLensTraits()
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
            // A fresh Camera object resets to 1x; re-apply the current zoom (0.6x included).
            if (kotlin.math.abs(effectiveZoom - 1f) > 0.01f) {
                runCatching { camera?.cameraControl?.setZoomRatio(effectiveZoom) }
            }
            // A fresh Camera object also drops the torch while the TORCH flag stays true,
            // leaving the UI amber and the LED dark. Re-apply it on every new Camera.
            if (isTorchOn()) {
                runCatching { camera?.cameraControl?.enableTorch(true) }
                writeTorchFlag("1")
            }
        }
        applySceneControls()
        boundUseCases.clear()
        boundUseCases.addAll(uses)
        bindAt = SystemClock.elapsedRealtime()
        publishLensTraits()
    }

    /**
     * EIS + white balance via Camera2 interop. The HAL exposes videoStabilizationMode and
     * awbMode on every lens; CameraX has no public API for either, so set them on the
     * session's repeating request. Re-applied after every bind because a fresh Camera
     * resets vendor state.
     */
    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    private fun applySceneControls() {
        val cam = camera ?: return
        runCatching {
            val control = androidx.camera.camera2.interop.Camera2CameraControl.from(cam.cameraControl)
            val builder = androidx.camera.camera2.interop.CaptureRequestOptions.Builder()
            builder.setCaptureRequestOption(
                android.hardware.camera2.CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (settings.stabilization) {
                    android.hardware.camera2.CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                } else {
                    android.hardware.camera2.CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                },
            )
            builder.setCaptureRequestOption(
                android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE,
                awbModeOf(settings.whiteBalance),
            )
            // The interop override wins over CameraX's own FLASH_MODE. Without explicitly
            // carrying the torch here, enableTorch() lights the LED for one frame and the
            // next repeating request resets flashMode to 0 (seen in Camera3-Device logs).
            builder.setCaptureRequestOption(
                android.hardware.camera2.CaptureRequest.FLASH_MODE,
                if (isTorchOn()) android.hardware.camera2.CameraMetadata.FLASH_MODE_TORCH
                else android.hardware.camera2.CameraMetadata.FLASH_MODE_OFF,
            )
            control.setCaptureRequestOptions(builder.build())
        }
    }

    private fun awbModeOf(name: String): Int = when (name.uppercase()) {
        "DAYLIGHT" -> android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
        "CLOUDY" -> android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
        "INCANDESCENT" -> android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
        "FLUORESCENT" -> android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
        else -> android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_AUTO
    }

    /** Live-update EIS/WB without a rebind (settings changed while the session is up). */
    fun refreshSceneControls() = onCamera { applySceneControls() }

    /**
     * A dead, covered or display-locked sensor still opens and streams frames — they are just
     * all black. Instead of leaving a black viewfinder, hop to the next lens once per lens.
     */
    private fun skipIfDark(nv21: ByteArray, ySize: Int, now: Long): Boolean {
        if (!darkSkipEnabled) return false
        if (isRecording || isSaving) return false
        // The 4K policy deliberately picked this lens; hopping away would silently undo it.
        if (uhdPinned) return false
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
            // This lens sees light; start straight on it next time. Never let the temporary
            // 4K pin overwrite the remembered everyday (ultra-wide) lens. In photo mode also
            // never remember a lens without sub-1x: that memory is what made 0.6x "often
            // disappear" after a dark-room hop put the main lens in front.
            val sub1x = (currentInfo()?.let { lensZoomMin(it) } ?: 1f) < 0.95f
            if (!uhdPinned && (captureKind == "video" || sub1x)) rememberLens(lensIndex)
            return false
        }
        if (probeBudget <= 0) return false
        probeBudget--
        android.util.Log.i("RCam-Camera", "black frames on ${lensLabel()} (avgY=$avg), trying next lens")
        val list = cameraInfos()
        if (list.isEmpty()) return false
        val next = (lensIndex + 1) % list.size
        // Photo mode must keep 0.6x: never hop onto a lens that cannot do sub-1x
        // (that hop is exactly how the everyday lens memory got polluted before).
        if (captureKind != "video" && (lensZoomMin(list[next]) ?: 1f) >= 0.95f) return false
        lensIndex = next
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
            val rotDeg = image.imageInfo.rotationDegrees
            if (rotDeg != lastAnalysisRotation) {
                lastAnalysisRotation = rotDeg
                android.util.Log.i("RCam-Camera", "analysis rotationDegrees=$rotDeg buffer=${image.width}x${image.height}")
            }
            // Per-lens again: camera id 0 (mirrored, pinned by 4K) needs the half turn more
            // plus the horizontal flip; camera id 1 (everyday lens) is upright with plain
            // rotationDegrees and NO flip — verified by reading a bottle label in
            // /api/v1/preview.jpg on both lenses.
            val mirrored = activeLensMirrored()
            val deg = if (mirrored) (rotDeg + 180) % 360 else rotDeg
            val frame = transform(raw.toByteArray(), deg, settings.previewWidth, mirrored)
            frameSink(frame)
            analyzedFrames++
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
            ambientAvgY = avgY
            val info = image.imageInfo
            // CameraX 1.3.4 hides the TotalCaptureResult behind an internal bridge; it can
            // legitimately be null for synthetic frames, so every read stays optional.
            val result: android.hardware.camera2.CaptureResult? = runCatching {
                androidx.camera.core.impl.CameraCaptureResults
                    .retrieveCameraCaptureResult(info)?.captureResult
            }.getOrNull()
            ambientIso = runCatching {
                result?.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY)
            }.getOrNull() ?: 0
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

    private fun transform(jpeg: ByteArray, rotationDegrees: Int, maxWidth: Int, mirror: Boolean): ByteArray {
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
        // Mirror only when the active lens streams mirrored frames (camera 0 on this unit);
        // camera 1's frames are already the right way round.
        val matrix = Matrix().apply {
            postRotate(rotationDegrees.toFloat())
            if (mirror) postScale(-1f, 1f)
        }
        val rotated: Bitmap = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        val scaled: Bitmap = if (rotated.width > maxWidth) {
            val ratio = maxWidth.toFloat() / rotated.width
            Bitmap.createScaledBitmap(rotated, maxWidth, (rotated.height * ratio).toInt().coerceAtLeast(1), true)
        } else {
            rotated
        }
        val out = ByteArrayOutputStream(96 * 1024)
        scaled.compress(Bitmap.CompressFormat.JPEG, PREVIEW_QUALITY, out)
        if (scaled !== rotated) scaled.recycle()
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

    private fun qualityLabel(q: Quality): String = when (q) {
        Quality.UHD -> "4K"
        Quality.FHD -> "1080p"
        Quality.HD -> "720p"
        else -> "480p"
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


        /** Preference key holding the camera id that last produced a real picture. */
        private const val KEY_GOOD_LENS = "goodLens"

        /** Preference key holding the persisted [FlashMode.key]. */
        private const val KEY_FLASH_MODE = "flashMode"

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
