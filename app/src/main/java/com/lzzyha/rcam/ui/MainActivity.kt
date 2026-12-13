package com.lzzyha.rcam.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.lzzyha.rcam.R
import com.lzzyha.rcam.node.NodeState
import com.lzzyha.rcam.service.CameraServerService
import kotlinx.coroutines.launch

/**
 * The only screen on the camera device: pairing QR, pairing code and service control.
 * The phone is meant to be used headless, so the screen is just a status board.
 */
class MainActivity : ComponentActivity() {

    private lateinit var statusView: TextView
    private lateinit var pinView: TextView
    private lateinit var addressView: TextView
    private lateinit var hotspotView: TextView
    private lateinit var bleView: TextView
    private lateinit var errorView: TextView
    private lateinit var qrView: ImageView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button

    private var lastQrPayload: String? = null

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val cameraGranted = result[Manifest.permission.CAMERA] ?: hasPermission(Manifest.permission.CAMERA)
        if (cameraGranted) {
            startNode()
        } else {
            toast("没有相机权限，服务无法工作")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildLayout())
        observeState()
    }

    /** The camera node is meant to be headless, so it boots itself whenever the page appears. */
    override fun onStart() {
        super.onStart()
        if (!NodeState.running.value && !NodeState.starting.value) {
            if (hasPermission(Manifest.permission.CAMERA)) CameraServerService.start(this) else ensurePermissionsAndStart()
        }
    }

    private fun buildLayout(): View {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        scroll.addView(root)

        root.addView(text(getString(R.string.app_name), 24f, true, Gravity.CENTER))
        root.addView(text("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}", 12f, false, Gravity.CENTER))
        root.addView(space(12))

        statusView = text("服务未启动", 15f, true, Gravity.CENTER)
        root.addView(statusView)
        root.addView(space(12))

        qrView = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.WHITE)
        }
        val qrParams = LinearLayout.LayoutParams(dp(240), dp(240)).apply { gravity = Gravity.CENTER_HORIZONTAL }
        root.addView(qrView, qrParams)
        root.addView(space(8))

        root.addView(text("配对码", 12f, false, Gravity.CENTER))
        pinView = text("------", 40f, true, Gravity.CENTER).apply {
            letterSpacing = 0.25f
            setTextIsSelectable(true)
        }
        root.addView(pinView)
        root.addView(space(8))

        addressView = text("地址 -", 14f, false, Gravity.CENTER)
        root.addView(addressView)
        hotspotView = text("热点未开启", 13f, false, Gravity.CENTER)
        root.addView(hotspotView)
        bleView = text("蓝牙控制：未开启", 13f, false, Gravity.CENTER)
        root.addView(bleView)
        root.addView(space(16))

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
        root.addView(row1)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val refresh = Button(this).apply {
            text = "刷新配对码"
            setOnClickListener {
                if (NodeState.running.value) CameraServerService.refreshPin(this@MainActivity)
                else toast("请先启动服务")
            }
        }
        val hotspot = Button(this).apply {
            text = "开/关热点"
            setOnClickListener {
                val enable = !NodeState.hotspotOn.value
                CameraServerService.hotspot(this@MainActivity, enable)
            }
        }
        row2.addView(refresh, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row2.addView(hotspot, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row2)

        root.addView(space(16))
        errorView = text("", 12f, false, Gravity.CENTER).apply { setTextColor(0xFFB3261E.toInt()) }
        root.addView(errorView)

        root.addView(text(
            "使用说明：\n1. 启动服务后，另一台手机连上本机热点（或同一 Wi-Fi）。\n2. 在 B 程序中扫码或输入地址与配对码。\n3. 保持本页在前台可让系统更稳定地保留相机后台。",
            12f,
            false,
            Gravity.START,
        ))
        return scroll
    }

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
                launch { NodeState.hotspotIp.collect { render() } }
                launch { NodeState.ips.collect { render() } }
                launch { NodeState.qr.collect { render() } }
                launch { NodeState.error.collect { render() } }
                launch { NodeState.bleOn.collect { render() } }
                launch { NodeState.bleError.collect { render() } }
            }
        }
    }

    private fun render() {
        val running = NodeState.running.value
        val starting = NodeState.starting.value
        statusView.text = when {
            running -> "服务运行中"
            starting -> "正在启动…"
            else -> "服务未启动"
        }
        statusView.setTextColor(if (running) 0xFF1B7B3A.toInt() else 0xFF6B6B6B.toInt())
        pinView.text = NodeState.pin.value
        addressView.text = "网页控制 http://${NodeState.ip.value}:${NodeState.port.value}/ui"
        val port = NodeState.port.value
        val primary = NodeState.ip.value
        addressView.text = "网页控制 http://$primary:$port/ui"
        val others = NodeState.ips.value.filter { it != primary }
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
        startButton.isEnabled = !running && !starting
        stopButton.isEnabled = running || starting

        val payload = NodeState.qr.value
        if (payload.isNotBlank() && payload != lastQrPayload) {
            lastQrPayload = payload
            qrView.setImageBitmap(QrCode.bitmap(payload, 720))
        }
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

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun text(value: String, sizeSp: Float, bold: Boolean, gravity: Int): TextView =
        TextView(this).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            this.gravity = gravity
            setPadding(0, dp(4), 0, dp(4))
        }

    private fun space(dpValue: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(dpValue))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}