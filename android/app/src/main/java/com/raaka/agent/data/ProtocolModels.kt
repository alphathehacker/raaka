package com.raaka.agent.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import java.time.Instant
import java.util.UUID

/**
 * Shared versioned WebSocket protocol models (Protocol version "1.0").
 * MUST remain field-for-field compatible with:
 * - backend/src/raaka_backend/protocol.py
 * - shared/protocol_fixtures/ JSON fixtures
 * - docs/PROTOCOL.md
 */
const val PROTOCOL_VERSION: String = "1.0"

val RaakaJson: Json = Json {
    ignoreUnknownKeys = false
    encodeDefaults = true
    explicitNulls = true
}

@Serializable
enum class MessageType {
    @SerialName("device.register")
    DEVICE_REGISTER,

    @SerialName("device.registered")
    DEVICE_REGISTERED,

    @SerialName("connection.status")
    CONNECTION_STATUS,

    @SerialName("heartbeat.ping")
    HEARTBEAT_PING,

    @SerialName("heartbeat.pong")
    HEARTBEAT_PONG,

    @SerialName("controller.action")
    CONTROLLER_ACTION,

    @SerialName("controller.result")
    CONTROLLER_RESULT,

    @SerialName("screen.state")
    SCREEN_STATE,

    @SerialName("screen.state_update")
    SCREEN_STATE_UPDATE,

    @SerialName("notification.update")
    NOTIFICATION_UPDATE,

    @SerialName("verification.result")
    VERIFICATION_RESULT,

    @SerialName("task.start")
    TASK_START,

    @SerialName("task.status")
    TASK_STATUS,

    @SerialName("task.plan")
    TASK_PLAN,

    @SerialName("task.approval_request")
    TASK_APPROVAL_REQUEST,

    @SerialName("task.approval_response")
    TASK_APPROVAL_RESPONSE,

    @SerialName("task.result")
    TASK_RESULT,

    @SerialName("task.cancel")
    TASK_CANCEL,

    @SerialName("task.cancelled")
    TASK_CANCELLED,

    @SerialName("error")
    ERROR,
}

@Serializable
enum class ErrorCode {
    INVALID_MESSAGE,
    UNSUPPORTED_VERSION,
    UNKNOWN_MESSAGE_TYPE,
    UNAUTHORIZED,
    DEVICE_NOT_CONNECTED,
    SESSION_NOT_FOUND,
    ACTION_TIMEOUT,
    ACTION_CANCELLED,
    STATE_STALE,
    PERMISSION_REQUIRED,
    CONFIRMATION_REQUIRED,
    POLICY_BLOCKED,
    SECURE_SCREEN,
    NOT_IMPLEMENTED,
    INTERNAL_ERROR,
}

@Serializable
enum class ConnectionStatus {
    @SerialName("connecting")
    CONNECTING,

    @SerialName("connected")
    CONNECTED,

    @SerialName("reconnecting")
    RECONNECTING,

    @SerialName("disconnected")
    DISCONNECTED,
}

@Serializable
enum class AndroidActionType {
    @SerialName("get_screen_state")
    GET_SCREEN_STATE,

    @SerialName("capture_screenshot")
    CAPTURE_SCREENSHOT,

    @SerialName("get_accessibility_tree")
    GET_ACCESSIBILITY_TREE,

    @SerialName("list_installed_apps")
    LIST_INSTALLED_APPS,

    @SerialName("open_app")
    OPEN_APP,

    @SerialName("tap_element")
    TAP_ELEMENT,

    @SerialName("tap_coordinates")
    TAP_COORDINATES,

    @SerialName("swipe")
    SWIPE,

    @SerialName("scroll")
    SCROLL,

    @SerialName("type_text")
    TYPE_TEXT,

    @SerialName("press_back")
    PRESS_BACK,

    @SerialName("press_home")
    PRESS_HOME,

    @SerialName("wait")
    WAIT,

    @SerialName("verify_screen_state")
    VERIFY_SCREEN_STATE,

    @SerialName("get_clipboard")
    GET_CLIPBOARD,

    @SerialName("set_clipboard")
    SET_CLIPBOARD,
}

@Serializable
data class DeviceCapabilities(
    @SerialName("accessibility_enabled") val accessibilityEnabled: Boolean = false,
    @SerialName("media_projection_ready") val mediaProjectionReady: Boolean = false,
    @SerialName("microphone_granted") val microphoneGranted: Boolean = false,
    @SerialName("notifications_granted") val notificationsGranted: Boolean = false,
)

@Serializable
data class DeviceRegisterPayload(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_model") val deviceModel: String,
    val manufacturer: String = "",
    @SerialName("android_version") val androidVersion: String,
    @SerialName("sdk_int") val sdkInt: Int,
    @SerialName("app_version") val appVersion: String,
    @SerialName("supported_languages") val supportedLanguages: List<String> = emptyList(),
    val capabilities: DeviceCapabilities = DeviceCapabilities(),
)

@Serializable
data class DeviceRegisteredPayload(
    @SerialName("session_id") val sessionId: String,
    @SerialName("server_version") val serverVersion: String,
    @SerialName("heartbeat_interval_seconds") val heartbeatIntervalSeconds: Double,
    @SerialName("connection_status") val connectionStatus: ConnectionStatus = ConnectionStatus.CONNECTED,
)

@Serializable
data class ConnectionStatusPayload(
    @SerialName("connection_status") val connectionStatus: ConnectionStatus,
    val reason: String? = null,
)

@Serializable
data class HeartbeatPayload(
    val seq: Int,
    @SerialName("connection_status") val connectionStatus: ConnectionStatus = ConnectionStatus.CONNECTED,
)

@Serializable
data class ErrorPayload(
    val code: ErrorCode,
    val message: String,
    val retryable: Boolean = false,
    val uncertain: Boolean = false,
    val details: JsonObject = buildJsonObject {},
)

@Serializable
data class ScreenStatePayload(
    @SerialName("state_id") val stateId: String,
    @SerialName("package_name") val packageName: String = "",
    @SerialName("activity_name") val activityName: String? = null,
    @SerialName("width_px") val widthPx: Int,
    @SerialName("height_px") val heightPx: Int,
    val orientation: String = "unknown",
    @SerialName("is_secure") val isSecure: Boolean = false,
    @SerialName("captured_at") val capturedAt: String,
    @SerialName("tree_summary") val treeSummary: String = "",
    @SerialName("has_screenshot") val hasScreenshot: Boolean = false,
)

@Serializable
data class ScreenNodeSummary(
    @SerialName("element_id") val elementId: String = "",
    val text: String = "",
    @SerialName("content_description") val contentDescription: String = "",
    @SerialName("resource_id") val resourceId: String = "",
    @SerialName("class_name") val className: String = "",
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val focused: Boolean = false,
)

/** Continuous screen-awareness update: tree summary + capped actionable nodes. */
@Serializable
data class ScreenStateUpdatePayload(
    @SerialName("state_id") val stateId: String,
    @SerialName("package_name") val packageName: String = "",
    @SerialName("activity_name") val activityName: String? = null,
    @SerialName("width_px") val widthPx: Int,
    @SerialName("height_px") val heightPx: Int,
    val orientation: String = "unknown",
    @SerialName("is_secure") val isSecure: Boolean = false,
    val redacted: Boolean = false,
    @SerialName("captured_at") val capturedAt: String,
    @SerialName("tree_summary") val treeSummary: String = "",
    @SerialName("node_count") val nodeCount: Int = 0,
    val truncated: Boolean = false,
    @SerialName("redacted_node_count") val redactedNodeCount: Int = 0,
    @SerialName("summary_hash") val summaryHash: String = "",
    val nodes: List<ScreenNodeSummary> = emptyList(),
)

@Serializable
data class NotificationUpdatePayload(
    @SerialName("package_name") val packageName: String,
    @SerialName("app_name") val appName: String = "",
    val title: String = "",
    val text: String = "",
    @SerialName("posted_at") val postedAt: String = "",
)

@Serializable
data class ActionRequestPayload(
    @SerialName("action_id") val actionId: String,
    val action: AndroidActionType,
    @SerialName("state_id") val stateId: String? = null,
    val arguments: JsonObject = buildJsonObject {},
    @SerialName("timeout_ms") val timeoutMs: Int = 10_000,
    @SerialName("requires_confirmation") val requiresConfirmation: Boolean = false,
)

@Serializable
data class ActionResultPayload(
    @SerialName("action_id") val actionId: String,
    val action: AndroidActionType,
    val ok: Boolean,
    val executed: Boolean,
    @SerialName("duration_ms") val durationMs: Int,
    @SerialName("screen_state") val screenState: ScreenStatePayload? = null,
    val data: JsonObject = buildJsonObject {},
    val warnings: List<String> = emptyList(),
    val error: ErrorPayload? = null,
)

@Serializable
data class VerificationResultPayload(
    @SerialName("verification_id") val verificationId: String,
    @SerialName("state_id") val stateId: String,
    val verified: Boolean,
    @SerialName("expected_summary") val expectedSummary: String,
    @SerialName("observed_summary") val observedSummary: String,
    @SerialName("evidence_ids") val evidenceIds: List<String> = emptyList(),
    @SerialName("mismatch_reason") val mismatchReason: String? = null,
)

@Serializable
data class TaskStartPayload(
    val query: String,
    val language: String = "en-IN",
)

@Serializable
data class TaskStatusPayload(
    val status: String,
    val reason: String? = null,
    val summary: String = "",
)

@Serializable
data class TaskPlanPayload(
    val steps: List<JsonObject> = emptyList(),
)

@Serializable
data class TaskApprovalRequestPayload(
    @SerialName("request_id") val requestId: String,
    val kind: String = "approval",
    val prompt: String,
    val details: JsonObject = buildJsonObject {},
)

@Serializable
data class TaskApprovalResponsePayload(
    @SerialName("request_id") val requestId: String,
    val decision: String? = null,
    val answer: String? = null,
)

@Serializable
data class TaskResultPayload(
    val status: String,
    val verified: Boolean = false,
    val conclusion: String = "",
    val error: String? = null,
)

@Serializable
data class TaskCancelPayload(
    val reason: String,
    val force: Boolean = false,
)

@Serializable
data class TaskCancelledPayload(
    val cancelled: Boolean,
    val reason: String,
)

@Serializable
data class ProtocolEnvelope(
    @SerialName("protocol_version") val protocolVersion: String = PROTOCOL_VERSION,
    @SerialName("message_id") val messageId: String = "msg-${UUID.randomUUID().toString().replace("-", "")}",
    val type: MessageType,
    val timestamp: String = Instant.now().toString(),
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("task_id") val taskId: String? = null,
    val payload: JsonObject = buildJsonObject {},
) {
    init {
        require(protocolVersion == PROTOCOL_VERSION) {
            "Unsupported protocol_version '$protocolVersion'; expected '$PROTOCOL_VERSION'"
        }
    }
}

inline fun <reified T> makeEnvelope(
    type: MessageType,
    payload: T,
    deviceId: String? = null,
    sessionId: String? = null,
    taskId: String? = null,
    messageId: String? = null,
    timestamp: String? = null,
): ProtocolEnvelope {
    val element: JsonElement = RaakaJson.encodeToJsonElement(payload)
    require(element is JsonObject) { "Protocol payload must serialize to a JSON object." }
    return ProtocolEnvelope(
        protocolVersion = PROTOCOL_VERSION,
        messageId = messageId ?: "msg-${UUID.randomUUID().toString().replace("-", "")}",
        type = type,
        timestamp = timestamp ?: Instant.now().toString(),
        deviceId = deviceId,
        sessionId = sessionId,
        taskId = taskId,
        payload = element,
    )
}
