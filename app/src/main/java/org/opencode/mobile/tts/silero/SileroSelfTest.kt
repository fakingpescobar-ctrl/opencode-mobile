package org.opencode.mobile.tts.silero

import android.content.Context
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File

/**
 * Скрытый тестовый движок этапа 1: синтез фразы в WAV без UI.
 *
 * Вызывается мостом (`GET /v1/tts/silero-test?text=...`) и возвращает JSON с
 * временем синтеза и RTF. Пак при первом вызове скачивается и распаковывается,
 * тройка моделей держится в процессе до [close].
 */
internal object SileroSelfTest {
    const val DEFAULT_TEXT = "Проверка синтеза. Замок на Дону."
    private const val WAV_NAME = "silero-test.wav"

    private val lock = Any()

    @Volatile
    private var synth: SileroSynth? = null

    fun run(
        context: Context,
        text: String,
        voice: String,
    ): JSONObject {
        val engine = obtain(context)
        val result = engine.synthesize(text, voice)
        val file = File(context.filesDir, WAV_NAME)
        SileroWav.write(file, result.samples, result.sampleRate)
        return JSONObject()
            .put("ok", true)
            .put("ms", result.ms)
            .put("samples", result.samples.size)
            .put("sampleRate", result.sampleRate)
            .put("rtf", result.rtf)
            .put("voice", voice)
            .put("modelText", result.modelText)
            .put("file", file.path)
    }

    fun failure(
        reason: String,
        voice: String,
    ): JSONObject =
        JSONObject()
            .put("ok", false)
            .put("reason", reason)
            .put("voice", voice)

    private fun obtain(context: Context): SileroSynth =
        synth ?: synchronized(lock) {
            synth ?: create(context).also { synth = it }
        }

    private fun create(context: Context): SileroSynth {
        val spec = runBlocking { SileroPackStore.ensure(context) }
        val runtime = SileroRuntime.load(SileroPackStore.packDir(context))
        val text = SileroTextRuntime.shared(context)
        return SileroSynth(runtime, spec, preprocessor = text)
    }
}
