package app.honyuka.service

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.honyuka.data.HonyukaPreferences
import app.honyuka.data.HonyukaStorage
import app.honyuka.model.ChapterEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Chapters queued for Claude Code (engine CLAUDE). The runner in Termux translates them and
 * leaves a note in `honyuka-claude/listos/`; this object finishes those chapters (leftover
 * check + export) and keeps a light 2-minute check alive while requests are pending.
 */
object ClaudeInbox {
    private const val TAG = "HonyukaClaude"
    private const val POLL = "claude-poll"
    private const val POLL_MINUTES = 2L
    private val lock = Mutex()

    /** Finishes every chapter Claude has delivered. Returns the finished chapters. */
    suspend fun collect(context: Context): List<ChapterEntry> = lock.withLock {
        val preferences = HonyukaPreferences(context)
        val storage = HonyukaStorage(context, preferences)
        val done = withContext(Dispatchers.IO) { storage.claudeNames(HonyukaStorage.CLAUDE_DONE) }
        if (done.isEmpty()) return@withLock emptyList()
        val chapters = withContext(Dispatchers.IO) { storage.scanChapters() }
            .filter { storage.claudeFileName(it) in done }
        val translator = ChapterTranslator(context)
        val finished = mutableListOf<ChapterEntry>()
        val warnings = mutableListOf<String>()
        for (chapter in chapters) {
            runCatching { translator.finishFromClaude(chapter) }
                .onSuccess { outcome ->
                    finished += chapter
                    if (outcome.untranslatedBlocks > 0) {
                        warnings += "${chapter.chapterDisplayName}: ${outcome.untranslatedBlocks} " +
                            "of ${outcome.totalBlocks} bubbles left untranslated"
                    }
                }
                .onFailure { Log.w(TAG, "Could not finish ${chapter.storageKey}", it) }
        }
        if (finished.isNotEmpty()) {
            val text = buildString {
                append("Claude tradujo ${finished.size} capítulo")
                if (finished.size > 1) append("s")
                append(": ")
                append(
                    finished.groupBy { it.mangaName }.entries.joinToString("; ") { (manga, list) ->
                        "$manga ${list.joinToString(", ") { AutoTranslateWorker.shortChapterName(it.chapterDisplayName) }}"
                    },
                )
                if (warnings.isNotEmpty()) append("\n").append(warnings.joinToString("\n"))
            }
            AutoTranslateWorker.record(context, text, notify = true)
        }
        finished
    }

    /** Checks for Claude's results in [POLL_MINUTES] minutes (keeps an already planned check). */
    fun schedulePoll(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        val request = OneTimeWorkRequestBuilder<ClaudePollWorker>()
            .setInitialDelay(POLL_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(POLL, policy, request)
    }

    /**
     * Short status per chapter file name for the chapter list, e.g. "Claude: traduciendo",
     * "Claude: sin cupo hasta 15:00". Only chapters with a pending request appear.
     */
    fun statuses(storage: HonyukaStorage): Map<String, String> {
        val requests = storage.claudeNames(HonyukaStorage.CLAUDE_REQUESTS)
        if (requests.isEmpty()) return emptyMap()
        val done = storage.claudeNames(HonyukaStorage.CLAUDE_DONE)
        val withStatus = storage.claudeNames(HonyukaStorage.CLAUDE_STATUS)
        return requests.associateWith { name ->
            if (name in done) return@associateWith "Claude: listo, armando…"
            if (name !in withStatus) return@associateWith "Claude: en cola"
            val status = storage.readClaudeFile(HonyukaStorage.CLAUDE_STATUS, name)
                ?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
            val state = status?.get("estado")?.jsonPrimitive?.contentOrNull
            when (state) {
                "traduciendo", "revisando" -> {
                    val account = status["cuenta"]?.jsonPrimitive?.contentOrNull
                    "Claude: $state" + (account?.let { " ($it)" } ?: "")
                }
                "esperando" -> {
                    val until = status["hasta"]?.jsonPrimitive?.longOrNull
                    "Claude: sin cupo" + (until?.let { " hasta " + SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it)) } ?: "")
                }
                "error" -> "Claude: error — " + (status["detalle"]?.jsonPrimitive?.contentOrNull ?: "ver registro")
                else -> "Claude: en cola"
            }
        }
    }
}

/** The 2-minute check while chapters wait for Claude. Re-plans itself until the queue is empty. */
class ClaudePollWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val storage = HonyukaStorage(applicationContext, HonyukaPreferences(applicationContext))
        if (TranslationService.runStatus.value == null && !AutoTranslateWorker.running.value) {
            runCatching { ClaudeInbox.collect(applicationContext) }
                .onFailure { Log.w("HonyukaClaude", "Collect failed", it) }
        }
        val pending = withContext(Dispatchers.IO) { storage.claudeNames(HonyukaStorage.CLAUDE_REQUESTS) }
        // APPEND_OR_REPLACE: this worker is still running, so KEEP would drop the next check.
        if (pending.isNotEmpty()) ClaudeInbox.schedulePoll(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }
}
