package org.opencode.mobile.tts.silero

import org.junit.Assert.assertTrue
import org.junit.Test
import org.opencode.mobile.tts.silero.text.BertTokenizer
import org.opencode.mobile.tts.silero.text.SileroData
import org.opencode.mobile.tts.silero.text.Stress
import org.opencode.mobile.tts.silero.text.StressModels

/**
 * Этап 2, группа 3: омографы в контексте. `BertTokenizer` режет предложение на
 * токены BERT-словаря с метками `[HOMO] … [/HOMO]`, а выбор варианта из
 * `homodict` делает вероятность модели (`homo.ptl` на устройстве). Здесь модель
 * подменена контекстным fake: «замок» рядом с «Дону» — крепость, без контекста —
 * запор.
 */
class SileroHomographTest {
    private val data = SileroData(SYNTHETIC_JSON)

    /** Fake-акцентор (первая гласная) + контекстный fake-BERT. */
    private val contextAware = object : StressModels {
        override fun accentor(words: List<String>): Pair<Array<FloatArray>, Array<FloatArray>> =
            Pair(
                Array(words.size) { FloatArray(LOGITS).also { it[0] = 1f } },
                Array(words.size) { FloatArray(YO_CLASSES).also { it[0] = 1f } },
            )

        override fun homo(
            ids: List<LongArray>,
            starts: LongArray,
            ends: LongArray,
        ): FloatArray =
            FloatArray(ids.size) { i ->
                if (DONU_ID.toLong() in ids[i].toList()) CASTLE_PROB else LOCK_PROB
            }
    }

    @Test
    fun lockContextPicksLockVariant() {
        val out = Stress(data, contextAware).apply("открыли замок")
        assertTrue("ждали зам+ок в: $out", out.contains("зам+ок"))
    }

    @Test
    fun castleContextPicksKrepostVariant() {
        val out = Stress(data, contextAware).apply("старый замок на Дону")
        assertTrue("ждали з+амок в: $out", out.contains("з+амок"))
    }

    @Test
    fun tokenizerWrapsHomographWithHomoTokens() {
        val tokenizer = BertTokenizer(data)
        val ids = tokenizer.encode("старый [HOMO] замок [/HOMO] на Дону").toList()
        assertTrue("нет [HOMO] в $ids", HOMO_START.toLong() in ids)
        assertTrue("нет [/HOMO] в $ids", HOMO_END.toLong() in ids)
        assertTrue("нет id слова «замок» в $ids", ZAMOK_ID.toLong() in ids)
        assertTrue("нет id слова «дону» в $ids", DONU_ID.toLong() in ids)
        assertTrue("нет [CLS] в $ids", CLS_ID.toLong() in ids)
        assertTrue("нет [SEP] в $ids", SEP_ID.toLong() in ids)
    }

    companion object {
        private const val LOGITS = 10
        private const val YO_CLASSES = 7
        private const val CASTLE_PROB = 0.1f
        private const val LOCK_PROB = 0.9f
        private const val CLS_ID = 1
        private const val SEP_ID = 2
        private const val HOMO_START = 4
        private const val HOMO_END = 5
        private const val ZAMOK_ID = 6
        private const val DONU_ID = 7
        private val SYNTHETIC_JSON =
            """
            {"symbols": "_~|!+,-.:;?абвгдежзийклмнопрстуфхцчшщъыьэюяё–… ",
            "symbol_to_id": {"_": 0, "~": 1, "|": 2, "!": 3, "+": 4, ",": 5, "-": 6, ".": 7, ":": 8, ";": 9, "?": 10,
            "а": 11, "б": 12, "в": 13, "г": 14, "д": 15, "е": 16, "ж": 17, "з": 18, "и": 19, "й": 20, "к": 21,
            "л": 22, "м": 23, "н": 24, "о": 25, "п": 26, "р": 27, "с": 28, "т": 29, "у": 30, "ф": 31, "х": 32,
            "ц": 33, "ч": 34, "ш": 35, "щ": 36, "ъ": 37, "ы": 38, "ь": 39, "э": 40, "ю": 41, "я": 42, "ё": 43,
            "–": 44, "…": 45, " ": 46},
            "sos": "|", "eos": "~", "alphabet": "абвгдежзийклмнопрстуфхцчшщъыьэюяё+",
            "speakers": {"aidar": 0, "kseniya": 2},
            "bases": {"aidar": "aidar"},
            "exceptions": {},
            "homodict": {"замок": ["з+амок", "зам+ок"]},
            "bert": {"cls": 1, "sep": 2, "pad": 0, "unk": 3, "homo_start": 4, "homo_end": 5,
            "vocab": {"[PAD]": 0, "[CLS]": 1, "[SEP]": 2, "[UNK]": 3, "[HOMO]": 4, "[/HOMO]": 5,
            "замок": 6, "дону": 7, "открыли": 8, "старый": 9, "на": 10}},
            "phrases": {}, "gram": {},
            "type2id": {"st": 0},
            "wh_forms": [], "leading_fillers": [], "tag_patterns": []}
            """.trimIndent()
    }
}
