package org.opencode.mobile.tts

import android.content.Context
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import kotlin.math.exp

/**
 * Омографы RUAccent (фаза 2): выбирает вариант ударения по контексту.
 *
 * Модель: DeBERTa cross-encoder (nn_omograph), входы text+hypothesis.
 * Словарь: dictionary/omographs.json.gz (слово -> варианты с '+').
 * При любой ошибке возвращаем null -> вызывающий ставит ударение как раньше.
 */
internal object RuAccentOmograph {
    private const val TAG = "RuAccentOnnx"

    private val envLock = Any()
    @Volatile private var env: OrtEnvironment? = null
    private fun env(): OrtEnvironment = synchronized(envLock) { env ?: OrtEnvironment.getEnvironment().also { env = it } }

    private fun closeQuietly(c: AutoCloseable?) { try { c?.close() } catch (_: Throwable) {} }

    class Resolver(
        private val session: OrtSession,
        private val tok: RobertaBpeTokenizer,
        private val dict: Map<String, List<String>>,
    ) : AutoCloseable {

        fun hasWord(lower: String): Boolean = dict.containsKey(lower)
        fun dictSize(): Int = dict.size

        @Volatile var lastScores: String = "none"

        /**
         * Возвращает выбранный вариант с '+' (например "за+мок") или null.
         */
        fun resolveWord(text: String, word: String, wordStart: Int, wordEnd: Int): String? {
            val options = dict[word.lowercase()] ?: return null
            if (options.size < 2) return options.firstOrNull()
            // Как в оригинале ruaccent: " <w>" + word.lower() + "</w> ".
            val marked = buildString(text.length + 16) {
                append(text, 0, wordStart)
                append(" <w>")
                append(word.lowercase())
                append("</w> ")
                append(text, wordEnd, text.length)
            }
            val clean = marked.replace(Regex("\\s+(?=[,.?!:;…])"), "")
            var bestScore = Float.NEGATIVE_INFINITY
            var best: String? = null
            val parts = ArrayList<String>(options.size)
            for (hyp in options) {
                val score = scorePair(clean, hyp)
                val tid = tok.hypothesisTokenId(hyp)
                parts.add(hyp + "=" + "%.4f".format(score) + "#" + (tid?.toString() ?: "?"))
                if (score > bestScore) {
                    bestScore = score
                    best = hyp
                }
            }
            lastScores = parts.joinToString(",")
            return best
        }

        private fun scorePair(text: String, hypothesis: String): Float {
            val enc = tok.encodePair(text, hypothesis, maxLen = 512)
            val ids = LongArray(enc.ids.size) { enc.ids[it].toLong() }
            val mask = LongArray(enc.attention.size) { enc.attention[it].toLong() }
            val shape = longArrayOf(1, ids.size.toLong())
            val e = env()
            var tIds: OnnxTensor? = null
            var tMask: OnnxTensor? = null
            var tType: OnnxTensor? = null
            var result: OrtSession.Result? = null
            try {
                tIds = OnnxTensor.createTensor(e, LongBuffer.wrap(ids), shape)
                tMask = OnnxTensor.createTensor(e, LongBuffer.wrap(mask), shape)
                val inputs = mutableMapOf<String, OnnxTensor>("input_ids" to tIds, "attention_mask" to tMask)
                if (session.inputNames.contains("token_type_ids")) {
                    val type = LongArray(ids.size) { enc.typeIds[it].toLong() }
                    tType = OnnxTensor.createTensor(e, LongBuffer.wrap(type), shape)
                    inputs["token_type_ids"] = tType
                }
                result = session.run(inputs)
                val logits = (result[0].value as Array<FloatArray>)[0]
                val probs = softmax(logits)
                return probs.getOrElse(1) { logits.getOrElse(1) { 0f } }
            } catch (t: Throwable) {
                Log.w(TAG, "omograph score failed: ${t.message}")
                return Float.NEGATIVE_INFINITY
            } finally {
                closeQuietly(result); closeQuietly(tIds); closeQuietly(tMask); closeQuietly(tType)
            }
        }

        override fun close() { closeQuietly(session) }
    }

    @Volatile private var resolver: Resolver? = null
    private val loading = AtomicBoolean(false)
    @Volatile private var failed = false
    @Volatile private var lastError: String? = null

    fun peek(): Resolver? = resolver
    fun lastError(): String? = lastError

    fun get(context: Context): Resolver? {
        resolver?.let { return it }
        if (failed) return null
        val base = File(RuAccentModels.dir(context), "nn/nn_omograph/turbo3.1")
        val model = File(base, "model.onnx")
        val vocab = File(base, "vocab.json")
        val merges = File(base, "merges.txt")
        val dictGz = File(RuAccentModels.dir(context), "dictionary/omographs.json.gz")
        if (!model.isFile || !vocab.isFile || !merges.isFile || !dictGz.isFile) return null
        if (!loading.compareAndSet(false, true)) return resolver
        try {
            val tokenizer = RobertaBpeTokenizer.load(vocab, merges)
            val dict = loadOmographDict(dictGz)
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setInterOpNumThreads(1)
            }
            val session = env().createSession(model.absolutePath, opts)
            val r = Resolver(session, tokenizer, dict)
            resolver = r
            Log.i(TAG, "omograph loaded (dict=${dict.size}, vocab=${tokenizer.vocabSize}, w=${tokenizer.hypothesisTokenId("<w>")})")
            return r
        } catch (t: Throwable) {
            failed = true
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "omograph load failed: ${t.javaClass.simpleName}: ${t.message}")
            return null
        } finally {
            loading.set(false)
        }
    }

    fun reset() { closeQuietly(resolver); resolver = null; failed = false; lastError = null }

    private fun loadOmographDict(gz: File): Map<String, List<String>> {
        val out = HashMap<String, List<String>>(8192)
        GZIPInputStream(gz.inputStream().buffered(1 shl 16)).bufferedReader(Charsets.UTF_8).use { r ->
            var key: String? = null
            val values = ArrayList<String>(4)
            while (true) {
                val line = r.readLine() ?: break
                val t = line.trim()
                if (t.startsWith("\"") && t.endsWith("[") && t.contains("\":")) {
                    val colon = t.indexOf("\":")
                    key = unescapeJsonString(t.substring(1, colon))
                    values.clear()
                } else if (t.startsWith("\"") && key != null) {
                    var v = t.removePrefix("\"")
                    if (v.endsWith("\",")) v = v.dropLast(2) else if (v.endsWith("\"")) v = v.dropLast(1)
                    values.add(unescapeJsonString(v))
                } else if (t == "]" || t == "],") {
                    val k = key
                    if (k != null && values.isNotEmpty()) out[k] = ArrayList(values)
                    key = null
                    values.clear()
                }
            }
        }
        return out
    }

    private fun unescapeJsonString(s: String): String {
        if (s.indexOf('\\') < 0) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i++]
            if (c == '\\' && i < s.length) {
                when (val e = s[i++]) {
                    '"', '\\', '/' -> sb.append(e)
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'u' -> if (i + 4 <= s.length) { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                    else -> sb.append(e)
                }
            } else sb.append(c)
        }
        return sb.toString()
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

internal class RobertaBpeTokenizer(
    private val vocab: Map<String, Int>,
    private val bpeRanks: Map<Pair<String, String>, Int>,
    private val bosId: Int,
    private val eosId: Int,
    private val padId: Int,
    private val unkId: Int,
    private val byteEncoder: Map<Int, Char>,
) {
    val vocabSize: Int get() = vocab.size

    data class Encoded(val ids: List<Int>, val attention: List<Int>, val typeIds: List<Int>)

    fun encodePair(text: String, textPair: String, maxLen: Int): Encoded {
        val a = encodeText(text)
        val b = encodeHypothesis(textPair)
        val ids = ArrayList<Int>(a.size + b.size + 6)
        val type = ArrayList<Int>(a.size + b.size + 6)
        ids.add(bosId); type.add(0)
        for (id in a) { ids.add(id); type.add(0) }
        ids.add(eosId); type.add(0)
        ids.add(eosId); type.add(0)
        for (id in b) { ids.add(id); type.add(0) }
        ids.add(eosId); type.add(0)
        val trimmedIds = if (ids.size > maxLen) ids.take(maxLen) else ids
        val trimmedType = if (type.size > maxLen) type.take(maxLen) else type
        val att = List(trimmedIds.size) { 1 }
        return Encoded(trimmedIds, att, trimmedType)
    }

    /**
     * Кодирует текст, сохраняя спецмаркеры <w> / </w> как отдельные токены.
     * Без этого они дробятся BPE и модель не видит границы омографа.
     */
    private fun encodeText(text: String): List<Int> {
        val out = mutableListOf<Int>()
        var i = 0
        while (i < text.length) {
            when {
                text.startsWith("<w>", i) -> {
                    out.add(vocab["<w>"] ?: unkId)
                    i += 3
                }
                text.startsWith("</w>", i) -> {
                    out.add(vocab["</w>"] ?: unkId)
                    i += 4
                }
                else -> {
                    val nextW = text.indexOf("<w>", i).let { if (it < 0) Int.MAX_VALUE else it }
                    val nextWc = text.indexOf("</w>", i).let { if (it < 0) Int.MAX_VALUE else it }
                    val next = minOf(nextW, nextWc)
                    val end = if (next == Int.MAX_VALUE) text.length else next
                    if (end > i) {
                        out.addAll(bpeEncode(text.substring(i, end)))
                        i = end
                    } else {
                        i++
                    }
                }
            }
        }
        return out
    }

    /**
     * Гипотеза — вариант омографа с '+' (например "з+амок" / "зам+ок").
     * В added_tokens.json такие формы лежат целиком как один токен.
     */
    private fun encodeHypothesis(text: String): List<Int> {
        vocab[text]?.let { return listOf(it) }
        val lower = text.lowercase()
        vocab[lower]?.let { return listOf(it) }
        return bpeEncode(text)
    }

    internal fun hypothesisTokenId(text: String): Int? = vocab[text] ?: vocab[text.lowercase()]

    private fun bpeEncode(text: String): List<Int> {
        val out = mutableListOf<Int>()
        for (token in preTokenize(text)) {
            val word = byteLevel(token)
            if (word.isEmpty()) continue
            val bpeTokens = bpe(word)
            for (bt in bpeTokens) out.add(vocab[bt] ?: unkId)
        }
        return out
    }

    private fun preTokenize(text: String): List<String> {
        val out = mutableListOf<String>()
        val re = Regex("""'s|'t|'re|'ve|'m|'ll|'d| ?\p{L}+| ?\p{N}+| ?[^\s\p{L}\p{N}]+|\s+(?!\S)|\s+""")
        for (m in re.findAll(text)) {
            val s = m.value
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun byteLevel(token: String): MutableList<String> {
        val bytes = token.toByteArray(Charsets.UTF_8)
        val out = ArrayList<String>(bytes.size)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.add(byteEncoder[v]?.toString() ?: "?")
        }
        return out.toMutableList()
    }

    private fun bpe(token: MutableList<String>): List<String> {
        if (token.size <= 1) return token
        var word = token.toList()
        while (true) {
            var bestPair: Pair<String, String>? = null
            var bestRank = Int.MAX_VALUE
            for (i in 0 until word.size - 1) {
                val pair = word[i] to word[i + 1]
                val rank = bpeRanks[pair] ?: Int.MAX_VALUE
                if (rank < bestRank) { bestRank = rank; bestPair = pair }
            }
            val pair = bestPair ?: break
            if (!bpeRanks.containsKey(pair)) break
            val merged = mutableListOf<String>()
            var i = 0
            while (i < word.size) {
                if (i < word.size - 1 && word[i] == pair.first && word[i + 1] == pair.second) {
                    merged.add(pair.first + pair.second)
                    i += 2
                } else {
                    merged.add(word[i])
                    i++
                }
            }
            word = merged
            if (word.size == 1) break
        }
        return word
    }

    companion object {
        fun load(vocabFile: File, mergesFile: File): RobertaBpeTokenizer {
            val vocab = HashMap<String, Int>(70000)
            parseVocabJson(vocabFile.readText(Charsets.UTF_8), vocab)
            // Без этого <w>, </w> и формы вида "зам+ок" уходят в <unk>.
            val addedFile = File(vocabFile.parentFile, "added_tokens.json")
            if (addedFile.isFile) parseVocabJson(addedFile.readText(Charsets.UTF_8), vocab)
            val merges = ArrayList<Pair<String, String>>(120000)
            val ranks = HashMap<Pair<String, String>, Int>(120000)
            mergesFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                var lineNo = 0
                for (line in lines) {
                    lineNo++
                    if (lineNo == 1 && line.startsWith("#version")) continue
                    if (line.isBlank()) continue
                    val sp = line.split(' ')
                    if (sp.size >= 2) {
                        val p = sp[0] to sp[1]
                        ranks[p] = merges.size
                        merges.add(p)
                    }
                }
            }
            fun id(name: String, fallback: Int): Int = vocab[name] ?: fallback
            return RobertaBpeTokenizer(
                vocab = vocab,
                bpeRanks = ranks,
                bosId = id("<s>", 0),
                eosId = id("</s>", 2),
                padId = id("<pad>", 1),
                unkId = id("<unk>", 3),
                byteEncoder = bytesToUnicode(),
            )
        }

        private fun bytesToUnicode(): Map<Int, Char> {
            val bs = mutableListOf<Int>()
            for (b in '!'.code..'~'.code) bs.add(b)
            for (b in '¡'.code..'¬'.code) bs.add(b)
            for (b in '®'.code..'ÿ'.code) bs.add(b)
            val cs = bs.toMutableList()
            var n = 0
            for (b in 0..255) {
                if (b !in bs) { bs.add(b); cs.add(256 + n); n++ }
            }
            val out = HashMap<Int, Char>(256)
            for (i in bs.indices) out[bs[i]] = cs[i].toChar()
            return out
        }

        private fun parseVocabJson(text: String, out: MutableMap<String, Int>) {
            var i = 0
            val n = text.length
            fun skipWs() { while (i < n && text[i].isWhitespace()) i++ }
            skipWs(); if (i < n && text[i] == '{') i++
            while (i < n) {
                skipWs()
                if (i >= n) break
                if (text[i] == '}') { i++; break }
                if (text[i] == ',') { i++; continue }
                if (text[i] != '"') { i++; continue }
                val key = readJsonString(text, i).also { i = it.second }.first
                skipWs(); if (i < n && text[i] == ':') i++
                skipWs()
                val startNum = i
                while (i < n && (text[i] == '-' || text[i].isDigit())) i++
                val num = text.substring(startNum, i).toIntOrNull() ?: continue
                out[key] = num
            }
        }

        private fun readJsonString(s: String, start: Int): Pair<String, Int> {
            var i = start + 1
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                if (c == '"') return sb.toString() to i
                if (c == '\\') {
                    if (i >= s.length) break
                    when (val e = s[i++]) {
                        '"', '\\', '/' -> sb.append(e)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> if (i + 4 <= s.length) { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> sb.append(e)
                    }
                } else sb.append(c)
            }
            return sb.toString() to i
        }
    }
}
