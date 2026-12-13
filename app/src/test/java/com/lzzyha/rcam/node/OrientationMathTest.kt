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
}
