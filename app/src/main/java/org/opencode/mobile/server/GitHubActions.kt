package org.opencode.mobile.server

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import org.json.JSONObject
import org.opencode.mobile.net.AppHttp

/**
 * Тонкий слой над GitHub Actions API: один GET с токеном и разбор времени.
 *
 * Вынесен из [BuildProgress], чтобы у того не упирался лимит detekt на
 * функции объекта: у прогресса сборок и у транспорта разные причины меняться.
 */
internal object GitHubActions {
    const val REPO = "fakingpescobar-ctrl/opencode-mobile"
    const val API = "https://api.github.com"

    private const val CONNECT_MS = 10_000
    private const val READ_MS = 15_000
    private const val MEDIAN_SAMPLE = 10
    private const val HTTP_MIN = 200
    private const val HTTP_MAX = 299

    /** Сколько шёл последний десяток завершённых прогонов workflow. */
    fun durations(
        token: String,
        workflow: String,
    ): List<Long> =
        runCatching {
            val runs =
                get("$API/repos/$REPO/actions/workflows/$workflow/runs?per_page=$MEDIAN_SAMPLE&status=completed", token)
                    .optJSONArray("workflow_runs") ?: return@runCatching emptyList<Long>()
            (0 until runs.length()).mapNotNull { i -> runs.optJSONObject(i)?.let(::durationOf) }
        }.getOrDefault(emptyList())

    fun get(
        url: String,
        token: String,
    ): JSONObject {
        val connection =
            AppHttp.open(URL(url)).apply {
                connectTimeout = CONNECT_MS
                readTimeout = READ_MS
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", "application/vnd.github+json")
            }
        try {
            require(connection.responseCode in HTTP_MIN..HTTP_MAX) { "GitHub ответил ${connection.responseCode}" }
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    fun token(context: Context): String? =
        File(context.filesDir, ".ghtoken")
            .takeIf { it.isFile }
            ?.readText()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    fun isoMillis(text: String): Long =
        if (text.isBlank()) {
            0L
        } else {
            runCatching { ISO.parse(text)?.time ?: 0L }.getOrDefault(0L)
        }

    /** Сколько шёл прогон; null — если время в ответе нечитаемо. */
    private fun durationOf(run: JSONObject): Long? {
        val start = isoMillis(run.optString("created_at"))
        val end = isoMillis(run.optString("updated_at"))
        return if (start <= 0L || end <= start) null else end - start
    }

    private val ISO =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
}
