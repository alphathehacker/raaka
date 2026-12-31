package com.raaka.agent

import com.raaka.agent.automation.CursorLabel
import com.raaka.agent.automation.CursorMotion
import com.raaka.agent.automation.CursorPoint
import com.raaka.agent.automation.TapMethod
import com.raaka.agent.automation.TapNodeFlags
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
        assertTrue(CursorMotion.moveDurationMs(from, from) in 90L..200L)
        assertTrue(CursorMotion.moveDurationMs(CursorPoint(0f, 0f), CursorPoint(1080f, 2400f)) in 90L..200L)
    }

    @Test
    fun tapMethodWireNamesAreStable() {
        assertEquals("accessibility_click", TapMethod.ACCESSIBILITY_CLICK.wire)
        assertEquals("gesture_fallback", TapMethod.GESTURE_FALLBACK.wire)
        assertEquals("focus_and_gesture", TapMethod.FOCUS_AND_GESTURE.wire)
        assertEquals("failed", TapMethod.FAILED.wire)
    }

    @Test
    fun smallWindowPlacementKeepsTipExactIncludingEdges() {
        // Center target: window offset by tip, tip local == tip offset.
        val mid = CursorMotion.windowPlacement(CursorPoint(540f, 1200f), 1080, 2400, 288, 144f, 120f)
        assertEquals(396, mid.windowX); assertEquals(1080, mid.windowY)
        assertEquals(144f, mid.tipLocalX, 0.01f); assertEquals(120f, mid.tipLocalY, 0.01f)
        // Top-left edge: window clamped to 0, tip still exactly on target.
        val tl = CursorMotion.windowPlacement(CursorPoint(10f, 20f), 1080, 2400, 288, 144f, 120f)
        assertEquals(0, tl.windowX); assertEquals(0, tl.windowY)
        assertEquals(10f, tl.tipLocalX, 0.01f); assertEquals(20f, tl.tipLocalY, 0.01f)
        // Bottom-right edge: window clamped inside, tip exact.
        val br = CursorMotion.windowPlacement(CursorPoint(1070f, 2390f), 1080, 2400, 288, 144f, 120f)
        assertEquals(1080 - 288, br.windowX); assertEquals(2400 - 288, br.windowY)
        assertEquals(1070f - br.windowX, br.tipLocalX, 0.01f)
        assertEquals(2390f - br.windowY, br.tipLocalY, 0.01f)
        assertTrue(br.tipLocalX in 0f..288f && br.tipLocalY in 0f..288f)
    }

    @Test
    fun clickableAncestorSelectionSkipsNonClickableDisabledPassword() {
        fun f(clickable: Boolean, enabled: Boolean = true, password: Boolean = false) =
            TapNodeFlags(clickable, editable = false, enabled = enabled, isPassword = password)
        // Target itself clickable.
        assertEquals(0, CursorMotion.chooseClickableAncestor(listOf(f(true), f(true))))
        // WhatsApp-style: label not clickable, parent container is.
        assertEquals(1, CursorMotion.chooseClickableAncestor(listOf(f(false), f(true))))
        // Disabled/password clickables are skipped.
        assertEquals(2, CursorMotion.chooseClickableAncestor(listOf(f(false), f(true, enabled = false), f(true))))
        assertEquals(-1, CursorMotion.chooseClickableAncestor(listOf(f(false), f(true, password = true))))
        assertEquals(-1, CursorMotion.chooseClickableAncestor(emptyList()))
    }

    @Test
    fun typingDecisionNeverPasswordAndRetriesOnce() {
        assertTrue(CursorMotion.canTypeInto(TapNodeFlags(false, editable = true, enabled = true, isPassword = false)))
        assertFalse(CursorMotion.canTypeInto(TapNodeFlags(false, editable = true, enabled = true, isPassword = true)))
        assertFalse(CursorMotion.canTypeInto(TapNodeFlags(true, editable = false, enabled = true, isPassword = false)))
        assertEquals("done", CursorMotion.typingNextStep(true, alreadyRetried = false))
        assertEquals("refocus_and_set_text", CursorMotion.typingNextStep(false, alreadyRetried = false))
        assertEquals("failed", CursorMotion.typingNextStep(false, alreadyRetried = true))
        // Cursor stays visible through a task, not 1.6s.
        assertTrue(CursorMotion.IDLE_HIDE_DELAY_MS >= 6_000L)
    }

    @Test
    fun glideIsSnappyWith200msCap() {
        val origin = CursorPoint(0f, 0f)
        assertEquals(90L, CursorMotion.moveDurationMs(origin, origin))
        assertTrue(CursorMotion.moveDurationMs(origin, CursorPoint(540f, 342f)) <= 150L)
        assertEquals(200L, CursorMotion.moveDurationMs(origin, CursorPoint(1080f, 2400f)))
    }

    @Test
    fun cursorStaysVisibleWhileTaskActive() {
        // No short idle fade during a task; only the safety cap.
        assertEquals(
            CursorMotion.TASK_ACTIVE_SAFETY_HIDE_MS,
            CursorMotion.hideDelayMs(taskActive = true),
        )
        assertEquals(
            CursorMotion.TASK_ACTIVE_SAFETY_HIDE_MS,
            CursorMotion.hideDelayMs(taskActive = true, requestedMs = 2_000L),
        )
        assertEquals(2_000L, CursorMotion.hideDelayMs(taskActive = false, requestedMs = 2_000L))
        assertEquals(2_000L, CursorMotion.TASK_END_HIDE_DELAY_MS)
    }

    @Test
    fun capsuleWindowTipLandsExactlyAtEdges() {
        // 280x128dp window at density 3 = 840x384px, tip offset 420x252.
        val placement = CursorMotion.windowPlacement(
            CursorPoint(40f, 60f), 1080, 2400, 840, 384, 420f, 252f,
        )
        assertEquals(0, placement.windowX)
        assertEquals(0, placement.windowY)
        assertEquals(40f, placement.tipLocalX, 0.01f)
        assertEquals(60f, placement.tipLocalY, 0.01f)
        // Capsule centre clamped inside window even when tip is at edge.
        assertEquals(104f, CursorMotion.capsuleCenterX(40f, 100f, 840, 4f), 0.01f)
        assertEquals(736f, CursorMotion.capsuleCenterX(800f, 100f, 840, 4f), 0.01f)
    }

    @Test
    fun statusLabelDerivation() {
        assertEquals(
            "Opening WhatsApp…",
            CursorLabel.forAction("OPEN_APP", mapOf("package_name" to "com.whatsapp")),
        )
        assertEquals(
            "Opening Instagram…",
            CursorLabel.forAction("OPEN_APP", mapOf("package_name" to "com.instagram.android")),
        )
        assertEquals(
            "Tapping Ask Meta AI or Search…",
            CursorLabel.forAction("TAP_ELEMENT", mapOf("text" to "Ask Meta AI or Search")),
        )
        assertEquals(
            "Tapping search bar inner layout…",
            CursorLabel.forAction(
                "TAP_ELEMENT",
                mapOf("resource_id" to "com.whatsapp:id/search_bar_inner_layout"),
            ),
        )
        // Typed text is never echoed into the capsule.
        assertEquals(
            "Typing…",
            CursorLabel.forAction("TYPE_TEXT", mapOf("text" to "9989952149")),
        )
        assertEquals("Scrolling…", CursorLabel.forAction("SCROLL"))
        assertEquals("Looking at screen…", CursorLabel.forAction("GET_ACCESSIBILITY_TREE"))
        assertTrue(
            CursorLabel.forAction(
                "TAP_ELEMENT",
                mapOf("text" to "A very long element label that keeps going and going"),
            ).length <= CursorLabel.MAX_LABEL_CHARS,
        )
    }
}
