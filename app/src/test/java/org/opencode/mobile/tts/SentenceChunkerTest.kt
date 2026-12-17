package org.opencode.mobile.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Нарезка потока на куски: код-блоки должны молчать, слова — оставаться.
 *
 * Зачем тест: боевой путь режет ответ чанкером, а фильтр применяет к каждому
 * куску отдельно. Из-за этого ``` и его содержимое попадали в разные куски:
 * кусок с открывающим фенсом выбрасывался, а внутренности без разметки
 * читались вслух. Тест держит сквозной путь «дельты → чанкер → фильтр».
 */
class SentenceChunkerTest {
    private fun speak(deltas: List<String>): List<String> {
        val chunker = SentenceChunker()
        val chunks = deltas.flatMap { chunker.push(it) } + chunker.flush()
        return chunks.mapNotNull(SpeechFilter::speechableText)
    }

    @Test
    fun `код-блок между фразами молчит`() {
        val spoken =
            speak(
                listOf(
                    "Первая фраза ответа.",
                    "\n```kotlin\nval backlog = playUntil.get() - playedFrames(t)\n```\n",
                    "Вторая фраза ответа.",
                ),
            )
        assertEquals(listOf("Первая фраза ответа.", "Вторая фраза ответа."), spoken)
    }

    @Test
    fun `фенс, разорванный на куски, всё равно молчит`() {
        val spoken = speak(listOf("Начало. `", "``kotlin\nval x = 1\n`", "`` Конец."))
        assertEquals(listOf("Начало.", "Конец."), spoken)
    }

    @Test
    fun `инлайн-бэктики читаются вместе со словом`() {
        val spoken = speak(listOf("Проверил `sha256` — совпало."))
        assertEquals(listOf("Проверил sha256 — совпало."), spoken)
    }

    @Test
    fun `текст после код-блока не теряется`() {
        val spoken =
            speak(
                listOf(
                    "Смотри:",
                    "\n```\ncode\n```\n",
                    "А вот эта фраза после блока кода должна прозвучать полностью.",
                ),
            )
        assertEquals(
            listOf(
                "Смотри:",
                "А вот эта фраза после блока кода должна прозвучать полностью.",
            ),
            spoken,
        )
    }

    /**
     * Оборванный ответ внутри фенса: после открывающего ``` до конца текста
     * кода больше нет. Решено молчать: всё, что оказалось внутри блока, —
     * код, и читать его вслух нельзя (аудит 10.12: чанкер и SpeechFilter
     * расходились, теперь поведение закреплено тестом).
     */
    @Test
    fun `обрыв ответа внутри фенса замолкает до конца`() {
        val spoken = speak(listOf("Готово, вот код:", "\n```kotlin\nval x = 1\nещё код"))
        assertEquals(listOf("Готово, вот код:"), spoken)
    }

    /**
     * 17.12: длинное предложение (200 символов) Supertonic прочёл кашей —
     * проглатывал слова и переставлял буквы. Короткие куски читаются чисто,
     * поэтому лимит должен резать предложение, даже если его конец уже пришёл.
     */
    @Test
    fun `длинное предложение режется по запятой, а не отдаётся целиком`() {
        val sentence =
            "Записал правило в память: если фразы уже озвучены через мост — " +
                "в чате их не дублировать, а если надо показать текстом, " +
                "прятать в код-блок (нарратор код-блоки пропускает)."
        val chunker = SentenceChunker()
        val chunks = chunker.push(sentence) + chunker.flush()
        assertTrue("ожидалось несколько кусков, получилось ${chunks.size}", chunks.size > 1)
        for (chunk in chunks) {
            assertTrue("кусок длиннее лимита 90: ${chunk.length}", chunk.length <= 90)
        }
        assertEquals("склейка кусков изменила текст", sentence, chunks.joinToString(""))
    }

    @Test
    fun `длинный текст без знаков режется по пробелу`() {
        val text = (1..40).joinToString(" ") { "слово$it" }
        val chunker = SentenceChunker()
        val chunks = chunker.push(text) + chunker.flush()
        assertEquals("склейка кусков изменила текст", text, chunks.joinToString(""))
        for (chunk in chunks) {
            assertTrue("кусок длиннее лимита 90: ${chunk.length}", chunk.length <= 90)
            assertTrue(
                "кусок оборван посреди слова: «${chunk.takeLast(12)}»",
                chunk.endsWith(" ") || chunk == chunks.last(),
            )
        }
    }

    @Test
    fun `слово длиннее лимита режется по лимиту`() {
        val text = "а".repeat(120)
        val chunker = SentenceChunker()
        val chunks = chunker.push(text) + chunker.flush()
        assertEquals("склейка кусков изменила текст", text, chunks.joinToString(""))
        assertTrue("кусок длиннее лимита 90: ${chunks.maxOf { it.length }}", chunks.all { it.length <= 90 })
    }
}
