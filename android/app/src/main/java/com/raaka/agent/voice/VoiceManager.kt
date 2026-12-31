package com.raaka.agent.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Push-to-talk SpeechRecognizer manager for English (`en-IN`, `en-US`) and Telugu (`te-IN`).
 *
 * Security & privacy invariants:
 * - Never auto-starts or runs always-on / wake-word listening.
 * - Never saves or retains audio recordings.
 * - Prevents duplicate concurrent recognition sessions.
 * - Requires explicit `RECORD_AUDIO` permission granted by the user.
 */
class VoiceManager(
    private val driver: SpeechRecognizerDriver,
    initialLanguage: VoiceLanguage = VoiceLanguage.ENGLISH_IN,
    private val isKillSwitchEngaged: () -> Boolean = { false },
    private val isBackendConnected: () -> Boolean = { true },
    private val onCommandReady: (text: String, languageTag: String) -> Boolean = { _, _ -> true },
) : VoiceCommandTrigger {

    override val triggerName: String = "push_to_talk"

    private val sessionActive = AtomicBoolean(false)
    private val _snapshot = MutableStateFlow(
        VoiceSnapshot(
            language = initialLanguage,
            recognizerAvailable = driver.isRecognitionAvailable(),
        ),
    )
    val snapshot: StateFlow<VoiceSnapshot> = _snapshot.asStateFlow()

    override fun onManualTrigger() {
        val current = _snapshot.value
        if (current.isListening || sessionActive.get()) {
            stopListening()
        } else {
            startListening()
        }
    }

    fun setLanguage(language: VoiceLanguage) {
        _snapshot.value = _snapshot.value.copy(
            language = language,
            errorMessage = null,
            warningMessage = null,
        )
    }

    fun setLanguageTag(tag: String) = setLanguage(VoiceLanguage.fromTag(tag))

    fun setPermissionGranted(granted: Boolean) {
        _snapshot.value = _snapshot.value.copy(
            permissionGranted = granted,
            errorMessage = if (granted && _snapshot.value.state == VoiceSessionState.REQUESTING_PERMISSION) {
                null
            } else {
                _snapshot.value.errorMessage
            },
        )
    }

    fun onPermissionDenied() {
        sessionActive.set(false)
        _snapshot.value = _snapshot.value.copy(
            state = VoiceSessionState.ERROR,
            permissionGranted = false,
            isListening = false,
            rmsLevel = 0f,
            errorMessage = if (_snapshot.value.language.isTelugu) {
                "మైక్రోఫోన్ అనుమతి నిరాకరించబడింది. వాయిస్ కమాండ్‌ల కోసం మైక్రోఫోన్ అనుమతి ఇవ్వండి."
            } else {
                "Microphone permission denied. Grant Microphone access to use push-to-talk voice commands."
            },
        )
    }

    fun markRequestingPermission() {
        _snapshot.value = _snapshot.value.copy(
            state = VoiceSessionState.REQUESTING_PERMISSION,
            errorMessage = null,
            warningMessage = null,
        )
    }

    fun startListening(): Boolean {
        val current = _snapshot.value
        if (isKillSwitchEngaged()) {
            _snapshot.value = current.copy(
                state = VoiceSessionState.ERROR,
                isListening = false,
                errorMessage = if (current.language.isTelugu) {
                    "కిల్ స్విచ్ ఆన్‌లో ఉంది. మొదట ఆటోమేషన్‌ను రీసెట్ చేయండి."
                } else {
                    "Kill switch is engaged. Reset it before starting a voice command."
                },
            )
            return false
        }

        if (!current.permissionGranted) {
            onPermissionDenied()
            return false
        }

        if (!driver.isRecognitionAvailable()) {
            _snapshot.value = current.copy(
                state = VoiceSessionState.ERROR,
                recognizerAvailable = false,
                isListening = false,
                errorMessage = if (current.language.isTelugu) {
                    "ఈ పరికరంలో స్పీచ్ రికగ్నిషన్ సేవ అందుబాటులో లేదు."
                } else {
                    "Speech recognition service is unavailable on this device."
                },
            )
            return false
        }

        // Prevent duplicate recognition sessions.
        if (!sessionActive.compareAndSet(false, true)) {
            _snapshot.value = current.copy(
                warningMessage = "A voice recognition session is already active.",
            )
            return false
        }

        _snapshot.value = current.copy(
            state = VoiceSessionState.LISTENING,
            partialText = "",
            finalText = "",
            isListening = true,
            recognizerAvailable = true,
            rmsLevel = 0f,
            errorMessage = null,
            warningMessage = null,
        )

        driver.startListening(
            languageTag = current.language.tag,
            callbacks = object : SpeechRecognitionCallbacks {
                override fun onReadyForSpeech() {
                    _snapshot.value = _snapshot.value.copy(
                        state = VoiceSessionState.LISTENING,
                        isListening = true,
                        errorMessage = null,
                    )
                }

                override fun onBeginningOfSpeech() {
                    _snapshot.value = _snapshot.value.copy(
                        state = VoiceSessionState.LISTENING,
                        isListening = true,
                    )
                }

                override fun onRmsChanged(rmsdB: Float) {
                    _snapshot.value = _snapshot.value.copy(rmsLevel = rmsdB.coerceIn(0f, 12f))
                }

                override fun onPartialResult(text: String) {
                    if (sessionActive.get() && text.isNotBlank()) {
                        _snapshot.value = _snapshot.value.copy(
                            partialText = text.trim(),
                            state = VoiceSessionState.LISTENING,
                        )
                    }
                }

                override fun onEndOfSpeech() {
                    if (sessionActive.get()) {
                        _snapshot.value = _snapshot.value.copy(
                            state = VoiceSessionState.PROCESSING_SPEECH,
                            isListening = false,
                            rmsLevel = 0f,
                        )
                    }
                }

                override fun onFinalResult(text: String) {
                    if (!sessionActive.compareAndSet(true, false)) return
                    val recognized = text.trim()
                    if (recognized.isEmpty()) {
                        _snapshot.value = _snapshot.value.copy(
                            state = VoiceSessionState.ERROR,
                            isListening = false,
                            rmsLevel = 0f,
                            errorMessage = if (_snapshot.value.language.isTelugu) {
                                "మాట స్పష్టంగా వినిపించలేదు. దయచేసి మళ్ళీ ప్రయత్నించండి."
                            } else {
                                "Could not recognize any speech. Please try again."
                            },
                        )
                        return
                    }
                    handleFinalCommand(recognized)
                }

                override fun onError(errorCode: Int, message: String) {
                    if (!sessionActive.compareAndSet(true, false)) return
                    _snapshot.value = _snapshot.value.copy(
                        state = VoiceSessionState.ERROR,
                        isListening = false,
                        rmsLevel = 0f,
                        errorMessage = localizedRecognitionError(errorCode, message, _snapshot.value.language),
                    )
                }
            },
        )
        return true
    }

    private fun handleFinalCommand(recognized: String) {
        val lang = _snapshot.value.language
        if (isKillSwitchEngaged()) {
            _snapshot.value = _snapshot.value.copy(
                state = VoiceSessionState.CANCELLED,
                finalText = recognized,
                partialText = "",
                isListening = false,
                rmsLevel = 0f,
                errorMessage = "Kill switch engaged — command was not sent.",
            )
            return
        }
        if (!isBackendConnected()) {
            _snapshot.value = _snapshot.value.copy(
                state = VoiceSessionState.ERROR,
                finalText = recognized,
                partialText = "",
                isListening = false,
                rmsLevel = 0f,
                errorMessage = if (lang.isTelugu) {
                    "బ్యాకెండ్ కనెక్ట్ కాలేదు. దయచేసి ముందుగా కనెక్ట్ చేయండి."
                } else {
                    "Backend is not connected. Connect to Raaka backend to run this voice command."
                },
            )
            return
        }

        _snapshot.value = _snapshot.value.copy(
            state = VoiceSessionState.DISPATCHING_TO_AGENT,
            finalText = recognized,
            partialText = "",
            isListening = false,
            rmsLevel = 0f,
            errorMessage = null,
        )
        val dispatched = onCommandReady(recognized, lang.tag)
        if (!dispatched) {
            _snapshot.value = _snapshot.value.copy(
                state = VoiceSessionState.ERROR,
                errorMessage = "Failed to send command to the backend agent.",
            )
        }
    }

    fun stopListening() {
        if (!sessionActive.get()) return
        _snapshot.value = _snapshot.value.copy(
            state = VoiceSessionState.PROCESSING_SPEECH,
            isListening = false,
            rmsLevel = 0f,
        )
        driver.stopListening()
    }

    fun cancelSession(reason: String? = null) {
        val wasActive = sessionActive.getAndSet(false)
        if (wasActive) {
            driver.cancel()
        }
        _snapshot.value = _snapshot.value.copy(
            state = VoiceSessionState.CANCELLED,
            isListening = false,
            rmsLevel = 0f,
            partialText = "",
            warningMessage = reason,
            errorMessage = null,
        )
    }

    fun syncFromTaskState(taskStatus: String, summary: String, awaitingApproval: Boolean) {
        if (sessionActive.get()) return
        val next = when {
            awaitingApproval -> VoiceSessionState.AWAITING_APPROVAL
            taskStatus in setOf("planning", "running") -> VoiceSessionState.DISPATCHING_TO_AGENT
            taskStatus in setOf("failed", "error") -> VoiceSessionState.ERROR
            taskStatus == "stopped" -> VoiceSessionState.CANCELLED
            else -> if (_snapshot.value.isSpeaking) VoiceSessionState.SPEAKING else VoiceSessionState.IDLE
        }
        _snapshot.value = _snapshot.value.copy(
            state = next,
            errorMessage = if (taskStatus == "failed") summary.ifBlank { "Task failed." } else _snapshot.value.errorMessage,
        )
    }

    fun markSpeakingState(isSpeaking: Boolean, spokenText: String, ttsStatus: TtsAvailabilityStatus, englishOk: Boolean, teluguOk: Boolean, warning: String?) {
        val current = _snapshot.value
        val nextState = when {
            isSpeaking -> VoiceSessionState.SPEAKING
            current.state == VoiceSessionState.SPEAKING -> VoiceSessionState.IDLE
            else -> current.state
        }
        _snapshot.value = current.copy(
            state = nextState,
            isSpeaking = isSpeaking,
            spokenText = spokenText,
            ttsStatus = ttsStatus,
            englishTtsAvailable = englishOk,
            teluguTtsAvailable = teluguOk,
            warningMessage = warning ?: current.warningMessage,
        )
    }

    fun release() {
        sessionActive.set(false)
        driver.destroy()
    }

    companion object {
        fun localizedRecognitionError(code: Int, fallback: String, lang: VoiceLanguage): String =
            if (lang.isTelugu) {
                when (code) {
                    SpeechRecognizer.ERROR_NO_MATCH -> "మాట గుర్తించబడలేదు. దయచేసి మళ్ళీ చెప్పండి."
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "మాట వినిపించలేదు. మైక్ నొక్కి మళ్ళీ ప్రయత్నించండి."
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        "నెట్‌వర్క్ లోపం. ఇంటర్నెట్ కనెక్షన్‌ను తనిఖీ చేయండి."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        "మైక్రోఫోన్ అనుమతి లేదు."
                    SpeechRecognizer.ERROR_AUDIO -> "ఆడియో రికార్డింగ్ లోపం జరిగింది."
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "వాయిస్ రికగ్నిషన్ బిజీగా ఉంది. కాసేపటి తర్వాత ప్రయత్నించండి."
                    SpeechRecognizer.ERROR_SERVER -> "స్పీచ్ సర్వర్ అందుబాటులో లేదు."
                    else -> fallback.ifBlank { "వాయిస్ గుర్తింపులో లోపం జరిగింది (కోడ్ $code)." }
                }
            } else {
                when (code) {
                    SpeechRecognizer.ERROR_NO_MATCH -> "No matching speech detected. Please try again."
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard. Tap the microphone and try again."
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        "Network error during speech recognition. Check connectivity."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        "Microphone permission is required for speech recognition."
                    SpeechRecognizer.ERROR_AUDIO -> "Audio capture error. Check microphone availability."
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy. Wait a moment and retry."
                    SpeechRecognizer.ERROR_SERVER -> "Speech recognition server returned an error."
                    else -> fallback.ifBlank { "Speech recognition error (code $code)." }
                }
            }
    }
}

/**
 * Android framework-backed [SpeechRecognizerDriver].
 * Always dispatches SpeechRecognizer calls onto the main Looper thread.
 */
class LiveSpeechRecognizerDriver(private val context: Context) : SpeechRecognizerDriver {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    override fun isRecognitionAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    override fun startListening(languageTag: String, callbacks: SpeechRecognitionCallbacks) {
        mainHandler.post {
            runCatching {
                if (recognizer == null) {
                    recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
                }
                recognizer?.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = callbacks.onReadyForSpeech()
                    override fun onBeginningOfSpeech() = callbacks.onBeginningOfSpeech()
                    override fun onRmsChanged(rmsdB: Float) = callbacks.onRmsChanged(rmsdB)
                    override fun onBufferReceived(buffer: ByteArray?) = Unit // Never retain audio buffers.
                    override fun onEndOfSpeech() = callbacks.onEndOfSpeech()
                    override fun onError(error: Int) = callbacks.onError(error, "")
                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        callbacks.onFinalResult(matches?.firstOrNull().orEmpty())
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull().orEmpty()
                        if (text.isNotBlank()) callbacks.onPartialResult(text)
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }
                recognizer?.startListening(intent)
            }.onFailure { err ->
                callbacks.onError(SpeechRecognizer.ERROR_CLIENT, err.message ?: "Could not start speech recognizer.")
            }
        }
    }

    override fun stopListening() {
        mainHandler.post { runCatching { recognizer?.stopListening() } }
    }

    override fun cancel() {
        mainHandler.post { runCatching { recognizer?.cancel() } }
    }

    override fun destroy() {
        mainHandler.post {
            runCatching {
                recognizer?.cancel()
                recognizer?.destroy()
            }
            recognizer = null
        }
    }
}
