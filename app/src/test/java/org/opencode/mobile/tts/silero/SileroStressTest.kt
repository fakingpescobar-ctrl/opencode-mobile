package org.opencode.mobile.tts.silero

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.opencode.mobile.tts.silero.text.Rules
import org.opencode.mobile.tts.silero.text.SileroData
import org.opencode.mobile.tts.silero.text.Stress
import org.opencode.mobile.tts.silero.text.StressModels

/**
 * Этап 2, группа 2: ударения (`Stress`) на синтетических данных модели
 * (JVM, без native-моделей): fake-акцентор на первую гласную и fake-BERT
 * омографов, как в тестах upstream. Реальный `accentor.ptl` проверяется живым
 * прогоном на устройстве.
 */
class SileroStressTest {
    private val data = SileroData(SYNTHETIC_JSON)

    /** Ударение на первую гласную, «ё» нет — как в upstream StressTest. */
    private val firstVowel = object : StressModels {
        override fun accentor(words: List<String>): Pair<Array<FloatArray>, Array<FloatArray>> =
            Pair(
                Array(words.size) { FloatArray(LOGITS).also { it[0] = 1f } },
                Array(words.size) { FloatArray(YO_CLASSES).also { it[0] = 1f } },
            )

        override fun homo(
            ids: List<LongArray>,
            starts: LongArray,
            ends: LongArray,
        ): FloatArray = FloatArray(ids.size) { HIGH_CONFIDENCE }
    }

    @Test
    fun exceptionsWinOverModel() {
        assertEquals("ег+о", Stress(data, firstVowel).apply("его"))
    }

    @Test
    fun accentorPlacesPlusBeforeStressedVowel() {
        assertEquals("+а м+ама", Stress(data, firstVowel).apply("а мама"))
    }

    @Test
    fun homographPickedByBertPrediction() {
        val variants = data.homodict.getValue("замок").sorted()
        val out = Stress(data, firstVowel).apply("замок")
        assertEquals(variants[1], out)
        assertTrue(out.contains('+'))
    }

    @Test
    fun userDictAppliedLastAndKeepsExistingPlus() {
        val withDict = Stress(data, firstVowel, mapOf("мама" to "мам+а"))
        assertEquals("мам+а", withDict.apply("мама"))
        val before = Stress(data, firstVowel, mapOf("потом" to "пот+ом"))
        assertEquals("пот+ом", before.apply("потом"))
        val out = before.apply("обливаясь п+отом, а потом")
        assertTrue("ручное ударение не сохранилось: $out", out.contains("п+отом"))
        assertTrue("preset-слово не должно получать словарное пот+ом: $out", !out.contains("пот+ом"))
    }

    @Test
    fun manualStressInTextIsKept() {
        assertEquals("мам+а", Stress(data, firstVowel).apply("мам+а"))
    }

    @Test
    fun preparedSentenceGetsStressMarkers() {
        val stress = Stress(data, firstVowel, rules = Rules())
        val out = stress.apply("Замок на Дону открыли в пять часов.")
        assertTrue("нет «+» в: $out", out.contains('+'))
        assertTrue(out, out.contains("д+ону", ignoreCase = true))
        assertTrue(out, out.contains("+"))
    }

    companion object {
        private const val LOGITS = 10
        private const val YO_CLASSES = 7
        private const val HIGH_CONFIDENCE = 0.9f
        private val SYNTHETIC_JSON =
            """
            {"symbols": "_~|!+,-.:;?абвгдежзийклмнопрстуфхцчшщъыьэюяё–… ",
            "symbol_to_id": {"_": 0, "~": 1, "|": 2, "!": 3, "+": 4, ",": 5, "-": 6, ".": 7, ":": 8, ";": 9, "?": 10,
            "а": 11, "б": 12, "в": 13, "г": 14, "д": 15, "е": 16, "ж": 17, "з": 18, "и": 19, "й": 20, "к": 21,
            "л": 22, "м": 23, "н": 24, "о": 25, "п": 26, "р": 27, "с": 28, "т": 29, "у": 30, "ф": 31, "х": 32,
            "ц": 33, "ч": 34, "ш": 35, "щ": 36, "ъ": 37, "ы": 38, "ь": 39, "э": 40, "ю": 41, "я": 42, "ё": 43,
            "–": 44, "…": 45, " ": 46},
            "sos": "|", "eos": "~", "alphabet": "абвгдежзийклмнопрстуфхцчшщъыьэюяё+",
            "speakers": {"aidar": 0, "baya": 1, "kseniya": 2, "eugene": 3, "xenia": 4},
            "exceptions": {"его": [2, -1]},
            "homodict": {"замок": ["з+амок", "зам+ок"]},
            "bert": {"cls": 1, "sep": 2, "pad": 0, "unk": 3, "homo_start": 4, "homo_end": 5,
            "vocab": {"[PAD]": 0, "[CLS]": 1, "[SEP]": 2, "[UNK]": 3, "[HOMO]": 4, "[/HOMO]": 5, "замок": 6}},
            "phrases": {}, "gram": {},
            "type2id": {"st": 0, "general_q": 1, "exclaim": 2},
            "wh_forms": [], "leading_fillers": [], "tag_patterns": []}
            """.trimIndent()
    }
}
