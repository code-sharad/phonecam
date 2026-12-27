package com.phonecam.companion

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException

class ProtocolTest {
    @Test
    fun roundTripAllFrameTypes() {
        val out = ByteArrayOutputStream()
        val writer = Protocol.FrameWriter(out)

        val ctrl = JSONObject().put("type", "hello").put("v", 1)
        val video = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1F)
        val audio = byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x4C, 0x40, 0x01, 0x3F, 0xFC.toByte())

        writer.writeJson(ctrl)
        writer.writeFrame(Protocol.MSG_VIDEO, 123_456_789L, video)
        writer.writeFrame(Protocol.MSG_AUDIO, 21_333L, audio)
        writer.writeHeartbeat()

        val input = ByteArrayInputStream(out.toByteArray())

        val f1 = Protocol.readFrame(input)
        assertNotNull(f1)
        assertEquals(Protocol.MSG_CTRL, f1!!.type)
        assertEquals(0L, f1.ptsUs)
        assertEquals("hello", Protocol.parseCtrlJson(f1.payload).getString("type"))

        val f2 = Protocol.readFrame(input)
        assertNotNull(f2)
        assertEquals(Protocol.MSG_VIDEO, f2!!.type)
        assertEquals(123_456_789L, f2.ptsUs)
        assertArrayEquals(video, f2.payload)

        val f3 = Protocol.readFrame(input)
        assertNotNull(f3)
        assertEquals(Protocol.MSG_AUDIO, f3!!.type)
        assertEquals(21_333L, f3.ptsUs)
        assertArrayEquals(audio, f3.payload)

        val f4 = Protocol.readFrame(input)
        assertNotNull(f4)
        assertEquals(Protocol.MSG_HEARTBEAT, f4!!.type)
        assertEquals(0L, f4.ptsUs)
        assertEquals(0, f4.payload.size)

        assertNull(Protocol.readFrame(input))
    }

    @Test(expected = EOFException::class)
    fun truncatedHeaderThrowsEof() {
        Protocol.readFrame(ByteArrayInputStream(byteArrayOf(0x01, 0x00, 0x00)))
    }

    @Test(expected = EOFException::class)
    fun truncatedPayloadThrowsEof() {
        val header = Protocol.encodeHeader(Protocol.MSG_CTRL, 10, 0L)
        Protocol.readFrame(ByteArrayInputStream(header + byteArrayOf(1, 2, 3)))
    }

    @Test(expected = IOException::class)
    fun oversizedUnsignedLengthRejected() {
        val raw = byteArrayOf(
            Protocol.MSG_VIDEO,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0, 0, 0, 0, 0, 0, 0, 0,
        )
        Protocol.readFrame(ByteArrayInputStream(raw))
    }

    @Test(expected = IOException::class)
    fun unknownMessageTypeRejected() {
        val raw = byteArrayOf(0x09, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        Protocol.readFrame(ByteArrayInputStream(raw))
    }

    @Test
    fun sha256MatchesKnownVector() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Protocol.sha256Hex("abc".toByteArray(Charsets.UTF_8)),
        )
    }

    @Test
    fun constantTimeEqualsChecksExactMatch() {
        assertTrue(Protocol.constantTimeEquals("abcdef", "abcdef"))
        assertFalse(Protocol.constantTimeEquals("abcdef", "abcdeg"))
        assertFalse(Protocol.constantTimeEquals("abcdef", "abcde"))
    }
}
