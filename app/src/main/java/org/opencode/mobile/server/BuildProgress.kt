package org.opencode.mobile.server

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Живой прогресс сборок: последний прогон workflow и его шаги.
 *
 * Зачем в приложении, а не только в чате: агент запускает CI и релиз сам, а
 * человеку нужно видеть, сколько ещё ждать. Поэтому шапка показывает полоску
 * с числом пройденных шагов и остатком по медиане прошлых прогонов.
 *
 * Источник — GitHub Actions API тем же токеном, которым агент пушит
 * (`files/.ghtoken`). Нет токена или сети — просто нет полоски, а не ошибка.
 */
object BuildProgress {
    /** Какие workflow показываем: подпись в шапке → файл workflow. */
    private val WORKFLOWS =
        listOf(
            "CI" to "ci.yml",
            "Release" to "release-apk.yml",
        )

    private const val REPO = "fakingpescobar-ctrl/opencode-mobile"
    private const val API = "https://api.github.com"
    private const val CONNECT_MS = 10_000
    private const val READ_MS = 15_000
    private const val MEDIAN_TTL_MS = 30 * 60 * 1000L
    private const val MEDIAN_SAMPLE = 10
    private const val PREFS = "build-progress"
    private const val SECONDS_PER_MINUTE = 60L
    private const val MS_PER_SECOND = 1000L
    private const val MINUTE_ROUND_UP = SECONDS_PER_MINUTE - 1
    private const val HTTP_MIN = 200
    private const val HTTP_MAX = 299

    /** Один прогон так, как его видит шапка. */
    internal data class Run(
        val workflow: String,
        val status: String,
        val stepsDone: Int,
        val stepsTotal: Int,
        val startedAtMs: Long,
        val etaMs: Long?,
        val htmlUrl: String,
    ) {
        val active: Boolean get() = status == "queued" || status == "in_progress" || status == "waiting"

        val progress: Float
            get() = if (stepsTotal <= 0) 0f else stepsDone.toFloat() / stepsTotal.coerceAtLeast(1)

        /** «4/7» — честный счёт шагов, а не выдуманный процент. */
        val stepsText: String get() = if (stepsTotal <= 0) "…" else "$stepsDone/$stepsTotal"

        /** «~3 мин», «~40 с» или null, когда статистики ещё нет. */
        val etaText: String?
            get() {
                val eta = etaMs ?: return null
                val seconds = (eta / MS_PER_SECOND).coerceAtLeast(0)
                return if (seconds < SECONDS_PER_MINUTE) {
                    "~${seconds}с"
                } else {
                    "~${(seconds + MINUTE_ROUND_UP) / SECONDS_PER_MINUTE}мин"
                }
            }
    }

    /**
     * Активные прогоны обоих workflow. Пустой список — показывать нечего.
     *
     * Сеть и диск — только на IO: вызов идёт из композиции, а она не любит
     * блокирующий ввод-вывод.
     */
    internal suspend fun active(context: Context): List<Run> =
        withContext(Dispatchers.IO) {
            val token = token(context) ?: return@withContext emptyList()
            WORKFLOWS.mapNotNull { (label, file) -> latest(context, token, label, file) }
                .filter { it.active }
        }

    private fun latest(
        context: Context,
        token: String,
        label: String,
        workflow: String,
    ): Run? =
        runCatching {
            val response = get("$API/repos/$REPO/actions/workflows/$workflow/runs?per_page=1&branch=main", token)
            val run = response.optJSONArray("workflow_runs")?.optJSONObject(0) ?: return@runCatching null
            val startedAt = isoMillis(run.optString("created_at"))
            val steps = steps(token, run.optString("jobs_url"))
            Run(
                workflow = label,
                status = run.optString("status"),
                stepsDone = steps.first,
                stepsTotal = steps.second,
                startedAtMs = startedAt,
                etaMs = etaMs(context, token, label, workflow, startedAt),
                htmlUrl = run.optString("html_url"),
            )
        }.getOrNull()

    /** Сколько шагов уже завершено и сколько всего (по всем джобам прогона). */
    private fun steps(
        token: String,
        jobsUrl: String,
    ): Pair<Int, Int> {
        if (jobsUrl.isBlank()) return 0 to 0
        return stepsOf(get(jobsUrl, token))
    }

    /** Чистая часть [steps]: ответ `/jobs` → (завершено, всего). */
    internal fun stepsOf(jobs: JSONObject): Pair<Int, Int> {
        val array = jobs.optJSONArray("jobs") ?: return 0 to 0
        var done = 0
        var total = 0
        for (i in 0 until array.length()) {
            val steps = array.optJSONObject(i)?.optJSONArray("steps") ?: continue
            for (j in 0 until steps.length()) {
                val step = steps.optJSONObject(j) ?: continue
                total++
                if (step.optString("status") == "completed") done++
            }
        }
        return done to total
    }

    /**
     * Остаток по медиане длительности прошлых успешных прогонов.
     *
     * Медиана кешируется на полчаса: обновлять её на каждом тике — это лишние
     * запросы к API ради цифры, которая почти не меняется.
     */
    private fun etaMs(
        context: Context,
        token: String,
        label: String,
        workflow: String,
        startedAtMs: Long,
    ): Long? =
        medianMs(context, token, label, workflow)
            ?.takeIf { startedAtMs > 0L }
            ?.let { median -> (median - (System.currentTimeMillis() - startedAtMs)).coerceAtLeast(0L) }

    private fun medianMs(
        context: Context,
        token: String,
        label: String,
        workflow: String,
    ): Long? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "median_$label"
        val cachedAt = prefs.getLong("${key}_at", 0L)
        val cached = prefs.getLong(key, 0L)
        val fresh = cached > 0L && System.currentTimeMillis() - cachedAt < MEDIAN_TTL_MS
        val median = if (fresh) null else medianOf(durations(token, workflow))
        if (median != null) {
            prefs.edit().putLong(key, median).putLong("${key}_at", System.currentTimeMillis()).apply()
        }
        return median ?: cached.takeIf { it > 0L }
    }

    /** Длительности последних завершённых прогонов; пусто — статистики нет. */
    private fun durations(
        token: String,
        workflow: String,
    ): List<Long> =
        runCatching {
            val runs =
                get("$API/repos/$REPO/actions/workflows/$workflow/runs?per_page=$MEDIAN_SAMPLE&status=completed", token)
                    .optJSONArray("workflow_runs") ?: JSONArray()
            (0 until runs.length()).mapNotNull { i -> runs.optJSONObject(i)?.let(::durationOf) }
        }.getOrDefault(emptyList())

    /** Сколько шёл прогон; null — если время в ответе нечитаемо. */
    private fun durationOf(run: JSONObject): Long? {
        val start = isoMillis(run.optString("created_at"))
        val end = isoMillis(run.optString("updated_at"))
        return if (start <= 0L || end <= start) null else end - start
    }

    internal fun medianOf(values: List<Long>): Long? {
        if (values.isEmpty()) return null
        return values.sorted()[values.size / 2]
    }

    private fun get(
        url: String,
        token: String,
    ): JSONObject {
        val connection =
            (URL(url).openConnection() as HttpURLConnection).apply {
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

    private fun token(context: Context): String? =
        File(context.filesDir, ".ghtoken")
            .takeIf { it.isFile }
            ?.readText()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private val ISO =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

    private fun isoMillis(text: String): Long =
        if (text.isBlank()) 0L else runCatching { ISO.parse(text)?.time ?: 0L }.getOrDefault(0L)
}
