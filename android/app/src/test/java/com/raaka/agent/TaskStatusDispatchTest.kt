// SPDX-License-Identifier: Apache-2.0
package com.raaka.agent

import com.raaka.agent.data.TaskStatusPayload
import com.raaka.agent.network.ActiveTaskState
import com.raaka.agent.network.TaskStepProgress
import com.raaka.agent.network.applyTaskStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Muse direct dispatch: goal from chat must show on the phone as a running task. */
class TaskStatusDispatchTest {

    @Test
    fun museDispatchShowsGoalAsRunningRequest() {
        val previous = ActiveTaskState(
            taskId = "old-task",
            query = "old request",
            status = "succeeded",
            summary = "old summary",
            steps = listOf(TaskStepProgress("step-1", "old step", "completed")),
            planStepCount = 1,
            completedStepCount = 1,
            verified = true,
            conclusion = "old conclusion",
        )
        val updated = applyTaskStatus(
            previous,
            "task-123",
            TaskStatusPayload(
                status = "running",
                reason = "muse_dispatch",
                summary = "Open WhatsApp and search for a number",
            ),
        )
        assertEquals("task-123", updated.taskId)
        assertEquals("Open WhatsApp and search for a number", updated.query)
        // Running keeps Cancel Task / STOP usable on the main screen.
        assertEquals("running", updated.status)
        assertTrue(updated.summary.contains("Muse dispatched"))
        assertTrue(updated.steps.isEmpty())
        assertEquals(0, updated.planStepCount)
        assertFalse(updated.verified)
        assertNull(updated.conclusion)
        assertNull(updated.pendingApproval)
    }

    @Test
    fun deviceOriginatedStatusKeepsExistingQuery() {
        val current = ActiveTaskState(taskId = "task-1", query = "Open Settings", status = "idle")
        val updated = applyTaskStatus(
            current,
            "task-1",
            TaskStatusPayload(
                status = "queued",
                reason = "muse_relay",
                summary = "Queued for Muse. Muse will claim this task and act step by step.",
            ),
        )
        assertEquals("Open Settings", updated.query)
        assertEquals("queued", updated.status)
        assertTrue(updated.summary.startsWith("Queued for Muse"))
    }

    @Test
    fun stepProgressStillUpdatesCurrentStepLabel() {
        val current = ActiveTaskState(taskId = "task-1", query = "Open Settings", status = "running")
        val updated = applyTaskStatus(
            current,
            "task-1",
            TaskStatusPayload(status = "running", reason = "step_progress", summary = "Tapping Wi-Fi"),
        )
        assertEquals("Tapping Wi-Fi", updated.currentStepLabel)
        assertEquals("Open Settings", updated.query)
    }
}
