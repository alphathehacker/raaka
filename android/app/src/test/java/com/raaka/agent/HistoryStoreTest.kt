package com.raaka.agent

import com.raaka.agent.data.HistorySanitizer
import com.raaka.agent.data.InMemoryHistoryStore
import com.raaka.agent.data.TaskHistoryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryStoreTest {

    @Test
    fun sanitizerRedactsEnglishAndTeluguSecrets() {
        val raw = TaskHistoryEntry(
            taskId = "task-sec",
            commandSummary = "Enter OTP is 482910 and key AIzaFakeSecretValue999999",
            languageTag = "te-IN",
            status = "failed",
            stepSummaries = listOf("మీ ఓటీపీ 994422"),
            timestampIso = "2026-12-31T07:35:00Z",
            verificationNote = "password: MyPassword123",
            verified = false,
            failureReason = "API key sk-1234567890abcdef rejected",
        )
        val clean = HistorySanitizer.sanitize(raw)
        assertFalse(clean.commandSummary.contains("482910"))
        assertFalse(clean.commandSummary.contains("AIzaFakeSecretValue999999"))
        assertFalse(clean.stepSummaries.first().contains("994422"))
        assertFalse(clean.verificationNote.contains("MyPassword123"))
        assertFalse(clean.failureReason!!.contains("sk-1234567890abcdef"))
    }

    @Test
    fun storeDeduplicatesByTaskIdEnforcesRetentionAndClears() {
        val store = InMemoryHistoryStore(maxEntries = 3)
        store.record(
            TaskHistoryEntry("t1", "Open Settings", "succeeded", "2026-12-31T07:01:00Z", verified = true),
        )
        store.record(
            TaskHistoryEntry("t2", "Scroll down", "succeeded", "2026-12-31T07:02:00Z", verified = true),
        )
        store.record(
            TaskHistoryEntry("t3", "Open YouTube", "running", "2026-12-31T07:03:00Z", verified = false),
        )
        // Updating existing taskId replaces instead of duplicating
        store.record(
            TaskHistoryEntry("t3", "Open YouTube", "succeeded", "2026-12-31T07:03:05Z", verified = true),
        )
        assertEquals(3, store.entries.value.size)
        assertEquals("succeeded", store.entries.value.first { it.taskId == "t3" }.status)

        // Adding t4 prunes oldest (t1)
        store.record(
            TaskHistoryEntry("t4", "Go back", "succeeded", "2026-12-31T07:04:00Z", verified = true),
        )
        assertEquals(3, store.entries.value.size)
        assertTrue(store.entries.value.none { it.taskId == "t1" })

        store.clear()
        assertTrue(store.entries.value.isEmpty())
    }
}
