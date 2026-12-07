package org.opencode.mobile.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Граница `POST /v1/ui/swipe`: жест уходит в систему, поэтому кривые координаты
 * должны отсекаться здесь, а не отменяться уже на экране.
 */
class MediaUiSwipeRequestValidatorTest {
    private fun swipe(
        fromX: Int = 540,
        fromY: Int = 1800,
        toX: Int = 540,
        toY: Int = 600,
        durationMs: Long? = null,
    ) = MediaUiSwipeRequestValidator.swipe(fromX, fromY, toX, toY, durationMs)

    @Test
    fun `свайп вверх получает дефолтную длительность`() {
        val spec = swipe()

        assertEquals(540, spec.fromX)
        assertEquals(1800, spec.fromY)
        assertEquals(540, spec.toX)
        assertEquals(600, spec.toY)
        assertEquals(MediaUiSwipeRequestValidator.DEFAULT_DURATION_MS, spec.durationMs)
    }

    @Test
    fun `нулевая длина отклоняется`() {
        val thrown = assertThrows(IllegalArgumentException::class.java) {
            swipe(fromX = 300, fromY = 300, toX = 300, toY = 300)
        }

        assertTrue(thrown.message.orEmpty().contains("must differ"))
    }

    @Test
    fun `отрицательная координата отклоняется`() {
        val thrown = assertThrows(IllegalArgumentException::class.java) {
            swipe(fromY = -1)
        }

        assertTrue(thrown.message.orEmpty().contains("from_y"))
    }

    @Test
    fun `длительность за пределами жеста отклоняется`() {
        val short = assertThrows(IllegalArgumentException::class.java) { swipe(durationMs = 10) }
        val long = assertThrows(IllegalArgumentException::class.java) { swipe(durationMs = 10_000) }

        assertTrue(short.message.orEmpty().contains("duration_ms"))
        assertTrue(long.message.orEmpty().contains("duration_ms"))
    }
}
