package org.opencode.mobile.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Граница `POST /v1/ui/click`: нажатие в окне приложения — не чтение статуса,
 * поэтому у каждого отказа должна быть причина, а не «нашлось что-то похожее».
 */
class MediaUiClickRequestValidatorTest {
    // Хелпер повторяет полную подпись валидатора: каждый тест задаёт только то,
    // что проверяет, остальное — дефолты.
    @Suppress("LongParameterList")
    private fun click(
        packageName: String = "org.opencode.mobile.debug",
        textContains: List<String> = emptyList(),
        contentDescriptions: List<String> = emptyList(),
        resourceIds: List<String> = emptyList(),
        bounds: MediaUiBounds? = null,
        action: String? = null,
        text: String? = null,
        timeoutMs: Long? = null,
    ) = MediaUiClickRequestValidator.click(
        packageName = packageName,
        textContains = textContains,
        contentDescriptions = contentDescriptions,
        resourceIds = resourceIds,
        bounds = bounds,
        action = action,
        text = text,
        timeoutMs = timeoutMs,
    )

    @Test
    fun `текст и описание складываются в один тап`() {
        val spec = click(textContains = listOf("L1"), contentDescriptions = listOf("Ядро памяти (MemoryCore)"))

        assertEquals("org.opencode.mobile.debug", spec.target.packageName)
        assertEquals(listOf("L1"), spec.target.textContains)
        assertEquals(listOf("Ядро памяти (MemoryCore)"), spec.target.contentDescriptions)
        assertEquals(MediaUiAction.CLICK, spec.action.kind)
        assertEquals(MediaUiClickRequestValidator.DEFAULT_TIMEOUT_MS, spec.timeoutMs)
    }

    @Test
    fun `пустые селекторы выбрасываются, а не матчатся со всем`() {
        val spec = click(textContains = listOf("  ", "L0", ""))

        assertEquals(listOf("L0"), spec.target.textContains)
    }

    @Test
    fun `тап без селектора не проходит`() {
        val thrown = assertThrows(IllegalArgumentException::class.java) { click() }

        assertTrue("причина обязана называть селектор", thrown.message.orEmpty().contains("selector"))
    }

    @Test
    fun `прямоугольник сам говорит, куда нажать`() {
        val spec = click(bounds = MediaUiBounds(10, 20, 110, 80))

        assertEquals(MediaUiBounds(10, 20, 110, 80), spec.target.bounds)
    }

    @Test
    fun `пакет обязателен`() {
        val thrown = assertThrows(IllegalArgumentException::class.java) { click(packageName = "   ") }

        assertEquals("package is required", thrown.message)
    }

    @Test
    fun `таймаут за пределами службы отклоняется`() {
        val below = assertThrows(IllegalArgumentException::class.java) {
            click(textContains = listOf("L1"), timeoutMs = 10)
        }
        val above = assertThrows(IllegalArgumentException::class.java) {
            click(textContains = listOf("L1"), timeoutMs = 60_000)
        }

        assertTrue(below.message.orEmpty().contains("timeout_ms"))
        assertTrue(above.message.orEmpty().contains("timeout_ms"))
    }
}
