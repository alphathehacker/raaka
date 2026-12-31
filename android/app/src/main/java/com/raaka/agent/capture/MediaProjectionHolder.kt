package com.raaka.agent.capture

import android.content.Intent
import android.media.projection.MediaProjection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CaptureConsentState(
    val hasConsentToken: Boolean = false,
    val sessionActive: Boolean = false,
    val lastStatus: String = "Not authorized",
)

/**
 * Holds user-authorized MediaProjection state in memory only (never persisted).
 * Respects Android 14–16 single-use consent semantics and cleans up immediately on stop.
 */
object MediaProjectionHolder {
    private val _state = MutableStateFlow(CaptureConsentState())
    val state: StateFlow<CaptureConsentState> = _state.asStateFlow()

    @Volatile
    private var pendingResultCode: Int? = null

    @Volatile
    private var pendingData: Intent? = null

    @Volatile
    var activeProjection: MediaProjection? = null
        private set

    fun storeConsent(resultCode: Int, data: Intent?) {
        if (data == null) {
            markDenied("Screen capture consent returned empty data.")
            return
        }
        pendingResultCode = resultCode
        pendingData = Intent(data)
        _state.value = CaptureConsentState(
            hasConsentToken = true,
            sessionActive = false,
            lastStatus = "Consent granted; ready to start capture session.",
        )
    }

    fun markDenied(reason: String = "Screen capture permission denied by user.") {
        pendingResultCode = null
        pendingData = null
        _state.value = CaptureConsentState(
            hasConsentToken = false,
            sessionActive = false,
            lastStatus = reason,
        )
    }

    fun consumeConsent(): Pair<Int, Intent>? {
        val code = pendingResultCode ?: return null
        val data = pendingData ?: return null
        // Android 14+ enforces single-use consent tokens; clear immediately on consumption.
        pendingResultCode = null
        pendingData = null
        return code to data
    }

    fun attachProjection(projection: MediaProjection) {
        activeProjection = projection
        _state.value = CaptureConsentState(
            hasConsentToken = false,
            sessionActive = true,
            lastStatus = "Active foreground screen-capture session (on-demand only).",
        )
    }

    fun clearProjection(reason: String = "Screen capture session stopped.") {
        val proj = activeProjection
        activeProjection = null
        pendingResultCode = null
        pendingData = null
        runCatching { proj?.stop() }
        _state.value = CaptureConsentState(
            hasConsentToken = false,
            sessionActive = false,
            lastStatus = reason,
        )
    }

    fun hasActiveSession(): Boolean = activeProjection != null
}
