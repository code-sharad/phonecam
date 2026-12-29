package com.phonecam.companion

import java.security.SecureRandom
import java.util.Locale

/**
 * Manages the single-use 60-second pairing window using a 6-digit PIN code.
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
        CODE,
    }

    sealed class VerifyResult {
        data class Ok(val expectedName: String?) : VerifyResult()
        data object NotActive : VerifyResult()
        data class Mismatch(val attemptsLeft: Int) : VerifyResult()
        data object TooManyAttempts : VerifyResult()
    }

    private val lock = Any()
    private var mode: Mode = Mode.NONE
    private var secretCode: String? = null
    private var expiresAtMs: Long = 0L
    private var attempts: Int = 0

    fun startCodePairing(): Pair<String, Long> = synchronized(lock) {
        clearLocked()
        val code = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000))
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
        secretCode = null
        expiresAtMs = 0L
        attempts = 0
    }

    companion object {
        const val WINDOW_TTL_MS = 60_000L
        const val MAX_ATTEMPTS = 3

        private val CODE_REGEX = Regex("^[0-9]{6}$")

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
