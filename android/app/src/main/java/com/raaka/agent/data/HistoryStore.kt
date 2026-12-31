package com.raaka.agent.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.raaka.agent.voice.VoiceSpeechSanitizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class TaskHistoryEntry(
    val taskId: String,
    val commandSummary: String,
    val status: String,
    val timestampIso: String,
    val verificationNote: String = "",
    val languageTag: String = "en-IN",
    val stepSummaries: List<String> = emptyList(),
    val verified: Boolean = false,
    val failureReason: String? = null,
)

interface HistoryStore {
    val entries: StateFlow<List<TaskHistoryEntry>>
    fun record(entry: TaskHistoryEntry)
    fun clear()
}

/**
 * Redacts credentials/OTPs/API keys and bounds string/list sizes before saving history.
 * Raw screenshots, audio recordings, and secret credentials are NEVER stored.
 */
object HistorySanitizer {
    const val MAX_ENTRIES = 200
    private const val MAX_TEXT_LEN = 400
    private const val MAX_STEPS = 25

    fun sanitize(entry: TaskHistoryEntry): TaskHistoryEntry = entry.copy(
        commandSummary = VoiceSpeechSanitizer.sanitizeForSpeech(entry.commandSummary).take(MAX_TEXT_LEN),
        verificationNote = VoiceSpeechSanitizer.sanitizeForSpeech(entry.verificationNote).take(MAX_TEXT_LEN),
        stepSummaries = entry.stepSummaries
            .take(MAX_STEPS)
            .map { VoiceSpeechSanitizer.sanitizeForSpeech(it).take(200) },
        failureReason = entry.failureReason
            ?.let { VoiceSpeechSanitizer.sanitizeForSpeech(it).take(MAX_TEXT_LEN) }
            ?.takeIf { it.isNotBlank() },
    )
}

/** In-memory store retained for pure JVM unit testing. */
class InMemoryHistoryStore(private val maxEntries: Int = HistorySanitizer.MAX_ENTRIES) : HistoryStore {
    private val _entries = MutableStateFlow<List<TaskHistoryEntry>>(emptyList())
    override val entries: StateFlow<List<TaskHistoryEntry>> = _entries.asStateFlow()

    override fun record(entry: TaskHistoryEntry) {
        val clean = HistorySanitizer.sanitize(entry)
        val filtered = _entries.value.filterNot { it.taskId == clean.taskId }
        _entries.value = (listOf(clean) + filtered).take(maxEntries)
    }

    override fun clear() {
        _entries.value = emptyList()
    }
}

/**
 * Durable Phase 5 Android SQLite task history store (`raaka_history.db`).
 * Survives app restarts, enforces retention cap ([maxEntries]), redacts secrets,
 * and stores zero screenshots, audio recordings, or credentials.
 */
class SqliteHistoryStore(
    context: Context,
    private val maxEntries: Int = HistorySanitizer.MAX_ENTRIES,
) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION), HistoryStore {

    private val json = Json { ignoreUnknownKeys = true }
    private val _entries = MutableStateFlow<List<TaskHistoryEntry>>(emptyList())
    override val entries: StateFlow<List<TaskHistoryEntry>> = _entries.asStateFlow()

    init {
        _entries.value = loadAllFromDisk()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_TASKS (
                task_id TEXT PRIMARY KEY,
                command_summary TEXT NOT NULL,
                language_tag TEXT NOT NULL,
                status TEXT NOT NULL,
                step_summaries_json TEXT NOT NULL,
                timestamp_iso TEXT NOT NULL,
                verification_note TEXT NOT NULL,
                verified INTEGER NOT NULL DEFAULT 0,
                failure_reason TEXT,
                inserted_at_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_tasks_inserted ON $TABLE_TASKS(inserted_at_ms DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS $TABLE_TASKS")
        onCreate(db)
    }

    @Synchronized
    override fun record(entry: TaskHistoryEntry) {
        val clean = HistorySanitizer.sanitize(entry)
        val db = writableDatabase
        val values = ContentValues().apply {
            put("task_id", clean.taskId)
            put("command_summary", clean.commandSummary)
            put("language_tag", clean.languageTag)
            put("status", clean.status)
            put("step_summaries_json", json.encodeToString(clean.stepSummaries))
            put("timestamp_iso", clean.timestampIso)
            put("verification_note", clean.verificationNote)
            put("verified", if (clean.verified) 1 else 0)
            put("failure_reason", clean.failureReason)
            put("inserted_at_ms", System.currentTimeMillis())
        }
        db.insertWithOnConflict(TABLE_TASKS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        pruneOldRows(db)
        _entries.value = loadAllFromDisk()
    }

    @Synchronized
    override fun clear() {
        writableDatabase.delete(TABLE_TASKS, null, null)
        _entries.value = emptyList()
    }

    private fun pruneOldRows(db: SQLiteDatabase) {
        db.execSQL(
            """
            DELETE FROM $TABLE_TASKS WHERE task_id NOT IN (
                SELECT task_id FROM $TABLE_TASKS ORDER BY inserted_at_ms DESC LIMIT ?
            )
            """.trimIndent(),
            arrayOf(maxEntries.toString()),
        )
    }

    private fun loadAllFromDisk(): List<TaskHistoryEntry> {
        val result = mutableListOf<TaskHistoryEntry>()
        runCatching {
            readableDatabase.rawQuery(
                """
                SELECT task_id, command_summary, language_tag, status, step_summaries_json,
                       timestamp_iso, verification_note, verified, failure_reason
                FROM $TABLE_TASKS
                ORDER BY inserted_at_ms DESC
                LIMIT ?
                """.trimIndent(),
                arrayOf(maxEntries.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val stepsJson = cursor.getString(4) ?: "[]"
                    val steps = runCatching { json.decodeFromString<List<String>>(stepsJson) }.getOrDefault(emptyList())
                    result.add(
                        TaskHistoryEntry(
                            taskId = cursor.getString(0),
                            commandSummary = cursor.getString(1),
                            languageTag = cursor.getString(2),
                            status = cursor.getString(3),
                            stepSummaries = steps,
                            timestampIso = cursor.getString(5),
                            verificationNote = cursor.getString(6),
                            verified = cursor.getInt(7) == 1,
                            failureReason = if (cursor.isNull(8)) null else cursor.getString(8),
                        ),
                    )
                }
            }
        }
        return result
    }

    companion object {
        private const val DB_NAME = "raaka_history.db"
        private const val DB_VERSION = 1
        private const val TABLE_TASKS = "task_history"
    }
}
