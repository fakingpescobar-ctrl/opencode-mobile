package org.opencode.mobile.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Ударения — только тому движку, который их понимает.
 *
 * Qwen3-TTS читает комбинирующий акут U+0301 отдельным звуком: «Прове́рка»
 * звучит как «Провеюрка». Поэтому на вход движку без поддержки ударений знак
 * не отдаём, а если он пришёл извне — вырезаем.
 */
class StressMarksTest {
    @Test
    fun `знак ударения вырезается, текст остаётся`() {
        assertEquals(
            "Проверка озвучки. Раз, два, три.",
            withoutStressMarks("Прове́рка озву́чки. Ра́з, два, три́."),
        )
    }

    @Test
    fun `текст без знаков не меняется`() {
        assertEquals("1.5,2 % и 0.36,188%", withoutStressMarks("1.5,2 % и 0.36,188%"))
    }

    @Test
    fun `по умолчанию движок ударений не понимает`() {
        val synth =
            object : SpeechSynth {
                override val sampleRate: Int = 24_000

                override fun synthesize(
                    text: String,
                    sid: Int,
                    speed: Float,
                ): TtsAudio? = null
            }
        assertFalse(synth.understandsStress)
    }
}
