package org.opencode.mobile.server

import android.content.Context
import org.json.JSONArray

/** Сохранённые настройки провайдера PlusVibeAPI. */
internal data class PlusVibeSaved(
    val apiKey: String,
    val baseUrl: String,
    val models: List<String>,
    val selectedModel: String,
)

/**
 * SharedPreferences провайдера PlusVibeAPI.
 *
 * Ключ хранится здесь же, но наружу не выводится: в UI он показывается только
 * через [masked], а в конфиг serve уходит ссылкой `{env:PLUSVIBE_API_KEY}` и
 * переменной окружения, не литералом.
 */
internal object PlusVibePrefs {
    private const val PREFS = "plusvibe"
    private const val API_KEY = "api_key"
    private const val BASE_URL = "base_url"
    private const val MODELS_JSON = "models_json"
    private const val SELECTED_MODEL = "selected_model"

    /** Российский шлюз — регион по умолчанию. */
    const val BASE_URL_RU = "https://plusvibeapi.ru/v1"

    /** Шлюз для остальных стран. */
    const val BASE_URL_GW = "https://gw.plusvibeapi.ru/v1"

    private const val MASK = "••••••"
    private const val MASK_VISIBLE = 4
    private const val MASK_MIN_LENGTH = 8

    fun read(context: Context): PlusVibeSaved {
        val prefs = prefs(context)
        return PlusVibeSaved(
            apiKey = prefs.getString(API_KEY, "").orEmpty(),
            baseUrl = baseUrl(context),
            models = readModels(prefs.getString(MODELS_JSON, "")),
            selectedModel = prefs.getString(SELECTED_MODEL, "").orEmpty(),
        )
    }

    fun apiKey(context: Context): String = prefs(context).getString(API_KEY, "").orEmpty()

    fun baseUrl(context: Context): String =
        prefs(context)
            .getString(BASE_URL, BASE_URL_RU)
            .orEmpty()
            .ifEmpty { BASE_URL_RU }

    fun save(
        context: Context,
        key: String,
        baseUrl: String,
        models: List<String>,
        selected: String,
    ) {
        prefs(context)
            .edit()
            .putString(API_KEY, key)
            .putString(BASE_URL, baseUrl)
            .putString(MODELS_JSON, JSONArray(models).toString())
            .putString(SELECTED_MODEL, selected)
            .apply()
    }

    /**
     * Ключ в виде, пригодном для экрана: целиком он не показывается никогда.
     * Короткий ключ маскируется полностью, длинный оставляет первые символы
     * только для того, чтобы человек узнал свою запись.
     */
    fun masked(key: String): String =
        when {
            key.isEmpty() -> ""
            key.length <= MASK_MIN_LENGTH -> MASK
            else -> key.take(MASK_VISIBLE) + "…" + MASK
        }

    private fun readModels(raw: String?): List<String> {
        val array = raw?.takeIf { it.isNotBlank() }?.let { runCatching { JSONArray(it) }.getOrNull() }
        return if (array == null) {
            emptyList()
        } else {
            (0 until array.length()).mapNotNull { index ->
                array.optString(index).takeIf { it.isNotBlank() }
            }
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
