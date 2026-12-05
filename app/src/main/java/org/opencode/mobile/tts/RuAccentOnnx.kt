package org.opencode.mobile.tts

import android.content.Context
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.exp

/**
 * Фаза 2 RUAccent: ONNX-модели поверх скачанного пакета turbo3.1.
 *
 * Что здесь живёт:
 * - stress_usage_predictor (BERT token-classification, 111 МБ): решает, каким словам
 *   вообще ставить ударение. Это лечит «акцент на каждом слове».
 * - nn_omograph (DeBERTa cross-encoder, 343 МБ): выбирает вариант ударения омографа.
 * - nn_yo_homograph_resolver (BERT token-classification, 14 МБ): е/ё по контексту.
 *
 * Всё ленивое и изолированное: нет модели/ORT/ошибки -> null/фолбэк, TTS не ломается.
 * Тяжёлые модели не грузим одновременно без нужды; сессии держим переиспользуемыми.
 */
internal object RuAccentOnnx {
    private const val TAG = "RuAccentOnnx"

    private val envLock = Any()
    @Volatile private var env: OrtEnvironment? = null

    private fun env(): OrtEnvironment = synchronized(envLock) {
        env ?: OrtEnvironment.getEnvironment().also { env = it }
    }

    private fun hasFile(dir: File, name: String): Boolean = File(dir, name).isFile

    private fun closeQuietly(closeable: AutoCloseable?) {
        try { closeable?.close() } catch (_: Throwable) {}
    }

    // ---------------- stress usage predictor ----------------

    class StressUsage(
        private val session: OrtSession,
        private val vocab: Map<String, Int>,
        private val unkId: Int,
        private val clsId: Int,
        private val sepId: Int,
        private val padId: Int,
    ) : AutoCloseable {
        data class WordMark(val start: Int, val end: Int, val word: String, val label: String, val score: Float)

        fun predict(text: String): List<WordMark> {
            if (text.isBlank()) return emptyList()
            val tokens = basicTokens(text)
            if (tokens.isEmpty()) return emptyList()
            // Ограничиваем по словам, чтобы не улететь за 512 токенов.
            val words = if (tokens.size > 200) tokens.take(200) else tokens
            val wp = mutableListOf<Int>()
            val wpWordIndex = mutableListOf<Int>() // -1 for special
            wp.add(clsId); wpWordIndex.add(-1)
            for ((wi, t) in words.withIndex()) {
                val pieces = wordPiece(t.text)
                val room = 510 - wp.size
                if (room <= 0) break
                val take = pieces.take(room)
                for (p in take) {
                    wp.add(p)
                    wpWordIndex.add(wi)
                }
            }
            wp.add(sepId); wpWordIndex.add(-1)

            val ids = LongArray(wp.size) { wp[it].toLong() }
            val mask = LongArray(wp.size) { 1L }
            val type = LongArray(wp.size) { 0L }
            val shape = longArrayOf(1, wp.size.toLong())
            val e = env()
            var tIds: OnnxTensor? = null
            var tMask: OnnxTensor? = null
            var tType: OnnxTensor? = null
            var result: OrtSession.Result? = null
            try {
                tIds = OnnxTensor.createTensor(e, LongBuffer.wrap(ids), shape)
                tMask = OnnxTensor.createTensor(e, LongBuffer.wrap(mask), shape)
                val inputs = mutableMapOf<String, OnnxTensor>("input_ids" to tIds, "attention_mask" to tMask)
                val inputNames = session.inputNames
                if (inputNames.contains("token_type_ids")) {
                    tType = OnnxTensor.createTensor(e, LongBuffer.wrap(type), shape)
                    inputs["token_type_ids"] = tType
                }
                result = session.run(inputs)
                val logits = result[0].value as Array<Array<FloatArray>>
                val seq = logits[0]
                // aggregate by word: average probs over subwords
                val byWord = linkedMapOf<Int, MutableList<FloatArray>>()
                for (i in seq.indices) {
                    val wi = wpWordIndex.getOrNull(i) ?: -1
                    if (wi < 0) continue
                    byWord.getOrPut(wi) { mutableListOf() }.add(softmax(seq[i]))
                }
                val labels = arrayOf("NO_STRESS", "PUNCT", "STRESS")
                val out = ArrayList<WordMark>(byWord.size)
                for ((wi, arr) in byWord) {
                    val avg = FloatArray(arr[0].size)
                    for (v in arr) for (j in v.indices) avg[j] += v[j]
                    for (j in avg.indices) avg[j] /= arr.size.toFloat()
                    var best = 0
                    for (j in 1 until avg.size) if (avg[j] > avg[best]) best = j
                    val tok = words[wi]
                    val lab = labels.getOrNull(best) ?: "NO_STRESS"
                    out.add(WordMark(tok.start, tok.end, tok.text, lab, avg[best]))
                }
                return out
            } finally {
                closeQuietly(result)
                closeQuietly(tIds)
                closeQuietly(tMask)
                closeQuietly(tType)
            }
        }

        private data class Tok(val text: String, val start: Int, val end: Int)

        private fun basicTokens(text: String): List<Tok> {
            val out = mutableListOf<Tok>()
            var i = 0
            val n = text.length
            while (i < n) {
                val c = text[i]
                if (c.isWhitespace()) { i++; continue }
                val start = i
                if (isPunct(c)) {
                    i++
                    while (i < n && isPunct(text[i])) i++
                    out.add(Tok(text.substring(start, i), start, i))
                } else {
                    while (i < n && !text[i].isWhitespace() && !isPunct(text[i])) i++
                    if (i > start) out.add(Tok(text.substring(start, i), start, i))
                }
            }
            return out
        }

        private fun isPunct(c: Char): Boolean {
            val t = Character.getType(c)
            return t == Character.CONNECTOR_PUNCTUATION.toInt() ||
                t == Character.DASH_PUNCTUATION.toInt() ||
                t == Character.END_PUNCTUATION.toInt() ||
                t == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
                t == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
                t == Character.OTHER_PUNCTUATION.toInt() ||
                t == Character.START_PUNCTUATION.toInt() ||
                "+=<>~@#\$%^&*|/\\()[]{}\"'`".indexOf(c) >= 0
        }

        private fun wordPiece(token: String): List<Int> {
            if (token.isEmpty()) return emptyList()
            val chars = token.toCharArray()
            val out = mutableListOf<Int>()
            var start = 0
            while (start < chars.size) {
                var end = chars.size
                var curId: Int? = null
                while (start < end) {
                    val sub = buildString {
                        if (start > 0) append("##")
                        append(chars, start, end - start)
                    }
                    val id = vocab[sub]
                    if (id != null) { curId = id; break }
                    end--
                }
                if (curId == null) {
                    out.add(unkId)
                    start++
                } else {
                    out.add(curId)
                    start = end
                }
            }
            return out.ifEmpty { listOf(unkId) }
        }

        override fun close() {
            closeQuietly(session)
        }
    }

    @Volatile private var stressUsage: StressUsage? = null
    private val stressLoading = AtomicBoolean(false)
    @Volatile private var stressFailed = false

    fun stressUsage(context: Context): StressUsage? {
        stressUsage?.let { return it }
        if (stressFailed) return null
        val base = File(RuAccentModels.dir(context), "nn/nn_stress_usage_predictor")
        val model = File(base, "model.onnx")
        val vocabFile = File(base, "vocab.txt")
        if (!model.isFile || !vocabFile.isFile) return null
        if (!stressLoading.compareAndSet(false, true)) return stressUsage
        try {
            val vocab = HashMap<String, Int>(90000)
            vocabFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                var idx = 0
                for (line in lines) { vocab[line.trimEnd('\r', '\n')] = idx; idx++ }
            }
            val unk = vocab["[UNK]"] ?: 1
            val cls = vocab["[CLS]"] ?: 2
            val sep = vocab["[SEP]"] ?: 3
            val pad = vocab["[PAD]"] ?: 0
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setInterOpNumThreads(1)
            }
            val session = env().createSession(model.absolutePath, opts)
            val loaded = StressUsage(session, vocab, unk, cls, sep, pad)
            stressUsage = loaded
            Log.i(TAG, "stress_usage_predictor loaded (vocab=${vocab.size})")
            return loaded
        } catch (t: Throwable) {
            stressFailed = true
            Log.e(TAG, "stress_usage_predictor load failed: ${t.javaClass.simpleName}: ${t.message}")
            return null
        } finally {
            stressLoading.set(false)
        }
    }

    fun reset() {
        closeQuietly(stressUsage)
        stressUsage = null
        stressFailed = false
        RuAccentOmograph.reset()
        RuAccentYo.reset()
    }

    private fun softmax(x: FloatArray): FloatArray {
        var max = Float.NEGATIVE_INFINITY
        for (v in x) if (v > max) max = v
        val out = FloatArray(x.size)
        var sum = 0.0
        for (i in x.indices) { val e = exp((x[i] - max).toDouble()); out[i] = e.toFloat(); sum += e }
        val inv = if (sum == 0.0) 1f else (1.0 / sum).toFloat()
        for (i in out.indices) out[i] *= inv
        return out
    }
}
