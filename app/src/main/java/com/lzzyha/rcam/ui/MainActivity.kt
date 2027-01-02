package com.lzzyha.rcam.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.lzzyha.rcam.R
import com.lzzyha.rcam.core.WebPresence
import com.lzzyha.rcam.node.FlashMode
import com.lzzyha.rcam.node.NodeState
import com.lzzyha.rcam.node.OrientationMath
import com.lzzyha.rcam.node.Prefs
import com.lzzyha.rcam.service.CameraServerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Two screens in one activity:
 *  - viewfinder: iPhone-style capture UI (one shutter, swipeable 延时/视频/照片 mode strip,
 *    vertical zoom pills on the right, torch, gallery)
 *  - remote: pairing code plus the QR codes the phone scans (mini program / Safari / hotspot)
 */
class MainActivity : ComponentActivity() {

    private lateinit var root: FrameLayout
    private lateinit var cameraLayer: View
    private lateinit var infoLayer: View
    private lateinit var galleryPanel: GalleryPanel
    private lateinit var previewView: PreviewView

    // Top-left status lamps: service / BLE remote / web console. Colored when live,
    // gray otherwise; the ip:port line sits underneath them.
    private lateinit var serviceIcon: GlyphView
    private lateinit var remoteIcon: GlyphView
    private lateinit var webIcon: GlyphView
    private lateinit var ipView: TextView
    // Bottom-left battery readout: icon fill + percent text (user request).
    private lateinit var batteryIcon: GlyphView
    private lateinit var batteryText: TextView
    private lateinit var recBadge: TextView
    // Top-bar anchors for centering the REC badge in the gap between lamps and keys.
    private lateinit var lampRow: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var shutter: FrameLayout
    private lateinit var shutterGlyph: GlyphView
    private lateinit var shutterLabel: TextView
    // One-shot caption above the shutter ("保存中" / "已保存"). Takes priority over the
    // mode caption while alive; see showShutterCaption().
    private var shutterCaption: String? = null
    private var shutterCaptionHide: Runnable? = null
    private lateinit var torchButton: FrameLayout
    private lateinit var torchGlyph: GlyphView
    private var paintedFlashMode: String = ""
    private lateinit var tuneGlyph: GlyphView
    // Clockwise rotation (0/90/180/270) applied to readable content (icons + labels) so
    // they stay upright while every control keeps its landscape position. See
    // OrientationMath.contentRotationFor().
    private var uiContentDeg: Float = 0f
    private var uiContentRotation: Int = -1
    private lateinit var galleryThumb: ImageView
    private lateinit var flashView: View
    private var lastPhotoTick = 0
    private lateinit var zoomRow: LinearLayout

    // iPhone-style capture mode: one shutter, swipeable mode strip above it.
    private enum class CaptureMode { PHOTO, VIDEO, TIMELAPSE }
    private var captureMode = CaptureMode.PHOTO
    private lateinit var modeStrip: FrameLayout
    private lateinit var modeIndicator: View
    private val modeViews = ArrayList<TextView>()
    private val modeLabels = listOf("延时", "视频", "照片")
    private val modeValues = listOf(CaptureMode.TIMELAPSE, CaptureMode.VIDEO, CaptureMode.PHOTO)

    // tap-to-focus / exposure overlay (control layer, glass only here — never on the preview)
    private lateinit var focusRing: FocusRingView
    private lateinit var evPanel: LinearLayout
    private lateinit var evSlider: android.widget.SeekBar
    private lateinit var evValue: TextView
    private var evHideRunnable: Runnable? = null
    private var focusHideRunnable: Runnable? = null

    // action-cam aids: grid, spirit level, quick-settings sheet, interval shooting
    private lateinit var gridView: GridView
    private lateinit var levelView: LevelView
    private lateinit var settingsSheet: LinearLayout
    private lateinit var settingsScroll: ScrollView
    // Full-screen dim behind the tune sheet: makes "tap outside to close" a real,
    // visible target (the bare 660x390 card left only an ~11px rim to hit).
    private lateinit var settingsBackdrop: FrameLayout
    // Four-state flash picker: tapping the flash key opens this modal instead of cycling.
    private lateinit var flashBackdrop: FrameLayout
    private lateinit var flashCard: LinearLayout
    private lateinit var intervalBadge: TextView
    private var sensorManager: android.hardware.SensorManager? = null
    private var accel: android.hardware.Sensor? = null
    private var gravityVec = FloatArray(3)
    private var sensorListener: android.hardware.SensorEventListener? = null
    private lateinit var loopBadge: TextView

    private lateinit var addressView: TextView
    private lateinit var hotspotView: TextView
    private lateinit var bleView: TextView
    private lateinit var errorView: TextView
    private lateinit var qrPair: ImageView
    private lateinit var qrWifi: ImageView
    private lateinit var wifiCaption: TextView
    private lateinit var serviceSwitch: Switch
    private lateinit var hotspotSwitch: Switch
    private lateinit var bootSwitch: Switch

    private val prefs by lazy { Prefs(this) }
    private var lastPairPayload = ""
    private var lastWifiPayload = ""
    private var capturing = false
    private var previewAttached = false
    private var recTicking = false
    private var recStartedAt = 0L
    private var galleryAsked = false
    // Set on the ROM-created inner-display duplicate: parked, inert, never hops.
    private var innerParked = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val cameraGranted = result[Manifest.permission.CAMERA] ?: hasPermission(Manifest.permission.CAMERA)
            if (cameraGranted && !NodeState.running.value && !NodeState.starting.value) startNode()
            render()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildLayout())
        observeState()
        watchPhotoTick()
        maybeAskBatteryExemption()
        applyKioskChrome()
        installBackGuard()
    }

    /**
     * The cover display's rotation flips between 0 and 3 (superxflip_cover rotate-watch sets
     * `wm user-rotation -d 1 lock 0` while our LANDSCAPE activity is on top, `lock 3` for
     * other top apps). The layer's bounds do not always change when that happens, so the
     * layout listener alone can miss it — re-apply the preview correction on every config
     * change as well. (Manifest declares configChanges=orientation|screenSize, so the
     * activity is not recreated.)
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::previewView.isInitialized) {
            previewView.post { applyCoverPreviewRotation(previewView.width, previewView.height) }
        }
    }

    /**
     * ★ Back / back-gesture guard. With no handler registered, the system back
     * gesture (edge swipe) reached the Activity and finished it — on this
     * cover-only unit that reads as "the whole camera app got swiped away, then
     * a black screen". Now:
     *  - sheet open  → close the sheet;
     *  - info open   → close the info card;
     *  - EV visible  → hide it;
     *  - otherwise   → swallow. This is a kiosk viewfinder; there is nothing to
     *    go "back" to, and finishing strands the cover panel black.
     * The parked inner duplicate keeps the default (finish) behaviour — it is
     * inert and must never interfere.
     */
    private fun installBackGuard() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (innerParked) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    return
                }
                when {
                    galleryPanel.handleBack() -> Unit   // viewer → select mode → gallery closed
                    flashBackdrop.visibility == View.VISIBLE -> hideFlashSheet()
                    settingsBackdrop.visibility == View.VISIBLE -> settingsBackdrop.visibility = View.GONE
                    infoLayer.visibility == View.VISIBLE -> showInfo(false)
                    evPanel.visibility == View.VISIBLE -> hideEvPanel()
                    else -> Unit   // kiosk: never finish from a stray edge swipe
                }
            }
        })
        // Exclude the left/right screen edges from the system back-gesture while
        // this window is in front: an edge swipe inside the sheet was stealing
        // the whole task. Content still scrolls normally; only the system gesture
        // capture strip is narrowed. 24 design dp = 48px per side.
        if (Build.VERSION.SDK_INT >= 29) {
            window.decorView.post {
                val h = window.decorView.height.takeIf { it > 0 } ?: return@post
                val w = dp(24).toInt()
                window.decorView.systemGestureExclusionRects = listOf(
                    Rect(0, 0, w, h),
                    Rect(window.decorView.width - w, 0, window.decorView.width, h),
                )
            }
        }
    }

    /**
     * Action-cam kiosk: when the app is the preferred HOME, hide system bars for a
     * full-screen viewfinder (swipe from an edge still reveals them transiently).
     */
    private fun applyKioskChrome() {
        if (!prefs.kioskOn()) return
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    /**
     * Cover-display arbitration. This unit is used cover-only. The vivo ROM force-creates
     * a duplicate of this Activity on the inner display for every cover launch, and
     * resurrects any duplicate we remove — so instead of fighting, the inner copy parks
     * itself (inert, hidden) and the cover copy stays the only real UI.
     * Returns true when this instance is the parked inner duplicate (caller bails out).
     */
    private fun ensureCoverDisplay(from: String): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val dm = getSystemService(android.hardware.display.DisplayManager::class.java) ?: return false
        // Display.getType() is hidden API; FLAG_PRIVATE marks virtual displays
        // (vivo_rms_screen etc.) — exclude those, keep physical panels.
        val cover = dm.displays
            .filter { it.isValid && (it.flags and android.view.Display.FLAG_PRIVATE) == 0 }
            .minByOrNull { it.mode.physicalWidth.toLong() * it.mode.physicalHeight }
            ?: return false
        val current = display?.displayId ?: return false
        if (current == cover.displayId) return false
        // Wrong display. This vivo ROM force-creates a duplicate of every launch on
        // the inner display and RESURRECTS any task removed from there — fighting it
        // (finish / moveTaskToBack / am stack remove) only spawns more copies. So the
        // inner duplicate is left alive but inert: it parks itself once, hides its
        // window content and never hops. The cover copy is the only real UI.
        if (innerParked) return true
        innerParked = true
        uiTrace("display duplicate on=$current from=$from -> park (ROM resurrects removals)")
        runCatching {
            moveTaskToBack(true)
            window.decorView.visibility = View.INVISIBLE
        }
        return true
    }

    override fun onStart() {
        super.onStart()
        // Arbitrate before touching the service or the preview: an inner duplicate
        // that attaches first would steal the preview surface from the real cover UI.
        // display is reliable here (window attached), unlike in onCreate.
        if (innerParked || ensureCoverDisplay("onStart")) return
        if (!NodeState.running.value && !NodeState.starting.value) {
            if (hasPermission(Manifest.permission.CAMERA)) CameraServerService.start(this)
            else ensurePermissionsAndStart()
        } else {
            attachPreview()
        }
    }

    override fun onResume() {
        super.onResume()
        if (innerParked || ensureCoverDisplay("onResume")) return
        // Returning from Android Settings: release the kiosk watchdog's grace window.
        writeSettingsOpenFlag(false)
        // 从后台回来、服务被系统回收后，不用手点按钮，直接补起
        if (!NodeState.running.value && !NodeState.starting.value && hasPermission(Manifest.permission.CAMERA)) {
            CameraServerService.start(this)
        } else if (NodeState.running.value) {
            attachPreview()
        }
        maybeAskGallery()
        if (prefs.levelOn()) startLevelSensor()
        // Resume time-lapse only if the user left it running; intervalSec is a
        // settings value (>0 always) and must not auto-start shooting on boot.
        if (prefs.intervalWasOn() && !intervalRunning()) {
            captureMode = CaptureMode.TIMELAPSE
            startInterval(prefs.loadSettings().intervalSec)
        }
        // The controller boots with kind=photo; re-assert the UI's actual mode so a
        // service restart in video mode still gets the 4K lens pin.
        syncCaptureKind()
        if (::modeStrip.isInitialized) { refreshModeStrip(); refreshShutterForMode() }
    }

    /** One-time ask so the web album can list every photo on the phone, not just our shots. */
    private fun maybeAskGallery() {
        if (galleryAsked) return
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (perms.all { hasPermission(it) }) return
        galleryAsked = true
        permissionLauncher.launch(perms.toTypedArray())
    }

    override fun onStop() {
        super.onStop()
        if (previewAttached) {
            CameraServerService.current?.detachPreview()
            previewAttached = false
        }
        stopLevelSensor()
    }

    // ---------------------------------------------------------------- layout

    private fun buildLayout(): View {
        root = FrameLayout(this)
        cameraLayer = buildCameraLayer()
        infoLayer = buildInfoLayer().apply { visibility = View.GONE }
        root.addView(
            cameraLayer,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        root.addView(
            infoLayer,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        // In-app gallery (replaces the hop into the system gallery app). Sits above the
        // info card; in-view notices are added to root later, so they stay on top.
        galleryPanel = GalleryPanel(this) { message -> toast(message) }
        root.addView(
            galleryPanel.root,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        // Landscape is locked to the cover panel's natural orientation (display rotation 0),
        // which sits 180° away from how the folded phone is held: turn the whole tree upside
        // down so text, buttons and the preview all appear upright to the person looking at it.
        root.rotation = 180f
        uiTrace("buildLayout root=${Integer.toHexString(System.identityHashCode(root))} " +
            "display=${display?.displayId} task=$taskId this=${Integer.toHexString(System.identityHashCode(this))}")
        return root
    }

    private fun buildCameraLayer(): View {
        val layer = FrameLayout(this).apply {
            // Rotated readouts (battery row, shutter caption) overflow their own rows by
            // a few px in portrait poses; no container in this overlay may clip them.
            clipChildren = false
            clipToPadding = false
        }
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            setBackgroundColor(Color.BLACK)
        }
        layer.addView(
            previewView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        // The cover panel is a secondary display mounted 270° off and soft-locked to rotation 3
        // (SuperXflip sets `wm user-rotation -d 1 lock 3`). CameraX's PreviewView computes its
        // transform from the display rotation, which lands a quarter turn away from the UI and
        // from the photos saved on disk. Lay the view out landscape and turn it back 90° CCW.
        layer.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            applyCoverPreviewRotation(right - left, bottom - top)
        }
        // Shutter flash: covers the image only, so the buttons below never blink.
        flashView = View(this).apply {
            setBackgroundColor(Color.WHITE)
            alpha = 0f
            isClickable = false
        }
        layer.addView(
            flashView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )

        // Tap = focus + metering here; long-press = AE/AF lock. The ring and the EV
        // slider are control-layer glass; the preview itself stays flat.
        focusRing = FocusRingView(this).apply {
            visibility = View.INVISIBLE   // laid out from the start; GONE would skip measure
            isClickable = false
        }
        layer.addView(focusRing, FrameLayout.LayoutParams(dp(64), dp(64)))
        buildEvPanel()
        layer.addView(
            evPanel,
            FrameLayout.LayoutParams(dp(240), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
        installFocusTouch(layer)

        // Composition grid + spirit level: content-layer aids, hairline only, no glass.
        gridView = GridView(this).apply {
            visibility = if (prefs.gridOn()) View.VISIBLE else View.GONE
            isClickable = false
        }
        layer.addView(
            gridView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        levelView = LevelView(this).apply {
            visibility = if (prefs.levelOn()) View.VISIBLE else View.GONE
            isClickable = false
        }
        layer.addView(
            levelView,
            FrameLayout.LayoutParams(dp(160), dp(40), Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply {
                topMargin = dp(64)
            },
        )
        // Interval-shooting counter, top-center under the level slot.
        intervalBadge = text("", 11f, true, Gravity.CENTER).apply {
            setTextColor(UiToken.ACCENT)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(UiToken.GLASS_HI)
            }
            setPadding(dp(10), dp(2), dp(10), dp(2))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
            isClickable = true
            setOnClickListener { stopInterval(); refreshShutterForMode() }   // tap the badge to stop
        }
        layer.addView(
            intervalBadge,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.TOP,
            ).apply { topMargin = dp(52); leftMargin = dp(10) },   // own row below the top bar
        )
        // Loop-recording badge: segment counter, tap to stop the whole loop.
        loopBadge = text("", 11f, true, Gravity.CENTER).apply {
            setTextColor(UiToken.REC)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(UiToken.GLASS_HI)
            }
            setPadding(dp(10), dp(2), dp(10), dp(2))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
            isClickable = true
            setOnClickListener {
                CameraServerService.current?.stopLoop()
                toast("循环录像已停止")
            }
        }
        layer.addView(
            loopBadge,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.TOP,
            ).apply { topMargin = dp(52); leftMargin = dp(10) },   // same slot as intervalBadge: never coexist
        )
        buildSettingsSheet()
        // Same modal pattern as the info card: a full-screen clickable dim behind
        // the sheet. Tapping anywhere outside the card closes it — previously the
        // only outside target was the ~11px rim around the 660x390 viewport, which
        // is why the sheet felt impossible to dismiss.
        settingsBackdrop = FrameLayout(this).apply {
            setBackgroundColor(0xB3000000.toInt())
            isClickable = true   // eat taps so they never reach the viewfinder
            setOnClickListener { toggleSettingsSheet() }
            addView(
                settingsScroll,
                FrameLayout.LayoutParams(dp(330), dp(195), Gravity.CENTER),
            )
            visibility = View.GONE
        }
        layer.addView(
            settingsBackdrop,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // top bar: left = three status lamps (service / remote / web) with the
        // ip:port line beneath them — tapping this area opens the info/QR page
        // (the old gear key was dropped); right = torch/tune keys, right-aligned.
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP   // user: lamps, REC and keys all top-aligned
            setPadding(dp(10), dp(UiToken.S2), dp(8), dp(UiToken.S1))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(UiToken.SCRIM_TOP, 0x00000000),
            )
        }
        serviceIcon = GlyphView(this).apply { kind = GlyphView.Kind.POWER }
        remoteIcon = GlyphView(this).apply { kind = GlyphView.Kind.BT }
        webIcon = GlyphView(this).apply { kind = GlyphView.Kind.WEB }
        ipView = text("", 11f, false, Gravity.START).apply {
            setTextColor(0xCCFFFFFF.toInt())
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, 0, 0, 0)
            isClickable = true
            setOnClickListener { showInfo(true) }
        }
        val statusColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // weight=1 stretches this column across the whole left half of the top bar.
            // It must NOT be clickable: the info/QR hitbox belongs to lampRow alone,
            // otherwise taps in the empty band above/right of the lamps open the QR page.
            // Lamps match the torch/tune keys: same 36dp glass circle, 16.5dp glyph
            // (user: "三个图标与两个按钮大小一致"). Tint still signals live vs gray.
            lampRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                // Only the three lamp tiles themselves open info/QR (exact 114x36dp hitbox).
                isClickable = true
                setOnClickListener { showInfo(true) }
                listOf(serviceIcon, remoteIcon, webIcon).forEachIndexed { i, icon ->
                    val tile = FrameLayout(this@MainActivity).apply {
                        background = ovalBg(UiToken.GLASS, 1, UiToken.HAIRLINE)
                        isClickable = false   // events bubble to lampRow, no extra shadow hitbox
                        addView(icon, FrameLayout.LayoutParams(dp(16.5f).toInt(), dp(16.5f).toInt(), Gravity.CENTER))
                    }
                    addView(tile, LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                        if (i > 0) leftMargin = dp(3)
                    })
                }
            }
            addView(lampRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            // Placeholder keeps the bar's height/scrim identical now that ipView lives in
            // the layer (so its portrait column can extend past the bar without clipping).
            addView(View(this@MainActivity), LinearLayout.LayoutParams(dp(1), dp(15)).apply {
                topMargin = dp(2)
            })
        }
        // weight=1 pushes the torch/tune keys to the right edge (user request).
        topBar.addView(statusColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        torchGlyph = GlyphView(this).apply { kind = GlyphView.Kind.FLASH; tint = Color.WHITE }
        torchButton = FrameLayout(this).apply {
            background = ovalBg(UiToken.GLASS, 1, UiToken.HAIRLINE)
            setOnClickListener { toggleFlashSheet() }
            applyRipple(this)
            isClickable = true
        }
        // 75% of the old 48dp buttons / 22dp icons (60% felt too small): 36dp / 16.5dp.
        torchButton.addView(torchGlyph, FrameLayout.LayoutParams(dp(16.5f).toInt(), dp(16.5f).toInt(), Gravity.CENTER))
        val torchParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
            rightMargin = dp(3)   // gaps shrink with the buttons
        }
        topBar.addView(torchButton, torchParams)

        // Quick camera settings (photo/video quality / fps / EIS / WB / grid / level / interval).
        // User request: replace the "调校" text with the Android-style system settings gear,
        // same 36dp glass circle and 16.5dp glyph as the torch key.
        tuneGlyph = GlyphView(this).apply { kind = GlyphView.Kind.GEAR; tint = Color.WHITE }
        val tuneButton = FrameLayout(this).apply {
            background = ovalBg(UiToken.GLASS, 1, UiToken.HAIRLINE)
            setOnClickListener {
                uiTrace("tune click -> toggle sheet (was visible=${settingsBackdrop.visibility == View.VISIBLE})")
                toggleSettingsSheet()
            }
            isClickable = true
            applyRipple(this)
        }
        tuneButton.addView(
            tuneGlyph,
            FrameLayout.LayoutParams(dp(16.5f).toInt(), dp(16.5f).toInt(), Gravity.CENTER),
        )
        topBar.addView(tuneButton, LinearLayout.LayoutParams(dp(36), dp(36)).apply {
            rightMargin = dp(3)
        })

        // Gear key removed: its only job was opening the info page, which the
        // status-lamp area now does (user request).
        layer.addView(
            topBar,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP),
        )
        // The IP line is too long to turn (user request): it stays horizontal in every pose.
        // It still lives on the layer (same slot as before: left 10dp / top 46dp, i.e. under
        // the 36dp lamp row), which costs nothing and leaves the bar's height untouched.
        layer.addView(
            ipView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ).apply {
                leftMargin = dp(10)
                topMargin = dp(46)
            },
        )

        // Fixed 36dp height = the lamp/key circles, so vertical centering is exact:
        // badge center y = 8 + 18 = 26dp, same as every circle on the row.
        recBadge = text("● REC 00:00", 12f, true, Gravity.CENTER).apply {
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(0x99C2185B.toInt())
            }
            setPadding(dp(12), 0, dp(12), 0)
            gravity = Gravity.CENTER
            maxLines = 1
            visibility = View.GONE
        }
        val badgeParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            dp(36),
            Gravity.TOP or Gravity.START,
        ).apply {
            // Same top line as the lamps and torch/tune keys (bar paddingTop = S2 = 8dp);
            // with the matching 36dp height the badge is centered vertically too.
            topMargin = dp(UiToken.S2)
        }
        layer.addView(recBadge, badgeParams)
        // Horizontal centering is NOT panel-center: the badge must sit in the middle
        // of the gap between the lamps' right edge and the torch key's left edge
        // (user: panel-center overlapped the lamps). Measure both anchors after
        // layout and translate; re-run whenever the bar re-lays out (torch may hide).
        fun positionRecBadge() {
            if (recBadge.visibility != View.VISIBLE || recBadge.width == 0 || lampRow.width == 0) return
            val lampRect = android.graphics.Rect(0, 0, lampRow.width, lampRow.height)
            layer.offsetDescendantRectToMyCoords(lampRow, lampRect)
            val torchRect = android.graphics.Rect(0, 0, torchButton.width, torchButton.height)
            layer.offsetDescendantRectToMyCoords(torchButton, torchRect)
            val mid = (lampRect.right + torchRect.left) / 2f
            recBadge.translationX = mid - recBadge.width / 2f
        }
        topBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionRecBadge() }
        recBadge.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionRecBadge() }

        // iPhone-style layout for the 682x422 cover panel: zoom pills stacked vertically
        // on the right edge; bottom band = one centered group of swipeable mode strip
        // (延时/视频/照片, 75% size) + gap + shutter (caption above the button); album
        // stack floats mid-left, vertically centered.
        zoomRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        galleryThumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(0xFF241540.toInt())
                setStroke(dp(1), 0x33FFFFFF)
            }
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                }
            }
            clipToOutline = true
        }
        // A small stack of sheets behind the latest shot: says "this opens the album"
        // instead of looking like a single frozen thumbnail.
        fun sheet(alpha: Int) = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(alpha)
                setStroke(dp(1), 0x26FFFFFF)
            }
        }
        val thumbStack = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            isClickable = true
            setOnClickListener { openGalleryApp() }
        }
        // Thumb 52→44 design dp (=88px at 2x): the doubled shutter column needs the
        // width; the stack sheets keep their offset so it still reads as an album.
        thumbStack.addView(sheet(0x33241A45), FrameLayout.LayoutParams(dp(44), dp(44)).apply {
            leftMargin = dp(8); topMargin = dp(6)
        })
        thumbStack.addView(sheet(0x55241A45), FrameLayout.LayoutParams(dp(44), dp(44)).apply {
            leftMargin = dp(4); topMargin = dp(3)
        })
        thumbStack.addView(galleryThumb, FrameLayout.LayoutParams(dp(44), dp(44)))

        // Bottom band: one horizontal row = mode strip + gap + shutter column,
        // the whole group centered at the bottom edge (user request). Album
        // thumbnail floats mid-left; zoom pills stay on the right edge.
        val bottomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            // Shutter caption turns 90° in portrait and grows past its wrap_content slot;
            // unclip so neither this panel nor anything above it cuts the glyph ends.
            clipChildren = false
            clipToPadding = false
            setPadding(dp(UiToken.S5), dp(UiToken.S1), dp(UiToken.S5), dp(2))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(UiToken.SCRIM_BOTTOM, 0x00000000),
            )
        }

        // Mode strip: swipe horizontally or tap a label. Order matches iPhone muscle
        // memory: 延时 — 视频 — 照片, photo selected by default.
        // Glass pill background + an amber sliding indicator under the active label,
        // so the current mode is obvious at a glance on the tiny cover panel.
        // The labels are clickable children, so a plain OnTouchListener on the strip
        // would never see MOVE (the children eat DOWN first). Intercept horizontal
        // drags here instead: once the finger travels past touch slop we steal the
        // gesture and step to the neighbouring mode; short taps still reach the labels.
        modeStrip = object : FrameLayout(this) {
            private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
            private var downX = 0f
            private var swiped = false
            override fun onInterceptTouchEvent(ev: android.view.MotionEvent): Boolean {
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { downX = ev.x; swiped = false }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        if (!swiped && kotlin.math.abs(ev.x - downX) > slop * 2) {
                            swiped = true
                            val idx = modeValues.indexOf(captureMode)
                            // Swipe left reveals the mode to the right; swipe right, to the left.
                            val next = if (ev.x < downX) (idx + 1).coerceAtMost(modeValues.lastIndex)
                                       else (idx - 1).coerceAtLeast(0)
                            if (next != idx) selectMode(modeValues[next])
                            return true
                        }
                    }
                }
                return super.onInterceptTouchEvent(ev)
            }
            override fun onTouchEvent(ev: android.view.MotionEvent): Boolean = true
        }.apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(18f)   // 75% of 24 (60% felt too small on-device)
                setColor(UiToken.GLASS_HI)
                setStroke(dp(1), UiToken.HAIRLINE)
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        // Sliding selector: equal-width cells make the indicator position exact.
        // Added first so it draws beneath the labels; refreshModeStrip() animates it.
        modeIndicator = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(15f)        // 75% of 20
                setColor(0x33FFC857)          // amber wash; selected label turns full amber
                setStroke(dp(1), 0x66FFC857)
            }
        }
        modeStrip.addView(modeIndicator, FrameLayout.LayoutParams(dp(60), dp(30), Gravity.START or Gravity.CENTER_VERTICAL))
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        for (i in modeLabels.indices) {
            // 75% scale: cell 80x40 -> 60x30 design dp, label 13sp -> 10sp.
            // The cell stays a fixed unrotated 60x30 touch target; only the inner label
            // rotates in place for portrait placements, so the indicator geometry holds.
            val tv = text(modeLabels[i], 10f, true, Gravity.CENTER).apply {
                includeFontPadding = false
                setPadding(0, 0, 0, 0)
                rotation = uiContentDeg
            }
            val cell = FrameLayout(this).apply {
                isClickable = true
                setOnClickListener { selectMode(modeValues[i]) }
                addView(tv, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ))
            }
            modeViews.add(tv)
            modeRow.addView(cell, LinearLayout.LayoutParams(dp(60), dp(30)))
        }
        modeStrip.addView(modeRow, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
        ))

        shutterGlyph = GlyphView(this).apply { kind = GlyphView.Kind.SHUTTER; tint = Color.WHITE }
        shutter = FrameLayout(this).apply {
            background = ovalBg(0x14FFFFFF)
            setOnClickListener { onShutterTap() }
            isClickable = true
            applyRipple(this)
        }
        // Button height matches the strip: 30dp cell + 2*3dp padding = 36dp.
        shutter.addView(shutterGlyph, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
        shutterLabel = text("", 12f, false, Gravity.CENTER).apply {
            setTextColor(0xF2FFFFFF.toInt())
            letterSpacing = 0.1f
            setShadowLayer(6f, 0f, 1f, 0x99000000.toInt())
        }
        // Caption ABOVE the button (user request); button bottom-aligned with the strip.
        val shutterColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            // The rotated caption extends past this column's bounds in portrait poses;
            // the row itself must not clip it (ancestors are unclipped too).
            clipChildren = false
            clipToPadding = false
            addView(shutterLabel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(1) })
            addView(shutter, LinearLayout.LayoutParams(dp(36), dp(36)))
        }
        // Strip + gap + shutter as one centered group; both bottom-aligned so the
        // shutter sits level with the strip and the caption floats above it.
        bottomPanel.addView(modeStrip, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { gravity = Gravity.BOTTOM })
        bottomPanel.addView(shutterColumn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = Gravity.BOTTOM
            leftMargin = dp(12)   // visible gap between strip and shutter
        })
        layer.addView(
            bottomPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )
        // Album stack floats mid-left, vertically centered on the panel (user request).
        layer.addView(
            thumbStack,
            FrameLayout.LayoutParams(dp(56), dp(52), Gravity.START or Gravity.CENTER_VERTICAL).apply {
                leftMargin = dp(6)
            },
        )

        // Right edge: zoom pills stacked vertically (0.6x / 1x only since the user
        // dropped 2x). Two 64px pills + gaps = 136px fit easily in the corridor
        // between the top bar and the bottom band; topMargin 62 design dp keeps the
        // stack centered, ending above the bottom band.
        val zoomPanel = FrameLayout(this).apply {
            setPadding(dp(UiToken.S2), 0, dp(UiToken.S3), 0)
            addView(zoomRow, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ))
        }
        layer.addView(
            zoomPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.TOP,
            ).apply { topMargin = dp(62) },
        )

        // Battery readout pinned bottom-left (user request): cell icon + percent.
        // Green > 20%, amber 10–20%, red below; refreshed by the 3s ticker.
        batteryIcon = GlyphView(this).apply { kind = GlyphView.Kind.BATTERY }
        batteryText = text("", 10f, true, Gravity.START).apply {
            setTextColor(0xF2FFFFFF.toInt())
            setPadding(0, 0, 0, 0)
            includeFontPadding = false
            maxLines = 1
        }
        val batteryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // In portrait both children turn 90° and become TALLER than this 13dp row;
            // without this the row clips their top/bottom (user: percent was cut off).
            clipChildren = false
            clipToPadding = false
            // 24x13 box: the 4-segment cell is wider than the old bar; height stays
            // so the row centerline still matches the mode strip.
            addView(batteryIcon, LinearLayout.LayoutParams(dp(24), dp(13)))
            addView(batteryText, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(2) })
        }
        // Hugs the left edge (user: percent overlapped the strip); compact icon/text
        // keep the whole row clear of the centered strip group.
        layer.addView(
            batteryRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.BOTTOM,
            ).apply { leftMargin = dp(3); bottomMargin = dp(6) },
        )
        // The battery cell's vertical center must match the mode strip's centerline
        // (user request). Measure both after layout and shift the whole column by the
        // cell's center delta, so the lamp keeps riding above it.
        fun alignBattery() {
            if (batteryRow.height == 0 || modeStrip.height == 0) return
            val stripRect = android.graphics.Rect(0, 0, modeStrip.width, modeStrip.height)
            layer.offsetDescendantRectToMyCoords(modeStrip, stripRect)
            val rowRect = android.graphics.Rect(0, 0, batteryRow.width, batteryRow.height)
            layer.offsetDescendantRectToMyCoords(batteryRow, rowRect)
            batteryRow.translationY = (stripRect.centerY() - rowRect.centerY()).toFloat()
        }
        bottomPanel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> alignBattery() }
        batteryRow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> alignBattery() }
        refreshBattery()
        refreshModeStrip()
        refreshShutterForMode()
        // Added last so the flash picker sits above every chrome view in the layer.
        buildFlashSheet(layer)
        return layer
    }

    /** Read the battery directly (no service dependency) and paint icon + percent. */
    private fun refreshBattery() {
        if (!::batteryIcon.isInitialized) return
        val pct = runCatching {
            val bm = getSystemService(android.os.BatteryManager::class.java)
            bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        }.getOrDefault(-1)
        // White per user taste (green looked off); red only at <=10% as a low-battery
        // warning, gray when the reading is unavailable.
        val color = when {
            pct < 0 -> 0xFF7E7391.toInt()
            pct <= 10 -> 0xFFE53935.toInt()
            else -> 0xF2FFFFFF.toInt()
        }
        // Charging state: on this vivo ROM BatteryManager.isCharging lies (false
        // while USB-powered) and EXTRA_STATUS sticks at CHARGING even after the
        // power source drops. EXTRA_PLUGGED tracks the powered flags faithfully,
        // so "any power source attached" is the reliable charging signal.
        val charging = runCatching {
            val sticky = registerReceiver(
                null,
                android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
            )
            val plugged = sticky?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            plugged != 0
        }.getOrDefault(false)
        batteryIcon.tint = color
        batteryIcon.level = if (pct in 0..100) pct / 100f else -1f
        batteryIcon.charging = charging
        batteryText.text = if (pct in 0..100) "$pct%" else "--"
        batteryText.setTextColor(color)
    }

    /** 顶栏三枚状态图标：遥控器（蓝牙）/网页端，已连接彩色、否则灰。 */
    private fun refreshLink() {
        remoteIcon.tint = if (NodeState.remoteCount.value > 0) 0xFF5AB0FF.toInt() else 0xFF7E7391.toInt()
        webIcon.tint = if (WebPresence.active()) UiToken.ACCENT else 0xFF7E7391.toInt()
    }

    /** Signature of the pill set currently built, so render() can skip needless rebuilds. */
    private var zoomTargetsKey: String = ""

    /**
     * Zoom steps: 0.6x / 1x only (user dropped the 2x pill — digital zoom past 1x
     * just crops pixels on this sensor). Both pills are ALWAYS rendered (user decision
     * 2027-01-02: photo mode must never lose 0.6x); when the active lens cannot do
     * sub-1x (4K video pin on the main lens) the 0.6x pill is grayed out, not hidden.
     */
    private fun refreshZoomChips() {
        val service = CameraServerService.current ?: return
        val range = service.zoomRange() ?: return
        val (min, _) = range
        val subAvailable = min < 0.95f
        val targets = ArrayList<Float>()
        // Sub-1x step: the real lens floor when available, else a disabled 0.6x stub.
        targets.add(if (subAvailable) kotlin.math.round(min * 10f) / 10f else 0.6f)
        targets.add(1f)
        val key = targets.joinToString(",") + "|" + (if (subAvailable) "en" else "dis")
        if (key != zoomTargetsKey || zoomRow.childCount == 0) {
            zoomTargetsKey = key
            zoomRow.removeAllViews()
            zoomRow.visibility = View.VISIBLE
            for (value in targets) {
                val enabled = subAvailable || value >= 0.95f
                // 48dp FrameLayout = touch target; the visible 36dp circle is a child,
                // so the pill looks compact but the finger never misses (Fitts's law).
                val label = text(formatZoom(value), 12f, true, Gravity.CENTER).apply {
                    setPadding(0, 0, 0, 0)
                    includeFontPadding = false
                    // "0.6x" is wider than the 24dp label box; without this it wraps
                    // into two lines ("0.6" / "x"). One line, no wrap.
                    maxLines = 1
                    setSingleLine(true)
                    alpha = if (enabled) 1f else 0.35f
                    // Square round pill: rotating it for portrait keeps the same footprint.
                    rotation = uiContentDeg
                }
                val chip = FrameLayout(this).apply {
                    isEnabled = enabled
                    isClickable = enabled
                    if (enabled) {
                        setOnClickListener {
                            CameraServerService.current?.setZoom(value)
                            postDelayed({ refreshZoomChips() }, 120)
                        }
                        applyRipple(this)
                    }
                    // 28dp square: wide enough for "0.6x" (~45px < 56px) and square so
                    // the oval background stays a circle; the 32dp chip bounds it.
                    addView(label, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
                }
                // id = zoom value; tag is used below as the highlight-state cache.
                chip.id = (value * 1000f).toInt()
                // 32 design dp = 64px touch target at 2x (>= 48dp design minimum is
                // kept for the primary controls; zoom pills are secondary and the
                // corridor is only ~190px tall).
                zoomRow.addView(chip, LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                    topMargin = dp(2); bottomMargin = dp(2)
                })
            }
        }
        // Highlight follows the live zoom, including changes made outside the UI.
        val current = service.zoomRatio()
        for (i in 0 until zoomRow.childCount) {
            val chip = zoomRow.getChildAt(i) as FrameLayout
            val label = chip.getChildAt(0) as TextView
            if (!chip.isEnabled) {
                if (chip.tag != null) { chip.tag = null }
                label.setTextColor(UiToken.TEXT_HI)
                label.background = ovalBg(UiToken.GLASS)
                continue
            }
            val value = chip.id / 1000f
            val selected = kotlin.math.abs(current - value) < 0.15f
            if (chip.tag is Boolean && chip.tag == selected) continue // no needless redraws
            chip.tag = selected
            label.setTextColor(if (selected) UiToken.ON_ACCENT else UiToken.TEXT_HI)
            label.background = ovalBg(if (selected) UiToken.ACCENT else UiToken.GLASS)
        }
    }

    private fun formatZoom(value: Float): String =
        if (value == value.toInt().toFloat()) "${value.toInt()}x" else String.format(java.util.Locale.US, "%.1fx", value)

    /**
     * Placement-aware viewfinder. Every button and hint keeps its landscape anchor and
     * size; only the readable content (glyphs, labels, readouts) is rotated in place so it
     * stays upright when the camera is held vertically (or upside down). The mode strip
     * and its sliding indicator are deliberately NOT rotated or rescaled — only the
     * three labels inside the cells turn.
     */
    private fun applyUiOrientation(rotation: Int, reliable: Boolean) {
        // Verification hook: `settings global clk_ui_orient 0..3` pins the pose
        // regardless of the sensor, so the four-pose regression screenshots can be
        // staged without physically moving the rig. Delete the setting to release.
        val pinned = runCatching {
            android.provider.Settings.Global.getInt(contentResolver, "clk_ui_orient", -1)
        }.getOrDefault(-1)
        val effRotation = if (pinned >= 0) pinned else rotation
        val effReliable = if (pinned >= 0) true else reliable
        // Lying flat gives a meaningless roll: keep the last good pose instead of flipping.
        if (!effReliable) return
        if (effRotation == uiContentRotation) return
        uiContentRotation = effRotation
        val deg = OrientationMath.contentRotationFor(effRotation)
        uiContentDeg = deg
        uiTrace("ui orient: device=$effRotation -> glyphs ${deg.toInt()}°")
        rotateReadableContent(deg)
    }

    private fun rotateReadableContent(deg: Float) {
        if (::serviceIcon.isInitialized) serviceIcon.rotation = deg
        if (::remoteIcon.isInitialized) remoteIcon.rotation = deg
        if (::webIcon.isInitialized) webIcon.rotation = deg
        // ipView stays horizontal at the 0°/90° poses (user request: too long to turn
        // without landing on the lamps / running off the panel); only the flipped-
        // landscape pose (content 180°) turns it 180°, so it reads upright again
        // instead of upside-down. Position and tap target never change.
        if (::ipView.isInitialized) ipView.rotation = if (deg == 180f) 180f else 0f
        if (::torchGlyph.isInitialized) torchGlyph.rotation = deg
        if (::tuneGlyph.isInitialized) tuneGlyph.rotation = deg
        if (::batteryIcon.isInitialized) batteryIcon.rotation = deg
        if (::batteryText.isInitialized) batteryText.rotation = deg
        if (::shutterLabel.isInitialized) shutterLabel.rotation = deg
        for (v in modeViews) v.rotation = deg
        if (::zoomRow.isInitialized) {
            for (i in 0 until zoomRow.childCount) {
                ((zoomRow.getChildAt(i) as? android.view.ViewGroup)?.getChildAt(0))?.rotation = deg
            }
        }
    }

    // ---------------------------------------------------------------- capture mode (iPhone-style)

    private fun selectMode(mode: CaptureMode) {
        if (mode == captureMode) { refreshModeStrip(); return }
        if (NodeState.recording.value || NodeState.recordingSaving.value) {
            toast("录制中，先停止再切换模式")
            return
        }
        if (captureMode == CaptureMode.TIMELAPSE && intervalRunning()) stopInterval()
        captureMode = mode
        syncCaptureKind()
        refreshModeStrip()
        refreshShutterForMode()
    }

    /**
     * Only real video recording needs the 4K lens pin. Photo and time-lapse are stills
     * (the interval loop calls capturePhoto), so they keep the ultra-wide 0.6x step
     * even when videoQuality == UHD.
     */
    private fun syncCaptureKind() {
        val kind = if (captureMode == CaptureMode.VIDEO) "video" else "photo"
        CameraServerService.current?.setCaptureKind(kind)
    }

    /** Selected mode = amber text + sliding amber pill; the rest stay dim white. */
    private fun refreshModeStrip() {
        val locked = NodeState.recording.value || NodeState.recordingSaving.value
        var selectedIdx = 0
        for (i in modeViews.indices) {
            val selected = modeValues[i] == captureMode
            if (selected) selectedIdx = i
            modeViews[i].setTextColor(if (selected) UiToken.ACCENT else UiToken.TEXT_LO)
            modeViews[i].alpha = if (locked && !selected) 0.35f else 1f
        }
        // Slide the indicator to the selected cell (equal-width cells: 60dp each
        // at the 75% scale). The indicator is laid out at the strip's paddingLeft
        // (Gravity.START), so the translation is idx*cell only — adding the 3dp
        // padding again pushed the rightmost cell past the glass pill's corner.
        if (::modeIndicator.isInitialized) {
            modeStrip.post {
                val cell = dp(60)
                val target = (selectedIdx * cell).toFloat()
                if (modeIndicator.width == 0) {
                    modeIndicator.translationX = target   // first layout: no animation from 0
                } else {
                    modeIndicator.animate().cancel()
                    modeIndicator.animate().translationX(target).setDuration(160)
                        .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
                }
            }
        }
    }

    /**
     * One-shot caption above the shutter ("保存中" / "已保存"). Shown instead of the
     * mode caption while alive; [refreshShutterForMode] re-applies it on every redraw and
     * [hideAfterMs] > 0 puts the mode caption back when the time is up.
     */
    private fun showShutterCaption(text: String, hideAfterMs: Long = 0) {
        if (!::shutterLabel.isInitialized) return
        shutterCaptionHide?.let { root.removeCallbacks(it) }
        shutterCaptionHide = null
        shutterCaption = text
        shutterLabel.text = text
        shutterLabel.alpha = 1f
        if (hideAfterMs > 0) {
            val r = Runnable {
                shutterCaption = null
                shutterCaptionHide = null
                refreshShutterForMode()
            }
            shutterCaptionHide = r
            root.postDelayed(r, hideAfterMs)
        }
    }

    private fun clearShutterCaption() {
        shutterCaptionHide?.let { root.removeCallbacks(it) }
        shutterCaptionHide = null
        shutterCaption = null
    }

    private fun applyShutterCaption() {
        val caption = shutterCaption ?: return
        shutterLabel.text = caption
        shutterLabel.alpha = 1f
    }

    /** One shutter, three faces: white photo ring / red video dot / amber time-lapse ring. */
    private fun refreshShutterForMode() {
        val recording = NodeState.recording.value
        val tlRunning = captureMode == CaptureMode.TIMELAPSE && intervalRunning()
        val looping = CameraServerService.current?.loopActive() == true
        // A fleeting caption must never hide a live control such as "停止".
        if (recording || looping) clearShutterCaption()
        if (looping) {
            shutterGlyph.kind = GlyphView.Kind.STOP
            shutterGlyph.tint = Color.WHITE
            shutter.background = ovalBg(UiToken.REC_SOLID, 0, 0x66FFFFFF)
            shutterLabel.text = "停止循环"
            // Loop is a video feature; the strip must not keep claiming "time-lapse"
            // just because that was the last mode tapped before the web started a loop.
            if (captureMode != CaptureMode.VIDEO) {
                captureMode = CaptureMode.VIDEO
                syncCaptureKind()
            }
            refreshModeStrip()
            applyShutterCaption()
            return
        }
        when {
            recording -> {
                shutterGlyph.kind = GlyphView.Kind.STOP
                shutterGlyph.tint = Color.WHITE
                shutter.background = ovalBg(UiToken.REC_SOLID, 0, 0x66FFFFFF)
                shutterLabel.text = "停止"
            }
            captureMode == CaptureMode.VIDEO -> {
                shutterGlyph.kind = GlyphView.Kind.RECORD
                shutterGlyph.tint = UiToken.REC
                shutter.background = ovalBg(0x14FFFFFF)
                shutterLabel.text = ""
            }
            captureMode == CaptureMode.TIMELAPSE -> {
                shutterGlyph.kind = if (tlRunning) GlyphView.Kind.STOP else GlyphView.Kind.SHUTTER
                shutterGlyph.tint = if (tlRunning) Color.WHITE else UiToken.ACCENT
                shutter.background = ovalBg(if (tlRunning) UiToken.REC_SOLID else 0x14FFFFFF, if (tlRunning) 0 else 1, 0x66FFFFFF)
                shutterLabel.text = if (tlRunning) "停止" else "开始"
            }
            else -> {
                shutterGlyph.kind = GlyphView.Kind.SHUTTER
                shutterGlyph.tint = Color.WHITE
                shutter.background = ovalBg(0x14FFFFFF)
                shutterLabel.text = ""
            }
        }
        refreshModeStrip()
        applyShutterCaption()
    }

    private fun onShutterTap() {
        val service = CameraServerService.current
        when {
            // Loop recording owns the shutter while rolling: any tap stops the whole loop.
            service?.loopActive() == true -> {
                service.stopLoop()
                toast("循环录像已停止")
            }
            NodeState.recording.value -> toggleRecording()
            captureMode == CaptureMode.VIDEO -> {
                val loopSec = prefs.loadSettings().loopSec
                if (loopSec > 0) {
                    if (service?.startLoop() == true) toast("循环录像 · 每段 ${loopSec}s · 再按停止")
                    else toast("循环录像没启动起来")
                } else toggleRecording()
            }
            captureMode == CaptureMode.TIMELAPSE -> {
                if (intervalRunning()) {
                    stopInterval()
                    refreshShutterForMode()
                } else {
                    val sec = prefs.loadSettings().intervalSec.takeIf { it > 0 } ?: 5
                    startInterval(sec)
                    refreshShutterForMode()
                }
            }
            else -> capturePhoto()
        }
    }

    // ---------------------------------------------------------------- focus / EV overlay

    /**
     * Touch handling on the viewfinder layer: a quick tap focuses + meters at that point
     * and reveals the EV slider; a long press (>= 500ms, no move) locks AE/AF until the
     * next tap. Buttons above this layer consume their own touches, so only bare preview
     * area reaches here.
     */
    private fun installFocusTouch(layer: FrameLayout) {
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var downAt = 0L
        var moved = false
        val longPress = Runnable {
            if (!moved) doFocus(downX, downY, lock = true)
        }
        layer.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = ev.x; downY = ev.y
                    downAt = android.os.SystemClock.elapsedRealtime()
                    moved = false
                    layer.postDelayed(longPress, 500)
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(ev.x - downX) > slop || kotlin.math.abs(ev.y - downY) > slop) {
                        moved = true
                        layer.removeCallbacks(longPress)
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    layer.removeCallbacks(longPress)
                    val held = android.os.SystemClock.elapsedRealtime() - downAt
                    if (!moved && held < 500) {
                        // While the sheet is open, a tap on the bare preview closes it
                        // instead of stealing focus.
                        if (settingsBackdrop.visibility == View.VISIBLE) settingsBackdrop.visibility = View.GONE
                        else if (flashBackdrop.visibility == View.VISIBLE) hideFlashSheet()
                        else doFocus(downX, downY, lock = false)
                    }
                    true
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    layer.removeCallbacks(longPress)
                    true
                }
                else -> false
            }
        }
    }

    private fun doFocus(x: Float, y: Float, lock: Boolean) {
        val service = CameraServerService.current ?: return
        if (!NodeState.running.value) return
        if (!lock && service.focusLocked()) {
            // A plain tap while locked means "release", not "refocus here".
            service.cancelFocus()
            focusRing.visibility = View.GONE
            hideEvPanel()
            toast("已解除锁定")
            return
        }
        // Map the touch into the PreviewView's own coordinate space: on the cover panel
        // the view is laid out swapped and rotated -90°, so layer coords != view coords.
        // View.matrix is exactly the transform the parent applies when drawing the child,
        // so its inverse gives view-local coordinates for the metering factory.
        val w = previewView.width.takeIf { it > 0 } ?: return
        val h = previewView.height.takeIf { it > 0 } ?: return
        val pts = floatArrayOf(x, y)
        val inv = android.graphics.Matrix()
        if (previewView.matrix.invert(inv)) inv.mapPoints(pts)
        val vx = pts[0].coerceIn(0f, w.toFloat())
        val vy = pts[1].coerceIn(0f, h.toFloat())
        // PreviewView's factory knows the crop/rotation/mirror — no display lookup needed.
        val point = previewView.meteringPointFactory.createPoint(vx, vy)
        val ok = service.focusAtPoint(point, lock)
        if (!ok) return
        focusRing.locked = lock
        // Ring lives in the same layer the touch came from, so use layer coords directly.
        val host = focusRing.parent as View
        val lp = focusRing.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.NO_GRAVITY
        lp.leftMargin = (x - dp(32)).toInt().coerceIn(0, (host.width - dp(64)).coerceAtLeast(0))
        lp.topMargin = (y - dp(32)).toInt().coerceIn(0, (host.height - dp(64)).coerceAtLeast(0))
        focusRing.layoutParams = lp
        focusRing.visibility = View.VISIBLE
        // ring pop: 1.25 -> 1.0, the classic AF confirm feel
        focusRing.animate().cancel()
        focusRing.scaleX = 1.25f; focusRing.scaleY = 1.25f
        focusRing.animate().scaleX(1f).scaleY(1f).setDuration(220)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        focusHideRunnable?.let { focusRing.removeCallbacks(it) }
        if (!lock) {
            val hide = Runnable { focusRing.visibility = View.GONE }
            focusHideRunnable = hide
            focusRing.postDelayed(hide, 4000)
            showEvPanel(x, y)
        } else {
            toast("已锁定对焦/曝光，点按画面解除")
            hideEvPanel()
        }
    }


    /** EV slider in a glass pill; auto-hides after 3.5s of no interaction. */
    private fun buildEvPanel() {
        evValue = text("EV 0.0", 12f, true, Gravity.CENTER).apply {
            setTextColor(UiToken.TEXT_HI)
            includeFontPadding = false
            setPadding(0, 0, 0, 0)
        }
        evSlider = android.widget.SeekBar(this).apply {
            max = 40   // -2.0 .. +2.0 EV in 0.1 steps; remapped to HAL steps on change
            progress = 20
            progressTintList = android.content.res.ColorStateList.valueOf(UiToken.ACCENT)
            thumbTintList = android.content.res.ColorStateList.valueOf(UiToken.ACCENT)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                    val ev = (progress - 20) / 10f
                    evValue.text = String.format(java.util.Locale.US, "EV %+.1f", ev)
                    if (fromUser) {
                        CameraServerService.current?.setEv(ev)
                        scheduleEvHide()
                    }
                }
                override fun onStartTrackingTouch(bar: android.widget.SeekBar) {
                    evHideRunnable?.let { evPanel.removeCallbacks(it) }
                }
                override fun onStopTrackingTouch(bar: android.widget.SeekBar) { scheduleEvHide() }
            })
        }
        evPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(UiToken.S4), dp(UiToken.S2), dp(UiToken.S4), dp(UiToken.S2))
            background = GradientDrawable().apply {
                cornerRadius = dp(UiToken.R_PILL).toFloat()
                setColor(UiToken.GLASS_HI)
                setStroke(dp(1), UiToken.HAIRLINE)
            }
            visibility = View.GONE
            isClickable = true   // swallow touches so the slider never triggers focus
            addView(evValue, LinearLayout.LayoutParams(dp(56), LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(evSlider, LinearLayout.LayoutParams(0, dp(UiToken.TOUCH), 1f))
        }
    }

    private fun showEvPanel(x: Float, y: Float) {
        val service = CameraServerService.current ?: return
        val (lo, hi) = service.evRange()
        if (lo == 0f && hi == 0f) return   // HAL offers no EV control
        val cur = service.currentEv()
        evSlider.progress = ((cur * 10f) + 20f).toInt().coerceIn(0, 40)
        evValue.text = String.format(java.util.Locale.US, "EV %+.1f", cur)
        // place above the focus point, clamped inside the viewfinder (layer coords)
        val host = evPanel.parent as View
        val lp = evPanel.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.NO_GRAVITY
        lp.leftMargin = (x - dp(120)).toInt().coerceIn(dp(8), (host.width - dp(248)).coerceAtLeast(dp(8)))
        lp.topMargin = (y - dp(110)).toInt().coerceIn(dp(8), (host.height - dp(72)).coerceAtLeast(dp(8)))
        evPanel.layoutParams = lp
        evPanel.visibility = View.VISIBLE
        scheduleEvHide()
    }

    private fun scheduleEvHide() {
        evHideRunnable?.let { evPanel.removeCallbacks(it) }
        val hide = Runnable { hideEvPanel() }
        evHideRunnable = hide
        evPanel.postDelayed(hide, 3500)
    }

    private fun hideEvPanel() {
        evPanel.visibility = View.GONE
    }

    // ---------------------------------------------------------------- quick settings sheet

    private var sheetScrollY = 0

    private fun toggleSettingsSheet() {
        if (settingsBackdrop.visibility == View.VISIBLE) {
            settingsBackdrop.visibility = View.GONE
            uiTrace("sheet closed")
        } else {
            if (flashBackdrop.visibility == View.VISIBLE) hideFlashSheet()
            rebuildSettingsSheet()
            sheetScrollY = 0
            settingsScroll.scrollTo(0, 0)
            settingsBackdrop.visibility = View.VISIBLE
            settingsBackdrop.bringToFront()
            uiTrace("sheet opened backdrop=${settingsBackdrop.width}x${settingsBackdrop.height} " +
                "scroll=${settingsScroll.width}x${settingsScroll.height} vis=${settingsScroll.visibility} " +
                "children=${settingsSheet.childCount}")
        }
    }

    private fun buildSettingsSheet() {
        // At 2x the 9-row sheet is taller than the 422px panel, so it scrolls.
        // The ScrollView is the positioned view; settingsSheet stays the inner
        // column that rebuildSettingsSheet() repopulates.
        settingsSheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(UiToken.S4), dp(UiToken.S2), dp(UiToken.S4), dp(UiToken.S2))
            isClickable = true   // swallow touches so the sheet never triggers focus
        }
        settingsScroll = ScrollView(this).apply {
            // The 660x390 viewport covers nearly the whole 682x422 panel, but the
            // top bar / shutter band are added to the layer AFTER this view and
            // drew over it (first + last rows hidden behind the chrome). Raise it
            // into a proper modal: above all chrome (elev 0), below notices (16px).
            elevation = dp(6).toFloat()
            // ScrollView saves/restores its scroll offset across rebuilds; the
            // restore lands after layout and overrode every scrollTo(0,0) we tried.
            // Disable it and manage the offset manually (sheetScrollY below).
            isSaveEnabled = false
            isVerticalScrollBarEnabled = true
            // No fading edges: on this panel they rendered as a dark band eating
            // the top of the first visible row ("白平衡" label looked clipped).
            isVerticalFadingEdgeEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            // The near-solid background lives on the scroll container so it covers
            // the full fixed viewport, not just the (taller) inner column.
            background = GradientDrawable().apply {
                cornerRadius = dp(UiToken.S4).toFloat()
                setColor(0xF01A1D24.toInt())
                setStroke(dp(1), UiToken.HAIRLINE)
            }
            addView(settingsSheet, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            ))
            // The backdrop starts GONE and owns our visibility; the scroll itself
            // must stay VISIBLE or it never measures (0x0) and the sheet is blank.
            isClickable = true
        }
    }

    /** One option row: label + horizontal chips; the active chip gets the accent fill. */
    private fun optionRow(label: String, options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // 5 Chinese chars at 12sp*2 = 120px; 60dp=120px clipped the last char.
        row.addView(text(label, 12f, false, Gravity.START).apply {
            setTextColor(UiToken.TEXT_LO)
            setPadding(0, 0, 0, 0)
            maxLines = 1
        }, LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT))
        // 5 white-balance chips need ~550px but the row only offers ~468px inside
        // the 660px sheet viewport; let this one row scroll sideways instead of
        // squeezing chips to 12px. Other rows fit and stay static.
        val chips: View = if (options.size > 4) {
            android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(chipRow(options, current, onPick), FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.MATCH_PARENT,
                ))
            }
        } else chipRow(options, current, onPick)
        row.addView(chips, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun chipRow(options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit): LinearLayout {
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((value, caption) in options) {
            val labelView = text(caption, 12f, true, Gravity.CENTER).apply {
                setPadding(0, 0, 0, 0)
                includeFontPadding = false
                maxLines = 1
            }
            // 48dp touch target (design-system hard gate); the visible pill hugs the caption.
            val chip = FrameLayout(this).apply {
                isClickable = true
                setOnClickListener {
                    sheetScrollY = settingsScroll.scrollY
                    // ★ Never call onPick on the main thread. Settings changes reach
                    // CameraController.applySettings -> onCamera (waits for rcam-camera),
                    // which calls bindIdleInternal -> onMain (waits for THIS thread).
                    // Calling it here deadlocks both and the ROM raises an input-dispatch
                    // ANR — the panel looks frozen. Same rule as the shutter/record paths.
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { onPick(value) }
                        rebuildSettingsSheet()
                        settingsScroll.scrollTo(0, sheetScrollY)
                        settingsScroll.post { settingsScroll.scrollTo(0, sheetScrollY) }
                    }
                }
                addView(labelView, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, dp(32), Gravity.CENTER,
                ))
            }
            val active = value == current
            labelView.setTextColor(if (active) UiToken.ON_ACCENT else UiToken.TEXT_HI)
            // scrollable rows get tighter pills so 5 chips fit the 468px cell
            val padH = if (options.size > 4) dp(8) else dp(12)
            labelView.setPadding(padH, 0, padH, 0)
            labelView.background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(if (active) UiToken.ACCENT else UiToken.SOLID)
            }
            // fixed cell width inside scrollable rows: WRAP_CONTENT chips measured
            // against a WRAP_CONTENT parent can collapse to the leftover sliver
            val scrollable = options.size > 4
            val cellW = if (scrollable) dp(44) else LinearLayout.LayoutParams.WRAP_CONTENT
            chips.addView(chip, LinearLayout.LayoutParams(
                cellW, dp(48),
            ).apply { rightMargin = if (scrollable) dp(2) else dp(UiToken.S2) })
        }
        return chips
    }

    private fun rebuildSettingsSheet() {
        val service = CameraServerService.current
        val s = service?.settings() ?: prefs.loadSettings()
        settingsSheet.removeAllViews()
        // Header with an explicit close pill at the top-right (user request: the
        // sheet was very hard to dismiss). Same pattern as the info card's 返回相机.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            text("调校", 14f, true, Gravity.START),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        // Quick shortcut to Android system settings, just left of 返回相机 (user request).
        header.addView(
            pill("系统设置") { openSystemSettings() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(UiToken.S2)
            },
        )
        header.addView(pill("返回相机") { toggleSettingsSheet() })
        settingsSheet.addView(header)
        settingsSheet.addView(space(UiToken.S2))
        settingsSheet.addView(optionRow("拍照画质", listOf("85" to "标准", "92" to "高清", "100" to "最高"), s.photoQuality.toString()) {
            service?.updateSettings(s.copy(photoQuality = it.toInt()))
        })
        settingsSheet.addView(space(UiToken.S2))
        settingsSheet.addView(optionRow("录像画质", listOf("HD" to "720p", "FHD" to "1080p", "UHD" to "4K"), s.videoQuality) {
            service?.updateSettings(s.copy(videoQuality = it))
        })
        settingsSheet.addView(space(UiToken.S2))
        settingsSheet.addView(optionRow("帧率", listOf("30" to "30fps", "60" to "60fps"), s.videoFps.toString()) {
            service?.updateSettings(s.copy(videoFps = it.toInt()))
        })
        settingsSheet.addView(space(UiToken.S2))
        settingsSheet.addView(optionRow("防抖", listOf("true" to "开", "false" to "关"), s.stabilization.toString()) {
            service?.updateSettings(s.copy(stabilization = it.toBoolean()))
        })
        settingsSheet.addView(space(UiToken.S2))
        settingsSheet.addView(optionRow("白平衡", listOf(
            "AUTO" to "自动", "DAYLIGHT" to "日光", "CLOUDY" to "阴天",
            "INCANDESCENT" to "白炽", "FLUORESCENT" to "荧光",
        ), s.whiteBalance) {
            service?.updateSettings(s.copy(whiteBalance = it))
        })
        settingsSheet.addView(space(UiToken.S2))
        settingsSheet.addView(optionRow("网格", listOf("true" to "开", "false" to "关"), prefs.gridOn().toString()) {
            prefs.setGridOn(it.toBoolean())
            gridView.visibility = if (it.toBoolean()) View.VISIBLE else View.GONE
        })
        settingsSheet.addView(space(UiToken.S2))
        settingsSheet.addView(optionRow("水平仪", listOf("true" to "开", "false" to "关"), prefs.levelOn().toString()) {
            prefs.setLevelOn(it.toBoolean())
            levelView.visibility = if (it.toBoolean()) View.VISIBLE else View.GONE
            if (it.toBoolean()) startLevelSensor() else stopLevelSensor()
        })
        settingsSheet.addView(space(UiToken.S2))
        settingsSheet.addView(optionRow("延时间隔", listOf("2" to "2s", "5" to "5s", "10" to "10s", "30" to "30s"), s.intervalSec.coerceAtLeast(2).toString()) {
            val sec = it.toInt()
            service?.updateSettings(s.copy(intervalSec = sec))
            if (intervalRunning()) startInterval(sec)   // re-arm with the new period
        })
        settingsSheet.addView(space(UiToken.S2))
        settingsSheet.addView(optionRow("循环分段", listOf("0" to "关", "60" to "1分", "180" to "3分", "300" to "5分"), s.loopSec.toString()) {
            val sec = it.toInt()
            service?.updateSettings(s.copy(loopSec = sec))
            if (sec == 0 && service?.loopActive() == true) service.stopLoop()
        })
        settingsSheet.addView(space(UiToken.S2))
        settingsSheet.addView(optionRow("循环容量", listOf("1024" to "1GB", "2048" to "2GB", "4096" to "4GB", "8192" to "8GB"), s.loopMaxMb.toString()) {
            service?.updateSettings(s.copy(loopMaxMb = it.toInt()))
        })
        settingsSheet.addView(space(UiToken.S2))
        settingsSheet.addView(space(UiToken.S3))
        settingsSheet.addView(text("点「返回相机」、面板外暗区或再按齿轮关闭", 11f, false, Gravity.CENTER).apply {
            setTextColor(UiToken.TEXT_LO)
            setPadding(0, 0, 0, 0)
            maxLines = 1
            isClickable = true
            setOnClickListener { settingsBackdrop.visibility = View.GONE }
        })
    }

    // ---------------------------------------------------------------- spirit level

    private fun startLevelSensor() {
        if (innerParked || sensorListener != null) return
        val sm = getSystemService(android.content.Context.SENSOR_SERVICE) as android.hardware.SensorManager
        val a = sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER) ?: return
        sensorManager = sm
        accel = a
        val listener = object : android.hardware.SensorEventListener {
            override fun onSensorChanged(event: android.hardware.SensorEvent) {
                // low-pass gravity estimate, then roll = atan2(x, y)
                val k = 0.15f
                gravityVec[0] = gravityVec[0] * (1 - k) + event.values[0] * k
                gravityVec[1] = gravityVec[1] * (1 - k) + event.values[1] * k
                gravityVec[2] = gravityVec[2] * (1 - k) + event.values[2] * k
                val roll = Math.toDegrees(
                    kotlin.math.atan2(gravityVec[0].toDouble(), gravityVec[1].toDouble()),
                ).toFloat()
                levelView.rollDegrees = roll
            }
            override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {}
        }
        sensorListener = listener
        sm.registerListener(listener, a, android.hardware.SensorManager.SENSOR_DELAY_UI)
    }

    private fun stopLevelSensor() {
        sensorListener?.let { sensorManager?.unregisterListener(it) }
        sensorListener = null
    }

    // ---------------------------------------------------------------- interval shooting
    // The shooting loop lives in the node (CameraNodeBackend), so web/BLE remotes and
    // this screen drive the exact same job; the UI only starts/stops and renders state.

    private fun startInterval(sec: Int) {
        val ok = CameraServerService.current?.startInterval(sec) == true
        if (ok) prefs.setIntervalWasOn(true) else toast("服务还没起来")
    }

    private fun stopInterval() {
        CameraServerService.current?.stopInterval()
        prefs.setIntervalWasOn(false)
    }

    private fun intervalRunning(): Boolean = CameraServerService.current?.intervalActive() == true

    private fun buildInfoLayer(): View {
        // Modal card over the viewfinder (like the tune sheet): the old full-screen
        // info page had broken touch mapping on the cover display and BACK killed the
        // activity. Here the backdrop closes it, so no BACK handling is needed.
        val backdrop = FrameLayout(this).apply {
            setBackgroundColor(0xB3000000.toInt())
            isClickable = true   // eat taps so they never reach the viewfinder
            setOnClickListener { showInfo(false) }
        }
        val scroll = ScrollView(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xF21B1226.toInt())
                setStroke(dp(1), UiToken.HAIRLINE)
            }
            elevation = dp(6).toFloat()   // above the camera chrome (same fix as the tune sheet)
            isSaveEnabled = false
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(24))
        }
        scroll.addView(box)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(text(getString(R.string.app_name), 20f, true, Gravity.START), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        // System settings shortcut immediately left of 返回相机 (user request).
        header.addView(
            pill("系统设置") { openSystemSettings() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(UiToken.S2)
            },
        )
        header.addView(pill("返回相机") { showInfo(false) })
        box.addView(header)
        box.addView(text("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}", 12f, false, Gravity.START))
        box.addView(space(10))

        // Two QR tiles side by side (user request): pair on the left, Wi-Fi on the
        // right when the hotspot is up. 120 design dp = 240px each, two fit the 682
        // panel with room to spare; captions sit under their own tile.
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        qrPair = qrTile(120)
        row.addView(qrPair, LinearLayout.LayoutParams(dp(120), dp(120)))
        qrWifi = qrTile(120).apply { visibility = View.GONE }
        row.addView(qrWifi, LinearLayout.LayoutParams(dp(120), dp(120)).apply { leftMargin = dp(16) })
        box.addView(row)
        // One caption line under the row: pair always, Wi-Fi when the hotspot is up.
        val captionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        captionRow.addView(text("扫码绑定小程序", 12f, false, Gravity.CENTER).apply {
            maxLines = 1
        }, LinearLayout.LayoutParams(dp(120), LinearLayout.LayoutParams.WRAP_CONTENT))
        wifiCaption = text("", 12f, false, Gravity.CENTER).apply {
            visibility = View.GONE
            maxLines = 1
        }
        captionRow.addView(wifiCaption, LinearLayout.LayoutParams(dp(120), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(16)
        })
        box.addView(captionRow)

        box.addView(space(10))

        addressView = text("地址 -", 14f, false, Gravity.CENTER)
        box.addView(addressView)
        hotspotView = text("热点未开启", 12f, false, Gravity.CENTER)
        box.addView(hotspotView)
        bleView = text("蓝牙控制：未开启", 12f, false, Gravity.CENTER)
        box.addView(bleView)
        box.addView(space(18))

        box.addView(text("服务", 12f, true, Gravity.START).apply { setTextColor(0xFFA496BD.toInt()) })
        serviceSwitch = settingSwitch("相机服务运行", NodeState.running.value) { on ->
            if (on == NodeState.running.value) return@settingSwitch
            if (on) ensurePermissionsAndStart() else CameraServerService.stop(this@MainActivity)
        }
        box.addView(serviceSwitch)
        hotspotSwitch = settingSwitch("开启热点", NodeState.hotspotOn.value) { on ->
            if (on == NodeState.hotspotOn.value) return@settingSwitch
            CameraServerService.hotspot(this@MainActivity, on)
        }
        box.addView(hotspotSwitch)
        bootSwitch = settingSwitch("开机自动启动服务", prefs.bootStart()) { on -> prefs.setBootStart(on) }
        box.addView(bootSwitch)

        box.addView(space(14))
        box.addView(text("权限与工具", 12f, true, Gravity.START).apply { setTextColor(0xFFA496BD.toInt()) })
        box.addView(settingsButton("刷新配对码") {
            if (NodeState.running.value) {
                CameraServerService.refreshPin(this@MainActivity)
                toast("配对码已刷新，旧二维码需重新扫描")
            } else {
                toast("请先启动服务")
            }
        })
        box.addView(settingsButton("允许开机自启（悬浮窗权限）") { requestOverlayPermission() })
        box.addView(settingsButton("允许后台常驻（忽略电池优化）") { requestBatteryExemption() })
        box.addView(settingsButton("运动相机模式（开机直达取景器）") { requestKioskHome() })
        box.addView(settingsButton("退出运动相机模式（恢复系统桌面）") { exitKioskHome() })
        box.addView(space(10))
        errorView = text("", 12f, false, Gravity.CENTER).apply { setTextColor(0xFFE53935.toInt()) }
        box.addView(errorView)

        box.addView(text(
            "使用说明：\n1. 让手机连上本机热点，或两台设备连同一 Wi-Fi。\n2. 小程序扫上面的二维码即可绑定，网页端直接打开下面的网址（带 ?c= 自动登录）。\n3. 小程序只需配对一次，之后会自动重连。\n4. 相机被本应用独占，拍摄时不要再开系统相机。",
            12f,
            false,
            Gravity.START,
        ))
        backdrop.addView(
            scroll,
            FrameLayout.LayoutParams(dp(330), dp(195), Gravity.CENTER),
        )
        return backdrop
    }

    // ---------------------------------------------------------------- state

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { NodeState.running.collect { render() } }
                launch { NodeState.starting.collect { render() } }
                launch { NodeState.pin.collect { render() } }
                launch { NodeState.ip.collect { render() } }
                launch { NodeState.port.collect { render() } }
                launch { NodeState.ssid.collect { render() } }
                launch { NodeState.hotspotPassword.collect { render() } }
                launch { NodeState.hotspotOn.collect { render() } }
                launch { NodeState.ips.collect { render() } }
                launch { NodeState.qr.collect { render() } }
                launch { NodeState.qrWifi.collect { render() } }
                launch { NodeState.error.collect { render() } }
                launch { NodeState.bleOn.collect { render() } }
                launch { NodeState.bleError.collect { render() } }
                launch { NodeState.remoteCount.collect { render() } }
                launch {
                    NodeState.deviceRotation.collect { rot ->
                        if (rot >= 0) applyUiOrientation(rot, NodeState.deviceReliable.value)
                    }
                }
                launch {
                    NodeState.deviceReliable.collect { rel ->
                        val rot = NodeState.deviceRotation.value
                        if (rot >= 0) applyUiOrientation(rot, rel)
                    }
                }
                launch {
                    NodeState.lensMirrored.collect {
                        if (!innerParked && ::previewView.isInitialized) {
                            previewView.post { applyCoverPreviewRotation(previewView.width, previewView.height) }
                        }
                    }
                }
                launch {
                    NodeState.notice.collect { msg ->
                        // Only the real cover UI consumes notices; the parked inner
                        // duplicate would otherwise swallow them into an invisible window.
                        if (msg.isNotEmpty() && !innerParked) {
                            toast(msg)
                            NodeState.notice.value = ""
                        }
                    }
                }
                launch {
                    while (true) {
                        kotlinx.coroutines.delay(3000)
                        if (innerParked) continue
                        if (infoLayer.visibility == View.VISIBLE) render()
                        if (cameraLayer.visibility == View.VISIBLE) {
                            refreshBattery()
                        }
                        // Picks up `clk_ui_orient` pin changes without a restart and
                        // self-heals the pose after the pin is cleared (no-op otherwise:
                        // the rotation equals uiContentRotation and returns early).
                        applyUiOrientation(NodeState.deviceRotation.value, NodeState.deviceReliable.value)
                        // The ROM can move a live activity to the inner display without
                        // any lifecycle callback; park this copy so the cover stays real.
                        ensureCoverDisplay("watchdog")
                    }
                }
                launch {
                    // Zoom can change outside the UI (web/probe); StateFlows won't
                    // fire then, so poll the pills cheaply while the cover is up.
                    while (true) {
                        kotlinx.coroutines.delay(500)
                        if (cameraLayer.visibility == View.VISIBLE &&
                            NodeState.running.value && !NodeState.recording.value
                        ) {
                            runCatching { refreshZoomChips() }
                        }
                    }
                }
                launch { NodeState.recording.collect { render(); renderRecording() } }
                launch {
                    var wasSaving = false
                    NodeState.recordingSaving.collect { saving ->
                        // Loop recording rolls segment after segment; a caption every few
                        // seconds would be noise, so it opts out.
                        if (!NodeState.loopActive.value) {
                            if (saving) {
                                showShutterCaption("保存中")
                            } else if (wasSaving) {
                                showShutterCaption("已保存", 2000)
                            }
                        }
                        wasSaving = saving
                        render(); renderRecording()
                    }
                }
                launch {
                    NodeState.intervalActive.collect { active ->
                        if (::intervalBadge.isInitialized) {
                            intervalBadge.visibility = if (active) View.VISIBLE else View.GONE
                        }
                        if (active) captureMode = CaptureMode.TIMELAPSE
                        refreshModeStrip(); refreshShutterForMode()
                        if (active) refreshThumb()
                    }
                }
                launch {
                    NodeState.intervalCount.collect { n ->
                        if (::intervalBadge.isInitialized && NodeState.intervalActive.value) {
                            val sec = prefs.loadSettings().intervalSec.coerceAtLeast(2)
                            intervalBadge.text = "延时 ${sec}s · $n 张 · 点按停止"
                            refreshThumb()
                        }
                    }
                }
                launch {
                    NodeState.loopActive.collect { active ->
                        if (::loopBadge.isInitialized) {
                            loopBadge.visibility = if (active) View.VISIBLE else View.GONE
                            if (active) {
                                val sec = prefs.loadSettings().loopSec
                                loopBadge.text = "循环 ${sec}s · 已存 0 段 · 点按停止"
                            }
                        }
                        refreshShutterForMode()
                        renderRecording()
                        if (!active) refreshThumb()
                    }
                }
                launch {
                    NodeState.loopSegments.collect { n ->
                        if (::loopBadge.isInitialized && NodeState.loopActive.value) {
                            val sec = prefs.loadSettings().loopSec
                            loopBadge.text = "循环 ${sec}s · 已存 $n 段 · 点按停止"
                        }
                    }
                }
                // Web/BLE can flip overlays and settings without any local tap; poll the
                // persisted state cheaply so the cover screen never lies about them.
                launch {
                    while (true) {
                        kotlinx.coroutines.delay(1500)
                        if (!NodeState.running.value) continue
                        if (::gridView.isInitialized) {
                            gridView.visibility = if (prefs.gridOn()) View.VISIBLE else View.GONE
                        }
                        if (::levelView.isInitialized) {
                            val want = prefs.levelOn()
                            levelView.visibility = if (want) View.VISIBLE else View.GONE
                            if (want) startLevelSensor() else stopLevelSensor()
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            var lastAttached = false
            NodeState.running.collect { running ->
                if (running && !lastAttached) {
                    lastAttached = true
                    kotlinx.coroutines.delay(400)
                    attachPreview()
                    refreshThumb()
                }
                if (!running) lastAttached = false
            }
        }
    }

    private fun render() {
        val running = NodeState.running.value
        val saving = NodeState.recordingSaving.value
        ipView.text = when {
            saving -> "正在保存录像…"
            NodeState.recording.value -> "录制中"
            running -> "${NodeState.ip.value}:${NodeState.port.value}"
            NodeState.starting.value -> "正在启动…"
            else -> "服务未启动"
        }
        serviceIcon.tint = if (running) 0xFF34D07A.toInt() else 0xFF7E7391.toInt()
        refreshLink()
        if (running && !NodeState.recording.value) {
            runCatching { refreshZoomChips() }
        }
        addressView.text = "网页控制 http://${NodeState.ip.value}:${NodeState.port.value}/?c=${NodeState.pin.value}"
        val port = NodeState.port.value
        val others = NodeState.ips.value.filter { it != NodeState.ip.value }
        hotspotView.text = if (NodeState.hotspotOn.value) {
            val lines = ArrayList<String>()
            lines.add("热点 ${NodeState.ssid.value} · 密码 ${NodeState.hotspotPassword.value}")
            others.forEach { lines.add("热点内打开 http://$it:$port/") }
            lines.joinToString("\n")
        } else {
            "热点未开启（可与手机连同一 Wi-Fi）"
        }
        bleView.text = if (NodeState.bleOn.value) {
            if (NodeState.remoteCount.value > 0) {
                "蓝牙控制：已开启 · 遥控器已连接（${NodeState.remoteCount.value}）"
            } else {
                "蓝牙控制：已开启 · 等待遥控器连接"
            }
        } else {
            "蓝牙控制：未开启 " + NodeState.bleError.value
        }
        errorView.text = NodeState.error.value
        errorView.visibility = if (NodeState.error.value.isBlank()) View.GONE else View.VISIBLE
        serviceSwitch.isChecked = running
        serviceSwitch.isEnabled = !NodeState.starting.value
        hotspotSwitch.isChecked = NodeState.hotspotOn.value
        torchButton.visibility = if (CameraServerService.current?.hasFlash() == true) View.VISIBLE else View.GONE
        paintFlashButton(CameraServerService.current?.flashMode() ?: "OFF")
        renderRecording()

        setQr(qrPair, NodeState.qr.value, lastPairPayload) { lastPairPayload = it }
        val wifi = NodeState.qrWifi.value
        if (wifi.isBlank()) {
            qrWifi.visibility = View.GONE
            wifiCaption.visibility = View.GONE
        } else {
            qrWifi.visibility = View.VISIBLE
            wifiCaption.visibility = View.VISIBLE
            wifiCaption.text = "扫码连热点"
            setQr(qrWifi, wifi, lastWifiPayload) { lastWifiPayload = it }
        }
    }

    private fun setQr(view: ImageView, payload: String, last: String, remember: (String) -> Unit) {
        if (payload.isBlank() || payload == last) return
        val bitmap = QrCode.bitmap(payload, 480) ?: return
        view.setImageBitmap(bitmap)
        remember(payload)
    }

    private fun renderRecording() {
        val recording = NodeState.recording.value
        val saving = NodeState.recordingSaving.value

        // While looping, the segment counter is the honest readout: the REC clock would
        // reset every segment and read 00:00 most of the time.
        val looping = CameraServerService.current?.loopActive() == true
        recBadge.visibility = if (recording && !looping) View.VISIBLE else View.GONE
        // One unified shutter: its face follows recording state (also covers web/BLE-
        // started recordings, which flip NodeState.recording without a local tap).
        refreshShutterForMode()
        // Dim only while the clip is being finalized; taps are ignored in that window.
        // The label stays bright while it carries the 保存中 caption.
        shutter.alpha = if (saving) 0.45f else 1f
        shutterLabel.alpha = if (saving && shutterCaption == null) 0.45f else 1f

        if (recording) {
            if (!recTicking) {
                recTicking = true
                recStartedAt = android.os.SystemClock.elapsedRealtime()
                lifecycleScope.launch {
                    while (NodeState.recording.value) {
                        val sec = (android.os.SystemClock.elapsedRealtime() - recStartedAt) / 1000
                        val mm = (sec / 60).toString().padStart(2, '0')
                        val ss = (sec % 60).toString().padStart(2, '0')
                        recBadge.text = "● REC $mm:$ss"
                        kotlinx.coroutines.delay(500)
                    }
                    recTicking = false
                    recBadge.text = "● REC 00:00"
                }
            }
        } else {
            recBadge.text = "● REC 00:00"
        }
    }

    // ---------------------------------------------------------------- camera actions

    private fun currentDisplay(): android.view.Display? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display
        else @Suppress("DEPRECATION") windowManager.defaultDisplay

    /**
     * Preview transform for the cover panel. CameraX derives its preview transform from
     * `display.rotation`, and on display 1 that value is NOT stable: the superxflip_cover
     * rotate-watch flips it between `lock 0` while our (LANDSCAPE) activity is on top and
     * `lock 3` otherwise. Two different corrections are therefore needed:
     *
     * - rotation 0 (normal case, our activity on top — `wm user-rotation -d 1` = lock 0):
     *   CameraX already turns the sensor buffer to match logical display coordinates, and
     *   the whole view tree is drawn under `root.rotation = 180f`, which cancels the panel's
     *   physical 180° flip for BOTH the UI and the preview. What is left is per LENS
     *   (2027-01-02 evening, measured):
     *     · camera id 1 (multi-camera, 0.6x, everyday FHD lens): no mirror at all — the raw
     *       preview is already upright and correctly handed, so NO view transform.
     *     · camera id 0 (main lens, pinned by the 4K policy): the HAL streams it mirrored
     *       and CameraX's preview is a half turn off too; the combined correction is a
     *       vertical flip of the view (`scaleY = -1`), verified against a labelled bottle.
     *   NodeState.lensMirrored carries which case is active and re-triggers this function.
     * - rotation 270 (`quarterTurn`): lay the view out with swapped width/height so the
     *   FILL_CENTER crop is computed for the final portrait frame, then turn it -90° (plus
     *   the vertical flip only for the mirrored lens).
     *
     * Re-invoked from onConfigurationChanged as well, because a rotation lock change does not
     * always change the layer's layout bounds.
     */
    private fun applyCoverPreviewRotation(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val d = currentDisplay() ?: return
        val mirrored = NodeState.lensMirrored.value
        val quarterTurn = d.displayId != android.view.Display.DEFAULT_DISPLAY &&
            d.rotation == android.view.Surface.ROTATION_270
        val lp = previewView.layoutParams as? FrameLayout.LayoutParams ?: return
        if (!quarterTurn) {
            val wantSx = 1f
            val wantSy = if (mirrored) -1f else 1f
            if (lp.width != FrameLayout.LayoutParams.MATCH_PARENT ||
                lp.height != FrameLayout.LayoutParams.MATCH_PARENT ||
                lp.gravity != -1 ||
                previewView.rotation != 0f || previewView.scaleX != wantSx || previewView.scaleY != wantSy
            ) {
                lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                lp.gravity = -1   // back to default (no gravity) after a quarter-turn layout
                previewView.layoutParams = lp
                previewView.rotation = 0f
                previewView.scaleX = wantSx
                previewView.scaleY = wantSy
            }
            return
        }
        // Quarter turn: -90° layout, with the vertical flip only for a mirrored lens.
        val wantSy = if (mirrored) -1f else 1f
        if (lp.width == height && lp.height == width &&
            lp.gravity == Gravity.CENTER && previewView.rotation == -90f &&
            previewView.scaleX == 1f && previewView.scaleY == wantSy
        ) return
        lp.width = height
        lp.height = width
        lp.gravity = Gravity.CENTER
        previewView.layoutParams = lp
        previewView.rotation = -90f
        previewView.scaleX = 1f
        previewView.scaleY = wantSy
    }

    private fun attachPreview() {
        // The parked inner duplicate must never steal the preview surface.
        if (innerParked) return
        val service = CameraServerService.current ?: return
        if (previewAttached) return
        service.attachPreview(previewView.surfaceProvider)
        previewAttached = true
        // The service may still be binding use cases; re-attach once it settles so the
        // surface provider lands on a live Preview (cold-start race: running flips true
        // before observeState subscribes, so the StateFlow-driven attach never fires).
        previewView.postDelayed({
            if (previewAttached && NodeState.running.value) {
                CameraServerService.current?.attachPreview(previewView.surfaceProvider)
            }
        }, 900)
    }

    private fun capturePhoto() {
        if (capturing) return
        val service = CameraServerService.current
        if (service == null || !NodeState.running.value) {
            toast("服务还没起来")
            return
        }
        capturing = true
        // 保存中 shows up only when the shot actually takes a while (12 MP capture plus
        // the un-mirror re-encode can run past half a second); a fast shot goes straight
        // to 已保存.
        val slow = Runnable { if (capturing) showShutterCaption("保存中") }
        root.postDelayed(slow, 300)
        lifecycleScope.launch {
            val entry = withContext(Dispatchers.IO) { service.takePhoto() }
            root.removeCallbacks(slow)
            capturing = false
            if (entry != null) {
                showShutterCaption("已保存", 2000)
                refreshThumb()
            } else {
                val reason = NodeState.error.value.ifBlank { "录像中不能拍照，或相机忙" }
                showShutterCaption("保存失败", 2000)
                toast("拍照失败：$reason")
            }
        }
    }

    /**
     * Stop is acknowledged in the UI on the spot (badge off, button dimmed to "saving"),
     * then the service finalizes the clip in the background. Starting behaves the same way
     * so a double tap cannot fire two commands.
     */
    private fun toggleRecording() {
        val service = CameraServerService.current ?: run {
            toast("服务还没起来")
            return
        }
        if (NodeState.recordingSaving.value) return
        val stopping = NodeState.recording.value
        if (stopping) {
            NodeState.recording.value = false
        }
        lifecycleScope.launch {
            if (stopping) {
                // Stop explicitly: NodeState.recording was just cleared for instant
                // feedback, so a state-driven toggle would start a second clip.
                withContext(Dispatchers.IO) { service.stopRecording() }
                // The 已保存 caption is raised by the recordingSaving collector once the
                // clip is really finalized; no black toast any more.
                refreshThumb()
            } else if (withContext(Dispatchers.IO) { service.startRecording() }) {
                toast("开始录像")
            } else {
                toast("录像没启动起来")
            }
        }
    }


    // ---------------------------------------------------------------- flash picker

    /** Builds the modal container; rows are rebuilt on open to reflect the live mode. */
    private fun buildFlashSheet(layer: FrameLayout) {
        flashCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(UiToken.S3), dp(UiToken.S2), dp(UiToken.S3), dp(UiToken.S2))
            isClickable = true   // swallow touches so the picker never triggers focus
            background = GradientDrawable().apply {
                cornerRadius = dp(UiToken.S4).toFloat()
                setColor(0xF01A1D24.toInt())
                setStroke(dp(1), UiToken.HAIRLINE)
            }
        }
        flashBackdrop = FrameLayout(this).apply {
            setBackgroundColor(0xB3000000.toInt())
            isClickable = true   // tap anywhere outside the card dismisses
            setOnClickListener { hideFlashSheet() }
            elevation = dp(6).toFloat()
            addView(
                flashCard,
                FrameLayout.LayoutParams(dp(186), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
            )
            visibility = View.GONE
        }
        layer.addView(
            flashBackdrop,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun rebuildFlashCard() {
        val current = FlashMode.from(CameraServerService.current?.flashMode() ?: "OFF")
        flashCard.removeAllViews()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            text("闪光灯", 14f, true, Gravity.START),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(pill("返回相机") { hideFlashSheet() })
        flashCard.addView(header)
        flashCard.addView(space(UiToken.S2))
        val items = listOf(
            FlashMode.OFF to "不闪光",
            FlashMode.TORCH to "持续补光",
            FlashMode.ON to "拍照时闪光",
            FlashMode.AUTO to "暗光下闪光",
        )
        for (row in 0..1) {
            val grid = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (col in 0..1) {
                val (mode, hint) = items[row * 2 + col]
                val selected = mode == current
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    isClickable = true
                    setPadding(dp(UiToken.S1), dp(UiToken.S2), dp(UiToken.S1), dp(UiToken.S2))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(UiToken.S3).toFloat()
                        setColor(if (selected) UiToken.ACCENT else UiToken.SOLID)
                    }
                    setOnClickListener { selectFlashMode(mode) }
                }
                cell.addView(
                    GlyphView(this).apply {
                        kind = GlyphView.Kind.FLASH
                        flashMode = mode.key
                        tint = if (selected) UiToken.ON_ACCENT else UiToken.TEXT_HI
                    },
                    LinearLayout.LayoutParams(dp(16f).toInt(), dp(16f).toInt()).apply {
                        bottomMargin = dp(UiToken.S1)
                    },
                )
                cell.addView(text(
                    if (mode == FlashMode.ON) "强制亮" else mode.label,
                    9.5f, true, Gravity.CENTER,
                ).apply {
                    setTextColor(if (selected) UiToken.ON_ACCENT else UiToken.TEXT_HI)
                    includeFontPadding = false
                    setPadding(0, 0, 0, 0)
                    maxLines = 1
                })
                cell.addView(text(hint, 8f, false, Gravity.CENTER).apply {
                    setTextColor(if (selected) UiToken.ON_ACCENT else UiToken.TEXT_LO)
                    includeFontPadding = false
                    setPadding(0, 0, 0, 0)
                    maxLines = 1
                })
                grid.addView(cell, LinearLayout.LayoutParams(0, dp(56)).apply {
                    weight = 1f
                    if (col > 0) leftMargin = dp(UiToken.S2)
                })
            }
            flashCard.addView(grid, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { if (row > 0) topMargin = dp(UiToken.S2) })
        }
    }

    private fun toggleFlashSheet() {
        if (flashBackdrop.visibility == View.VISIBLE) {
            hideFlashSheet()
            return
        }
        val service = CameraServerService.current
        if (service == null || !service.hasFlash()) {
            toast("这台设备没有闪光灯")
            return
        }
        if (settingsBackdrop.visibility == View.VISIBLE) settingsBackdrop.visibility = View.GONE
        if (infoLayer.visibility == View.VISIBLE) showInfo(false)
        if (evPanel.visibility == View.VISIBLE) hideEvPanel()
        rebuildFlashCard()
        flashBackdrop.visibility = View.VISIBLE
        flashBackdrop.bringToFront()
        uiTrace("flash menu opened")
    }

    private fun hideFlashSheet() {
        if (flashBackdrop.visibility == View.VISIBLE) uiTrace("flash menu closed")
        flashBackdrop.visibility = View.GONE
    }

    private fun selectFlashMode(mode: FlashMode) {
        val service = CameraServerService.current
        hideFlashSheet()
        if (service == null || !service.hasFlash()) {
            toast("这台设备没有闪光灯")
            return
        }
        service.setFlashMode(mode.key)
        paintFlashButton(mode.key)
        toast("闪光灯：${mode.label}")
        uiTrace("flashMode -> ${mode.key} (menu)")
    }

    /** Repaints only the flash key's glyph mark and tint; its position/size/hitbox never change. */
    private fun paintFlashButton(modeKey: String) {
        if (!::torchGlyph.isInitialized || modeKey == paintedFlashMode) return
        paintedFlashMode = modeKey
        val mode = FlashMode.from(modeKey)
        torchGlyph.flashMode = mode.key
        when (mode) {
            FlashMode.OFF -> {
                torchGlyph.tint = Color.WHITE
                torchButton.background = ovalBg(UiToken.GLASS, 1, UiToken.HAIRLINE)
            }
            FlashMode.TORCH -> {
                torchGlyph.tint = UiToken.ACCENT
                torchButton.background = ovalBg(0x33FFC857, 1, UiToken.HAIRLINE)
            }
            FlashMode.ON -> {
                torchGlyph.tint = UiToken.ACCENT
                torchButton.background = ovalBg(0x1EFFC857, 1, UiToken.HAIRLINE)
            }
            FlashMode.AUTO -> {
                torchGlyph.tint = Color.WHITE
                torchButton.background = ovalBg(0x1EFFC857, 1, UiToken.ACCENT)
            }
        }
    }

    /**
     * Every shutter — the button on this screen, the web page or a BLE remote — bumps
     * [NodeState.photoTick]. Watching it keeps the preview honest: a remote shot still
     * looks like a shot happened here.
     */
    private fun watchPhotoTick() {
        lastPhotoTick = NodeState.photoTick.value
        lifecycleScope.launch {
            while (true) {
                kotlinx.coroutines.delay(120)
                val tick = NodeState.photoTick.value
                if (tick != lastPhotoTick) {
                    lastPhotoTick = tick
                    playShutterFx()
                }
            }
        }
    }

    private fun playShutterFx() {
        android.util.Log.i("rcam-ui", "shutter fx on tick ${NodeState.photoTick.value}")
        flashView.animate().cancel()
        flashView.alpha = 0.55f
        flashView.animate().alpha(0f).setDuration(400).start()

        shutter.animate().cancel()
        shutter.scaleX = 0.88f
        shutter.scaleY = 0.88f
        shutter.animate().scaleX(1f).scaleY(1f).setDuration(240)
            .setInterpolator(android.view.animation.OvershootInterpolator(2.5f)).start()
    }

    private fun refreshThumb() {
        lifecycleScope.launch {
            val entry = withContext(Dispatchers.IO) { CameraServerService.current?.lastMedia() } ?: return@launch
            val file = withContext(Dispatchers.IO) { CameraServerService.current?.mediaThumbOf(entry) }
            if (file != null && file.exists()) {
                val bitmap = android.graphics.BitmapFactory.decodeFile(file.absolutePath)
                if (bitmap != null) {
                    galleryThumb.setImageBitmap(android.graphics.Bitmap.createScaledBitmap(bitmap, 220, 220, true))
                }
            }
        }
    }

    /**
     * Opens the in-app gallery panel (grid, viewer, multi-select delete). Replaces the
     * old hop into the system gallery app, which left the kiosk viewfinder behind with
     * no clean way back. Other overlays are dismissed first so only one covers the
     * preview at a time.
     */
    private fun openGalleryApp() {
        if (settingsBackdrop.visibility == View.VISIBLE) settingsBackdrop.visibility = View.GONE
        if (infoLayer.visibility == View.VISIBLE) showInfo(false)
        if (evPanel.visibility == View.VISIBLE) hideEvPanel()
        galleryPanel.open()
    }

    // ---------------------------------------------------------------- helpers

    private fun showInfo(show: Boolean) {
        // Modal overlay: the viewfinder stays visible underneath (and keeps running);
        // tapping the dark backdrop or 返回相机 closes it.
        if (show) {
            hideFlashSheet()
            if (settingsBackdrop.visibility == View.VISIBLE) settingsBackdrop.visibility = View.GONE
        }
        infoLayer.visibility = if (show) View.VISIBLE else View.GONE
        if (show) (infoLayer as? FrameLayout)?.getChildAt(0)?.let { (it as? ScrollView)?.scrollTo(0, 0) }
    }

    private fun ensurePermissionsAndStart() {
        val wanted = ArrayList<String>()
        wanted.add(Manifest.permission.CAMERA)
        wanted.add(Manifest.permission.RECORD_AUDIO)
        // Reading the whole gallery is what makes the web album complete.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            wanted.add(Manifest.permission.READ_MEDIA_IMAGES)
            wanted.add(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            wanted.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS)
            wanted.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            wanted.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            wanted.add(Manifest.permission.BLUETOOTH_CONNECT)
            wanted.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            wanted.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        val missing = wanted.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startNode() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun startNode() {
        if (!hasPermission(Manifest.permission.CAMERA)) {
            toast("需要相机权限")
            return
        }
        CameraServerService.start(this)
        toast("正在启动服务…")
    }

    /**
     * Android 14+ 不允许后台启动相机前台服务，唯一对普通应用可用的豁免是
     * 「显示在其他应用上层」。给了它，开机后就能无人值守自动恢复。
     */
    /** World-readable epoch timestamp for the root kiosk watchdog's Settings grace window. */
    private fun writeSettingsOpenFlag(open: Boolean) {
        runCatching {
            val f = java.io.File(getExternalFilesDir(null), "sys_settings_open")
            f.writeText(if (open) (System.currentTimeMillis() / 1000L).toString() else "0")
            f.setReadable(true, false)
        }
    }

    /** Jump to the system Settings app on whichever display this activity lives on. */
    private fun openSystemSettings() {
        writeSettingsOpenFlag(true)
        val intent = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opts = android.app.ActivityOptions.makeBasic()
        @Suppress("DEPRECATION")
        opts.launchDisplayId = display?.displayId ?: 0
        runCatching { startActivity(intent, opts.toBundle()) }
            .onFailure { runCatching { startActivity(intent) }.onFailure {
                writeSettingsOpenFlag(false)
                toast("无法打开系统设置")
            } }
    }

    /**
     * Offer ourselves as the default HOME (kiosk). The system chooser is the
     * consent UI: picking "always" makes boot land in the viewfinder and the
     * HOME key return to it, while Settings stays reachable from this page.
     */
    /**
     * Kiosk control is delegated to a root watchdog (KernelSU module service.sh).
     * The app itself usually has NO su grant, so instead of running privileged
     * commands here we drop a world-readable request file; the watchdog polls it
     * and applies the HOME role / launcher-disable changes as root. This also
     * lets the watchdog continuously re-assert kiosk against vivo's launcher
     * re-grabbing the cover screen on every HOME key.
     */
    private fun writeKioskRequest(on: Boolean) {
        runCatching {
            val f = java.io.File("/data/local/tmp/rcam_kiosk_req")
            f.writeText(if (on) "on" else "off")
            f.setReadable(true, false)
            f.setWritable(true, false)
        }
    }

    private fun requestKioskHome() {
        prefs.setKioskOn(true)
        applyKioskChrome()
        writeKioskRequest(true)
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = packageManager.resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
        if (resolved?.activityInfo?.packageName == packageName) {
            toast("已是默认桌面：开机将直接进入取景器")
            return
        }
        toast("正在开启运动相机模式…（约 2 秒生效）")
    }

    private fun exitKioskHome() {
        prefs.setKioskOn(false)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        writeKioskRequest(false)
        toast("正在恢复系统桌面…（约 2 秒生效）")
    }

    private fun requestOverlayPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (Settings.canDrawOverlays(this)) {
            toast("已允许，重启后会自动恢复服务")
            return
        }
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"),
                ),
            )
        }.onFailure { toast("打不开权限页，请到系统设置里找「显示在其他应用上层」") }
    }

    private fun maybeAskBatteryExemption() {        if (prefs.askedBattery()) return
        prefs.markAskedBattery()
        if (isBatteryExempt()) return
        requestBatteryExemption()
    }

    private fun isBatteryExempt(): Boolean {
        val power = getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        return power.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestBatteryExemption() {
        if (isBatteryExempt()) {
            toast("已经在白名单里")
            return
        }
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:$packageName"))
        runCatching { startActivity(intent) }
            .onFailure { runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun qrTile(sizeDp: Int): ImageView = ImageView(this).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        setBackgroundColor(Color.WHITE)
        setPadding(dp(4), dp(4), dp(4), dp(4))
        adjustViewBounds = true
    }

    private fun text(value: String, sizeSp: Float, bold: Boolean, gravity: Int): TextView =
        TextView(this).apply {
            text = value
            // px from UiToken.sp (design size * SCALE * density): the cover display runs
            // font_scale 1.88 and camera chrome must keep its designed size regardless
            // of the system font setting; SCALE doubles it for the tiny cover panel.
            setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, sizeSp))
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            this.gravity = gravity
            setPadding(0, dp(4), 0, dp(4))
        }

    /** 设置页的开关行：整行可点，右侧是系统 Switch。 */
    private fun settingSwitch(label: String, checked: Boolean, onChanged: (Boolean) -> Unit): Switch =
        Switch(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, 15f))
            setTextColor(0xFFF2F0F5.toInt())
            isChecked = checked
            setPadding(0, dp(6), 0, dp(6))
            setOnCheckedChangeListener { _, value -> onChanged(value) }
        }

    /** 设置页的整宽按钮：48dp 高、圆角、带水波纹，比默认灰色 Button 更符合触屏观感。 */
    private fun settingsButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        // Was COMPLEX_UNIT_SP (the one place that leaked font_scale 1.88 into chrome);
        // now the same scaled-px path as every other label.
        setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, 15f))
        setTextColor(0xFFE9E1F7.toInt())
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(0xFF2A2140.toInt())
        }
        foreground = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x33FFFFFF),
            null,
            GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Color.WHITE) },
        )
        isClickable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(48),
        ).apply { topMargin = dp(8) }
    }

    private fun pill(label: String, onClick: () -> Unit): TextView = TextView(this).apply {        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, 13f))
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(0x66FFFFFF)
        }
        setOnClickListener { onClick() }
    }

    private fun ovalBg(color: Int, strokeWidth: Int = 0, strokeColor: Int = 0): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        if (strokeWidth > 0) setStroke(dp(strokeWidth), strokeColor)
    }

    /** Round ripple on top of the translucent circle, so taps feel like a real camera app. */
    private fun applyRipple(view: FrameLayout) {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        view.foreground = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x33FFFFFF),
            null,
            mask,
        )
    }

    private fun space(dpValue: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(dpValue))
    }

    /**
     * All chrome sizes are authored at the original design scale and doubled here
     * (UiToken.SCALE): the cover panel runs density 160, so unscaled dp text was
     * ~13px on a 682x422 screen — unreadable. Layout budgets were re-checked at 2x.
     */
    private fun dp(value: Int): Int = UiToken.dp(resources, value)

    private fun dp(value: Float): Float = UiToken.dp(resources, value)

    // ---------------------------------------------------------------- in-view notices
    //
    // Toast.makeText creates its OWN window outside the view tree, so it never
    // inherits root.rotation = 180f and showed up upside down against the UI.
    // Notices are drawn inside the rotated root instead: same orientation as
    // everything else, same 2x type scale, auto fade-out.

    private var noticeView: TextView? = null
    private var noticeHide: Runnable? = null

    private fun uiTrace(line: String) {
        // vivo swallows app Log.i on this ROM; append to the app's external dir instead.
        runCatching {
            java.io.File(getExternalFilesDir(null), "ui_trace.txt")
                .appendText("${System.currentTimeMillis()} $line\n")
        }
    }

    private fun toast(message: String) {
        if (!::root.isInitialized) { uiTrace("notice DROPPED (no root): $message"); return }
        uiTrace("notice requested: $message root=${Integer.toHexString(System.identityHashCode(root))} display=${display?.displayId}")
        noticeHide?.let { root.removeCallbacks(it) }
        val tv = noticeView ?: TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, 14f))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 2
            includeFontPadding = false
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xE61A1D24.toInt())   // near-solid deep gray: readable over any scene
                setStroke(dp(1), UiToken.HAIRLINE)
            }
            isClickable = false
            isFocusable = false
            elevation = dp(8).toFloat()       // draw above the settings sheet / badges
        }.also {
            noticeView = it
            // Bottom-center of the viewfinder, above the shutter band. Lives in the
            // rotated root, so it reads upright exactly like the rest of the UI.
            root.addView(it, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM,
            ).apply { bottomMargin = dp(80) })   // above the shutter column; mode strip now owns the bottom edge
        }
        tv.text = message
        tv.animate().cancel()
        tv.alpha = 0f
        tv.visibility = View.VISIBLE
        tv.animate().alpha(1f).setDuration(120).start()
        tv.post {
            uiTrace("notice attached: parent=${tv.parent != null} " +
                "size=${tv.width}x${tv.height} vis=${tv.visibility} alpha=${tv.alpha} " +
                "rootChildren=${(tv.parent as? android.view.ViewGroup)?.childCount}")
        }
        val hide = Runnable {
            tv.animate().alpha(0f).setDuration(220)
                .withEndAction { tv.visibility = View.GONE }.start()
        }
        noticeHide = hide
        root.postDelayed(hide, 2200)
    }
}


