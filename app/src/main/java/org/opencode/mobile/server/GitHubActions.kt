package org.opencode.mobile.server

import android.content.Context
import org.json.JSONObject
import org.opencode.mobile.net.AppHttp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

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
                    .optJSONArray("workflow_runs") ?: return emptyList()
            (0 until runs.length()).mapNotNull { index ->
                durationMs(runs.optJSONObject(index)?.optString("created_at").orEmpty(), runs.optJSONObject(index)?.optString("updated_at").orEmpty())
            }
        }.getOrDefault(emptyList())

    /** Первый активный прогон workflow, или null, если сейчас ничего не крутится. */
    fun activeRun(
        token: String,
        workflow: String,
    ): JSONObject? {
        val runs = get("$API/repos/$REPO/actions/workflows/$workflow/runs?per_page=5", token).optJSONArray("workflow_runs") ?: return null
        for (index in 0 until runs.length()) {
            val run = runs.optJSONObject(index) ?: continue
            val status = run.optString("status")
            if (status == "in_progress" || status == "queued" || status == "waiting" || status == "pending") return run
        }
        return null
    }

    fun jobs(
        token: String,
        runId: Long,
    ): List<JSONObject> {
        val array = get("$API/repos/$REPO/actions/runs/$runId/jobs?per_page=20", token).optJSONArray("jobs") ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    fun readToken(context: Context): String? {
        val external = File(context.getExternalFilesDir(null), ".ghtoken")
        val internal = File(context.filesDir, ".ghtoken")
        val raw = if (external.exists()) external else internal
        if (!raw.exists()) return null
        return raw.readText().trim().trim('"').trim('\'').takeIf { it.isNotBlank() }
    }

    fun median(values: List<Long>): Long? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    fun durationMs(
        createdAt: String,
        updatedAt: String,
    ): Long? {
        val start = parseIso(createdAt) ?: return null
        val end = parseIso(updatedAt) ?: return null
        val delta = end - start
        return delta.takeIf { it > 0 }
    }

    fun parseIso(value: String): Long? =
        runCatching {
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            format.parse(value)?.time
        }.getOrNull()

    private fun get(
        url: String,
        token: String,
    ): JSONObject {
        val conn = AppHttp.open(url)
        conn.requestMethod = "GET"
        conn.connectTimeout = CONNECT_MS
        conn.readTimeout = READ_MS
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        try {
            val code = conn.responseCode
            val body = (if (code in HTTP_MIN..HTTP_MAX) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            if (code !in HTTP_MIN..HTTP_MAX) return JSONObject()
            return runCatching { JSONObject(body) }.getOrDefault(JSONObject())
        } finally {
            conn.disconnect()
        }
    }
}
