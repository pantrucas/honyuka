package app.honyuka.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import app.honyuka.MainActivity
import app.honyuka.R
import app.honyuka.model.ChapterEntry
import app.honyuka.model.RunStatus
import app.honyuka.model.LocalBackend
import app.honyuka.model.LocalModel
import app.honyuka.model.SourceLanguage
import app.honyuka.model.TargetLanguage
import app.honyuka.model.TranslationEngine
import app.honyuka.translation.TranslationStop
import app.honyuka.translation.TranslationStoppedException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class TranslationService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var translationJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            requestStop()
            return START_NOT_STICKY
        }
        val chapter = intent?.toChapterEntry()
        if (chapter == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val sourceLang = intent.getStringExtra(EXTRA_SOURCE_LANG)
            ?.let { name -> SourceLanguage.entries.firstOrNull { it.name == name } }
            ?: SourceLanguage.JAPANESE
        val targetLang = intent.getStringExtra(EXTRA_TARGET_LANG)
            ?.let { name -> TargetLanguage.entries.firstOrNull { it.name == name } }
            ?: TargetLanguage.ENGLISH
        val engine = intent.getStringExtra(EXTRA_ENGINE)
            ?.let { name -> TranslationEngine.entries.firstOrNull { it.name == name } }
            ?: TranslationEngine.GEMINI
        val geminiApiKey = intent.getStringExtra(EXTRA_GEMINI_API_KEY).orEmpty()
        val geminiModelName = intent.getStringExtra(EXTRA_GEMINI_MODEL) ?: ""
        val deepLApiKey = intent.getStringExtra(EXTRA_DEEPL_API_KEY) ?: ""
        val localModel = intent.getStringExtra(EXTRA_LOCAL_MODEL)
            ?.let { name -> LocalModel.entries.firstOrNull { it.name == name } }
            ?: LocalModel.DEFAULT
        val localBackend = intent.getStringExtra(EXTRA_LOCAL_BACKEND)
            ?.let { name -> LocalBackend.entries.firstOrNull { it.name == name } }
            ?: LocalBackend.AUTO
        val googleFallback = intent.getBooleanExtra(EXTRA_GOOGLE_FALLBACK, false)
        val rerenderOnly = intent.getBooleanExtra(EXTRA_RERENDER_ONLY, false)
        val fromScratch = intent.getBooleanExtra(EXTRA_FROM_SCRATCH, false)
        val isConfirmed = intent.getBooleanExtra(EXTRA_CONFIRMED, false)
        val reviewOnly = intent.getBooleanExtra(EXTRA_REVIEW_ONLY, false)

        startForeground(NOTIFICATION_ID, buildNotification(
            when { rerenderOnly -> "Re-rendering…"; reviewOnly -> "Reviewing…"; else -> "Starting…" },
            chapter.chapterDisplayName, 0,
        ))

        translationJob?.cancel()
        TranslationStop.reset()
        currentChapter = chapter
        runStatus.value = RunStatus(
            chapterKey = chapter.storageKey,
            chapterName = chapter.chapterDisplayName,
            title = when { rerenderOnly -> "Re-rendering"; reviewOnly -> "Reviewing"; else -> "Starting" },
            detail = "Getting ready",
            progress = 0f,
            startedAtMs = System.currentTimeMillis(),
        )
        translationJob = scope.launch {
            runTranslation(
                chapter, sourceLang, targetLang, engine, geminiApiKey, geminiModelName, deepLApiKey,
                localModel, localBackend, googleFallback, rerenderOnly, isConfirmed, fromScratch, reviewOnly,
            )
        }

        return START_NOT_STICKY
    }

    private suspend fun runTranslation(
        chapter: ChapterEntry,
        sourceLanguage: SourceLanguage,
        targetLanguage: TargetLanguage,
        translationEngine: TranslationEngine,
        geminiApiKey: String,
        geminiModelName: String,
        deepLApiKey: String,
        localModel: LocalModel,
        localBackend: LocalBackend,
        googleFallback: Boolean,
        rerenderOnly: Boolean,
        isConfirmed: Boolean,
        fromScratch: Boolean = false,
        reviewOnly: Boolean = false,
    ) {
        val settings = TranslationSettings(
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
            engine = translationEngine,
            geminiApiKey = geminiApiKey,
            geminiModelName = geminiModelName,
            deepLApiKey = deepLApiKey,
            localModel = localModel,
            localBackend = localBackend,
            googleFallback = googleFallback,
        )
        try {
            val outcome = ChapterTranslator(this).run(
                chapter = chapter,
                settings = settings,
                rerenderOnly = rerenderOnly,
                fromScratch = fromScratch,
                reviewOnly = reviewOnly,
                requireConfirmation = !isConfirmed,
                onChunkSaved = { done, total ->
                    runStatus.update { status ->
                        status?.copy(
                            chunksDone = done,
                            chunksTotal = total,
                            chunksStartedAtMs = status.chunksStartedAtMs.takeIf { it > 0 }
                                ?: System.currentTimeMillis(),
                        )
                    }
                },
            ) { title, detail, progress ->
                updateNotification(title, detail, (progress * 100).toInt())
                broadcastProgress(chapter, title, detail, progress)
            }
            when (outcome) {
                is ChapterRunOutcome.NeedsConfirmation -> {
                    sendBroadcast(Intent(ACTION_REQUIRE_CONFIRMATION).apply {
                        setPackage(packageName)
                        putExtra(EXTRA_STORAGE_KEY, chapter.storageKey)
                        putExtra(EXTRA_CHUNK_COUNT, outcome.chunks)
                        putExtra(EXTRA_BLOCK_COUNT, outcome.blocks)
                    })
                }
                is ChapterRunOutcome.SentToClaude -> {
                    val text = "$SENT_TO_CLAUDE: aparecerá traducido en unos minutos."
                    showResult("Enviado a Claude", "${chapter.chapterDisplayName}: $text")
                    broadcastResult(chapter, success = true, warning = text)
                }
                is ChapterRunOutcome.Completed -> {
                    val warning = outcome.warning
                    if (warning == null) {
                        showResult("Completed ✓", chapter.chapterDisplayName)
                    } else {
                        showResult("Completed with warnings", "${chapter.chapterDisplayName}: $warning")
                    }
                    broadcastResult(chapter, success = true, warning = warning)
                }
            }
        } catch (e: TranslationStoppedException) {
            showResult("Stopped", "${chapter.chapterDisplayName}: ${e.message.orEmpty()}")
            broadcastResult(chapter, success = false, error = e.message)
        } catch (e: Exception) {
            Log.e(TAG, "Translation failed for ${chapter.storageKey}", e)
            showResult("Translation failed", "${chapter.chapterDisplayName}: ${e.message ?: "Unknown error"}")
            broadcastResult(chapter, success = false, error = e.message)
        } finally {
            runStatus.value = null
            currentChapter = null
            stopSelf()
        }
    }

    private fun requestStop() {
        if (runStatus.value == null) {
            stopSelf()
            return
        }
        TranslationStop.request()
        runStatus.update { it?.copy(stopping = true, detail = "Stopping…") }
        updateNotification("Stopping…", currentChapter?.chapterDisplayName.orEmpty(), 0)
    }

    /**
     * The final outcome goes in its own notification: the progress one is removed together with
     * the service, which used to wipe the error message before anyone could read it.
     */
    private fun showResult(title: String, detail: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val tapIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 2, tapIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        nm.notify(
            RESULT_NOTIFICATION_ID,
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(detail)
                .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build(),
        )
    }

    private fun updateNotification(title: String, detail: String, progress: Int) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(title, detail, progress))
    }

    private fun buildNotification(title: String, detail: String, progress: Int): Notification {
        val tapIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, tapIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, TranslationService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val running = progress in 0..99 && runStatus.value?.stopping != true
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .apply { if (running && runStatus.value != null) addAction(0, "Stop", stopIntent) }
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .setOngoing(progress < 100)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress.coerceIn(0, 100), false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
    }

    private fun broadcastProgress(chapter: ChapterEntry, title: String, detail: String, progress: Float) {
        runStatus.update { status ->
            status?.copy(title = title, detail = if (status.stopping) "Stopping…" else detail, progress = progress)
        }
        sendBroadcast(Intent(ACTION_PROGRESS).apply {
            setPackage(packageName)
            putExtra(EXTRA_STORAGE_KEY, chapter.storageKey)
            putExtra(EXTRA_PROGRESS_TITLE, title)
            putExtra(EXTRA_PROGRESS_DETAIL, detail)
            putExtra(EXTRA_PROGRESS_VALUE, progress)
        })
    }

    private fun broadcastResult(
        chapter: ChapterEntry,
        success: Boolean,
        error: String? = null,
        warning: String? = null,
    ) {
        sendBroadcast(Intent(ACTION_RESULT).apply {
            setPackage(packageName)
            putExtra(EXTRA_STORAGE_KEY, chapter.storageKey)
            putExtra(EXTRA_RESULT_SUCCESS, success)
            if (error != null) putExtra(EXTRA_RESULT_ERROR, error)
            if (warning != null) putExtra(EXTRA_RESULT_WARNING, warning)
        })
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Translation Progress",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shows translation progress for manga chapters"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TranslationService"
        private const val CHANNEL_ID = "honyuka_translation"
        private const val NOTIFICATION_ID = 42
        private const val RESULT_NOTIFICATION_ID = 43

        const val ACTION_PROGRESS = "app.honyuka.TRANSLATION_PROGRESS"
        const val ACTION_RESULT = "app.honyuka.TRANSLATION_RESULT"
        const val SENT_TO_CLAUDE = "Enviado a Claude"
        const val ACTION_REQUIRE_CONFIRMATION = "app.honyuka.TRANSLATION_REQUIRE_CONFIRMATION"
        const val ACTION_STOP = "app.honyuka.TRANSLATION_STOP"

        /** Live status of the current run (null when idle). Same process as the UI. */
        val runStatus = MutableStateFlow<RunStatus?>(null)

        @Volatile
        private var currentChapter: ChapterEntry? = null

        /** Stops the running translation (from the in-app Stop button). */
        fun stop(context: Context) {
            context.startService(Intent(context, TranslationService::class.java).setAction(ACTION_STOP))
        }
        const val EXTRA_STORAGE_KEY = "storage_key"
        const val EXTRA_PROGRESS_TITLE = "progress_title"
        const val EXTRA_PROGRESS_DETAIL = "progress_detail"
        const val EXTRA_PROGRESS_VALUE = "progress_value"
        const val EXTRA_RESULT_SUCCESS = "result_success"
        const val EXTRA_RESULT_ERROR = "result_error"
        const val EXTRA_RESULT_WARNING = "result_warning"
        const val EXTRA_CHUNK_COUNT = "chunk_count"
        const val EXTRA_BLOCK_COUNT = "block_count"

        private const val EXTRA_SOURCE_NAME = "source_name"
        private const val EXTRA_MANGA_NAME = "manga_name"
        private const val EXTRA_CHAPTER_DISPLAY = "chapter_display"
        private const val EXTRA_CHAPTER_BASE = "chapter_base"
        private const val EXTRA_CHAPTER_URI = "chapter_uri"
        private const val EXTRA_THUMBNAIL_URI = "thumbnail_uri"
        private const val EXTRA_IS_CBZ = "is_cbz"
        private const val EXTRA_TRANSLATED = "translated"
        private const val EXTRA_SOURCE_LANG = "source_lang"
        private const val EXTRA_TARGET_LANG = "target_lang"
        private const val EXTRA_ENGINE = "engine"
        private const val EXTRA_GEMINI_API_KEY = "gemini_api_key"
        private const val EXTRA_GEMINI_MODEL = "gemini_model"
        private const val EXTRA_DEEPL_API_KEY = "deepl_api_key"
        private const val EXTRA_LOCAL_MODEL = "local_model"
        private const val EXTRA_LOCAL_BACKEND = "local_backend"
        private const val EXTRA_GOOGLE_FALLBACK = "google_fallback"
        private const val EXTRA_RERENDER_ONLY = "rerender_only"
        private const val EXTRA_CONFIRMED = "confirmed"
        private const val EXTRA_FROM_SCRATCH = "from_scratch"
        private const val EXTRA_REVIEW_ONLY = "review_only"

        fun buildIntent(
            context: Context,
            chapter: ChapterEntry,
            sourceLanguage: SourceLanguage,
            targetLanguage: TargetLanguage,
            translationEngine: TranslationEngine,
            geminiApiKey: String,
            geminiModelName: String,
            deepLApiKey: String,
            localModel: LocalModel = LocalModel.DEFAULT,
            localBackend: LocalBackend = LocalBackend.AUTO,
            googleFallback: Boolean = false,
            confirmed: Boolean = false,
            fromScratch: Boolean = false,
            reviewOnly: Boolean = false,
        ): Intent {
            return Intent(context, TranslationService::class.java).apply {
                putExtra(EXTRA_SOURCE_NAME, chapter.sourceName)
                putExtra(EXTRA_MANGA_NAME, chapter.mangaName)
                putExtra(EXTRA_CHAPTER_DISPLAY, chapter.chapterDisplayName)
                putExtra(EXTRA_CHAPTER_BASE, chapter.chapterBaseName)
                putExtra(EXTRA_CHAPTER_URI, chapter.chapterUri.toString())
                putExtra(EXTRA_THUMBNAIL_URI, chapter.thumbnailUri?.toString())
                putExtra(EXTRA_IS_CBZ, chapter.isCbz)
                putExtra(EXTRA_TRANSLATED, chapter.translated)
                putExtra(EXTRA_SOURCE_LANG, sourceLanguage.name)
                putExtra(EXTRA_TARGET_LANG, targetLanguage.name)
                putExtra(EXTRA_ENGINE, translationEngine.name)
                putExtra(EXTRA_GEMINI_API_KEY, geminiApiKey)
                putExtra(EXTRA_GEMINI_MODEL, geminiModelName)
                putExtra(EXTRA_DEEPL_API_KEY, deepLApiKey)
                putExtra(EXTRA_LOCAL_MODEL, localModel.name)
                putExtra(EXTRA_LOCAL_BACKEND, localBackend.name)
                putExtra(EXTRA_GOOGLE_FALLBACK, googleFallback)
                putExtra(EXTRA_CONFIRMED, confirmed)
                putExtra(EXTRA_FROM_SCRATCH, fromScratch)
                putExtra(EXTRA_REVIEW_ONLY, reviewOnly)
            }
        }

        fun buildRerenderIntent(
            context: Context,
            chapter: ChapterEntry,
        ): Intent {
            return Intent(context, TranslationService::class.java).apply {
                putExtra(EXTRA_SOURCE_NAME, chapter.sourceName)
                putExtra(EXTRA_MANGA_NAME, chapter.mangaName)
                putExtra(EXTRA_CHAPTER_DISPLAY, chapter.chapterDisplayName)
                putExtra(EXTRA_CHAPTER_BASE, chapter.chapterBaseName)
                putExtra(EXTRA_CHAPTER_URI, chapter.chapterUri.toString())
                putExtra(EXTRA_THUMBNAIL_URI, chapter.thumbnailUri?.toString())
                putExtra(EXTRA_IS_CBZ, chapter.isCbz)
                putExtra(EXTRA_TRANSLATED, chapter.translated)
                putExtra(EXTRA_RERENDER_ONLY, true)
            }
        }

        private fun Intent.toChapterEntry(): ChapterEntry? {
            val sourceName = getStringExtra(EXTRA_SOURCE_NAME) ?: return null
            val mangaName = getStringExtra(EXTRA_MANGA_NAME) ?: return null
            val chapterDisplay = getStringExtra(EXTRA_CHAPTER_DISPLAY) ?: return null
            val chapterBase = getStringExtra(EXTRA_CHAPTER_BASE) ?: return null
            val chapterUri = getStringExtra(EXTRA_CHAPTER_URI)?.let { android.net.Uri.parse(it) } ?: return null
            val thumbnailUri = getStringExtra(EXTRA_THUMBNAIL_URI)?.let { android.net.Uri.parse(it) }
            return ChapterEntry(
                sourceName = sourceName,
                mangaName = mangaName,
                chapterDisplayName = chapterDisplay,
                chapterBaseName = chapterBase,
                chapterUri = chapterUri,
                thumbnailUri = thumbnailUri,
                isCbz = getBooleanExtra(EXTRA_IS_CBZ, false),
                translated = getBooleanExtra(EXTRA_TRANSLATED, false),
            )
        }
    }
}
