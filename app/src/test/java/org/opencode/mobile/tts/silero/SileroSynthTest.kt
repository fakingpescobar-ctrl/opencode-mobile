package org.opencode.mobile.tts.silero

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Чистые JVM-тесты этапа 1 Silero: формат WAV и расчёт RTF. Android-моков нет:
 * инференс проверяется живым прогоном через мост, не юнит-тестом.
 */
class SileroSynthTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `wav header matches pcm16 mono layout`() {
        val file = tmp.newFile("test.wav")
        val samples = FloatArray(SAMPLE_COUNT) { ((it % SAMPLE_PERIOD) - SAMPLE_HALF) / SAMPLE_HALF.toFloat() }
        SileroWav.write(file, samples, SAMPLE_RATE)

        val bytes = file.readBytes()
        assertEquals(HEADER_BYTES + SAMPLE_COUNT * BYTES_PER_SAMPLE, bytes.size)
        assertEquals("RIFF", String(bytes, 0, 4))
        assertEquals("WAVE", String(bytes, 8, 4))
        assertEquals("fmt ", String(bytes, 12, 4))
        assertEquals("data", String(bytes, 36, 4))
        assertEquals(SAMPLE_RATE, bytes.readIntLE(24))
        assertEquals(SAMPLE_RATE * BYTES_PER_SAMPLE, bytes.readIntLE(28))
        assertEquals(BITS_PER_SAMPLE.toShort(), bytes.readShortLE(34))
    }

    @Test
    fun `rtf is synthesis time over audio duration`() {
        val result = SileroSynth.Result(FloatArray(SAMPLE_COUNT), SAMPLE_RATE, SYNTH_MS)
        assertEquals(AUDIO_SEC, result.durationSec, 1e-9)
        assertEquals(SYNTH_MS / MILLIS_IN_SEC / AUDIO_SEC, result.rtf, 1e-9)
        assertTrue(result.rtf > 0.0)
    }

    @Test
    fun `wav write clamps out of range samples`() {
        val file = tmp.newFile("clamp.wav")
        SileroWav.write(file, floatArrayOf(CLAMP_LOW, CLAMP_HIGH, MID), SAMPLE_RATE)
        val bytes = file.readBytes()
        val first = bytes.readShortLE(HEADER_BYTES).toInt()
        assertEquals(SHORT_MIN, first)
    }

    companion object {
        private const val SAMPLE_RATE = 24_000
        private const val SAMPLE_COUNT = 2_400
        private const val SAMPLE_PERIOD = 100
        private const val SAMPLE_HALF = 50
        private const val SYNTH_MS = 500L
        private const val AUDIO_SEC = 0.1
        private const val MILLIS_IN_SEC = 1000.0
        private const val HEADER_BYTES = 44
        private const val BYTES_PER_SAMPLE = 2
        private const val BITS_PER_SAMPLE = 16
        private const val CLAMP_LOW = -2f
        private const val CLAMP_HIGH = 2f
        private const val MID = 0.5f
        private const val SHORT_MIN = -32767

        private fun File.readIntLE(offset: Int): Int =
            inputStream().use { stream ->
                stream.skip(offset.toLong())
                var value = 0
                repeat(4) { i -> value = value or (stream.read() shl (i * BYTE_BITS)) }
                value
            }

        private fun File.readShortLE(offset: Int): Short =
            inputStream().use { stream ->
                stream.skip(offset.toLong())
                val low = stream.read()
                val high = stream.read()
                ((high shl 8) or low).toShort()
            }

        private const val BYTE_BITS = 8
    }
}
