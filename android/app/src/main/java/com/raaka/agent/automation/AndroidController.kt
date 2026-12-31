package com.raaka.agent.automation

import com.raaka.agent.capture.AndroidScreenCaptureAdapter
import com.raaka.agent.capture.ScreenshotCaptureResult
import com.raaka.agent.data.ActionRequestPayload
import com.raaka.agent.data.ActionResultPayload
import com.raaka.agent.data.AndroidActionType
import com.raaka.agent.data.ErrorCode
import com.raaka.agent.data.ErrorPayload
import com.raaka.agent.data.ScreenStatePayload
import com.raaka.agent.safety.LocalSafetyGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Pure driver interfaces for executing controller operations on Android (or fakes in JVM tests).
 */
interface AccessibilityDriver {
    fun isServiceEnabled(): Boolean
    fun observeScreen(): RawScreenObservation
    suspend fun tapElement(bounds: UiBounds?, text: String?, contentDescription: String?, resourceId: String?, hintText: String?): TapElementOutcome
    suspend fun tapCoordinates(x: Float, y: Float, durationMs: Long): GestureOutcome
    suspend fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): GestureOutcome
    suspend fun scrollSemantic(forward: Boolean): Boolean
    suspend fun typeText(text: String, bounds: UiBounds?, resourceId: String?, hintText: String?): TypeTextOutcome
    fun pressBack(): Boolean
    fun pressHome(): Boolean

    /** Always-active cursor hook; default no-op for fakes. */
    fun setCursorTaskActive(active: Boolean, label: String?) {}

    /** Cheap foreground package for event-style polling; null if unknown. */
    fun foregroundPackage(): String? = null

    /** Run [block] with cursor hidden (screenshot capture). */
    suspend fun <T> withCursorHidden(block: suspend () -> T): T = block()
}

interface ClipboardDriver {
    /** Null when empty or blocked (Android 10+ background read restriction). */
    fun getText(): String?
    fun setText(text: String): Boolean
}

class LiveClipboardDriver(private val context: android.content.Context) : ClipboardDriver {
    private val manager: android.content.ClipboardManager?
        get() = context.getSystemService(android.content.ClipboardManager::class.java)

    override fun getText(): String? = runCatching {
        manager?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(context)?.toString()
    }.getOrNull()

    override fun setText(text: String): Boolean = runCatching {
        manager?.setPrimaryClip(android.content.ClipData.newPlainText("Raaka", text))
        true
    }.getOrDefault(false)
}

object NoopClipboardDriver : ClipboardDriver {
    override fun getText(): String? = null
    override fun setText(text: String): Boolean = false
}

interface ScreenshotDriver {
    fun hasSessionConsent(): Boolean
    suspend fun capture(): ScreenshotCaptureResult
}

interface AppDriver {
    fun listInstalledApps(query: String?): List<InstalledAppInfo>
    fun findApp(nameOrPackage: String): InstalledAppInfo?
    suspend fun openApp(packageName: String): Boolean
}

class LiveAccessibilityDriver : AccessibilityDriver {
    override fun isServiceEnabled(): Boolean = RaakaAccessibilityService.isRunning()
    override fun observeScreen(): RawScreenObservation =
        checkNotNull(RaakaAccessibilityService.instance) { "AccessibilityService is not enabled." }.observeScreen()

    override suspend fun tapElement(bounds: UiBounds?, text: String?, contentDescription: String?, resourceId: String?, hintText: String?): TapElementOutcome =
        RaakaAccessibilityService.instance?.tapElementByTarget(bounds, text, contentDescription, resourceId, hintText)
            ?: TapElementOutcome(false, TapMethod.FAILED)

    override suspend fun tapCoordinates(x: Float, y: Float, durationMs: Long): GestureOutcome =
        RaakaAccessibilityService.instance?.tapCoordinates(x, y, durationMs) ?: GestureOutcome(false)

    override suspend fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): GestureOutcome =
        RaakaAccessibilityService.instance?.swipe(startX, startY, endX, endY, durationMs) ?: GestureOutcome(false)

    override suspend fun scrollSemantic(forward: Boolean): Boolean =
        RaakaAccessibilityService.instance?.scrollSemantic(forward) ?: false

    override suspend fun typeText(text: String, bounds: UiBounds?, resourceId: String?, hintText: String?): TypeTextOutcome =
        RaakaAccessibilityService.instance?.typeTextIntoNode(text, bounds, resourceId, hintText) ?: TypeTextOutcome(false)

    override fun setCursorTaskActive(active: Boolean, label: String?) {
        RaakaAccessibilityService.setCursorTaskActive(active, label)
    }

    override fun foregroundPackage(): String? =
        RaakaAccessibilityService.instance?.foregroundPackage()

    override suspend fun <T> withCursorHidden(block: suspend () -> T): T {
        val service = RaakaAccessibilityService.instance
        return if (service != null) service.withCursorHidden(block) else block()
    }

    override fun pressBack(): Boolean = RaakaAccessibilityService.instance?.pressBack() ?: false
    override fun pressHome(): Boolean = RaakaAccessibilityService.instance?.pressHome() ?: false
}

class LiveScreenshotDriver(
    private val adapter: AndroidScreenCaptureAdapter = AndroidScreenCaptureAdapter(),
) : ScreenshotDriver {
    override fun hasSessionConsent(): Boolean = adapter.hasSessionConsent()
    override suspend fun capture(): ScreenshotCaptureResult = adapter.captureDetailed()
}

class LiveAppDriver(
    private val appManager: AppManager,
) : AppDriver {
    override fun listInstalledApps(query: String?): List<InstalledAppInfo> = appManager.discoverApps(query)
    override fun findApp(nameOrPackage: String): InstalledAppInfo? = appManager.findByName(nameOrPackage)
    override suspend fun openApp(packageName: String): Boolean = appManager.openApp(packageName)
}

/**
 * Complete Phase 2 state-aware native Android Controller implementing all 14 actions.
 *
 * Guarantees:
 * - Validates input arguments before execution.
 * - Checks permissions/service availability honestly.
 * - Rejects stale `state_id` for state-bound UI mutations.
 * - Enforces [LocalSafetyGuard] (including target node text) — backend cannot bypass.
 * - Re-observes the screen after mutations and reports verified/failed/uncertain status honestly.
 * - Respects coroutine timeouts and cancellation cleanly.
 */
class AndroidController(
    private val accessibility: AccessibilityDriver,
    private val screenshots: ScreenshotDriver,
    private val apps: AppDriver,
    private val safetyGuard: LocalSafetyGuard,
    val stateTracker: StateTracker = StateTracker(),
    private val postActionSettleMs: Long = 90L, // v0.4.3: was 250ms; explicit-expectation verify retries below
    private val clipboard: ClipboardDriver = NoopClipboardDriver,
) {
    suspend fun execute(request: ActionRequestPayload): ActionResultPayload {
        val startedAt = System.currentTimeMillis()
        fun elapsedMs(): Int = (System.currentTimeMillis() - startedAt).toInt().coerceAtLeast(0)

        // Cursor stays visible through the whole task, label = this action.
        runCatching {
            accessibility.setCursorTaskActive(
                true,
                CursorLabel.forAction(
                    request.action.name,
                    mapOf(
                        "package_name" to request.arguments.str("package_name"),
                        "app_name" to request.arguments.str("app_name"),
                        "text" to request.arguments.str("text"),
                        "content_description" to request.arguments.str("content_description"),
                        "hint_text" to request.arguments.str("hint_text"),
                        "resource_id" to request.arguments.str("resource_id"),
                    ),
                ),
            )
        }
        return try {
            val timeoutMs = request.timeoutMs.toLong().coerceIn(100L, 120_000L)
            val result = withTimeoutOrNull(timeoutMs) {
                executeInternal(request, ::elapsedMs)
            }
            result ?: errorResult(
                request = request,
                code = ErrorCode.ACTION_TIMEOUT,
                message = "Action '${request.action.name}' timed out after ${timeoutMs}ms.",
                durationMs = elapsedMs(),
                executed = false,
                uncertain = request.action !in LocalSafetyGuard.READ_ONLY_ACTIONS,
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (ex: Throwable) {
            errorResult(
                request = request,
                code = ErrorCode.INTERNAL_ERROR,
                message = ex.message ?: "Unexpected controller error.",
                durationMs = elapsedMs(),
                executed = false,
            )
        }
    }

    private suspend fun executeInternal(
        request: ActionRequestPayload,
        elapsedMs: () -> Int,
    ): ActionResultPayload {
        // Resolve target node from tracked state first so LocalSafetyGuard can inspect its labels.
        val currentTracked = stateTracker.currentState()
        val elementId = request.arguments.str("element_id")
        val targetNode = if (!elementId.isNullOrBlank()) {
            currentTracked?.tree?.findByElementId(elementId)
        } else {
            null
        }

        // Enforce local safety FIRST (kill switch, password/OTP block, sensitive confirmation).
        val decision = safetyGuard.evaluate(request, targetNode)
        if (!decision.allowed) {
            return errorResult(
                request = request,
                code = if (decision.requiresUserConfirmation) ErrorCode.CONFIRMATION_REQUIRED else ErrorCode.POLICY_BLOCKED,
                message = decision.reason,
                durationMs = elapsedMs(),
                screenState = currentTracked?.state,
            )
        }

        return when (request.action) {
            AndroidActionType.GET_SCREEN_STATE -> handleGetScreenState(request, elapsedMs)
            AndroidActionType.GET_ACCESSIBILITY_TREE -> handleGetAccessibilityTree(request, elapsedMs)
            AndroidActionType.CAPTURE_SCREENSHOT -> handleCaptureScreenshot(request, elapsedMs)
            AndroidActionType.LIST_INSTALLED_APPS -> handleListInstalledApps(request, elapsedMs)
            AndroidActionType.OPEN_APP -> handleOpenApp(request, elapsedMs)
            AndroidActionType.TAP_ELEMENT -> handleTapElement(request, targetNode, elapsedMs)
            AndroidActionType.TAP_COORDINATES -> handleTapCoordinates(request, elapsedMs)
            AndroidActionType.SWIPE -> handleSwipe(request, elapsedMs)
            AndroidActionType.SCROLL -> handleScroll(request, elapsedMs)
            AndroidActionType.TYPE_TEXT -> handleTypeText(request, targetNode, elapsedMs)
            AndroidActionType.PRESS_BACK -> handlePressGlobal(request, back = true, elapsedMs = elapsedMs)
            AndroidActionType.PRESS_HOME -> handlePressGlobal(request, back = false, elapsedMs = elapsedMs)
            AndroidActionType.WAIT -> handleWait(request, elapsedMs)
            AndroidActionType.VERIFY_SCREEN_STATE -> handleVerifyScreenState(request, elapsedMs)
            AndroidActionType.GET_CLIPBOARD -> handleGetClipboard(request, elapsedMs)
            AndroidActionType.SET_CLIPBOARD -> handleSetClipboard(request, elapsedMs)
        }
    }

    private fun requireAccessibility(request: ActionRequestPayload, elapsedMs: () -> Int): ActionResultPayload? {
        if (!accessibility.isServiceEnabled()) {
            return errorResult(
                request = request,
                code = ErrorCode.PERMISSION_REQUIRED,
                message = "AccessibilityService is not enabled. Enable Raaka in Android Accessibility Settings.",
                durationMs = elapsedMs(),
            )
        }
        return null
    }

    private fun requireFreshState(
        request: ActionRequestPayload,
        elapsedMs: () -> Int,
    ): Pair<TrackedScreenState?, ActionResultPayload?> {
        val current = stateTracker.currentState()
        if (request.stateId != null && !stateTracker.isCurrentState(request.stateId)) {
            return null to errorResult(
                request = request,
                code = ErrorCode.STATE_STALE,
                message = "Provided state_id '${request.stateId}' is stale (current='${current?.state?.stateId ?: "none"}'). Refresh screen state first.",
                durationMs = elapsedMs(),
                retryable = true,
                screenState = current?.state,
            )
        }
        if (request.stateId == null) {
            return null to errorResult(
                request = request,
                code = ErrorCode.INVALID_MESSAGE,
                message = "Action '${request.action.name}' requires a current state_id from get_screen_state or get_accessibility_tree.",
                durationMs = elapsedMs(),
                screenState = current?.state,
            )
        }
        return current to null
    }

    private fun captureFreshState(hasScreenshot: Boolean = false): TrackedScreenState {
        val obs = accessibility.observeScreen()
        return stateTracker.recordObservation(
            packageName = obs.packageName,
            activityName = obs.activityName,
            widthPx = obs.widthPx,
            heightPx = obs.heightPx,
            orientation = obs.orientation,
            isSecure = obs.isSecure,
            tree = obs.tree,
            hasScreenshot = hasScreenshot,
        )
    }

    private fun handleGetScreenState(request: ActionRequestPayload, elapsedMs: () -> Int): ActionResultPayload {
        requireAccessibility(request, elapsedMs)?.let { return it }
        val tracked = captureFreshState()
        return ActionResultPayload(
            actionId = request.actionId,
            action = request.action,
            ok = true,
            executed = true,
            durationMs = elapsedMs(),
            screenState = tracked.state,
            data = buildJsonObject {
                put("node_count", tracked.tree.nodes.size)
                put("truncated", tracked.tree.truncated)
                put("redacted_node_count", tracked.tree.redactedNodeCount)
            },
        )
    }

    private fun handleGetAccessibilityTree(request: ActionRequestPayload, elapsedMs: () -> Int): ActionResultPayload {
        requireAccessibility(request, elapsedMs)?.let { return it }
        val tracked = captureFreshState()
        return ActionResultPayload(
            actionId = request.actionId,
            action = request.action,
            ok = true,
            executed = true,
            durationMs = elapsedMs(),
            screenState = tracked.state,
            data = buildJsonObject {
                put("package_name", tracked.tree.packageName)
                tracked.tree.activityName?.let { put("activity_name", it) }
                put("nodes", tracked.tree.toNodesJsonArray())
                put("node_count", tracked.tree.nodes.size)
                put("truncated", tracked.tree.truncated)
                tracked.tree.truncationReason?.let { put("truncation_reason", it) }
                put("redacted_node_count", tracked.tree.redactedNodeCount)
                put("summary", tracked.tree.summary)
            },
        )
    }

    private suspend fun handleCaptureScreenshot(request: ActionRequestPayload, elapsedMs: () -> Int): ActionResultPayload {
        if (!screenshots.hasSessionConsent()) {
            return errorResult(
                request = request,
                code = ErrorCode.PERMISSION_REQUIRED,
                message = "Screen capture consent has not been granted. Request permission in Permissions & Privacy.",
                durationMs = elapsedMs(),
                screenState = stateTracker.currentState()?.state,
            )
        }
        // Cursor hidden so it never appears in the captured frame.
        val shot = accessibility.withCursorHidden { screenshots.capture() }
        if (!shot.ok) {
            val code = when (shot.errorCode) {
                "SECURE_SCREEN" -> ErrorCode.SECURE_SCREEN
                "PERMISSION_REQUIRED" -> ErrorCode.PERMISSION_REQUIRED
                "ACTION_TIMEOUT" -> ErrorCode.ACTION_TIMEOUT
                else -> ErrorCode.INTERNAL_ERROR
            }
            return errorResult(
                request = request,
                code = code,
                message = shot.errorMessage ?: "Screenshot capture failed.",
                durationMs = elapsedMs(),
                screenState = stateTracker.currentState()?.state,
            )
        }
        val freshState = if (accessibility.isServiceEnabled()) captureFreshState(hasScreenshot = true).state else stateTracker.currentState()?.state
        return ActionResultPayload(
            actionId = request.actionId,
            action = request.action,
            ok = true,
            executed = true,
            durationMs = elapsedMs(),
            screenState = freshState,
            data = buildJsonObject {
                put("media_type", "image/png")
                put("width_px", shot.widthPx)
                put("height_px", shot.heightPx)
                put("byte_size", shot.byteSize)
                shot.sha256?.let { put("sha256", it) }
                shot.base64Png?.let { put("base64", it) }
            },
        )
    }

    private fun handleGetClipboard(request: ActionRequestPayload, elapsedMs: () -> Int): ActionResultPayload {
        // Explicit Muse action only, never continuous. Android 10+ blocks
        // background clipboard reads: empty/blocked returns ok with null text
        // and a limitation note (best-effort).
        val text = clipboard.getText()
        return ActionResultPayload(
            actionId = request.actionId,
            action = request.action,
            ok = true,
            executed = true,
            durationMs = elapsedMs(),
            screenState = stateTracker.currentState()?.state,
            data = buildJsonObject {
                if (text != null) put("text", text.take(4000))
                put("available", text != null)
                if (text == null) {
                    put("note", "Clipboard empty or read blocked by Android 10+ background restriction; open Raaka to foreground and retry.")
                }
            },
        )
    }

    private fun handleSetClipboard(request: ActionRequestPayload, elapsedMs: () -> Int): ActionResultPayload {
        val text = request.arguments.str("text")
        if (text.isNullOrEmpty()) {
            return errorResult(
                request = request,
                code = ErrorCode.INVALID_MESSAGE,
                message = "set_clipboard requires non-empty 'text' argument.",
                durationMs = elapsedMs(),
                screenState = stateTracker.currentState()?.state,
            )
        }
        val ok = clipboard.setText(text.take(4000))
        return ActionResultPayload(
            actionId = request.actionId,
            action = request.action,
            ok = ok,
            executed = ok,
            durationMs = elapsedMs(),
            screenState = stateTracker.currentState()?.state,
            data = buildJsonObject { put("char_count", text.take(4000).length) },
        )
    }

    private fun handleListInstalledApps(request: ActionRequestPayload, elapsedMs: () -> Int): ActionResultPayload {
        val query = request.arguments.str("query")
        val list = apps.listInstalledApps(query)
        return ActionResultPayload(
            actionId = request.actionId,
            action = request.action,
            ok = true,
            executed = true,
            durationMs = elapsedMs(),
            screenState = stateTracker.currentState()?.state,
            data = buildJsonObject {
                put("count", list.size)
                put(
                    "apps",
                    buildJsonArray {
                        list.forEach { app ->
                            add(
                                buildJsonObject {
                                    put("package_name", app.packageName)
                                    put("label", app.label)
                                },
                            )
                        }
                    },
                )
            },
        )
    }

    private suspend fun handleOpenApp(request: ActionRequestPayload, elapsedMs: () -> Int): ActionResultPayload {
        val requestedPackage = request.arguments.str("package_name")?.trim()
        val requestedName = request.arguments.str("app_name")?.trim()
        if (requestedPackage.isNullOrEmpty() && requestedName.isNullOrEmpty()) {
            return errorResult(
                request = request,
                code = ErrorCode.INVALID_MESSAGE,
                message = "open_app requires 'package_name' or 'app_name'.",
                durationMs = elapsedMs(),
            )
        }
        val targetApp = when {
            !requestedPackage.isNullOrEmpty() -> apps.findApp(requestedPackage)
                ?: InstalledAppInfo(requestedPackage, requestedPackage)
            else -> apps.findApp(requestedName!!)
        }
        if (targetApp == null) {
            return errorResult(
                request = request,
                code = ErrorCode.INVALID_MESSAGE,
                message = "Launchable app not found for '$requestedName'.",
                durationMs = elapsedMs(),
            )
        }
        val launched = apps.openApp(targetApp.packageName)
        if (!launched) {
            return errorResult(
                request = request,
                code = ErrorCode.INVALID_MESSAGE,
                message = "App '${targetApp.packageName}' is unavailable or not launchable.",
                durationMs = elapsedMs(),
            )
        }
        if (!accessibility.isServiceEnabled()) {
            return ActionResultPayload(
                actionId = request.actionId,
                action = request.action,
                ok = true,
                executed = true,
                durationMs = elapsedMs(),
                warnings = listOf("AccessibilityService disabled; foreground package could not be verified."),
                data = buildJsonObject {
                    put("launched_package", targetApp.packageName)
                    put("verification_status", VerificationStatus.UNCERTAIN.name.lowercase())
                },
            )
        }
        // Event-style wait: poll cheap foreground package, return as soon as
        // the app is foreground (fast launches verify in ~0-100ms instead of
        // fixed settle; slow launches get up to ~1.5s instead of failing).
        var waitedMs = 0L
        while (waitedMs < 1_500L &&
            !accessibility.foregroundPackage().equals(targetApp.packageName, ignoreCase = true)
        ) {
            delay(100L)
            waitedMs += 100L
        }
        val fresh = captureFreshState()
        val verified = fresh.state.packageName.equals(targetApp.packageName, ignoreCase = true)
        return ActionResultPayload(
            actionId = request.actionId,
            action = request.action,
            ok = verified,
            executed = true,
            durationMs = elapsedMs(),
            screenState = fresh.state,
            data = buildJsonObject {
                put("launched_package", targetApp.packageName)
                put("observed_package", fresh.state.packageName)
                put(
                    "verification_status",
                    if (verified) VerificationStatus.VERIFIED.name.lowercase()
                    else VerificationStatus.FAILED.name.lowercase(),
                )
            },
            error = if (verified) null else ErrorPayload(
                code = ErrorCode.INTERNAL_ERROR,
                message = "Launched '${targetApp.packageName}' but observed foreground package '${fresh.state.packageName}'.",
                retryable = false,
                uncertain = true,
            ),
        )
    }

    private suspend fun handleTapElement(
        request: ActionRequestPayload,
        alreadyCheckedNode: UiNodeSnapshot?,
        elapsedMs: () -> Int,
    ): ActionResultPayload {
        requireAccessibility(request, elapsedMs)?.let { return it }
        val (previous, stateError) = requireFreshState(request, elapsedMs)
        if (stateError != null || previous == null) return stateError!!

        val elementId = request.arguments.str("element_id")?.trim()
        val text = request.arguments.str("text")?.trim()
        val desc = request.arguments.str("content_description")?.trim()
        val resourceId = request.arguments.str("resource_id")?.trim()

        val node = when {
            !elementId.isNullOrEmpty() -> previous.tree.findByElementId(elementId)
            !text.isNullOrEmpty() -> previous.tree.findByTextOrDescription(text)
            !desc.isNullOrEmpty() -> previous.tree.findByTextOrDescription(desc)
            !resourceId.isNullOrEmpty() -> previous.tree.nodes.firstOrNull { it.resourceId == resourceId }
            else -> return errorResult(
                request = request,
                code = ErrorCode.INVALID_MESSAGE,
                message = "tap_element requires one of 'element_id', 'text', 'content_description', or 'resource_id'.",
                durationMs = elapsedMs(),
                screenState = previous.state,
            )
        }

        if (node == null) {
            return errorResult(
                request = request,
                code = ErrorCode.INVALID_MESSAGE,
                message = "Target element not found in current state '${previous.state.stateId}'.",
                durationMs = elapsedMs(),
                retryable = true,
                screenState = previous.state,
            )
        }
        if (!node.enabled) {
            return errorResult(
                request = request,
                code = ErrorCode.POLICY_BLOCKED,
                message = "Target element '${node.elementId}' is disabled.",
                durationMs = elapsedMs(),
                screenState = previous.state,
            )
        }

        // Re-check safety only if fallback selector resolved a node not yet evaluated.
        if (node !== alreadyCheckedNode) {
            val nodeDecision = safetyGuard.evaluate(request, node)
            if (!nodeDecision.allowed) {
                return errorResult(
                    request = request,
                    code = if (nodeDecision.requiresUserConfirmation) ErrorCode.CONFIRMATION_REQUIRED else ErrorCode.POLICY_BLOCKED,
                    message = nodeDecision.reason,
                    durationMs = elapsedMs(),
                    screenState = previous.state,
                )
            }
        }

        // Pass the resolved node's own identity (bounds+resource+its text);
        // the original selector is only a low-tier hint, never an AND
        // condition (WhatsApp search: text lives on a child of @e4).
        val outcome = accessibility.tapElement(
            bounds = node.bounds,
            text = node.text.ifBlank { null },
            contentDescription = node.contentDescription.ifBlank { null },
            resourceId = node.resourceId.ifBlank { resourceId },
            hintText = listOf(text, desc).firstOrNull {
                !it.isNullOrBlank() && !it.equals(node.text, true) &&
                    !it.equals(node.contentDescription, true)
            },
        )
        if (!outcome.ok) {
            val fresh = captureFreshState()
            return errorResult(
                request = request,
                code = ErrorCode.INTERNAL_ERROR,
                message = "Tap on '${node.elementId}' failed via accessibility click and gesture fallback.",
                durationMs = elapsedMs(),
                retryable = true,
                screenState = fresh.state,
                data = tapDiagnostics(outcome),
            )
        }
        return finishWithVerification(request, previous, elapsedMs, buildJsonObject {
            put("tapped_element_id", node.elementId)
            tapDiagnostics(outcome).forEach { (k, v) -> put(k, v) }
        })
    }

    private suspend fun handleTapCoordinates(request: ActionRequestPayload, elapsedMs: () -> Int): ActionResultPayload {
        requireAccessibility(request, elapsedMs)?.let { return it }
        val (previous, stateError) = requireFreshState(request, elapsedMs)
        if (stateError != null || previous == null) return stateError!!

        val x = request.arguments.float("x")
        val y = request.arguments.float("y")
        val durationMs = (request.arguments.long("duration_ms") ?: 80L).coerceIn(20L, 1_000L)
        if (x == null || y == null || x < 0f || y < 0f ||
            (previous.state.widthPx > 0 && x > previous.state.widthPx) ||
            (previous.state.heightPx > 0 && y > previous.state.heightPx)
        ) {
            return errorResult(
                request = request,
                code = ErrorCode.INVALID_MESSAGE,
                message = "tap_coordinates requires valid in-bounds non-negative 'x' and 'y'.",
                durationMs = elapsedMs(),
                screenState = previous.state,
            )
        }
        val dispatched = accessibility.tapCoordinates(x, y, durationMs)
        if (!dispatched.ok) {
            return errorResult(
                request = request,
                code = ErrorCode.INTERNAL_ERROR,
                message = "Android gesture dispatcher rejected tap at ($x, $y).",
                durationMs = elapsedMs(),
                retryable = true,
                screenState = captureFreshState().state,
                data = gestureDiagnostics(dispatched),
            )
        }
        return finishWithVerification(request, previous, elapsedMs, buildJsonObject {
            put("x", x)
            put("y", y)
            gestureDiagnostics(dispatched).forEach { (k, v) -> put(k, v) }
        })
    }

    private suspend fun handleSwipe(request: ActionRequestPayload, elapsedMs: () -> Int): ActionResultPayload {
        requireAccessibility(request, elapsedMs)?.let { return it }
        val (previous, stateError) = requireFreshState(request, elapsedMs)
        if (stateError != null || previous == null) return stateError!!

        val x1 = request.arguments.float("start_x")
        val y1 = request.arguments.float("start_y")
        val x2 = request.arguments.float("end_x")
        val y2 = request.arguments.float("end_y")
        val durationMs = (request.arguments.long("duration_ms") ?: 350L).coerceIn(50L, 3_000L)
        if (x1 == null || y1 == null || x2 == null || y2 == null ||
            x1 < 0f || y1 < 0f || x2 < 0f || y2 < 0f
        ) {
            return errorResult(
                request = request,
                code = ErrorCode.INVALID_MESSAGE,
                message = "swipe requires non-negative start_x, start_y, end_x, end_y.",
                durationMs = elapsedMs(),
                screenState = previous.state,
            )
        }
        val dispatched = accessibility.swipe(x1, y1, x2, y2, durationMs)
        if (!dispatched.ok) {
            return errorResult(
                request = request,
                code = ErrorCode.INTERNAL_ERROR,
                message = "Android gesture dispatcher rejected swipe gesture.",
                durationMs = elapsedMs(),
                retryable = true,
                screenState = captureFreshState().state,
                data = gestureDiagnostics(dispatched),
            )
        }
        return finishWithVerification(request, previous, elapsedMs, buildJsonObject {
            put("start_x", x1)
            put("start_y", y1)
            put("end_x", x2)
            put("end_y", y2)
            gestureDiagnostics(dispatched).forEach { (k, v) -> put(k, v) }
        })
    }

    private suspend fun handleScroll(request: ActionRequestPayload, elapsedMs: () -> Int): ActionResultPayload {
        requireAccessibility(request, elapsedMs)?.let { return it }
        val (previous, stateError) = requireFreshState(request, elapsedMs)
        if (stateError != null || previous == null) return stateError!!

        val direction = (request.arguments.str("direction") ?: "down").lowercase()
        val forward = when (direction) {
            "down", "right", "forward" -> true
            "up", "left", "backward" -> false
            else -> return errorResult(
                request = request,
                code = ErrorCode.INVALID_MESSAGE,
                message = "scroll direction must be one of: down, up, left, right.",
                durationMs = elapsedMs(),
                screenState = previous.state,
            )
        }

        // Prefer semantic scroll; fall back to bounded gesture swipe if unavailable.
        var method = "semantic"
        var scrolled = accessibility.scrollSemantic(forward)
        if (!scrolled && previous.state.widthPx > 0 && previous.state.heightPx > 0) {
            method = "gesture_fallback"
            val w = previous.state.widthPx.toFloat()
            val h = previous.state.heightPx.toFloat()
            scrolled = when (direction) {
                "down", "forward" -> accessibility.swipe(w / 2f, h * 0.72f, w / 2f, h * 0.28f, 350L).ok
                "up", "backward" -> accessibility.swipe(w / 2f, h * 0.28f, w / 2f, h * 0.72f, 350L).ok
                "right" -> accessibility.swipe(w * 0.80f, h / 2f, w * 0.20f, h / 2f, 350L).ok
                "left" -> accessibility.swipe(w * 0.20f, h / 2f, w * 0.80f, h / 2f, 350L).ok
                else -> false
            }
        }
        if (!scrolled) {
            return errorResult(
                request = request,
                code = ErrorCode.INTERNAL_ERROR,
                message = "Could not scroll screen in direction '$direction'.",
                durationMs = elapsedMs(),
                screenState = captureFreshState().state,
            )
        }
        return finishWithVerification(request, previous, elapsedMs, buildJsonObject {
            put("direction", direction)
            put("method", method)
        })
    }

    private suspend fun handleTypeText(
        request: ActionRequestPayload,
        alreadyCheckedNode: UiNodeSnapshot?,
        elapsedMs: () -> Int,
    ): ActionResultPayload {
        requireAccessibility(request, elapsedMs)?.let { return it }
        val (previous, stateError) = requireFreshState(request, elapsedMs)
        if (stateError != null || previous == null) return stateError!!

        val text = request.arguments.str("text")
        if (text == null) {
            return errorResult(
                request = request,
                code = ErrorCode.INVALID_MESSAGE,
                message = "type_text requires 'text'.",
                durationMs = elapsedMs(),
                screenState = previous.state,
            )
        }
        val elementId = request.arguments.str("element_id")?.trim()
        val resourceId = request.arguments.str("resource_id")?.trim()
        val node = if (!elementId.isNullOrEmpty()) previous.tree.findByElementId(elementId) else null
        if (!elementId.isNullOrEmpty() && node == null) {
            return errorResult(
                request = request,
                code = ErrorCode.INVALID_MESSAGE,
                message = "Editable element '$elementId' not found in current state.",
                durationMs = elapsedMs(),
                retryable = true,
                screenState = previous.state,
            )
        }
        if (node != null && node !== alreadyCheckedNode) {
            val nodeDecision = safetyGuard.evaluate(request, node)
            if (!nodeDecision.allowed) {
                return errorResult(
                    request = request,
                    code = if (nodeDecision.requiresUserConfirmation) ErrorCode.CONFIRMATION_REQUIRED else ErrorCode.POLICY_BLOCKED,
                    message = nodeDecision.reason,
                    durationMs = elapsedMs(),
                    screenState = previous.state,
                )
            }
        }
        val typed = accessibility.typeText(
            text = text,
            bounds = node?.bounds,
            resourceId = node?.resourceId?.ifBlank { resourceId } ?: resourceId,
            hintText = node?.text?.takeIf { it.isNotBlank() },
        )
        if (!typed.ok) {
            return errorResult(
                request = request,
                code = ErrorCode.INTERNAL_ERROR,
                message = "Android rejected text entry (node may be read-only, unfocused, or protected).",
                durationMs = elapsedMs(),
                screenState = captureFreshState().state,
                data = typeDiagnostics(typed),
            )
        }
        return finishWithVerification(request, previous, elapsedMs, buildJsonObject {
            put("typed_length", text.length)
            elementId?.let { put("element_id", it) }
            typeDiagnostics(typed).forEach { (k, v) -> put(k, v) }
        })
    }

    private suspend fun handlePressGlobal(
        request: ActionRequestPayload,
        back: Boolean,
        elapsedMs: () -> Int,
    ): ActionResultPayload {
        requireAccessibility(request, elapsedMs)?.let { return it }
        val previous = stateTracker.currentState()
        val ok = if (back) accessibility.pressBack() else accessibility.pressHome()
        if (!ok) {
            return errorResult(
                request = request,
                code = ErrorCode.INTERNAL_ERROR,
                message = "Android rejected global action '${if (back) "BACK" else "HOME"}'.",
                durationMs = elapsedMs(),
                screenState = captureFreshState().state,
            )
        }
        return finishWithVerification(request, previous, elapsedMs, buildJsonObject {
            put("global_action", if (back) "BACK" else "HOME")
        })
    }

    private suspend fun handleWait(request: ActionRequestPayload, elapsedMs: () -> Int): ActionResultPayload {
        val ms = (request.arguments.long("duration_ms")
            ?: request.arguments.int("seconds")?.let { it * 1000L }
            ?: 1_000L)
        if (ms < 0L || ms > 30_000L) {
            return errorResult(
                request = request,
                code = ErrorCode.INVALID_MESSAGE,
                message = "wait duration must be between 0 and 30000 ms.",
                durationMs = elapsedMs(),
            )
        }
        delay(ms)
        val fresh = if (accessibility.isServiceEnabled()) captureFreshState().state else stateTracker.currentState()?.state
        return ActionResultPayload(
            actionId = request.actionId,
            action = request.action,
            ok = true,
            executed = true,
            durationMs = elapsedMs(),
            screenState = fresh,
            data = buildJsonObject { put("waited_ms", ms) },
        )
    }

    private fun handleVerifyScreenState(request: ActionRequestPayload, elapsedMs: () -> Int): ActionResultPayload {
        requireAccessibility(request, elapsedMs)?.let { return it }
        val previous = stateTracker.currentState()
        val fresh = captureFreshState()
        val outcome = stateTracker.verifyExpectation(request.arguments, fresh, previous)
        return ActionResultPayload(
            actionId = request.actionId,
            action = request.action,
            ok = outcome.verified,
            executed = true,
            durationMs = elapsedMs(),
            screenState = fresh.state,
            data = buildJsonObject {
                put("verified", outcome.verified)
                put("verification_status", outcome.status.name.lowercase())
                put("expected_summary", outcome.expectedSummary)
                put("observed_summary", outcome.observedSummary)
                outcome.mismatchReason?.let { put("mismatch_reason", it) }
            },
            error = if (outcome.verified) null else ErrorPayload(
                code = ErrorCode.INTERNAL_ERROR,
                message = outcome.mismatchReason ?: "Verification did not match expected screen state.",
                retryable = outcome.status != VerificationStatus.FAILED,
                uncertain = outcome.status == VerificationStatus.UNCERTAIN,
            ),
        )
    }

    private suspend fun finishWithVerification(
        request: ActionRequestPayload,
        previous: TrackedScreenState?,
        elapsedMs: () -> Int,
        actionData: JsonObject,
    ): ActionResultPayload {
        settle()
        var fresh = captureFreshState()
        val hasExplicitExpectation = listOf(
            "expected_package",
            "expected_text",
            "contains_text",
            "absent_text",
            "expected_any_text",
            "expect_state_change",
        ).any { request.arguments.containsKey(it) }

        var verification = if (hasExplicitExpectation) {
            stateTracker.verifyExpectation(request.arguments, fresh, previous)
        } else {
            val changed = previous == null ||
                fresh.state.packageName != previous.state.packageName ||
                fresh.tree.summary != previous.tree.summary ||
                fresh.tree.nodes.size != previous.tree.nodes.size
            VerificationOutcome(
                status = if (changed) VerificationStatus.UNCERTAIN else VerificationStatus.UNCERTAIN,
                verified = false,
                expectedSummary = "No explicit post-condition provided",
                observedSummary = "${fresh.state.packageName}: ${fresh.tree.summary}",
                mismatchReason = if (changed) {
                    "Action executed and screen changed; call verify_screen_state for explicit confirmation."
                } else {
                    "Action executed but screen appears unchanged; inspect current state before assuming success."
                },
            )
        }

        // Slow UI transitions: only when an explicit expectation failed,
        // re-capture up to twice (150ms apart) before reporting failure.
        // Normal path pays nothing extra.
        var verifyRetries = 0
        while (hasExplicitExpectation && !verification.verified && verifyRetries < 2) {
            delay(150L)
            fresh = captureFreshState()
            verification = stateTracker.verifyExpectation(request.arguments, fresh, previous)
            verifyRetries++
        }

        val mergedData = buildJsonObject {
            actionData.forEach { (k, v) -> put(k, v) }
            put("verification_status", verification.status.name.lowercase())
            put("verified", verification.verified)
            put("observed_summary", verification.observedSummary)
            verification.mismatchReason?.let { put("verification_note", it) }
        }
        val ok = if (hasExplicitExpectation) verification.verified else true
        val warnings = if (!hasExplicitExpectation && verification.mismatchReason != null) {
            listOf(verification.mismatchReason)
        } else {
            emptyList()
        }
        return ActionResultPayload(
            actionId = request.actionId,
            action = request.action,
            ok = ok,
            executed = true,
            durationMs = elapsedMs(),
            screenState = fresh.state,
            data = mergedData,
            warnings = warnings,
            error = if (ok) null else ErrorPayload(
                code = ErrorCode.INTERNAL_ERROR,
                message = verification.mismatchReason ?: "Post-action verification failed.",
                retryable = false,
                uncertain = verification.status == VerificationStatus.UNCERTAIN,
            ),
        )
    }

    private suspend fun settle() {
        if (postActionSettleMs > 0L) delay(postActionSettleMs)
    }

    private fun tapDiagnostics(outcome: TapElementOutcome): JsonObject = buildJsonObject {
        put("tap_method", outcome.method.wire)
        put("focus_attempted", outcome.focusAttempted)
        put("overlay_attached", outcome.overlayAttached)
        outcome.gestureCompleted?.let { put("gesture_completed", it) }
        put("node_clickable", outcome.nodeClickable)
        put("node_editable", outcome.nodeEditable)
        put("node_focused", outcome.nodeFocused)
        put("ancestor_used", outcome.ancestorUsed)
        put("match_tier", outcome.matchTier)
        put("target_found", outcome.targetFound)
        put("editable_descendant_used", outcome.editableDescendantUsed)
        outcome.boundsUsed?.let { b ->
            put("bounds_used", buildJsonObject {
                put("left", b.left); put("top", b.top); put("right", b.right); put("bottom", b.bottom)
            })
        }
    }

    private fun gestureDiagnostics(outcome: GestureOutcome): JsonObject = buildJsonObject {
        put("overlay_attached", outcome.overlayAttached)
        outcome.gestureCompleted?.let { put("gesture_completed", it) }
    }

    private fun typeDiagnostics(outcome: TypeTextOutcome): JsonObject = buildJsonObject {
        put("type_method", outcome.method)
        put("overlay_attached", outcome.overlayAttached)
        put("node_editable", outcome.nodeEditable)
        put("node_focused", outcome.nodeFocused)
        put("editable_descendant_used", outcome.editableDescendantUsed)
        put("match_tier", outcome.matchTier)
        put("target_found", outcome.targetFound)
        outcome.boundsUsed?.let { b ->
            put("bounds_used", buildJsonObject {
                put("left", b.left); put("top", b.top); put("right", b.right); put("bottom", b.bottom)
            })
        }
    }

    private fun errorResult(
        request: ActionRequestPayload,
        code: ErrorCode,
        message: String,
        durationMs: Int,
        retryable: Boolean = false,
        uncertain: Boolean = false,
        executed: Boolean = false,
        screenState: ScreenStatePayload? = null,
        data: JsonObject = buildJsonObject {},
    ): ActionResultPayload = ActionResultPayload(
        actionId = request.actionId,
        action = request.action,
        ok = false,
        executed = executed,
        durationMs = durationMs,
        screenState = screenState,
        data = data,
        error = ErrorPayload(
            code = code,
            message = message,
            retryable = retryable,
            uncertain = uncertain,
        ),
    )

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.float(key: String): Float? = (this[key] as? JsonPrimitive)?.floatOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
}
