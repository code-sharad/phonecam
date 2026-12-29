package com.phonecam.companion

import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Wire framing, constants, and pure helpers for PhoneCam Companion Protocol v1.
 *
 * Header format (13 bytes, big-endian):
 *   offset 0..0   uint8   msg_type
 *   offset 1..4   uint32  payload_len  (max 8 * 1024 * 1024)
 *   offset 5..12  uint64  pts_us       (monotonic microseconds from stream start; 0 for CTRL/HEARTBEAT)
 *   offset 13..   bytes   payload
 */
object Protocol {
    const val PROTOCOL_VERSION = 1
    const val DEFAULT_PORT = 42100
    const val HEADER_SIZE = 13
    const val MAX_PAYLOAD = 8 * 1024 * 1024
    const val HEARTBEAT_INTERVAL_MS = 2_000L
    const val READ_TIMEOUT_MS = 12_000

    const val MSG_CTRL: Byte = 0x01
    const val MSG_VIDEO: Byte = 0x02
    const val MSG_AUDIO: Byte = 0x03
    const val MSG_HEARTBEAT: Byte = 0x04

    const val AUDIO_SAMPLE_RATE = 48_000
    const val AUDIO_CHANNELS = 1
    const val AUDIO_BITRATE = 128_000
    const val AUDIO_FREQ_INDEX_48K = 3
    const val AAC_PROFILE_LC = 2
    const val AAC_FRAME_SAMPLES = 1024L

    private val EMPTY_BYTES = ByteArray(0)
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    data class Frame(
        val type: Byte,
        val ptsUs: Long,
        val payload: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Frame) return false
            return type == other.type &&
                ptsUs == other.ptsUs &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = type.hashCode()
            result = 31 * result + ptsUs.hashCode()
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    fun encodeHeader(type: Byte, payloadLen: Int, ptsUs: Long): ByteArray {
        require(isValidMsgType(type)) { "Invalid message type: $type" }
        require(payloadLen in 0..MAX_PAYLOAD) { "Payload length out of range: $payloadLen" }
        require(ptsUs >= 0L) { "ptsUs must be non-negative: $ptsUs" }

        val header = ByteArray(HEADER_SIZE)
        header[0] = type
        header[1] = ((payloadLen ushr 24) and 0xFF).toByte()
        header[2] = ((payloadLen ushr 16) and 0xFF).toByte()
        header[3] = ((payloadLen ushr 8) and 0xFF).toByte()
        header[4] = (payloadLen and 0xFF).toByte()
        header[5] = ((ptsUs ushr 56) and 0xFFL).toByte()
        header[6] = ((ptsUs ushr 48) and 0xFFL).toByte()
        header[7] = ((ptsUs ushr 40) and 0xFFL).toByte()
        header[8] = ((ptsUs ushr 32) and 0xFFL).toByte()
        header[9] = ((ptsUs ushr 24) and 0xFFL).toByte()
        header[10] = ((ptsUs ushr 16) and 0xFFL).toByte()
        header[11] = ((ptsUs ushr 8) and 0xFFL).toByte()
        header[12] = (ptsUs and 0xFFL).toByte()
        return header
    }

    /**
     * Reads one framed message from [input].
     * Returns null on clean EOF before the first byte of the header.
     * Throws [EOFException] on truncated header/payload, [IOException] on invalid framing.
     */
    @Throws(IOException::class)
    fun readFrame(input: InputStream): Frame? {
        val header = ByteArray(HEADER_SIZE)
        val first = input.read()
        if (first == -1) {
            return null
        }
        header[0] = first.toByte()
        readFully(input, header, 1, HEADER_SIZE - 1)

        val type = header[0]
        if (!isValidMsgType(type)) {
            throw IOException("Unknown frame type: 0x%02x".format(type.toInt() and 0xFF))
        }

        val payloadLenUnsigned =
            ((header[1].toLong() and 0xFFL) shl 24) or
                ((header[2].toLong() and 0xFFL) shl 16) or
                ((header[3].toLong() and 0xFFL) shl 8) or
                (header[4].toLong() and 0xFFL)
        if (payloadLenUnsigned > MAX_PAYLOAD.toLong()) {
            throw IOException("Payload length exceeds limit: $payloadLenUnsigned")
        }
        val payloadLen = payloadLenUnsigned.toInt()

        val ptsUs =
            ((header[5].toLong() and 0xFFL) shl 56) or
                ((header[6].toLong() and 0xFFL) shl 48) or
                ((header[7].toLong() and 0xFFL) shl 40) or
                ((header[8].toLong() and 0xFFL) shl 32) or
                ((header[9].toLong() and 0xFFL) shl 24) or
                ((header[10].toLong() and 0xFFL) shl 16) or
                ((header[11].toLong() and 0xFFL) shl 8) or
                (header[12].toLong() and 0xFFL)
        if (ptsUs < 0L) {
            throw IOException("Timestamp exceeds signed 64-bit range")
        }

        val payload = if (payloadLen == 0) {
            EMPTY_BYTES
        } else {
            ByteArray(payloadLen).also { readFully(input, it, 0, payloadLen) }
        }
        return Frame(type = type, ptsUs = ptsUs, payload = payload)
    }

    @Throws(IOException::class)
    private fun readFully(input: InputStream, buffer: ByteArray, offset: Int, length: Int) {
        var total = 0
        while (total < length) {
            val read = input.read(buffer, offset + total, length - total)
            if (read == -1) {
                throw EOFException("Unexpected EOF after $total of $length bytes")
            }
            total += read
        }
    }

    fun isValidMsgType(type: Byte): Boolean =
        type == MSG_CTRL || type == MSG_VIDEO || type == MSG_AUDIO || type == MSG_HEARTBEAT

    fun parseCtrlJson(payload: ByteArray): JSONObject {
        val text = payload.toString(Charsets.UTF_8)
        return JSONObject(text)
    }

    fun errorJson(code: String, message: String): JSONObject =
        JSONObject()
            .put("type", "error")
            .put("code", code)
            .put("message", message)

    fun stoppedJson(reason: String): JSONObject =
        JSONObject()
            .put("type", "stopped")
            .put("reason", reason)

    sealed class FocusCommand {
        data class Point(val x: Float, val y: Float) : FocusCommand()
        data object Reset : FocusCommand()
    }

    /**
     * Validates a `set_focus` control payload. Returns [FocusCommand.Reset] when [reset] is true,
     * [FocusCommand.Point] for finite coordinates in `[0.0, 1.0]`, or null when invalid.
     */
    fun parseFocusCommand(reset: Boolean, x: Double?, y: Double?): FocusCommand? {
        if (reset) return FocusCommand.Reset
        if (x == null || y == null || !x.isFinite() || !y.isFinite()) return null
        if (x < 0.0 || x > 1.0 || y < 0.0 || y > 1.0) return null
        return FocusCommand.Point(x.toFloat(), y.toFloat())
    }

    /**
     * Validates a `set_zoom` ratio and clamps it to the active camera's `[minZoom, maxZoom]` range.
     */
    fun sanitizeZoomRatio(raw: Double?, minZoom: Float, maxZoom: Float): Float? {
        if (raw == null || !raw.isFinite() || raw <= 0.0) return null
        val safeMin = if (minZoom.isFinite() && minZoom > 0f) minZoom else 1f
        val safeMax = if (maxZoom.isFinite() && maxZoom >= safeMin) maxZoom else safeMin
        return raw.toFloat().coerceIn(safeMin, safeMax)
    }

    /**
     * Clamps an exposure compensation index to the active camera's `[minEv, maxEv]` range.
     */
    fun sanitizeExposureEv(raw: Int?, minEv: Int, maxEv: Int): Int? {
        if (raw == null) return null
        val safeMax = if (maxEv >= minEv) maxEv else minEv
        return raw.coerceIn(minEv, safeMax)
    }

    /**
     * Validates a PhoneCam clockwise rotation angle. Strictly accepts 0, 90, 180, or 270.
     */
    fun sanitizeRotation(raw: Int?): Int? =
        if (raw == 0 || raw == 90 || raw == 180 || raw == 270) raw else null

    /**
     * True when two valid rotations share the same output dimensions (0<->180 or 90<->270).
     */
    fun isSameRotationParity(a: Int, b: Int): Boolean =
        ((a % 180) + 180) % 180 == ((b % 180) + 180) % 180

    /**
     * Maps Android OrientationEventListener degrees (0=portrait upright, 90=left edge up / top-RIGHT,
     * 180=upside down, 270=right edge up / top-LEFT; -1=unknown) into PhoneCam rotation (0=landscape
     * top-RIGHT, 90=portrait upright, 180=landscape top-LEFT, 270=portrait upside-down)
     * using a +/-28 degree acceptance window around each cardinal angle to avoid jitter.
     */
    fun mapDeviceOrientationToRotation(orientationDeg: Int, currentRotation: Int): Int {
        if (orientationDeg < 0) return currentRotation
        val norm = ((orientationDeg % 360) + 360) % 360
        val cardinal = when {
            norm <= 28 || norm >= 332 -> 0
            norm in 62..118 -> 90
            norm in 152..208 -> 180
            norm in 242..298 -> 270
            else -> return currentRotation
        }
        return (90 - cardinal + 360) % 360
    }

    /**
     * Builds the `camera_state` JSON payload describing hardware capabilities and active settings.
     */
    fun buildCameraStateJson(
        source: String,
        zoomRatio: Float,
        minZoom: Float,
        maxZoom: Float,
        torchSupported: Boolean,
        torchEnabled: Boolean,
        exposureEv: Int,
        exposureMin: Int,
        exposureMax: Int,
        exposureStep: Float,
        focusSupported: Boolean,
        aeAfLocked: Boolean,
        mirrorFront: Boolean,
        look: StudioLook.Params,
        rotation: Int = 0,
        autoRotate: Boolean = false,
        requestedRotation: Int? = null,
        includeType: Boolean = true,
    ): JSONObject {
        val clampedLook = look.clamped()
        val safeStep = if (exposureStep.isFinite() && exposureStep > 0f) exposureStep else (1f / 3f)
        val safeRot = sanitizeRotation(rotation) ?: 0
        val obj = JSONObject()
        if (includeType) obj.put("type", "camera_state")
        obj.put("source", source)
            .put("zoom", zoomRatio.toDouble())
            .put("min_zoom", minZoom.toDouble())
            .put("max_zoom", maxZoom.toDouble())
            .put("torch_supported", torchSupported)
            .put("torch", torchSupported && torchEnabled)
            .put("exposure_ev", exposureEv)
            .put("exposure_min", exposureMin)
            .put("exposure_max", exposureMax)
            .put("exposure_step", safeStep.toDouble())
            .put("focus_supported", focusSupported)
            .put("ae_af_locked", aeAfLocked)
            .put("mirror_front", mirrorFront)
            .put("rotation", safeRot)
            .put("auto_rotate", autoRotate)
            .put(
                "look",
                JSONObject()
                    .put("preset", clampedLook.preset.id)
                    .put("intensity", clampedLook.intensity.toDouble())
                    .put("brightness", clampedLook.brightness.toDouble())
                    .put("warmth", clampedLook.warmth.toDouble())
                    .put("vignette", clampedLook.vignette.toDouble()),
            )
        if (requestedRotation != null) {
            sanitizeRotation(requestedRotation)?.let { obj.put("requested_rotation", it) }
        }
        return obj
    }

    fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return toLowerHex(digest)
    }

    fun toLowerHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8),
        )

    /**
     * Checks whether an Annex-B H.264 access unit starts with or contains an IDR (5) or SPS (7) NAL.
     */
    fun isH264Keyframe(payload: ByteArray): Boolean {
        var i = 0
        val limit = payload.size - 4
        while (i <= limit) {
            val scLen = when {
                payload[i] == 0.toByte() &&
                    payload[i + 1] == 0.toByte() &&
                    payload[i + 2] == 0.toByte() &&
                    payload[i + 3] == 1.toByte() -> 4
                payload[i] == 0.toByte() &&
                    payload[i + 1] == 0.toByte() &&
                    payload[i + 2] == 1.toByte() -> 3
                else -> 0
            }
            if (scLen > 0) {
                val nalIdx = i + scLen
                if (nalIdx < payload.size) {
                    val nalType = payload[nalIdx].toInt() and 0x1F
                    if (nalType == 5 || nalType == 7) {
                        return true
                    }
                    // Skip past SPS/PPS/SEI/AUD header bytes, stop after encountering a non-IDR VCL slice.
                    if (nalType in 1..4) {
                        return false
                    }
                    i = nalIdx + 1
                    continue
                }
            }
            i++
        }
        return false
    }

    /**
     * Checks whether an Annex-B H.265/HEVC access unit contains an IRAP (16..21) or VPS (32) NAL.
     */
    fun isHevcKeyframe(payload: ByteArray): Boolean {
        var i = 0
        val limit = payload.size - 4
        while (i <= limit) {
            val scLen = when {
                payload[i] == 0.toByte() &&
                    payload[i + 1] == 0.toByte() &&
                    payload[i + 2] == 0.toByte() &&
                    payload[i + 3] == 1.toByte() -> 4
                payload[i] == 0.toByte() &&
                    payload[i + 1] == 0.toByte() &&
                    payload[i + 2] == 1.toByte() -> 3
                else -> 0
            }
            if (scLen > 0) {
                val nalIdx = i + scLen
                if (nalIdx < payload.size) {
                    val nalType = (payload[nalIdx].toInt() shr 1) and 0x3F
                    if (nalType in 16..21 || nalType == 32) {
                        return true
                    }
                    if (nalType in 0..9) {
                        return false
                    }
                    i = nalIdx + 1
                    continue
                }
            }
            i++
        }
        return false
    }

    fun isVideoKeyframe(payload: ByteArray, codec: String): Boolean =
        if (codec == "hevc") isHevcKeyframe(payload) else isH264Keyframe(payload)

    /**
     * Builds a 7-byte MPEG-4 ADTS header (protection_absent=1, no CRC) for one raw AAC frame.
     * Defaults match the PhoneCam contract: AAC-LC (profile=2), 48 kHz (freqIdx=3), mono (chanCfg=1).
     */
    fun buildAdtsHeader(
        aacFrameLen: Int,
        sampleRateIdx: Int = AUDIO_FREQ_INDEX_48K,
        channelConfig: Int = AUDIO_CHANNELS,
        profile: Int = AAC_PROFILE_LC,
    ): ByteArray {
        require(aacFrameLen >= 0) { "AAC frame length must be non-negative: $aacFrameLen" }
        val packetLen = aacFrameLen + 7
        require(packetLen <= 0x1FFF) { "ADTS packet length exceeds 13-bit max: $packetLen" }
        require(profile in 1..4) { "Invalid AAC profile: $profile" }
        require(sampleRateIdx in 0..12) { "Invalid sample rate index: $sampleRateIdx" }
        require(channelConfig in 0..7) { "Invalid channel config: $channelConfig" }

        val adtsProfile = profile - 1
        return byteArrayOf(
            0xFF.toByte(),
            0xF1.toByte(), // MPEG-4 (ID=0), layer=00, protection_absent=1
            (((adtsProfile and 0x03) shl 6) or
                ((sampleRateIdx and 0x0F) shl 2) or
                ((channelConfig ushr 2) and 0x01)).toByte(),
            (((channelConfig and 0x03) shl 6) or
                ((packetLen ushr 11) and 0x03)).toByte(),
            ((packetLen ushr 3) and 0xFF).toByte(),
            (((packetLen and 0x07) shl 5) or 0x1F).toByte(),
            0xFC.toByte(), // buffer fullness 0x7FF (VBR), 1 raw data block (0)
        )
    }

    /**
     * Thread-safe writer serializing control, heartbeat, video, and audio frames on one TLS stream.
     */
    class FrameWriter(private val out: OutputStream) {
        private val lock = Any()

        @Throws(IOException::class)
        fun writeFrame(type: Byte, ptsUs: Long, payload: ByteArray = EMPTY_BYTES) {
            val header = encodeHeader(type, payload.size, ptsUs)
            synchronized(lock) {
                out.write(header)
                if (payload.isNotEmpty()) {
                    out.write(payload)
                }
                out.flush()
            }
        }

        @Throws(IOException::class)
        fun writeJson(obj: JSONObject) {
            val bytes = obj.toString().toByteArray(Charsets.UTF_8)
            writeFrame(MSG_CTRL, 0L, bytes)
        }

        @Throws(IOException::class)
        fun writeHeartbeat() {
            writeFrame(MSG_HEARTBEAT, 0L, EMPTY_BYTES)
        }
    }
}
