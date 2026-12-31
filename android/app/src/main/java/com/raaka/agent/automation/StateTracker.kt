package com.raaka.agent.automation

import com.raaka.agent.data.ScreenStatePayload
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

data class TrackedScreenState(
    val state: ScreenStatePayload,
    val tree: UiTreeResult,
    val elementBounds: Map<String, UiBounds>,
)

enum class VerificationStatus {
    VERIFIED,
    FAILED,
    UNCERTAIN,
    TIMED_OUT,
}

data class VerificationOutcome(
    val status: VerificationStatus,
    val verified: Boolean,
    val expectedSummary: String,
    val observedSummary: String,
    val mismatchReason: String? = null,
)

/**
 * Tracks the active screen observation state_id, rejects stale action targets,
 * and evaluates post-action verification predicates against fresh UI observations.
 */
class StateTracker {
    private val counter = AtomicLong(0L)

    @Volatile
    private var current: TrackedScreenState? = null

    fun recordObservation(
        packageName: String,
        activityName: String?,
        widthPx: Int,
        heightPx: Int,
        orientation: String,
        isSecure: Boolean,
        tree: UiTreeResult,
        hasScreenshot: Boolean = false,
    ): TrackedScreenState {
        val stateId = "state-${counter.incrementAndGet().toString().padStart(4, '0')}"
        val payload = ScreenStatePayload(
            stateId = stateId,
            packageName = packageName,
            activityName = activityName,
            widthPx = widthPx.coerceAtLeast(0),
            heightPx = heightPx.coerceAtLeast(0),
            orientation = orientation,
            isSecure = isSecure,
            capturedAt = Instant.now().toString(),
            treeSummary = tree.summary,
            hasScreenshot = hasScreenshot,
        )
        val boundsMap = tree.nodes.associate { it.elementId to it.bounds }
        val tracked = TrackedScreenState(
            state = payload,
            tree = tree,
            elementBounds = boundsMap,
        )
        current = tracked
        return tracked
    }

    fun currentState(): TrackedScreenState? = current

    fun isCurrentState(stateId: String?): Boolean {
        val latest = current ?: return false
        return !stateId.isNullOrBlank() && latest.state.stateId == stateId
    }

    fun clear() {
        current = null
    }

    /**
     * Evaluate expected post-conditions supplied in arguments against a fresh observation.
     * Supports:
     * - expected_package: String
     * - expected_text / contains_text: String
     * - absent_text: String
     * - expected_checked: Boolean (paired with target/text)
     * - target_changed: Boolean (compares against previous state_id)
     */
    fun verifyExpectation(
        arguments: JsonObject,
        fresh: TrackedScreenState,
        previous: TrackedScreenState?,
    ): VerificationOutcome {
        val expectedPackage = (arguments["expected_package"] as? JsonPrimitive)?.contentOrNull?.trim()
        val expectedText = (arguments["expected_text"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: (arguments["contains_text"] as? JsonPrimitive)?.contentOrNull?.trim()
        val absentText = (arguments["absent_text"] as? JsonPrimitive)?.contentOrNull?.trim()
        val expectedChecked = (arguments["expected_checked"] as? JsonPrimitive)?.booleanOrNull
        val checkChanged = (arguments["expect_state_change"] as? JsonPrimitive)?.booleanOrNull == true
        val expectedLabels = (arguments["expected_any_text"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()

        val checks = mutableListOf<String>()
        val mismatches = mutableListOf<String>()

        if (!expectedPackage.isNullOrEmpty()) {
            checks.add("package=$expectedPackage")
            if (!fresh.state.packageName.equals(expectedPackage, ignoreCase = true)) {
                mismatches.add("expected package '$expectedPackage' but observed '${fresh.state.packageName}'")
            }
        }

        if (!expectedText.isNullOrEmpty()) {
            checks.add("text contains '$expectedText'")
            val match = fresh.tree.findByTextOrDescription(expectedText, exact = false)
            if (match == null) {
                mismatches.add("expected text '$expectedText' not found on current screen")
            } else if (expectedChecked != null && match.checkable && match.checked != expectedChecked) {
                mismatches.add("control '$expectedText' checked=${match.checked}, expected=$expectedChecked")
            }
        }

        if (expectedLabels.isNotEmpty()) {
            checks.add("any text in $expectedLabels")
            val found = expectedLabels.any { fresh.tree.findByTextOrDescription(it, exact = false) != null }
            if (!found) {
                mismatches.add("none of expected labels $expectedLabels were visible")
            }
        }

        if (!absentText.isNullOrEmpty()) {
            checks.add("text absent '$absentText'")
            if (fresh.tree.findByTextOrDescription(absentText, exact = false) != null) {
                mismatches.add("text '$absentText' is still present on screen")
            }
        }

        if (checkChanged) {
            checks.add("screen changed")
            val changed = previous == null ||
                fresh.state.packageName != previous.state.packageName ||
                fresh.tree.summary != previous.tree.summary ||
                fresh.tree.nodes.size != previous.tree.nodes.size
            if (!changed) {
                mismatches.add("screen appears unchanged after action")
            }
        }

        val observedSummary = "${fresh.state.packageName}: ${fresh.tree.summary}"
        if (checks.isEmpty()) {
            return VerificationOutcome(
                status = VerificationStatus.UNCERTAIN,
                verified = false,
                expectedSummary = "No explicit post-condition provided",
                observedSummary = observedSummary,
                mismatchReason = "Action executed without explicit verification criteria; inspect screen state.",
            )
        }

        val expectedSummary = checks.joinToString("; ")
        if (mismatches.isEmpty()) {
            return VerificationOutcome(
                status = VerificationStatus.VERIFIED,
                verified = true,
                expectedSummary = expectedSummary,
                observedSummary = observedSummary,
            )
        }

        return VerificationOutcome(
            status = VerificationStatus.FAILED,
            verified = false,
            expectedSummary = expectedSummary,
            observedSummary = observedSummary,
            mismatchReason = mismatches.joinToString("; "),
        )
    }
}
