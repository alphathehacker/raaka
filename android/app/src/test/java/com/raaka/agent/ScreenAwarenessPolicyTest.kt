package com.raaka.agent

import com.raaka.agent.automation.ScreenAwarenessPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenAwarenessPolicyTest {

    @Test
    fun ownOverlayContentChurnIgnoredButOpeningRaakaAllowed() {
        assertFalse(
            ScreenAwarenessPolicy.shouldSchedule(
                ScreenAwarenessPolicy.EVENT_WINDOW_CONTENT_CHANGED, "com.raaka.agent",
            ),
        )
        assertTrue(
            ScreenAwarenessPolicy.shouldSchedule(
                ScreenAwarenessPolicy.EVENT_WINDOW_STATE_CHANGED, "com.raaka.agent",
            ),
        )
        assertTrue(
            ScreenAwarenessPolicy.shouldSchedule(
                ScreenAwarenessPolicy.EVENT_WINDOW_CONTENT_CHANGED, "com.whatsapp",
            ),
        )
        assertFalse(ScreenAwarenessPolicy.shouldSchedule(1, "com.whatsapp"))
    }

    @Test
    fun debounceAndMinIntervalAndImmediateWindowChange() {
        assertEquals(0L, ScreenAwarenessPolicy.captureDelayMs(10_000, 9_900, immediate = true))
        assertEquals(300L, ScreenAwarenessPolicy.captureDelayMs(10_000, 0))
        // Captured 100ms ago: min interval 400ms dominates debounce.
        assertEquals(300L, ScreenAwarenessPolicy.captureDelayMs(10_000, 9_900))
        assertEquals(400L, ScreenAwarenessPolicy.captureDelayMs(10_000, 10_000))
    }

    @Test
    fun dedupeHashStableAndSensitiveToChange() {
        val a = ScreenAwarenessPolicy.summaryHash("com.whatsapp", "Home", "Search, Chats", 42)
        val b = ScreenAwarenessPolicy.summaryHash("com.whatsapp", "Home", "Search, Chats", 42)
        val c = ScreenAwarenessPolicy.summaryHash("com.whatsapp", "Home", "Search, Status", 42)
        assertEquals(a, b)
        assertTrue(ScreenAwarenessPolicy.isDuplicate(a, b))
        assertFalse(ScreenAwarenessPolicy.isDuplicate(a, c))
        assertFalse(ScreenAwarenessPolicy.isDuplicate(null, a))
    }

    @Test
    fun redactionDecision() {
        assertTrue(
            ScreenAwarenessPolicy.shouldRedact("com.bank.app", "Login", "Enter password", 0, false),
        )
        assertTrue(
            ScreenAwarenessPolicy.shouldRedact("com.whatsapp", "Home", "Chats", 1, false),
        )
        assertTrue(
            ScreenAwarenessPolicy.shouldRedact("com.whatsapp", "Home", "Chats", 0, true),
        )
        assertTrue(
            ScreenAwarenessPolicy.shouldRedact("com.phonepe.app", "UpiPinActivity", "", 0, false),
        )
        assertFalse(
            ScreenAwarenessPolicy.shouldRedact(
                "com.whatsapp", "HomeActivity", "com.whatsapp: Search, Chats", 0, false,
            ),
        )
    }
}
