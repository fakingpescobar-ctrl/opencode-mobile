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
    fun `готовый знак ударения не разрывает слово`() {
        // 17.12: «ре́по» с уже готовым U+0301 из текста чата превращалось в
        // «ре по» — знак уходил в «неизвестные символы» и становился пробелом.
        // Знак снимаем; живой путь потом расставит ударения сам (RUAccent).
        assertEquals("с «репо».", SpeechSanitizer.sanitize("с «ре́по»."))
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

    @Test
    fun `чужие алфавиты не доходят до синтеза`() {
        // isSupported пропускал любую букву любого алфавита: греческий,
        // китайский, арабский и диакритика шли в модель, у которой их нет в
        // словаре, — та же порча соседних слов, что у тире и №.
        assertEquals("тест", SpeechSanitizer.sanitize("тест αβγ 世界 مرحبا"))
    }

    @Test
    fun `дефис внутри пути не режет путь на части`() {
        // Раньше порядок был «дефис → путь», и от «node‑js/foo.txt» оставался
        // огрызок «node», который потом произносился. Теперь путь вырезается
        // целиком, в том числе с типографским дефисом внутри токена.
        assertEquals("Смотри и всё", SpeechSanitizer.sanitize("Смотри node\u2011js/foo.txt и всё"))
    }

    @Test
    fun `висячий предлог перед знаком уходит вместе со словом`() {
        // Прежнее правило знало только «в»: «на .», «с ,», «по .» оставались
        // и читались как отдельные предлоги с паузой.
        assertEquals("Отчёт лежит.", SpeechSanitizer.sanitize("Отчёт лежит в ."))
        assertEquals("Смотрит.", SpeechSanitizer.sanitize("Смотрит на ."))
        assertEquals("Список, и всё.", SpeechSanitizer.sanitize("Список с , и всё."))
        assertEquals(
            "Думал об этом, а получилось!",
            SpeechSanitizer.sanitize("Думал об этом, а получилось!"),
        )
    }

    @Test
    fun `предлог в конце куска не режется`() {
        // Чанкер режет длинный ответ по пробелу, и «положил в» в конце куска —
        // начало фразы. Удалять здесь предлог значит терять слово на стыке.
        assertEquals("положил в", SpeechSanitizer.sanitize("положил в"))
        assertEquals("положил на", SpeechSanitizer.sanitize("положил на"))
    }
}
