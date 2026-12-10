package org.opencode.mobile.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Правила «что из ответа агента читается вслух».
 *
 * Зачем тест: до 18.11 фраза с одним `бэктиком` выбрасывалась целиком, и агент,
 * который пишет «Проверил `sha256` — совпало», молчал всем предложением. Замер
 * по восьми реальным ответам (42 куска) дал 26% годных: 31 кусок терялся из-за
 * разметки. 09.12 выяснилось, что и вырезание кода из фразы звучит как пропуск
 * слова, поэтому тесты держат оба правила: бэктики читаются, фенсы и таблицы нет.
 */
class SpeechFilterTest {
    @Test
    fun `фраза с инлайн-кодом читается вместе с кодом`() {
        val spoken = SpeechFilter.speechableText("Проверил `sha256` — совпало.")
        assertNotNull(spoken)
        assertEquals("Проверил sha256 — совпало.", spoken)
    }

    @Test
    fun `слово в бэктиках не выпадает из речи`() {
        // Баг 09.12: «Прогоню логику `SentenceChunker` в симуляции» звучало без
        // имени, потому что инлайн-код вырезался вместе с содержимым.
        val spoken = SpeechFilter.speechableText("Прогоню боевую логику `SentenceChunker` в симуляции:")
        assertEquals("Прогоню боевую логику SentenceChunker в симуляции:", spoken)
    }

    @Test
    fun `строка таблицы не читается`() {
        assertNull(SpeechFilter.speechableText("| POSTED | 255 |"))
    }

    @Test
    fun `код-блок не читается`() {
        assertNull(SpeechFilter.speechableText("```\nval x = 1\n```"))
    }

    @Test
    fun `обычная проза не меняется`() {
        val text = "Тик закрыт, ответов шесть, провалов нет."
        assertEquals(text, SpeechFilter.speechableText(text))
    }

    @Test
    fun `одиночный бэктик не делает фразу нечитаемой`() {
        assertTrue(SpeechFilter.isSpeechable("Проверил `sha256` — совпало."))
    }

    @Test
    fun `фраза с числами читается целиком`() {
        // Баг 09.12: цифры и пробелы шли в знаменатель, и фраза с числами
        // («26 букв на 64 символа» = 0.41) выбрасывалась целиком. Человек слышал
        // только её начало.
        val text = "Числа тоже важны: rtf 0.36, 188 790 211 байт и 44 100 герц."
        assertEquals(text, SpeechFilter.speechableText(text))
    }

    @Test
    fun `строка лога без букв не читается`() {
        assertNull(SpeechFilter.speechableText("2026-12-09 09:49:11.028 21548 21548"))
    }

    @Test
    fun `короткое слово с числом не выпадает`() {
        // Баг 09.12 (APK 220): чанкер режет по двоеточию, кусок «Шаг 1:» уходил
        // в фильтр один, не добирал четырёх букв и молчал — пропадало и слово
        // «шаг», и номер. Замер по 16 963 строкам реальных логов: ни одна
        // строка не стала читаемой от этого послабления.
        assertEquals("Шаг 1:", SpeechFilter.speechableText("Шаг 1:"))
        assertEquals("Том 2:", SpeechFilter.speechableText("Том 2:"))
    }

    @Test
    fun `короткий идентификатор с числом по-прежнему мусор`() {
        assertNull(SpeechFilter.speechableText("id=42"))
        assertNull(SpeechFilter.speechableText("v2"))
    }

    @Test
    fun `двухбуквенный ответ больше не молчит`() {
        // Порог в четыре буквы глушил именно такие ответы: агент пишет «Да.»,
        // а в наушниках тишина.
        assertEquals("Да.", SpeechFilter.speechableText("Да."))
        assertEquals("Нет.", SpeechFilter.speechableText("Нет."))
        assertEquals("Ок", SpeechFilter.speechableText("Ок"))
    }

    @Test
    fun `латинский огрызок по-прежнему не читается`() {
        assertNull(SpeechFilter.speechableText("ok"))
    }

    @Test
    fun `после остановки та же реплика не читается с начала`() {
        // Жалоба 10.12: жмёшь стоп, следующий поллинг отдаёт ту же реплику
        // целиком — и озвучка начинает с первого слова. Метка снятого текста
        // заставляет дочитать только хвост.
        val said = "Готово: прогон зелёный, APK собран."
        val same = SpeechFilter.resumePrefix(said, said)
        assertEquals(said, same)
        assertEquals("", SpeechFilter.delta(said, same).text)

        val grown = said + " И ещё абзац."
        val resumed = SpeechFilter.resumePrefix(grown, said)
        assertEquals(" И ещё абзац.", SpeechFilter.delta(grown, resumed).text)
    }

    @Test
    fun `после остановки другой ответ читается целиком`() {
        // Новый ответ короче снятого не должен попасть в Rollback и замолчать.
        assertEquals("", SpeechFilter.resumePrefix("Совсем другой ответ.", "Готово: прогон зелёный."))
    }
}
