package com.raaka.agent

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.raaka.agent.automation.RaakaAccessibilityService
import com.raaka.agent.capture.MediaProjectionHolder
import com.raaka.agent.capture.ScreenCaptureService
import com.raaka.agent.ui.AiProvidersScreen
import com.raaka.agent.ui.ApprovalDialog
import com.raaka.agent.ui.MainScreen
import com.raaka.agent.ui.PermissionsScreen
import com.raaka.agent.ui.RaakaTheme
import com.raaka.agent.ui.SettingsScreen
import com.raaka.agent.ui.TaskHistoryScreen
import com.raaka.agent.voice.CompletionVoicePolicy
import com.raaka.agent.voice.VoiceLanguage

private enum class RaakaDestination { HOME, SETTINGS, AI_PROVIDERS, PERMISSIONS, HISTORY }

class MainActivity : ComponentActivity() {

    private val notificationsGrantedState = mutableStateOf(false)
    private val microphoneGrantedState = mutableStateOf(false)
    private var startListeningAfterPermission = false

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            MediaProjectionHolder.storeConsent(result.resultCode, result.data)
            ScreenCaptureService.start(this)
        } else {
            MediaProjectionHolder.markDenied("Screen capture permission denied or cancelled by user.")
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notificationsGrantedState.value = granted
    }

    private val microphonePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val app = application as RaakaApp
        microphoneGrantedState.value = granted
        app.voiceManager.setPermissionGranted(granted)
        if (granted && startListeningAfterPermission) {
            startListeningAfterPermission = false
            app.voiceManager.startListening()
        } else if (!granted) {
            startListeningAfterPermission = false
            app.voiceManager.onPermissionDenied()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as RaakaApp
        refreshPermissions()

        setContent {
            RaakaTheme {
                Surface {
                    var destination by remember { mutableStateOf(RaakaDestination.HOME) }
                    val connectionState by app.backendClient.state.collectAsState()
                    val voiceState by app.voiceManager.snapshot.collectAsState()
                    val historyEntries by app.historyStore.entries.collectAsState()
                    val killSwitchEngaged by app.safetyGuard.killSwitchEngaged.collectAsState()
                    val accessibilityEnabled by RaakaAccessibilityService.serviceConnected.collectAsState()
                    val captureState by MediaProjectionHolder.state.collectAsState()
                    val notificationsGranted by notificationsGrantedState
                    val microphoneGranted by microphoneGrantedState
                    var lastSpokenTaskKey by remember { mutableStateOf<String?>(null) }
                    var muteCompletionVoice by remember {
                        mutableStateOf(app.settingsStore.load().muteCompletionVoice)
                    }
                    var alwaysSeeScreen by remember {
                        mutableStateOf(app.settingsStore.load().alwaysSeeScreen)
                    }
                    var notificationAwareness by remember {
                        mutableStateOf(app.settingsStore.load().notificationAwareness)
                    }
                    var autoConnect by remember {
                        mutableStateOf(app.settingsStore.load().autoConnect)
                    }

                    // Mirror backend task lifecycle to voice UI & speak final/approval notices safely.
                    LaunchedEffect(
                        connectionState.task.taskId,
                        connectionState.task.status,
                        connectionState.task.pendingApproval?.requestId,
                        connectionState.task.conclusion,
                    ) {
                        val task = connectionState.task
                        val awaiting = task.pendingApproval != null
                        app.voiceManager.syncFromTaskState(task.status, task.summary, awaiting)
                        val lang = voiceState.language

                        if (awaiting && CompletionVoicePolicy.shouldSpeakApproval(muteCompletionVoice)) {
                            val key = "approval:${task.pendingApproval?.requestId}"
                            if (lastSpokenTaskKey != key) {
                                lastSpokenTaskKey = key
                                val msg = if (lang.isTelugu) {
                                    "కొనసాగించడానికి మీ ఫోన్‌లో అనుమతి అవసరం."
                                } else {
                                    "Confirmation required on your phone before continuing."
                                }
                                app.ttsManager.speak(msg, lang)
                            }
                        } else if (task.status in CompletionVoicePolicy.COMPLETION_STATUSES) {
                            val text = task.conclusion?.takeIf { it.isNotBlank() } ?: task.summary
                            val key = "result:${task.taskId}:${task.status}"
                            if (text.isNotBlank() && lastSpokenTaskKey != key) {
                                // Consume the key even when muted, so unmuting
                                // later does not replay an old announcement.
                                lastSpokenTaskKey = key
                                if (CompletionVoicePolicy.shouldSpeakCompletion(muteCompletionVoice, task.status)) {
                                    app.ttsManager.speak(text, lang)
                                }
                            }
                        }
                    }

                    // Render explicit local approval dialog whenever backend requests approval.
                    connectionState.task.pendingApproval?.let { approval ->
                        ApprovalDialog(
                            approval = approval,
                            onApprove = {
                                val actionId = approval.details["action_id"]?.toString()?.trim('"')
                                if (!actionId.isNullOrBlank()) {
                                    app.safetyGuard.grantLocalApproval(actionId)
                                }
                                app.backendClient.sendApprovalResponse(approval.requestId, approve = true)
                            },
                            onDeny = {
                                app.backendClient.sendApprovalResponse(approval.requestId, approve = false)
                            },
                        )
                    }

                    when (destination) {
                        RaakaDestination.HOME -> MainScreen(
                            connectionState = connectionState,
                            voiceState = voiceState,
                            recentHistory = historyEntries,
                            killSwitchEngaged = killSwitchEngaged,
                            accessibilityEnabled = accessibilityEnabled,
                            screenCaptureActive = captureState.sessionActive,
                            onSelectLanguage = { lang ->
                                app.settingsStore.saveLanguage(lang.tag)
                                app.voiceManager.setLanguage(lang)
                            },
                            onMicPressed = {
                                if (voiceState.isListening) {
                                    app.voiceManager.stopListening()
                                } else if (app.hasMicrophonePermission()) {
                                    microphoneGrantedState.value = true
                                    app.voiceManager.setPermissionGranted(true)
                                    app.ttsManager.stopSpeaking()
                                    app.voiceManager.startListening()
                                } else {
                                    startListeningAfterPermission = true
                                    app.voiceManager.markRequestingPermission()
                                    microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            },
                            onCancelVoice = {
                                app.voiceManager.cancelSession("Voice command cancelled.")
                                app.ttsManager.stopSpeaking()
                                app.backendClient.sendCancel(connectionState.task.taskId, "voice_cancelled")
                            },
                            onStopSpeaking = { app.ttsManager.stopSpeaking() },
                            onConnect = { app.backendClient.connect() },
                            onDisconnect = { app.backendClient.disconnect() },
                            onStartTask = { command -> app.backendClient.startTask(command, voiceState.language.tag) },
                            onStopTask = {
                                app.ttsManager.stopSpeaking()
                                app.backendClient.sendCancel(connectionState.task.taskId, "user_stopped_task")
                            },
                            onToggleKillSwitch = {
                                if (killSwitchEngaged) {
                                    app.safetyGuard.resetKillSwitch()
                                    app.screenObserver.resume()
                                } else app.engageKillSwitchAndCancel()
                            },
                            onOpenSettings = { destination = RaakaDestination.SETTINGS },
                            onOpenPermissions = { destination = RaakaDestination.PERMISSIONS },
                            onOpenHistory = { destination = RaakaDestination.HISTORY },
                        )

                        RaakaDestination.HISTORY -> TaskHistoryScreen(
                            entries = historyEntries,
                            onClearHistory = { app.historyStore.clear() },
                            onBack = { destination = RaakaDestination.HOME },
                        )

                        RaakaDestination.SETTINGS -> {
                            val active = app.providerStore.activeProvider()
                            val summary = if (active != null) {
                                "Active: ${active.displayName} (${active.model}) • ${active.status.uppercase()}"
                            } else {
                                "No active AI provider selected."
                            }
                            SettingsScreen(
                                currentConfig = app.settingsStore.load(),
                                muteCompletionVoice = muteCompletionVoice,
                                onMuteCompletionVoiceChange = { muted ->
                                    muteCompletionVoice = muted
                                    app.settingsStore.saveMuteCompletionVoice(muted)
                                    if (muted) app.ttsManager.stopSpeaking()
                                },
                                alwaysSeeScreen = alwaysSeeScreen,
                                onAlwaysSeeScreenChange = { enabled ->
                                    alwaysSeeScreen = enabled
                                    app.settingsStore.saveAlwaysSeeScreen(enabled)
                                    if (enabled) app.screenObserver.resume()
                                    else app.screenObserver.stop()
                                },
                                notificationAwareness = notificationAwareness,
                                onNotificationAwarenessChange = { enabled ->
                                    notificationAwareness = enabled
                                    app.settingsStore.saveNotificationAwareness(enabled)
                                },
                                autoConnect = autoConnect,
                                onAutoConnectChange = { enabled ->
                                    autoConnect = enabled
                                    app.settingsStore.saveAutoConnect(enabled)
                                },
                                activeProviderSummary = summary,
                                onOpenAiProviders = { destination = RaakaDestination.AI_PROVIDERS },
                                onSave = { url, token, language, rate, volume ->
                                    app.settingsStore.saveBackend(url, token)
                                    app.settingsStore.saveLanguage(language)
                                    app.settingsStore.saveSpeechSettings(rate, volume)
                                    app.voiceManager.setLanguage(VoiceLanguage.fromTag(language))
                                    app.ttsManager.setSpeechRate(rate)
                                    app.ttsManager.setSpeechVolume(volume)
                                },
                                onBack = { destination = RaakaDestination.HOME },
                            )
                        }

                        RaakaDestination.AI_PROVIDERS -> AiProvidersScreen(
                            credentialStore = app.providerStore,
                            apiClient = app.providerApiClient,
                            onBack = { destination = RaakaDestination.SETTINGS },
                        )

                        RaakaDestination.PERMISSIONS -> PermissionsScreen(
                            accessibilityEnabled = accessibilityEnabled,
                            captureState = captureState,
                            notificationsGranted = notificationsGranted,
                            notificationAccessGranted =
                                androidx.core.app.NotificationManagerCompat
                                    .getEnabledListenerPackages(this@MainActivity)
                                    .contains(packageName),
                            onOpenNotificationAccessSettings = {
                                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                            },
                            microphoneGranted = microphoneGranted,
                            onOpenAccessibilitySettings = {
                                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            },
                            onRequestScreenCapture = {
                                val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                                screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
                            },
                            onStopScreenCapture = {
                                ScreenCaptureService.stop(this)
                            },
                            onRequestNotifications = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            },
                            onRequestMicrophone = {
                                startListeningAfterPermission = false
                                microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            },
                            onBack = { destination = RaakaDestination.HOME },
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
    }

    private fun refreshPermissions() {
        val app = application as RaakaApp
        notificationsGrantedState.value = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val mic = app.hasMicrophonePermission()
        microphoneGrantedState.value = mic
        app.voiceManager.setPermissionGranted(mic)
    }
}
