package com.phonecam.companion

import org.junit.Assert.assertEquals
import org.junit.Test

class AdtsHeaderTest {
    @Test
    fun encodes48kMonoAacLcHeader() {
        for (aacLen in listOf(0, 100, 342, 4096, 8184)) {
            val h = Protocol.buildAdtsHeader(aacLen)
            assertEquals(7, h.size)

            val b0 = h[0].toInt() and 0xFF
            val b1 = h[1].toInt() and 0xFF
            val b2 = h[2].toInt() and 0xFF
            val b3 = h[3].toInt() and 0xFF
            val b4 = h[4].toInt() and 0xFF
            val b5 = h[5].toInt() and 0xFF
            val b6 = h[6].toInt() and 0xFF

            // Syncword 0xFFF, MPEG-4 ID=0, layer=00, protection_absent=1.
            assertEquals(0xFF, b0)
            assertEquals(0xF1, b1)

            val profileMinus1 = (b2 ushr 6) and 0x03
            val freqIdx = (b2 ushr 2) and 0x0F
            val chanCfg = ((b2 and 0x01) shl 2) or ((b3 ushr 6) and 0x03)
            val decodedLen = ((b3 and 0x03) shl 11) or (b4 shl 3) or ((b5 ushr 5) and 0x07)

            assertEquals(1, profileMinus1) // AAC-LC = 2 -> stored as 1
            assertEquals(3, freqIdx)       // 48 kHz
            assertEquals(1, chanCfg)       // mono
            assertEquals(aacLen + 7, decodedLen)
            assertEquals(0x1F, b5 and 0x1F)
            assertEquals(0xFC, b6)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOversizedFrame() {
        Protocol.buildAdtsHeader(8185)
    }
}
