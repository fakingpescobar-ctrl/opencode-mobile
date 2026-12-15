package org.opencode.mobile.tts

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * Опциональный препроцессор RUAccent (ударения русского) перед синтезом.
 *
 * Что делает: по словарю `dictionary/accents.json.gz` из скачанного пакета
 * turbo3.1 ставит комбинирующий акут U+0301 после ударной гласной (`за́мок`).
 * Омографы (замо́к/за́мок) без нейросети не различаются — это отдельная фаза,
 * ей нужен ONNX-инференс.
 *
 * Почему словарь, а не готовый RUAccent-пакет: на устройстве нет Python и нет
 * прямого доступа к onnxruntime (он вшит внутрь sherpa-onnx). Словарь — это
 * единственный путь дать ударения без нейросети. Он большой (3,19 млн словоформ,
 * ~175 МБ JSON), поэтому в память целиком не грузится: при первом включении
 * строим компактный файл `accents.v1.tsv` и хэш-индекс `accents.v1.idx`. В куче
 * при этом живёт только буфер на одну строку; поиск идёт по файлу.
 *
 * Безопасность важнее пользы:
 *  - по умолчанию ударения ВЫКЛЮЧЕНЫ (`tts_ruaccent_stress=false`), но после
 *    того как человек сам скачал компонент из диагностики, они включаются
 *    автоматически (без ручных шагов); тумблер по-прежнему может выключить;
 *  - ё-фикацию (`е` -> `ё`) НЕ делаем: в `unicode_indexer.bin` модели кода `ё`
 *    (U+0451) нет, он превращается в -1, то есть в случайный эмбеддинг-ряд.
 *    Замена `е` на `ё` сделала бы хуже, а не лучше;
 *  - любая ошибка/неготовность -> возвращаем исходный текст, озвучка не ломается.
 */
internal object RuAccentPreprocessor {
    private const val TAG = "RuAccent"

    /**
     * Знак ударения — комбинирующий акут U+0301, ставится ПОСЛЕ ударной гласной.
     *
     * Почему не `+` из RUAccent: на живой проверке Supertonic `+` ломает слово
     * («з+амок» читается как «сдамок»), а U+0301 после гласной даёт верное
     * ударение (за́мок/замо́к звучат как надо). Одинокий U+0301 модель читает
     * как «и», поэтому ставим его только сразу после гласной.
     */
    private const val STRESS_MARKER = "\u0301"

    @Volatile private var loaded = false
    @Volatile private var failed = false
    @Volatile private var applyStress = false
    @Volatile private var index: AccentIndex? = null
    @Volatile private var appContext: Context? = null

    private val loading = AtomicBoolean(false)
    private val building = AtomicBoolean(false)

    private val wordRe = Regex("[А-Яа-яЁё]+")

    fun isReady(context: Context): Boolean = loaded && RuAccentModels.isReady(context)

    /** Идёт построение словаря (для статуса в диагностике). */
    fun isBuilding(): Boolean = building.get()

    @Volatile private var lastDebug: String = "not-run"

    fun debugState(): String {
        val omo = runCatching {
            val ctx = appContext
            if (ctx == null) "ctx-null" else {
                val r = RuAccentOmograph.peek()
                val err = RuAccentOmograph.lastError()
                val size = r?.dictSize() ?: -1
                "omographLoaded=${r != null} omographDict=$size omographErr=${err ?: "-"}"
            }
        }.getOrElse { "omographStateErr:${it.javaClass.simpleName}" }
        return "loaded=$loaded stress=$applyStress idx=${index != null} ctx=${appContext != null} $omo last=$lastDebug"
    }

    /**
     * Применить ударения. Возвращает исходный текст, если компонент не готов,
     * ударения выключены или что-то упало. Никогда не бросает наружу.
     */
    fun process(text: String): String {
        if (!loaded || !applyStress || text.isBlank()) {
            lastDebug = "skip loaded=$loaded stress=$applyStress blank=${text.isBlank()}"
            return text
        }
        val idx = index ?: run {
            lastDebug = "no-index"
            return text
        }
        return runCatching { stress(text, idx) }
            .onSuccess { out -> lastDebug = "ok in=${text.take(40)} out=${out.take(70)}" }
            .onFailure {
                Log.w(TAG, "ошибка препроцессора, фолбэк: ${it.message}")
                lastDebug = "err:${it.javaClass.simpleName}:${it.message}"
            }.getOrDefault(text)
    }

    /** Ленивая загрузка. Безопасно вызывать часто. */
    fun reloadIfNeeded(context: Context) {
        if (loaded || failed) return
        if (!RuAccentModels.isReady(context)) return
        if (!loading.compareAndSet(false, true)) return
        try {
            load(context.applicationContext)
        } catch (t: Throwable) {
            failed = true
            Log.e(TAG, "не поднялся: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            loading.set(false)
        }
    }

    /**
     * Включить/выключить ударения. Включение запускает построение словаря в фоне
     * (первый раз это десятки секунд); до готовности текст идёт как есть.
     */
    fun setApplyStress(
        context: Context,
        on: Boolean,
    ) {
        RuAccentModels.setStressEnabled(context, on)
        applyStress = on
        // Включение должно действовать сразу, а не после первого реального
        // синтеза: иначе флаг стоит, а loaded=false и текст идёт без ударений.
        reloadIfNeeded(context)
        if (on) {
            ensureIndex(context.applicationContext)
        } else {
            index?.close()
            index = null
        }
    }

    fun resetLoadAttempt() {
        failed = false
    }

    fun release() {
        loaded = false
        failed = false
        index?.close()
        index = null
        runCatching { RuAccentOnnx.reset() }
        Log.i(TAG, "выгружен")
    }

    private fun load(context: Context) {
        appContext = context.applicationContext
        val dir = RuAccentModels.dir(context)
        if (!RuAccentModels.isReady(context)) {
            Log.i(TAG, "модель не готова: ${dir.absolutePath}")
            return
        }
        applyStress = RuAccentModels.stressEnabled(context)
        loaded = true
        Log.i(TAG, "готов: dict=${dir.name} stress=$applyStress")
        if (applyStress) ensureIndex(context)
    }

    /**
     * Индекс открываем синхронно, если tsv+idx уже построены (быстро).
     * Строим в фоне только когда файлов ещё нет — это реально долго.
     */
    private fun ensureIndex(context: Context) {
        if (index != null) return
        val dir = RuAccentModels.dir(context)
        val tsv = File(dir, "dictionary/accents.v1.tsv")
        val idxFile = File(dir, "dictionary/accents.v1.idx")
        if (tsv.isFile && idxFile.isFile && idxFile.length() > 4) {
            try {
                index = AccentIndex.open(dir)
                Log.i(TAG, "словарь ударений готов: ${index?.size ?: 0} словоформ")
                return
            } catch (t: Throwable) {
                Log.e(TAG, "словарь не открылся: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        ensureIndexAsync(context)
    }

    /** Построение индекса — только в фоне: 3,19 млн строк нельзя делать на синтезе. */
    private fun ensureIndexAsync(context: Context) {
        if (index != null || !building.compareAndSet(false, true)) return
        val thread =
            Thread(
                {
                    try {
                        val dir = RuAccentModels.dir(context)
                        index = AccentIndex.open(dir)
                        Log.i(TAG, "словарь ударений готов: ${index?.size ?: 0} словоформ")
                    } catch (t: Throwable) {
                        Log.e(TAG, "словарь не построился: ${t.javaClass.simpleName}: ${t.message}")
                    } finally {
                        building.set(false)
                    }
                },
                "ruaccent-index",
            )
        thread.isDaemon = true
        thread.start()
    }

    private fun stress(
        text: String,
        idx: AccentIndex,
    ): String {
        val stressMarks = stressWordRanges(text)
        val omograph = omographResolver()
        return wordRe.replace(text) { m ->
            val word = m.value
            val lower = word.lowercase()
            val omographPos = omographStressPos(omograph, text, word, lower, m.range.first, m.range.last + 1)
            val pos = omographPos ?: RuAccentOverrides.stressPos(lower) ?: idx.stressPosition(lower)
            val shouldStress =
                when {
                    pos < 0 || pos >= word.length || !isVowel(word[pos]) -> false
                    omographPos != null || RuAccentOverrides.isPinned(lower) -> true
                    stressMarks == null -> true
                    else -> shouldStressRange(stressMarks, m.range.first, m.range.last + 1)
                }
            val stressed = if (shouldStress) insertStress(word, pos) else word
            pronounce(word, stressed)
        }
    }

    private fun omographResolver(): RuAccentOmograph.Resolver? {
        val ctx = appContext ?: return null
        return runCatching { RuAccentOmograph.get(ctx) }.getOrNull()
    }

    @Volatile private var lastOmograph: String = "none"

    fun omographDebug(): String = "omograph=$lastOmograph"

    /**
     * Регресс-проверка омографов для self-test: одно слово в разных контекстах
     * должно получить разные ударения. Ничего не меняет, только читает.
     */
    fun omographSelfCheck(): String {
        if (!applyStress) return "skip:stress-off"
        if (index == null) return "skip:no-index"
        val castle = process("На холме стоял старый замок.")
        val door = process("Я открыл замок.")
        val castleOk = castle.contains("за\u0301мок")
        val doorOk = door.contains("замо\u0301к")
        return if (castleOk && doorOk) "ok" else "castle=[$castle] door=[$door]"
    }

    private fun omographStressPos(
        resolver: RuAccentOmograph.Resolver?,
        text: String,
        word: String,
        lower: String,
        start: Int,
        end: Int,
    ): Int? {
        if (resolver == null) {
            if (lower == "замок" || lower == "замка" || lower == "замки") lastOmograph = "no-resolver for $lower"
            return null
        }
        if (!resolver.hasWord(lower)) {
            if (lower == "замок" || lower == "замка" || lower == "замки") lastOmograph = "no-dict for $lower"
            return null
        }
        val chosen = runCatching { resolver.resolveWord(text, word, start, end) }
            .onFailure { lastOmograph = "err:${it.javaClass.simpleName}:${it.message}" }
            .getOrNull()
        if (chosen == null) {
            lastOmograph = "null for $lower"
            return null
        }
        val plus = chosen.indexOf('+')
        if (plus < 0) {
            lastOmograph = "no-plus $lower -> $chosen"
            return null
        }
        lastOmograph = "ok $lower -> $chosen scores=${resolver.lastScores}"
        // '+' стоит перед ударной гласной в варианте без '+' в тексте.
        return plus.coerceIn(0, word.length - 1)
    }

    /**
     * Диапазоны слов, которым модель stress_usage_predictor советует ставить ударение.
     * null = модель недоступна (нет onnxruntime/не загружена/ошибка) -> фолбэк на старое
     * поведение "ставим по словарю всему".
     */
    private fun stressWordRanges(text: String): List<IntRange>? {
        val ctx = appContext ?: return null
        val model = runCatching { RuAccentOnnx.stressUsage(ctx) }.getOrNull() ?: return null
        val marks = runCatching { model.predict(text) }.getOrNull() ?: return null
        if (marks.isEmpty()) return emptyList()
        val out = ArrayList<IntRange>(marks.size)
        for (m in marks) {
            if (m.label == "STRESS") out.add(m.start until m.end)
        }
        return out
    }

    private fun shouldStressRange(
        marks: List<IntRange>,
        start: Int,
        end: Int,
    ): Boolean {
        for (r in marks) {
            if (r.last < start) continue
            if (r.first >= end) break
            if (r.first < end && r.last >= start) return true
        }
        return false
    }

    private fun insertStress(word: String, pos: Int): String =
        buildString(word.length + STRESS_MARKER.length) {
            append(word, 0, pos + 1)
            append(STRESS_MARKER)
            append(word, pos + 1, word.length)
        }

    /**
     * Точечные фиксы произношения, которые модель Supertonic сама читает криво.
     *
     * Не делаем широкий «-ого/-его → -ово/-ево»: это ломает живую речь
     * (красного→красново и т.п.). Только подтверждённые случаи.
     */
    private fun pronounce(original: String, stressed: String): String {
        val lower = original.lowercase()
        val replacement =
            when (lower) {
                // В живой речи [в], а модель по орфографии читает твёрдое [г].
                "сегодня" -> stressed.replace("г", "в").replace("Г", "В")
                // Наречие/кратк. прил. «дорого» Supertonic с тегом <ru> читает как
                // «дорово» (путает с окончанием -ого). Українська ґ (U+0491) в
                // unicode_indexer есть и читается как твёрдый [г].
                "дорого", "недорого" -> stressed.replace("г", "ґ").replace("Г", "Ґ")
                else -> return stressed
            }
        return matchCase(original, replacement)
    }

    private fun matchCase(original: String, replacement: String): String =
        when {
            original.all { !it.isLetter() || it.isUpperCase() } -> replacement.uppercase()
            original.first().isUpperCase() -> replacement.substring(0, 1).uppercase() + replacement.substring(1)
            else -> replacement
        }

    private fun isVowel(c: Char): Boolean =
        when (c.lowercaseChar()) {
            'а', 'е', 'ё', 'и', 'о', 'у', 'ы', 'э', 'ю', 'я' -> true
            else -> false
        }
}

private const val INDEX_TAG = "RuAccent"

/**
 * Хэш-индекс по компактному словарю ударений.
 *
 * `accents.v1.tsv` — последовательность строк `ключ \t позиция_плюса \n` в том
 * порядке, в каком они лежали в JSON (он НЕ отсортирован: проверено на живом
 * файле, 1,32 млн обратных инверсий). Поэтому рядом лежит `accents.v1.idx`:
 * count, затем пары `(31-битный хэш, смещение в tsv)`, отсортированные по хэшу.
 * Поиск — бинарный по idx, затем сверка ключа по tsv. В куче только один
 * буфер под строку, файлы читаются через RandomAccessFile.
 */
private class AccentIndex private constructor(
    private val tsv: RandomAccessFile,
    private val idx: RandomAccessFile,
    private val count: Int,
    val size: Int,
) {
    private val line = ByteArray(MAX_LINE_BYTES)

    // Один RandomAccessFile на два файла: seek+read не атомарны, а буфер строки
    // общий. Синтез и так однопоточный, но блокировка стоит копейки и снимает
    // целый класс гонок, если препроцессор когда-нибудь позовут из двух мест.
    @Synchronized
    fun stressPosition(word: String): Int {
        val h = hash31(word)
        var lo = 0
        var hi = count - 1
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val value = readHash(mid)
            when {
                value < h -> lo = mid + 1
                value > h -> hi = mid - 1
                else -> {
                    found = mid
                    break
                }
            }
        }
        if (found < 0) return -1
        // Хэш 31-битный: редкие коллизии разбираем сверкой ключа по соседям.
        var i = found
        while (i >= 0 && readHash(i) == h) {
            val pos = matchAt(i, word)
            if (pos >= 0) return pos
            i--
        }
        i = found + 1
        while (i < count && readHash(i) == h) {
            val pos = matchAt(i, word)
            if (pos >= 0) return pos
            i++
        }
        return -1
    }

    private fun readHash(i: Int): Int {
        idx.seek(IDX_HEADER + i * IDX_RECORD)
        return idx.readInt()
    }

    private fun offsetAt(i: Int): Int {
        idx.seek(IDX_HEADER + i * IDX_RECORD + 4L)
        return idx.readInt()
    }

    /** Сравнить ключ записи [i] с [word]; вернуть позицию '+' или -1. */
    private fun matchAt(
        i: Int,
        word: String,
    ): Int {
        tsv.seek(offsetAt(i).toLong())
        var n = 0
        while (n < line.size) {
            val b = tsv.read()
            if (b < 0 || b == NEWLINE) break
            line[n++] = b.toByte()
        }
        var tab = 0
        while (tab < n && line[tab] != TAB_BYTE) tab++
        if (tab >= n) return -1
        val key = String(line, 0, tab, Charsets.UTF_8)
        if (key != word) return -1
        return parseInt(line, tab + 1, n)
    }

    private fun parseInt(
        buf: ByteArray,
        from: Int,
        to: Int,
    ): Int {
        var value = 0
        for (j in from until to) {
            val digit = buf[j] - ZERO_BYTE
            if (digit < 0 || digit > 9) break
            value = value * 10 + digit
        }
        return value
    }

    fun close() {
        runCatching { tsv.close() }
        runCatching { idx.close() }
    }

    companion object {
        private const val NEWLINE = '\n'.code
        private const val NEWLINE_BYTE = '\n'.code.toByte()
        private const val TAB_BYTE = '\t'.code.toByte()
        private const val ZERO_BYTE = '0'.code.toByte()

        private const val IDX_HEADER = 4L
        private const val IDX_RECORD = 8L

        /** 112 символов максимум (UTF-8 до 224 байт) + \t + цифры + \n, с запасом. */
        private const val MAX_LINE_BYTES = 320

        fun open(dir: File): AccentIndex? {
            val tsv = File(dir, "dictionary/accents.v1.tsv")
            val idx = File(dir, "dictionary/accents.v1.idx")
            if (!tsv.isFile || !idx.isFile || idx.length() < IDX_HEADER) build(dir)
            val ready = tryOpen(tsv, idx)
            if (ready != null) return ready
            // Билд могли убить посреди записи: индекс есть, но недописан.
            // Такой файл нельзя «починить» чтением — сносим и строим заново.
            idx.delete()
            build(dir)
            return tryOpen(tsv, idx)
        }

        private fun tryOpen(
            tsv: File,
            idx: File,
        ): AccentIndex? {
            if (!tsv.isFile || !idx.isFile || idx.length() < IDX_HEADER) return null
            val idxRaf = RandomAccessFile(idx, "r")
            val count = idxRaf.readInt()
            val expected = IDX_HEADER + count.toLong() * IDX_RECORD
            if (count <= 0 || idxRaf.length() < expected) {
                runCatching { idxRaf.close() }
                return null
            }
            val tsvRaf = RandomAccessFile(tsv, "r")
            return AccentIndex(tsvRaf, idxRaf, count, count)
        }

        /**
         * Строит tsv + хэш-индекс из `accents.json.gz`. Формат JSON плоский:
         * ` {"слово": "сл+ово",` — по строке на пару, поэтому парсим построчно,
         * а не через JSONObject (тот на 175 МБ съел бы сотни мегабайт кучи).
         */
        private fun build(dir: File) {
            val gz = File(dir, "dictionary/accents.json.gz")
            if (!gz.isFile) return
            val tsv = File(dir, "dictionary/accents.v1.tsv")
            val idx = File(dir, "dictionary/accents.v1.idx")
            val startedAt = System.currentTimeMillis()
            var records = 0
            var packed = LongArray(INITIAL_CAPACITY)
            GZIPInputStream(BufferedInputStream(FileInputStream(gz), BUFFER_BYTES)).use { gzIn ->
                gzIn.bufferedReader(Charsets.UTF_8).use { reader ->
                    BufferedOutputStream(FileOutputStream(tsv), BUFFER_BYTES).use { out ->
                        var offset = 0L
                        while (true) {
                            val text = reader.readLine() ?: break
                            val plus = stressOf(text)
                            if (plus < 0) continue
                            val key = keyOf(text) ?: continue
                            if (records == packed.size) packed = packed.copyOf(packed.size * 2)
                            val keyBytes = key.toByteArray(Charsets.UTF_8)
                            out.write(keyBytes)
                            out.write(TAB_BYTE.toInt())
                            out.write(plus.toString().toByteArray(Charsets.US_ASCII))
                            out.write(NEWLINE_BYTE.toInt())
                            val hash = hash31(key)
                            packed[records] = (hash.toLong() shl 32) or (offset and 0xFFFFFFFFL)
                            offset += keyBytes.size + 1 + digitCount(plus) + 1
                            records++
                        }
                    }
                }
            }
            if (records == 0) return
            java.util.Arrays.sort(packed, 0, records)
            BufferedOutputStream(FileOutputStream(idx), BUFFER_BYTES).use { out ->
                val header = java.nio.ByteBuffer.allocate(4).putInt(records).array()
                out.write(header)
                val buf = java.nio.ByteBuffer.allocate(8)
                for (i in 0 until records) {
                    val v = packed[i]
                    buf.clear()
                    buf.putInt((v ushr 32).toInt())
                    buf.putInt((v and 0xFFFFFFFFL).toInt())
                    out.write(buf.array())
                }
            }
            Log.i(
                INDEX_TAG,
                "словарь построен: $records словоформ за ${System.currentTimeMillis() - startedAt} мс",
            )
        }

        private fun keyOf(line: String): String? {
            if (line.length < 8 || line[1] != '"') return null
            val sep = line.indexOf("\": \"")
            if (sep <= 2) return null
            return line.substring(2, sep)
        }

        /** Позиция '+' в значении или -1, если ударение не проставлено. */
        private fun stressOf(line: String): Int {
            val sep = line.indexOf("\": \"")
            if (sep < 0) return -1
            val plus = line.indexOf('+', sep + 4)
            if (plus < 0) return -1
            return plus - (sep + 4)
        }

        private fun digitCount(value: Int): Int = when {
            value < 10 -> 1
            value < 100 -> 2
            else -> 3
        }

        /** 31-битный хэш: старший бит снят, чтобы упакованный Long был неотрицательным. */
        private fun hash31(word: String): Int = word.hashCode() and 0x7FFFFFFF

        private const val INITIAL_CAPACITY = 3_500_000
        private const val BUFFER_BYTES = 1 shl 16
    }
}
