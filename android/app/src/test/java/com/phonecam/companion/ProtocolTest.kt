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

    @Test
    fun parseFocusCommandValidatesPointAndReset() {
        assertEquals(Protocol.FocusCommand.Reset, Protocol.parseFocusCommand(true, null, null))
        assertEquals(
            Protocol.FocusCommand.Point(0.25f, 0.75f),
            Protocol.parseFocusCommand(false, 0.25, 0.75),
        )
        assertEquals(
            Protocol.FocusCommand.Point(0f, 1f),
            Protocol.parseFocusCommand(false, 0.0, 1.0),
        )
        assertNull(Protocol.parseFocusCommand(false, null, 0.5))
        assertNull(Protocol.parseFocusCommand(false, 0.5, null))
        assertNull(Protocol.parseFocusCommand(false, -0.01, 0.5))
        assertNull(Protocol.parseFocusCommand(false, 0.5, 1.01))
        assertNull(Protocol.parseFocusCommand(false, Double.NaN, 0.5))
        assertNull(Protocol.parseFocusCommand(false, 0.5, Double.POSITIVE_INFINITY))
    }

    @Test
    fun sanitizeZoomAndExposureClampAndRejectInvalid() {
        assertEquals(2.5f, Protocol.sanitizeZoomRatio(2.5, 0.5f, 10f)!!, 1e-6f)
        assertEquals(0.5f, Protocol.sanitizeZoomRatio(0.1, 0.5f, 10f)!!, 1e-6f)
        assertEquals(10f, Protocol.sanitizeZoomRatio(50.0, 0.5f, 10f)!!, 1e-6f)
        assertNull(Protocol.sanitizeZoomRatio(null, 0.5f, 10f))
        assertNull(Protocol.sanitizeZoomRatio(0.0, 0.5f, 10f))
        assertNull(Protocol.sanitizeZoomRatio(-1.0, 0.5f, 10f))
        assertNull(Protocol.sanitizeZoomRatio(Double.NaN, 0.5f, 10f))
        assertNull(Protocol.sanitizeZoomRatio(Double.POSITIVE_INFINITY, 0.5f, 10f))

        assertEquals(3, Protocol.sanitizeExposureEv(3, -12, 12))
        assertEquals(-12, Protocol.sanitizeExposureEv(-99, -12, 12))
        assertEquals(12, Protocol.sanitizeExposureEv(99, -12, 12))
        assertNull(Protocol.sanitizeExposureEv(null, -12, 12))
    }

    @Test
    fun buildCameraStateJsonIncludesCapabilitiesAndLook() {
        val obj = Protocol.buildCameraStateJson(
            source = "caps",
            zoomRatio = 1.5f,
            minZoom = 0.5f,
            maxZoom = 10f,
            torchSupported = false,
            torchEnabled = true,
            exposureEv = -2,
            exposureMin = -12,
            exposureMax = 12,
            exposureStep = 0.25f,
            focusSupported = true,
            aeAfLocked = true,
            mirrorFront = false,
            look = StudioLook.Params(
                preset = StudioLook.Preset.CINEMA,
                intensity = 0.8f,
                brightness = -0.1f,
                warmth = 0.2f,
                vignette = 0.3f,
            ),
        )
        assertEquals("camera_state", obj.getString("type"))
        assertEquals("caps", obj.getString("source"))
        assertEquals(1.5, obj.getDouble("zoom"), 1e-6)
        assertEquals(0.5, obj.getDouble("min_zoom"), 1e-6)
        assertEquals(10.0, obj.getDouble("max_zoom"), 1e-6)
        assertFalse(obj.getBoolean("torch_supported"))
        assertFalse("torch must be false when unsupported", obj.getBoolean("torch"))
        assertEquals(-2, obj.getInt("exposure_ev"))
        assertEquals(-12, obj.getInt("exposure_min"))
        assertEquals(12, obj.getInt("exposure_max"))
        assertEquals(0.25, obj.getDouble("exposure_step"), 1e-6)
        assertTrue(obj.getBoolean("focus_supported"))
        assertTrue(obj.getBoolean("ae_af_locked"))
        assertFalse(obj.getBoolean("mirror_front"))

        val look = obj.getJSONObject("look")
        assertEquals("cinema", look.getString("preset"))
        assertEquals(0.8, look.getDouble("intensity"), 1e-6)
        assertEquals(-0.1, look.getDouble("brightness"), 1e-6)
        assertEquals(0.2, look.getDouble("warmth"), 1e-6)
        assertEquals(0.3, look.getDouble("vignette"), 1e-6)

        val embedded = Protocol.buildCameraStateJson(
            source = "ack",
            zoomRatio = 1f,
            minZoom = 1f,
            maxZoom = 8f,
            torchSupported = true,
            torchEnabled = true,
            exposureEv = 0,
            exposureMin = -4,
            exposureMax = 4,
            exposureStep = Float.NaN,
            focusSupported = false,
            aeAfLocked = false,
            mirrorFront = true,
            look = StudioLook.Params(),
            includeType = false,
        )
        assertFalse(embedded.has("type"))
        assertEquals("ack", embedded.getString("source"))
        assertTrue(embedded.getBoolean("torch"))
        assertEquals(1.0 / 3.0, embedded.getDouble("exposure_step"), 1e-5)
    }

    @Test
    fun rotationHelpersValidateParityAndOrientationDeadbands() {
        assertEquals(0, Protocol.sanitizeRotation(0))
        assertEquals(90, Protocol.sanitizeRotation(90))
        assertEquals(180, Protocol.sanitizeRotation(180))
        assertEquals(270, Protocol.sanitizeRotation(270))
        assertNull(Protocol.sanitizeRotation(45))
        assertNull(Protocol.sanitizeRotation(-90))
        assertNull(Protocol.sanitizeRotation(360))
        assertNull(Protocol.sanitizeRotation(null))

        assertTrue(Protocol.isSameRotationParity(0, 180))
        assertTrue(Protocol.isSameRotationParity(90, 270))
        assertFalse(Protocol.isSameRotationParity(0, 90))
        assertFalse(Protocol.isSameRotationParity(180, 270))

        // Unknown / flat phone keeps current rotation.
        assertEquals(0, Protocol.mapDeviceOrientationToRotation(-1, 0))
        assertEquals(180, Protocol.mapDeviceOrientationToRotation(-1, 180))

        // Cardinal mappings ((90 - deviceOrientation) mod 360 -> PhoneCam upright angle).
        assertEquals(90, Protocol.mapDeviceOrientationToRotation(0, 0))     // portrait upright
        assertEquals(90, Protocol.mapDeviceOrientationToRotation(355, 0))   // wrap near 0
        assertEquals(0, Protocol.mapDeviceOrientationToRotation(90, 90))    // landscape top-RIGHT (left edge up)
        assertEquals(270, Protocol.mapDeviceOrientationToRotation(180, 0))  // portrait upside-down
        assertEquals(180, Protocol.mapDeviceOrientationToRotation(270, 90)) // landscape top-LEFT (right edge up)

        // Diagonal deadbands (29..61, 119..151, 209..241, 299..331) retain current rotation.
        assertEquals(0, Protocol.mapDeviceOrientationToRotation(45, 0))
        assertEquals(90, Protocol.mapDeviceOrientationToRotation(135, 90))
        assertEquals(180, Protocol.mapDeviceOrientationToRotation(225, 180))
        assertEquals(270, Protocol.mapDeviceOrientationToRotation(315, 270))

        val obj = Protocol.buildCameraStateJson(
            source = "phone",
            zoomRatio = 1f,
            minZoom = 1f,
            maxZoom = 8f,
            torchSupported = false,
            torchEnabled = false,
            exposureEv = 0,
            exposureMin = -4,
            exposureMax = 4,
            exposureStep = 0.25f,
            focusSupported = true,
            aeAfLocked = false,
            mirrorFront = true,
            look = StudioLook.Params(),
            rotation = 180,
            autoRotate = true,
            requestedRotation = 90,
        )
        assertEquals(180, obj.getInt("rotation"))
        assertTrue(obj.getBoolean("auto_rotate"))
        assertEquals(90, obj.getInt("requested_rotation"))
    }
}
