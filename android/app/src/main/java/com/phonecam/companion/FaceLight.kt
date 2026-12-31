package com.phonecam.companion

import kotlin.math.min

/** Camera2 coordinates to the unrotated camera texture, before display transforms. */
internal class FaceLight {
    data class Target(val x: Float, val y: Float, val width: Float, val height: Float)

    companion object {
        fun project(face: CaptureTuning.Box, crop: CaptureTuning.Box, width: Int, height: Int): Target? {
            val w = (crop.right - crop.left).toFloat()
            val h = (crop.bottom - crop.top).toFloat()
            if (w <= 0 || h <= 0 || width <= 0 || height <= 0) return null
            // A 16:9 stream takes a centered slice of the usual 4:3 sensor crop.
            val scale = min(w / width, h / height)
            val x = 0.5f + (face.left + face.right - crop.left - crop.right) * 0.5f / (width * scale)
            val y = 0.5f + (face.top + face.bottom - crop.top - crop.bottom) * 0.5f / (height * scale)
            if (x !in 0f..1f || y !in 0f..1f || face.left >= face.right || face.top >= face.bottom) return null
            return Target(x, y, (face.right - face.left) / (width * scale), (face.bottom - face.top) / (height * scale))
        }
    }

    // Only the GL thread touches the interpolated state. Advance once for both outputs.
    var x = 0f
        private set
    var y = 0f
        private set
    var width = 1f
        private set
    var height = 1f
        private set
    var strength = 0f
        private set

    fun advance(target: Target?) {
        if (target == null) {
            strength = (strength - 0.10f).coerceAtLeast(0f)
            return
        }
        val blend = if (strength == 0f) 1f else 0.40f
        x += (target.x - x) * blend
        y += (target.y - y) * blend
        width += (target.width - width) * blend
        height += (target.height - height) * blend
        strength = (strength + 0.12f).coerceAtMost(1f)
    }
}
