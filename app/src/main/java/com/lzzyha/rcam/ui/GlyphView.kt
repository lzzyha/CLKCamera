package com.lzzyha.rcam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/**
 * Vector-free icon painter for the camera UI, so shutter / record / lens / torch read as
 * icons instead of Chinese labels and stay pixel-crisp at any size.
 */
class GlyphView(context: Context) : View(context) {

    enum class Kind { SHUTTER, RECORD, STOP, FLIP, FLASH, REMOTE, GEAR, POWER, BT, WEB, BATTERY }

    /** 0..1 charge for Kind.BATTERY; anything outside means "unknown" (outline only). */
    var level: Float = -1f
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** Charging flag for Kind.BATTERY: empty segments light up in a looping wave. */
    var charging: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                if (value) startChargeAnim() else stopChargeAnim()
                invalidate()
            }
        }

    private var chargeStart = 0L
    private val chargeTick = object : Runnable {
        override fun run() {
            invalidate()
            postDelayed(this, 450)
        }
    }

    private fun startChargeAnim() {
        removeCallbacks(chargeTick)
        chargeStart = android.os.SystemClock.uptimeMillis()
        if (isAttachedToWindow) postDelayed(chargeTick, 450)
    }

    private fun stopChargeAnim() {
        removeCallbacks(chargeTick)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (charging && kind == Kind.BATTERY) startChargeAnim()
    }

    override fun onDetachedFromWindow() {
        stopChargeAnim()
        super.onDetachedFromWindow()
    }

    var kind: Kind = Kind.SHUTTER
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** Flash key variant (OFF / TORCH / ON / AUTO); adds a corner mark to Kind.FLASH. */
    var flashMode: String = "OFF"
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var tint: Int = Color.WHITE
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()
    private val rect = RectF()

    // Scaled with the rest of the chrome (UiToken.SCALE) so strokes stay in
    // proportion when the icons double in size.
    private fun dp(value: Float): Float = UiToken.dp(resources, value)

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val r = size / 2f
        ring.color = tint
        solid.color = tint

        when (kind) {
            Kind.SHUTTER -> {
                ring.strokeWidth = dp(2.6f)
                canvas.drawCircle(cx, cy, r * 0.90f, ring)
                canvas.drawCircle(cx, cy, r * 0.62f, solid)
            }

            Kind.RECORD -> canvas.drawCircle(cx, cy, r * 0.44f, solid)

            Kind.STOP -> {
                val side = r * 0.96f
                rect.set(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f)
                canvas.drawRoundRect(rect, side * 0.26f, side * 0.26f, solid)
            }

            Kind.FLIP -> {
                arcWithHead(canvas, cx, cy, r * 0.74f, 200f, 108f)
                arcWithHead(canvas, cx, cy, r * 0.74f, 20f, 108f)
            }

            Kind.FLASH -> drawBolt(canvas, cx, cy, r, flashMode)

            Kind.REMOTE -> drawRemote(canvas, cx, cy, r)

            Kind.GEAR -> drawGear(canvas, cx, cy, r)

            Kind.POWER -> drawPower(canvas, cx, cy, r)

            Kind.BT -> drawBt(canvas, cx, cy, r)

            Kind.WEB -> drawWeb(canvas, cx, cy, r)

            Kind.BATTERY -> drawBattery(canvas, cx, cy, r)
        }
    }


    /**
     * Horizontal cell: outline + terminal nub + four discrete segments (user found
     * the continuous bar hard to read). Filled segments = ceil(level * 4). While
     * charging, the empty segments light up one by one in a looping wave — the
     * classic "filling up" animation, no bolt needed.
     */
    private fun drawBattery(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        ring.strokeWidth = r * 0.15f
        val bw = r * 1.72f   // body width (wider than before to fit 4 segments)
        val bh = r * 0.92f   // body height
        val left = cx - bw / 2f - r * 0.12f
        rect.set(left, cy - bh / 2f, left + bw, cy + bh / 2f)
        canvas.drawRoundRect(rect, r * 0.16f, r * 0.16f, ring)
        // terminal nub on the right
        rect.set(left + bw + r * 0.06f, cy - bh * 0.22f, left + bw + r * 0.24f, cy + bh * 0.22f)
        canvas.drawRoundRect(rect, r * 0.06f, r * 0.06f, solid)

        val pad = r * 0.20f
        val innerL = left + pad
        val innerT = cy - bh / 2f + pad
        val innerB = cy + bh / 2f - pad
        val gap = r * 0.10f
        val segW = (bw - pad * 2f - gap * 3f) / 4f

        val lv = level
        if (lv !in 0f..1f) return   // unknown: outline only
        val filled = kotlin.math.ceil(lv * 4f).toInt().coerceIn(0, 4)
        // Charging wave: empty segments light up sequentially, then the wave resets.
        val empty = 4 - filled
        val extra = if (charging && empty > 0) {
            val elapsed = android.os.SystemClock.uptimeMillis() - chargeStart
            ((elapsed / 450L) % (empty + 1L)).toInt()
        } else 0
        for (i in 0 until 4) {
            if (i >= filled + extra) break
            val x = innerL + i * (segW + gap)
            rect.set(x, innerT, x + segW, innerB)
            canvas.drawRoundRect(rect, r * 0.06f, r * 0.06f, solid)
        }
    }

    /** Power symbol: open ring with a vertical stem — the service on/off lamp. */
    private fun drawPower(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        ring.strokeWidth = r * 0.20f
        rect.set(cx - r * 0.72f, cy - r * 0.72f, cx + r * 0.72f, cy + r * 0.72f)
        canvas.drawArc(rect, -50f, 280f, false, ring)
        canvas.drawLine(cx, cy - r * 0.92f, cx, cy - r * 0.08f, ring)
    }

    /** Bluetooth rune: spine + two chevrons, the remote-link lamp. */
    private fun drawBt(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        ring.strokeWidth = r * 0.18f
        val top = cy - r * 0.88f
        val bot = cy + r * 0.88f
        val mid = cy
        val w = r * 0.52f
        canvas.drawLine(cx, top, cx, bot, ring)
        canvas.drawLine(cx, top, cx + w, mid - r * 0.44f, ring)
        canvas.drawLine(cx + w, mid - r * 0.44f, cx - w, mid + r * 0.44f, ring)
        canvas.drawLine(cx, bot, cx + w, mid + r * 0.44f, ring)
        canvas.drawLine(cx + w, mid + r * 0.44f, cx - w, mid - r * 0.44f, ring)
    }

    /** Globe: circle + meridian ellipse + equator — the web-console lamp. */
    private fun drawWeb(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        ring.strokeWidth = r * 0.16f
        val rad = r * 0.82f
        canvas.drawCircle(cx, cy, rad, ring)
        rect.set(cx - rad * 0.45f, cy - rad, cx + rad * 0.45f, cy + rad)
        canvas.drawOval(rect, ring)
        canvas.drawLine(cx - rad, cy, cx + rad, cy, ring)
    }

    /** Android-style settings gear: teeth around a thick ring with a hollow centre. */
    private fun drawGear(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        val outer = r * 0.56f
        val toothW = r * 0.34f
        val toothH = r * 0.40f
        solid.color = tint
        for (i in 0 until 8) {
            canvas.save()
            canvas.rotate((i * 45).toFloat(), cx, cy)
            rect.set(cx - toothW / 2f, cy - outer - toothH * 0.42f, cx + toothW / 2f, cy - outer + toothH * 0.52f)
            canvas.drawRoundRect(rect, toothW * 0.18f, toothW * 0.18f, solid)
            canvas.restore()
        }
        ring.color = tint
        ring.strokeWidth = r * 0.32f
        canvas.drawCircle(cx, cy, outer - r * 0.16f, ring)
    }

    /** Circular arrow: the stroke carries the motion, a small triangle marks the tip. */
    private fun arcWithHead(canvas: Canvas, cx: Float, cy: Float, radius: Float, start: Float, sweep: Float) {
        ring.strokeWidth = dp(1.9f)
        rect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        canvas.drawArc(rect, start, sweep, false, ring)

        val end = Math.toRadians((start + sweep).toDouble())
        val ex = cx + radius * cos(end).toFloat()
        val ey = cy + radius * sin(end).toFloat()
        val sign = if (sweep >= 0f) 1f else -1f
        val tx = -sin(end).toFloat() * sign
        val ty = cos(end).toFloat() * sign
        val len = radius * 0.36f
        val half = radius * 0.26f

        path.reset()
        path.moveTo(ex + tx * len, ey + ty * len)
        path.lineTo(ex - ty * half, ey + tx * half)
        path.lineTo(ex + ty * half, ey - tx * half)
        path.close()
        canvas.drawPath(path, solid)
    }

    /**
     * Flash bolt with a state mark in the lower-right corner so all four modes read at a
     * glance on the 16.5dp key: OFF = struck-through outline, TORCH = steady rays,
     * ON = four-point burst (fires on capture), AUTO = "A".
     */
    private fun drawBolt(canvas: Canvas, cx: Float, cy: Float, r: Float, mode: String) {
        val bcx = cx - r * 0.12f
        val bcy = cy - r * 0.12f
        val br = r * 0.78f
        path.reset()
        path.moveTo(bcx + br * 0.14f, bcy - br * 0.92f)
        path.lineTo(bcx - br * 0.52f, bcy + br * 0.10f)
        path.lineTo(bcx - br * 0.04f, bcy + br * 0.10f)
        path.lineTo(bcx - br * 0.16f, bcy + br * 0.92f)
        path.lineTo(bcx + br * 0.52f, bcy - br * 0.16f)
        path.lineTo(bcx + br * 0.04f, bcy - br * 0.16f)
        path.close()
        if (mode == "OFF") {
            ring.color = tint
            ring.strokeWidth = r * 0.15f
            canvas.drawPath(path, ring)
            canvas.drawLine(cx - r * 0.72f, cy + r * 0.72f, cx + r * 0.72f, cy - r * 0.72f, ring)
            return
        }
        canvas.drawPath(path, solid)
        when (mode) {
            "TORCH" -> {
                ring.strokeWidth = r * 0.13f
                canvas.drawLine(cx + r * 0.24f, cy - r * 0.90f, cx + r * 0.32f, cy - r * 1.04f, ring)
                canvas.drawLine(cx + r * 0.54f, cy - r * 0.68f, cx + r * 0.76f, cy - r * 0.82f, ring)
                canvas.drawLine(cx + r * 0.70f, cy - r * 0.38f, cx + r * 0.96f, cy - r * 0.42f, ring)
            }
            "ON" -> {
                val sx = cx + r * 0.66f
                val sy = cy + r * 0.62f
                val arm = r * 0.34f
                ring.strokeWidth = r * 0.16f
                canvas.drawLine(sx - arm, sy, sx + arm, sy, ring)
                canvas.drawLine(sx, sy - arm, sx, sy + arm, ring)
            }
            "AUTO" -> {
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = tint
                    textSize = r * 0.78f
                    textAlign = Paint.Align.CENTER
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                }
                canvas.drawText("A", cx + r * 0.62f, cy + r * 0.90f, textPaint)
            }
        }
    }

    /** Three finder squares plus a data block: reads as "open the remote page / QR". */
    private fun drawRemote(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        val s = r * 0.46f
        val gap = r * 0.72f
        ring.strokeWidth = dp(1.8f)
        val corners = listOf(
            floatArrayOf(cx - gap - s / 2f, cy - gap - s / 2f),
            floatArrayOf(cx + gap - s / 2f, cy - gap - s / 2f),
            floatArrayOf(cx - gap - s / 2f, cy + gap - s / 2f),
        )
        for (c in corners) {
            rect.set(c[0], c[1], c[0] + s, c[1] + s)
            canvas.drawRoundRect(rect, s * 0.22f, s * 0.22f, ring)
        }
        val dot = r * 0.11f
        canvas.drawCircle(cx + gap, cy + gap - dot, dot, solid)
        rect.set(cx + gap - dot * 2f, cy + gap - dot * 2f, cx + gap + dot * 2f, cy + gap + dot * 2f)
        canvas.drawRoundRect(rect, dot, dot, solid)
    }
}
