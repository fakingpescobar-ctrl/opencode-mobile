package org.opencode.mobile.tts

/**
 * Режет поток текста от LLM на куски, пригодные для offline-синтеза.
 *
 * Границы: конец предложения (`.` `!` `?` + пробел/конец), перевод строки,
 * а при длинном предложении — `;` и `:`. Если границы нет дольше [maxChars],
 * режем по запятой/тире или пробелу: незаконченный фрагмент лучше, чем тишина.
 *
 * Потолок [maxChars] — не только про TTFA. 17.12 проверено распознаванием
 * (GigaAM + Whisper): на кусках длиннее ~100 символов (предложение на 200,
 * склеенный ответ на 30 с) Supertonic детерминированно «уезжает» — проглатывает
 * слова и переставляет буквы, короткие куски читаются чисто. Поэтому длинное
 * предложение обязано резаться, даже если его конец уже пришёл.
 *
 * Первый кусок специально короче ([firstChunkChars]): ориентир TTFA — первый
 * звук за ~1 с, а предложение на 4 с звука синтезируется 1.3 с. Короткий
 * первый кусок укладывается в окно, длинный — нет.
 */
class SentenceChunker(
    private val maxChars: Int = 90,
    private val firstChunkChars: Int = 60,
) {
    private var buffer = StringBuilder()
    private var firstChunkDone = false

    /**
     * Состояние «внутри код-блока», которое переживает отдельные [push].
     *
     * Вырезать фенсы одним `Regex` на каждом куске недостаточно: чанкер режет
     * по 220 символам и переводам строк, и открывающий ``` с содержимым легко
     * оказывались в РАЗНЫХ кусках. Куску с открывающим фенсом доставалась
     * разметка, и [SpeechFilter] выбрасывал его целиком, а внутренности без
     * разметки проходили как обычный текст — код читался вслух («kotlin val
     * backlog = playUntil.get() - playedFrames(t)»), хотя должен молчать.
     * Поэтому блок кода отсекается здесь, на входе, пока он ещё одно целое;
     * [SpeechFilter] остаётся второй страховкой для готового куска.
     */
    private val fence = FenceSkipper()

    /** Добавляет новый текст, возвращает куски, готовые к синтезу. */
    fun push(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        buffer.append(fence.feed(text))
        return drain(force = false)
    }

    /** Конец ответа: отдаёт остаток буфера, даже без знака конца предложения. */
    fun flush(): List<String> = drain(force = true)

    fun reset() {
        buffer = StringBuilder()
        firstChunkDone = false
        fence.reset()
    }

    /**
     * Длина невыданного буфера — для диагностики и тестов.
     *
     * Именно `getPendingChars()`, а не свойство: так вызывает androidTest
     * `SmokeTtsTest`, написанный мобильным агентом против боевого DEX. Ломать его
     * ради идиоматичности смысла нет — тест ловит главный дефект плеера.
     */
    fun getPendingChars(): Int = buffer.length

    private fun drain(force: Boolean): List<String> {
        val out = ArrayList<String>(2)
        while (true) {
            val chunk = takeChunk(force) ?: break
            if (chunk.isNotBlank()) out += chunk
        }
        return out
    }

    private fun takeChunk(force: Boolean): String? {
        if (buffer.isEmpty()) return null

        val limit = if (firstChunkDone) maxChars else firstChunkChars
        val text = buffer.toString()

        // Граница не дальше лимита: конец предложения, перевод строки, `;`/`:`.
        // Жёсткая граница ЗА лимитом не годится: отдать 200-символьное
        // предложение целиком — это и есть та каша, ради которой лимит введён.
        // Тогда режем по запятой/тире/пробелу, не дожидаясь конца предложения.
        var boundary = findSentenceBoundary(text, limit).takeIf { it in 1..limit } ?: 0
        if (boundary == 0 && (text.length > limit || force)) boundary = longCut(text, limit)
        if (boundary == 0) return null

        // Без trim(): пробел после знака конца предложения принадлежит разрыву
        // и уезжает в начало следующего куска. Обрезка здесь роняла его, и склейка
        // кусков переставала совпадать с исходным текстом («проверки.Второе»).
        // Для синтеза ведущий пробел безобиден, для потока текста — потеря данных.
        val chunk = text.substring(0, boundary)
        buffer = StringBuilder(text.substring(boundary))
        if (chunk.isNotBlank()) firstChunkDone = true
        return chunk
    }

    /**
     * Разрез, когда готовой границы в пределах [limit] нет.
     *
     * Последний знак препинания внутри лимита (запятая/тире, за которым пробел)
     * или последний пробел; если нет ни того ни другого — сам лимит. Знак
     * остаётся в конце куска, чтобы пауза синтеза пришлась туда же, где была
     * в тексте. Дефис (`код-блок`, `opencode-mobile`) не режем: это часть слова.
     */
    private fun longCut(
        text: String,
        limit: Int,
    ): Int {
        if (text.length <= limit) return text.length
        var punct = 0
        var space = 0
        for (i in 0 until limit) {
            val c = text[i]
            if (isPause(text, i)) {
                punct = i + 1
            } else if (c.isWhitespace()) {
                space = i + 1
            }
        }
        return when {
            punct > 0 -> punct
            space > 0 -> space
            else -> limit
        }
    }

    /** Запятая или тире, за которым пробел: место для паузы. Дефис не трогаем. */
    private fun isPause(
        text: String,
        i: Int,
    ): Boolean {
        val c = text[i]
        if (c != ',' && c != '—' && c != '–') return false
        return i + 1 < text.length && text[i + 1].isWhitespace()
    }
}

/**
 * Вырезает из потока блоки кода, помня режим между вызовами.
 *
 * [feed] приходит обрывками по несколько символов, поэтому тройной бэктик может
 * приехать как «`» + «``». Бэктики копятся в [ticks] до первого обычного
 * символа: три и больше переключают режим, один-два — это инлайн-код, его
 * возвращаем в текст как есть (символы снимает [SpeechFilter], а слово внутри
 * читается — за это боролся фикс 09.12).
 */
private class FenceSkipper {
    private var inFence = false
    private var ticks = 0

    fun feed(text: String): String {
        val out = StringBuilder(text.length)
        for (c in text) {
            if (c == '`') {
                ticks++
                continue
            }
            if (ticks > 0) {
                if (ticks >= FENCE_LEN) {
                    inFence = !inFence
                } else if (!inFence) {
                    repeat(ticks) { out.append('`') }
                }
                ticks = 0
            }
            if (!inFence) out.append(c)
        }
        return out.toString()
    }

    fun reset() {
        inFence = false
        ticks = 0
    }

    private companion object {
        /** Длина маркера код-блока в markdown. */
        const val FENCE_LEN = 3
    }
}
