package com.phonecam.companion

import kotlin.math.abs

/** One session, updated on the camera handler. Never queue frames for analysis. */
internal class CaptureTuning(private val targetFps: Int) {
    enum class Profile { QUALITY, FAST, BASELINE }
    var profile = Profile.QUALITY
        private set

    private var windowStart = 0L
    private var intervals = 0
    private var slowWindows = 0
    private var lastSample = 0L
    private var lastSeen = 0L
    var face: Box? = null
        private set

    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun movedFrom(old: Box): Boolean {
            val dx = (old.right - old.left) / 6
            val dy = (old.bottom - old.top) / 6
            return abs(left - old.left) > dx || abs(right - old.right) > dx ||
                abs(top - old.top) > dy || abs(bottom - old.bottom) > dy
        }
    }

    // Measure camera delivery from sensor timestamps, independent of network jitter.
    fun onFrame(ns: Long): Boolean {
        if (profile == Profile.BASELINE || ns <= 0) return false
        if (windowStart == 0L || ns <= windowStart) {
            windowStart = ns
            intervals = 0
            return false
        }
        intervals++
        val elapsed = ns - windowStart
        if (elapsed < 1_000_000_000L) return false
        slowWindows = if (intervals * 1e9 < targetFps * 0.95 * elapsed) slowWindows + 1 else 0
        windowStart = ns
        intervals = 0
        if (slowWindows < 2) return false
        degrade()
        return true
    }

    fun degrade() {
        profile = if (profile == Profile.QUALITY) Profile.FAST else Profile.BASELINE
        if (profile == Profile.BASELINE) face = null
        slowWindows = 0
        windowStart = 0
    }

    fun shouldSample(ns: Long): Boolean {
        if (profile == Profile.BASELINE || ns - lastSample < 250_000_000L) return false
        lastSample = ns
        return true
    }

    fun updateFace(ns: Long, box: Box?): Boolean {
        if (box == null) {
            if (face == null || ns - lastSeen < 1_000_000_000L) return false
        } else {
            lastSeen = ns
            if (face?.let { !box.movedFrom(it) } == true) return false
        }
        face = box
        return true
    }
}
