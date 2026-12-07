package org.opencode.mobile.server

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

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

    private const val MEDIAN_TTL_MS = 30 * 60 * 1000L
    private const val PREFS = "build-progress"
    private const val SECONDS_PER_MINUTE = 60L
    private const val MS_PER_SECOND = 1000L
    private const val MINUTE_ROUND_UP = SECONDS_PER_MINUTE - 1
    private const val TAG = "BuildProgress"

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
                val eta = etaMs?.takeIf { it > 0L } ?: return null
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
            val token = GitHubActions.token(context)
            if (token == null) {
                Log.d(TAG, "active=0 нет токена .ghtoken")
                return@withContext emptyList()
            }
            val runs =
                WORKFLOWS
                    .mapNotNull { (label, file) -> latest(context, token, label, file) }
                    .filter { it.active }
            // Без этой строки «полоски нет» и «API молчит» снаружи неразличимы:
            // runCatching ниже глотает причину, и в логе остаётся пустота.
            val summary = runs.joinToString { "${it.workflow}:${it.status}" }
            Log.d(TAG, "active=${runs.size} $summary")
            runs
        }

    private fun latest(
        context: Context,
        token: String,
        label: String,
        workflow: String,
    ): Run? {
        val url = "${GitHubActions.API}/repos/${GitHubActions.REPO}/actions/workflows/$workflow/runs?per_page=1&branch=main"
        val run =
            runCatching {
                GitHubActions.get(url, token).optJSONArray("workflow_runs")?.optJSONObject(0)
            }
                .onFailure { Log.w(TAG, "runs $workflow: ${it.message}") }
                .getOrNull() ?: return null
        val startedAt = GitHubActions.isoMillis(run.optString("run_started_at").ifBlank { run.optString("created_at") })
        // Шаги — отдельный запрос, и его провал не должен прятать сам прогон:
        // раньше один runCatching на весь latest() возвращал null, и полоска
        // исчезала, хотя сборка шла. Нет шагов — покажем «…».
        val steps =
            runCatching { steps(token, run.optString("jobs_url")) }
                .onFailure { Log.w(TAG, "jobs $workflow: ${it.message}") }
                .getOrDefault(0 to 0)
        return Run(
            workflow = label,
            status = run.optString("status"),
            stepsDone = steps.first,
            stepsTotal = steps.second,
            startedAtMs = startedAt,
            etaMs = etaMs(context, token, label, workflow, startedAt),
            htmlUrl = run.optString("html_url"),
        )
    }

    /** Сколько шагов уже завершено и сколько всего (по всем джобам прогона). */
    private fun steps(
        token: String,
        jobsUrl: String,
    ): Pair<Int, Int> {
        if (jobsUrl.isBlank()) return 0 to 0
        return stepsOf(GitHubActions.get(jobsUrl, token))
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
     * Остаток по медиане длительности прошлых прогонов.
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
        val median = if (fresh) null else medianOf(GitHubActions.durations(token, workflow))
        if (median != null) {
            prefs
                .edit()
                .putLong(key, median)
                .putLong("${key}_at", System.currentTimeMillis())
                .apply()
        }
        return median ?: cached.takeIf { it > 0L }
    }

    internal fun medianOf(values: List<Long>): Long? {
        if (values.isEmpty()) return null
        return values.sorted()[values.size / 2]
    }
}
