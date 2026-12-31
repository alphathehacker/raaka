package com.raaka.agent

import com.raaka.agent.automation.AccessibilityDriver
import com.raaka.agent.automation.AndroidController
import com.raaka.agent.automation.AppDriver
import com.raaka.agent.automation.InstalledAppInfo
import com.raaka.agent.automation.RawScreenObservation
import com.raaka.agent.automation.ScreenshotDriver
import com.raaka.agent.automation.GestureOutcome
import com.raaka.agent.automation.TapElementOutcome
import com.raaka.agent.automation.TypeTextOutcome
import com.raaka.agent.automation.TapMethod
import com.raaka.agent.automation.UiBounds
import com.raaka.agent.automation.UiNodeSnapshot
import com.raaka.agent.automation.UiTreeResult
import com.raaka.agent.capture.ScreenshotCaptureResult
import com.raaka.agent.data.ActionRequestPayload
import com.raaka.agent.data.AndroidActionType
import com.raaka.agent.data.ErrorCode
import com.raaka.agent.network.ActionDispatcher
import com.raaka.agent.safety.LocalSafetyGuard
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeAccessibilityDriver : AccessibilityDriver {
    var enabled = true
    var packageName = "com.android.settings"
    var nodes = listOf(
        UiNodeSnapshot("@e1", className = "TextView", text = "Internet", clickable = true, bounds = UiBounds(10, 100, 400, 200)),
        UiNodeSnapshot("@e2", className = "Switch", text = "Wi-Fi", clickable = true, checkable = true, checked = false, bounds = UiBounds(40, 250, 900, 350)),
        UiNodeSnapshot("@e3", className = "Button", text = "Pay ₹500", clickable = true, bounds = UiBounds(40, 500, 500, 600)),
        UiNodeSnapshot("@e4", className = "EditText", text = "Search", editable = true, resourceId = "search_box", bounds = UiBounds(40, 50, 900, 120)),
    )
    var tapCount = 0
    var backResult = true
    var homeResult = true
    var scrollResult = true
    var typeResult = true

    override fun isServiceEnabled(): Boolean = enabled
    override fun observeScreen(): RawScreenObservation = RawScreenObservation(
        packageName = packageName,
        activityName = "MainActivity",
        widthPx = 1080,
        heightPx = 2400,
        orientation = "portrait",
        isSecure = false,
        tree = UiTreeResult(
            packageName = packageName,
            activityName = "MainActivity",
            nodes = nodes,
            summary = "$packageName: ${nodes.joinToString(", ") { it.text }}",
        ),
    )

    var tapOutcome = TapElementOutcome(true, TapMethod.ACCESSIBILITY_CLICK)
    var lastTapHint: String? = null
    var lastTapText: String? = null
    override suspend fun tapElement(bounds: UiBounds?, text: String?, contentDescription: String?, resourceId: String?, hintText: String?): TapElementOutcome {
        lastTapText = text; lastTapHint = hintText
        tapCount++
        return tapOutcome
    }

    override suspend fun tapCoordinates(x: Float, y: Float, durationMs: Long): GestureOutcome {
        tapCount++
        return GestureOutcome(true, overlayAttached = true, gestureCompleted = true)
    }

    override suspend fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): GestureOutcome = GestureOutcome(true, overlayAttached = true, gestureCompleted = true)
    override suspend fun scrollSemantic(forward: Boolean): Boolean = scrollResult
    override suspend fun typeText(text: String, bounds: UiBounds?, resourceId: String?, hintText: String?): TypeTextOutcome = TypeTextOutcome(typeResult, method = if (typeResult) "set_text" else "failed", overlayAttached = true, nodeEditable = true)
    override fun pressBack(): Boolean = backResult
    override fun pressHome(): Boolean = homeResult
}

private class FakeScreenshotDriver : ScreenshotDriver {
    var consent = false
    var result = ScreenshotCaptureResult(
        ok = true,
        base64Png = "iVBORw0KGgo=",
        widthPx = 1080,
        heightPx = 2400,
        sha256 = "abc123",
        byteSize = 8,
    )

    override fun hasSessionConsent(): Boolean = consent
    override suspend fun capture(): ScreenshotCaptureResult = result
}

private class FakeAppDriver : AppDriver {
    val installed = listOf(
        InstalledAppInfo("com.android.settings", "Settings"),
        InstalledAppInfo("com.android.chrome", "Chrome"),
    )
    var onOpen: ((String) -> Boolean)? = null

    override fun listInstalledApps(query: String?): List<InstalledAppInfo> =
        if (query.isNullOrBlank()) installed else installed.filter { it.label.contains(query, true) }

    override fun findApp(nameOrPackage: String): InstalledAppInfo? =
        installed.firstOrNull { it.packageName == nameOrPackage || it.label.equals(nameOrPackage, true) }

    override suspend fun openApp(packageName: String): Boolean =
        onOpen?.invoke(packageName) ?: (packageName == "com.android.settings")
}

class AndroidControllerTest {

    private fun setup(): Triple<AndroidController, FakeAccessibilityDriver, LocalSafetyGuard> {
        val ax = FakeAccessibilityDriver()
        val guard = LocalSafetyGuard()
        val controller = AndroidController(
            accessibility = ax,
            screenshots = FakeScreenshotDriver(),
            apps = FakeAppDriver(),
            safetyGuard = guard,
            postActionSettleMs = 0L,
        )
        return Triple(controller, ax, guard)
    }

    @Test
    fun missingAccessibilityPermissionReturnsHonestError() = runBlocking {
        val (controller, ax, _) = setup()
        ax.enabled = false
        val res = controller.execute(ActionRequestPayload("a1", AndroidActionType.GET_SCREEN_STATE))
        assertFalse(res.ok)
        assertFalse(res.executed)
        assertEquals(ErrorCode.PERMISSION_REQUIRED, res.error?.code)
    }

    @Test
    fun screenshotDeniedAndSecureScreenReportedHonestly() = runBlocking {
        val ax = FakeAccessibilityDriver()
        val shots = FakeScreenshotDriver()
        val controller = AndroidController(ax, shots, FakeAppDriver(), LocalSafetyGuard(), postActionSettleMs = 0L)

        // Denied / no consent
        val denied = controller.execute(ActionRequestPayload("s1", AndroidActionType.CAPTURE_SCREENSHOT))
        assertFalse(denied.ok)
        assertEquals(ErrorCode.PERMISSION_REQUIRED, denied.error?.code)

        // Granted but FLAG_SECURE blank frame
        shots.consent = true
        shots.result = ScreenshotCaptureResult(
            ok = false,
            isLikelySecureOrBlank = true,
            errorCode = "SECURE_SCREEN",
            errorMessage = "Blank frame",
        )
        val secure = controller.execute(ActionRequestPayload("s2", AndroidActionType.CAPTURE_SCREENSHOT))
        assertFalse(secure.ok)
        assertEquals(ErrorCode.SECURE_SCREEN, secure.error?.code)

        // Normal capture
        shots.result = ScreenshotCaptureResult(ok = true, base64Png = "AAAA", widthPx = 1080, heightPx = 2400, sha256 = "deadbeef", byteSize = 3)
        val okShot = controller.execute(ActionRequestPayload("s3", AndroidActionType.CAPTURE_SCREENSHOT))
        assertTrue(okShot.ok)
        assertEquals("image/png", okShot.data["media_type"]?.toString()?.trim('"'))
    }

    @Test
    fun staleStateIdRejectedBeforeTap() = runBlocking {
        val (controller, ax, _) = setup()
        val obs = controller.execute(ActionRequestPayload("o1", AndroidActionType.GET_ACCESSIBILITY_TREE))
        assertTrue(obs.ok)
        val res = controller.execute(
            ActionRequestPayload(
                actionId = "t1",
                action = AndroidActionType.TAP_ELEMENT,
                stateId = "state-9999",
                arguments = buildJsonObject { put("element_id", "@e1") },
            ),
        )
        assertFalse(res.ok)
        assertEquals(ErrorCode.STATE_STALE, res.error?.code)
        assertEquals(0, ax.tapCount)
    }

    @Test
    fun backendCannotOverrideLocalSafetyGuard() = runBlocking {
        val (controller, ax, guard) = setup()
        val stateId = controller.execute(ActionRequestPayload("o1", AndroidActionType.GET_SCREEN_STATE)).screenState!!.stateId

        // Even though requiresConfirmation=false, tapping "Pay ₹500" must require local approval.
        val blockedPay = controller.execute(
            ActionRequestPayload(
                actionId = "pay-1",
                action = AndroidActionType.TAP_ELEMENT,
                stateId = stateId,
                requiresConfirmation = false,
                arguments = buildJsonObject { put("element_id", "@e3") },
            ),
        )
        assertFalse(blockedPay.ok)
        assertEquals(ErrorCode.CONFIRMATION_REQUIRED, blockedPay.error?.code)
        assertEquals(0, ax.tapCount)

        // Explicit one-time local approval allows execution exactly once.
        guard.grantLocalApproval("pay-1")
        val approvedPay = controller.execute(
            ActionRequestPayload(
                actionId = "pay-1",
                action = AndroidActionType.TAP_ELEMENT,
                stateId = stateId,
                requiresConfirmation = false,
                arguments = buildJsonObject { put("element_id", "@e3") },
            ),
        )
        assertTrue(approvedPay.ok)
        assertEquals(1, ax.tapCount)

        // Password / OTP strictly blocked even if backend asks.
        val otpBlocked = controller.execute(
            ActionRequestPayload(
                actionId = "otp-1",
                action = AndroidActionType.TYPE_TEXT,
                stateId = approvedPay.screenState!!.stateId,
                arguments = buildJsonObject { put("text", "my otp 123456") },
            ),
        )
        assertFalse(otpBlocked.ok)
        assertEquals(ErrorCode.POLICY_BLOCKED, otpBlocked.error?.code)
    }

    @Test
    fun killSwitchStopsAutomationImmediately() = runBlocking {
        val (controller, _, guard) = setup()
        guard.engageKillSwitch()
        val res = controller.execute(ActionRequestPayload("k1", AndroidActionType.OPEN_APP, arguments = buildJsonObject { put("package_name", "com.android.settings") }))
        assertFalse(res.ok)
        assertEquals(ErrorCode.POLICY_BLOCKED, res.error?.code)
    }

    @Test
    fun verificationDetectsPassAndFailure() = runBlocking {
        val (controller, ax, _) = setup()
        val pass = controller.execute(
            ActionRequestPayload(
                actionId = "v1",
                action = AndroidActionType.VERIFY_SCREEN_STATE,
                arguments = buildJsonObject {
                    put("expected_package", "com.android.settings")
                    put("expected_text", "Wi-Fi")
                    put("expected_checked", false)
                },
            ),
        )
        assertTrue(pass.ok)

        val fail = controller.execute(
            ActionRequestPayload(
                actionId = "v2",
                action = AndroidActionType.VERIFY_SCREEN_STATE,
                arguments = buildJsonObject {
                    put("expected_package", "com.android.settings")
                    put("expected_text", "Wi-Fi")
                    put("expected_checked", true)
                },
            ),
        )
        assertFalse(fail.ok)
        assertTrue(fail.error?.message?.contains("checked=false") == true)

        ax.enabled = true
        val apps = controller.execute(ActionRequestPayload("apps-1", AndroidActionType.LIST_INSTALLED_APPS))
        assertTrue(apps.ok)
        assertEquals("2", apps.data["count"]?.toString())
    }

    @Test
    fun dispatcherDeduplicatesActionIdAcrossReconnect() = runBlocking {
        val (controller, ax, guard) = setup()
        val dispatcher = ActionDispatcher(guard, controller)
        val stateId = dispatcher.dispatchAsync(ActionRequestPayload("init-1", AndroidActionType.GET_SCREEN_STATE)).screenState!!.stateId

        val tapReq = ActionRequestPayload(
            actionId = "tap-once-1",
            action = AndroidActionType.TAP_ELEMENT,
            stateId = stateId,
            arguments = buildJsonObject { put("element_id", "@e1") },
        )
        val first = dispatcher.dispatchAsync(tapReq)
        val second = dispatcher.dispatchAsync(tapReq)
        assertTrue(first.ok)
        assertTrue(second.ok)
        assertEquals(1, ax.tapCount)
        assertTrue(second.warnings.any { it.contains("Duplicate action_id suppressed") })
    }

    @Test
    fun cancellationReturnsActionCancelled() = runBlocking {
        val (controller, _, guard) = setup()
        val dispatcher = ActionDispatcher(guard, controller)
        var resultCode: ErrorCode? = null
        val job = launch {
            val res = dispatcher.dispatchAsync(
                ActionRequestPayload(
                    actionId = "wait-cancel-1",
                    action = AndroidActionType.WAIT,
                    arguments = buildJsonObject { put("duration_ms", 5_000) },
                ),
            )
            resultCode = res.error?.code
        }
        delay(50)
        job.cancel()
        job.join()
        assertEquals(ErrorCode.ACTION_CANCELLED, resultCode)
    }

    @Test
    fun supportsBackHomeScrollSwipeTapCoordinatesAndOpenApp() = runBlocking {
        val (controller, _, _) = setup()
        val open = controller.execute(
            ActionRequestPayload("open-1", AndroidActionType.OPEN_APP, arguments = buildJsonObject { put("package_name", "com.android.settings") }),
        )
        assertTrue(open.ok)
        val s1 = open.screenState!!.stateId

        val scroll = controller.execute(ActionRequestPayload("sc-1", AndroidActionType.SCROLL, stateId = s1, arguments = buildJsonObject { put("direction", "down") }))
        assertTrue(scroll.ok)
        val s2 = scroll.screenState!!.stateId

        val swipe = controller.execute(
            ActionRequestPayload(
                "sw-1",
                AndroidActionType.SWIPE,
                stateId = s2,
                arguments = buildJsonObject { put("start_x", 500); put("start_y", 1500); put("end_x", 500); put("end_y", 500) },
            ),
        )
        assertTrue(swipe.ok)
        val s3 = swipe.screenState!!.stateId

        val tapCoords = controller.execute(
            ActionRequestPayload(
                "tc-1",
                AndroidActionType.TAP_COORDINATES,
                stateId = s3,
                arguments = buildJsonObject { put("x", 200); put("y", 300) },
            ),
        )
        assertTrue(tapCoords.ok)
        val s4 = tapCoords.screenState!!.stateId

        val type = controller.execute(
            ActionRequestPayload(
                "ty-1",
                AndroidActionType.TYPE_TEXT,
                stateId = s4,
                arguments = buildJsonObject { put("element_id", "@e4"); put("text", "wifi") },
            ),
        )
        assertTrue(type.ok)

        assertTrue(controller.execute(ActionRequestPayload("bk-1", AndroidActionType.PRESS_BACK)).ok)
        assertTrue(controller.execute(ActionRequestPayload("hm-1", AndroidActionType.PRESS_HOME)).ok)

        // Invalid out-of-bounds tap_coordinates rejected honestly
        val badCoords = controller.execute(
            ActionRequestPayload(
                "tc-bad",
                AndroidActionType.TAP_COORDINATES,
                stateId = controller.stateTracker.currentState()!!.state.stateId,
                arguments = buildJsonObject { put("x", 9999); put("y", 9999) },
            ),
        )
        assertFalse(badCoords.ok)
        assertEquals(ErrorCode.INVALID_MESSAGE, badCoords.error?.code)
    }

    @Test
    fun tapGestureFallbackMethodIsReportedInResultData() = runBlocking {
        val (controller, ax, _) = setup()
        // Simulate WhatsApp search bar: ACTION_CLICK rejected, gesture+focus lands.
        ax.tapOutcome = TapElementOutcome(true, TapMethod.FOCUS_AND_GESTURE, focusAttempted = true, overlayAttached = true, gestureCompleted = true, nodeEditable = true, ancestorUsed = true)
        val stateId = controller.execute(
            ActionRequestPayload("o1", AndroidActionType.GET_ACCESSIBILITY_TREE),
        ).screenState!!.stateId
        val res = controller.execute(
            ActionRequestPayload(
                actionId = "t-search",
                action = AndroidActionType.TAP_ELEMENT,
                stateId = stateId,
                arguments = buildJsonObject { put("element_id", "@e4") },
            ),
        )
        assertTrue(res.ok)
        assertEquals("focus_and_gesture", res.data["tap_method"]?.toString()?.trim('"'))
        assertEquals("true", res.data["focus_attempted"]?.toString())
        assertEquals("true", res.data["overlay_attached"]?.toString())
        assertEquals("true", res.data["gesture_completed"]?.toString())
        assertEquals("true", res.data["ancestor_used"]?.toString())

        // Both click and gesture failing is an honest error, not a fake success.
        ax.tapOutcome = TapElementOutcome(false, TapMethod.FAILED, focusAttempted = true, overlayAttached = true, gestureCompleted = false)
        val stateId2 = controller.stateTracker.currentState()!!.state.stateId
        val failed = controller.execute(
            ActionRequestPayload(
                actionId = "t-search-2",
                action = AndroidActionType.TAP_ELEMENT,
                stateId = stateId2,
                arguments = buildJsonObject { put("element_id", "@e4") },
            ),
        )
        assertFalse(failed.ok)
        assertEquals(ErrorCode.INTERNAL_ERROR, failed.error?.code)
        // Diagnostics ride along on failure too.
        assertEquals("false", failed.data["gesture_completed"]?.toString())
        assertEquals("true", failed.data["overlay_attached"]?.toString())
    }
}
