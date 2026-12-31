package com.lzzyha.rcam.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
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
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.lzzyha.rcam.R
import com.lzzyha.rcam.core.MediaEntry
import com.lzzyha.rcam.core.WebPresence
import com.lzzyha.rcam.node.GalleryPublisher
import com.lzzyha.rcam.node.NodeState
import com.lzzyha.rcam.node.Prefs
import com.lzzyha.rcam.service.CameraServerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Two screens in one activity:
 *  - viewfinder: what a normal camera app shows (shutter, record, lens swap, torch, gallery)
 *  - remote: pairing code plus the QR codes the phone scans (mini program / Safari / hotspot)
 */
class MainActivity : ComponentActivity() {

    private lateinit var root: FrameLayout
    private lateinit var cameraLayer: View
    private lateinit var infoLayer: View
    private lateinit var previewView: PreviewView

    private lateinit var statusView: TextView
    private lateinit var recBadge: TextView
    private lateinit var shutter: FrameLayout
    private lateinit var shutterGlyph: GlyphView
    private lateinit var recordButton: FrameLayout
    private lateinit var recordGlyph: GlyphView
    private lateinit var shutterLabel: TextView
    private lateinit var recordLabel: TextView
    private lateinit var torchButton: FrameLayout
    private lateinit var torchGlyph: GlyphView
    private lateinit var galleryThumb: ImageView
    private lateinit var flashView: View
    private var lastPhotoTick = 0
    private lateinit var zoomRow: LinearLayout

    private lateinit var addressView: TextView
    private lateinit var remoteChip: TextView
    private lateinit var webChip: TextView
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
    }

    override fun onStart() {
        super.onStart()
        if (!NodeState.running.value && !NodeState.starting.value) {
            if (hasPermission(Manifest.permission.CAMERA)) CameraServerService.start(this)
            else ensurePermissionsAndStart()
        } else {
            attachPreview()
        }
    }

    override fun onResume() {
        super.onResume()
        // 从后台回来、服务被系统回收后，不用手点按钮，直接补起
        if (!NodeState.running.value && !NodeState.starting.value && hasPermission(Manifest.permission.CAMERA)) {
            CameraServerService.start(this)
        } else if (NodeState.running.value) {
            attachPreview()
        }
        maybeAskGallery()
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
        // Landscape is locked to the cover panel's natural orientation (display rotation 0),
        // which sits 180° away from how the folded phone is held: turn the whole tree upside
        // down so text, buttons and the preview all appear upright to the person looking at it.
        root.rotation = 180f
        return root
    }

    private fun buildCameraLayer(): View {
        val layer = FrameLayout(this)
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

        // top bar: status + torch + remote entry
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(16), dp(16), dp(12))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xB3000000.toInt(), 0x00000000),
            )
        }
        statusView = text("正在启动…", 13f, true, Gravity.START).apply { setTextColor(Color.WHITE) }
        // Two separate chips instead of one bare line: over a bright scene the plain
        // text disappeared, and a packed pill also reads as a single status.
        remoteChip = linkChip()
        webChip = linkChip()
        val linkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(remoteChip)
            addView(webChip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(6) })
        }
        val statusColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            addView(linkRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) })
        }
        top.addView(statusColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        torchGlyph = GlyphView(this).apply { kind = GlyphView.Kind.FLASH; tint = Color.WHITE }
        torchButton = FrameLayout(this).apply {
            background = ovalBg(0x1FFFFFFF)
            setOnClickListener { toggleTorch() }
            applyRipple(this)
            isClickable = true
        }
        torchButton.addView(torchGlyph, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        val torchParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(10) }
        top.addView(torchButton, torchParams)

        val remoteGlyph = GlyphView(this).apply { kind = GlyphView.Kind.GEAR; tint = Color.WHITE }
        val remoteButton = FrameLayout(this).apply {
            background = ovalBg(0x1FFFFFFF)
            setOnClickListener { showInfo(true) }
            isClickable = true
            applyRipple(this)
        }
        remoteButton.addView(remoteGlyph, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        top.addView(remoteButton, LinearLayout.LayoutParams(dp(44), dp(44)))
        layer.addView(
            top,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP),
        )

        recBadge = text("● REC 00:00", 15f, true, Gravity.CENTER).apply {
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0x99C2185B.toInt())
            }
            setPadding(dp(16), dp(6), dp(16), dp(6))
            visibility = View.GONE
        }
        val badgeParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply { topMargin = dp(22) }
        layer.addView(recBadge, badgeParams)

        // Landscape layout for the 682x422 cover panel: shutter + record live in a vertical
        // column on the right edge (like a handheld camera's thumb controls), while the gallery,
        // lens swap and zoom strip sit bottom-left over the viewfinder.
        val leftPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(28), dp(16))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xE6100820.toInt(), 0x00000000),
            )
        }
        zoomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
            visibility = View.GONE
        }
        leftPanel.addView(zoomRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) })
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
            setOnLongClickListener { openLastMedia(); true }
        }
        thumbStack.addView(sheet(0x33241A45), FrameLayout.LayoutParams(dp(52), dp(52)).apply {
            leftMargin = dp(9); topMargin = dp(7)
        })
        thumbStack.addView(sheet(0x55241A45), FrameLayout.LayoutParams(dp(52), dp(52)).apply {
            leftMargin = dp(5); topMargin = dp(4)
        })
        thumbStack.addView(galleryThumb, FrameLayout.LayoutParams(dp(52), dp(52)))
        val flipGlyph = GlyphView(this).apply { kind = GlyphView.Kind.FLIP; tint = Color.WHITE }
        val flipButton = FrameLayout(this).apply {
            background = ovalBg(0x1FFFFFFF)
            setOnClickListener { switchLens() }
            isClickable = true
            applyRipple(this)
        }
        flipButton.addView(flipGlyph, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))

        val leftRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        leftRow.addView(thumbStack, LinearLayout.LayoutParams(dp(66), dp(64)))
        leftRow.addView(flipButton, LinearLayout.LayoutParams(dp(46), dp(46)).apply { leftMargin = dp(14) })
        leftPanel.addView(leftRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        layer.addView(
            leftPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START,
            ),
        )

        fun label(text: String): TextView = text(text, 12f, false, Gravity.CENTER).apply {
            setTextColor(0xF2FFFFFF.toInt())
            letterSpacing = 0.1f
            setShadowLayer(6f, 0f, 1f, 0x99000000.toInt())
        }

        shutterGlyph = GlyphView(this).apply { kind = GlyphView.Kind.SHUTTER; tint = Color.WHITE }
        shutter = FrameLayout(this).apply {
            background = ovalBg(0x14FFFFFF)
            setOnClickListener { capturePhoto() }
            isClickable = true
            applyRipple(this)
        }
        shutter.addView(shutterGlyph, FrameLayout.LayoutParams(dp(68), dp(68), Gravity.CENTER))
        shutterLabel = label("拍照")
        val shutterColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(shutter, LinearLayout.LayoutParams(dp(88), dp(88)))
            addView(shutterLabel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(9) })
        }

        recordGlyph = GlyphView(this).apply { kind = GlyphView.Kind.RECORD; tint = 0xFFFF4D6D.toInt() }
        recordButton = FrameLayout(this).apply {
            background = ovalBg(0x1FFFFFFF, 1, 0x66FFFFFF)
            setOnClickListener { toggleRecording() }
            isClickable = true
            applyRipple(this)
        }
        recordButton.addView(recordGlyph, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
        recordLabel = label("录像")
        val recordColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(recordButton, LinearLayout.LayoutParams(dp(88), dp(88)))
            addView(recordLabel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(9) })
        }

        // Right edge: shutter on top, record below, each with its caption.
        val rightPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(26), dp(12), dp(18), dp(12))
            background = GradientDrawable(
                GradientDrawable.Orientation.RIGHT_LEFT,
                intArrayOf(0xE6100820.toInt(), 0x00000000),
            )
            addView(shutterColumn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            addView(recordColumn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) })
        }
        layer.addView(
            rightPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL,
            ),
        )
        return layer
    }

    /** A small translucent pill behind one status line, so it stays readable on any scene. */
    private fun linkChip(): TextView = TextView(this).apply {
        textSize = 11f
        setTextColor(0xF2FFFFFF.toInt())
        includeFontPadding = false
        background = GradientDrawable().apply {
            cornerRadius = dp(7).toFloat()
            setColor(0x73000000)
            setStroke(dp(1), 0x30FFFFFF)
        }
        setPadding(dp(8), dp(3), dp(8), dp(3))
    }

    /** 预览页的两枚状态胶囊：「遥控器：● 已连接」「网页端：● 已连接」。 */
    private fun refreshLink() {
        fillChip(remoteChip, "遥控器", NodeState.remoteCount.value > 0)
        fillChip(webChip, "网页端", WebPresence.active())
    }

    private fun fillChip(chip: TextView, label: String, on: Boolean) {
        val sb = android.text.SpannableStringBuilder()
        sb.append(label).append("：")
        val start = sb.length
        sb.append("● ")
        sb.setSpan(
            android.text.style.ForegroundColorSpan(if (on) 0xFF34D07A.toInt() else 0xFF7E7391.toInt()),
            start, start + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        sb.append(if (on) "已连接" else "未连接")
        chip.text = sb
    }

    /** Rebuilds the 1x/3x/5x pills from the camera's usable zoom range (below 1x is black on this unit). */
    private fun refreshZoomChips() {
        val service = CameraServerService.current ?: return
        val range = service.zoomRange() ?: return
        val (min, max) = range
        val targets = ArrayList<Float>()
        // Only add a sub-1x step if the camera really offers one below 1x (not the case here).
        if (min < 0.95f) targets.add(kotlin.math.round(min * 10f) / 10f)
        targets.add(1f)
        if (max >= 2.9f) targets.add(3f)
        if (max >= 4.9f) targets.add(5f)
        zoomRow.removeAllViews()
        zoomRow.visibility = if (targets.size <= 1) View.GONE else View.VISIBLE
        if (targets.size <= 1) return
        val current = service.zoomRatio()
        for (value in targets) {
            val selected = kotlin.math.abs(current - value) < 0.15f
            val chip = text(formatZoom(value), 12f, true, Gravity.CENTER).apply {
                setTextColor(if (selected) 0xFF141021.toInt() else Color.WHITE)
                background = ovalBg(if (selected) 0xFFFFFFFF.toInt() else 0x33FFFFFF, 0, 0)
                setPadding(dp(13), dp(6), dp(13), dp(6))
                isClickable = true
                setOnClickListener {
                    CameraServerService.current?.setZoom(value)
                    postDelayed({ refreshZoomChips() }, 120)
                }
            }
            zoomRow.addView(chip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(4); rightMargin = dp(4) })
        }
    }

    private fun formatZoom(value: Float): String =
        if (value == value.toInt().toFloat()) "${value.toInt()}x" else String.format(java.util.Locale.US, "%.1fx", value)

    private fun buildInfoLayer(): View {
        val scroll = ScrollView(this)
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
        header.addView(pill("返回相机") { showInfo(false) })
        box.addView(header)
        box.addView(text("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}", 12f, false, Gravity.START))
        box.addView(space(10))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        qrPair = qrTile(160)
        row.addView(qrPair, LinearLayout.LayoutParams(dp(160), dp(160)))
        box.addView(row)
        box.addView(text("扫这个二维码绑定小程序（CLK相机）", 12f, false, Gravity.CENTER))

        box.addView(space(8))
        qrWifi = qrTile(160).apply { visibility = View.GONE }
        val wifiParams = LinearLayout.LayoutParams(dp(160), dp(160)).apply { gravity = Gravity.CENTER_HORIZONTAL }
        box.addView(qrWifi, wifiParams)
        wifiCaption = text("", 12f, false, Gravity.CENTER).apply { visibility = View.GONE }
        box.addView(wifiCaption)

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
        box.addView(space(10))
        errorView = text("", 12f, false, Gravity.CENTER).apply { setTextColor(0xFFE53935.toInt()) }
        box.addView(errorView)

        box.addView(text(
            "使用说明：\n1. 让手机连上本机热点，或两台设备连同一 Wi-Fi。\n2. 小程序扫上面的二维码即可绑定，网页端直接打开下面的网址（带 ?c= 自动登录）。\n3. 小程序只需配对一次，之后会自动重连。\n4. 相机被本应用独占，拍摄时不要再开系统相机。",
            12f,
            false,
            Gravity.START,
        ))
        return scroll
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
                    while (true) {
                        kotlinx.coroutines.delay(3000)
                        if (infoLayer.visibility == View.VISIBLE) render()
                    }
                }
                launch { NodeState.recording.collect { render(); renderRecording() } }
                launch { NodeState.recordingSaving.collect { render(); renderRecording() } }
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
        statusView.text = when {
            saving -> "正在保存录像…"
            NodeState.recording.value -> "录制中"
            running -> "服务运行中 · ${NodeState.ip.value}:${NodeState.port.value}"
            NodeState.starting.value -> "正在启动…"
            else -> "服务未启动"
        }
        refreshLink()
        if (running && !NodeState.recording.value && zoomRow.childCount == 0) {
            previewView.postDelayed({ runCatching { refreshZoomChips() } }, 400)
        }
        addressView.text = "网页控制 http://${NodeState.ip.value}:${NodeState.port.value}/ui?c=${NodeState.pin.value}"
        val port = NodeState.port.value
        val others = NodeState.ips.value.filter { it != NodeState.ip.value }
        hotspotView.text = if (NodeState.hotspotOn.value) {
            val lines = ArrayList<String>()
            lines.add("热点 ${NodeState.ssid.value} · 密码 ${NodeState.hotspotPassword.value}")
            others.forEach { lines.add("热点内打开 http://$it:$port/ui") }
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
        renderRecording()

        setQr(qrPair, NodeState.qr.value, lastPairPayload) { lastPairPayload = it }
        val wifi = NodeState.qrWifi.value
        if (wifi.isBlank()) {
            qrWifi.visibility = View.GONE
            wifiCaption.visibility = View.GONE
        } else {
            qrWifi.visibility = View.VISIBLE
            wifiCaption.visibility = View.VISIBLE
            wifiCaption.text = "iOS 相机扫这个直接连热点 ${NodeState.ssid.value}"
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

        recBadge.visibility = if (recording) View.VISIBLE else View.GONE
        recordGlyph.kind = if (recording) GlyphView.Kind.STOP else GlyphView.Kind.RECORD
        recordGlyph.tint = if (recording) Color.WHITE else 0xFFFF4D6D.toInt()
        recordButton.background = ovalBg(if (recording) 0xFFE5243F.toInt() else 0x1FFFFFFF, if (recording) 0 else 1, 0x66FFFFFF)
        recordLabel.text = if (recording) "停止" else "录像"
        // Dim only while the clip is being finalized; taps are ignored in that window.
        recordButton.alpha = if (saving) 0.45f else 1f
        shutter.alpha = if (saving) 0.45f else 1f
        shutterLabel.alpha = if (saving) 0.45f else 1f
        recordLabel.alpha = if (saving) 0.45f else 1f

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
     * CameraX computes its preview transform from `display.rotation`. On the vivo X Flip cover
     * panel that rotation (3, locked by SuperXflip) does not describe the panel's mounting, so
     * the viewfinder ends up rotated 90° clockwise against the UI text and against the saved
     * photo. Counter-rotate the whole PreviewView: lay it out with swapped width/height (so the
     * FILL_CENTER crop is computed for the final portrait frame instead of a wrong one) and turn
     * it -90°. The default display is left untouched.
     */
    private fun applyCoverPreviewRotation(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val d = currentDisplay() ?: return
        val quarterTurn = d.displayId != android.view.Display.DEFAULT_DISPLAY &&
            d.rotation == android.view.Surface.ROTATION_270
        val lp = previewView.layoutParams as? FrameLayout.LayoutParams ?: return
        if (!quarterTurn) {
            if (lp.width != FrameLayout.LayoutParams.MATCH_PARENT ||
                lp.height != FrameLayout.LayoutParams.MATCH_PARENT || previewView.rotation != 0f
            ) {
                lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                previewView.layoutParams = lp
                previewView.rotation = 0f
            }
            return
        }
        if (lp.width == height && lp.height == width &&
            lp.gravity == Gravity.CENTER && previewView.rotation == -90f
        ) return
        lp.width = height
        lp.height = width
        lp.gravity = Gravity.CENTER
        previewView.layoutParams = lp
        previewView.rotation = -90f
    }

    private fun attachPreview() {
        val service = CameraServerService.current ?: return
        if (previewAttached) return
        service.attachPreview(previewView.surfaceProvider)
        previewAttached = true
    }

    private fun capturePhoto() {
        if (capturing) return
        val service = CameraServerService.current
        if (service == null || !NodeState.running.value) {
            toast("服务还没起来")
            return
        }
        capturing = true
        lifecycleScope.launch {
            val entry = withContext(Dispatchers.IO) { service.takePhoto() }
            capturing = false
            if (entry != null) {
                toast("已保存 ${entry.name}")
                refreshThumb()
            } else {
                val reason = NodeState.error.value.ifBlank { "录像中不能拍照，或相机忙" }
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
            val started = withContext(Dispatchers.IO) { service.toggleRecording() }
            if (stopping) {
                refreshThumb()
                toast("录像已保存")
            } else if (started) {
                toast("开始录像")
            } else {
                toast("录像没启动起来")
            }
        }
    }


    private fun switchLens() {
        val service = CameraServerService.current ?: return
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) { service.lensCount() }
            if (count < 2) {
                toast("本机只有一个摄像头")
                return@launch
            }
            val label = withContext(Dispatchers.IO) { service.switchLens() }
            toast(if (label.isEmpty()) "已切换镜头" else label)
        }
    }

    private fun toggleTorch() {
        val service = CameraServerService.current ?: return
        val next = !service.isTorchOn()
        val ok = service.setTorch(next)
        val on = ok && next
        torchGlyph.tint = if (on) 0xFFFFC857.toInt() else Color.WHITE
        torchButton.background = ovalBg(if (on) 0x33FFC857 else 0x1FFFFFFF)
        if (!ok && next) toast("这台设备没有闪光灯")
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

        // A short "拍照中" is more legible than a bare flash when you're across the room.
        shutterLabel.text = "已拍照"
        lifecycleScope.launch {
            kotlinx.coroutines.delay(1200)
            shutterLabel.text = "拍照"
        }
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

    /** Package of the system gallery app, or null when the device has none. */
    private fun galleryPackage(): String? = runCatching {
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY)
            .resolveActivity(packageManager)?.packageName
    }.getOrNull()

    /** Opens the phone's own gallery app (album list), not a single-item viewer. */
    private fun openGalleryApp() {
        val gallery = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY)
        val browse = Intent(Intent.ACTION_VIEW).apply {
            type = "image/*"
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val target = when {
            gallery.resolveActivity(packageManager) != null -> gallery
            browse.resolveActivity(packageManager) != null -> browse
            else -> null
        }
        if (target == null) {
            // No gallery app at all: at least show the newest shot in a viewer.
            lifecycleScope.launch {
                val entry = withContext(Dispatchers.IO) { CameraServerService.current?.lastMedia() }
                if (entry != null) openLastMedia() else toast("这台设备没有图库应用")
            }
            return
        }
        runCatching { startActivity(target) }.onFailure { toast("打不开图库") }
    }

    private fun openLastMedia() {
        lifecycleScope.launch {
            val entry: MediaEntry? = withContext(Dispatchers.IO) { CameraServerService.current?.lastMedia() }
            if (entry == null) {
                openGalleryApp()
                return@launch
            }
            val file: File? = withContext(Dispatchers.IO) { CameraServerService.current?.mediaFileOf(entry) }
            if (file == null || !file.exists()) {
                toast("文件读不到")
                return@launch
            }
            // Prefer the MediaStore copy: handing its uri to ACTION_VIEW opens the
            // system gallery (相册) on that shot instead of a one-off viewer.
            val published = withContext(Dispatchers.IO) { GalleryPublisher.find(this@MainActivity, entry.name) }
            val uri = published
                ?: FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, if (entry.type == "video") "video/*" else "image/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            // Pin it to the gallery app so we don't get a "open with" chooser.
            val pkg = galleryPackage()
            val direct = if (pkg != null) Intent(intent).setPackage(pkg) else null
            val target = if (direct != null && direct.resolveActivity(packageManager) != null) direct else intent
            runCatching { startActivity(target) }.onFailure { toast("没有能打开它的应用") }
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun showInfo(show: Boolean) {
        infoLayer.visibility = if (show) View.VISIBLE else View.GONE
        cameraLayer.visibility = if (show) View.GONE else View.VISIBLE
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            this.gravity = gravity
            setPadding(0, dp(4), 0, dp(4))
        }

    /** 设置页的开关行：整行可点，右侧是系统 Switch。 */
    private fun settingSwitch(label: String, checked: Boolean, onChanged: (Boolean) -> Unit): Switch =
        Switch(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(0xFFF2F0F5.toInt())
            isChecked = checked
            setPadding(0, dp(6), 0, dp(6))
            setOnCheckedChangeListener { _, value -> onChanged(value) }
        }

    /** 设置页的整宽按钮：48dp 高、圆角、带水波纹，比默认灰色 Button 更符合触屏观感。 */
    private fun settingsButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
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
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}


