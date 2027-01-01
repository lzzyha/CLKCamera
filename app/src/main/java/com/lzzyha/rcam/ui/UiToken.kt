package com.lzzyha.rcam.ui

import android.content.res.Resources

/**
 * Global design tokens for the viewfinder (mobile-design-system-skill).
 *
 * Rules encoded here:
 *  - glass material only on the control layer (buttons, pills, sliders), never on content;
 *  - deep-gray base instead of pure black; contrast >= 4.5:1 for text over scene;
 *  - spacing on a 4dp grid; touch targets >= 48dp; gaps between targets >= 8dp;
 *  - one accent (amber, matches torch/focus), one record red, everything else neutral.
 *
 * SCALE: the cover panel reports density 160 (override) while the base display info
 * says 300, so every "dp" is really 1px on a 682x422 panel — the original 11–15f
 * text was unreadably small. All camera-chrome sizes are authored at the original
 * design scale and multiplied by SCALE here, doubling text/icons in one place.
 * Layout budgets on the 682x422 panel were re-checked after scaling.
 */
internal object UiToken {
    /** Uniform size multiplier for the whole viewfinder chrome (text, icons, pills). */
    const val SCALE = 2f

    // palette
    const val TEXT_HI = 0xFFFFFFFF.toInt()          // primary text on glass
    const val TEXT_LO = 0xB3FFFFFF.toInt()          // secondary text (70%)
    const val ON_ACCENT = 0xFF1A1408.toInt()        // text on the amber accent
    const val ACCENT = 0xFFFFC857.toInt()           // selected pill / focus ring / torch on
    const val REC = 0xFFFF4D6D.toInt()              // record dot
    const val REC_SOLID = 0xFFE5243F.toInt()        // record button while recording
    const val GLASS = 0x5920242E.toInt()            // control glass over any scene (35%)
    const val GLASS_HI = 0x8020242E.toInt()         // pressed / active glass (50%)
    const val SOLID = 0xFF2A2F3A.toInt()            // opaque chip inside the solid sheet (no see-through)
    const val HAIRLINE = 0x33FFFFFF                 // 0.5dp-equivalent hairline stroke
    const val SCRIM_TOP = 0x99000000.toInt()        // top gradient start
    const val SCRIM_BOTTOM = 0xB30D0F14.toInt()     // bottom gradient start (deep gray)

    // spacing (4dp grid, authored at design scale; use dp()/sp() to apply SCALE)
    const val S1 = 4
    const val S2 = 8
    const val S3 = 12
    const val S4 = 16
    const val S5 = 20
    const val S6 = 24

    // touch & shape (design scale; dp()/sp() applies SCALE)
    const val TOUCH = 48          // Android minimum touch target
    const val R_PILL = 24         // full round for 48dp controls
    const val R_THUMB = 12        // gallery thumbnail corner

    /** Scaled pixel size for a design-dp value. Single funnel for all chrome sizing. */
    fun dp(res: Resources, value: Int): Int = (value * SCALE * res.displayMetrics.density).toInt()

    fun dp(res: Resources, value: Float): Float = value * SCALE * res.displayMetrics.density

    /** Scaled text size in px (caller uses COMPLEX_UNIT_PX — never sp, font_scale must not leak in). */
    fun sp(res: Resources, value: Float): Float = value * SCALE * res.displayMetrics.density
}
