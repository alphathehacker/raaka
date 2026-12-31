package com.raaka.agent

import com.raaka.agent.data.ActionRequestPayload
import com.raaka.agent.data.ActionResultPayload
import com.raaka.agent.data.DeviceRegisterPayload
import com.raaka.agent.data.ErrorCode
import com.raaka.agent.data.ErrorPayload
import com.raaka.agent.data.HeartbeatPayload
import com.raaka.agent.data.MessageType
import com.raaka.agent.data.PROTOCOL_VERSION
import com.raaka.agent.data.ProtocolEnvelope
import com.raaka.agent.data.RaakaJson
import com.raaka.agent.data.ScreenStatePayload
import com.raaka.agent.data.TaskCancelPayload
import com.raaka.agent.data.VerificationResultPayload
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Verifies exact Kotlin <-> Python wire compatibility against shared JSON fixtures
 * in raaka/shared/protocol_fixtures/.
 */
class ProtocolModelsTest {
    private fun fixtureText(name: String): String {
        val dir = System.getProperty("raaka.fixtures.dir")
            ?: File("../shared/protocol_fixtures").path
        val file = File(dir, name)
        assertTrue("Missing shared fixture: ${file.absolutePath}", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun allSharedFixturesDecodeAndRoundTrip() {
        val fixtures = listOf(
            "device_register.json",
            "heartbeat_ping.json",
            "action_request_open_app.json",
            "action_result_ok.json",
            "screen_state_response.json",
            "verify_response.json",
            "cancel_request.json",
            "error_envelope.json",
            "task_start.json",
            "approval_request.json",
        )
        for (name in fixtures) {
            val raw = fixtureText(name)
            val env = RaakaJson.decodeFromString<ProtocolEnvelope>(raw)
            assertEquals(PROTOCOL_VERSION, env.protocolVersion)
            when (env.type) {
                MessageType.DEVICE_REGISTER -> {
                    val p = RaakaJson.decodeFromJsonElement<DeviceRegisterPayload>(env.payload)
                    assertEquals("android-device-001", p.deviceId)
                }
                MessageType.HEARTBEAT_PING -> {
                    val p = RaakaJson.decodeFromJsonElement<HeartbeatPayload>(env.payload)
                    assertEquals(1, p.seq)
                }
                MessageType.CONTROLLER_ACTION -> {
                    val p = RaakaJson.decodeFromJsonElement<ActionRequestPayload>(env.payload)
                    assertEquals("act-001", p.actionId)
                }
                MessageType.CONTROLLER_RESULT -> {
                    val p = RaakaJson.decodeFromJsonElement<ActionResultPayload>(env.payload)
                    assertTrue(p.ok)
                    assertEquals("com.android.settings", p.screenState?.packageName)
                }
                MessageType.SCREEN_STATE -> {
                    val p = RaakaJson.decodeFromJsonElement<ScreenStatePayload>(env.payload)
                    assertEquals("state-0002", p.stateId)
                }
                MessageType.VERIFICATION_RESULT -> {
                    val p = RaakaJson.decodeFromJsonElement<VerificationResultPayload>(env.payload)
                    assertTrue(p.verified)
                    assertEquals(2, p.evidenceIds.size)
                }
                MessageType.TASK_START -> {
                    val p = RaakaJson.decodeFromJsonElement<com.raaka.agent.data.TaskStartPayload>(env.payload)
                    assertEquals("Open Settings and turn on Wi-Fi", p.query)
                }
                MessageType.TASK_APPROVAL_REQUEST -> {
                    val p = RaakaJson.decodeFromJsonElement<com.raaka.agent.data.TaskApprovalRequestPayload>(env.payload)
                    assertEquals("req-001", p.requestId)
                }
                MessageType.TASK_CANCEL -> {
                    val p = RaakaJson.decodeFromJsonElement<TaskCancelPayload>(env.payload)
                    assertFalse(p.force)
                }
                MessageType.ERROR -> {
                    val p = RaakaJson.decodeFromJsonElement<ErrorPayload>(env.payload)
                    assertEquals(ErrorCode.STATE_STALE, p.code)
                    assertTrue(p.retryable)
                }
                else -> error("Unexpected fixture type: ${env.type}")
            }
            val encoded = RaakaJson.encodeToString(env)
            assertEquals(RaakaJson.parseToJsonElement(raw), RaakaJson.parseToJsonElement(encoded))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun unsupportedVersionRejected() {
        val raw = """{"protocol_version":"9.9","type":"heartbeat.ping","payload":{"seq":1}}"""
        RaakaJson.decodeFromString<ProtocolEnvelope>(raw)
    }

    @Test(expected = SerializationException::class)
    fun unknownMessageTypeRejected() {
        val raw = """{"protocol_version":"1.0","type":"bogus.event","payload":{}}"""
        RaakaJson.decodeFromString<ProtocolEnvelope>(raw)
    }
}
