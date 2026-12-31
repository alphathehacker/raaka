package com.raaka.agent

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import com.raaka.agent.automation.AndroidController
import com.raaka.agent.automation.AppManager
import com.raaka.agent.automation.LiveAccessibilityDriver
import com.raaka.agent.automation.LiveClipboardDriver
import com.raaka.agent.automation.RaakaNotificationListener
import com.raaka.agent.automation.LiveAppDriver
import com.raaka.agent.automation.LiveScreenshotDriver
import com.raaka.agent.automation.RaakaAccessibilityService
import com.raaka.agent.automation.ScreenAwarenessObserver
import com.raaka.agent.capture.MediaProjectionHolder
import com.raaka.agent.data.ConnectionStatus
import com.raaka.agent.data.DeviceCapabilities
import com.raaka.agent.data.HistoryStore
import com.raaka.agent.data.ProviderCredentialStore
import com.raaka.agent.data.SettingsStore
import com.raaka.agent.data.SqliteHistoryStore
import com.raaka.agent.network.ActionDispatcher
import com.raaka.agent.network.BackendWebSocketClient
import com.raaka.agent.network.ProviderApiClient
import com.raaka.agent.safety.LocalSafetyGuard
import com.raaka.agent.voice.LiveSpeechRecognizerDriver
import com.raaka.agent.voice.LiveTextToSpeechDriver
import com.raaka.agent.voice.TextToSpeechManager
import com.raaka.agent.voice.VoiceLanguage
import com.raaka.agent.voice.VoiceManager

/**
 * Application entry point wiring Phase 2 controller, Phase 3 NOCA + Multi-LLM manager,
 * Phase 4 push-to-talk bilingual voice engine, and Phase 5 persistent SQLite task history.
 * Never auto-enables AccessibilityService, MediaProjection, or microphone permissions.
 */
class RaakaApp : Application() {
    lateinit var settingsStore: SettingsStore
        private set
    lateinit var providerStore: ProviderCredentialStore
        private set
    lateinit var providerApiClient: ProviderApiClient
        private set
    lateinit var historyStore: HistoryStore
        private set
    lateinit var safetyGuard: LocalSafetyGuard
        private set
    lateinit var appManager: AppManager
        private set
    lateinit var androidController: AndroidController
        private set
    lateinit var actionDispatcher: ActionDispatcher
        private set
    lateinit var backendClient: BackendWebSocketClient
        private set
    lateinit var screenObserver: ScreenAwarenessObserver
        private set
    lateinit var voiceManager: VoiceManager
        private set
    lateinit var ttsManager: TextToSpeechManager
        private set

    override fun onCreate() {
        super.onCreate()
        settingsStore = SettingsStore(this)
        val initialCfg = settingsStore.load()
        providerStore = ProviderCredentialStore(this)
        providerApiClient = ProviderApiClient(settingsStore)
        historyStore = SqliteHistoryStore(this)
        safetyGuard = LocalSafetyGuard()
        appManager = AppManager(this)
        androidController = AndroidController(
            accessibility = LiveAccessibilityDriver(),
            screenshots = LiveScreenshotDriver(),
            apps = LiveAppDriver(appManager),
            safetyGuard = safetyGuard,
            clipboard = LiveClipboardDriver(this),
        )
        actionDispatcher = ActionDispatcher(
            safetyGuard = safetyGuard,
            controller = androidController,
        )
        backendClient = BackendWebSocketClient(
            settingsStore = settingsStore,
            actionDispatcher = actionDispatcher,
            capabilitiesProvider = ::currentCapabilities,
            onTaskHistoryUpdate = { entry -> historyStore.record(entry) },
            onConnected = {
                settingsStore.saveWasConnected(true)
                screenObserver.resume()
            },
            onDisconnected = {
                settingsStore.saveWasConnected(false)
                screenObserver.stop()
            },
        )
        // Continuous screen awareness: always watch (toggle in Settings,
        // default on), debounced/deduped, tree summary + capped nodes only.
        screenObserver = ScreenAwarenessObserver(
            isEnabled = { settingsStore.load().alwaysSeeScreen },
            isConnected = { backendClient.state.value.status == ConnectionStatus.CONNECTED },
            isKillSwitchEngaged = { safetyGuard.killSwitchEngaged.value },
            observe = { RaakaAccessibilityService.instance?.observeScreen() },
            send = { update -> backendClient.sendScreenStateUpdate(update) },
        )
        RaakaAccessibilityService.screenEventListener = { eventType, eventPackage ->
            screenObserver.onAccessibilityEvent(eventType, eventPackage)
        }
        // Notification awareness: gated by toggle + kill switch; inactive
        // until user grants Notification Access in Android settings.
        RaakaNotificationListener.listener = { payload ->
            val cfg = settingsStore.load()
            if (cfg.notificationAwareness && !safetyGuard.killSwitchEngaged.value) {
                backendClient.sendNotificationUpdate(payload)
            }
        }
        // Auto-connect after reboot/app restart when it was connected before
        // and a token is saved (toggle in Settings, default on).
        if (initialCfg.autoConnect && initialCfg.wasConnected &&
            initialCfg.bearerToken.isNotBlank()
        ) {
            backendClient.connect()
        }
        voiceManager = VoiceManager(
            driver = LiveSpeechRecognizerDriver(this),
            initialLanguage = VoiceLanguage.fromTag(initialCfg.languageTag),
            isKillSwitchEngaged = { safetyGuard.killSwitchEngaged.value },
            isBackendConnected = { backendClient.state.value.status == ConnectionStatus.CONNECTED },
            onCommandReady = { text, langTag ->
                backendClient.startTask(text, language = langTag)
                true
            },
        )
        voiceManager.setPermissionGranted(hasMicrophonePermission())
        ttsManager = TextToSpeechManager(
            driver = LiveTextToSpeechDriver(this),
            initialRate = initialCfg.speechRate,
            initialVolume = initialCfg.speechVolume,
            onStateChanged = { tts ->
                voiceManager.markSpeakingState(
                    isSpeaking = tts.isSpeaking,
                    spokenText = tts.lastSpokenText,
                    ttsStatus = tts.status,
                    englishOk = tts.englishAvailable,
                    teluguOk = tts.teluguAvailable,
                    warning = tts.warningMessage,
                )
            },
        )
        ttsManager.initialize()
    }

    fun hasMicrophonePermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun currentCapabilities(): DeviceCapabilities {
        val notificationsGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return DeviceCapabilities(
            accessibilityEnabled = RaakaAccessibilityService.isRunning(),
            mediaProjectionReady = MediaProjectionHolder.hasActiveSession(),
            microphoneGranted = hasMicrophonePermission(),
            notificationsGranted = notificationsGranted,
        )
    }

    fun engageKillSwitchAndCancel() {
        safetyGuard.engageKillSwitch()
        screenObserver.stop()
        voiceManager.cancelSession("Kill switch engaged — voice stopped.")
        ttsManager.stopSpeaking()
        RaakaAccessibilityService.hideCursor()
        backendClient.cancelAllActiveActions("kill_switch_engaged")
    }

    override fun onTerminate() {
        voiceManager.release()
        ttsManager.shutdown()
        super.onTerminate()
    }
}
