package org.opencode.mobile.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Санитайзер проверяется на тех же фразах, что ломали слух на приёмке
 * APK 219–221. Минимальные пары взяты из реальных ответов агента: «Дом номер
 * пять, цена сто рублей» распознаватели слышали чисто, а «Дом № 5, цена 100 ₽»
 * — кашей у обоих, значит портит синтез, а не распознавание.
 */
class SpeechSanitizerTest {
    @Test
    fun `номер и рубль читаются словами`() {
        assertEquals(
            "Дом номер 5, цена 100 рублей",
            SpeechSanitizer.sanitize("Дом № 5, цена 100 ₽"),
        )
    }

    @Test
    fun `длинное тире становится паузой`() {
        assertEquals(
            "Это тест, и точка.",
            SpeechSanitizer.sanitize("Это тест — и точка."),
        )
    }

    @Test
    fun `многоточие одним символом становится точкой`() {
        assertEquals("Ну. ладно", SpeechSanitizer.sanitize("Ну… ладно"))
    }

    @Test
    fun `типографские кавычки не читаются`() {
        assertEquals(
            "Он сказал привет.",
            SpeechSanitizer.sanitize("Он сказал „привет“."),
        )
    }

    @Test
    fun `путь с латиницей вырезается, а не произносится`() {
        // Раньше здесь была каша у GigaAM и Whisper: «diagnostics/stt/wav/»
        // читалось как бессвязный набор звуков.
        assertEquals(
            "Диагностика лежит в папке и в ридми.",
            SpeechSanitizer.sanitize("Диагностика лежит в папке diagnostics/stt/wav/ и в README."),
        )
    }

    @Test
    fun `частые термины читаются по-русски`() {
        assertEquals("вейв", SpeechSanitizer.sanitize("WAV"))
        assertEquals("ридми", SpeechSanitizer.sanitize("README"))
        assertEquals("си ай", SpeechSanitizer.sanitize("CI"))
        assertEquals("гитхаб", SpeechSanitizer.sanitize("GitHub"))
        assertEquals("котлин", SpeechSanitizer.sanitize("Kotlin"))
        assertEquals("апк", SpeechSanitizer.sanitize("APK"))
    }

    @Test
    fun `термин с русским окончанием склеивается`() {
        assertEquals(
            "проверил вейвами",
            SpeechSanitizer.sanitize("проверил WAV-ами"),
        )
    }

    @Test
    fun `неизвестное слово транслитерируется`() {
        assertEquals("хелло", SpeechSanitizer.sanitize("hello"))
    }

    @Test
    fun `неизвестная аббревиатура читается по буквам`() {
        assertEquals("эф эф ти", SpeechSanitizer.sanitize("FFT"))
    }

    @Test
    fun `эмодзи и символы вне словаря вырезаются`() {
        val out = SpeechSanitizer.sanitize("смайл 🔥 тут | @ \\")
        assertEquals("смайл тут", out)
        assertFalse(out.contains("🔥"))
    }

    @Test
    fun `из одного мусора получается пустая строка`() {
        assertEquals("", SpeechSanitizer.sanitize("— … 🔥 | @"))
    }

    @Test
    fun `обычный русский текст не меняется`() {
        val text = "Привет, мир! Диагностика лежит в папке диагностики."
        assertEquals(text, SpeechSanitizer.sanitize(text))
    }

    @Test
    fun `ё и й остаются на месте`() {
        // В словаре модели их нет отдельными кодпойнтами, но декодер раскладывает
        // их в диакритику и читает верно — руками портить нельзя.
        assertEquals("щёлкнул йод", SpeechSanitizer.sanitize("щёлкнул йод"))
    }

    @Test
    fun `цифра после латиницы отделяется пробелом`() {
        // Раньше «IPv6» уходило в RuNumbers как «ипв6»: цифры приклеены к
        // «слову», значит идентификатор, значит не читаем. На слух — каша у обеих
        // ASR. Теперь буквенная часть читается по буквам, цифра — числом.
        assertEquals("ай пи ви 6", SpeechSanitizer.sanitize("IPv6"))
        assertEquals("кс 86", SpeechSanitizer.sanitize("x86"))
        assertEquals("ша 256", SpeechSanitizer.sanitize("sha256"))
        // Длинная буквенная часть остаётся транслитерацией (c→к, h→х), но цифры
        // всё равно отдельно: «ааркх 64», а не «ааркх64».
        assertEquals("ааркх 64", SpeechSanitizer.sanitize("AArch64"))
    }

    @Test
    fun `версия с латинской приставкой не склеивается`() {
        // v2.6.1: без пробела RuNumbers видел «в2» и бросал всё число сырым.
        assertEquals("в 2.6.1", SpeechSanitizer.sanitize("v2.6.1"))
    }
}
