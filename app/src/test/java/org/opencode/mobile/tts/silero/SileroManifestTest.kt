package org.opencode.mobile.tts.silero

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SileroManifestTest {
    private val packJson =
        """
        {"format": 2, "id": "ru", "title": "Штатные голоса Silero v5.5", "license": "CC BY-NC-SA 4.0",
        "source": "https://models.silero.ai/models/tts/ru/v5_5_ru.pt",
        "symbols": "_~|!+,-.:;?абвгдежзийклмнопрстуфхцчшщъыьэюяё–… ",
        "symbol_to_id": {"_": 0, "~": 1, "|": 2, "!": 3, "+": 4, ",": 5, "-": 6, ".": 7, ":": 8, ";": 9, "?": 10,
        "а": 11, "б": 12, "в": 13, "г": 14, "д": 15, "е": 16, "ж": 17, "з": 18, "и": 19, "й": 20, "к": 21,
        "л": 22, "м": 23, "н": 24, "о": 25, "п": 26, "р": 27, "с": 28, "т": 29, "у": 30, "ф": 31, "х": 32,
        "ц": 33, "ч": 34, "ш": 35, "щ": 36, "ъ": 37, "ы": 38, "ь": 39, "э": 40, "ю": 41, "я": 42, "ё": 43,
        "–": 44, "…": 45, " ": 46},
        "sos": "|", "eos": "~", "alphabet": "абвгдежзийклмнопрстуфхцчшщъыьэюяё+",
        "types": true,
        "speakers": {"aidar": 0, "baya": 1, "kseniya": 2, "eugene": 3, "xenia": 4}}
        """.trimIndent()

    @Test
    fun packJsonParsesVoicesAndFormat() {
        val spec = SileroPackSpec.parse(packJson)
        assertEquals(2, spec.format)
        assertEquals("ru", spec.id)
        assertEquals("Штатные голоса Silero v5.5", spec.title)
        assertEquals(mapOf("aidar" to 0, "baya" to 1, "kseniya" to 2, "eugene" to 3, "xenia" to 4), spec.speakers)
        assertTrue(spec.types)
        assertEquals("ru", spec.lang)
        assertNull(spec.defaultVoice)
        assertTrue(spec.bases.isEmpty())
        assertEquals(SileroPackFiles.DEFAULT_VOICE, "aidar")
        assertTrue(SileroPackFiles.DEFAULT_VOICE in spec.speakers)
    }

    @Test
    fun sequenceWrapsTextWithSosAndEosAndSkipsUnknown() {
        val symbols = SileroPackSpec.parse(packJson).symbols
        assertEquals('|', symbols.sos)
        assertEquals('~', symbols.eos)
        assertEquals(47, symbols.symbolToId.size)
        assertEquals("!+,-.:;?абвгдежзийклмнопрстуфхцчшщъыьэюяё–… ", symbols.allowed)
        assertEquals(listOf(2L, 26L, 27L, 19L, 13L, 16L, 29L, 7L, 1L), symbols.sequence("привет.").toList())
        // Латиница вне таблицы пропускается, «ё» и пробел остаются.
        assertEquals(listOf(2L, 43L, 46L, 13L, 1L), symbols.sequence("eZё в").toList())
    }

    @Test
    fun builtinSileroRuJsonParsesSpeakers() {
        val builtin =
            """
            {"symbols": "_~|!+,-.:;?абвгдежзийклмнопрстуфхцчшщъыьэюяё–… ",
            "symbol_to_id": {"_": 0, "~": 1, "|": 2, "!": 3, "а": 11, " ": 46},
            "sos": "|", "eos": "~", "alphabet": "абвгдежзийклмнопрстуфхцчшщъыьэюяё+",
            "types": true, "speakers": {"aidar": 0, "kseniya": 2, "olga": 21},
            "bases": {"kseniya": "aidar"}, "exceptions": {"его": [2, -1]}}
            """.trimIndent()
        val spec = SileroBuiltinSpec.parse(builtin)
        assertEquals(mapOf("aidar" to 0, "kseniya" to 2, "olga" to 21), spec.speakers)
        assertEquals(mapOf("kseniya" to "aidar"), spec.bases)
        assertTrue(spec.types)
        assertEquals(listOf(2L, 11L, 46L, 1L), spec.symbols.sequence("а ").toList())
        assertEquals('|', SileroSymbols.fromJson(JSONObject(builtin)).sos)
    }

    @Test
    fun rejectsBadPacks() {
        assertThrows(IllegalArgumentException::class.java) {
            SileroPackSpec.parse("""{"format": 1, "id": "ru", "speakers": {"aidar": 0}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SileroPackSpec.parse("""{"format": 2, "id": "ru", "speakers": {}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SileroPackSpec.parse("""{"format": 2, "id": "Bad Id", "speakers": {"aidar": 0}}""")
        }
    }

    @Test
    fun audioDefaultsAreSupported() {
        assertEquals(48000, SileroAudio.DEFAULT_SAMPLE_RATE)
        assertEquals(setOf(24000, 48000), SileroAudio.SUPPORTED_SAMPLE_RATES)
        assertEquals(80, SileroAudio.FRAMES_PER_SECOND)
        assertTrue(SileroPacks.RU.archiveBytes > 0L)
        assertTrue(SileroPacks.CIS_RU.archiveBytes > 0L)
        assertFalse(SileroEngine(File("nonexistent")).isReady())
    }

    @Test
    fun allowedBuildsFromSymbolTableForCisLayout() {
        // У cis_ru строка symbols начинается не с `_~|`, а сразу с `|`: слепой
        // substring(3) терял бы `!` и `'`. Allowed строится из symbol_to_id.
        val cis =
            """
            {"format": 2, "id": "cis_ru",
            "symbols": "|!'+,-.:;?hабв ",
            "symbol_to_id": {"_": 0, "~": 1, "|": 2, "!": 3, "'": 4, "+": 5, ",": 6, "-": 7, ".": 8,
            ":": 9, ";": 10, "?": 11, "h": 12, "а": 13, "б": 14, "в": 15, " ": 16},
            "sos": "|", "eos": "~", "alphabet": "hабв!'+",
            "types": false, "speakers": {"ru_aigul": 1}}
            """.trimIndent()
        val symbols = SileroPackSpec.parse(cis).symbols
        assertEquals("!'+,-.:;?hабв ", symbols.allowed)
        assertTrue('!' in symbols.allowed)
        assertTrue('\'' in symbols.allowed)
    }
}
