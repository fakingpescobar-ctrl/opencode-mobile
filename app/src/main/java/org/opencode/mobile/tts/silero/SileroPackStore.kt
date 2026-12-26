package org.opencode.mobile.tts.silero

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.opencode.mobile.net.FileFetcher
import org.opencode.mobile.stt.ModelDownloader
import org.opencode.mobile.tts.TtsModels
import org.opencode.mobile.tts.silero.text.SileroTextAssets
import java.io.File

/**
 * Скачивание и установка голосового пака `ruvoice-pack-ru.zip` (86 МБ) в
 * приватную папку приложения `filesDir/models/tts/silero-v5_5-ru/`.
 *
 * Сеть и докачка — через общий [FileFetcher], целостность — по sha256 архива
 * ([ModelDownloader.sha256Of]), как у Supertonic и RUAccent. Модель в APK не
 * кладётся: лицензия пака CC BY-NC-SA 4.0, а размер больше самого приложения.
 */
internal object SileroPackStore {
    private const val TAG = "SileroTts"
    private const val DIR_NAME = "silero-v5_5-ru"
    private const val ARCHIVE_NAME = "ruvoice-pack-ru.zip"
    private const val SPACE_HEADROOM = 32L * 1024 * 1024

    fun packDir(context: Context): File = File(TtsModels.root(context), DIR_NAME)

    fun archiveFile(context: Context): File = File(TtsModels.root(context), ARCHIVE_NAME)

    fun isReady(context: Context): Boolean = isReady(packDir(context))

    fun isReady(dir: File): Boolean = SileroPackFiles.REQUIRED_FILES.all { File(dir, it).length() > 0L }

    fun problemOf(context: Context): String? =
        when {
            isReady(context) -> null
            !hasSpace(context) -> "Мало места: нужно ${SileroPackFiles.SIZE_LABEL}"
            else -> "Пак голосов Silero не скачан"
        }

    /** Голоса из манифеста установленного пака; пусто — пака нет или он не читается. */
    fun voices(context: Context): List<String> =
        runCatching { SileroEngine(packDir(context)).manifest().speakers.keys.toList() }
            .getOrDefault(emptyList())

    /** Название/версия пака из манифеста (например «Штатные голоса Silero v5.5»); null — пака нет. */
    fun title(context: Context): String? =
        runCatching { SileroEngine(packDir(context)).manifest().title }.getOrNull()

    /** Занято паком и данными препроцессора на диске (байты), для инфо-строки в настройках. */
    fun packBytes(context: Context): Long =
        listOf(packDir(context), SileroTextAssets.dir(context)).fold(0L) { total, dir ->
            if (!dir.exists()) {
                total
            } else {
                total + dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }
        }

    private fun hasSpace(context: Context): Boolean =
        ModelDownloader.freeBytes(context) > SileroPackFiles.ARCHIVE_BYTES * 2 + SPACE_HEADROOM

    /**
     * Гарантирует, что пак лежит на диске и разобран. Уже установленный пак
     * сеть не трогает. [onProgress] получает (скачано, всего) по байтам архива.
     */
    suspend fun ensure(
        context: Context,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
    ): SileroPackSpec =
        withContext(Dispatchers.IO) {
            val dir = packDir(context)
            if (!isReady(dir)) install(context, onProgress)
            SileroEngine(dir).manifest()
        }

    private fun install(
        context: Context,
        onProgress: (done: Long, total: Long) -> Unit,
    ) {
        if (!hasSpace(context)) error("Мало свободного места: нужно ${SileroPackFiles.SIZE_LABEL}")
        val archive = archiveFile(context)
        val total = SileroPackFiles.ARCHIVE_BYTES
        if (archive.length() != total || ModelDownloader.sha256Of(archive) != SileroPackFiles.ARCHIVE_SHA256) {
            archive.delete()
            FileFetcher.fetch(SileroPackFiles.URL, archive) { written -> onProgress(written, total) }
        }
        val got = ModelDownloader.sha256Of(archive)
        if (got != SileroPackFiles.ARCHIVE_SHA256) {
            archive.delete()
            Log.e(TAG, "sha256 пака Silero не совпал: $got")
            error("Пак голосов Silero повреждён при скачивании. Попробуйте ещё раз.")
        }
        SileroPackInstaller.unpack(archive, packDir(context))
        archive.delete()
        Log.i(TAG, "пак Silero установлен: ${packDir(context).absolutePath}")
    }
}
