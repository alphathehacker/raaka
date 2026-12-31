package com.raaka.agent.network

import com.raaka.agent.automation.AndroidController
import com.raaka.agent.data.ActionRequestPayload
import com.raaka.agent.data.ActionResultPayload
import com.raaka.agent.data.ErrorCode
import com.raaka.agent.data.ErrorPayload
import com.raaka.agent.safety.LocalSafetyGuard
import kotlinx.coroutines.CancellationException
import java.util.Collections
import java.util.LinkedHashMap

/**
 * Coordinates controller execution with:
 * - Bounded action_id idempotency cache (prevents duplicate execution across WS reconnects).
 * - Immediate LocalSafetyGuard enforcement.
 * - Clean cancellation error reporting.
 *
 * Preserves compatibility with Phase 1 zero-arg construction (`ActionDispatcher(safetyGuard)`)
 * while accepting an optional [AndroidController] for Phase 2 live execution.
 */
class ActionDispatcher(
    private val safetyGuard: LocalSafetyGuard,
    private val controller: AndroidController? = null,
    private val maxCachedResults: Int = 128,
) {
    private val completedResults: MutableMap<String, ActionResultPayload> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ActionResultPayload>(maxCachedResults, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ActionResultPayload>?): Boolean =
                size > maxCachedResults
        },
    )

    /** Synchronous Phase 1 entry point (kept for backward compatibility). */
    fun dispatch(request: ActionRequestPayload): ActionResultPayload {
        val startMs = System.currentTimeMillis()
        val decision = safetyGuard.evaluate(request)
        if (!decision.allowed) {
            val code = if (decision.requiresUserConfirmation) {
                ErrorCode.CONFIRMATION_REQUIRED
            } else {
                ErrorCode.POLICY_BLOCKED
            }
            return ActionResultPayload(
                actionId = request.actionId,
                action = request.action,
                ok = false,
                executed = false,
                durationMs = (System.currentTimeMillis() - startMs).toInt().coerceAtLeast(0),
                error = ErrorPayload(
                    code = code,
                    message = decision.reason,
                    retryable = false,
                    uncertain = false,
                ),
            )
        }
        return ActionResultPayload(
            actionId = request.actionId,
            action = request.action,
            ok = false,
            executed = false,
            durationMs = (System.currentTimeMillis() - startMs).toInt().coerceAtLeast(0),
            error = ErrorPayload(
                code = ErrorCode.NOT_IMPLEMENTED,
                message = "No live AndroidController attached for synchronous dispatch; use dispatchAsync.",
                retryable = false,
                uncertain = false,
            ),
        )
    }

    /** Asynchronous Phase 2 execution with idempotency deduplication across reconnects. */
    suspend fun dispatchAsync(request: ActionRequestPayload): ActionResultPayload {
        // Return cached result if backend retried the exact same action_id after reconnect.
        completedResults[request.actionId]?.let { cached ->
            return cached.copy(
                warnings = cached.warnings + "Duplicate action_id suppressed; returned previous result.",
            )
        }

        val liveController = controller ?: return dispatch(request)
        val result = try {
            liveController.execute(request)
        } catch (_: CancellationException) {
            ActionResultPayload(
                actionId = request.actionId,
                action = request.action,
                ok = false,
                executed = false,
                durationMs = 0,
                error = ErrorPayload(
                    code = ErrorCode.ACTION_CANCELLED,
                    message = "Action '${request.actionId}' was cancelled.",
                    retryable = false,
                    uncertain = false,
                ),
            )
        }

        // Cache finalized outcomes (except transient CONFIRMATION_REQUIRED so user can approve and retry).
        if (result.error?.code != ErrorCode.CONFIRMATION_REQUIRED) {
            completedResults[request.actionId] = result
        }
        return result
    }

    fun clearCache() {
        completedResults.clear()
    }
}
