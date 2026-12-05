package org.opencode.mobile.tts

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.opencode.mobile.net.FileFetcher
import org.opencode.mobile.stt.ModelDownloader
import java.io.File

/**
 * Скачивание опционального RUAccent (ударения/омографы) для русского TTS.
 *
 * В APK не входит: веса ~501 МБ. Качается по кнопке в диагностике, по образцу
 * [TtsModelDownloader]. Файлы берём из HF `ruaccent/accentuator` по закреплённой
 * ревизии, с проверкой точного размера и sha256 каждого файла. Без компонента
 * Supertonic работает как раньше.
 */
internal object RuAccentModelDownloader {
    private const val TAG = "RuAccentDL"
    private const val BASE =
        "https://huggingface.co/${RuAccentModels.REPO}/resolve/${RuAccentModels.REVISION}/"

    /** Запас под .part/докачку. */
    private const val FREE_HEADROOM = 64L * 1024L * 1024L
    private const val MB = 1024.0 * 1024.0

    fun isReady(context: Context): Boolean = RuAccentModels.isReady(context)

    fun bytesOnDisk(context: Context): Long = RuAccentModels.usedBytes(context)

    fun sizeLabel(): String = "%.0f МБ".format(RuAccentModels.TOTAL_BYTES / MB)

    fun problemOf(context: Context): String? {
        if (isReady(context)) return null
        if (!freeSpaceOk(context)) return "Мало места: нужно ${sizeLabel()}"
        return RuAccentModels.problemOf(context) ?: "RUAccent не скачан"
    }

    /** Удалить скачанный компонент. Озвучка продолжит работать без ударений. */
    fun delete(context: Context) {
        runCatching { RuAccentModels.root(context).deleteRecursively() }
        RuAccentPreprocessor.resetLoadAttempt()
        RuAccentPreprocessor.release()
        Log.i(TAG, "ruaccent удалён")
    }

    private fun freeSpaceOk(context: Context): Boolean =
        ModelDownloader.freeBytes(context) > RuAccentModels.TOTAL_BYTES + FREE_HEADROOM

    suspend fun download(
        context: Context,
        onProgress: (done: Long, total: Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        if (!freeSpaceOk(context)) error("Мало свободного места: нужно ${sizeLabel()}")
        val baseDir = RuAccentModels.dir(context)
        var done = 0L
        val total = RuAccentModels.TOTAL_BYTES
        for (file in RuAccentModels.REQUIRED_FILES) {
            val target = File(baseDir, file.name)
            target.parentFile?.mkdirs()
            if (target.isFile && target.length() == file.bytes) {
                verifySha(target, file)
                done += file.bytes
                onProgress(done, total)
                continue
            }
            FileFetcher.fetch(BASE + file.name, target) { written -> onProgress(done + written, total) }
            if (target.length() != file.bytes) {
                target.delete()
                error("Размер не совпал: ${file.name} (${target.length()} != ${file.bytes})")
            }
            verifySha(target, file)
            done += file.bytes
            onProgress(done, total)
        }
        RuAccentPreprocessor.resetLoadAttempt()
        // После скачивания включаем ударения автоматически — компонент уже есть,
        // ручных шагов быть не должно. Пользователь может выключить тумблером.
        RuAccentPreprocessor.setApplyStress(context, true)
        // Подхватить на лету: нарратор пересоберёт цепочку, препроцессор лениво загрузится.
        TtsNarrator.reconfigure(context)
        Log.i(TAG, "RUAccent готов: ${baseDir.absolutePath}, ${bytesOnDisk(context)} б")
    }

    private fun verifySha(target: File, file: TtsModelFile) {
        val expected = file.sha256
        if (expected.isBlank() || expected == "TODO_SHA256") return
        val got = ModelDownloader.sha256Of(target)
        if (got != expected) {
            target.delete()
            Log.e(TAG, "sha256 не совпал: ${file.name}, получено ${got ?: "нет"}")
            error("Файл повреждён при скачивании: ${file.name}. Попробуйте ещё раз.")
        }
    }
}
