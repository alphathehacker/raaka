package com.raaka.agent

import com.raaka.agent.automation.CursorMotion
import com.raaka.agent.automation.CursorPoint
import com.raaka.agent.automation.TapMethod
import com.raaka.agent.automation.UiBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorMotionTest {

    @Test
    fun clickFailureChoosesGestureFallback() {
        assertTrue(CursorMotion.shouldGestureFallback(clickAccepted = false, hasValidBounds = true))
    }

    @Test
    fun clickSuccessSkipsGestureFallback() {
        assertFalse(CursorMotion.shouldGestureFallback(clickAccepted = true, hasValidBounds = true))
        // No valid target on screen: never gesture blindly.
        assertFalse(CursorMotion.shouldGestureFallback(clickAccepted = false, hasValidBounds = false))
    }

    @Test
    fun editableFieldsGetFocusAttemptButPasswordFieldsNever() {
        assertTrue(CursorMotion.shouldAttemptFocus(editable = true, isPassword = false))
        assertFalse(CursorMotion.shouldAttemptFocus(editable = true, isPassword = true))
        assertFalse(CursorMotion.shouldAttemptFocus(editable = false, isPassword = false))
    }

    @Test
    fun cursorPathStartsEndsAndEasesMonotonically() {
        val from = CursorPoint(100f, 200f)
        val to = CursorPoint(900f, 1600f)
        val path = CursorMotion.pathPoints(from, to, steps = 20)
        assertEquals(21, path.size)
        assertEquals(from, path.first())
        assertEquals(to, path.last())
        for (i in 1 until path.size) {
            assertTrue("x monotonic at $i", path[i].x >= path[i - 1].x)
            assertTrue("y monotonic at $i", path[i].y >= path[i - 1].y)
        }
        assertEquals(0f, CursorMotion.easeInOut(0f), 0.0001f)
        assertEquals(1f, CursorMotion.easeInOut(1f), 0.0001f)
        assertEquals(0.5f, CursorMotion.easeInOut(0.5f), 0.0001f)
        // Out-of-range t is clamped, never overshoots the target.
        assertEquals(to, CursorMotion.interpolate(from, to, 2f))
        assertEquals(from, CursorMotion.interpolate(from, to, -1f))
    }

    @Test
    fun boundsCenterIsClampedToScreen() {
        // WhatsApp-style search bar fully on screen.
        assertEquals(
            CursorPoint(540f, 180f),
            CursorMotion.boundsCenterClamped(UiBounds(40, 120, 1040, 240), 1080, 2400),
        )
        // Partially off-screen element: center clamped inside.
        assertEquals(
            CursorPoint(1080f, 0f),
            CursorMotion.boundsCenterClamped(UiBounds(1000, -200, 1400, 100), 1080, 2400),
        )
        // Empty/invalid bounds: no cursor target, no blind gesture.
        assertNull(CursorMotion.boundsCenterClamped(UiBounds(0, 0, 0, 0), 1080, 2400))
        assertNull(CursorMotion.boundsCenterClamped(null, 1080, 2400))
        assertEquals(
            CursorPoint(0f, 2400f),
            CursorMotion.clampToScreen(CursorPoint(-50f, 9999f), 1080, 2400),
        )
    }

    @Test
    fun scrollPathFollowsGestureStartToEnd() {
        val from = CursorPoint(540f, 1728f)
        val to = CursorPoint(540f, 672f)
        val path = CursorMotion.linearPathPoints(from, to, steps = 10)
        assertEquals(from, path.first())
        assertEquals(to, path.last())
        for (i in 1 until path.size) {
            assertTrue("scroll y decreases at $i", path[i].y <= path[i - 1].y)
            assertEquals(540f, path[i].x, 0.001f)
        }
        // Move duration is bounded so tasks stay snappy.
        assertTrue(CursorMotion.moveDurationMs(from, from) in 180L..480L)
        assertTrue(CursorMotion.moveDurationMs(CursorPoint(0f, 0f), CursorPoint(1080f, 2400f)) in 180L..480L)
    }

    @Test
    fun tapMethodWireNamesAreStable() {
        assertEquals("accessibility_click", TapMethod.ACCESSIBILITY_CLICK.wire)
        assertEquals("gesture_fallback", TapMethod.GESTURE_FALLBACK.wire)
        assertEquals("focus_and_gesture", TapMethod.FOCUS_AND_GESTURE.wire)
        assertEquals("failed", TapMethod.FAILED.wire)
    }
}
