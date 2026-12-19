package org.opencode.mobile.server

import android.content.Context
import org.opencode.mobile.net.AppHttp
import java.net.HttpURLConnection
import java.net.URL

/**
 * Запрос списка моделей PlusVibeAPI: `GET {baseUrl}/models` в OpenAI-стиле.
 *
 * Блокирующий по своей природе (HttpURLConnection), поэтому его зовут только из
 * `Dispatchers.IO`. Прокси и обход DPI уже учтены [AppHttp.open] — здесь не
 * открывается соединение напрямую. Ключ не логируется и не попадает в текст
 * ошибки: он уходит лишь в заголовок Authorization.
 */
internal object PlusVibeClient {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val ERROR_BODY_LIMIT = 200
    private const val OK = 200
    private const val UNAUTHORIZED = 401
    private const val FORBIDDEN = 403
    private const val USER_AGENT = "OpenCodeMobile"

    fun fetchModels(
        context: Context,
        baseUrl: String,
        apiKey: String,
    ): Result<List<String>> =
        runCatching {
            val url = URL("${baseUrl.trimEnd('/')}/models")
            val conn = AppHttp.open(url, context)
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.setRequestProperty("Authorization", "Bearer $apiKey")
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("User-Agent", USER_AGENT)
                val code = conn.responseCode
                if (code != OK) error(failureText(code, errorBody(conn)))
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val models = PlusVibeModels.parse(body)
                if (models.isEmpty()) error("сервер вернул пустой список моделей")
                models
            } finally {
                conn.disconnect()
            }
        }

    private fun errorBody(conn: HttpURLConnection): String =
        runCatching {
            conn.errorStream
                ?.bufferedReader()
                ?.use { it.readText() }
                .orEmpty()
        }.getOrDefault("")

    private fun failureText(
        code: Int,
        body: String,
    ): String {
        val short = body.trim().take(ERROR_BODY_LIMIT)
        return when {
            code == UNAUTHORIZED || code == FORBIDDEN -> "ключ не принят (HTTP $code)"
            short.isEmpty() -> "HTTP $code"
            else -> "HTTP $code: $short"
        }
    }
}
