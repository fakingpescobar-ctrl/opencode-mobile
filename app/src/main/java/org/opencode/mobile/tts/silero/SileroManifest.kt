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
    /**
     * Символы, допустимые во входе модели: все из `symbol_to_id`, кроме
     * служебных `sos`, `eos` и `_`. Строку `symbols` не режем по позиции: у пака
     * `cis_ru` она начинается не с `_~|`, а сразу с `|`, и слепой
     * `substring(3)` терял бы `!` и `'` (восклицания и апострофы пропадали бы
     * из текста). Для пака `ru` результат совпадает со старым байт в байт.
     */
    val allowed: String =
        symbolToId.entries
            .filter { (c, _) -> c != sos && c != eos && c != '_' }
            .sortedBy { it.value }
            .joinToString("") { it.key.toString() }

    /** `sos + текст + eos`; символы вне таблицы пропускаются. */
    fun sequence(text: String): LongArray {
        val ids = ArrayList<Long>(text.length + IDS_OVERHEAD)
        ids += symbolToId.getValue(sos).toLong()
        for (c in text) symbolToId[c]?.let { ids += it.toLong() }
        ids += symbolToId.getValue(eos).toLong()
        return ids.toLongArray()
    }

    companion object {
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

/** Файлы пака Silero (одинаковы у всех паков RuVoice) и голос по умолчанию. */
internal object SileroPackFiles {
    const val PACK_JSON = "pack.json"
    const val TTS_MEL = "tts_mel.ptl"
    const val BACKBONE = "backbone.pte"
    const val HEAD = "head.ptl"
    const val DEFAULT_VOICE = "aidar"

    val REQUIRED_FILES = listOf(PACK_JSON, TTS_MEL, BACKBONE, HEAD)
}

/**
 * Описание голосового пака Silero: откуда качается и куда ставится. У каждого
 * пака своя папка в `filesDir/models/tts/`, поэтому переключение набора не
 * перекачивает уже установленный. Состав архива общий ([SileroPackFiles]).
 */
internal data class SileroPackDef(
    val id: String,
    val dirName: String,
    val archiveName: String,
    val url: String,
    val archiveBytes: Long,
    val archiveSha256: String,
    /** Человекочитаемый размер архива для сообщений о месте и прогрессе. */
    val sizeLabel: String,
    val license: String,
)

/** Доступные наборы: только русские голоса (решение оператора 26.12.2026). */
internal object SileroPacks {
    /** Штатный пак RuVoice `v5_5_ru`: 5 голосов, просодия и типы предложений. */
    val RU = SileroPackDef(
        id = "ru",
        dirName = "silero-v5_5-ru",
        archiveName = "ruvoice-pack-ru.zip",
        url = "https://github.com/kost-t-human/ruvoice-tts/releases/download/packs/ruvoice-pack-ru.zip",
        archiveBytes = 86_495_507L,
        archiveSha256 = "9b04263adc838d33050286cc3705bf0a4867605ed697e29b7db61531d2d82761",
        sizeLabel = "86 МБ",
        license = "CC BY-NC-SA 4.0",
    )

    /** Второй русский набор `v5_cis_base_nostress`: 29 голосов, MIT, `types:false`. */
    val CIS_RU = SileroPackDef(
        id = "cis_ru",
        dirName = "silero-v5_cis-nostress",
        archiveName = "ruvoice-pack-cis_ru.zip",
        url = "https://github.com/kost-t-human/ruvoice-tts/releases/download/packs/ruvoice-pack-cis_ru.zip",
        archiveBytes = 85_285_099L,
        archiveSha256 = "07d9b4d999852892102cf56ab7b94a6b0ceff204f5fde12c13ed980e4ec2141f",
        sizeLabel = "86 МБ",
        license = "MIT",
    )

    val ALL = listOf(RU, CIS_RU)

    val DEFAULT = RU

    /** Пак по id из prefs; неизвестный id — штатный, чтобы озвучка не молчала. */
    fun byId(id: String?): SileroPackDef = ALL.firstOrNull { it.id == id } ?: DEFAULT
}
