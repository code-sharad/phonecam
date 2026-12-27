package com.phonecam.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveBitrateTest {
    @Test fun floorStaysLowSoGccCanBackOffAndNeverForcesHighBitrate() {
        val bitrate = LiveBitrate(24_000_000, hd = true)
        assertEquals(1_000_000, bitrate.floor)
        // Even after sustained healthy samples, floor stays capped well below ceiling.
        repeat(30) { bitrate.sample(22, 5, 0.0, 8500) }
        assertEquals(2_000_000, bitrate.floor)
        // Queue buildup drops floor immediately.
        assertTrue(bitrate.sample(25, 80, 0.0, 8500))
        assertEquals(1_000_000, bitrate.floor)
        // Packet loss drops floor to minimum.
        assertTrue(bitrate.sample(22, 8, 0.05, 6500))
        assertEquals(800_000, bitrate.floor)
    }

    @Test fun recoveryToleratesIsolatedRttSpikeButBacksOffOnTwo() {
        val bitrate = LiveBitrate(16_000_000, hd = true)
        assertFalse(bitrate.sample(590, 5, 0.0, 2300))
        assertFalse(bitrate.sample(90, 5, 0.0, 2300))
        assertFalse(bitrate.sample(95, 5, 0.0, 2300))
        assertTrue(bitrate.sample(98, 6, 0.0, 2200))
        assertEquals(1_250_000, bitrate.floor)
        assertFalse(bitrate.sample(260, 10, 0.0, 2300))
        assertTrue(bitrate.sample(260, 10, 0.0, 2300))
        assertEquals(800_000, bitrate.floor)
    }

    @Test fun sdRespectsLowerBounds() {
        val bitrate = LiveBitrate(8_000_000, hd = false)
        assertEquals(500_000, bitrate.floor)
        repeat(30) { bitrate.sample(20, 5, 0.0, 3000) }
        assertEquals(1_000_000, bitrate.floor)
        assertTrue(bitrate.sample(20, 5, 0.05, 3000))
        assertEquals(500_000, bitrate.floor)
    }
}
