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

    /** Под каким паком собран текущий [synth]: чужой id пересобирает движок. */
    @Volatile
    private var synthPack: String? = null

    /** Ручка на рантайм [synth], чтобы выгрузить тройку при смене пака. */
    @Volatile
    private var runtime: SileroRuntime? = null

    fun run(
        context: Context,
        text: String,
        voice: String,
        speed: Float = 1f,
        packId: String? = null,
    ): JSONObject {
        val result = synthesize(context, text, voice, speed, packId)
        SileroStats.record(System.currentTimeMillis(), voice, result)
        val file = File(context.filesDir, WAV_NAME)
        SileroWav.write(file, result.samples, result.sampleRate)
        return JSONObject()
            .put("ok", true)
            .put("ms", result.ms)
            .put("samples", result.samples.size)
            .put("sampleRate", result.sampleRate)
            .put("rtf", result.rtf)
            .put("voice", voice)
            .put("speed", speed)
            .put("pack", synthPack)
            .put("modelText", result.modelText)
            .put("file", file.path)
    }

    /** Синтез фразы общим движком (с препроцессором); статистика и WAV — в [run]. */
    fun synthesize(
        context: Context,
        text: String,
        voice: String,
        speed: Float = 1f,
        packId: String? = null,
    ): SileroSynth.Result = obtain(context, packId).synthesize(text, voice, speed)

    /** Общий движок синтеза (для [SpeechFactory] и самотеста). */
    internal fun engine(
        context: Context,
        packId: String? = null,
    ): SileroSynth = obtain(context, packId)

    /**
     * Выгрузить тройку, если она собрана под пак [packId] (или под любым при
     * `null`): освобождает ~350–500 МБ RAM до следующего синтеза. Движок
     * пересоберётся лениво под выбранный пак.
     */
    fun releaseIfPack(packId: String? = null) {
        synchronized(lock) {
            if (packId == null || synthPack == packId) closeCurrent()
        }
    }

    fun failure(
        reason: String,
        voice: String,
    ): JSONObject =
        JSONObject()
            .put("ok", false)
            .put("reason", reason)
            .put("voice", voice)

    private fun obtain(
        context: Context,
        packId: String?,
    ): SileroSynth {
        val wantPack = SileroPacks.byId(packId ?: SileroPackStore.selected(context).id).id
        synth?.takeIf { synthPack == wantPack }?.let { return it }
        synchronized(lock) {
            synth?.takeIf { synthPack == wantPack }?.let { return it }
            closeCurrent()
            synth = create(context, SileroPacks.byId(wantPack))
            synthPack = wantPack
            return synth!!
        }
    }

    /** Выгрузить прежнюю тройку до сборки новой: две одновременно не влезают. */
    private fun closeCurrent() {
        runtime?.let { current -> runCatching { current.close() } }
        runtime = null
        synth = null
        synthPack = null
    }

    private fun create(
        context: Context,
        def: SileroPackDef,
    ): SileroSynth {
        val spec = runBlocking { SileroPackStore.ensure(context, def) }
        val loaded = SileroRuntime.load(SileroPackStore.packDir(context, def))
        runtime = loaded
        val text = SileroTextRuntime.shared(context)
        return SileroSynth(loaded, spec, preprocessor = text)
    }
}
