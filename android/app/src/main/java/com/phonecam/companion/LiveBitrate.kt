package com.phonecam.companion

/**
 * Keep a conservative bitrate floor so libwebrtc GCC owns real-time congestion
 * control and can back off immediately on Wi-Fi bursts without fighting a forced
 * multi-megabit minimum. The user's selected bitrate remains the ceiling.
 * Samples are one second deltas, not lifetime averages.
 */
internal class LiveBitrate(val ceiling: Int, hd: Boolean) {
    private val low = minOf(ceiling, if (hd) 800_000 else 400_000)
    private val goal = minOf(ceiling, if (hd) 2_000_000 else 1_000_000)
    var floor = minOf(goal, if (hd) 1_000_000 else 500_000)
        private set
    private var good = 0
    private var highRttSamples = 0

    fun sample(rttMs: Int, queueMs: Int, loss: Double, sentKbps: Int): Boolean {
        val previous = floor
        highRttSamples = if (rttMs >= 160) minOf(2, highRttSamples + 1) else 0
        val congestion = queueMs >= 50 || loss >= 0.02 || highRttSamples >= 2 ||
            (sentKbps in 0 until floor / 2500 && queueMs >= 30)
        val healthy = rttMs in 0..100 && queueMs in 0..20 && loss < 0.005 && sentKbps > 0
        if (congestion) {
            floor = maxOf(low, floor / 2)
            good = 0
        } else if (healthy) {
            good++
            if (good >= 3) {
                floor = minOf(goal, floor + minOf(500_000, maxOf(100_000, floor / 4)))
                good = 0
            }
        } else {
            good = 0
        }
        return previous != floor
    }
}
