package com.raaka.agent

import android.speech.SpeechRecognizer
import com.raaka.agent.data.ActionRequestPayload
import com.raaka.agent.data.AndroidActionType
import com.raaka.agent.safety.LocalSafetyGuard
import com.raaka.agent.voice.SpeechRecognitionCallbacks
import com.raaka.agent.voice.SpeechRecognizerDriver
import com.raaka.agent.voice.TextToSpeechDriver
import com.raaka.agent.voice.TextToSpeechManager
import com.raaka.agent.voice.TtsAvailabilityStatus
import com.raaka.agent.voice.TtsCallbacks
import com.raaka.agent.voice.VoiceLanguage
import com.raaka.agent.voice.VoiceManager
import com.raaka.agent.voice.VoiceSessionState
import com.raaka.agent.voice.VoiceSpeechSanitizer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeSpeechDriver(
    var available: Boolean = true,
) : SpeechRecognizerDriver {
    var startCount = 0
    var stopCount = 0
    var cancelCount = 0
    var lastLanguageTag: String? = null
    var callbacks: SpeechRecognitionCallbacks? = null

    override fun isRecognitionAvailable(): Boolean = available

    override fun startListening(languageTag: String, callbacks: SpeechRecognitionCallbacks) {
        startCount++
        lastLanguageTag = languageTag
        this.callbacks = callbacks
    }

    override fun stopListening() {
        stopCount++
    }

    override fun cancel() {
        cancelCount++
    }

    override fun destroy() = Unit
}

private class FakeTtsDriver(
    var initOk: Boolean = true,
    var availableLanguages: Set<String> = setOf("en-IN", "en-US"),
) : TextToSpeechDriver {
    var lastSpokenText: String? = null
    var lastLanguageSet: String? = null
    var lastRate: Float = 1.0f
    var lastVolume: Float = 1.0f
    var stopCount = 0
    var shutdownCalled = false
    var callbacks: TtsCallbacks? = null

    override fun initialize(onReady: (success: Boolean) -> Unit) = onReady(initOk)
    override fun isLanguageAvailable(languageTag: String): Boolean = languageTag in availableLanguages
    override fun setLanguage(languageTag: String): Boolean {
        if (languageTag !in availableLanguages) return false
        lastLanguageSet = languageTag
        return true
    }

    override fun setSpeechRate(rate: Float) {
        lastRate = rate
    }

    override fun speak(text: String, utteranceId: String, volume: Float, callbacks: TtsCallbacks): Boolean {
        lastSpokenText = text
        lastVolume = volume
        this.callbacks = callbacks
        return true
    }

    override fun stop() {
        stopCount++
    }

    override fun shutdown() {
        shutdownCalled = true
    }
}

class VoiceEngineTest {

    @Test
    fun englishPushToTalkStateTransitionsAndDispatch() {
        val driver = FakeSpeechDriver()
        var dispatched: Pair<String, String>? = null
        val manager = VoiceManager(
            driver = driver,
            initialLanguage = VoiceLanguage.ENGLISH_IN,
            onCommandReady = { text, lang ->
                dispatched = text to lang
                true
            },
        )
        manager.setPermissionGranted(true)
        assertTrue(manager.startListening())
        assertEquals(VoiceSessionState.LISTENING, manager.snapshot.value.state)
        assertEquals("en-IN", driver.lastLanguageTag)

        driver.callbacks?.onPartialResult("Open Set")
        assertEquals("Open Set", manager.snapshot.value.partialText)

        driver.callbacks?.onEndOfSpeech()
        assertEquals(VoiceSessionState.PROCESSING_SPEECH, manager.snapshot.value.state)

        driver.callbacks?.onFinalResult("Open Settings")
        assertEquals("Open Settings", manager.snapshot.value.finalText)
        assertEquals(VoiceSessionState.DISPATCHING_TO_AGENT, manager.snapshot.value.state)
        assertEquals("Open Settings" to "en-IN", dispatched)

        manager.syncFromTaskState("awaiting_input", "Confirm payment", awaitingApproval = true)
        assertEquals(VoiceSessionState.AWAITING_APPROVAL, manager.snapshot.value.state)
    }

    @Test
    fun duplicateRecordingSessionIsPrevented() {
        val driver = FakeSpeechDriver()
        val manager = VoiceManager(driver = driver)
        manager.setPermissionGranted(true)
        assertTrue(manager.startListening())
        assertFalse(manager.startListening())
        assertEquals(1, driver.startCount)
        assertNotNull(manager.snapshot.value.warningMessage)
    }

    @Test
    fun teluguSelectionAndCommandPreservation() {
        val driver = FakeSpeechDriver()
        var dispatched: Pair<String, String>? = null
        val manager = VoiceManager(
            driver = driver,
            onCommandReady = { text, lang ->
                dispatched = text to lang
                true
            },
        )
        manager.setPermissionGranted(true)
        manager.setLanguage(VoiceLanguage.TELUGU_IN)
        assertTrue(manager.startListening())
        assertEquals("te-IN", driver.lastLanguageTag)

        driver.callbacks?.onFinalResult("యూట్యూబ్ తెరువు")
        assertEquals("యూట్యూబ్ తెరువు" to "te-IN", dispatched)
    }

    @Test
    fun microphonePermissionDenialAndUnavailableRecognizer() {
        val driver = FakeSpeechDriver()
        val manager = VoiceManager(driver = driver, initialLanguage = VoiceLanguage.TELUGU_IN)
        assertFalse(manager.startListening())
        assertEquals(VoiceSessionState.ERROR, manager.snapshot.value.state)
        assertTrue(manager.snapshot.value.errorMessage!!.contains("మైక్రోఫోన్"))

        val unavailable = FakeSpeechDriver(available = false)
        val mgr2 = VoiceManager(driver = unavailable)
        mgr2.setPermissionGranted(true)
        assertFalse(mgr2.startListening())
        assertFalse(mgr2.snapshot.value.recognizerAvailable)
        assertEquals(0, unavailable.startCount)
    }

    @Test
    fun recognitionFailureBackendDisconnectAndCancellation() {
        val driver = FakeSpeechDriver()
        var connected = false
        val manager = VoiceManager(driver = driver, isBackendConnected = { connected })
        manager.setPermissionGranted(true)

        // Recognition failure
        assertTrue(manager.startListening())
        driver.callbacks?.onError(SpeechRecognizer.ERROR_NETWORK, "")
        assertEquals(VoiceSessionState.ERROR, manager.snapshot.value.state)
        assertTrue(manager.snapshot.value.errorMessage!!.contains("Network"))

        // Backend disconnected on final command
        assertTrue(manager.startListening())
        driver.callbacks?.onFinalResult("Open Settings")
        assertEquals(VoiceSessionState.ERROR, manager.snapshot.value.state)
        assertTrue(manager.snapshot.value.errorMessage!!.contains("Backend"))

        // Cancellation
        connected = true
        assertTrue(manager.startListening())
        manager.cancelSession("User cancelled")
        assertEquals(VoiceSessionState.CANCELLED, manager.snapshot.value.state)
        assertEquals(1, driver.cancelCount)
    }

    @Test
    fun killSwitchBlocksVoiceStart() {
        val driver = FakeSpeechDriver()
        var killed = true
        val manager = VoiceManager(driver = driver, isKillSwitchEngaged = { killed })
        manager.setPermissionGranted(true)
        assertFalse(manager.startListening())
        assertEquals(0, driver.startCount)
        assertEquals(VoiceSessionState.ERROR, manager.snapshot.value.state)
    }

    @Test
    fun ttsInitializationFailureFallbackInterruptionAndSanitization() {
        val failingDriver = FakeTtsDriver(initOk = false)
        val failingTts = TextToSpeechManager(failingDriver)
        failingTts.initialize()
        assertEquals(TtsAvailabilityStatus.ERROR, failingTts.state.value.status)
        assertFalse(failingTts.speak("Hello", VoiceLanguage.ENGLISH_IN))

        // Telugu missing -> graceful English fallback with explicit warning
        val fallbackDriver = FakeTtsDriver(initOk = true, availableLanguages = setOf("en-IN", "en-US"))
        val tts = TextToSpeechManager(fallbackDriver, initialRate = 1.2f, initialVolume = 0.8f)
        tts.initialize()
        assertTrue(tts.state.value.englishAvailable)
        assertFalse(tts.state.value.teluguAvailable)
        assertTrue(tts.speak("Settings is open", VoiceLanguage.TELUGU_IN))
        assertEquals(TtsAvailabilityStatus.FALLBACK_ENGLISH, tts.state.value.status)
        assertEquals("en-IN", fallbackDriver.lastLanguageSet)
        assertNotNull(tts.state.value.warningMessage)

        // Interruption & shutdown
        tts.stopSpeaking()
        assertFalse(tts.state.value.isSpeaking)
        assertTrue(fallbackDriver.stopCount >= 2)
        tts.shutdown()
        assertTrue(fallbackDriver.shutdownCalled)

        // Sanitizer never speaks secrets aloud
        val redactedEn = VoiceSpeechSanitizer.sanitizeForSpeech("Your OTP is 482910 and key is AIzaFakeSecretValue999999")
        assertFalse(redactedEn.contains("482910"))
        assertFalse(redactedEn.contains("AIzaFakeSecretValue999999"))
        val redactedTe = VoiceSpeechSanitizer.sanitizeForSpeech("మీ ఓటీపీ 994422")
        assertFalse(redactedTe.contains("994422"))
    }

    @Test
    fun teluguSafetyConfirmationAndPasswordBlockRemainEnforced() {
        val guard = LocalSafetyGuard()
        val payReq = ActionRequestPayload(
            actionId = "act-te-pay",
            action = AndroidActionType.TAP_ELEMENT,
            arguments = buildJsonObject { put("text", "చెల్లింపు") },
        )
        val payDecision = guard.evaluate(payReq)
        assertFalse(payDecision.allowed)
        assertTrue(payDecision.requiresUserConfirmation)

        val otpReq = ActionRequestPayload(
            actionId = "act-te-otp",
            action = AndroidActionType.TYPE_TEXT,
            arguments = buildJsonObject { put("text", "ఓటీపీ 123456") },
        )
        val otpDecision = guard.evaluate(otpReq)
        assertFalse(otpDecision.allowed)
        assertFalse(otpDecision.requiresUserConfirmation)
    }
}
