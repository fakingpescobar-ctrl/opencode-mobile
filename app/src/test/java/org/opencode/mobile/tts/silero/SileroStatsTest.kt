package org.opencode.mobile.tts.silero

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Этап 3: снимок последнего самотеста Silero для инфо-строки в настройках. */
class SileroStatsTest {
    @Test
    fun `records last result fields and resets`() {
        SileroStats.reset()
        assertNull(SileroStats.last())

        val result = SileroSynth.Result(FloatArray(SAMPLES), SAMPLE_RATE, MS, MODEL_TEXT)
        SileroStats.record(AT, VOICE, result)

        val last = SileroStats.last()!!
        assertEquals(AT, last.at)
        assertEquals(MS, last.ms)
        assertEquals(VOICE, last.voice)
        assertEquals(SAMPLES, last.samples)
        assertEquals(SAMPLE_RATE, last.sampleRate)
        assertEquals(result.rtf, last.rtf, TOLERANCE)
        assertEquals(MODEL_TEXT, last.modelText)

        SileroStats.reset()
        assertNull(SileroStats.last())
    }

    companion object {
        private const val AT = 1_800_000_000_000L
        private const val MS = 420L
        private const val SAMPLES = 96_000
        private const val SAMPLE_RATE = 48_000
        private const val TOLERANCE = 1e-9
        private const val VOICE = "aidar"
        private const val MODEL_TEXT = "з+амок на дону"
    }
}
