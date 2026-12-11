package org.opencode.mobile.ui

/**
 * Разметка ответа модели, которую можно покрасить в UI.
 *
 * Этот файл НЕ знает про Compose: он возвращает чистые диапазоны, а раскраской
 * занимается [highlightMarkdown]. Так логику можно проверить обычным JVM-тестом
 * без эмулятора и без Compose-рантайма.
 */
internal enum class MarkKind {
    HEADING,
    BOLD,
    ITALIC,
    CODE,
    INLINE_CODE,
    LINK,
    QUOTE,
    LIST,
    RULE,
    TABLE_HEADER,
}

/** Адрес и диапазон подписи, по которому надо кликать. */
internal data class LinkTarget(
    val url: String,
    val start: Int,
    val end: Int,
)

internal data class MarkSpan(
    val start: Int,
    val end: Int,
    val kind: MarkKind,
    val link: LinkTarget? = null,
)

private val HEADING_RE = Regex("^#{1,6}\\s+")
private val LIST_RE = Regex("^\\s*(?:[-*+]|\\d+\\.)\\s+")
private val RULE_RE = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")
private val TABLE_SEP_RE = Regex("^\\s*\\|?[\\s:|-]+\\|?\\s*$")
private val BARE_URL_RE = Regex("""https?://[^\s<>\[\]()"']+""")

/** Диапазоны markdown в исходном тексте. Символы не удаляются — копирование остаётся точным. */
internal fun markdownSpans(text: String): List<MarkSpan> {
    val out = mutableListOf<MarkSpan>()
    val lines = text.split('\n')
    var offset = 0
    var inFence = false

    for (i in lines.indices) {
        val line = lines[i]
        val lineEnd = offset + line.length
        val trimmed = line.trimStart()

        when {
            trimmed.startsWith("```") -> {
                out += MarkSpan(offset, lineEnd, MarkKind.CODE)
                inFence = !inFence
            }
            inFence -> out += MarkSpan(offset, lineEnd, MarkKind.CODE)
            RULE_RE.matches(line) || (trimmed.startsWith("|") && TABLE_SEP_RE.matches(line)) -> {
                out += MarkSpan(offset, lineEnd, MarkKind.RULE)
            }
            HEADING_RE.containsMatchIn(trimmed) -> out += MarkSpan(offset, lineEnd, MarkKind.HEADING)
            trimmed.startsWith(">") -> out += MarkSpan(offset, lineEnd, MarkKind.QUOTE)
            trimmed.startsWith("|") && isTableSeparator(lines.getOrNull(i + 1)) -> {
                out += MarkSpan(offset, lineEnd, MarkKind.TABLE_HEADER)
            }
            else -> {
                val marker = LIST_RE.find(line)
                if (marker != null) out += MarkSpan(offset, offset + marker.range.last + 1, MarkKind.LIST)
                out += inlineSpans(line, offset)
            }
        }
        offset = lineEnd + 1
    }
    return out.sortedBy { it.start }
}

private fun isTableSeparator(next: String?): Boolean =
    next != null && next.trimStart().startsWith("|") && TABLE_SEP_RE.matches(next) && next.contains('-')

/** Встроенные маркеры внутри одной строки. Диапазоны не пересекаются. */
private fun inlineSpans(
    line: String,
    offset: Int,
): List<MarkSpan> {
    val out = mutableListOf<MarkSpan>()
    var i = 0
    while (i < line.length) {
        val hit = nextInline(line, i, offset)
        if (hit == null) {
            i++
            continue
        }
        out += hit.first
        i = hit.second
    }
    return out
}

/**
 * Первый маркер с позиции [i] или null, если здесь обычный текст.
 *
 * Сравнение идёт `startsWith(prefix, i)`, без `line.substring(i)`: на каждый
 * символ строки создавалась новая подстрока, и разбор длинной строки (а модель
 * пишет абзацы одной строкой) стоил квадратично — десятки мегабайт копирования
 * на один тик стрима. Проверка по смещению результат не меняет.
 */
private fun nextInline(
    line: String,
    i: Int,
    offset: Int,
): Pair<MarkSpan, Int>? =
    when {
        line.startsWith("`", i) -> between(line, i, "`", MarkKind.INLINE_CODE, offset)
        line.startsWith("**", i) -> between(line, i, "**", MarkKind.BOLD, offset)
        line.startsWith("[", i) -> link(line, i, offset)
        line.startsWith("http://", i) || line.startsWith("https://", i) -> bareLink(line, i, offset)
        line.startsWith("*", i) -> between(line, i, "*", MarkKind.ITALIC, offset)
        line.startsWith("_", i) -> between(line, i, "_", MarkKind.ITALIC, offset)
        else -> null
    }

private fun between(
    line: String,
    i: Int,
    mark: String,
    kind: MarkKind,
    offset: Int,
): Pair<MarkSpan, Int>? {
    val end = line.indexOf(mark, i + mark.length)
    if (end <= i + mark.length) return null
    val spanEnd = end + mark.length
    return MarkSpan(offset + i, offset + spanEnd, kind) to spanEnd
}

private fun link(
    line: String,
    i: Int,
    offset: Int,
): Pair<MarkSpan, Int>? {
    val close = line.indexOf("]", i + 1)
    if (close <= i + 1) return null
    val paren = line.indexOf("(", close + 1)
    val end = if (paren > close) line.indexOf(")", paren + 1) else -1
    val url = if (end > paren) line.substring(paren + 1, end).trim() else ""
    return if (url.isNotEmpty()) {
        val spanEnd = end + 1
        val target = LinkTarget(url, offset + i + 1, offset + close)
        MarkSpan(offset + i, offset + spanEnd, MarkKind.LINK, target) to spanEnd
    } else {
        null
    }
}

/** Адрес без markdown-обвязки тоже делаем ссылкой, чтобы тыкать было можно. */
private fun bareLink(
    line: String,
    i: Int,
    offset: Int,
): Pair<MarkSpan, Int>? {
    val match = BARE_URL_RE.find(line, i)
    if (match != null && match.range.first == i) {
        // Точка/запятая в конце предложения не должны уезжать в адрес.
        val url = match.value.trimEnd('.', ',', ';', ':', '!', '?')
        if (url.isNotEmpty()) {
            val end = i + url.length
            val target = LinkTarget(url, offset + i, offset + end)
            return MarkSpan(offset + i, offset + end, MarkKind.LINK, target) to end
        }
    }
    return null
}
