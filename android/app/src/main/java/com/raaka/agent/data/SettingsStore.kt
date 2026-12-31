package com.raaka.agent.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.UUID

data class RaakaConfig(
    val backendUrl: String = "wss://127.0.0.1:8443/ws/device",
    val bearerToken: String = "",
    val languageTag: String = "en-IN",
    val deviceId: String = "",
    val speechRate: Float = 1.0f,
    val speechVolume: Float = 1.0f,
    val muteCompletionVoice: Boolean = false,
    val alwaysSeeScreen: Boolean = true,
    val notificationAwareness: Boolean = true,
    val autoConnect: Boolean = true,
    val wasConnected: Boolean = false,
)

/**
 * Keystore-backed settings store. Auth tokens are never logged or exported.
 */
class SettingsStore(context: Context) {
    private val prefs: SharedPreferences = createEncryptedPrefs(context)

    private fun createEncryptedPrefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    fun load(): RaakaConfig {
        val existingId = prefs.getString(KEY_DEVICE_ID, null)
        val deviceId = if (!existingId.isNullOrBlank()) {
            existingId
        } else {
            val generated = "android-${UUID.randomUUID().toString().take(12)}"
            prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
            generated
        }
        return RaakaConfig(
            backendUrl = prefs.getString(KEY_BACKEND_URL, DEFAULT_BACKEND_URL) ?: DEFAULT_BACKEND_URL,
            bearerToken = prefs.getString(KEY_BEARER_TOKEN, "") ?: "",
            languageTag = prefs.getString(KEY_LANGUAGE, "en-IN") ?: "en-IN",
            deviceId = deviceId,
            speechRate = prefs.getFloat(KEY_SPEECH_RATE, 1.0f).coerceIn(0.5f, 2.0f),
            speechVolume = prefs.getFloat(KEY_SPEECH_VOLUME, 1.0f).coerceIn(0.0f, 1.0f),
            muteCompletionVoice = prefs.getBoolean(KEY_MUTE_COMPLETION_VOICE, false),
            alwaysSeeScreen = prefs.getBoolean(KEY_ALWAYS_SEE_SCREEN, true),
            notificationAwareness = prefs.getBoolean(KEY_NOTIFICATION_AWARENESS, true),
            autoConnect = prefs.getBoolean(KEY_AUTO_CONNECT, true),
            wasConnected = prefs.getBoolean(KEY_WAS_CONNECTED, false),
        )
    }

    fun saveBackend(url: String, token: String) {
        prefs.edit()
            .putString(KEY_BACKEND_URL, url.trim())
            .putString(KEY_BEARER_TOKEN, token.trim())
            .apply()
    }

    fun saveLanguage(languageTag: String) {
        prefs.edit()
            .putString(KEY_LANGUAGE, languageTag)
            .apply()
    }

    fun saveSpeechSettings(rate: Float, volume: Float) {
        prefs.edit()
            .putFloat(KEY_SPEECH_RATE, rate.coerceIn(0.5f, 2.0f))
            .putFloat(KEY_SPEECH_VOLUME, volume.coerceIn(0.0f, 1.0f))
            .apply()
    }

    fun saveAlwaysSeeScreen(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ALWAYS_SEE_SCREEN, enabled).apply()
    }

    fun saveNotificationAwareness(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NOTIFICATION_AWARENESS, enabled).apply()
    }

    fun saveAutoConnect(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_CONNECT, enabled).apply()
    }

    fun saveWasConnected(connected: Boolean) {
        prefs.edit().putBoolean(KEY_WAS_CONNECTED, connected).apply()
    }

    fun saveMuteCompletionVoice(muted: Boolean) {
        prefs.edit().putBoolean(KEY_MUTE_COMPLETION_VOICE, muted).apply()
    }

    companion object {
        private const val PREFS_FILE = "raaka_secure_settings"
        private const val KEY_BACKEND_URL = "backend_url"
        private const val KEY_BEARER_TOKEN = "bearer_token"
        private const val KEY_LANGUAGE = "language_tag"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_SPEECH_RATE = "speech_rate"
        private const val KEY_SPEECH_VOLUME = "speech_volume"
        private const val KEY_MUTE_COMPLETION_VOICE = "mute_completion_voice"
        private const val KEY_ALWAYS_SEE_SCREEN = "always_see_screen"
        private const val KEY_NOTIFICATION_AWARENESS = "notification_awareness"
        private const val KEY_AUTO_CONNECT = "auto_connect"
        private const val KEY_WAS_CONNECTED = "was_connected"
        private const val DEFAULT_BACKEND_URL = "wss://127.0.0.1:8443/ws/device"
    }
}
