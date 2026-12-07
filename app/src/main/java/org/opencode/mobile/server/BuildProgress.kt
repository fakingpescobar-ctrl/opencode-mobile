package org.opencode.mobile.server

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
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
    private const val DONE_VISIBLE_MS = 3 * 60 * 1000L
    private const val PREFS = "build-progress"
    private const val SECONDS_PER_MINUTE = 60L
    private const val MS_PER_SECOND = 1000L
    private const val MINUTE_ROUND_UP = SECONDS_PER_MINUTE - 1
    private const val TAG = "BuildProgress"

    /** Шаги: сколько сделано, сколько всего и что идёт сейчас. */
    internal data class StepProgress(
        val done: Int,
        val total: Int,
        val current: String?,
    )

    /** Один прогон так, как его видит шапка. */
    internal data class Run(
        val workflow: String,
        val status: String,
        val conclusion: String?,
        val stepsDone: Int,
        val stepsTotal: Int,
        val currentStep: String?,
        val startedAtMs: Long,
        val finishedAtMs: Long,
        val etaMs: Long?,
        val fetchedAtMs: Long,
        val htmlUrl: String,
    ) {
        val active: Boolean get() = status == "queued" || status == "in_progress" || status == "waiting"

        /** Прогон ещё не получил раннер: шагов нет, и «…» тут читалось как зависание. */
        val waiting: Boolean get() = status == "queued"

        /** Успешный финиш ещё пару минут висит в шапке как «готово». */
        val completed: Boolean get() = status == "completed" && conclusion == "success"

        val progress: Float
            get() =
                when {
                    completed -> 1f
                    stepsTotal <= 0 -> 0f
                    else -> stepsDone.toFloat() / stepsTotal.coerceAtLeast(1)
                }

        /** «4/7» — честный счёт шагов, а не выдуманный процент. */
        val stepsText: String
            get() =
                when {
                    waiting -> "в очереди"
                    stepsTotal <= 0 -> "…"
                    else -> "$stepsDone/$stepsTotal"
                }

        /** Сколько прогон уже ждёт раннер: очередь GitHub Actions не видна иначе. */
        val waitText: String?
            get() {
                if (!waiting) return null
                val waited = fetchedAtMs - startedAtMs
                return if (waited > 0L) shortDuration(waited) else null
            }

        /** «~3 мин», «~40 с» или null, когда статистики ещё нет. */
        val etaText: String?
            get() {
                val eta = etaMs?.takeIf { it > 0L } ?: return null
                return "~" + shortDuration(eta)
            }

        private fun shortDuration(ms: Long): String {
            val seconds = (ms / MS_PER_SECOND).coerceAtLeast(0)
            return if (seconds < SECONDS_PER_MINUTE) {
                "${seconds}с"
            } else {
                "${(seconds + MINUTE_ROUND_UP) / SECONDS_PER_MINUTE}мин"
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
            val now = System.currentTimeMillis()
            val runs =
                WORKFLOWS
                    .mapNotNull { (label, file) -> latest(context, token, label, file) }
                    .filter { it.active || recentlyCompleted(it, now) }
            // Без этой строки «полоски нет» и «API молчит» снаружи неразличимы:
            // runCatching ниже глотает причину, и в логе остаётся пустота.
            val summary = runs.joinToString { "${it.workflow}:${it.status} ${it.stepsText} ${it.currentStep ?: "-"}" }
            Log.d(TAG, "active=${runs.size} $summary")
            runs
        }

    /** Успешный финиш, который ещё держим в шапке как «готово». */
    private fun recentlyCompleted(
        run: Run,
        now: Long,
    ): Boolean = run.completed && run.finishedAtMs > 0L && now - run.finishedAtMs < DONE_VISIBLE_MS

    private fun latest(
        context: Context,
        token: String,
        label: String,
        workflow: String,
    ): Run? {
        val url = "${GitHubActions.API}/repos/${GitHubActions.REPO}/actions/workflows/$workflow/runs?per_page=1&branch=main"
        val runs = runCatching { GitHubActions.get(url, token).optJSONArray("workflow_runs")?.optJSONObject(0) }
        runs.exceptionOrNull()?.let { Log.w(TAG, "runs $workflow: ${it.message}") }
        val run = runs.getOrNull() ?: return null
        val startedAt = GitHubActions.isoMillis(run.optString("run_started_at").ifBlank { run.optString("created_at") })
        // Шаги — отдельный запрос, и его провал не должен прятать сам прогон:
        // раньше один runCatching на весь latest() возвращал null, и полоска
        // исчезала, хотя сборка шла. Нет шагов — покажем «…».
        val stepsCall = runCatching { steps(token, run.optString("jobs_url")) }
        stepsCall.exceptionOrNull()?.let { Log.w(TAG, "jobs $workflow: ${it.message}") }
        val steps = stepsCall.getOrDefault(StepProgress(0, 0, null))
        val status = run.optString("status")
        return Run(
            workflow = label,
            status = status,
            conclusion = run.optString("conclusion").ifBlank { null },
            stepsDone = steps.done,
            stepsTotal = steps.total,
            currentStep = steps.current,
            startedAtMs = startedAt,
            finishedAtMs = GitHubActions.isoMillis(run.optString("updated_at")),
            // Очередь ещё не начала работу: медиана считается от старта, и на
            // `queued` она давала ложный остаток (или сразу ноль) — не считаем.
            etaMs = if (status == "in_progress") etaMs(context, token, label, workflow, startedAt) else null,
            fetchedAtMs = System.currentTimeMillis(),
            htmlUrl = run.optString("html_url"),
        )
    }

    /** Сколько шагов уже завершено и сколько всего (по всем джобам прогона). */
    private fun steps(
        token: String,
        jobsUrl: String,
    ): StepProgress {
        if (jobsUrl.isBlank()) return StepProgress(0, 0, null)
        return stepsOf(GitHubActions.get(jobsUrl, token))
    }

    /** Чистая часть [steps]: ответ `/jobs` → шаги прогона. */
    internal fun stepsOf(jobs: JSONObject): StepProgress {
        val array = jobs.optJSONArray("jobs") ?: return StepProgress(0, 0, null)
        var done = 0
        var total = 0
        val currentSteps = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val steps = array.optJSONObject(i)?.optJSONArray("steps")
            if (steps != null) {
                val part = stepsInJob(steps)
                done += part.done
                total += part.total
                part.current?.let { currentSteps += it }
            }
        }
        return StepProgress(done, total, currentSteps.takeIf { it.isNotEmpty() }?.joinToString(" · "))
    }

    /** Шаги одной джобы; Post-уборка в счёт не входит. */
    private fun stepsInJob(steps: JSONArray): StepProgress {
        var done = 0
        var total = 0
        val currentSteps = mutableListOf<String>()
        for (j in 0 until steps.length()) {
            val step = steps.optJSONObject(j)
            val name = step?.optString("name").orEmpty()
            // Post-уборка и закрытие джобы — служебные шаги GitHub. Они не
            // должны раздувать счётчик и создавать ощущение, что работа идёт.
            if (step != null && !isServiceStep(name)) {
                total++
                val status = step.optString("status")
                if (status == "completed") done++
                if (status == "in_progress" && name.isNotBlank()) currentSteps += name
            }
        }
        return StepProgress(done, total, currentSteps.takeIf { it.isNotEmpty() }?.joinToString(" · "))
    }

    /**
     * Служебные шаги, которые GitHub добавляет сам: `Post …` — уборка после
     * сборки, `Complete job` — закрытие джобы. Они появляются уже в конце и,
     * если их считать, знаменатель растёт на ходу (20 → 21 → 22), а шкала
     * дважды доезжает до 100% до реального финиша.
     */
    private fun isServiceStep(name: String): Boolean = name.startsWith("Post ") || name == "Complete job"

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
