package com.raaka.agent.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.res.Configuration
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CancellationException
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

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeReleaseRunnable: Runnable? = null

    @Volatile
    private var lastActivityName: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _serviceConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // Continuous screen awareness (debounced/deduped in the observer).
        screenEventListener?.invoke(event.eventType, event.packageName?.toString())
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
        wakeReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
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
        hintText: String? = null,
    ): TapElementOutcome {
        val root = rootInActiveWindow ?: return TapElementOutcome(false, TapMethod.FAILED)
        val toRelease = mutableListOf<AccessibilityNodeInfo>()
        try {
            val matched = findMatchingNode(root, bounds, text, contentDescription, resourceId, hintText)
                ?: return TapElementOutcome(false, TapMethod.FAILED, overlayAttached = cursor.isAttached)
            val target = matched.node
            if (target !== root) toRelease.add(target)
            if (target.isPassword || !target.isEnabled) {
                return TapElementOutcome(
                    false, TapMethod.FAILED,
                    nodeClickable = target.isClickable, nodeEditable = target.isEditable,
                    nodeFocused = target.isFocused, boundsUsed = boundsOf(target),
                    matchTier = matched.tier, targetFound = true,
                )
            }
            // Editable descendant (search container -> inner EditText) for focus.
            var editableNode: AccessibilityNodeInfo? = if (target.isEditable) target else null
            var editableDescendantUsed = false
            if (editableNode == null) {
                editableNode = findEditableDescendant(target, maxDepth = 3)
                if (editableNode != null) {
                    editableDescendantUsed = true
                    toRelease.add(editableNode)
                }
            }
            // Clickable-ancestor chain: target, parent, grandparent, ...
            val chain = mutableListOf(target)
            var cursorNode: AccessibilityNodeInfo? = target
            while (cursorNode != null && chain.size < 8) {
                val parent = cursorNode.parent ?: break
                toRelease.add(parent)
                chain.add(parent)
                cursorNode = parent
            }
            val ancestorIndex = CursorMotion.chooseClickableAncestor(chain.map { flagsOf(it) })
            val clickNode = if (ancestorIndex >= 0) chain[ancestorIndex] else null
            val ancestorUsed = ancestorIndex > 0
            val boundsUsed = boundsOf(clickNode ?: target) ?: bounds
            val (screenW, screenH) = getScreenDimensions()
            val center = CursorMotion.boundsCenterClamped(boundsUsed, screenW, screenH)
                ?: CursorMotion.boundsCenterClamped(boundsOf(target), screenW, screenH)
            val overlayAttached = if (center != null) cursor.moveTo(center) else cursor.isAttached

            var focusAttempted = false
            val focusNode = editableNode
            if (focusNode != null && CursorMotion.shouldAttemptFocus(focusNode.isEditable, focusNode.isPassword)) {
                focusAttempted = true
                runCatching { focusNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            }

            val clickAccepted = clickNode != null &&
                runCatching { clickNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
            val diag = { method: TapMethod, ok: Boolean, gestureCompleted: Boolean? ->
                TapElementOutcome(
                    ok = ok, method = method, focusAttempted = focusAttempted,
                    overlayAttached = overlayAttached, gestureCompleted = gestureCompleted,
                    nodeClickable = target.isClickable, nodeEditable = target.isEditable,
                    nodeFocused = target.isFocused, boundsUsed = boundsUsed,
                    ancestorUsed = ancestorUsed, editableDescendantUsed = editableDescendantUsed,
                    matchTier = matched.tier, targetFound = true,
                )
            }
            if (clickAccepted) {
                cursor.pulse()
                cursor.scheduleHide()
                return diag(TapMethod.ACCESSIBILITY_CLICK, true, null)
            }
            if (!CursorMotion.shouldGestureFallback(clickAccepted, center != null)) {
                cursor.scheduleHide()
                return diag(TapMethod.FAILED, false, null)
            }
            // Real gesture tap, cursor window hidden so anti-tapjacking
            // cannot cancel it. This focuses fields ignoring ACTION_CLICK.
            cursor.pulse()
            val gestureOk = cursor.withHiddenForGesture {
                tapCoordinatesGesture(center!!.x, center.y, 90L)
            }
            if (gestureOk && focusNode != null &&
                CursorMotion.shouldAttemptFocus(focusNode.isEditable, focusNode.isPassword)
            ) {
                focusAttempted = true
                runCatching { focusNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            }
            cursor.scheduleHide()
            return diag(
                when {
                    !gestureOk -> TapMethod.FAILED
                    focusAttempted -> TapMethod.FOCUS_AND_GESTURE
                    else -> TapMethod.GESTURE_FALLBACK
                },
                gestureOk,
                gestureOk,
            )
        } catch (cancel: CancellationException) {
            cursor.setTaskActive(false, "Stopped")
            throw cancel
        } finally {
            toRelease.forEach { if (it !== root) safeRecycle(it) }
            safeRecycle(root)
        }
    }

    /**
     * Type via ACTION_SET_TEXT (replace semantics, as before). Chain:
     * resolve editable node (selector / focused / editable descendant /
     * first editable when unfocused) -> focus -> SET_TEXT -> on rejection,
     * re-find the focused editable node and SET_TEXT once more. Never
     * clipboard paste (would clobber the user's clipboard), never password.
     */
    suspend fun typeTextIntoNode(
        textToType: String,
        bounds: UiBounds?,
        resourceId: String? = null,
        hintText: String? = null,
    ): TypeTextOutcome {
        val root = rootInActiveWindow ?: return TypeTextOutcome(false)
        val toRelease = mutableListOf<AccessibilityNodeInfo>()
        try {
            var matchTier = "none"
            var target = if (bounds != null || !resourceId.isNullOrBlank() || !hintText.isNullOrBlank()) {
                // hintText is the resolved node's own text here: exact tier,
                // with bounds/resource identity ranked above it.
                findMatchingNode(root, bounds, hintText, null, resourceId)
                    ?.also { matchTier = it.tier }?.node
            } else {
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?.also { matchTier = "focused" }
            }
            if (target != null && target !== root) toRelease.add(target)
            var editableDescendantUsed = false
            if (target != null && !target.isEditable) {
                val descendant = findEditableDescendant(target, maxDepth = 3)
                if (descendant != null) {
                    editableDescendantUsed = true
                    toRelease.add(descendant)
                    target = descendant
                }
            }
            if (target == null) {
                // Nothing focused/selected: first visible editable field.
                target = findEditableDescendant(root, maxDepth = UiTreeBuilder.DEFAULT_MAX_DEPTH)
                if (target != null && matchTier == "none") matchTier = "first_editable"
                if (target != null) {
                    editableDescendantUsed = true
                    if (target !== root) toRelease.add(target)
                }
            }
            val node = target ?: return TypeTextOutcome(
                false, overlayAttached = cursor.isAttached, matchTier = matchTier,
            )
            if (!CursorMotion.canTypeInto(flagsOf(node))) {
                return TypeTextOutcome(
                    false, overlayAttached = cursor.isAttached,
                    nodeEditable = node.isEditable, nodeFocused = node.isFocused,
                    boundsUsed = boundsOf(node), editableDescendantUsed = editableDescendantUsed,
                    matchTier = matchTier, targetFound = true,
                )
            }
            val (screenW, screenH) = getScreenDimensions()
            val overlayAttached = CursorMotion.boundsCenterClamped(boundsOf(node), screenW, screenH)
                ?.let { cursor.moveTo(it) } ?: cursor.isAttached
            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            fun setText(n: AccessibilityNodeInfo): Boolean {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToType)
                }
                return runCatching { n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }
                    .getOrDefault(false)
            }
            var method = "set_text"
            var typed = setText(node)
            if (CursorMotion.typingNextStep(typed, alreadyRetried = false) == "refocus_and_set_text") {
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null) {
                    if (focused !== root) toRelease.add(focused)
                    if (CursorMotion.canTypeInto(flagsOf(focused))) {
                        runCatching { focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                        typed = setText(focused)
                        if (typed) method = "set_text_refocus"
                    }
                }
            }
            cursor.scheduleHide()
            return TypeTextOutcome(
                ok = typed,
                method = if (typed) method else "failed",
                overlayAttached = overlayAttached,
                nodeEditable = node.isEditable,
                nodeFocused = node.isFocused,
                boundsUsed = boundsOf(node),
                editableDescendantUsed = editableDescendantUsed,
                matchTier = matchTier,
                targetFound = true,
            )
        } catch (cancel: CancellationException) {
            cursor.setTaskActive(false, "Stopped")
            throw cancel
        } finally {
            toRelease.forEach { if (it !== root) safeRecycle(it) }
            safeRecycle(root)
        }
    }

    private fun flagsOf(node: AccessibilityNodeInfo): TapNodeFlags = TapNodeFlags(
        clickable = node.isClickable,
        editable = node.isEditable,
        enabled = node.isEnabled,
        isPassword = node.isPassword,
    )

    private fun boundsOf(node: AccessibilityNodeInfo?): UiBounds? {
        if (node == null) return null
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return UiBounds(rect.left, rect.top, rect.right, rect.bottom)
    }

    /** First enabled, non-password editable descendant within [maxDepth]. */
    private fun findEditableDescendant(node: AccessibilityNodeInfo, maxDepth: Int): AccessibilityNodeInfo? {
        if (maxDepth < 0) return null
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (CursorMotion.canTypeInto(flagsOf(child)) && child.isVisibleToUser) return child
            val found = findEditableDescendant(child, maxDepth - 1)
            if (found != null) {
                if (child !== found) safeRecycle(child)
                return found
            }
            safeRecycle(child)
        }
        return null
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

    /**
     * Always-active cursor + stay-awake: visible through the task, then dim
     * Ready state (session stays connected for the next instruction).
     * Partial wake lock held during the task and a 2-minute ready window,
     * then released (battery); cursor/connection remain.
     */
    /** Hide cursor while [block] runs (e.g. screenshot capture). */
    suspend fun <T> withCursorHidden(block: suspend () -> T): T =
        cursor.withHiddenForGesture(block)

    fun setCursorTaskActive(active: Boolean, label: String? = null) {
        cursor.setTaskActive(active, label)
        if (active) {
            wakeReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
            wakeReleaseRunnable = null
            runCatching {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                val lock = wakeLock ?: pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "raaka:task",
                ).apply { setReferenceCounted(false) }.also { wakeLock = it }
                if (!lock.isHeld) lock.acquire(10 * 60 * 1000L)
            }
        } else {
            val runnable = Runnable {
                runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
            }
            wakeReleaseRunnable = runnable
            mainHandler.postDelayed(runnable, 2 * 60 * 1000L)
        }
    }

    /** Cheap foreground package read (no full tree capture) for polling. */
    fun foregroundPackage(): String? =
        rootInActiveWindow?.let { root ->
            val pkg = root.packageName?.toString()
            safeRecycle(root)
            pkg
        }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    suspend fun tapCoordinates(x: Float, y: Float, durationMs: Long = 80L): GestureOutcome {
        if (x < 0f || y < 0f) return GestureOutcome(false, overlayAttached = cursor.isAttached)
        val (screenW, screenH) = getScreenDimensions()
        val target = CursorMotion.clampToScreen(CursorPoint(x, y), screenW, screenH)
        try {
            val overlayAttached = cursor.moveTo(target)
            cursor.pulse()
            val ok = cursor.withHiddenForGesture {
                tapCoordinatesGesture(target.x, target.y, durationMs)
            }
            cursor.scheduleHide()
            return GestureOutcome(ok, overlayAttached = overlayAttached, gestureCompleted = ok)
        } catch (cancel: CancellationException) {
            cursor.setTaskActive(false, "Stopped")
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
    ): GestureOutcome {
        if (startX < 0f || startY < 0f || endX < 0f || endY < 0f) {
            return GestureOutcome(false, overlayAttached = cursor.isAttached)
        }
        val (screenW, screenH) = getScreenDimensions()
        val from = CursorMotion.clampToScreen(CursorPoint(startX, startY), screenW, screenH)
        val to = CursorMotion.clampToScreen(CursorPoint(endX, endY), screenW, screenH)
        val gestureDuration = durationMs.coerceIn(50L, 3_000L)
        try {
            val overlayAttached = cursor.moveTo(from)
            cursor.pulse()
            val path = Path().apply {
                moveTo(from.x, from.y)
                lineTo(to.x, to.y)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, gestureDuration)
            // Cursor window hidden during the gesture (anti-tapjacking);
            // it reappears at the swipe end point afterwards.
            val ok = cursor.withHiddenForGesture {
                dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
            }
            cursor.moveTo(to, durationMs = 1L)
            cursor.scheduleHide()
            return GestureOutcome(ok, overlayAttached = overlayAttached, gestureCompleted = ok)
        } catch (cancel: CancellationException) {
            cursor.setTaskActive(false, "Stopped")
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

    private data class MatchedNode(val node: AccessibilityNodeInfo, val tier: String)

    /**
     * Tiered live-node lookup (see [SelectorMatcher]): collects every node in
     * one traversal and scores it; selectors are never ANDed together, so a
     * container resolved by bounds+resource still matches when the searched
     * text lives on a child. Non-chosen nodes are recycled (pre-API 34).
     */
    private fun findMatchingNode(
        root: AccessibilityNodeInfo,
        bounds: UiBounds?,
        text: String?,
        contentDescription: String?,
        resourceId: String?,
        hintText: String? = null,
    ): MatchedNode? {
        val query = SelectorQuery(bounds, text, contentDescription, resourceId, hintText)
        if (!query.hasSelector) return null
        val visited: MutableSet<AccessibilityNodeInfo> = Collections.newSetFromMap(IdentityHashMap())
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val candidates = mutableListOf<SelectorCandidate>()
        val rect = Rect()

        fun collect(node: AccessibilityNodeInfo, depth: Int) {
            if (!visited.add(node) || depth > UiTreeBuilder.DEFAULT_MAX_DEPTH) return
            node.getBoundsInScreen(rect)
            candidates.add(
                SelectorCandidate(
                    index = nodes.size,
                    bounds = UiBounds(rect.left, rect.top, rect.right, rect.bottom),
                    text = node.text?.toString().orEmpty(),
                    contentDescription = node.contentDescription?.toString().orEmpty(),
                    resourceId = node.viewIdResourceName.orEmpty(),
                    clickable = node.isClickable,
                    editable = node.isEditable,
                    enabled = node.isEnabled,
                    visible = node.isVisibleToUser,
                ),
            )
            nodes.add(node)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collect(child, depth + 1)
            }
        }
        collect(root, 0)

        val match = SelectorMatcher.bestMatch(query, candidates)
        val chosen = match?.let { nodes[it.candidate.index] }
        nodes.forEach { if (it !== root && it !== chosen) safeRecycle(it) }
        return if (match != null && chosen != null) MatchedNode(chosen, match.tier) else null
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

        /** Continuous-watch hook, set by RaakaApp; null when not observing. */
        @Volatile
        var screenEventListener: ((eventType: Int, eventPackage: String?) -> Unit)? = null

        /** Lifecycle hook for backend task status/result/cancel messages. */
        fun setCursorTaskActive(active: Boolean, label: String? = null) {
            instance?.setCursorTaskActive(active, label)
        }

        /** Manual disconnect/kill switch: remove ready cursor entirely. */
        fun hideCursor() {
            instance?.cursor?.hideNow()
        }
    }
}
