package com.raaka.agent.voice

/**
 * Supported Phase 4 push-to-talk voice languages.
 * Telugu (`te-IN`) availability depends on installed device speech/TTS packs.
 */
enum class VoiceLanguage(val tag: String, val displayLabel: String, val shortLabel: String) {
    ENGLISH_IN("en-IN", "English (India)", "EN-IN"),
    ENGLISH_US("en-US", "English (US)", "EN-US"),
    TELUGU_IN("te-IN", "తెలుగు (Telugu)", "తెలుగు");

    val isTelugu: Boolean get() = this == TELUGU_IN

    companion object {
        fun fromTag(tag: String?): VoiceLanguage = when (tag?.trim()?.lowercase()) {
            "te", "te-in" -> TELUGU_IN
            "en-us" -> ENGLISH_US
            else -> ENGLISH_IN
        }
    }
}

enum class VoiceSessionState {
    IDLE,
    REQUESTING_PERMISSION,
    LISTENING,
    PROCESSING_SPEECH,
    DISPATCHING_TO_AGENT,
    AWAITING_APPROVAL,
    SPEAKING,
    ERROR,
    CANCELLED,
}

enum class TtsAvailabilityStatus {
    INITIALIZING,
    READY,
    FALLBACK_ENGLISH,
    UNAVAILABLE,
    ERROR,
}

/**
 * Extensible trigger boundary for future wake-word activation.
 * Phase 4 uses push-to-talk ONLY — no always-on microphone listening is implemented.
 */
interface VoiceCommandTrigger {
    val triggerName: String
    fun onManualTrigger()
}

interface SpeechRecognitionCallbacks {
    fun onReadyForSpeech()
    fun onBeginningOfSpeech()
    fun onRmsChanged(rmsdB: Float)
    fun onPartialResult(text: String)
    fun onFinalResult(text: String)
    fun onError(errorCode: Int, message: String)
    fun onEndOfSpeech()
}

/** Pure driver contract so VoiceManager is fully unit-testable on JVM. */
interface SpeechRecognizerDriver {
    fun isRecognitionAvailable(): Boolean
    fun startListening(languageTag: String, callbacks: SpeechRecognitionCallbacks)
    fun stopListening()
    fun cancel()
    fun destroy()
}

interface TtsCallbacks {
    fun onStart(utteranceId: String)
    fun onDone(utteranceId: String)
    fun onError(utteranceId: String, message: String)
}

/** Pure driver contract so TextToSpeechManager is fully unit-testable on JVM. */
interface TextToSpeechDriver {
    fun initialize(onReady: (success: Boolean) -> Unit)
    fun isLanguageAvailable(languageTag: String): Boolean
    fun setLanguage(languageTag: String): Boolean
    fun setSpeechRate(rate: Float)
    fun speak(text: String, utteranceId: String, volume: Float, callbacks: TtsCallbacks): Boolean
    fun stop()
    fun shutdown()
}

data class VoiceSnapshot(
    val state: VoiceSessionState = VoiceSessionState.IDLE,
    val language: VoiceLanguage = VoiceLanguage.ENGLISH_IN,
    val partialText: String = "",
    val finalText: String = "",
    val spokenText: String = "",
    val isListening: Boolean = false,
    val isSpeaking: Boolean = false,
    val permissionGranted: Boolean = false,
    val recognizerAvailable: Boolean = true,
    val ttsStatus: TtsAvailabilityStatus = TtsAvailabilityStatus.INITIALIZING,
    val englishTtsAvailable: Boolean = false,
    val teluguTtsAvailable: Boolean = false,
    val speechRate: Float = 1.0f,
    val speechVolume: Float = 1.0f,
    val rmsLevel: Float = 0f,
    val errorMessage: String? = null,
    val warningMessage: String? = null,
)

/**
 * Prevents passwords, OTPs, PINs, CVVs, bearer tokens, and API keys from ever
 * being read aloud through TextToSpeech.
 */
object VoiceSpeechSanitizer {
    private val SECRET_KEY_VALUE = Regex(
        """(?i)\b(password|passcode|otp|one[- ]?time password|pin|cvv|auth(?:entication)? code|verification code|bearer|api[_ ]?key)\b(\s*(?:is|:|=)\s*)[^\s,;]+""",
    )
    private val KNOWN_KEY_PREFIX = Regex(
        """\b(AIza[0-9A-Za-z_\-]{10,}|sk-[0-9A-Za-z_\-]{10,}|nvapi-[0-9A-Za-z_\-]{10,})\b""",
    )
    private val TELUGU_SECRET_VALUE = Regex(
        "(పాస్‌వర్డ్|పాస్వర్డ్|ఓటీపీ|పిన్)(\\s*(?:is|:|=)?\\s*)[0-9A-Za-z@#\\\$_-]+",
    )

    fun sanitizeForSpeech(text: String): String {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return ""
        return cleaned
            .replace(KNOWN_KEY_PREFIX, "redacted credential")
            .replace(SECRET_KEY_VALUE) { match -> "${match.groupValues[1]}${match.groupValues[2]}redacted" }
            .replace(TELUGU_SECRET_VALUE) { match -> "${match.groupValues[1]} సురక్షితంగా దాచబడింది" }
    }
}
