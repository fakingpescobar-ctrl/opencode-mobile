package org.opencode.mobile.tts.silero

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.opencode.mobile.tts.silero.text.Normalizer
import org.opencode.mobile.tts.silero.text.Rules

/**
 * Этап 2, группа 1: портированный из ruvoice-tts нормализатор текста.
 * Проверяем классические фразы приёмки: числа, дроби, время, порядковые.
 * Данные движка (morph.bin и т.п.) в JVM-тестах не подключены — как у
 * upstream в режиме «без ассета».
 */
class SileroNormalizerTest {
    private val allowed = "!+,-.:;?абвгдежзийклмнопрстуфхцчшщъыьэюяё–… "

    private fun prepare(text: String): String = Normalizer.prepare(text, allowed, Rules())

    private fun assertSpelled(
        out: String,
        vararg parts: String,
    ) {
        assertFalse("в выводе остались цифры: $out", out.any { it.isDigit() })
        for (part in parts) {
            assertTrue("нет «$part» в: $out", out.contains(part))
        }
    }

    @Test
    fun castleOnDonWithFiveOClock() {
        val out = prepare("Замок на Дону открыли в 5 часов.")
        assertSpelled(out, "замок", "дону", "открыли", "пять", "час")
    }

    @Test
    fun decimalFractionOneAndHalfBillion() {
        val out = prepare("1,5 миллиарда")
        assertSpelled(out, "цел", "десятых", "миллиард")
    }

    @Test
    fun clockTwentyFifteen() {
        val out = prepare("20:15")
        assertSpelled(out, "двадцать", "пятнадцать")
    }

    @Test
    fun ordinalInFifthGrade() {
        val out = prepare("в 5 классе")
        assertSpelled(out, "пят", "класс")
    }

    @Test
    fun allowedFilterKeepsOnlyModelAlphabet() {
        val out = prepare("Замок на Дону, открыли в 5 часов.")
        val allowedSet = allowed.toSet()
        assertTrue(out.isNotEmpty())
        assertTrue("символы вне словаря модели: $out", out.all { it in allowedSet })
    }

    @Test
    fun noDigitsSurviveInAnyPreparedText() {
        for (text in listOf("В 2026 году", "12 марта 1999 года", "3,14 радиана", "цена 250 рублей")) {
            val out = prepare(text)
            assertFalse("цифры в: $text -> $out", out.any { it.isDigit() })
        }
    }
}
