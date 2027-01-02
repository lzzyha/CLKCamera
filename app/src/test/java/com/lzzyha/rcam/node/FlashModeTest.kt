package com.lzzyha.rcam.node

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlashModeTest {

    @Test
    fun cyclesThroughAllFourStates() {
        assertEquals(FlashMode.TORCH, FlashMode.OFF.next())
        assertEquals(FlashMode.ON, FlashMode.TORCH.next())
        assertEquals(FlashMode.AUTO, FlashMode.ON.next())
        assertEquals(FlashMode.OFF, FlashMode.AUTO.next())
    }

    @Test
    fun parsesPersistedKeys() {
        assertEquals(FlashMode.OFF, FlashMode.from(null))
        assertEquals(FlashMode.OFF, FlashMode.from("nonsense"))
        for (mode in FlashMode.values()) {
            assertEquals(mode, FlashMode.from(mode.key))
            assertEquals(mode, FlashMode.from(mode.key.lowercase()))
        }
    }

    @Test
    fun onlyTorchHoldsContinuousLight() {
        assertTrue(FlashMode.continuousTorch(FlashMode.TORCH))
        assertFalse(FlashMode.continuousTorch(FlashMode.OFF))
        assertFalse(FlashMode.continuousTorch(FlashMode.ON))
        assertFalse(FlashMode.continuousTorch(FlashMode.AUTO))
    }

    @Test
    fun offAndTorchNeverPulseOnCapture() {
        assertFalse(FlashMode.shouldFlashOnCapture(FlashMode.OFF, 10.0, 6400))
        assertFalse(FlashMode.shouldFlashOnCapture(FlashMode.TORCH, 10.0, 6400))
    }

    @Test
    fun forcedOnAlwaysFires() {
        assertTrue(FlashMode.shouldFlashOnCapture(FlashMode.ON, 220.0, 50))
        assertTrue(FlashMode.shouldFlashOnCapture(FlashMode.ON, 10.0, 6400))
    }

    @Test
    fun autoUsesLumaIsoAndFailsSafeOnUnknownLuma() {
        val threshold = FlashMode.AUTO_FLASH_LUMA
        assertTrue(FlashMode.shouldFlashOnCapture(FlashMode.AUTO, threshold - 1.0, 100))
        assertFalse(FlashMode.shouldFlashOnCapture(FlashMode.AUTO, threshold + 1.0, 100))
        // AE can lift a dark scene's luma; high ISO still means "dark".
        assertTrue(FlashMode.shouldFlashOnCapture(FlashMode.AUTO, threshold + 20.0, FlashMode.AUTO_FLASH_ISO))
        assertFalse(FlashMode.shouldFlashOnCapture(FlashMode.AUTO, threshold + 20.0, FlashMode.AUTO_FLASH_ISO - 1))
        // No frame stats yet -> light the subject rather than risk a black shot.
        assertTrue(FlashMode.shouldFlashOnCapture(FlashMode.AUTO, -1.0, 0))
    }
}
