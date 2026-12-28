package org.opencode.mobile.tts.silero

import org.opencode.mobile.tts.silero.text.Ssml

/**
 * Готовый звук коротких фраз Silero: повтор того же текста тем же голосом и
 * темпом отдаётся из памяти без прогона модели — короткие ответы вроде
 * «Готово.» и превью голоса при тапе по нему не ждут загрузку каждый раз.
 *
 * Кэшируются только короткие фразы ([MAX_TEXT] символов) и не SSML; ключ
 * включает пак, голос, темп и текст. Хранится не больше [budgetBytes] звука,
 * дольше всех не звучавшее вытесняется первым (LRU).
 */
internal class SileroPhraseCache(
    private val budgetBytes: Long = DEFAULT_BUDGET_BYTES,
) {
    private class Entry(
        val samples: FloatArray,
        val sampleRate: Int,
    ) {
        val bytes: Long get() = samples.size * BYTES_PER_SAMPLE + HEADER_BYTES
    }

    private val map = LinkedHashMap<String, Entry>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private var bytes = 0L

    @Synchronized
    fun get(key: String): Cached? = map[key]?.let { Cached(it.samples, it.sampleRate) }

    @Synchronized
    fun put(
        key: String,
        samples: FloatArray,
        sampleRate: Int,
    ) {
        val entry = Entry(samples, sampleRate)
        if (entry.bytes > budgetBytes / MAX_SINGLE_SHARE) return
        map.remove(key)?.let { bytes -= it.bytes }
        map[key] = entry
        bytes += entry.bytes
        val iterator = map.entries.iterator()
        while (bytes > budgetBytes && iterator.hasNext()) {
            bytes -= iterator.next().value.bytes
            iterator.remove()
        }
    }

    @Synchronized
    fun clear() {
        map.clear()
        bytes = 0L
    }

    @get:Synchronized
    val size: Int get() = map.size

    data class Cached(
        val samples: FloatArray,
        val sampleRate: Int,
    )

    companion object {
        const val MAX_TEXT = 80
        const val DEFAULT_BUDGET_BYTES = 12L shl 20
        private const val MAX_SINGLE_SHARE = 4
        private const val BYTES_PER_SAMPLE = 4L
        private const val HEADER_BYTES = 64L
        private const val INITIAL_CAPACITY = 64
        private const val LOAD_FACTOR = 0.75f

        fun eligible(text: String): Boolean = text.isNotBlank() && text.length <= MAX_TEXT && !Ssml.isSsml(text)

        fun key(
            text: String,
            voice: String,
            speed: Float,
            pack: String,
        ): String = "$pack|$voice|$speed|$text"
    }
}
