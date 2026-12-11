package org.opencode.mobile.tts

/**
 * Подготовка текста к синтезу: убрать то, чего в словаре голоса нет.
 *
 * Зачем это вообще нужно. 09–10.12 на приёмке APK 219–221 человек слышал не
 * пропуски, а кашу: «слова будто задом наперёд», латиница и пути читались
 * бессвязным набором звуков. Причина нашлась в `unicode_indexer.bin` модели
 * Supertonic (65 536 int32, значение −1 = символа нет в словаре): на `—`, `–`,
 * `…`, типографских кавычках, `№`, `₽`, `#`, `_`, `|`, `[`, `]`, `@`, `\` и `≤`
 * индекс равен −1, и декодер вместо символа берёт случайный эмбеддинг — он
 * портит не только себя, но и соседние слова. Проверено минимальными парами на
 * двух распознавателях: «Дом номер пять, цена сто рублей» чисто у обоих, та же
 * фраза как «Дом № 5, цена 100 ₽» — каша у обоих.
 *
 * Что здесь делается:
 *
 * 1. Символы, которые модель ЗНАЕТ, но которые несут смысл, заменяются словами
 *    (`№` → «номер», `₽` → «рублей»).
 * 2. Символы, которых в словаре нет и которые смысла в речи не несут (тире,
 *    многоточие, типографские кавычки), заменяются паузой или точкой.
 * 3. Пути с латиницей вырезаются целиком: `diagnostics/stt/wav/` в словаре
 *    разложен по буквам, но на слух это не путь, а мусор.
 * 4. Латиница переводится в русские звуки: сначала словарь частых терминов
 *    (WAV, README, CI, GitHub), потом аббревиатуры по буквам, остальное —
 *    транслитерацией. Модель латиницу формально знает, но читает её как
 *    английские буквы внутри русской фразы, и получается «Ритме» вместо
 *    «README».
 * 5. Всё, что осталось вне словаря (эмодзи, стрелки, математика), вырезается
 *    пробелом — лучше пауза, чем порча соседних слов.
 *
 * Порядок важен: словарные замены идут до транслитерации, иначе «WAV» станет
 * «вав», а вырезание путей — до неё же, иначе путь превратится в длинную
 * бессмыслицу вместо тишины.
 *
 * Сознательно НЕ трогаем `ё` и `й`: в словаре их нет как отдельных кодпойнтов
 * (U+0451/U+0439 = −1), но есть диакритика U+0308/U+0306, и на слух они
 * читаются верно — проверено вручную.
 */
internal object SpeechSanitizer {
    /** Неразрывные и «тонкие» пробелы: синтезу они не нужны. */
    private val spaces = Regex("[\\u00A0\\u2000-\\u200B\\u202F\\u205F\\u3000]")

    /** Дефисы и тире всех видов: в словаре их нет (U+2010..U+2015 = −1). */
    private val dashes = Regex("[\\u2010-\\u2015]")

    /** Многоточие одним символом: U+2026 = −1. */
    private val ellipsis = Regex("\\u2026")

    /** Типографские кавычки и апострофы: U+2018..U+201F = −1. */
    private val typographicQuotes = Regex("[\\u2018\\u2019\\u201A\\u201B\\u201C\\u201D\\u201E\\u201F]")

    /**
     * Путь/URL: всё, где есть слэш, и в токене есть латиница.
     *
     * Внутрь токена пускаем и типографские дефисы (U+2010..U+2015): иначе путь
     * с таким дефисом не совпадает целиком, и от него остаётся кусок.
     */
    private val pathLike =
        Regex("[\\u2010-\\u2015A-Za-z0-9_.@~$%+:/-]*[/\\\\][\\u2010-\\u2015A-Za-z0-9_.@~$%+:/-]*")

    /** Латиница с цифрами: `sha256`, `MP3`, `OpenCode`. */
    private val latinToken = Regex("[A-Za-z][A-Za-z0-9]*")

    /** Латинское слово с русским окончанием: `WAV-ами`, `GitHub-ом`. */
    private val latinWithSuffix = Regex("[A-Za-z][A-Za-z0-9]*-[А-Яа-яЁё]{1,4}")

    private val multiSpace = Regex("[ \\t\\n\\r]+")
    private val spaceBeforePunct = Regex("\\s+([.,;:!?)»])")
    private val danglingComma = Regex(",\\s*([.!?;:])")
    private val repeatedComma = Regex(",\\s*,")
    private val repeatedDot = Regex("\\.{2,}")

    /**
     * Предлоги, которые остаются висеть, когда вырезанный путь/токен уносит слово
     * за собой: «лежит в .», «смотрит на .». Список, потому что висячим бывает
     * не только «в», а прежнее правило чинило одну букву из всех.
     */
    private val prepositions =
        listOf(
            "в",
            "во",
            "на",
            "с",
            "со",
            "к",
            "ко",
            "о",
            "об",
            "обо",
            "у",
            "из",
            "от",
            "до",
            "за",
            "под",
            "над",
            "при",
            "для",
            "про",
            "без",
            "через",
            "между",
            "около",
            "после",
            "перед",
            "вместо",
            "кроме",
            "среди",
            "возле",
            "мимо",
            "ради",
            "сквозь",
        )

    /**
     * Предлог, оставшийся без слова: «лежит в .» → «лежит.».
     *
     * Конец строки здесь осознанно не трогаем. Чанкер режет длинный ответ по
     * пробелу, и «... положил в» в конце куска — это начало фразы, а не мусор;
     * обрезать предлог значит потерять слово на стыке. Чистим только перед
     * знаком препинания, где слова после него уже нет и не будет.
     */
    private val danglingPreposition =
        Regex(
            "(^|\\s)(?:" + prepositions.sortedByDescending { it.length }.joinToString("|") + ")\\s*([.,;:!?])",
            RegexOption.IGNORE_CASE,
        )

    /**
     * Что можно отправить в синтез как есть.
     *
     * Список собран не «на глаз», а из словаря модели: буквы, цифры, пробелы и
     * эта пунктуация имеют индекс ≥ 0. Отсутствуют (индекс −1) `#`, `_`, `|`,
     * `[`, `]`, `@`, `\`, `№`, `₽`, `—`, `–`, `…`, типографские кавычки, `≤`,
     * `≥`, `→` — они либо заменяются словами выше, либо вырезаются.
     */
    private const val SAFE_PUNCT = " .,;:!?()\"'-/«»~^*%$&+=<>"

    /** До этой длины слово капсом считаем аббревиатурой и читаем по буквам. */
    private const val ABBREVIATION_MAX_LETTERS = 5

    /**
     * Латиница с цифрой (`IPv6`, `MP3`): буквенная часть короче — читаем по
     * буквам. «AArch64» (пять букв) остаётся транслитерацией, иначе звучало бы
     * «эй эй ар си эйч шестьдесят четыре».
     */
    private const val DIGIT_PREFIX_MAX_LETTERS = 3

    /** Смысловые символы, которые модель не знает: говорим словом. */
    private val symbolWords =
        listOf(
            "№" to " номер ",
            "₽" to " рублей ",
            "≤" to " не больше ",
            "≥" to " не меньше ",
            "≈" to " примерно ",
            "×" to " на ",
            "→" to ", ",
        )

    /**
     * Термины, которые по-русски звучат не так, как их читает транслитерация.
     *
     * Ключ — в нижнем регистре, значение — как это произносится. Список короткий
     * намеренно: всё остальное разбирает транслитерация, а она на неизвестных
     * словах даёт понятный, хотя и смешной, результат — это лучше случайных
     * эмбеддингов.
     */
    private val dictionary =
        mapOf(
            "readme" to "ридми",
            "wav" to "вейв",
            "wave" to "вейв",
            "json" to "джейсон",
            "yaml" to "ямл",
            "github" to "гитхаб",
            "git" to "гит",
            "kotlin" to "котлин",
            "gradle" to "грэдл",
            "android" to "андроид",
            "opencode" to "опенкод",
            "api" to "апи",
            "apk" to "апк",
            "ci" to "си ай",
            "stt" to "эс ти ти",
            "tts" to "ти ти эс",
            "asr" to "эй эс ар",
            "llm" to "эл эл эм",
            "mcp" to "эм си пи",
            "sdk" to "эс ди кей",
            "jsonl" to "джейсон эл",
            "sha" to "ша",
            "ok" to "окей",
            "id" to "ай ди",
            "url" to "ю ар эл",
            "http" to "эйч ти ти пи",
            "https" to "эйч ти ти пи эс",
            "adb" to "эй ди би",
            "cpu" to "си пи ю",
            "gpu" to "джи пи ю",
            "ram" to "рам",
            "js" to "джей эс",
            "kt" to "кей ти",
        )

    /** Как называются латинские буквы, когда аббревиатуру читают по буквам. */
    private val letterNames =
        mapOf(
            'A' to "эй",
            'B' to "би",
            'C' to "си",
            'D' to "ди",
            'E' to "и",
            'F' to "эф",
            'G' to "джи",
            'H' to "эйч",
            'I' to "ай",
            'J' to "джей",
            'K' to "кей",
            'L' to "эл",
            'M' to "эм",
            'N' to "эн",
            'O' to "оу",
            'P' to "пи",
            'Q' to "кью",
            'R' to "ар",
            'S' to "эс",
            'T' to "ти",
            'U' to "ю",
            'V' to "ви",
            'W' to "дабл ю",
            'X' to "экс",
            'Y' to "уай",
            'Z' to "зет",
        )

    /** Транслитерация: читаем латиницу русскими буквами. */
    private val translit =
        mapOf(
            'a' to "а",
            'b' to "б",
            'c' to "к",
            'd' to "д",
            'e' to "е",
            'f' to "ф",
            'g' to "г",
            'h' to "х",
            'i' to "и",
            'j' to "дж",
            'k' to "к",
            'l' to "л",
            'm' to "м",
            'n' to "н",
            'o' to "о",
            'p' to "п",
            'q' to "к",
            'r' to "р",
            's' to "с",
            't' to "т",
            'u' to "у",
            'v' to "в",
            'w' to "в",
            'x' to "кс",
            'y' to "и",
            'z' to "з",
        )

    /**
     * Текст каким его можно отдать в синтез. Пустая строка значит «читать нечего».
     */
    fun sanitize(text: String): String {
        var out = spaces.replace(text, " ")
        out = ellipsis.replace(out, ".")
        out = typographicQuotes.replace(out, " ")
        symbolWords.forEach { (from, to) -> out = out.replace(from, to) }

        // Пути вырезаем целиком, но только с латиницей: «и/или» и «12/03» —
        // это текст, а не файл. Порядок важен: дефис внутри пути (в том числе
        // типографский) обязан дожить до этой замены, иначе «node-js/foo»
        // превращается в «node, js/foo» и вырезается только хвост — «node»
        // остаётся и произносится (найдено аудитом 10.12).
        out = pathLike.replace(out) { m -> if (m.value.any { it in 'A'..'Z' || it in 'a'..'z' }) " " else m.value }

        out = dashes.replace(out, ", ")

        out = latinWithSuffix.replace(out) { m ->
            val parts = m.value.split('-', limit = 2)
            spokenLatin(parts[0]) + parts[1]
        }
        out = latinToken.replace(out) { m -> spokenLatin(m.value) }

        out =
            out
                .map { if (isSupported(it)) it else ' ' }
                .joinToString("")
        out = multiSpace.replace(out, " ")
        out = spaceBeforePunct.replace(out, "$1")
        out = repeatedComma.replace(out, ",")
        out = danglingComma.replace(out, "$1")
        out = repeatedDot.replace(out, ".")
        out = danglingPreposition.replace(out, "$2")
        val trimmed = out.trim()
        // Без единой буквы или цифры читать нечего: «— … | @» после чистки
        // превращается в точку, и синтез получил бы предложение из пунктуации.
        return trimmed.takeIf { it.any { ch -> ch.isLetterOrDigit() } } ?: ""
    }

    private fun isSupported(ch: Char): Boolean = isKnownLetter(ch) || ch in '0'..'9' || ch.isWhitespace() || SAFE_PUNCT.indexOf(ch) >= 0

    /**
     * Буква, которую модель знает: кириллица и базовая латиница.
     *
     * `ch.isLetterOrDigit()` пропускал любые алфавиты: `café`, `Größe`, греческий,
     * китайский и арабский доходили до синтеза, а в словаре модели их нет — тот же
     * случайный эмбеддинг, что у `—` и `№`, только с другой стороны. Латинские
     * буквы к этому моменту уже переведены в русские звуки, но односимвольный
     * остаток мог дожить — поэтому латиница разрешена явно, а не «как получится».
     */
    private fun isKnownLetter(ch: Char): Boolean =
        ch in 'а'..'я' ||
            ch in 'А'..'Я' ||
            ch == 'ё' ||
            ch == 'Ё' ||
            ch in 'a'..'z' ||
            ch in 'A'..'Z'

    /** Как произнести один латинский токен. */
    private fun spokenLatin(token: String): String {
        val letters = token.filter { it.isLetter() }
        val digits = token.filter { it.isDigit() }
        // «sha256» — это «ша» плюс число: словарь знает слово, а цифры RuNumbers
        // прочитает сам, если они отделены пробелом.
        val known = dictionary[token.lowercase()]
        val knownWord = dictionary[letters.lowercase()]?.takeIf { digits.isNotEmpty() }
        // Аббревиатуру читаем по буквам, слово — транслитерацией. Порог в пять
        // букв: «HTTP» ещё аббревиатура, «Gradle» — уже слово (и оно в словаре).
        // Смешанный регистр с цифрой — тоже аббревиатура: «IPv6» — это «ай пи ви
        // шесть», а не «ипв6», которое движок читает кашей.
        val upper = letters.all { it.isUpperCase() }
        val mixedWithDigits =
            letters.length <= DIGIT_PREFIX_MAX_LETTERS &&
                digits.isNotEmpty() &&
                letters.any { it.isUpperCase() }
        val spelled = letters.isNotEmpty() && letters.length <= ABBREVIATION_MAX_LETTERS && (upper || mixedWithDigits)
        return when {
            known != null -> known
            knownWord != null -> "$knownWord $digits"
            !spelled -> transliterate(token)
            else -> {
                val sb = StringBuilder()
                token.forEachIndexed { i, ch ->
                    if (i > 0) sb.append(' ')
                    sb.append(if (ch.isLetter()) letterNames[ch.uppercaseChar()] ?: ch.toString() else ch.toString())
                }
                sb.toString()
            }
        }
    }

    /**
     * Латинский токен русскими буквами: `hello` → «хелло», `utf8` → «утф 8».
     *
     * Стык буквы и цифры — граница слова. Без пробела RuNumbers видит цифры
     * приклеенными к «слову» и считает их частью идентификатора: «IPv6» звучало
     * как «ипв6» (каша у обеих ASR), «sha256» — как одна бессмысленная строка.
     */
    private fun transliterate(token: String): String {
        val sb = StringBuilder()
        var digits = false
        token.forEach { ch ->
            val isDigit = ch.isDigit()
            if (isDigit != digits && sb.isNotEmpty()) sb.append(' ')
            digits = isDigit
            sb.append(if (isDigit) ch else translit[ch.lowercaseChar()] ?: ch)
        }
        return sb.toString()
    }
}
