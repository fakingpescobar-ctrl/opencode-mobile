package org.opencode.mobile.tts.silero

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.opencode.mobile.net.FileFetcher
import org.opencode.mobile.stt.ModelDownloader
import org.opencode.mobile.tts.TtsConfig
import org.opencode.mobile.tts.TtsModels
import java.io.File

/**
 * Скачивание и установка голосовых паков Silero (RuVoice) в приватную папку
 * приложения `filesDir/models/tts/<dirName>/`.
 *
 * Сеть и докачка — через общий [FileFetcher], целостность — по sha256 архива
 * ([ModelDownloader.sha256Of]), как у Supertonic и RUAccent. Модели в APK не
 * кладутся: лицензии паков несовместимы с распространением в приложении, а
 * размер больше самого приложения. Какой пак выбран — читается из prefs
 * ([TtsConfig.KEY_SILERO_PACK]); у каждого пака своя папка, поэтому
 * переключение набора не перекачивает уже установленный.
 */
internal object SileroPackStore {
    private const val TAG = "SileroTts"
    private const val SPACE_HEADROOM = 32L * 1024 * 1024

    /** Выбранный в настройках пак; неизвестный id откатывается на штатный. */
    fun selected(context: Context): SileroPackDef {
        val prefs = context.applicationContext.getSharedPreferences(TtsConfig.PREFS, Context.MODE_PRIVATE)
        return SileroPacks.byId(prefs.getString(TtsConfig.KEY_SILERO_PACK, null))
    }

    fun packDir(
        context: Context,
        def: SileroPackDef,
    ): File = File(TtsModels.root(context), def.dirName)

    fun archiveFile(
        context: Context,
        def: SileroPackDef,
    ): File = File(TtsModels.root(context), def.archiveName)

    fun isReady(
        context: Context,
        def: SileroPackDef,
    ): Boolean = isReady(packDir(context, def))

    fun isReady(dir: File): Boolean = SileroPackFiles.REQUIRED_FILES.all { File(dir, it).length() > 0L }

    fun problemOf(
        context: Context,
        def: SileroPackDef,
    ): String? =
        when {
            isReady(context, def) -> null
            !hasSpace(context, def) -> "Мало места: нужно ${def.sizeLabel}"
            else -> "Пак голосов Silero не скачан"
        }

    private fun hasSpace(
        context: Context,
        def: SileroPackDef,
    ): Boolean = ModelDownloader.freeBytes(context) > def.archiveBytes * 2 + SPACE_HEADROOM

    /**
     * Гарантирует, что пак [def] лежит на диске и разобран. Уже установленный пак
     * сеть не трогает. [onProgress] получает (скачано, всего) по байтам архива.
     */
    suspend fun ensure(
        context: Context,
        def: SileroPackDef,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
    ): SileroPackSpec =
        withContext(Dispatchers.IO) {
            val dir = packDir(context, def)
            if (!isReady(dir)) install(context, def, onProgress)
            SileroEngine(dir).manifest()
        }

    private fun install(
        context: Context,
        def: SileroPackDef,
        onProgress: (done: Long, total: Long) -> Unit,
    ) {
        if (!hasSpace(context, def)) error("Мало свободного места: нужно ${def.sizeLabel}")
        val archive = archiveFile(context, def)
        val total = def.archiveBytes
        if (archive.length() != total || ModelDownloader.sha256Of(archive) != def.archiveSha256) {
            archive.delete()
            FileFetcher.fetch(def.url, archive) { written -> onProgress(written, total) }
        }
        val got = ModelDownloader.sha256Of(archive)
        if (got != def.archiveSha256) {
            archive.delete()
            Log.e(TAG, "sha256 пака Silero не совпал: $got")
            error("Пак голосов Silero повреждён при скачивании. Попробуйте ещё раз.")
        }
        SileroPackInstaller.unpack(archive, packDir(context, def))
        archive.delete()
        Log.i(TAG, "пак Silero установлен: ${packDir(context, def).absolutePath}")
    }
}
