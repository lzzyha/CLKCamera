package com.lzzyha.rcam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/**
 * Tap-to-focus indicator: a 64dp ring with four tick marks, amber while metering,
 * white when AE/AF is locked by long-press. Content layer stays flat; this is a
 * control-layer overlay, so a single accent color is all it needs.
 */
internal class FocusRingView(context: Context) : View(context) {

    var locked: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        val color = if (locked) UiToken.TEXT_HI else UiToken.ACCENT
        ring.color = color
        tick.color = color
        val cx = width / 2f
        val cy = height / 2f
        val r = width / 2f - dp(3f)
        canvas.drawCircle(cx, cy, r, ring)
        // four ticks pointing inward, like a camera AF reticle
        val inner = r - dp(6f)
        val outer = r + dp(3f)
        canvas.drawLine(cx, cy - outer, cx, cy - inner, tick)
        canvas.drawLine(cx, cy + inner, cx, cy + outer, tick)
        canvas.drawLine(cx - outer, cy, cx - inner, cy, tick)
        canvas.drawLine(cx + inner, cy, cx + outer, cy, tick)
        if (locked) {
            // small "AE/AF LOCK" dot in the corner of the ring
            val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = UiToken.ACCENT }
            canvas.drawCircle(cx + r * 0.72f, cy - r * 0.72f, dp(3f), dot)
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
