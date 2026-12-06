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

/** Ё-омографы (nn_yo_homograph_resolver), DistilBERT token-classification. */
internal object RuAccentYo {
    private const val TAG = "RuAccentOnnx"

    private val envLock = Any()
    @Volatile private var env: OrtEnvironment? = null
    private fun env(): OrtEnvironment = synchronized(envLock) { env ?: OrtEnvironment.getEnvironment().also { env = it } }
    private fun closeQuietly(c: AutoCloseable?) { try { c?.close() } catch (_: Throwable) {} }

    class Resolver(
        private val session: OrtSession,
        private val vocab: Map<String, Int>,
        private val unkId: Int,
        private val clsId: Int,
        private val sepId: Int,
    ) : AutoCloseable {
        data class Mark(val start: Int, val end: Int, val label: String)

        fun predict(text: String): List<Mark> {
            if (text.isBlank()) return emptyList()
            val tokens = basicTokens(text)
            if (tokens.isEmpty()) return emptyList()
            val words = if (tokens.size > 220) tokens.take(220) else tokens
            val wp = mutableListOf<Int>()
            val wpWord = mutableListOf<Int>()
            wp.add(clsId); wpWord.add(-1)
            for ((wi, t) in words.withIndex()) {
                val pieces = wordPiece(t.text)
                val room = 510 - wp.size
                if (room <= 0) break
                for (p in pieces.take(room)) { wp.add(p); wpWord.add(wi) }
            }
            wp.add(sepId); wpWord.add(-1)
            val ids = LongArray(wp.size) { wp[it].toLong() }
            val mask = LongArray(wp.size) { 1L }
            val shape = longArrayOf(1, wp.size.toLong())
            val e = env()
            var tIds: OnnxTensor? = null
            var tMask: OnnxTensor? = null
            var result: OrtSession.Result? = null
            try {
                tIds = OnnxTensor.createTensor(e, LongBuffer.wrap(ids), shape)
                tMask = OnnxTensor.createTensor(e, LongBuffer.wrap(mask), shape)
                val inputs = mutableMapOf<String, OnnxTensor>("input_ids" to tIds, "attention_mask" to tMask)
                result = session.run(inputs)
                val logits = result[0].value as Array<Array<FloatArray>>
                val seq = logits[0]
                val byWord = linkedMapOf<Int, MutableList<FloatArray>>()
                for (i in seq.indices) {
                    val wi = wpWord.getOrNull(i) ?: -1
                    if (wi < 0) continue
                    byWord.getOrPut(wi) { mutableListOf() }.add(softmax(seq[i]))
                }
                val labels = arrayOf("NO_YO", "PUNCT", "YO")
                val out = ArrayList<Mark>(byWord.size)
                for ((wi, arr) in byWord) {
                    val avg = FloatArray(arr[0].size)
                    for (v in arr) for (j in v.indices) avg[j] += v[j]
                    for (j in avg.indices) avg[j] /= arr.size.toFloat()
                    var best = 0
                    for (j in 1 until avg.size) if (avg[j] > avg[best]) best = j
                    val tok = words[wi]
                    out.add(Mark(tok.start, tok.end, labels.getOrElse(best) { "NO_YO" }))
                }
                return out
            } finally {
                closeQuietly(result); closeQuietly(tIds); closeQuietly(tMask)
            }
        }

        private data class Tok(val text: String, val start: Int, val end: Int)
        private fun basicTokens(text: String): List<Tok> {
            val out = mutableListOf<Tok>()
            var i = 0; val n = text.length
            while (i < n) {
                val c = text[i]
                if (c.isWhitespace()) { i++; continue }
                val start = i
                if (isPunct(c)) { i++; while (i < n && isPunct(text[i])) i++; out.add(Tok(text.substring(start, i), start, i)) }
                else { while (i < n && !text[i].isWhitespace() && !isPunct(text[i])) i++; if (i > start) out.add(Tok(text.substring(start, i), start, i)) }
            }
            return out
        }
        private fun isPunct(c: Char): Boolean {
            val t = Character.getType(c)
            return t == Character.CONNECTOR_PUNCTUATION.toInt() || t == Character.DASH_PUNCTUATION.toInt() ||
                t == Character.END_PUNCTUATION.toInt() || t == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
                t == Character.INITIAL_QUOTE_PUNCTUATION.toInt() || t == Character.OTHER_PUNCTUATION.toInt() ||
                t == Character.START_PUNCTUATION.toInt() || "+=<>~@#\$%^&*|/\\()[]{}\"'`".indexOf(c) >= 0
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
                    val sub =
                        buildString {
                            if (start > 0) append("##")
                            append(chars, start, end - start)
                        }
                    val id = vocab[sub]
                    if (id != null) { curId = id; break }
                    end--
                }
                if (curId == null) { out.add(unkId); start++ } else { out.add(curId); start = end }
            }
            return out.ifEmpty { listOf(unkId) }
        }

        override fun close() { closeQuietly(session) }
    }

    @Volatile private var resolver: Resolver? = null
    private val loading = AtomicBoolean(false)
    @Volatile private var failed = false

    fun get(context: Context): Resolver? {
        resolver?.let { return it }
        if (failed) return null
        val base = File(RuAccentModels.dir(context), "nn/nn_yo_homograph_resolver")
        val model = File(base, "model.onnx")
        val vocabFile = File(base, "vocab.txt")
        if (!model.isFile || !vocabFile.isFile) return null
        if (!loading.compareAndSet(false, true)) return resolver
        try {
            val vocab = HashMap<String, Int>(6000)
            vocabFile.bufferedReader(Charsets.UTF_8).useLines { lines -> var idx = 0; for (line in lines) { vocab[line.trimEnd('\r', '\n')] = idx; idx++ } }
            val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(1); setInterOpNumThreads(1) }
            val session = env().createSession(model.absolutePath, opts)
            val r = Resolver(session, vocab, vocab["[UNK]"] ?: 1, vocab["[CLS]"] ?: 2, vocab["[SEP]"] ?: 3)
            resolver = r
            Log.i(TAG, "yo_homograph_resolver loaded (vocab=${vocab.size})")
            return r
        } catch (t: Throwable) {
            failed = true
            Log.e(TAG, "yo_homograph_resolver load failed: ${t.javaClass.simpleName}: ${t.message}")
            return null
        } finally {
            loading.set(false)
        }
    }

    fun reset() { closeQuietly(resolver); resolver = null; failed = false }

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
