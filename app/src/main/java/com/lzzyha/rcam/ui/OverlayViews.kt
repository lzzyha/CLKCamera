package com.lzzyha.rcam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/** Rule-of-thirds grid, hairline white at 25% — composition aid, content stays flat. */
internal class GridView(context: Context) : View(context) {
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x40FFFFFF
        strokeWidth = dp(0.7f)
    }

    // Grid hairlines stay at content scale (not chrome scale): composition aid, not a control.

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawLine(w / 3f, 0f, w / 3f, h, line)
        canvas.drawLine(2f * w / 3f, 0f, 2f * w / 3f, h, line)
        canvas.drawLine(0f, h / 3f, w, h / 3f, line)
        canvas.drawLine(0f, 2f * h / 3f, w, 2f * h / 3f, line)
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}

/**
 * Spirit level: a fixed center reference plus a bubble that rolls with the device.
 * [rollDegrees] is the horizon tilt (0 = level); the bubble turns green inside ±1.5°.
 */
internal class LevelView(context: Context) : View(context) {

    var rollDegrees: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    private val ref = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = 0x80FFFFFF.toInt()
    }
    private val bubble = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val half = width / 2f - dp(4f)
        val level = kotlin.math.abs(rollDegrees) <= 1.5f
        // fixed reference: two short ticks with a gap in the middle
        canvas.drawLine(cx - half, cy, cx - dp(14f), cy, ref)
        canvas.drawLine(cx + dp(14f), cy, cx + half, cy, ref)
        // moving line rotates with the horizon; green when level
        bubble.color = if (level) 0xFF34D07A.toInt() else UiToken.ACCENT
        canvas.save()
        canvas.rotate(rollDegrees, cx, cy)
        canvas.drawLine(cx - half + dp(6f), cy, cx + half - dp(6f), cy, bubble)
        canvas.restore()
    }

    // Level is chrome: scale strokes with UiToken.SCALE so it stays visible at 2x.
    private fun dp(v: Float): Float = UiToken.dp(resources, v)
}
