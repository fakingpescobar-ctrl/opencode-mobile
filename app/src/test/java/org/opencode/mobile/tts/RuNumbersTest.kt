package org.opencode.mobile.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Числа в русские слова перед синтезом.
 *
 * Это не косметика: Supertonic произносит «59 записей» по-английски, а мобильный
 * агент состоит из чисел почти целиком. Тесты держат три вещи, которые легко
 * сломать незаметно:
 *
 *  - **формы множественного числа.** «21 запись», «2 записи», «5 записей» и
 *    «тысяча/тысячи/тысяч» — это грамматика, а не счёт: число 11 здесь
 *    внезапно «одиннадцать записей»;
 *  - **неприклеенные идентификаторы.** «AArch64», «utf8», «H.264» читать
 *    словами нельзя, это имена;
 *  - **версии.** «2.0.15» читается поразрядно: «два ноль точка пятнадцать».
 */
class RuNumbersTest {
    // ---------- integer(): разряды и склонения ----------

    @Test
    fun integer_zeroIsSpelled() {
        assertEquals("ноль", RuNumbers.integer(0))
    }

    @Test
    fun integer_negativeIsNotSpoken() {
        assertNull(RuNumbers.integer(-1))
        assertNull(RuNumbers.integer(Long.MIN_VALUE))
    }

    @Test
    fun integer_onesAndTeens() {
        assertEquals("один", RuNumbers.integer(1))
        assertEquals("два", RuNumbers.integer(2))
        assertEquals("десять", RuNumbers.integer(10))
        assertEquals("одиннадцать", RuNumbers.integer(11))
        assertEquals("девятнадцать", RuNumbers.integer(19))
    }

    @Test
    fun integer_tensUseTensTable() {
        assertEquals("двадцать", RuNumbers.integer(20))
        assertEquals("сорок пять", RuNumbers.integer(45))
        assertEquals("девяносто девять", RuNumbers.integer(99))
    }

    @Test
    fun integer_hundreds() {
        assertEquals("сто", RuNumbers.integer(100))
        assertEquals("сто один", RuNumbers.integer(101))
        assertEquals("двести пятьдесят", RuNumbers.integer(250))
        assertEquals("девятьсот девяносто девять", RuNumbers.integer(999))
    }

    /** «тысяча» женского рода: 2000 = «две тысячи», а не «два тысячи». */
    @Test
    fun integer_thousandsAreFeminine() {
        assertEquals("тысяча", RuNumbers.integer(1_000))
        assertEquals("тысяча один", RuNumbers.integer(1_001))
        assertEquals("две тысячи", RuNumbers.integer(2_000))
        assertEquals("пять тысяч", RuNumbers.integer(5_000))
        assertEquals("двадцать одна тысяча", RuNumbers.integer(21_000))
        assertEquals("сто тысяч", RuNumbers.integer(100_000))
    }

    @Test
    fun integer_bigScales() {
        assertEquals("один миллион", RuNumbers.integer(1_000_000))
        assertEquals("два миллиона", RuNumbers.integer(2_000_000))
        assertEquals("пять миллионов", RuNumbers.integer(5_000_000))
        assertEquals("один миллиард", RuNumbers.integer(1_000_000_000))
        assertEquals("два миллиарда", RuNumbers.integer(2_000_000_000))
        assertEquals("один триллион", RuNumbers.integer(1_000_000_000_000))
    }

    /** Разряды склеиваются, а не теряются: «триллион пятьсот миллиардов». */
    @Test
    fun integer_scalesCombine() {
        assertEquals("один триллион пятьсот миллиардов", RuNumbers.integer(1_500_000_000_000))
    }

    // ---------- convert(): числа в тексте ----------

    @Test
    fun convert_textWithoutDigitsIsUntouched() {
        assertEquals("", RuNumbers.convert(""))
        assertEquals("ничего тут нет", RuNumbers.convert("ничего тут нет"))
    }

    @Test
    fun convert_numberInSentence() {
        assertEquals("пятьдесят девять записей", RuNumbers.convert("59 записей"))
        assertEquals("Android шестнадцать", RuNumbers.convert("Android 16"))
    }

    @Test
    fun convert_decimalWithComma() {
        assertEquals("семьдесят шесть целых три десятых с", RuNumbers.convert("76,3 с"))
        assertEquals("ноль целых двадцать пять сотых", RuNumbers.convert("0,25"))
    }

    /**
     * Целая часть дроби согласуется по-русски: «одна целая», «две целых».
     * Раньше всегда было «один целых» — ошибка слышна на «1,5».
     */
    @Test
    fun convert_decimalWholePartInflects() {
        assertEquals("одна целая пять десятых", RuNumbers.convert("1,5"))
        assertEquals("две целых пять десятых", RuNumbers.convert("2,5"))
        assertEquals("три целых пять десятых", RuNumbers.convert("3,5"))
        assertEquals("двадцать одна целая пять десятых", RuNumbers.convert("21,5"))
        assertEquals("двадцать две целых пять десятых", RuNumbers.convert("22,5"))
        assertEquals("одиннадцать целых пять десятых", RuNumbers.convert("11,5"))
    }

    /** Проценты склоняются по самому числу: 1 процент, 2 процента, 5 процентов. */
    @Test
    fun convert_percentInflects() {
        assertEquals("один процент", RuNumbers.convert("1%"))
        assertEquals("два процента", RuNumbers.convert("2%"))
        assertEquals("пять процентов", RuNumbers.convert("5%"))
        assertEquals("одиннадцать процентов", RuNumbers.convert("11%"))
        assertEquals("двадцать один процент", RuNumbers.convert("21%"))
        assertEquals("восемьдесят пять процентов", RuNumbers.convert("85%"))
    }

    /**
     * Пробел перед знаком не отменяет процент. Проба 10.12: «15 %» и «100 %»
     * звучали как просто числа, слово «процентов» терялось.
     */
    @Test
    fun convert_percentWithSpaceInflects() {
        assertEquals("пятнадцать процентов", RuNumbers.convert("15 %"))
        assertEquals("сто процентов", RuNumbers.convert("100 %"))
        assertEquals("один процент", RuNumbers.convert("1 %"))
        assertEquals("две целых пять десятых процента", RuNumbers.convert("2,5 %"))
    }

    /** У дроби и версии процент не склоняется по первой группе числа. */
    @Test
    fun convert_percentAfterFractionAndVersion() {
        assertEquals("одна целая пять десятых процента", RuNumbers.convert("1,5 %"))
        assertEquals("два точка ноль точка пятнадцать процентов", RuNumbers.convert("2.0.15%"))
    }

    /**
     * Слэш между числами — «на»: «работает 24/7» звучало как «двадцать четыре
     * семь». Между словами — пауза: «и/или» терял союз и звучал «или».
     */
    @Test
    fun convert_slashIsSpoken() {
        assertEquals("двадцать четыре на семь", RuNumbers.convert("24/7"))
        assertEquals("работает двадцать четыре на семь", RuNumbers.convert("работает 24/7"))
        assertEquals("и или", RuNumbers.convert("и/или"))
    }

    /** Версии читаются поразрядно, без «целых» и без молчаливого пропуска. */
    @Test
    fun convert_versionIsReadDigitwise() {
        assertEquals("два точка ноль точка пятнадцать", RuNumbers.convert("2.0.15"))
        assertEquals("один точка два точка три точка четыре", RuNumbers.convert("1.2.3.4"))
    }

    /** Цифры внутри идентификаторов — часть имени, читать их словами нельзя. */
    @Test
    fun convert_identifiersStayUntouched() {
        assertEquals("AArch64", RuNumbers.convert("AArch64"))
        assertEquals("utf8", RuNumbers.convert("utf8"))
        assertEquals("base64", RuNumbers.convert("base64"))
        assertEquals("gpt-4", RuNumbers.convert("gpt-4"))
        assertEquals("H.264", RuNumbers.convert("H.264"))
        assertEquals("5кг", RuNumbers.convert("5кг"))
    }

    /** Числа длиннее лимита и неоднозначный разделитель остаются как есть. */
    @Test
    fun convert_unsupportedShapesStayUntouched() {
        assertEquals("1234567890123456", RuNumbers.convert("1234567890123456"))
        assertEquals("1,234.56", RuNumbers.convert("1,234.56"))
    }

    /** Хвостовые точки/запятые не входят в число, но остаются в тексте. */
    @Test
    fun convert_trailingSeparatorStays() {
        assertEquals("один.", RuNumbers.convert("1."))
        assertEquals("сорок два.", RuNumbers.convert("42."))
    }

    /** Запятая с пробелом — это список, а не десятичная дробь. */
    @Test
    fun convert_commaFollowedBySpaceIsListSeparator() {
        assertEquals("модель пятнадцать, пять ГБ", RuNumbers.convert("модель 15, 5 ГБ"))
    }

    /** ASCII-минус перед числом читается словом; дефис в имени — нет. */
    @Test
    fun convert_negativeIsSpoken() {
        assertEquals("минус сорок два", RuNumbers.convert("-42"))
        assertEquals("температура минус пять", RuNumbers.convert("температура -5"))
        assertEquals("gpt-4", RuNumbers.convert("gpt-4"))
        assertEquals("пять-шесть", RuNumbers.convert("5-6"))
    }

    /**
     * Пробел внутри цифр — разделитель тысяч, а не граница трёх чисел.
     * Баг 09.12: «44 100 герц» звучало как «сорок четыре сто герц».
     */
    @Test
    fun convert_spaceGroupedThousandsAreOneNumber() {
        assertEquals(
            "сто восемьдесят восемь миллионов семьсот девяносто тысяч двести одиннадцать байт",
            RuNumbers.convert("188 790 211 байт"),
        )
        assertEquals("сорок четыре тысячи сто герц", RuNumbers.convert("44 100 герц"))
        assertEquals("десять тысяч", RuNumbers.convert("10 000"))
        assertEquals("две тысячи пятьсот", RuNumbers.convert("2\u00A0500"))
    }

    /** Список через пробел остаётся списком: группируются только тройки цифр. */
    @Test
    fun convert_shortNumbersInAListStaySeparate() {
        assertEquals("два и пять", RuNumbers.convert("2 и 5"))
        assertEquals("модель пятнадцать, пять ГБ", RuNumbers.convert("модель 15, 5 ГБ"))
    }

    /**
     * Запятая после числа — разделитель списка, а не разряд тысяч.
     * Баг 09.12 (APK 219): «5, 188 790 211» читалось «пять миллиардов сто
     * восемьдесят восемь миллионов…», а «0.36, 188 790 211» синтезировалось
     * сырыми цифрами целиком — дробь «0.36» приклеивала себе «188» в дробную часть.
     */
    @Test
    fun convert_commaSeparatedNumbersAreNotMerged() {
        assertEquals(
            "пять, сто восемьдесят восемь миллионов семьсот девяносто тысяч двести одиннадцать",
            RuNumbers.convert("5, 188 790 211"),
        )
        assertEquals(
            "ноль целых тридцать шесть сотых, сто восемьдесят восемь миллионов семьсот девяносто тысяч двести одиннадцать байт",
            RuNumbers.convert("0.36, 188 790 211 байт"),
        )
    }

    /**
     * Та же граница, но без пробела после запятой: «0.36,188» — это «0.36» и
     * «188», а не дробь с шестью знаками. Раньше токен с двумя разделителями
     * целиком оставался цифрами и звучал сырым.
     */
    @Test
    fun convert_commaWithoutSpaceSplitsValues() {
        assertEquals(
            "ноль целых тридцать шесть сотых, сто восемьдесят восемь байт",
            RuNumbers.convert("0.36,188 байт"),
        )
        assertEquals("две целых пять десятых, три", RuNumbers.convert("2.5,3"))
    }

    /** Европейская запись тысяч не угадывается: «1.234,56» остаётся как есть. */
    @Test
    fun convert_groupedThousandsStayUntouched() {
        assertEquals("1.234,56", RuNumbers.convert("1.234,56"))
    }

    /**
     * Процент после смешанного токена вешается на последнее значение.
     *
     * «1.5,2 %» — это два значения, а не одна дробь: запятая здесь граница, и
     * знак относится к последнему числу. Раньше «%» оставался в тексте сырым,
     * потому что ветка процентов в смешанный разбор не заходила.
     */
    @Test
    fun convert_percentFollowsLastMixedValue() {
        assertEquals(
            "одна целая пять десятых, два процента",
            RuNumbers.convert("1.5,2 %"),
        )
        assertEquals(
            "ноль целых тридцать шесть сотых, сто восемьдесят восемь процентов",
            RuNumbers.convert("0.36,188%"),
        )
        assertEquals("одна целая пять десятых, один процент", RuNumbers.convert("1.5,1 %"))
    }

    /** Европейская запись с процентом остаётся сырой: её по-прежнему не угадываем. */
    @Test
    fun convert_groupedThousandsPercentStayUntouched() {
        assertEquals("1.234,56 %", RuNumbers.convert("1.234,56 %"))
    }
}
