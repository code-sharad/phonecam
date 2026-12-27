package com.phonecam.companion

import kotlin.math.abs

/**
 * Pure JVM model and persistence contract for real-time GPU Studio Looks.
 * No Android imports so parameters, presets, and JSON parsing are unit-testable on JVM.
 */
object StudioLook {
    enum class Preset(val id: String, val label: String, val modeIndex: Int) {
        NATURAL("natural", "Natural", 0),
        CLEAN("clean", "Clean", 1),
        SOFT_SKIN("soft_skin", "Soft Skin", 2),
        WARM("warm", "Warm", 3),
        CINEMA("cinema", "Cinema", 4),
        BW("bw", "B&W", 5),
        BALANCED("balanced", "Balanced", 6);

        companion object {
            fun fromId(id: String?): Preset = entries.firstOrNull { it.id == id } ?: NATURAL
        }
    }

    data class Params(
        val preset: Preset = Preset.NATURAL,
        val intensity: Float = DEFAULT_INTENSITY, // 0f..1f
        val brightness: Float = 0f,               // -0.25f..0.25f
        val warmth: Float = 0f,                   // -0.30f..0.30f
        val vignette: Float = 0f,                 // 0f..0.60f
    ) {
        fun clamped(): Params = Params(
            preset = preset,
            intensity = sanitizeFinite(intensity, DEFAULT_INTENSITY).coerceIn(MIN_INTENSITY, MAX_INTENSITY),
            brightness = sanitizeFinite(brightness, 0f).coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS),
            warmth = sanitizeFinite(warmth, 0f).coerceIn(MIN_WARMTH, MAX_WARMTH),
            vignette = sanitizeFinite(vignette, 0f).coerceIn(MIN_VIGNETTE, MAX_VIGNETTE),
        )

        fun isNeutral(): Boolean =
            (preset == Preset.NATURAL || intensity <= 0.001f) &&
                abs(brightness) < 0.002f &&
                abs(warmth) < 0.002f &&
                vignette < 0.002f
    }

    const val PREF_NAME = "phonecam_prefs"
    const val KEY_PRESET = "look_preset"
    const val KEY_INTENSITY = "look_intensity"
    const val KEY_BRIGHTNESS = "look_brightness"
    const val KEY_WARMTH = "look_warmth"
    const val KEY_VIGNETTE = "look_vignette"

    const val DEFAULT_INTENSITY = 0.75f
    const val MIN_INTENSITY = 0f
    const val MAX_INTENSITY = 1f
    const val MIN_BRIGHTNESS = -0.25f
    const val MAX_BRIGHTNESS = 0.25f
    const val MIN_WARMTH = -0.30f
    const val MAX_WARMTH = 0.30f
    const val MIN_VIGNETTE = 0f
    const val MAX_VIGNETTE = 0.60f

    fun defaultVignetteFor(preset: Preset): Float = when (preset) {
        Preset.NATURAL, Preset.BALANCED -> 0f
        Preset.CLEAN -> 0f
        Preset.SOFT_SKIN -> 0f
        Preset.WARM -> 0.14f
        Preset.CINEMA -> 0.24f
        Preset.BW -> 0.18f
    }

    fun parseControlJson(
        preset: String?,
        intensity: Double?,
        brightness: Double?,
        warmth: Double?,
        vignette: Double?,
        fallback: Params = Params(),
    ): Params {
        val base = fallback.clamped()
        val resolvedPreset = if (preset != null) Preset.fromId(preset) else base.preset
        val resolvedIntensity = intensity?.takeIf { it.isFinite() }?.toFloat() ?: base.intensity
        val resolvedBrightness = brightness?.takeIf { it.isFinite() }?.toFloat() ?: base.brightness
        val resolvedWarmth = warmth?.takeIf { it.isFinite() }?.toFloat() ?: base.warmth
        val resolvedVignette = vignette?.takeIf { it.isFinite() }?.toFloat() ?: base.vignette
        return Params(
            preset = resolvedPreset,
            intensity = resolvedIntensity,
            brightness = resolvedBrightness,
            warmth = resolvedWarmth,
            vignette = resolvedVignette,
        ).clamped()
    }

    private fun sanitizeFinite(value: Float, fallback: Float): Float =
        if (value.isFinite()) value else fallback
}
