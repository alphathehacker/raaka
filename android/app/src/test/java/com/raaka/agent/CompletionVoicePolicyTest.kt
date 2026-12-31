package com.raaka.agent

import com.raaka.agent.data.RaakaConfig
import com.raaka.agent.voice.CompletionVoicePolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompletionVoicePolicyTest {

    @Test
    fun unmutedByDefaultAndSpeaksCompletion() {
        assertFalse(RaakaConfig().muteCompletionVoice)
        assertTrue(CompletionVoicePolicy.shouldSpeakCompletion(muted = false, status = "succeeded"))
        assertTrue(CompletionVoicePolicy.shouldSpeakCompletion(muted = false, status = "failed"))
        assertTrue(CompletionVoicePolicy.shouldSpeakCompletion(muted = false, status = "stopped"))
    }

    @Test
    fun mutedSilencesCompletionAndFailure() {
        assertFalse(CompletionVoicePolicy.shouldSpeakCompletion(muted = true, status = "succeeded"))
        assertFalse(CompletionVoicePolicy.shouldSpeakCompletion(muted = true, status = "failed"))
        assertFalse(CompletionVoicePolicy.shouldSpeakCompletion(muted = true, status = "stopped"))
    }

    @Test
    fun approvalAlwaysSpeaksAndRunningNeverAnnounces() {
        assertTrue(CompletionVoicePolicy.shouldSpeakApproval(muted = true))
        assertFalse(CompletionVoicePolicy.shouldSpeakCompletion(muted = false, status = "running"))
        assertFalse(CompletionVoicePolicy.shouldSpeakCompletion(muted = false, status = "planning"))
    }
}
