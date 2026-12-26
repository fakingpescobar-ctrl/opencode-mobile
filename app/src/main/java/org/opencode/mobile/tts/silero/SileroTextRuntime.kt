package org.opencode.mobile.tts.silero

import android.content.Context
import android.util.Log
import com.facebook.soloader.nativeloader.NativeLoader
import com.facebook.soloader.nativeloader.SystemDelegate
import org.opencode.mobile.tts.silero.text.AssetTable
import org.opencode.mobile.tts.silero.text.Emoji
import org.opencode.mobile.tts.silero.text.HardE
import org.opencode.mobile.tts.silero.text.Layers
import org.opencode.mobile.tts.silero.text.Marks
import org.opencode.mobile.tts.silero.text.Morph
import org.opencode.mobile.tts.silero.text.Normalizer
import org.opencode.mobile.tts.silero.text.RuLayer
import org.opencode.mobile.tts.silero.text.Rules
import org.opencode.mobile.tts.silero.text.SentenceType
import org.opencode.mobile.tts.silero.text.SileroData
import org.opencode.mobile.tts.silero.text.SileroModelCalls
import org.opencode.mobile.tts.silero.text.SileroTextAssets
import org.opencode.mobile.tts.silero.text.Stress
import org.opencode.mobile.tts.silero.text.StressBin
import org.opencode.mobile.tts.silero.text.SymbolNames
import org.opencode.mobile.tts.silero.text.Symbols
import org.opencode.mobile.tts.silero.text.YoDict
import org.pytorch.LiteModuleLoader
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * Текстовый препроцессор Silero v5.5_ru (этап 2): сырой текст → нормализация
 * (числа, сокращения, знаки) → ударения и «ё» (словари stress.bin + акцентор
 * accentor.ptl) → омографы по контексту (homo.ptl) → текст для модели с «+».
 *
 * Данные лежат в [SileroTextAssets] (приватная папка приложения рядом с
 * голосовым паком): `stress.bin`, `accentor.ptl`, `homo.ptl`, `morph.bin`,
 * `hard_e.txt`, `emoji_ru.tsv`, `symbols_ru.tsv`.
 */
internal class SileroTextRuntime private constructor(
    val data: SileroData,
    private val models: SileroModelCalls,
) {
    /**
     * Текст для модели и пометки к нему: конвейер как у RuVoice (`Marks` →
     * `TextLayer.prepare` → `Stress.apply` → `modelEnd`/`dashGlue` → растяжки/онсеты →
     * `Stress.forModel`). Результат содержит «+» перед ударной гласной — его и
     * токенизирует `Symbols.sequence`. Пометки раскладываются по символам входа
     * (`Marks.align`, `SentenceType.typeIds`): логическое ударение `*слово*`
     * (`focus`), паузы `{pause:N}` и знаков (`symbDurs`), темп/высота `{prosody:R:P}`
     * (`rates`/`pitches`) и тип предложения (`typeIds` у паков с `types`).
     */
    fun prepare(
        text: String,
        voice: String,
        spec: SileroPackSpec,
    ): Prepared {
        val rules = Rules()
        val questions = RuLayer.questions(data)
        var marked = if (rules.on("exclaim")) Marks.exclaim(text) else text
        if (rules.on("question") && SentenceType.classify(marked, questions, rules) == GENERAL_QUESTION) {
            marked = Marks.question(marked, verb = questions::verb)
        }
        val marks = Marks.parse(marked, rules.focusLevel)
        val prepared = RuLayer.prepare(marks.text, spec.symbols.allowed, rules)
        val stress = Stress(data, models, emptyMap(), rules, layer = Layers.RU)
        val (accented, endDot) = stress.modelEnd(stress.apply(prepared, marks.text)).let { (t, dot) ->
            (if (spec.types) stress.dashGlue(t) else t) to dot
        }
        val base = spec.bases[voice] ?: voice
        val spoken = stress.stretchShort(accented).let {
            when (base) {
                "aidar" -> stress.yaOnset(it)
                "kseniya", "eugene" -> stress.clusterOnset(it)
                else -> it
            }
        }
        val modelText = stress.forModel(spoken)
        val symbols = symbolsOf(spec.symbols)
        val seqLen = symbols.sequence(modelText).size
        val aligned = Marks.align(marks.words, spoken, seqLen, symbols)
        if (spec.types) stress.dashHold(modelText, aligned.rates, base)
        val sentenceType = SentenceType.classify(marks.text, questions, rules)
        val typeIds = if (spec.types) SentenceType.typeIds(prepared, sentenceType, seqLen, data) else LongArray(seqLen)
        val symbDurs = stress.signPauses(modelText, pauseFrames(symbols, rules)) +
            (if (endDot) mapOf((seqLen - 2).toLong() to 1L) else emptyMap()) +
            aligned.symbDurs +
            stress.abbrevGap(modelText)
        return Prepared(modelText, aligned.rates, aligned.pitches, aligned.focus, symbDurs, typeIds)
    }

    /** Текст для модели и пометки по символам входа (`seq = sos + text + eos`). */
    class Prepared(
        val text: String,
        val rates: FloatArray,
        val pitches: FloatArray,
        val focus: LongArray,
        val symbDurs: Map<Long, Long>,
        val typeIds: LongArray,
    )

    companion object {
        private const val TAG = "SileroTts"
        private const val ACCENTOR = "accentor.ptl"
        private const val HOMO = "homo.ptl"
        private const val STRESS = "stress.bin"
        private const val GENERAL_QUESTION = "general_q"
        private const val COMMA_PAUSE_MS = 100
        private const val DASH_PAUSE_MS = 150

        private fun symbolsOf(spec: SileroSymbols): Symbols =
            Symbols(
                spec.symbols,
                spec.symbolToId,
                spec.sos,
                spec.eos,
                spec.alphabet,
            )

        /** Паузы знаков как у RuVoice: запятая (и «;:» с правилом `pause_semicolon`) — 100 мс, тире — 150 мс. */
        private fun pauseFrames(
            symbols: Symbols,
            rules: Rules,
        ): Map<Char, Long> {
            val out = HashMap<Char, Long>()

            fun pause(
                ms: Int,
                chars: CharArray,
            ) {
                if (ms <= 0) return
                for (c in chars) if (c in symbols.symbolToId) out[c] = Marks.frames(ms)
            }
            pause(COMMA_PAUSE_MS, charArrayOf(','))
            if (rules.on("pause_semicolon")) {
                pause(COMMA_PAUSE_MS, charArrayOf(';', ':'))
            }
            pause(DASH_PAUSE_MS, charArrayOf('–', '—'))
            return out
        }

        @Volatile
        private var instance: SileroTextRuntime? = null

        fun shared(context: Context): SileroTextRuntime =
            instance ?: synchronized(this) {
                instance ?: load(context).also { instance = it }
            }

        fun load(context: Context): SileroTextRuntime {
            val ctx = context.applicationContext
            if (!NativeLoader.isInitialized()) NativeLoader.init(SystemDelegate())
            val dir = SileroTextAssets.dir(ctx)
            val data = loadData(dir)
            initGlobals(ctx, data)
            val models = SileroModelCalls(
                data = data,
                accentorModule = LiteModuleLoader.load(File(dir, ACCENTOR).absolutePath),
                homoModule = LiteModuleLoader.load(File(dir, HOMO).absolutePath),
            )
            Log.i(TAG, "текстовые модели Silero загружены: $dir")
            return SileroTextRuntime(data, models)
        }

        private fun loadData(dir: File): SileroData {
            val file = File(dir, STRESS)
            val buf = RandomAccessFile(file, "r").channel.use {
                it.map(FileChannel.MapMode.READ_ONLY, 0, it.size())
            }
            return SileroData(StressBin.File(buf))
        }

        private fun initGlobals(
            ctx: Context,
            data: SileroData,
        ) {
            Normalizer.morph = openOrNull(TAG, "morph.bin") { Morph.open(ctx) }
            YoDict.shared = YoDict(data.yo)
            HardE.shared = openOrNull(TAG, "hard_e.txt") { HardE.open(ctx) }
            Emoji.shared = openOrNull(TAG, "emoji_ru.tsv") { Emoji.open(ctx) }
            SymbolNames.cldr = openOrNull(TAG, "symbols_ru.tsv") { SymbolNames.open(ctx) }
            AssetTable.context = ctx
        }

        private fun <T> openOrNull(
            tag: String,
            name: String,
            block: () -> T,
        ): T? = runCatching(block).onFailure { Log.w(tag, "$name не открылся: ${it.message}") }.getOrNull()
    }
}
