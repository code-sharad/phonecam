package com.phonecam.companion

import org.junit.Assert.*
import org.junit.Test

class CaptureTuningTest {
    private val tuning = CaptureTuning(30)
    private val face = CaptureTuning.Box(20, 30, 140, 150)

    @Test fun ignoresJitterAndHoldsThroughBriefDetectionGaps() {
        assertTrue(tuning.updateFace(0, face))
        assertFalse(tuning.updateFace(250_000_000, face.copy(left = 24)))
        assertEquals(face, tuning.face)
        assertFalse(tuning.updateFace(1_000_000_000, null))
        assertTrue(tuning.updateFace(1_250_000_000, null))
        assertNull(tuning.face)
        assertFalse(tuning.updateFace(1_500_000_000, null))
    }

    @Test fun tracksMovementAndLimitsAnalysisRate() {
        assertTrue(tuning.shouldSample(500_000_000))
        assertFalse(tuning.shouldSample(749_999_999))
        assertTrue(tuning.shouldSample(750_000_000))
        tuning.updateFace(500_000_000, face)
        assertTrue(tuning.updateFace(750_000_000, face.copy(top = 60, bottom = 180)))
    }

    @Test fun transientSlowdownDoesNotDisableQuality() {
        var ns = 1L
        tuning.onFrame(ns)
        repeat(20) { ns += 50_000_000; assertFalse(tuning.onFrame(ns)) }
        repeat(30) { ns += 33_333_334; assertFalse(tuning.onFrame(ns)) }
        repeat(20) { ns += 50_000_000; assertFalse(tuning.onFrame(ns)) }
        assertEquals(CaptureTuning.Profile.QUALITY, tuning.profile)
    }

    @Test fun sustainedSlowdownDropsQualityThenDisablesDetection() {
        tuning.updateFace(0, face)
        var ns = 1L
        for (profile in listOf(CaptureTuning.Profile.FAST, CaptureTuning.Profile.BASELINE)) {
            repeat(40) { assertFalse(tuning.onFrame(ns)); ns += 50_000_000 }
            assertTrue(tuning.onFrame(ns))
            ns += 50_000_000
            assertEquals(profile, tuning.profile)
        }
        assertNull(tuning.face)
        assertFalse(tuning.shouldSample(ns))
        assertFalse(tuning.onFrame(ns))
    }
}
