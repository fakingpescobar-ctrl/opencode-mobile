package org.opencode.mobile.server

import android.content.Context
import android.util.Log
import org.opencode.mobile.OpencodeApp
import java.io.File

/** Что делать с записью провайдера PlusVibe в управляемом opencode.jsonc. */
internal sealed interface PlusVibePlan {
    /** Запись уже ровно такая — файл не трогаем. */
    data object Keep : PlusVibePlan

    /** Перезаписать конфиг подготовленным [text]. */
    data class Write(
        val text: String,
    ) : PlusVibePlan

    /** Форма файла не узнана: править опасно, оставляем как есть. */
    data object Refuse : PlusVibePlan
}

/**
 * Вписывает провайдера PlusVibe в управляемый opencode.jsonc текстовой правкой.
 *
 * Файл содержит чужие ключи и комментарии, поэтому он не пересобирается из
 * JSON заново: меняется ровно span нужной записи, всё остальное остаётся
 * байт-в-байт. Разбор поверхностный ([Jsonc]/[JsoncMember]) и честно отказывает
 * на незнакомой форме вместо того, чтобы молча испортить рабочий конфиг.
 */
internal object PlusVibeConfig {
    private const val PROVIDER = "provider"
    private const val PLUSVIBE = "plusvibe"
    private const val INDENT = "  "
    private const val CHILD_INDENT = "    "
    private const val TAG = "PlusVibeConfig"

    fun planProviderEntry(
        text: String,
        providerEntry: String,
    ): PlusVibePlan {
        val root = rootObjectStart(text)
        if (root < 0 || matchBrace(text, root) < 0) return PlusVibePlan.Refuse
        val provider = memberObjectSpan(text, PROVIDER)
        return when {
            provider != null -> planInsideProvider(text, provider, providerEntry)
            hasTopLevelKey(text, PROVIDER) -> PlusVibePlan.Refuse
            else -> {
                val entry = "\"$PROVIDER\": {\n$CHILD_INDENT$providerEntry\n$INDENT}"
                PlusVibePlan.Write(insertIntoObject(text, entry, INDENT, ""))
            }
        }
    }

    private fun planInsideProvider(
        text: String,
        provider: Pair<Int, Int>,
        providerEntry: String,
    ): PlusVibePlan {
        val body = text.substring(provider.first, provider.second + 1)
        val plusvibe = memberObjectSpan(body, PLUSVIBE)
        return when {
            plusvibe != null -> {
                val start = keyStart(body, PLUSVIBE)
                when {
                    start < 0 -> PlusVibePlan.Refuse
                    body.substring(start, plusvibe.second + 1) == providerEntry -> PlusVibePlan.Keep
                    else -> {
                        val updated = body.replaceRange(start, plusvibe.second + 1, providerEntry)
                        PlusVibePlan.Write(replaceSpan(text, provider, updated))
                    }
                }
            }
            hasTopLevelKey(body, PLUSVIBE) -> PlusVibePlan.Refuse
            else -> PlusVibePlan.Write(replaceSpan(text, provider, insertIntoObject(body, providerEntry, CHILD_INDENT, INDENT)))
        }
    }

    /**
     * Записывает провайдера в тот же управляемый конфиг, что патчит
     * [OpencodeRuntime.applyModelRouting]. Нет файла или форма не узнана —
     * FAILED: молча оставить выбор в prefs, не записав конфиг, значило бы
     * обещать включение, которого не было.
     */
    fun apply(
        context: Context,
        providerEntry: String,
    ): RoutingApply =
        runCatching {
            val cfg = OpencodeApp.ServerConfig
            val file = File(File(cfg.opencodeConfig, "opencode"), "opencode.jsonc")
            if (!file.exists()) return@runCatching RoutingApply.FAILED
            when (val plan = planProviderEntry(file.readText(), providerEntry)) {
                PlusVibePlan.Keep -> RoutingApply.UNCHANGED
                is PlusVibePlan.Write ->
                    if (OpencodeRuntime.writeMemoryConfigText(file, plan.text)) {
                        RoutingApply.WRITTEN
                    } else {
                        RoutingApply.FAILED
                    }
                PlusVibePlan.Refuse -> {
                    Log.w(TAG, "provider config shape not recognised; leaving PlusVibe untouched")
                    RoutingApply.FAILED
                }
            }
        }.getOrDefault(RoutingApply.FAILED)

    /**
     * Вставляет member сразу после открывающей скобки объекта: пустой объект
     * получает запись без висячей запятой, непустой — с запятой после неё.
     */
    private fun insertIntoObject(
        container: String,
        entry: String,
        indent: String,
        closeIndent: String,
    ): String {
        val brace = rootObjectStart(container)
        if (brace < 0) return container
        val closing = nextSignificant(container, brace + 1)
        val tail =
            if (closing < container.length && container[closing] == '}') {
                "\n$indent$entry\n$closeIndent"
            } else {
                "\n$indent$entry,"
            }
        return container.substring(0, brace + 1) + tail + container.substring(brace + 1)
    }

    /** Позиция кавычки ключа [key] на глубине 1, либо -1. */
    private fun keyStart(
        text: String,
        key: String,
    ): Int {
        val needle = "\"$key\""
        var depth = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            i =
                when {
                    c == '"' -> {
                        if (depth == 1 && text.startsWith(needle, i) && colonFollows(text, i + needle.length)) {
                            return i
                        }
                        skipString(text, i + 1)
                    }
                    isLineCommentAt(text, i) -> skipToLineEnd(text, i)
                    isBlockCommentAt(text, i) -> skipToBlockEnd(text, i + 2)
                    c == '{' || c == '[' -> {
                        depth++
                        i + 1
                    }
                    c == '}' || c == ']' -> {
                        depth--
                        i + 1
                    }
                    else -> i + 1
                }
        }
        return -1
    }

    private fun replaceSpan(
        text: String,
        span: Pair<Int, Int>,
        value: String,
    ): String = text.substring(0, span.first) + value + text.substring(span.second + 1)
}
