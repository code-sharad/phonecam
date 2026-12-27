package com.phonecam.companion

import org.json.JSONException
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Manages the single-use 60-second pairing window (QR token or 6-digit SAS code).
 *
 * Secrets stay in memory only, are wiped on success, cancel, expiry, or max failed attempts,
 * and are never logged.
 */
class PairingManager(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val random: SecureRandom = SecureRandom(),
) {
    enum class Mode {
        NONE,
        QR,
        CODE,
    }

    data class QrPairPayload(
        val laptopFp: String,
        val token: String,
        val name: String,
    )

    sealed class VerifyResult {
        data class Ok(val expectedName: String?) : VerifyResult()
        data object NotActive : VerifyResult()
        data class Mismatch(val attemptsLeft: Int) : VerifyResult()
        data object TooManyAttempts : VerifyResult()
    }

    private val lock = Any()
    private var mode: Mode = Mode.NONE
    private var expectedLaptopFp: String? = null
    private var secretToken: String? = null
    private var secretCode: String? = null
    private var expectedName: String? = null
    private var expiresAtMs: Long = 0L
    private var attempts: Int = 0

    fun startQrPairing(payload: QrPairPayload): Long = synchronized(lock) {
        require(SHA256_REGEX.matches(payload.laptopFp)) { "Invalid laptop fingerprint" }
        require(TOKEN_REGEX.matches(payload.token)) { "Invalid pairing token" }
        clearLocked()
        mode = Mode.QR
        expectedLaptopFp = payload.laptopFp
        secretToken = payload.token
        expectedName = sanitizeName(payload.name)
        expiresAtMs = clockMs() + WINDOW_TTL_MS
        attempts = 0
        expiresAtMs
    }

    fun startCodePairing(): Pair<String, Long> = synchronized(lock) {
        clearLocked()
        val code = "%06d".format(random.nextInt(1_000_000))
        mode = Mode.CODE
        secretCode = code
        expiresAtMs = clockMs() + WINDOW_TTL_MS
        attempts = 0
        code to expiresAtMs
    }

    fun cancel() = synchronized(lock) {
        clearLocked()
    }

    fun isActive(): Boolean = synchronized(lock) {
        expireIfNeededLocked()
        mode != Mode.NONE
    }

    fun currentMode(): Mode = synchronized(lock) {
        expireIfNeededLocked()
        mode
    }

    fun remainingSeconds(): Int = synchronized(lock) {
        expireIfNeededLocked()
        if (mode == Mode.NONE) return 0
        val remMs = expiresAtMs - clockMs()
        return if (remMs <= 0L) 0 else ((remMs + 999L) / 1000L).toInt()
    }

    fun currentCodeForDisplay(): String? = synchronized(lock) {
        expireIfNeededLocked()
        if (mode == Mode.CODE) secretCode else null
    }

    fun currentQrLaptopName(): String? = synchronized(lock) {
        expireIfNeededLocked()
        if (mode == Mode.QR) expectedName else null
    }

    fun verifyQr(peerSha256: String, token: String): VerifyResult = synchronized(lock) {
        expireIfNeededLocked()
        if (mode != Mode.QR) return VerifyResult.NotActive
        val expectedFp = expectedLaptopFp ?: return VerifyResult.NotActive
        val expectedTok = secretToken ?: return VerifyResult.NotActive
        val name = expectedName

        val normalizedPeerFp = peerSha256.lowercase()
        val fpOk = SHA256_REGEX.matches(normalizedPeerFp) &&
            Protocol.constantTimeEquals(normalizedPeerFp, expectedFp)
        val tokOk = TOKEN_REGEX.matches(token) &&
            Protocol.constantTimeEquals(token, expectedTok)

        if (fpOk && tokOk) {
            clearLocked()
            return VerifyResult.Ok(name)
        }

        attempts += 1
        if (attempts >= MAX_ATTEMPTS) {
            clearLocked()
            return VerifyResult.TooManyAttempts
        }
        return VerifyResult.Mismatch(MAX_ATTEMPTS - attempts)
    }

    fun verifyCode(code: String): VerifyResult = synchronized(lock) {
        expireIfNeededLocked()
        if (mode != Mode.CODE) return VerifyResult.NotActive
        val expected = secretCode ?: return VerifyResult.NotActive

        val codeOk = CODE_REGEX.matches(code) &&
            Protocol.constantTimeEquals(code, expected)
        if (codeOk) {
            clearLocked()
            return VerifyResult.Ok(null)
        }

        attempts += 1
        if (attempts >= MAX_ATTEMPTS) {
            clearLocked()
            return VerifyResult.TooManyAttempts
        }
        return VerifyResult.Mismatch(MAX_ATTEMPTS - attempts)
    }

    private fun expireIfNeededLocked() {
        if (mode != Mode.NONE && clockMs() >= expiresAtMs) {
            clearLocked()
        }
    }

    private fun clearLocked() {
        mode = Mode.NONE
        expectedLaptopFp = null
        secretToken = null
        secretCode = null
        expectedName = null
        expiresAtMs = 0L
        attempts = 0
    }

    companion object {
        const val WINDOW_TTL_MS = 60_000L
        const val MAX_ATTEMPTS = 3

        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
        private val TOKEN_REGEX = Regex("^[0-9a-f]{32}$")
        private val CODE_REGEX = Regex("^[0-9]{6}$")

        fun parseQrPayload(raw: String): QrPairPayload? {
            if (raw.length > 1024) return null
            val obj = try {
                JSONObject(raw)
            } catch (_: JSONException) {
                return null
            }
            if (obj.optInt("v", -1) != Protocol.PROTOCOL_VERSION) return null
            if (obj.optString("kind", "") != "phonecam-pair") return null

            val laptopFp = obj.optString("laptop_fp", "")
            val token = obj.optString("token", "")
            if (!SHA256_REGEX.matches(laptopFp)) return null
            if (!TOKEN_REGEX.matches(token)) return null

            val name = sanitizeName(obj.optString("name", "Laptop"))
            return QrPairPayload(laptopFp = laptopFp, token = token, name = name)
        }

        fun sanitizeName(raw: String): String {
            val cleaned = buildString(raw.length.coerceAtMost(64)) {
                for (ch in raw) {
                    if (ch >= ' ' && ch != '\u007F') {
                        append(ch)
                    }
                    if (length >= 64) break
                }
            }.trim()
            return if (cleaned.isEmpty()) "Laptop" else cleaned
        }
    }
}
