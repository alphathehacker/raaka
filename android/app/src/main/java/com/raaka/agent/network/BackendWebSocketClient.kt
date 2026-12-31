package com.raaka.agent.network

import android.os.Build
import com.raaka.agent.BuildConfig
import com.raaka.agent.automation.RaakaAccessibilityService
import com.raaka.agent.data.ActionRequestPayload
import com.raaka.agent.data.ConnectionStatus
import com.raaka.agent.data.DeviceCapabilities
import com.raaka.agent.data.DeviceRegisterPayload
import com.raaka.agent.data.DeviceRegisteredPayload
import com.raaka.agent.data.HeartbeatPayload
import com.raaka.agent.data.MessageType
import com.raaka.agent.data.ProtocolEnvelope
import com.raaka.agent.data.RaakaJson
import com.raaka.agent.data.ScreenStatePayload
import com.raaka.agent.data.NotificationUpdatePayload
import com.raaka.agent.data.ScreenStateUpdatePayload
import com.raaka.agent.data.SettingsStore
import com.raaka.agent.data.TaskApprovalRequestPayload
import com.raaka.agent.data.TaskApprovalResponsePayload
import com.raaka.agent.data.TaskCancelPayload
import com.raaka.agent.data.TaskHistoryEntry
import com.raaka.agent.data.TaskPlanPayload
import com.raaka.agent.data.TaskResultPayload
import com.raaka.agent.data.TaskStartPayload
import com.raaka.agent.data.TaskStatusPayload
import com.raaka.agent.data.makeEnvelope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class TaskStepProgress(
    val id: String,
    val description: String,
    val status: String = "pending",
)

data class ActiveTaskState(
    val taskId: String? = null,
    val query: String = "",
    val languageTag: String = "en-IN",
    val status: String = "idle",
    val summary: String = "",
    val currentStepLabel: String = "",
    val steps: List<TaskStepProgress> = emptyList(),
    val planStepCount: Int = 0,
    val completedStepCount: Int = 0,
    val verified: Boolean = false,
    val conclusion: String? = null,
    val pendingApproval: TaskApprovalRequestPayload? = null,
)

/**
 * Applies a TASK_STATUS update to the visible task state.
 *
 * A `muse_dispatch` status means Muse created the task from chat (the user
 * did not type it in Raaka): the summary carries the goal, so show it as the
 * request and keep the task in a running state so Cancel/STOP stays usable.
 */
internal fun applyTaskStatus(
    current: ActiveTaskState,
    taskId: String?,
    payload: TaskStatusPayload,
): ActiveTaskState {
    val dispatched = payload.reason == "muse_dispatch"
    return current.copy(
        taskId = taskId ?: current.taskId,
        query = if (dispatched && payload.summary.isNotBlank()) payload.summary else current.query,
        status = if (dispatched) "running" else payload.status,
        summary = if (dispatched) "Muse dispatched this task from chat." else payload.summary,
        currentStepLabel = if (payload.reason == "step_progress") {
            payload.summary
        } else {
            current.currentStepLabel
        },
        steps = if (dispatched) emptyList() else current.steps,
        planStepCount = if (dispatched) 0 else current.planStepCount,
        completedStepCount = if (dispatched) 0 else current.completedStepCount,
        verified = if (dispatched) false else current.verified,
        conclusion = if (dispatched) null else current.conclusion,
        pendingApproval = if (dispatched) null else current.pendingApproval,
    )
}

data class BackendConnectionState(
    val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val sessionId: String? = null,
    val lastError: String? = null,
    val lastHeartbeatSeq: Int = 0,
    val lastActionSummary: String? = null,
    val task: ActiveTaskState = ActiveTaskState(),
)

/**
 * OkHttp WebSocket client (Phase 5: tracks multi-step plan/progress states and
 * records terminal task summaries to durable history store).
 */
class BackendWebSocketClient(
    private val settingsStore: SettingsStore,
    private val actionDispatcher: ActionDispatcher,
    private val capabilitiesProvider: () -> DeviceCapabilities = { DeviceCapabilities() },
    private val onTaskHistoryUpdate: (TaskHistoryEntry) -> Unit = {},
    private val onConnected: () -> Unit = {},
    private val onDisconnected: () -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val heartbeatSeq = AtomicInteger(0)
    private val manualDisconnect = AtomicBoolean(true)
    private val reconnectAttempt = AtomicInteger(0)
    private var reconnectJob: Job? = null
    private var activeSocket: WebSocket? = null

    private val activeActionJobs: MutableMap<String, Job> = ConcurrentHashMap()

    private val _state = MutableStateFlow(BackendConnectionState())
    val state: StateFlow<BackendConnectionState> = _state.asStateFlow()

    fun connect() {
        val cfg = settingsStore.load()
        if (cfg.backendUrl.isBlank()) {
            _state.value = BackendConnectionState(
                status = ConnectionStatus.DISCONNECTED,
                lastError = "Backend URL is not configured.",
            )
            return
        }
        manualDisconnect.set(false)
        reconnectJob?.cancel()
        reconnectAttempt.set(0)
        openSocket(isReconnect = false)
    }

    private fun openSocket(isReconnect: Boolean) {
        val cfg = settingsStore.load()
        activeSocket?.close(1000, "Replacing connection")
        activeSocket = null
        _state.value = _state.value.copy(
            status = if (isReconnect) ConnectionStatus.RECONNECTING else ConnectionStatus.CONNECTING,
            sessionId = null,
        )

        val requestBuilder = Request.Builder().url(cfg.backendUrl)
        if (cfg.bearerToken.isNotBlank()) {
            requestBuilder.header("Authorization", "Bearer ${cfg.bearerToken}")
        }

        activeSocket = httpClient.newWebSocket(
            requestBuilder.build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    reconnectAttempt.set(0)
                    val registerPayload = DeviceRegisterPayload(
                        deviceId = cfg.deviceId,
                        deviceModel = Build.MODEL ?: "Android",
                        manufacturer = Build.MANUFACTURER ?: "",
                        androidVersion = Build.VERSION.RELEASE ?: "unknown",
                        sdkInt = Build.VERSION.SDK_INT,
                        appVersion = BuildConfig.VERSION_NAME,
                        supportedLanguages = listOf("en-IN", "en-US", "te-IN"),
                        capabilities = capabilitiesProvider(),
                    )
                    val envelope = makeEnvelope(
                        type = MessageType.DEVICE_REGISTER,
                        payload = registerPayload,
                        deviceId = cfg.deviceId,
                    )
                    webSocket.send(RaakaJson.encodeToString(envelope))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleIncoming(webSocket, text, cfg.deviceId)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code
                    _state.value = _state.value.copy(
                        status = if (manualDisconnect.get() || code == 401) {
                            ConnectionStatus.DISCONNECTED
                        } else {
                            ConnectionStatus.RECONNECTING
                        },
                        sessionId = null,
                        lastError = t.message ?: "WebSocket connection failed.",
                    )
                    if (!manualDisconnect.get() && code != 401) {
                        scheduleReconnect()
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    val unauthorized = code == 4401
                    _state.value = _state.value.copy(
                        status = if (manualDisconnect.get() || unauthorized) {
                            ConnectionStatus.DISCONNECTED
                        } else {
                            ConnectionStatus.RECONNECTING
                        },
                        sessionId = null,
                        lastError = reason.ifBlank { null },
                    )
                    if (!manualDisconnect.get() && !unauthorized) {
                        scheduleReconnect()
                    }
                }
            },
        )
    }

    private fun scheduleReconnect() {
        if (manualDisconnect.get()) return
        reconnectJob?.cancel()
        val attempt = reconnectAttempt.incrementAndGet().coerceAtMost(6)
        // Fast reconnect (stay-ready): 500ms, 1s, 2s, 4s, 8s, cap 10s.
        val delayMs = (500L shl (attempt - 1)).coerceAtMost(10_000L)
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!manualDisconnect.get()) {
                openSocket(isReconnect = true)
            }
        }
    }

    fun startTask(query: String, language: String? = null) {
        val ws = activeSocket ?: run {
            _state.value = _state.value.copy(lastError = "Connect to the backend before running a task.")
            return
        }
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        val cfg = settingsStore.load()
        val taskId = "task-${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val chosenLang = language ?: cfg.languageTag
        _state.value = _state.value.copy(
            lastError = null,
            task = ActiveTaskState(
                taskId = taskId,
                query = trimmed,
                languageTag = chosenLang,
                status = "planning",
                summary = if (chosenLang.startsWith("te", ignoreCase = true)) {
                    "రాకా ఏజెంట్‌కు కమాండ్ పంపుతున్నాను..."
                } else {
                    "Sending command to Raaka agent..."
                },
            ),
        )
        val envelope = makeEnvelope(
            type = MessageType.TASK_START,
            payload = TaskStartPayload(query = trimmed, language = chosenLang),
            deviceId = cfg.deviceId,
            sessionId = _state.value.sessionId,
            taskId = taskId,
        )
        RaakaAccessibilityService.setCursorTaskActive(true, "Working…")
        ws.send(RaakaJson.encodeToString(envelope))
    }

    fun sendApprovalResponse(requestId: String, approve: Boolean) {
        val ws = activeSocket ?: return
        val cfg = settingsStore.load()
        val taskId = _state.value.task.taskId
        _state.value = _state.value.copy(
            task = _state.value.task.copy(
                pendingApproval = null,
                status = "running",
                summary = if (approve) "Approved — resuming task..." else "Denied — notifying agent...",
            ),
        )
        val envelope = makeEnvelope(
            type = MessageType.TASK_APPROVAL_RESPONSE,
            payload = TaskApprovalResponsePayload(
                requestId = requestId,
                decision = if (approve) "approve" else "deny",
            ),
            deviceId = cfg.deviceId,
            sessionId = _state.value.sessionId,
            taskId = taskId,
        )
        ws.send(RaakaJson.encodeToString(envelope))
    }

    fun sendHeartbeat() {
        val ws = activeSocket ?: return
        val current = _state.value
        if (current.status != ConnectionStatus.CONNECTED) return
        val cfg = settingsStore.load()
        val seq = heartbeatSeq.incrementAndGet()
        val envelope = makeEnvelope(
            type = MessageType.HEARTBEAT_PING,
            payload = HeartbeatPayload(seq = seq, connectionStatus = ConnectionStatus.CONNECTED),
            deviceId = cfg.deviceId,
            sessionId = current.sessionId,
        )
        ws.send(RaakaJson.encodeToString(envelope))
    }

    fun sendScreenState(screenState: ScreenStatePayload, taskId: String? = null) {
        val ws = activeSocket ?: return
        val current = _state.value
        if (current.status != ConnectionStatus.CONNECTED) return
        val cfg = settingsStore.load()
        val envelope = makeEnvelope(
            type = MessageType.SCREEN_STATE,
            payload = screenState,
            deviceId = cfg.deviceId,
            sessionId = current.sessionId,
            taskId = taskId,
        )
        ws.send(RaakaJson.encodeToString(envelope))
    }

    /** Continuous screen-awareness update (tree summary + capped nodes). */
    fun sendScreenStateUpdate(update: ScreenStateUpdatePayload) {
        val ws = activeSocket ?: return
        val current = _state.value
        if (current.status != ConnectionStatus.CONNECTED) return
        val cfg = settingsStore.load()
        val envelope = makeEnvelope(
            type = MessageType.SCREEN_STATE_UPDATE,
            payload = update,
            deviceId = cfg.deviceId,
            sessionId = current.sessionId,
        )
        ws.send(RaakaJson.encodeToString(envelope))
    }

    fun sendNotificationUpdate(update: NotificationUpdatePayload) {
        val ws = activeSocket ?: return
        val current = _state.value
        if (current.status != ConnectionStatus.CONNECTED) return
        val cfg = settingsStore.load()
        val envelope = makeEnvelope(
            type = MessageType.NOTIFICATION_UPDATE,
            payload = update,
            deviceId = cfg.deviceId,
            sessionId = current.sessionId,
        )
        ws.send(RaakaJson.encodeToString(envelope))
    }

    fun cancelAllActiveActions(reason: String = "kill_switch_engaged"): Int {
        var count = 0
        val entries = activeActionJobs.entries.toList()
        entries.forEach { (actionId, job) ->
            if (job.isActive) {
                job.cancel()
                count++
            }
            activeActionJobs.remove(actionId)
        }
        sendCancel(taskId = _state.value.task.taskId, reason = reason)
        return count
    }

    fun sendCancel(taskId: String?, reason: String = "user_requested") {
        val ws = activeSocket ?: return
        val cfg = settingsStore.load()
        val envelope = makeEnvelope(
            type = MessageType.TASK_CANCEL,
            payload = TaskCancelPayload(reason = reason, force = false),
            deviceId = cfg.deviceId,
            sessionId = _state.value.sessionId,
            taskId = taskId,
        )
        ws.send(RaakaJson.encodeToString(envelope))
    }

    fun disconnect() {
        onDisconnected()
        RaakaAccessibilityService.hideCursor()
        manualDisconnect.set(true)
        reconnectJob?.cancel()
        reconnectJob = null
        activeActionJobs.values.forEach { it.cancel() }
        activeActionJobs.clear()
        activeSocket?.close(1000, "Client disconnected")
        activeSocket = null
        _state.value = BackendConnectionState(status = ConnectionStatus.DISCONNECTED)
    }

    private fun handleIncoming(webSocket: WebSocket, rawText: String, deviceId: String) {
        val envelope = runCatching {
            RaakaJson.decodeFromString<ProtocolEnvelope>(rawText)
        }.getOrElse {
            _state.value = _state.value.copy(lastError = "Received invalid protocol message.")
            return
        }

        when (envelope.type) {
            MessageType.DEVICE_REGISTERED -> {
                val payload = RaakaJson.decodeFromJsonElement<DeviceRegisteredPayload>(envelope.payload)
                _state.value = _state.value.copy(
                    status = payload.connectionStatus,
                    sessionId = payload.sessionId,
                    lastError = null,
                )
                onConnected()
            }

            MessageType.HEARTBEAT_PONG -> {
                val payload = RaakaJson.decodeFromJsonElement<HeartbeatPayload>(envelope.payload)
                _state.value = _state.value.copy(
                    status = ConnectionStatus.CONNECTED,
                    lastHeartbeatSeq = payload.seq,
                )
            }

            MessageType.TASK_STATUS -> {
                val payload = RaakaJson.decodeFromJsonElement<TaskStatusPayload>(envelope.payload)
                _state.value = _state.value.copy(
                    task = applyTaskStatus(_state.value.task, envelope.taskId, payload),
                )
                // Always-active cursor follows task lifecycle.
                when (payload.status) {
                    "succeeded" -> RaakaAccessibilityService.setCursorTaskActive(false, "Done")
                    "failed" -> RaakaAccessibilityService.setCursorTaskActive(false, "Failed")
                    "stopped", "cancelled" -> RaakaAccessibilityService.setCursorTaskActive(false, "Stopped")
                    else -> RaakaAccessibilityService.setCursorTaskActive(
                        true,
                        payload.summary.ifBlank { "Working…" },
                    )
                }
            }

            MessageType.TASK_PLAN -> {
                val payload = RaakaJson.decodeFromJsonElement<TaskPlanPayload>(envelope.payload)
                val parsedSteps = payload.steps.mapIndexed { idx, obj ->
                    val id = obj["id"]?.jsonPrimitive?.content ?: "step-${idx + 1}"
                    val desc = obj["description"]?.jsonPrimitive?.content ?: id
                    val status = obj["status"]?.jsonPrimitive?.content ?: "pending"
                    TaskStepProgress(id = id, description = desc, status = status)
                }
                val doneCount = parsedSteps.count { it.status in setOf("completed", "succeeded") }
                val activeStep = parsedSteps.firstOrNull { it.status in setOf("running", "awaiting_input") }
                _state.value = _state.value.copy(
                    task = _state.value.task.copy(
                        taskId = envelope.taskId ?: _state.value.task.taskId,
                        steps = parsedSteps,
                        planStepCount = parsedSteps.size,
                        completedStepCount = doneCount,
                        currentStepLabel = activeStep?.description ?: _state.value.task.currentStepLabel,
                    ),
                )
            }

            MessageType.TASK_APPROVAL_REQUEST -> {
                val payload = RaakaJson.decodeFromJsonElement<TaskApprovalRequestPayload>(envelope.payload)
                _state.value = _state.value.copy(
                    task = _state.value.task.copy(
                        taskId = envelope.taskId ?: _state.value.task.taskId,
                        status = "awaiting_input",
                        summary = payload.prompt,
                        pendingApproval = payload,
                    ),
                )
            }

            MessageType.TASK_RESULT -> {
                val payload = RaakaJson.decodeFromJsonElement<TaskResultPayload>(envelope.payload)
                RaakaAccessibilityService.setCursorTaskActive(
                    false,
                    if (payload.status == "succeeded") "Done" else "Finished",
                )
                val prev = _state.value.task
                val resolvedTaskId = envelope.taskId ?: prev.taskId ?: "task-unknown"
                val finalSteps = if (payload.verified) {
                    prev.steps.map { it.copy(status = "completed") }
                } else {
                    prev.steps
                }
                _state.value = _state.value.copy(
                    task = ActiveTaskState(
                        taskId = resolvedTaskId,
                        query = prev.query,
                        languageTag = prev.languageTag,
                        status = payload.status,
                        summary = payload.conclusion,
                        steps = finalSteps,
                        planStepCount = finalSteps.size,
                        completedStepCount = finalSteps.count { it.status in setOf("completed", "succeeded") },
                        verified = payload.verified,
                        conclusion = payload.conclusion,
                        pendingApproval = null,
                    ),
                )
                onTaskHistoryUpdate(
                    TaskHistoryEntry(
                        taskId = resolvedTaskId,
                        commandSummary = prev.query.ifBlank { resolvedTaskId },
                        languageTag = prev.languageTag,
                        status = payload.status,
                        stepSummaries = finalSteps.map { "${it.id} (${it.status}): ${it.description}" },
                        timestampIso = Instant.now().toString(),
                        verificationNote = payload.conclusion,
                        verified = payload.verified,
                        failureReason = payload.error,
                    ),
                )
            }

            MessageType.TASK_CANCELLED -> {
                RaakaAccessibilityService.setCursorTaskActive(false, "Stopped")
                val prev = _state.value.task
                val resolvedTaskId = envelope.taskId ?: prev.taskId ?: "task-cancelled"
                _state.value = _state.value.copy(
                    task = prev.copy(
                        status = "stopped",
                        summary = "Task cancelled.",
                        pendingApproval = null,
                    ),
                )
                onTaskHistoryUpdate(
                    TaskHistoryEntry(
                        taskId = resolvedTaskId,
                        commandSummary = prev.query.ifBlank { resolvedTaskId },
                        languageTag = prev.languageTag,
                        status = "stopped",
                        stepSummaries = prev.steps.map { "${it.id} (${it.status}): ${it.description}" },
                        timestampIso = Instant.now().toString(),
                        verificationNote = "Cancelled by user.",
                        verified = false,
                        failureReason = "cancelled",
                    ),
                )
            }

            MessageType.CONTROLLER_ACTION -> {
                val request = RaakaJson.decodeFromJsonElement<ActionRequestPayload>(envelope.payload)
                if (activeActionJobs.containsKey(request.actionId)) return
                val job = scope.launch {
                    try {
                        val result = actionDispatcher.dispatchAsync(request)
                        val summary = if (result.ok) {
                            "${result.action.name}: ok"
                        } else {
                            "${result.action.name}: ${result.error?.code?.name ?: "FAILED"}"
                        }
                        _state.value = _state.value.copy(lastActionSummary = summary)
                        val reply = makeEnvelope(
                            type = MessageType.CONTROLLER_RESULT,
                            payload = result,
                            deviceId = deviceId,
                            sessionId = _state.value.sessionId,
                            taskId = envelope.taskId,
                        )
                        webSocket.send(RaakaJson.encodeToString(reply))
                    } finally {
                        activeActionJobs.remove(request.actionId)
                    }
                }
                activeActionJobs[request.actionId] = job
            }

            MessageType.TASK_CANCEL -> {
                RaakaAccessibilityService.setCursorTaskActive(false, "Stopped")
                activeActionJobs.values.forEach { it.cancel() }
                activeActionJobs.clear()
                _state.value = _state.value.copy(lastActionSummary = "Cancelled by request")
            }

            MessageType.ERROR -> {
                _state.value = _state.value.copy(lastError = "Backend reported protocol error.")
            }

            else -> Unit
        }
    }
}
