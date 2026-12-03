@file:Suppress("MagicNumber")

package org.opencode.mobile.tts

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.opencode.mobile.net.FileFetcher
import org.opencode.mobile.stt.ModelDownloader
import java.io.File

/**
 * Скачивание пакета Qwen3-TTS G4 из отдельного GitHub-релиза.
 *
 * Тот же приём, что у [TtsModelDownloader]: докачка через `.part`, сверка
 * sha256 каждого файла, маркер `.ok` только после всех. Файл, скачанный
 * на 99%, «готовым» не считается.
 */
internal object Qwen3G4ModelDownloader {
    private const val TAG = "Qwen3G4"
    private const val FREE_HEADROOM = 128L * 1024 * 1024

    val TOTAL_BYTES: Long get() = Qwen3G4Models.TOTAL_BYTES

    fun sizeLabel(): String = Qwen3G4Models.sizeLabel()

    fun dir(context: Context): File = Qwen3G4Models.dir(context)

    fun isReady(context: Context): Boolean = Qwen3G4Models.isReady(dir(context))

    fun bytesOnDisk(context: Context): Long = Qwen3G4Models.bytesOnDisk(context)

    fun problemOf(context: Context): String? =
        when {
            isReady(context) -> null
            ModelDownloader.freeBytes(context) <= TOTAL_BYTES + FREE_HEADROOM -> "Мало места: нужно ${sizeLabel()}"
            else -> "Модель Qwen3-TTS G4 не скачана"
        }

    suspend fun download(
        context: Context,
        onProgress: (done: Long, total: Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        if (ModelDownloader.freeBytes(context) <= TOTAL_BYTES + FREE_HEADROOM) {
            error("Мало свободного места: нужно ${sizeLabel()}")
        }
        val d = dir(context)
        var done = 0L
        for (file in Qwen3G4Models.FILES) {
            val target = File(d, file.localName)
            if (target.isFile && target.length() == file.bytes) {
                makeLoadable(target)
                done += file.bytes
                onProgress(done, TOTAL_BYTES)
                continue
            }
            FileFetcher.fetch(Qwen3G4Models.BASE + file.urlName, target) { written ->
                onProgress(done + written, TOTAL_BYTES)
            }
            val got = ModelDownloader.sha256Of(target)
            if (got != file.sha256) {
                target.delete()
                Log.e(TAG, "sha256 не совпал: ${file.localName}, получено ${got ?: "нет"}")
                error("Qwen3-TTS G4 повреждён при скачивании: ${file.localName}. Попробуйте ещё раз.")
            }
            makeLoadable(target)
            done += file.bytes
            onProgress(done, TOTAL_BYTES)
        }
        Qwen3G4Models.okMarker(d).writeText(Qwen3G4Models.DEFAULT_MODEL)
        Qwen3G4Tts.resetLoadAttempt()
        val cfg = TtsConfig.read(context)
        if (cfg.engine == TtsEngine.Off) {
            TtsConfig.save(
                context,
                cfg.copy(
                    engine = TtsEngine.Qwen3G4,
                    qwenModel = Qwen3G4Models.DEFAULT_MODEL,
                ),
            )
        }
        TtsNarrator.reconfigure(context)
        Log.i(TAG, "пакет Qwen3-TTS G4 готов: ${d.absolutePath}, ${bytesOnDisk(context)} б")
    }

    private fun makeLoadable(file: File) {
        val ok = file.setReadable(true, false) && file.setExecutable(true, false)
        if (!ok) Log.w(TAG, "не выставил права на ${file.name}")
    }
}
