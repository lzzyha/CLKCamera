package com.lzzyha.rcam.node

/**
 * Pure orientation arithmetic, kept free of Android types so it can be unit tested.
 * Values match android.view.Surface.ROTATION_*.
 */
object OrientationMath {

    const val ROT_0 = 0
    const val ROT_90 = 1
    const val ROT_180 = 2
    const val ROT_270 = 3

    /** Accelerometer degrees (0 = natural portrait) to display rotation. */
    fun rotationFor(degrees: Int): Int = when (degrees) {
        in 45..134 -> ROT_270
        in 135..224 -> ROT_180
        in 225..314 -> ROT_90
        else -> ROT_0
    }

    /** Front-camera preview is mirrored, so its rotation flips left/right. */
    fun mirror(rotation: Int): Int = when (rotation) {
        ROT_90 -> ROT_270
        ROT_270 -> ROT_90
        else -> rotation
    }
}
