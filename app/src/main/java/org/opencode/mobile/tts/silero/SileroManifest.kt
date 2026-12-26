package org.opencode.mobile.tts.silero

import org.json.JSONObject

/**
 * Символы входа Silero v5.5_ru: одна и та же схема у `pack.json` и `silero_ru.json`.
 *
 * Таблица `symbol_to_id` — это словарь модели: текст сначала превращается в
 * последовательность id (`sos + текст + eos`), и только потом идёт в `tts_mel.ptl`.
 */
internal class SileroSymbols(
    val symbols: String,
    val symbolToId: Map<Char, Int>,
    val sos: Char,
    val eos: Char,
    val alphabet: Set<Char>,
) {
    /** Символы, допустимые во входе модели: без трёх служебных в начале `symbols` (`_~|`). */
    val allowed: String get() = symbols.substring(SERVICE_PREFIX_LENGTH)

    /** `sos + текст + eos`; символы вне таблицы пропускаются. */
    fun sequence(text: String): LongArray {
        val ids = ArrayList<Long>(text.length + IDS_OVERHEAD)
        ids += symbolToId.getValue(sos).toLong()
        for (c in text) symbolToId[c]?.let { ids += it.toLong() }
        ids += symbolToId.getValue(eos).toLong()
        return ids.toLongArray()
    }

    companion object {
        private const val SERVICE_PREFIX_LENGTH = 3
        private const val IDS_OVERHEAD = 2

        /** Разбор объекта с ключами `symbols`, `symbol_to_id`, `sos`, `eos`, `alphabet`. */
        fun fromJson(json: JSONObject): SileroSymbols {
            val source = json.getJSONObject("symbol_to_id")
            val map = source.keys().asSequence().associate { it[0] to source.getInt(it) }
            val sos = json.getString("sos")[0]
            val eos = json.getString("eos")[0]
            require(sos in map && eos in map) { "sos/eos нет в symbol_to_id" }
            return SileroSymbols(
                symbols = json.getString("symbols"),
                symbolToId = map,
                sos = sos,
                eos = eos,
                alphabet = json.getString("alphabet").toSet(),
            )
        }
    }
}

/** Частота дискретизации, которую принимает `tts_mel.ptl` (в JSON её нет — это свойство модели). */
internal object SileroAudio {
    const val SAMPLE_RATE_24K = 24000
    const val SAMPLE_RATE_48K = 48000
    const val DEFAULT_SAMPLE_RATE = SAMPLE_RATE_48K

    /** Кадр мел-модели: 12.5 мс, то есть 80 кадров в секунду. */
    const val FRAMES_PER_SECOND = 80
    const val FRAME_MS = 1000.0 / FRAMES_PER_SECOND

    val SUPPORTED_SAMPLE_RATES = setOf(SAMPLE_RATE_24K, SAMPLE_RATE_48K)
}

/** Манифест голосового пака `pack.json` (формат RuVoice). */
internal data class SileroPackSpec(
    val format: Int,
    val id: String,
    val title: String,
    val license: String,
    val source: String,
    val symbols: SileroSymbols,
    val speakers: Map<String, Int>,
    val bases: Map<String, String>,
    val types: Boolean,
    val lang: String,
    val defaultVoice: String?,
) {
    companion object {
        const val SUPPORTED_FORMAT = 2
        const val SUPPORTED_FORMAT_MAX = 3
        private val ID_PATTERN = Regex("[a-z0-9_]{1,40}")

        fun parse(json: String): SileroPackSpec {
            val o = JSONObject(json)
            val format = o.optInt("format")
            require(format in SUPPORTED_FORMAT..SUPPORTED_FORMAT_MAX) { "Пак неподдерживаемого формата: $format" }
            val id = o.getString("id")
            require(ID_PATTERN.matches(id)) { "Недопустимый id пака: $id" }
            val speakers = o.getJSONObject("speakers").let { j ->
                j.keys().asSequence().associateWith { j.getInt(it) }
            }
            require(speakers.isNotEmpty()) { "В паке нет голосов" }
            val bases = o.optJSONObject("bases")?.let { j ->
                j.keys().asSequence().associateWith { j.getString(it) }
            } ?: emptyMap()
            return SileroPackSpec(
                format = format,
                id = id,
                title = o.optString("title", id),
                license = o.optString("license", ""),
                source = o.optString("source", ""),
                symbols = SileroSymbols.fromJson(o),
                speakers = speakers,
                bases = bases,
                types = o.optBoolean("types", false),
                lang = o.optString("lang", "ru").lowercase(),
                defaultVoice = o.optString("default").takeIf { it in speakers },
            )
        }
    }
}

/**
 * Метаданные штатной модели из `silero_ru.json`: символы, голоса и базовые
 * настройки темпа. Огромные словари ударений (`exceptions`, `homodict`) в
 * этапе 1 не используются — их разбор появится вместе с препроцессором.
 */
internal data class SileroBuiltinSpec(
    val symbols: SileroSymbols,
    val speakers: Map<String, Int>,
    val bases: Map<String, String>,
    val types: Boolean,
) {
    companion object {
        fun parse(json: String): SileroBuiltinSpec {
            val o = JSONObject(json)
            val speakers = o.getJSONObject("speakers").let { j ->
                j.keys().asSequence().associateWith { j.getInt(it) }
            }
            require(speakers.isNotEmpty()) { "В silero_ru.json нет голосов" }
            val bases = o.optJSONObject("bases")?.let { j ->
                j.keys().asSequence().associateWith { j.getString(it) }
            } ?: emptyMap()
            return SileroBuiltinSpec(
                symbols = SileroSymbols.fromJson(o),
                speakers = speakers,
                bases = bases,
                types = o.optBoolean("types", false),
            )
        }
    }
}

/** Файлы пака Silero v5.5_ru и его происхождение. */
internal object SileroPackFiles {
    const val PACK_JSON = "pack.json"
    const val TTS_MEL = "tts_mel.ptl"
    const val BACKBONE = "backbone.pte"
    const val HEAD = "head.ptl"
    const val DEFAULT_VOICE = "aidar"

    val REQUIRED_FILES = listOf(PACK_JSON, TTS_MEL, BACKBONE, HEAD)

    const val URL = "https://github.com/kost-t-human/ruvoice-tts/releases/download/packs/ruvoice-pack-ru.zip"
    const val ARCHIVE_BYTES = 86_495_507L

    /** Человекочитаемый размер архива для сообщений о месте и прогрессе. */
    const val SIZE_LABEL = "86 МБ"

    const val ARCHIVE_SHA256 = "9b04263adc838d33050286cc3705bf0a4867605ed697e29b7db61531d2d82761"
    const val LICENSE = "CC BY-NC-SA 4.0"
}
