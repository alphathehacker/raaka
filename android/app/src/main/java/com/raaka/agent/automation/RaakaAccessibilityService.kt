package com.raaka.agent.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.res.Configuration
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.coroutines.resume

data class RawScreenObservation(
    val packageName: String,
    val activityName: String?,
    val widthPx: Int,
    val heightPx: Int,
    val orientation: String,
    val isSecure: Boolean,
    val tree: UiTreeResult,
)

/**
 * Safely adapts a live [AccessibilityNodeInfo] to [UiNodeSource].
 */
private class AndroidUiNodeSource(
    private val node: AccessibilityNodeInfo,
) : UiNodeSource {
    override val identityKey: Any get() = node
    override val className: String get() = node.className?.toString().orEmpty()
    override val text: String get() = node.text?.toString().orEmpty()
    override val contentDescription: String get() = node.contentDescription?.toString().orEmpty()
    override val resourceId: String get() = node.viewIdResourceName.orEmpty()
    override val bounds: UiBounds
        get() {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            return UiBounds(rect.left, rect.top, rect.right, rect.bottom)
        }
    override val isClickable: Boolean get() = node.isClickable
    override val isScrollable: Boolean get() = node.isScrollable
    override val isEditable: Boolean get() = node.isEditable
    override val isCheckable: Boolean get() = node.isCheckable
    override val isChecked: Boolean get() = node.isChecked
    override val isEnabled: Boolean get() = node.isEnabled
    override val isFocused: Boolean get() = node.isFocused
    override val isPassword: Boolean get() = node.isPassword
    override val isVisibleToUser: Boolean get() = node.isVisibleToUser
    override val childCount: Int get() = node.childCount

    override fun getChild(index: Int): UiNodeSource? = node.getChild(index)?.let { AndroidUiNodeSource(it) }

    @Suppress("DEPRECATION")
    override fun release() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { node.recycle() }
        }
    }
}

/**
 * User-authorized Android AccessibilityService for Raaka (Phase 2).
 *
 * Security & privacy invariants:
 * - Enabled ONLY manually by the user in Android Accessibility Settings.
 * - Never reads/returns password, OTP, or credential values (redacted by [UiTreeBuilder]).
 * - Never bypasses Android permission or FLAG_SECURE protections.
 * - Releases AccessibilityNodeInfo references cleanly on pre-API 34 devices.
 */
class RaakaAccessibilityService : AccessibilityService() {

    private val treeBuilder = UiTreeBuilder()

    /** Visible mouse cursor overlay; created lazily, detached on destroy. */
    private val cursor: CursorOverlay by lazy { CursorOverlay(this) }

    @Volatile
    private var lastActivityName: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _serviceConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val cls = event.className?.toString()?.takeIf { it.isNotBlank() }
            if (cls != null && !cls.startsWith("android.widget.") && !cls.startsWith("android.view.")) {
                lastActivityName = cls
            }
        }
    }

    override fun onInterrupt() {
        cursor.hideNow()
    }

    override fun onDestroy() {
        cursor.detach()
        if (instance === this) {
            instance = null
        }
        _serviceConnected.value = false
        super.onDestroy()
    }

    fun observeScreen(): RawScreenObservation {
        val (widthPx, heightPx) = getScreenDimensions()
        val orientation = when (resources.configuration.orientation) {
            Configuration.ORIENTATION_PORTRAIT -> "portrait"
            Configuration.ORIENTATION_LANDSCAPE -> "landscape"
            else -> "unknown"
        }
        val root = rootInActiveWindow
        if (root == null) {
            return RawScreenObservation(
                packageName = "",
                activityName = lastActivityName,
                widthPx = widthPx,
                heightPx = heightPx,
                orientation = orientation,
                isSecure = false,
                tree = treeBuilder.build(null, packageName = "", activityName = lastActivityName),
            )
        }
        val source = AndroidUiNodeSource(root)
        return try {
            val pkg = root.packageName?.toString().orEmpty()
            val tree = treeBuilder.build(source, packageName = pkg, activityName = lastActivityName)
            RawScreenObservation(
                packageName = pkg,
                activityName = lastActivityName,
                widthPx = widthPx,
                heightPx = heightPx,
                orientation = orientation,
                isSecure = false,
                tree = tree,
            )
        } finally {
            source.release()
        }
    }

    /**
     * Tap an element the way a mouse would: cursor glides to the element, editable
     * fields get a focus attempt, accessibility ACTION_CLICK is tried first, and if
     * Android rejects it (WhatsApp search bar) a real gesture tap lands at the
     * element bounds center instead.
     */
    suspend fun tapElementByTarget(
        bounds: UiBounds?,
        text: String? = null,
        contentDescription: String? = null,
        resourceId: String? = null,
    ): TapElementOutcome {
        val root = rootInActiveWindow ?: return TapElementOutcome(false, TapMethod.FAILED)
        try {
            val target = findMatchingNode(root, bounds, text, contentDescription, resourceId)
                ?: return TapElementOutcome(false, TapMethod.FAILED)
            try {
                if (target.isPassword || !target.isEnabled) {
                    return TapElementOutcome(false, TapMethod.FAILED)
                }
                val rect = Rect()
                target.getBoundsInScreen(rect)
                val liveBounds = UiBounds(rect.left, rect.top, rect.right, rect.bottom)
                val (screenW, screenH) = getScreenDimensions()
                val center = CursorMotion.boundsCenterClamped(liveBounds, screenW, screenH)
                    ?: CursorMotion.boundsCenterClamped(bounds, screenW, screenH)
                if (center != null) cursor.moveTo(center)

                var focusAttempted = false
                if (CursorMotion.shouldAttemptFocus(target.isEditable, target.isPassword)) {
                    focusAttempted = true
                    target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                }

                var clickable: AccessibilityNodeInfo? = target
                val needsRelease = mutableListOf<AccessibilityNodeInfo>()
                var clickAccepted = false
                try {
                    while (clickable != null && !clickable.isClickable) {
                        val parent = clickable.parent
                        if (parent != null) needsRelease.add(parent)
                        clickable = parent
                    }
                    if (clickable != null && clickable.isEnabled) {
                        clickAccepted = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                } finally {
                    needsRelease.forEach { safeRecycle(it) }
                }

                if (clickAccepted) {
                    cursor.pulse()
                    cursor.scheduleHide()
                    return TapElementOutcome(true, TapMethod.ACCESSIBILITY_CLICK, focusAttempted)
                }

                if (!CursorMotion.shouldGestureFallback(clickAccepted, center != null)) {
                    cursor.scheduleHide()
                    return TapElementOutcome(false, TapMethod.FAILED, focusAttempted)
                }

                // Real gesture tap at the cursor position: this is what focuses
                // search fields that ignore ACTION_CLICK.
                cursor.pulse()
                val gestureOk = tapCoordinatesGesture(center!!.x, center.y, 90L)
                if (gestureOk && CursorMotion.shouldAttemptFocus(target.isEditable, target.isPassword)) {
                    focusAttempted = true
                    runCatching { target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                }
                cursor.scheduleHide()
                return TapElementOutcome(
                    ok = gestureOk,
                    method = when {
                        !gestureOk -> TapMethod.FAILED
                        focusAttempted -> TapMethod.FOCUS_AND_GESTURE
                        else -> TapMethod.GESTURE_FALLBACK
                    },
                    focusAttempted = focusAttempted,
                )
            } finally {
                if (target !== root) safeRecycle(target)
            }
        } catch (cancel: CancellationException) {
            cursor.hideNow()
            throw cancel
        } finally {
            safeRecycle(root)
        }
    }

    suspend fun typeTextIntoNode(
        textToType: String,
        bounds: UiBounds?,
        resourceId: String? = null,
        hintText: String? = null,
    ): Boolean {
        val root = rootInActiveWindow ?: return false
        try {
            val target = if (bounds != null || !resourceId.isNullOrBlank() || !hintText.isNullOrBlank()) {
                findMatchingNode(root, bounds, hintText, null, resourceId)
            } else {
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            } ?: return false
            try {
                // Hard safety check: refuse typing into password fields under all circumstances.
                if (target.isPassword || !target.isEditable || !target.isEnabled) {
                    return false
                }
                val rect = Rect()
                target.getBoundsInScreen(rect)
                val (screenW, screenH) = getScreenDimensions()
                CursorMotion.boundsCenterClamped(
                    UiBounds(rect.left, rect.top, rect.right, rect.bottom), screenW, screenH,
                )?.let { cursor.moveTo(it) }
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToType)
                }
                val typed = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                cursor.scheduleHide()
                return typed
            } finally {
                if (target !== root) safeRecycle(target)
            }
        } finally {
            safeRecycle(root)
        }
    }

    suspend fun scrollSemantic(forward: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        try {
            val scrollable = findFirstScrollable(root) ?: return false
            try {
                val action = if (forward) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                val (screenW, screenH) = getScreenDimensions()
                cursor.moveTo(CursorPoint(screenW / 2f, screenH / 2f))
                cursor.pulse()
                val scrolled = scrollable.performAction(action)
                cursor.scheduleHide()
                return scrolled
            } finally {
                if (scrollable !== root) safeRecycle(scrollable)
            }
        } finally {
            safeRecycle(root)
        }
    }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    suspend fun tapCoordinates(x: Float, y: Float, durationMs: Long = 80L): Boolean {
        if (x < 0f || y < 0f) return false
        val (screenW, screenH) = getScreenDimensions()
        val target = CursorMotion.clampToScreen(CursorPoint(x, y), screenW, screenH)
        try {
            cursor.moveTo(target)
            cursor.pulse()
            val ok = tapCoordinatesGesture(target.x, target.y, durationMs)
            cursor.scheduleHide()
            return ok
        } catch (cancel: CancellationException) {
            cursor.hideNow()
            throw cancel
        }
    }

    private suspend fun tapCoordinatesGesture(x: Float, y: Float, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(20L, 1_000L))
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun swipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 350L,
    ): Boolean {
        if (startX < 0f || startY < 0f || endX < 0f || endY < 0f) return false
        val (screenW, screenH) = getScreenDimensions()
        val from = CursorMotion.clampToScreen(CursorPoint(startX, startY), screenW, screenH)
        val to = CursorMotion.clampToScreen(CursorPoint(endX, endY), screenW, screenH)
        val gestureDuration = durationMs.coerceIn(50L, 3_000L)
        try {
            cursor.moveTo(from)
            val path = Path().apply {
                moveTo(from.x, from.y)
                lineTo(to.x, to.y)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, gestureDuration)
            // Cursor rides along the gesture path so scrolling/clicking is visible.
            val ok = coroutineScope {
                val follow = async { cursor.followPath(from, to, gestureDuration) }
                val dispatched = dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
                follow.await()
                dispatched
            }
            cursor.scheduleHide()
            return ok
        } catch (cancel: CancellationException) {
            cursor.hideNow()
            throw cancel
        }
    }

    private suspend fun dispatchGestureSuspend(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null,
            )
            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }

    private fun findMatchingNode(
        root: AccessibilityNodeInfo,
        bounds: UiBounds?,
        text: String?,
        contentDescription: String?,
        resourceId: String?,
    ): AccessibilityNodeInfo? {
        val visited: MutableSet<AccessibilityNodeInfo> = Collections.newSetFromMap(IdentityHashMap())
        val rect = Rect()

        fun search(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (!visited.add(node) || depth > UiTreeBuilder.DEFAULT_MAX_DEPTH) return null

            val boundsMatch = if (bounds != null) {
                node.getBoundsInScreen(rect)
                rect.left == bounds.left && rect.top == bounds.top &&
                    rect.right == bounds.right && rect.bottom == bounds.bottom
            } else {
                true
            }
            val resMatch = resourceId.isNullOrBlank() || node.viewIdResourceName == resourceId
            val textMatch = text.isNullOrBlank() ||
                node.text?.toString()?.contains(text, ignoreCase = true) == true
            val descMatch = contentDescription.isNullOrBlank() ||
                node.contentDescription?.toString()?.contains(contentDescription, ignoreCase = true) == true

            val hasSelector = bounds != null || !resourceId.isNullOrBlank() ||
                !text.isNullOrBlank() || !contentDescription.isNullOrBlank()
            if (hasSelector && boundsMatch && resMatch && textMatch && descMatch) {
                return node
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val found = search(child, depth + 1)
                if (found != null) {
                    if (child !== found) safeRecycle(child)
                    return found
                }
                safeRecycle(child)
            }
            return null
        }

        return search(root, 0)
    }

    private fun findFirstScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val visited: MutableSet<AccessibilityNodeInfo> = Collections.newSetFromMap(IdentityHashMap())
        fun search(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (!visited.add(node) || depth > UiTreeBuilder.DEFAULT_MAX_DEPTH) return null
            if (node.isScrollable && node.isVisibleToUser && node.isEnabled) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val found = search(child, depth + 1)
                if (found != null) {
                    if (child !== found) safeRecycle(child)
                    return found
                }
                safeRecycle(child)
            }
            return null
        }
        return search(root, 0)
    }

    @Suppress("DEPRECATION")
    private fun getScreenDimensions(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val metrics = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    @Suppress("DEPRECATION")
    private fun safeRecycle(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { node.recycle() }
        }
    }

    companion object {
        @Volatile
        var instance: RaakaAccessibilityService? = null
            private set

        private val _serviceConnected = MutableStateFlow(false)
        val serviceConnected: StateFlow<Boolean> = _serviceConnected.asStateFlow()

        fun isRunning(): Boolean = instance != null
    }
}
