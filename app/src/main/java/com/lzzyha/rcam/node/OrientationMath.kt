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

    /**
     * Clockwise canvas rotation (degrees) that keeps icons/text upright on the fixed-landscape
     * cover panel for a given device rotation. The panel is mounted 180° flipped to the sensor
     * frame, so the stock landscape pose (ROT_270, sensor ~90) is the unrotated reference:
     * portrait-upright (ROT_0) turns the glyphs +90°, upside-down portrait (ROT_180) +270°,
     * and flipped landscape (ROT_90) +180°.
     */
    fun contentRotationFor(rotation: Int): Float = when (rotation) {
        ROT_0 -> 90f
        ROT_90 -> 180f
        ROT_180 -> 270f
        else -> 0f
    }

    /**
     * CameraX targetRotation for a still/video from the device rotation. The sensor patch
     * runs a quarter turn ahead of the camera mount, so subtract one step; front lenses
     * flip left/right first. Verified on-device: landscape (ROT_270) → 2 (180°).
     */
    fun captureTargetRotation(rotation: Int, frontMirror: Boolean): Int {
        val oriented = if (frontMirror) mirror(rotation) else rotation
        return (oriented + 3) % 4
    }
}
