package com.raaka.agent

import com.raaka.agent.automation.NotificationRedaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class NotificationRedactionTest {
    @Test
    fun otpCodesRedacted() {
        val out = NotificationRedaction.redact("Your OTP is 123456, do not share")
        assertFalse(out.contains("123456"))
    }

    @Test
    fun bankCodesRedacted() {
        val out = NotificationRedaction.redact("Bank alert: code 998877 debited")
        assertFalse(out.contains("998877"))
    }

    @Test
    fun normalTextKeptAndCapped() {
        assertEquals("Meeting at 1230", NotificationRedaction.redact("Meeting at 1230"))
        assertEquals(300, NotificationRedaction.redact("x".repeat(500)).length)
    }
}
