package org.opencode.mobile.tts.silero.text

import android.content.Context
import java.io.File

/**
 * Где лежат данные препроцессора Silero v5.5_ru: `stress.bin`, `accentor.ptl`,
 * `homo.ptl`, `morph.bin`, `hard_e.txt`, `emoji_ru.tsv`, `symbols_ru.tsv`.
 *
 * Это ассеты из штатного приложения RuVoice (CC BY-NC-SA 4.0), они не входят
 * в наш APK: распакованы в приватную папку приложения рядом с голосовым паком
 * (`filesDir/models/tts/silero-v5_5-ru/text/`). Путь можно переопределить
 * через [configure] (например, из теста).
 */
object SileroTextAssets {
    private const val DEFAULT_DIR = "models/tts/silero-v5_5-ru/text"

    @Volatile
    private var configured: File? = null

    fun configure(dir: File) {
        configured = dir
    }

    fun dir(context: Context): File = configured ?: File(context.filesDir, DEFAULT_DIR)

    fun file(
        context: Context,
        name: String,
    ): File = File(dir(context), name)
}
