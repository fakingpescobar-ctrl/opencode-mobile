/*
 * Ported from ruvoice-tts (https://github.com/kost-t-human/ruvoice-tts).
 * Copyright (c) kost-t-human. Licensed under CC BY-NC-SA 4.0.
 * Unmodified logic; package renamed and assets loaded from app storage.
 */
package org.opencode.mobile.tts.silero.text

/** Падеж. Порядок совпадает с порядком форм в таблицах ниже (индекс = ordinal). */
enum class Case { NOM, GEN, DAT, ACC, INS, PRE }

/** Склонение количественных числительных по падежам (0..Long.MAX_VALUE). */
object Declension {
    // Формы 0..19: [NOM, GEN, DAT, ACC, INS, PRE]
    private val digits = arrayOf(
        arrayOf("ноль", "нуля", "нулю", "ноль", "нулём", "нуле"),
        arrayOf("один", "одного", "одному", "один", "одним", "одном"),
        arrayOf("два", "двух", "двум", "два", "двумя", "двух"),
        arrayOf("три", "трёх", "трём", "три", "тремя", "трёх"),
        arrayOf("четыре", "четырёх", "четырём", "четыре", "четырьмя", "четырёх"),
        arrayOf("пять", "пяти", "пяти", "пять", "пятью", "пяти"),
        arrayOf("шесть", "шести", "шести", "шесть", "шестью", "шести"),
        arrayOf("семь", "семи", "семи", "семь", "семью", "семи"),
        arrayOf("восемь", "восьми", "восьми", "восемь", "восьмью", "восьми"),
        arrayOf("девять", "девяти", "девяти", "девять", "девятью", "девяти"),
        arrayOf("десять", "десяти", "десяти", "десять", "десятью", "десяти"),
        arrayOf("одиннадцать", "одиннадцати", "одиннадцати", "одиннадцать", "одиннадцатью", "одиннадцати"),
        arrayOf("двенадцать", "двенадцати", "двенадцати", "двенадцать", "двенадцатью", "двенадцати"),
        arrayOf("тринадцать", "тринадцати", "тринадцати", "тринадцать", "тринадцатью", "тринадцати"),
        arrayOf("четырнадцать", "четырнадцати", "четырнадцати", "четырнадцать", "четырнадцатью", "четырнадцати"),
        arrayOf("пятнадцать", "пятнадцати", "пятнадцати", "пятнадцать", "пятнадцатью", "пятнадцати"),
        arrayOf("шестнадцать", "шестнадцати", "шестнадцати", "шестнадцать", "шестнадцатью", "шестнадцати"),
        arrayOf("семнадцать", "семнадцати", "семнадцати", "семнадцать", "семнадцатью", "семнадцати"),
        arrayOf("восемнадцать", "восемнадцати", "восемнадцати", "восемнадцать", "восемнадцатью", "восемнадцати"),
        arrayOf("девятнадцать", "девятнадцати", "девятнадцати", "девятнадцать", "девятнадцатью", "девятнадцати"),
    )
    // Женский род — только у 1 и 2, у остальных числительных рода нет.
    private val oneF = arrayOf("одна", "одной", "одной", "одну", "одной", "одной")
    private val twoF = arrayOf("две", "двух", "двум", "две", "двумя", "двух")

    // Десятки, индекс = десяток (2..9), индексы 0,1 не используются.
    private val tens = arrayOf(
        emptyArray(), emptyArray(),
        arrayOf("двадцать", "двадцати", "двадцати", "двадцать", "двадцатью", "двадцати"),
        arrayOf("тридцать", "тридцати", "тридцати", "тридцать", "тридцатью", "тридцати"),
        arrayOf("сорок", "сорока", "сорока", "сорок", "сорока", "сорока"),
        arrayOf("пятьдесят", "пятидесяти", "пятидесяти", "пятьдесят", "пятьюдесятью", "пятидесяти"),
        arrayOf("шестьдесят", "шестидесяти", "шестидесяти", "шестьдесят", "шестьюдесятью", "шестидесяти"),
        arrayOf("семьдесят", "семидесяти", "семидесяти", "семьдесят", "семьюдесятью", "семидесяти"),
        arrayOf("восемьдесят", "восьмидесяти", "восьмидесяти", "восемьдесят", "восьмьюдесятью", "восьмидесяти"),
        arrayOf("девяносто", "девяноста", "девяноста", "девяносто", "девяноста", "девяноста"),
    )

    // Сотни, индекс = сотня (1..9), индекс 0 не используется.
    private val hundreds = arrayOf(
        emptyArray(),
        arrayOf("сто", "ста", "ста", "сто", "ста", "ста"),
        arrayOf("двести", "двухсот", "двумстам", "двести", "двумястами", "двухстах"),
        arrayOf("триста", "трёхсот", "трёмстам", "триста", "тремястами", "трёхстах"),
        arrayOf("четыреста", "четырёхсот", "четырёмстам", "четыреста", "четырьмястами", "четырёхстах"),
        arrayOf("пятьсот", "пятисот", "пятистам", "пятьсот", "пятьюстами", "пятистах"),
        arrayOf("шестьсот", "шестисот", "шестистам", "шестьсот", "шестьюстами", "шестистах"),
        arrayOf("семьсот", "семисот", "семистам", "семьсот", "семьюстами", "семистах"),
        arrayOf("восемьсот", "восьмисот", "восьмистам", "восемьсот", "восьмьюстами", "восьмистах"),
        arrayOf("девятьсот", "девятисот", "девятистам", "девятьсот", "девятьюстами", "девятистах"),
    )

    // Существительное-разряд: формы для количества 1 / 2-4 / 5+ (и 11-14, 0).
    private val thousandForms = arrayOf(
        arrayOf("тысяча", "тысячи", "тысяче", "тысячу", "тысячей", "тысяче"),
        arrayOf("тысячи", "тысяч", "тысячам", "тысячи", "тысячами", "тысячах"),
        arrayOf("тысяч", "тысяч", "тысячам", "тысяч", "тысячами", "тысячах"),
    )
    // Миллион и старше склоняются одинаково: основа + окончание.
    private fun scaleForms(stem: String) = arrayOf(
        arrayOf("", "а", "у", "", "ом", "е"), arrayOf("а", "ов", "ам", "а", "ами", "ах"), arrayOf("ов", "ов", "ам", "ов", "ами", "ах"),
    ).map { row -> Array(6) { stem + row[it] } }.toTypedArray()
    // Делитель и формы, от квинтиллиона до миллиона: весь диапазон Long. Раньше старшим был миллиард, и с триллиона
    // («около 1 026 000 000 000 рублей») below1000 получал больше 999 и падал на hundreds[10].
    private val bigScales = listOf(1_000_000_000_000_000_000L to "квинтиллион", 1_000_000_000_000_000L to "квадриллион",
        1_000_000_000_000L to "триллион", 1_000_000_000L to "миллиард", 1_000_000L to "миллион").map { it.first to scaleForms(it.second) }

    /** 0 → форма «1», 1 → «2-4», 2 → «5+, 11-14» — как согласование числительного с существительным. */
    private fun bucket(n: Long): Int {
        val r100 = n % 100
        val r10 = n % 10
        return when {
            r100 in 11..19 -> 2
            r10 == 1L -> 0
            r10 in 2..4 -> 1
            else -> 2
        }
    }

    private fun digitForms(d: Int, case: Case, feminine: Boolean): String = when {
        feminine && d == 1 -> oneF[case.ordinal]
        feminine && d == 2 -> twoF[case.ordinal]
        else -> digits[d][case.ordinal]
    }

    /** Число 0..999 целиком в падеже, все слова склоняются (сотни, десятки, единицы). */
    private fun below1000(n: Int, case: Case, feminine: Boolean): String {
        if (n == 0) return ""
        val parts = mutableListOf<String>()
        if (n / 100 > 0) parts += hundreds[n / 100][case.ordinal]
        val rest = n % 100
        if (rest in 1..19) parts += digitForms(rest, case, feminine)
        else if (rest >= 20) {
            parts += tens[rest / 10][case.ordinal]
            val u = rest % 10
            if (u > 0) parts += digitForms(u, case, feminine)
        }
        return parts.joinToString(" ")
    }

    private fun scaleWord(forms: Array<Array<String>>, count: Long, case: Case) = forms[bucket(count)][case.ordinal]

    // Окончания полного прилагательного: [NOM, GEN, DAT, ACC, INS, PRE]; винительный — неодушевлённый.
    private val adjM = arrayOf("ый", "ого", "ому", "ый", "ым", "ом")
    private val adjF = arrayOf("ая", "ой", "ой", "ую", "ой", "ой")
    private val adjN = arrayOf("ое", "ого", "ому", "ое", "ым", "ом")
    private val adjPl = arrayOf("ые", "ых", "ым", "ые", "ыми", "ых")

    /**
     * Полное прилагательное: основа + окончание по роду, числу и падежу («государственн» → «государственной»).
     * Основа на к/г/х даёт «-ий/-ие/-им»; одушевлённый винительный (м. р. и мн. ч.) совпадает с родительным.
     */
    fun adjective(stem: String, gender: Gender?, plural: Boolean, case: Case, animate: Boolean = false): String {
        val c = if (case == Case.ACC && animate && (plural || gender != Gender.F && gender != Gender.N)) Case.GEN else case
        val e = (if (plural) adjPl else when (gender) { Gender.F -> adjF; Gender.N -> adjN; else -> adjM })[c.ordinal]
        return stem + if (stem.last() in "кгх") e.replace('ы', 'и') else e
    }

    /** Количественное числительное в падеже. feminine — для 1 и 2 (одна/две, одной/двух…). n ≥ 0. */
    fun cardinal(n: Long, case: Case, feminine: Boolean = false): String {
        if (n == 0L) return digits[0][case.ordinal]
        val parts = mutableListOf<String>()
        var rest = n
        for ((scale, forms) in bigScales) {
            val q = rest / scale
            rest %= scale
            if (q > 0) { parts += below1000(q.toInt(), case, false); parts += scaleWord(forms, q, case) }
        }
        val thousands = rest / 1000L
        rest %= 1000L
        if (thousands > 0) {
            // тысяча — существительное женского рода, само числительное перед ней тоже женского рода
            parts += below1000(thousands.toInt(), case, true)
            parts += scaleWord(thousandForms, thousands, case)
        }
        if (rest > 0) parts += below1000(rest.toInt(), case, feminine)
        return parts.joinToString(" ")
    }
}
