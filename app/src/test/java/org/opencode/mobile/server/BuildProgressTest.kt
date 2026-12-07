package org.opencode.mobile.server

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чистая часть живого прогресса сборок: счёт шагов и медиана.
 *
 * Обе цифры видит человек в шапке, поэтому ошибка тут — это не «полоска
 * дёрнулась», а вранье про «сколько ещё ждать».
 */
class BuildProgressTest {
    @Test
    fun `шаги считаются по всем джобам прогона без Post-уборки`() {
        val jobs =
            JSONObject(
                """
                {"jobs": [
                  {"steps": [
                    {"name": "Build", "status": "completed"},
                    {"name": "Unit tests", "status": "in_progress"}
                  ]},
                  {"steps": [
                    {"name": "Assemble", "status": "completed"},
                    {"name": "Upload APK", "status": "completed"},
                    {"name": "Post Gradle & wrapper cache", "status": "pending"},
                    {"name": "Complete job", "status": "in_progress"}
                  ]}
                ]}
                """.trimIndent(),
            )

        assertEquals(BuildProgress.StepProgress(done = 3, total = 4, current = "Unit tests"), BuildProgress.stepsOf(jobs))
    }

    @Test
    fun `успешный финиш показывается готовым и заполняет шкалу`() {
        val done =
            run(
                status = "completed",
                stepsDone = 4,
                stepsTotal = 4,
                finishedAtMs = 1L,
            )

        assertTrue(done.completed)
        assertEquals(1f, done.progress, 0.0001f)
        assertFalse(done.active)
    }

    @Test
    fun `прогон без шагов не делит на ноль`() {
        val run = run(stepsDone = 0, stepsTotal = 0, status = "queued")

        assertEquals(0f, run.progress, 0.0001f)
        assertEquals("…", run.stepsText)
        assertTrue(run.active)
    }

    @Test
    fun `медиана берёт середину и не падает на пустом списке`() {
        assertEquals(30L, BuildProgress.medianOf(listOf(40L, 10L, 30L)))
        assertEquals(30L, BuildProgress.medianOf(listOf(10L, 40L, 20L, 30L)))
        assertNull(BuildProgress.medianOf(emptyList()))
    }

    @Test
    fun `остаток печатается в секундах и минутах, завершённый прогон неактивен`() {
        val running = run(status = "in_progress", stepsDone = 2, stepsTotal = 4, etaMs = 45_000L)
        val done = run(status = "completed", stepsDone = 4, stepsTotal = 4)

        assertEquals("~45с", running.etaText)
        assertEquals("2/4", running.stepsText)
        assertEquals(0.5f, running.progress, 0.0001f)
        assertNull(run(status = "in_progress", etaMs = 0L).etaText)
        assertFalse(done.active)
    }

    private fun run(
        status: String = "in_progress",
        stepsDone: Int = 1,
        stepsTotal: Int = 2,
        finishedAtMs: Long = 0L,
        etaMs: Long? = null,
    ) = BuildProgress.Run(
        workflow = "CI",
        status = status,
        conclusion = if (status == "completed") "success" else null,
        stepsDone = stepsDone,
        stepsTotal = stepsTotal,
        currentStep = null,
        startedAtMs = 0L,
        finishedAtMs = finishedAtMs,
        etaMs = etaMs,
        htmlUrl = "https://example.invalid",
    )
}
