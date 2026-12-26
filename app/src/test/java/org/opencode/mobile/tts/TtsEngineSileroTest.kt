package org.opencode.mobile.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.opencode.mobile.tts.silero.SileroPackFiles
import org.opencode.mobile.tts.silero.SileroPackSpec

/**
 * Этап 3: Silero v5.5 — такая же опция движка, как Supertonic, но дефолт при
 * включении остаётся за Supertonic; голос по умолчанию — aidar, список голосов
 * берётся из установленного пака (не выдуман).
 */
class TtsEngineSileroTest {
    @Test
    fun `silero is a local engine option with own pref value`() {
        assertEquals(TtsEngine.Silero, TtsEngine.fromPref("silero"))
        assertTrue(TtsEngine.Silero.isLocalModel)
        assertTrue("Silero" in TtsEngine.Silero.label)
    }

    @Test
    fun `supertonic stays the default when enabling`() {
        assertEquals(TtsEngine.Off, TtsEngine.fromPref(null))
        assertEquals(TtsEngine.Sherpa, TtsEngine.fromPref("system"))
        assertEquals("sherpa", TtsEngine.Sherpa.prefValue)
    }

    @Test
    fun `config keeps supertonic model and defaults silero voice to aidar`() {
        val cfg = TtsConfig(engine = TtsEngine.Silero, model = TtsConfig.DEFAULT_MODEL, sid = 0, speechRate = 1f)
        assertEquals(SileroPackFiles.DEFAULT_VOICE, cfg.sileroVoice)
        assertEquals("aidar", cfg.sileroVoice)
        assertEquals("baya", cfg.copy(sileroVoice = "baya").sileroVoice)
        assertEquals(TtsConfig.DEFAULT_MODEL, cfg.model)
    }

    @Test
    fun `pack manifest lists five silero voices`() {
        val spec = SileroPackSpec.parse(PACK_JSON)
        assertEquals(setOf("aidar", "baya", "kseniya", "eugene", "xenia"), spec.speakers.keys)
        assertTrue(spec.speakers.containsKey(SileroPackFiles.DEFAULT_VOICE))
        assertTrue("v5.5" in spec.title)
    }

    companion object {
        private val PACK_JSON =
            """
            {"format": 2, "id": "ru", "title": "Штатные голоса Silero v5.5",
            "symbols": "_~|!+,-.:;?абвгдежзийклмнопрстуфхцчшщъыьэюяё–… ",
            "symbol_to_id": {"_": 0, "~": 1, "|": 2, "!": 3, "+": 4, ",": 5, "-": 6, ".": 7, ":": 8, ";": 9, "?": 10,
            "а": 11, " ": 46},
            "sos": "|", "eos": "~", "alphabet": "абвгдежзийклмнопрстуфхцчшщъыьэюяё+",
            "types": true,
            "speakers": {"aidar": 0, "baya": 1, "kseniya": 2, "eugene": 3, "xenia": 4}}
            """.trimIndent()
    }
}
