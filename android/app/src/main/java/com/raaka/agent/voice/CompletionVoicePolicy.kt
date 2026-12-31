package com.raaka.agent.voice

/**
 * Pure policy for the spoken task-completion announcement (v0.4.3 mute).
 * Muting silences succeeded/failed/stopped announcements only; approval
 * prompts always speak (safety: user must know confirmation is needed).
 */
object CompletionVoicePolicy {
    val COMPLETION_STATUSES = setOf("succeeded", "failed", "stopped")

    fun shouldSpeakCompletion(muted: Boolean, status: String): Boolean =
        !muted && status in COMPLETION_STATUSES

    fun shouldSpeakApproval(muted: Boolean): Boolean = true
}
