package com.raaka.agent.voice

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

data class TtsState(
    val status: TtsAvailabilityStatus = TtsAvailabilityStatus.INITIALIZING,
    val isSpeaking: Boolean = false,
    val lastSpokenText: String = "",
    val englishAvailable: Boolean = false,
    val teluguAvailable: Boolean = false,
    val speechRate: Float = 1.0f,
    val speechVolume: Float = 1.0f,
    val warningMessage: String? = null,
    val errorMessage: String? = null,
)

/**
 * TextToSpeech manager supporting English and Telugu voices when installed on device.
 *
 * Honesty & safety invariants:
 * - Reports real on-device English/Telugu availability; never fakes Telugu TTS.
 * - Falls back gracefully to English TTS (with explicit warning) when Telugu voice data is missing.
 * - Sanitizes every utterance via [VoiceSpeechSanitizer] before speaking.
 * - Supports immediate interruption (`stopSpeaking()`) and clean resource release (`shutdown()`).
 */
class TextToSpeechManager(
    private val driver: TextToSpeechDriver,
    initialRate: Float = 1.0f,
    initialVolume: Float = 1.0f,
    private val onStateChanged: (TtsState) -> Unit = {},
) {
    private val _state = MutableStateFlow(
        TtsState(
            speechRate = initialRate.coerceIn(0.5f, 2.0f),
            speechVolume = initialVolume.coerceIn(0.0f, 1.0f),
        ),
    )
    val state: StateFlow<TtsState> = _state.asStateFlow()

    @Volatile
    private var initialized = false

    fun initialize() {
        driver.initialize { success ->
            if (!success) {
                initialized = false
                updateState(
                    _state.value.copy(
                        status = TtsAvailabilityStatus.ERROR,
                        englishAvailable = false,
                        teluguAvailable = false,
                        errorMessage = "Text-to-Speech engine failed to initialize.",
                    ),
                )
                return@initialize
            }
            initialized = true
            driver.setSpeechRate(_state.value.speechRate)
            val enOk = driver.isLanguageAvailable("en-IN") || driver.isLanguageAvailable("en-US")
            val teOk = driver.isLanguageAvailable("te-IN")
            val status = when {
                enOk || teOk -> TtsAvailabilityStatus.READY
                else -> TtsAvailabilityStatus.UNAVAILABLE
            }
            val warning = when {
                !teOk && enOk -> "Telugu TTS voice data is not installed; English fallback will be used."
                !enOk && !teOk -> "No English or Telugu TTS voice data is installed; responses stay text-only."
                else -> null
            }
            updateState(
                _state.value.copy(
                    status = status,
                    englishAvailable = enOk,
                    teluguAvailable = teOk,
                    warningMessage = warning,
                    errorMessage = null,
                ),
            )
        }
    }

    fun setSpeechRate(rate: Float) {
        val clamped = rate.coerceIn(0.5f, 2.0f)
        if (initialized) driver.setSpeechRate(clamped)
        updateState(_state.value.copy(speechRate = clamped))
    }

    fun setSpeechVolume(volume: Float) {
        val clamped = volume.coerceIn(0.0f, 1.0f)
        updateState(_state.value.copy(speechVolume = clamped))
    }

    fun speak(rawText: String, language: VoiceLanguage): Boolean {
        val safeText = VoiceSpeechSanitizer.sanitizeForSpeech(rawText)
        if (safeText.isEmpty()) return false

        if (!initialized || _state.value.status in setOf(TtsAvailabilityStatus.UNAVAILABLE, TtsAvailabilityStatus.ERROR)) {
            updateState(
                _state.value.copy(
                    isSpeaking = false,
                    lastSpokenText = safeText,
                    warningMessage = "Speech output unavailable; showing response as text only.",
                ),
            )
            return false
        }

        // Stop any previous speech immediately before starting the new utterance.
        driver.stop()

        val warning: String?
        val status: TtsAvailabilityStatus
        val chosenTag: String = when {
            language.isTelugu && _state.value.teluguAvailable -> {
                warning = null
                status = TtsAvailabilityStatus.READY
                "te-IN"
            }
            language.isTelugu && _state.value.englishAvailable -> {
                warning = "Telugu TTS voice data is unavailable on this device. Falling back to English voice."
                status = TtsAvailabilityStatus.FALLBACK_ENGLISH
                if (driver.isLanguageAvailable("en-IN")) "en-IN" else "en-US"
            }
            _state.value.englishAvailable -> {
                warning = null
                status = TtsAvailabilityStatus.READY
                if (language == VoiceLanguage.ENGLISH_US && driver.isLanguageAvailable("en-US")) "en-US" else "en-IN"
            }
            else -> {
                updateState(
                    _state.value.copy(
                        status = TtsAvailabilityStatus.UNAVAILABLE,
                        isSpeaking = false,
                        lastSpokenText = safeText,
                        warningMessage = "No supported TTS voice available for ${language.displayLabel}.",
                    ),
                )
                return false
            }
        }

        val langApplied = driver.setLanguage(chosenTag)
        if (!langApplied && !driver.setLanguage("en-US")) {
            updateState(
                _state.value.copy(
                    status = TtsAvailabilityStatus.UNAVAILABLE,
                    isSpeaking = false,
                    lastSpokenText = safeText,
                    warningMessage = "Could not select TTS voice for $chosenTag.",
                ),
            )
            return false
        }

        val utteranceId = "raaka-${UUID.randomUUID().toString().take(8)}"
        updateState(
            _state.value.copy(
                status = status,
                isSpeaking = true,
                lastSpokenText = safeText,
                warningMessage = warning,
                errorMessage = null,
            ),
        )
        val started = driver.speak(
            text = safeText,
            utteranceId = utteranceId,
            volume = _state.value.speechVolume,
            callbacks = object : TtsCallbacks {
                override fun onStart(utteranceId: String) {
                    updateState(_state.value.copy(isSpeaking = true))
                }

                override fun onDone(utteranceId: String) {
                    updateState(_state.value.copy(isSpeaking = false))
                }

                override fun onError(utteranceId: String, message: String) {
                    updateState(
                        _state.value.copy(
                            isSpeaking = false,
                            errorMessage = message.ifBlank { "Speech playback error." },
                        ),
                    )
                }
            },
        )
        if (!started) {
            updateState(
                _state.value.copy(
                    isSpeaking = false,
                    errorMessage = "TTS engine rejected the speech request.",
                ),
            )
        }
        return started
    }

    fun stopSpeaking() {
        driver.stop()
        updateState(_state.value.copy(isSpeaking = false))
    }

    fun shutdown() {
        initialized = false
        driver.stop()
        driver.shutdown()
        updateState(_state.value.copy(isSpeaking = false))
    }

    private fun updateState(next: TtsState) {
        _state.value = next
        onStateChanged(next)
    }
}

/** Android framework-backed [TextToSpeechDriver]. */
class LiveTextToSpeechDriver(private val context: Context) : TextToSpeechDriver {
    private var tts: TextToSpeech? = null
    private var activeCallbacks: TtsCallbacks? = null

    override fun initialize(onReady: (success: Boolean) -> Unit) {
        runCatching {
            tts = TextToSpeech(context.applicationContext) { status ->
                val ok = status == TextToSpeech.SUCCESS
                if (ok) {
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            activeCallbacks?.onStart(utteranceId.orEmpty())
                        }

                        override fun onDone(utteranceId: String?) {
                            activeCallbacks?.onDone(utteranceId.orEmpty())
                        }

                        @Deprecated("Deprecated in Android API")
                        override fun onError(utteranceId: String?) {
                            activeCallbacks?.onError(utteranceId.orEmpty(), "TTS playback error.")
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            activeCallbacks?.onError(utteranceId.orEmpty(), "TTS playback error (code $errorCode).")
                        }
                    })
                }
                onReady(ok)
            }
        }.onFailure {
            onReady(false)
        }
    }

    private fun toLocale(languageTag: String): Locale {
        val parts = languageTag.split("-")
        return if (parts.size >= 2) Locale(parts[0], parts[1]) else Locale(languageTag)
    }

    override fun isLanguageAvailable(languageTag: String): Boolean {
        val engine = tts ?: return false
        val code = engine.isLanguageAvailable(toLocale(languageTag))
        return code >= TextToSpeech.LANG_AVAILABLE
    }

    override fun setLanguage(languageTag: String): Boolean {
        val engine = tts ?: return false
        val code = engine.setLanguage(toLocale(languageTag))
        return code >= TextToSpeech.LANG_AVAILABLE
    }

    override fun setSpeechRate(rate: Float) {
        tts?.setSpeechRate(rate.coerceIn(0.5f, 2.0f))
    }

    override fun speak(text: String, utteranceId: String, volume: Float, callbacks: TtsCallbacks): Boolean {
        val engine = tts ?: return false
        activeCallbacks = callbacks
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0.0f, 1.0f))
        }
        return engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId) == TextToSpeech.SUCCESS
    }

    override fun stop() {
        runCatching { tts?.stop() }
    }

    override fun shutdown() {
        activeCallbacks = null
        runCatching { tts?.shutdown() }
        tts = null
    }
}
