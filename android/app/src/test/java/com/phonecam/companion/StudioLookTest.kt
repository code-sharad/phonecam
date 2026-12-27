package com.phonecam.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioLookTest {

    @Test
    fun presetFromIdResolvesAllKnownAndFallsBackToNatural() {
        for (preset in StudioLook.Preset.entries) {
            assertEquals(preset, StudioLook.Preset.fromId(preset.id))
        }
        assertEquals(StudioLook.Preset.NATURAL, StudioLook.Preset.fromId(null))
        assertEquals(StudioLook.Preset.NATURAL, StudioLook.Preset.fromId(""))
        assertEquals(StudioLook.Preset.NATURAL, StudioLook.Preset.fromId("unknown_preset"))
        assertEquals(StudioLook.Preset.NATURAL, StudioLook.Preset.fromId("CINEMA"))
    }

    @Test
    fun presetModeIndicesAreUniqueZeroToSix() {
        val indices = StudioLook.Preset.entries.map { it.modeIndex }
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6), indices)
    }

    @Test
    fun defaultVignetteMatchesPresets() {
        assertEquals(0f, StudioLook.defaultVignetteFor(StudioLook.Preset.NATURAL), 1e-6f)
        assertEquals(0f, StudioLook.defaultVignetteFor(StudioLook.Preset.CLEAN), 1e-6f)
        assertEquals(0f, StudioLook.defaultVignetteFor(StudioLook.Preset.SOFT_SKIN), 1e-6f)
        assertEquals(0.14f, StudioLook.defaultVignetteFor(StudioLook.Preset.WARM), 1e-6f)
        assertEquals(0.24f, StudioLook.defaultVignetteFor(StudioLook.Preset.CINEMA), 1e-6f)
        assertEquals(0.18f, StudioLook.defaultVignetteFor(StudioLook.Preset.BW), 1e-6f)
    }

    @Test
    fun clampedEnforcesBoundsAndSanitizesNonFinite() {
        val over = StudioLook.Params(
            preset = StudioLook.Preset.CINEMA,
            intensity = 2.5f,
            brightness = 1.0f,
            warmth = 5.0f,
            vignette = 2.0f,
        ).clamped()
        assertEquals(StudioLook.Preset.CINEMA, over.preset)
        assertEquals(1.0f, over.intensity, 1e-6f)
        assertEquals(0.25f, over.brightness, 1e-6f)
        assertEquals(0.30f, over.warmth, 1e-6f)
        assertEquals(0.60f, over.vignette, 1e-6f)

        val under = StudioLook.Params(
            preset = StudioLook.Preset.WARM,
            intensity = -1.0f,
            brightness = -1.0f,
            warmth = -2.0f,
            vignette = -0.5f,
        ).clamped()
        assertEquals(0.0f, under.intensity, 1e-6f)
        assertEquals(-0.25f, under.brightness, 1e-6f)
        assertEquals(-0.30f, under.warmth, 1e-6f)
        assertEquals(0.0f, under.vignette, 1e-6f)

        val nonFinite = StudioLook.Params(
            preset = StudioLook.Preset.SOFT_SKIN,
            intensity = Float.NaN,
            brightness = Float.POSITIVE_INFINITY,
            warmth = Float.NEGATIVE_INFINITY,
            vignette = Float.NaN,
        ).clamped()
        assertTrue(nonFinite.intensity.isFinite())
        assertTrue(nonFinite.brightness.isFinite())
        assertTrue(nonFinite.warmth.isFinite())
        assertTrue(nonFinite.vignette.isFinite())
        assertEquals(StudioLook.DEFAULT_INTENSITY, nonFinite.intensity, 1e-6f)
        assertEquals(0f, nonFinite.brightness, 1e-6f)
        assertEquals(0f, nonFinite.warmth, 1e-6f)
        assertEquals(0f, nonFinite.vignette, 1e-6f)
    }

    @Test
    fun isNeutralTruthTable() {
        assertTrue(StudioLook.Params().isNeutral())
        assertTrue(StudioLook.Params(preset = StudioLook.Preset.NATURAL, intensity = 1f).isNeutral())
        assertTrue(StudioLook.Params(preset = StudioLook.Preset.CINEMA, intensity = 0f).isNeutral())
        assertTrue(StudioLook.Params(preset = StudioLook.Preset.WARM, intensity = 0.0005f).isNeutral())
        assertTrue(
            StudioLook.Params(
                preset = StudioLook.Preset.NATURAL,
                brightness = 0.001f,
                warmth = -0.001f,
                vignette = 0.001f,
            ).isNeutral(),
        )

        assertFalse(StudioLook.Params(preset = StudioLook.Preset.CLEAN).isNeutral())
        assertFalse(StudioLook.Params(preset = StudioLook.Preset.SOFT_SKIN, intensity = 0.2f).isNeutral())
        assertFalse(StudioLook.Params(preset = StudioLook.Preset.NATURAL, brightness = 0.01f).isNeutral())
        assertFalse(StudioLook.Params(preset = StudioLook.Preset.NATURAL, warmth = -0.01f).isNeutral())
        assertFalse(StudioLook.Params(preset = StudioLook.Preset.NATURAL, vignette = 0.05f).isNeutral())
    }

    @Test
    fun parseControlJsonHandlesFullPartialAndInvalidInputs() {
        val full = StudioLook.parseControlJson(
            preset = "cinema",
            intensity = 0.9,
            brightness = -0.1,
            warmth = 0.15,
            vignette = 0.35,
        )
        assertEquals(StudioLook.Preset.CINEMA, full.preset)
        assertEquals(0.9f, full.intensity, 1e-6f)
        assertEquals(-0.1f, full.brightness, 1e-6f)
        assertEquals(0.15f, full.warmth, 1e-6f)
        assertEquals(0.35f, full.vignette, 1e-6f)

        val partial = StudioLook.parseControlJson(
            preset = null,
            intensity = null,
            brightness = 0.2,
            warmth = null,
            vignette = null,
            fallback = full,
        )
        assertEquals(StudioLook.Preset.CINEMA, partial.preset)
        assertEquals(0.9f, partial.intensity, 1e-6f)
        assertEquals(0.2f, partial.brightness, 1e-6f)
        assertEquals(0.15f, partial.warmth, 1e-6f)
        assertEquals(0.35f, partial.vignette, 1e-6f)

        val fallbackInvalid = StudioLook.parseControlJson(
            preset = "nonexistent",
            intensity = Double.NaN,
            brightness = Double.POSITIVE_INFINITY,
            warmth = 9.0,
            vignette = -4.0,
        )
        assertEquals(StudioLook.Preset.NATURAL, fallbackInvalid.preset)
        assertEquals(StudioLook.DEFAULT_INTENSITY, fallbackInvalid.intensity, 1e-6f)
        assertEquals(0f, fallbackInvalid.brightness, 1e-6f)
        assertEquals(0.30f, fallbackInvalid.warmth, 1e-6f)
        assertEquals(0f, fallbackInvalid.vignette, 1e-6f)
    }

    @Test
    fun shadersAreGles2CompatibleAndContainAllStudioLookModes() {
        val vs = MediaStreamer.VERTEX_SHADER
        val fs = MediaStreamer.FRAGMENT_SHADER

        assertFalse("Vertex shader must stay GLSL ES 1.00", vs.contains("#version 300"))
        assertFalse("Fragment shader must stay GLSL ES 1.00", fs.contains("#version 300"))
        assertFalse("Fragment shader must not use round()", Regex("""\bround\s*\(""").containsMatchIn(fs))
        assertFalse("Fragment shader must not use texture()", Regex("""\btexture\s*\(""").containsMatchIn(fs))

        assertTrue(vs.contains("varying vec2 vOutTexCoord;"))
        assertTrue(vs.contains("vOutTexCoord = aTexCoord.xy;"))

        assertTrue(fs.contains("#extension GL_OES_EGL_image_external : require"))
        assertTrue(fs.contains("varying vec2 vOutTexCoord;"))
        assertTrue(fs.contains("uniform vec2 uTexelSize;"))
        assertTrue(fs.contains("uniform int uLookMode;"))
        assertTrue(fs.contains("uniform float uLookIntensity;"))
        assertTrue(fs.contains("uniform float uBrightness;"))
        assertTrue(fs.contains("uniform float uWarmth;"))
        assertTrue(fs.contains("uniform float uVignette;"))
        assertTrue(fs.contains("texture2D(sTexture, vTexCoord)"))

        // Fast bypass check (mode 0 + neutral fine-tunes) and all preset branches 1..6
        assertTrue(fs.contains("uLookMode == 0"))
        for (mode in 1..6) {
            assertTrue("Missing shader branch for mode $mode", fs.contains("uLookMode == $mode"))
        }

        // Verify all smoothstep(a, b, x) literals satisfy a < b
        val smoothstepPattern = Regex("""smoothstep\(\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*,""")
        val matches = smoothstepPattern.findAll(fs).toList()
        assertTrue("Expected smoothstep calls in fragment shader", matches.isNotEmpty())
        for (m in matches) {
            val a = m.groupValues[1].toFloat()
            val b = m.groupValues[2].toFloat()
            assertTrue("smoothstep edge0 ($a) must be < edge1 ($b)", a < b)
        }
    }
}
