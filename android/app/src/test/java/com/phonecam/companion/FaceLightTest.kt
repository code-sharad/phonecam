package com.phonecam.companion

import org.junit.Assert.*
import org.junit.Test

class FaceLightTest {
    private val crop = CaptureTuning.Box(10, 10, 4010, 3010)

    @Test fun projectsThroughCenteredVideoCrop() {
        val face = CaptureTuning.Box(1610, 610, 2410, 1510)
        val target = FaceLight.project(face, crop, 1920, 1080)!!
        assertEquals(0.5f, target.x, 0.001f)
        assertEquals(0.3f, target.y, 0.001f)
        assertEquals(0.2f, target.width, 0.001f)
        assertEquals(0.4f, target.height, 0.001f)
        assertNull(FaceLight.project(CaptureTuning.Box(10, 10, 110, 110), crop, 1920, 1080))
    }

    @Test fun fadesAndSmoothsMotionWithoutLightingFromOrigin() {
        val light = FaceLight()
        val target = FaceLight.Target(0.5f, 0.4f, 0.2f, 0.4f)
        light.advance(target)
        assertEquals(target.x, light.x, 0.001f)
        repeat(10) { light.advance(target) }
        assertEquals(1f, light.strength, 0.001f)
        light.advance(target.copy(x = 0.7f))
        assertTrue(light.x in 0.51f..0.69f)
        repeat(11) { light.advance(null) }
        assertEquals(0f, light.strength, 0.001f)
    }
}
