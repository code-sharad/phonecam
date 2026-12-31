package com.phonecam.companion

import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptiveColorTest {
    @Test fun refreshesOnEntryAndAfterReturningFromAnotherLook() {
        assertEquals(1f, AdaptiveColor.blendFactor(10L, 0L, false, false))
        assertEquals(1f, AdaptiveColor.blendFactor(2_000_000_000L, 10L, false, false))
    }

    @Test fun limitsSamplingAndRespondsEarlyToTorchChanges() {
        assertEquals(0f, AdaptiveColor.blendFactor(100_000_001L, 1L, false, false))
        assertEquals(0.25f, AdaptiveColor.blendFactor(150_000_001L, 1L, false, false))
        assertEquals(0.5f, AdaptiveColor.blendFactor(100_000_001L, 1L, true, false))
    }

    @Test fun lockFreezesTheLastCorrection() {
        assertEquals(0f, AdaptiveColor.blendFactor(2_000_000_000L, 1L, true, true))
    }
}
