package com.phonecam.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingManagerTest {
    private val validFp = "a".repeat(64)
    private val otherFp = "b".repeat(64)
    private val validToken = "0123456789abcdef0123456789abcdef"

    @Test
    fun parseValidQrPayload() {
        val json = """{"v":1,"kind":"phonecam-pair","laptop_fp":"$validFp","token":"$validToken","name":"ThinkPad"}"""
        val parsed = PairingManager.parseQrPayload(json)
        assertNotNull(parsed)
        assertEquals(validFp, parsed!!.laptopFp)
        assertEquals(validToken, parsed.token)
        assertEquals("ThinkPad", parsed.name)
    }

    @Test
    fun rejectsInvalidQrPayloads() {
        assertNull(PairingManager.parseQrPayload("not-json"))
        assertNull(
            PairingManager.parseQrPayload(
                """{"v":2,"kind":"phonecam-pair","laptop_fp":"$validFp","token":"$validToken","name":"X"}""",
            ),
        )
        assertNull(
            PairingManager.parseQrPayload(
                """{"v":1,"kind":"other","laptop_fp":"$validFp","token":"$validToken","name":"X"}""",
            ),
        )
        assertNull(
            PairingManager.parseQrPayload(
                """{"v":1,"kind":"phonecam-pair","laptop_fp":"${"A".repeat(64)}","token":"$validToken","name":"X"}""",
            ),
        )
        assertNull(
            PairingManager.parseQrPayload(
                """{"v":1,"kind":"phonecam-pair","laptop_fp":"$validFp","token":"short","name":"X"}""",
            ),
        )
    }

    @Test
    fun qrPairingIsSingleUseAndPinVerified() {
        var now = 1_000L
        val pm = PairingManager(clockMs = { now })
        val payload = PairingManager.QrPairPayload(validFp, validToken, "WorkLaptop")
        pm.startQrPairing(payload)

        assertTrue(pm.isActive())
        assertEquals(PairingManager.VerifyResult.Mismatch(2), pm.verifyQr(otherFp, validToken))
        assertEquals(PairingManager.VerifyResult.Ok("WorkLaptop"), pm.verifyQr(validFp, validToken))
        assertFalse(pm.isActive())
        assertEquals(PairingManager.VerifyResult.NotActive, pm.verifyQr(validFp, validToken))
    }

    @Test
    fun qrPairingExpiresAfter60Seconds() {
        var now = 10_000L
        val pm = PairingManager(clockMs = { now })
        pm.startQrPairing(PairingManager.QrPairPayload(validFp, validToken, "Laptop"))

        now += 59_999L
        assertTrue(pm.isActive())
        assertEquals(1, pm.remainingSeconds())

        now += 1L
        assertFalse(pm.isActive())
        assertEquals(PairingManager.VerifyResult.NotActive, pm.verifyQr(validFp, validToken))
    }

    @Test
    fun codePairingLocksOutAfterThreeWrongAttempts() {
        var now = 0L
        val pm = PairingManager(clockMs = { now })
        val (code, _) = pm.startCodePairing()
        assertTrue(Regex("^[0-9]{6}$").matches(code))
        val wrong = if (code == "000000") "111111" else "000000"

        assertEquals(PairingManager.VerifyResult.Mismatch(2), pm.verifyCode(wrong))
        assertEquals(PairingManager.VerifyResult.Mismatch(1), pm.verifyCode(wrong))
        assertEquals(PairingManager.VerifyResult.TooManyAttempts, pm.verifyCode(wrong))
        assertFalse(pm.isActive())
        assertNull(pm.currentCodeForDisplay())
        assertEquals(PairingManager.VerifyResult.NotActive, pm.verifyCode(code))
    }

    @Test
    fun cancelWipesSecret() {
        val pm = PairingManager()
        val (code, _) = pm.startCodePairing()
        assertEquals(code, pm.currentCodeForDisplay())
        pm.cancel()
        assertFalse(pm.isActive())
        assertNull(pm.currentCodeForDisplay())
        assertEquals(PairingManager.VerifyResult.NotActive, pm.verifyCode(code))
    }
}
