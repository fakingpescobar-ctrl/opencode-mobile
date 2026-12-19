package org.opencode.mobile.server

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Модели PlusVibeAPI: разбор ответа `/models` и сборка записи провайдера
 * для управляемого opencode.jsonc.
 *
 * Метаданные моделей лежат в `assets/plusvibe/opencode.json` рядом с бинарём:
 * это статический каталог провайдера (лимиты, модальности, tool_call), а живой
 * список id приходит с сервера. Сборка записи чистая и тестируемая: JSON
 * собирается через [JSONObject], а не склейкой строк, поэтому id со слешами и
 * кавычками не ломают конфиг.
 */
internal object PlusVibeModels {
    private const val ASSET = "plusvibe/opencode.json"
    private const val NPM = "@ai-sdk/openai-compatible"
    private const val NAME = "PlusVibeAPI"
    private const val API_KEY_REF = "{env:PLUSVIBE_API_KEY}"
    private const val TIMEOUT_MS = 600_000
    private const val PROVIDER = "plusvibe"
    private const val MODELS = "models"
    private const val NAME_FIELD = "name"

    /**
     * Id моделей из ответа `/models`.
     *
     * Понимает `{data:[{id:…}]}`, `{data:["…"]}` и голый массив `[{…}]`:
     * форма ответа — воля сервера, а пустой список здесь означал бы «моделей
     * нет» даже тогда, когда они есть. Пустые и повторные id выбрасываются,
     * порядок сервера сохраняется.
     */
    fun parse(body: String): List<String> {
        val root = runCatching { JSONTokener(body).nextValue() }.getOrNull()
        val items =
            when (root) {
                is JSONObject -> root.optJSONArray("data")
                is JSONArray -> root
                else -> null
            } ?: return emptyList()
        return (0 until items.length())
            .mapNotNull { index -> idOf(items.opt(index))?.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    private fun idOf(item: Any?): String? =
        when (item) {
            is JSONObject -> item.optString("id")
            is String -> item
            else -> null
        }

    /**
     * Запись `"plusvibe": {…}` для секции `provider` (без внешней обёртки).
     *
     * Для каждого id берутся метаданные каталога; если их нет — минимальная
     * запись с одним `name`: opencode требует только его, а выдуманные лимиты
     * и возможности врали бы про модель.
     */
    fun buildProviderEntry(
        baseUrl: String,
        ids: List<String>,
        metadata: JSONObject,
    ): String {
        val models = JSONObject()
        ids.forEach { id -> models.put(id, modelEntry(id, metadata)) }
        val options =
            JSONObject()
                .put("baseURL", baseUrl)
                .put("apiKey", API_KEY_REF)
                .put("timeout", TIMEOUT_MS)
        val entry =
            JSONObject()
                .put("npm", NPM)
                .put("name", NAME)
                .put("options", options)
                .put(MODELS, models)
        return "\"$PROVIDER\": $entry"
    }

    /** Та же запись, но метаданные читаются из asset-каталога приложения. */
    fun providerEntry(
        context: Context,
        baseUrl: String,
        ids: List<String>,
    ): String = buildProviderEntry(baseUrl, ids, metadata(context))

    private fun metadata(context: Context): JSONObject =
        runCatching {
            val text =
                context.assets
                    .open(ASSET)
                    .bufferedReader()
                    .use { it.readText() }
            JSONObject(text)
                .optJSONObject("provider")
                ?.optJSONObject(PROVIDER)
                ?.optJSONObject(MODELS)
        }.getOrNull() ?: JSONObject()

    private fun modelEntry(
        id: String,
        metadata: JSONObject,
    ): JSONObject {
        val meta = metadataFor(id, metadata) ?: return JSONObject().put(NAME_FIELD, humanize(id))
        val copy = JSONObject(meta.toString())
        if (copy.optString(NAME_FIELD).isBlank()) copy.put(NAME_FIELD, humanize(id))
        return copy
    }

    /**
     * Метаданные по id: сначала точное совпадение ключа, затем единственное
     * совпадение по суффиксу после последнего `/`. Несколько совпадений —
     * это неоднозначность, лучше минимальная запись, чем чужие лимиты.
     */
    private fun metadataFor(
        id: String,
        metadata: JSONObject,
    ): JSONObject? {
        metadata.optJSONObject(id)?.let { return it }
        val suffix = id.substringAfterLast('/')
        val matches =
            metadata
                .keys()
                .asSequence()
                .filter { it.substringAfterLast('/') == suffix }
                .toList()
        return if (matches.size == 1) metadata.optJSONObject(matches.single()) else null
    }

    /**
     * Человекочитаемое имя из id. Режем только на `-` и `_`: точка в
     * `claude-opus-4.8` — часть версии, а не разделитель слов.
     */
    fun humanize(id: String): String {
        val last = id.substringAfterLast('/')
        return last
            .split('-', '_')
            .filter { it.isNotEmpty() }
            .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
    }
}
