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
     * Текст для модели: конвейер как у RuVoice (`Pipeline.marks` →
     * `TextLayer.prepare` → `Stress.apply` → растяжки/онсеты → `Stress.forModel`).
     * Результат содержит «+» перед ударной гласной — его и токенизирует
     * `Symbols.sequence`.
     */
    fun prepare(
        text: String,
        voice: String,
        spec: SileroPackSpec,
    ): String {
        val rules = Rules()
        val questions = RuLayer.questions(data)
        var marked = if (rules.on("exclaim")) Marks.exclaim(text) else text
        if (rules.on("question") && SentenceType.classify(marked, questions, rules) == GENERAL_QUESTION) {
            marked = Marks.question(marked, verb = questions::verb)
        }
        val marks = Marks.parse(marked, rules.focusLevel)
        val prepared = RuLayer.prepare(marks.text, spec.symbols.allowed, rules)
        val stress = Stress(data, models, emptyMap(), rules, layer = Layers.RU)
        val accented = stress.apply(prepared, marks.text)
        val base = spec.bases[voice] ?: voice
        val spoken = stress.stretchShort(accented).let {
            when (base) {
                "aidar" -> stress.yaOnset(it)
                "kseniya", "eugene" -> stress.clusterOnset(it)
                else -> it
            }
        }
        return stress.forModel(spoken)
    }

    companion object {
        private const val TAG = "SileroTts"
        private const val ACCENTOR = "accentor.ptl"
        private const val HOMO = "homo.ptl"
        private const val STRESS = "stress.bin"
        private const val GENERAL_QUESTION = "general_q"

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
