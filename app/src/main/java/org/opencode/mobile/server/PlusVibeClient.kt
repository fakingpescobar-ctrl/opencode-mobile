package org.opencode.mobile.server

import android.content.Context
import org.opencode.mobile.net.AppHttp
import java.net.HttpURLConnection
import java.net.URL

/**
 * HTTP-запросы к PlusVibeAPI: список моделей, баланс, лимиты и журнал usage.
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
    private const val MODELS = "models"
    private const val BALANCE = "balance"
    private const val USAGE = "usage"
    private const val SUBSCRIPTION = "dashboard/billing/subscription"
    private const val EMPTY_MODELS = "сервер вернул пустой список моделей"
    private const val EMPTY_BALANCE = "сервер вернул пустой баланс"
    private const val EMPTY_LIMITS = "сервер вернул пустые лимиты"
    private const val EMPTY_USAGE = "сервер вернул непонятный журнал запросов"

    fun fetchModels(
        context: Context,
        baseUrl: String,
        apiKey: String,
    ): Result<List<String>> =
        request(context, baseUrl, apiKey, MODELS).mapCatching { body ->
            val models = PlusVibeModels.parse(body)
            if (models.isEmpty()) error(EMPTY_MODELS)
            models
        }

    /** Баланс счёта и бонусный грант: `GET /balance`. */
    fun fetchBalance(
        context: Context,
        baseUrl: String,
        apiKey: String,
    ): Result<PlusVibeBalance> =
        request(context, baseUrl, apiKey, BALANCE).mapCatching { body ->
            PlusVibeStats.parseBalance(body) ?: error(EMPTY_BALANCE)
        }

    /** Мягкий/жёсткий лимит: `GET /dashboard/billing/subscription`. */
    fun fetchLimits(
        context: Context,
        baseUrl: String,
        apiKey: String,
    ): Result<PlusVibeLimits> =
        request(context, baseUrl, apiKey, SUBSCRIPTION).mapCatching { body ->
            PlusVibeStats.parseLimits(body) ?: error(EMPTY_LIMITS)
        }

    /** Журнал запросов: `GET /usage`. Пустой журнал — валидный ответ. */
    fun fetchUsage(
        context: Context,
        baseUrl: String,
        apiKey: String,
    ): Result<PlusVibeUsage> =
        request(context, baseUrl, apiKey, USAGE).mapCatching { body ->
            PlusVibeStats.parseUsage(body) ?: error(EMPTY_USAGE)
        }

    private fun request(
        context: Context,
        baseUrl: String,
        apiKey: String,
        path: String,
    ): Result<String> =
        runCatching {
            val url = URL("${baseUrl.trimEnd('/')}/$path")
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
                conn.inputStream.bufferedReader().use { it.readText() }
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
