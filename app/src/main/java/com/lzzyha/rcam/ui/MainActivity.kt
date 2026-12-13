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
import android.widget.Button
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
    private lateinit var shutter: TextView
    private lateinit var recordButton: TextView
    private lateinit var torchButton: TextView
    private lateinit var galleryThumb: ImageView

    private lateinit var pinView: TextView
    private lateinit var addressView: TextView
    private lateinit var hotspotView: TextView
    private lateinit var bleView: TextView
    private lateinit var errorView: TextView
    private lateinit var qrPair: ImageView
    private lateinit var qrWeb: ImageView
    private lateinit var qrWifi: ImageView
    private lateinit var wifiCaption: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var bootSwitch: Switch

    private val prefs by lazy { Prefs(this) }
    private var lastPairPayload = ""
    private var lastWebPayload = ""
    private var lastWifiPayload = ""
    private var capturing = false
    private var previewAttached = false
    private var recTicking = false
    private var recStartedAt = 0L

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val cameraGranted = result[Manifest.permission.CAMERA] ?: hasPermission(Manifest.permission.CAMERA)
            if (cameraGranted) startNode() else toast("没有相机权限，无法拍照")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildLayout())
        observeState()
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

        // top bar: status + torch + remote entry
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(10))
            setBackgroundColor(0x66100820)
        }
        statusView = text("正在启动…", 13f, true, Gravity.START).apply { setTextColor(Color.WHITE) }
        top.addView(statusView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        torchButton = pill("手电") { toggleTorch() }
        top.addView(torchButton)
        top.addView(pill("远程控制") { showInfo(true) })
        layer.addView(
            top,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP),
        )

        recBadge = text("● REC 00:00", 15f, true, Gravity.CENTER).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99C2185B.toInt())
            setPadding(dp(14), dp(6), dp(14), dp(6))
            visibility = View.GONE
        }
        val badgeParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply { topMargin = dp(58) }
        layer.addView(recBadge, badgeParams)

        // bottom bar: gallery | shutter | record | flip
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(22))
            setBackgroundColor(0xB3100820.toInt())
        }
        galleryThumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF241540.toInt())
            setOnClickListener { openLastMedia() }
        }
        bottom.addView(galleryThumb, LinearLayout.LayoutParams(dp(54), dp(54)))

        shutter = circleButton("拍照", 0xFF7A2BD6.toInt()) { capturePhoto() }
        val shutterParams = LinearLayout.LayoutParams(dp(76), dp(76)).apply { leftMargin = dp(16); rightMargin = dp(8) }
        bottom.addView(shutter, shutterParams)

        recordButton = circleButton("录像", 0xFF44106B.toInt()) { toggleRecording() }
        bottom.addView(recordButton, LinearLayout.LayoutParams(dp(62), dp(62)))

        val flip = pill("翻转") { switchLens() }
        val flipParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { leftMargin = dp(12) }
        bottom.addView(flip, flipParams)

        layer.addView(
            bottom,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
        )
        return layer
    }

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
        qrPair = qrTile(140)
        qrWeb = qrTile(140)
        row.addView(qrPair, LinearLayout.LayoutParams(dp(140), dp(140)).apply { rightMargin = dp(10) })
        row.addView(qrWeb, LinearLayout.LayoutParams(dp(140), dp(140)))
        box.addView(row)
        box.addView(text("左：小程序配对　右：Safari 网页控制", 12f, false, Gravity.CENTER))

        box.addView(space(8))
        qrWifi = qrTile(160).apply { visibility = View.GONE }
        val wifiParams = LinearLayout.LayoutParams(dp(160), dp(160)).apply { gravity = Gravity.CENTER_HORIZONTAL }
        box.addView(qrWifi, wifiParams)
        wifiCaption = text("", 12f, false, Gravity.CENTER).apply { visibility = View.GONE }
        box.addView(wifiCaption)

        box.addView(space(8))
        box.addView(text("配对码", 12f, false, Gravity.CENTER))
        pinView = text("------", 36f, true, Gravity.CENTER).apply {
            letterSpacing = 0.22f
            setTextIsSelectable(true)
        }
        box.addView(pinView)
        box.addView(space(6))

        addressView = text("地址 -", 14f, false, Gravity.CENTER)
        box.addView(addressView)
        hotspotView = text("热点未开启", 12f, false, Gravity.CENTER)
        box.addView(hotspotView)
        bleView = text("蓝牙控制：未开启", 12f, false, Gravity.CENTER)
        box.addView(bleView)
        box.addView(space(14))

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        startButton = Button(this).apply {
            text = "启动服务"
            setOnClickListener { ensurePermissionsAndStart() }
        }
        stopButton = Button(this).apply {
            text = "停止服务"
            setOnClickListener { CameraServerService.stop(this@MainActivity) }
        }
        row1.addView(startButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row1.addView(stopButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(row1)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(Button(this).apply {
            text = "刷新配对码"
            setOnClickListener {
                if (NodeState.running.value) {
                    CameraServerService.refreshPin(this@MainActivity)
                    toast("配对码已刷新，需要在手机上重新输入")
                } else {
                    toast("请先启动服务")
                }
            }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row2.addView(Button(this).apply {
            text = "开/关热点"
            setOnClickListener {
                CameraServerService.hotspot(this@MainActivity, !NodeState.hotspotOn.value)
            }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(row2)

        box.addView(space(10))
        bootSwitch = Switch(this).apply {
            text = "开机自动启动服务"
            isChecked = prefs.bootStart()
            setOnCheckedChangeListener { _, checked -> prefs.setBootStart(checked) }
        }
        box.addView(bootSwitch)

        box.addView(Button(this).apply {
            text = "允许后台常驻（忽略电池优化）"
            setOnClickListener { requestBatteryExemption() }
        })

        box.addView(space(8))
        errorView = text("", 12f, false, Gravity.CENTER).apply { setTextColor(0xFFE53935.toInt()) }
        box.addView(errorView)

        box.addView(text(
            "使用说明：\n1. 让手机连上本机热点，或两台设备连同一 Wi-Fi。\n2. iOS 用「相机」扫上面的 Wi-Fi 码可直接入网，再扫网页码打开控制页。\n3. 小程序只需配对一次，之后会自动记住。\n4. 相机被本应用独占，拍摄时不要再开系统相机。",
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
                launch { NodeState.qrWeb.collect { render() } }
                launch { NodeState.qrWifi.collect { render() } }
                launch { NodeState.error.collect { render() } }
                launch { NodeState.bleOn.collect { render() } }
                launch { NodeState.bleError.collect { render() } }
                launch { NodeState.recording.collect { renderRecording() } }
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
        statusView.text = when {
            running -> "服务运行中 · ${NodeState.ip.value}:${NodeState.port.value}"
            NodeState.starting.value -> "正在启动…"
            else -> "服务未启动"
        }
        pinView.text = NodeState.pin.value
        addressView.text = "网页控制 http://${NodeState.ip.value}:${NodeState.port.value}/ui"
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
            "蓝牙控制：已开启（小程序可搜索到本机）"
        } else {
            "蓝牙控制：未开启 " + NodeState.bleError.value
        }
        errorView.text = NodeState.error.value
        errorView.visibility = if (NodeState.error.value.isBlank()) View.GONE else View.VISIBLE
        startButton.isEnabled = !running && !NodeState.starting.value
        stopButton.isEnabled = running || NodeState.starting.value
        torchButton.visibility = if (CameraServerService.current?.hasFlash() == true) View.VISIBLE else View.GONE
        renderRecording()

        setQr(qrPair, NodeState.qr.value, lastPairPayload) { lastPairPayload = it }
        setQr(qrWeb, NodeState.qrWeb.value, lastWebPayload) { lastWebPayload = it }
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
        recBadge.visibility = if (recording) View.VISIBLE else View.GONE
        recordButton.text = if (recording) "停止" else "录像"
        recordButton.background = ovalBg(if (recording) 0xFFD81B60.toInt() else 0xFF44106B.toInt())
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
        shutter.alpha = 0.5f
        lifecycleScope.launch {
            val entry = withContext(Dispatchers.IO) { service.takePhoto() }
            capturing = false
            shutter.alpha = 1f
            if (entry != null) {
                toast("已保存 ${entry.name}")
                refreshThumb()
            } else {
                val reason = NodeState.error.value.ifBlank { "录像中不能拍照，或相机忙" }
                toast("拍照失败：$reason")
            }
        }
    }

    private fun toggleRecording() {
        val service = CameraServerService.current ?: run {
            toast("服务还没起来")
            return
        }
        lifecycleScope.launch {
            val started = withContext(Dispatchers.IO) { service.toggleRecording() }
            toast(if (started) "开始录像" else "录像已保存")
            if (!started) refreshThumb()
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
            val front = withContext(Dispatchers.IO) { service.switchLens() }
            toast(if (front) "已切到前置镜头" else "已切到后置镜头")
        }
    }

    private fun toggleTorch() {
        val service = CameraServerService.current ?: return
        val next = !service.isTorchOn()
        val ok = service.setTorch(next)
        torchButton.text = if (ok && next) "关手电" else "手电"
        if (!ok && next) toast("这台设备没有闪光灯")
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

    private fun openLastMedia() {
        lifecycleScope.launch {
            val entry: MediaEntry? = withContext(Dispatchers.IO) { CameraServerService.current?.lastMedia() }
            if (entry == null) {
                toast("还没有照片")
                return@launch
            }
            val file: File? = withContext(Dispatchers.IO) { CameraServerService.current?.mediaFileOf(entry) }
            if (file == null || !file.exists()) {
                toast("文件读不到")
                return@launch
            }
            val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, if (entry.type == "video") "video/*" else "image/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { startActivity(intent) }.onFailure { toast("没有能打开它的应用") }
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS)
            wanted.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            wanted.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            wanted.add(Manifest.permission.BLUETOOTH_CONNECT)
            wanted.add(Manifest.permission.BLUETOOTH_ADVERTISE)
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

    private fun maybeAskBatteryExemption() {
        if (prefs.askedBattery()) return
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

    private fun pill(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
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

    private fun circleButton(label: String, color: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        background = ovalBg(color)
        setOnClickListener { onClick() }
    }

    private fun ovalBg(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun space(dpValue: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(dpValue))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}