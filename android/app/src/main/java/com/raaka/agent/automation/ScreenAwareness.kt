package com.raaka.agent.automation

import com.raaka.agent.data.ScreenNodeSummary
import com.raaka.agent.data.ScreenStateUpdatePayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/**
 * Pure decision logic for continuous screen awareness ("always see screen").
 * JVM-testable: debounce timing, dedupe hash, own-overlay event filtering and
 * redaction decision. No Android types.
 */
object ScreenAwarenessPolicy {
    /** Coalesce event bursts; capture this long after the last event. */
    const val DEBOUNCE_MS = 300L

    /** Never capture more often than this, however busy the screen is. */
    const val MIN_INTERVAL_MS = 400L

    const val MAX_NODES = 60
    const val MAX_SUMMARY_CHARS = 1_500

    const val OWN_PACKAGE = "com.raaka.agent"

    // AccessibilityEvent type values (stable platform constants).
    const val EVENT_WINDOW_STATE_CHANGED = 32
    const val EVENT_WINDOW_CONTENT_CHANGED = 2048

    /**
     * Should this accessibility event schedule a capture?
     * Own-package content churn is our cursor overlay (feedback loop) — ignore.
     * Own-package window-state change means the user opened Raaka itself — allow.
     */
    fun shouldSchedule(eventType: Int, eventPackage: String?): Boolean {
        if (eventType != EVENT_WINDOW_STATE_CHANGED && eventType != EVENT_WINDOW_CONTENT_CHANGED) {
            return false
        }
        if (eventPackage == OWN_PACKAGE && eventType == EVENT_WINDOW_CONTENT_CHANGED) return false
        return true
    }

    /** Delay before capture given last capture time (debounce + min interval). */
    fun captureDelayMs(nowMs: Long, lastCaptureMs: Long, immediate: Boolean = false): Long {
        if (immediate) return 0L
        val sinceLast = nowMs - lastCaptureMs
        val minIntervalWait = if (lastCaptureMs <= 0L) 0L else (MIN_INTERVAL_MS - sinceLast).coerceAtLeast(0L)
        return maxOf(DEBOUNCE_MS, minIntervalWait)
    }

    fun summaryHash(packageName: String, activityName: String?, summary: String, nodeCount: Int): String {
        val input = "$packageName|${activityName.orEmpty()}|$nodeCount|$summary"
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    fun isDuplicate(previousHash: String?, newHash: String): Boolean =
        !previousHash.isNullOrEmpty() && previousHash == newHash

    private val SENSITIVE_MARKERS = listOf(
        "password", "passcode", "one-time password", "otp", "verification code",
        "enter pin", "upi pin", "upipin", "pin_input", "cvv", "seed phrase", "recovery phrase",
        "bank login", "netbanking", "auth_code", "2fa",
    )

    /**
     * Whole-screen redaction: any redacted node (password/OTP field found by
     * UiTreeBuilder), a secure flag, or sensitive markers in package/activity/
     * summary means only package/activity leave the phone — no tree text/nodes.
     */
    fun shouldRedact(
        packageName: String,
        activityName: String?,
        summary: String,
        redactedNodeCount: Int,
        isSecure: Boolean,
    ): Boolean {
        if (isSecure || redactedNodeCount > 0) return true
        val combined = "$packageName ${activityName.orEmpty()} $summary".lowercase()
        return SENSITIVE_MARKERS.any { combined.contains(it) }
    }
}

/**
 * Continuous screen watcher: accessibility events -> debounced tree capture ->
 * [ScreenStateUpdatePayload] over the existing WebSocket. Tree summary +
 * capped actionable nodes only; never a screenshot stream. Stops on
 * disconnect / kill switch / toggle off (call [stop]); dedupes unchanged
 * screens by hash so idle screens cost nothing.
 */
class ScreenAwarenessObserver(
    private val isEnabled: () -> Boolean,
    private val isConnected: () -> Boolean,
    private val isKillSwitchEngaged: () -> Boolean,
    private val observe: () -> RawScreenObservation?,
    private val send: (ScreenStateUpdatePayload) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var pendingJob: Job? = null

    @Volatile
    private var lastCaptureMs: Long = 0L

    @Volatile
    private var lastSentHash: String? = null

    @Volatile
    private var stopped: Boolean = false

    fun onAccessibilityEvent(eventType: Int, eventPackage: String?) {
        if (stopped) return
        if (!ScreenAwarenessPolicy.shouldSchedule(eventType, eventPackage)) return
        // Window/app change: update immediately; content churn: debounce.
        schedule(immediate = eventType == ScreenAwarenessPolicy.EVENT_WINDOW_STATE_CHANGED)
    }

    /** Connected / toggle turned on / kill switch reset: capture right away. */
    fun captureNow() {
        if (stopped) return
        lastSentHash = null
        schedule(immediate = true)
    }

    fun stop() {
        stopped = true
        pendingJob?.cancel()
        pendingJob = null
        lastSentHash = null
    }

    fun resume() {
        stopped = false
        captureNow()
    }

    private fun schedule(immediate: Boolean = false) {
        pendingJob?.cancel()
        val waitMs = ScreenAwarenessPolicy.captureDelayMs(
            System.currentTimeMillis(), lastCaptureMs, immediate = immediate,
        )
        pendingJob = scope.launch {
            if (waitMs > 0L) delay(waitMs)
            captureAndSend()
        }
    }

    private fun captureAndSend() {
        if (stopped || !isEnabled() || !isConnected() || isKillSwitchEngaged()) return
        val obs = runCatching { observe() }.getOrNull() ?: return
        lastCaptureMs = System.currentTimeMillis()
        val summary = obs.tree.summary.take(ScreenAwarenessPolicy.MAX_SUMMARY_CHARS)
        val redacted = ScreenAwarenessPolicy.shouldRedact(
            packageName = obs.packageName,
            activityName = obs.activityName,
            summary = summary,
            redactedNodeCount = obs.tree.redactedNodeCount,
            isSecure = obs.isSecure,
        )
        val hash = ScreenAwarenessPolicy.summaryHash(
            obs.packageName, obs.activityName,
            if (redacted) "" else summary, obs.tree.nodes.size,
        )
        if (ScreenAwarenessPolicy.isDuplicate(lastSentHash, hash)) return
        lastSentHash = hash
        val nodes = if (redacted) {
            emptyList()
        } else {
            obs.tree.nodes
                .filter { !it.isRedacted && !it.isPassword }
                .take(ScreenAwarenessPolicy.MAX_NODES)
                .map { n ->
                    ScreenNodeSummary(
                        elementId = n.elementId,
                        text = n.text,
                        contentDescription = n.contentDescription,
                        resourceId = n.resourceId,
                        className = n.className,
                        left = n.bounds.left,
                        top = n.bounds.top,
                        right = n.bounds.right,
                        bottom = n.bounds.bottom,
                        clickable = n.clickable,
                        editable = n.editable,
                        scrollable = n.scrollable,
                        focused = n.focused,
                    )
                }
        }
        send(
            ScreenStateUpdatePayload(
                stateId = "state-${UUID.randomUUID().toString().replace("-", "").take(12)}",
                packageName = obs.packageName,
                activityName = obs.activityName,
                widthPx = obs.widthPx,
                heightPx = obs.heightPx,
                orientation = obs.orientation,
                isSecure = obs.isSecure,
                redacted = redacted,
                capturedAt = Instant.now().toString(),
                treeSummary = if (redacted) "" else summary,
                nodeCount = obs.tree.nodes.size,
                truncated = obs.tree.truncated,
                redactedNodeCount = obs.tree.redactedNodeCount,
                summaryHash = hash,
                nodes = nodes,
            ),
        )
    }
}
