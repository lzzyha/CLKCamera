package com.lzzyha.rcam.node

import org.junit.Assert.assertEquals
import org.junit.Test

class OrientationMathTest {

    @Test
    fun uprightDeviceStaysPortrait() {
        assertEquals(OrientationMath.ROT_0, OrientationMath.rotationFor(0))
        assertEquals(OrientationMath.ROT_0, OrientationMath.rotationFor(20))
        assertEquals(OrientationMath.ROT_0, OrientationMath.rotationFor(340))
    }

    @Test
    fun tiltingRightLandsOn270() {
        assertEquals(OrientationMath.ROT_270, OrientationMath.rotationFor(90))
        assertEquals(OrientationMath.ROT_270, OrientationMath.rotationFor(45))
        assertEquals(OrientationMath.ROT_270, OrientationMath.rotationFor(134))
    }

    @Test
    fun upsideDownLandsOn180() {
        assertEquals(OrientationMath.ROT_180, OrientationMath.rotationFor(180))
        assertEquals(OrientationMath.ROT_180, OrientationMath.rotationFor(135))
        assertEquals(OrientationMath.ROT_180, OrientationMath.rotationFor(224))
    }

    @Test
    fun tiltingLeftLandsOn90() {
        assertEquals(OrientationMath.ROT_90, OrientationMath.rotationFor(270))
        assertEquals(OrientationMath.ROT_90, OrientationMath.rotationFor(225))
        assertEquals(OrientationMath.ROT_90, OrientationMath.rotationFor(314))
    }

    @Test
    fun mirrorSwapsLandscapesOnly() {
        assertEquals(OrientationMath.ROT_270, OrientationMath.mirror(OrientationMath.ROT_90))
        assertEquals(OrientationMath.ROT_90, OrientationMath.mirror(OrientationMath.ROT_270))
        assertEquals(OrientationMath.ROT_0, OrientationMath.mirror(OrientationMath.ROT_0))
        assertEquals(OrientationMath.ROT_180, OrientationMath.mirror(OrientationMath.ROT_180))
    }

    @Test
    fun contentRotationKeepsGlyphsUpright() {
        // Stock landscape pose of the cover panel = reference, no glyph rotation.
        assertEquals(0f, OrientationMath.contentRotationFor(OrientationMath.ROT_270), 0f)
        // Portrait upright turns glyphs +90° clockwise; upside-down portrait +270°.
        assertEquals(90f, OrientationMath.contentRotationFor(OrientationMath.ROT_0), 0f)
        assertEquals(270f, OrientationMath.contentRotationFor(OrientationMath.ROT_180), 0f)
        // Upside-down landscape is a half turn.
        assertEquals(180f, OrientationMath.contentRotationFor(OrientationMath.ROT_90), 0f)
    }

    @Test
    fun captureTargetRotationCoversEveryPose() {
        // Rear lens: sensor patch is one quarter turn ahead of the mount.
        assertEquals(2, OrientationMath.captureTargetRotation(OrientationMath.ROT_270, false)) // landscape (verified on device)
        assertEquals(3, OrientationMath.captureTargetRotation(OrientationMath.ROT_0, false))   // portrait upright
        assertEquals(0, OrientationMath.captureTargetRotation(OrientationMath.ROT_90, false))  // upside-down landscape
        assertEquals(1, OrientationMath.captureTargetRotation(OrientationMath.ROT_180, false)) // upside-down portrait
        // Front lens mirrors first (only landscapes swap).
        assertEquals(0, OrientationMath.captureTargetRotation(OrientationMath.ROT_270, true))
        assertEquals(3, OrientationMath.captureTargetRotation(OrientationMath.ROT_0, true))
    }
}
