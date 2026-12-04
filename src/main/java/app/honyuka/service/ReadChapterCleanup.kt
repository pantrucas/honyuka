package app.honyuka.service

import android.content.Context
import android.util.Log
import app.honyuka.data.HonyukaPreferences
import app.honyuka.data.HonyukaStorage
import app.honyuka.data.MihonBackupReader

/**
 * Mihon's "Delete after reading" skips Local Source, where the translated chapters live.
 * This applies the same setting to them, using what Mihon's latest automatic backup says
 * was read (backups are made every few hours, so deletion lags reading by that much).
 */
object ReadChapterCleanup {
    private const val TAG = "HonyukaCleanup"

    /** Returns how many translated chapters were deleted. Never throws. */
    fun run(context: Context, preferences: HonyukaPreferences = HonyukaPreferences(context)): Int {
        // Never pull a chapter out from under a running translation.
        if (TranslationService.runStatus.value != null || AutoTranslateWorker.running.value) return 0
        return runCatching {
            val storage = HonyukaStorage(context, preferences)
            val backup = storage.latestMihonBackup() ?: return 0
            val state = context.contentResolver.openInputStream(backup)?.use { MihonBackupReader.read(it) }
                ?: return 0
            storage.deleteReadTranslatedChapters(state).size
        }.onFailure { Log.w(TAG, "Cleanup of read chapters failed", it) }.getOrDefault(0)
    }
}
