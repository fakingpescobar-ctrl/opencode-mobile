package org.opencode.mobile.tts

import android.content.Context
import android.util.Log
import org.opencode.mobile.tts.silero.SileroPackFiles
import org.opencode.mobile.tts.silero.SileroPacks
import org.opencode.mobile.tts.silero.SileroPackStore
import java.io.File

/** Движок синтеза речи. */
enum class TtsEngine(
    val prefValue: String,
    val label: String,
) {
    Off("off", "Выключено"),
    Sherpa("sherpa", "Supertonic (offline)"),

    /** Локальный Silero v5.5_ru (пак RuVoice): препроцессор ударений/чисел и своя тройка моделей. */
    Silero("silero", "Silero v5.5 (offline)"),

    /** Локальный Qwen3-TTS G4 (codec8) через резидентный tts-server. */
    Qwen3G4("qwen3-g4", "Qwen3-TTS G4 (локально)"),

    /**
     * Облако. Требует API-ключа (ElevenLabsSecret) и работает только при
     * доступном api.elevenlabs.io — из РФ хост закрыт, нужен VPN.
     */
    ElevenLabs("elevenlabs", "ElevenLabs (облако)"),
    ;

    /** Движок ходит в сеть — локальная модель ему не нужна. */
    val isCloud: Boolean get() = this == ElevenLabs

    /** Локальный движок, которому нужен скачанный пакет файлов. */
    val isLocalModel: Boolean get() = this == Sherpa || this == Qwen3G4 || this == Silero

    companion object {
        /**
         * Системный Android раньше был отдельным движком и стоял в prefs у
         * обновлённых пользователей. Его выпилили 14.10.2026 — он хрипел и
         * пердил, — поэтому старое значение переезжает на Supertonic, а не в
         * Off: иначе выпиливание тихо выключило бы озвучку у того, кто её
         * включал.
         */
        private const val RETIRED_SYSTEM = "system"

        /** Старое значение движка, которого больше нет в enum. */
        fun isRetired(value: String?): Boolean = value == RETIRED_SYSTEM

        fun fromPref(value: String?): TtsEngine =
            when (value) {
                null -> Off
                RETIRED_SYSTEM -> Sherpa
                else -> entries.firstOrNull { it.prefValue == value } ?: Off
            }
    }
}

/**
 * Настройки озвучки. Читаются из prefs "chat_overlay" рядом с stt_engine/stt_model,
 * потому что тот же prefs использует ChatOverlay.
 */
data class TtsConfig(
    val engine: TtsEngine,
    val model: String,
    val sid: Int,
    val speechRate: Float,
    /** Писать сырой PCM в файл для проверки озвучки без ушей. */
    val dumpPcm: Boolean = false,
    /** Voice ID облака ElevenLabs (не путать с локальным sid Supertonic). */
    val elevenVoice: String = DEFAULT_ELEVEN_VOICE,
    /** Model ID облака. */
    val elevenModel: String = DEFAULT_ELEVEN_MODEL,
    /** Модель Qwen3-TTS: локальный пакет G4. */
    val qwenModel: String = DEFAULT_QWEN_MODEL,
    /** Голос локального Silero v5.5 (имя из speakers пака). */
    val sileroVoice: String = DEFAULT_SILERO_VOICE,
    /** Набор голосов Silero: id из [SileroPacks.ALL] (штатный `ru` / `cis_ru`). */
    val sileroPack: String = DEFAULT_SILERO_PACK,
) {
    val isEnabled: Boolean get() = engine != TtsEngine.Off

    /** Нужен ли облаку ключ: без него движок сразу уйдёт в локальный откат. */
    val needsCloudKey: Boolean get() = engine.isCloud

    /** Каталог выбранной локальной модели текущего движка. */
    fun modelDir(context: Context): File =
        when (engine) {
            TtsEngine.Qwen3G4 -> Qwen3G4Models.dir(context, qwenModel)
            TtsEngine.Silero -> SileroPackStore.packDir(context, SileroPacks.byId(sileroPack))
            else -> TtsModels.dir(context, model)
        }

    /** Модель текущего локального движка скачана и готова к синтезу. */
    fun modelInstalled(context: Context): Boolean =
        when (engine) {
            TtsEngine.Qwen3G4 -> Qwen3G4Models.isReady(modelDir(context))
            TtsEngine.Sherpa -> TtsModels.isReady(modelDir(context))
            TtsEngine.Silero -> SileroPackStore.isReady(context, SileroPacks.byId(sileroPack))
            else -> true
        }

    companion object {
        const val PREFS = "chat_overlay"
        const val KEY_ENGINE = "tts_engine"
        const val KEY_MODEL = "tts_model"
        const val KEY_SID = "tts_sid"
        const val KEY_RATE = "tts_speech_rate"
        const val KEY_ELEVEN_VOICE = "tts_eleven_voice"
        const val KEY_ELEVEN_MODEL = "tts_eleven_model"
        const val KEY_QWEN_MODEL = "tts_qwen_model"
        const val KEY_SILERO_VOICE = "tts_silero_voice"
        const val KEY_SILERO_PACK = "tts_silero_pack"

        /** Отладочный ключ: дамп PCM в filesDir/tts-dump.pcm для проверки озвучки. */
        const val KEY_DUMP = "tts_dump_pcm"

        const val DEFAULT_MODEL = "supertonic-3-tts-int8"
        const val DEFAULT_QWEN_MODEL = Qwen3G4Models.DEFAULT_MODEL
        const val DEFAULT_SILERO_VOICE = SileroPackFiles.DEFAULT_VOICE
        /** Не `const`: берётся из дескриптора паков. */
        val DEFAULT_SILERO_PACK = SileroPacks.DEFAULT.id

        /**
         * Голос и модель облака по умолчанию — те, что проверены живым запросом
         * 05.10.2026 (HTTP 200, валидный PCM). Оба меняются из UI.
         */
        const val DEFAULT_ELEVEN_VOICE = "N2lVS1w4EtoT3dr4eOWO"
        const val DEFAULT_ELEVEN_MODEL = "eleven_flash_v2_5"

        /** sid=0 выбрал юзер прослушиванием 03.10.2026, см. bench/2026-10-03-supertonic3-bench-sm8850.md */
        const val DEFAULT_SID = 0

        /** Границы ползунка скорости речи в UI. */
        const val MIN_SPEECH_RATE = 0.5f
        const val MAX_SPEECH_RATE = 2.0f

        /** 2 потока: замер даёт RTF 0.32 против 0.58 на 4 и 0.47–0.61 на 8. */
        const val NUM_THREADS = 2

        /**
         * Модель отдаёт 10 голосов (`numSpeakers=10` в логе загрузки), мы слушали
         * только первые пять. Держим потолок по факту, а не по тому, что успели
         * отслушать, чтобы UI не врал про количество голосов.
         */
        const val MAX_SID = 9

        fun read(context: Context): TtsConfig {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val stored = prefs.getString(KEY_ENGINE, TtsEngine.Off.prefValue)
            val engine = TtsEngine.fromPref(stored)
            if (TtsEngine.isRetired(stored)) {
                // Само-лечение: переписываем pref сразу, иначе «system» навсегда
                // остался бы в настройках, а UI продолжал бы показывать строку
                // выбора движка, которой больше нет.
                prefs.edit().putString(KEY_ENGINE, engine.prefValue).apply()
                Log.i("TTS", "engine system is gone, using ${engine.prefValue}")
            }
            return TtsConfig(
                engine = engine,
                model = prefs.getString(KEY_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL,
                sid = prefs.getInt(KEY_SID, DEFAULT_SID).coerceIn(0, MAX_SID),
                speechRate = prefs
                    .getFloat(KEY_RATE, 1.0f)
                    .coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE),
                dumpPcm = prefs.getBoolean(KEY_DUMP, false),
                elevenVoice = prefs
                    .getString(KEY_ELEVEN_VOICE, DEFAULT_ELEVEN_VOICE)
                    ?.takeIf { it.isNotBlank() } ?: DEFAULT_ELEVEN_VOICE,
                elevenModel = prefs
                    .getString(KEY_ELEVEN_MODEL, DEFAULT_ELEVEN_MODEL)
                    ?.takeIf { it.isNotBlank() } ?: DEFAULT_ELEVEN_MODEL,
                qwenModel = prefs.getString(KEY_QWEN_MODEL, DEFAULT_QWEN_MODEL) ?: DEFAULT_QWEN_MODEL,
                sileroVoice = prefs
                    .getString(KEY_SILERO_VOICE, DEFAULT_SILERO_VOICE)
                    ?.takeIf { it.isNotBlank() } ?: DEFAULT_SILERO_VOICE,
                sileroPack = SileroPacks.byId(prefs.getString(KEY_SILERO_PACK, null)).id,
            )
        }

        fun save(
            context: Context,
            config: TtsConfig,
        ) {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ENGINE, config.engine.prefValue)
                .putString(KEY_MODEL, config.model)
                .putInt(KEY_SID, config.sid)
                .putFloat(KEY_RATE, config.speechRate)
                .putBoolean(KEY_DUMP, config.dumpPcm)
                .putString(KEY_ELEVEN_VOICE, config.elevenVoice)
                .putString(KEY_ELEVEN_MODEL, config.elevenModel)
                .putString(KEY_QWEN_MODEL, config.qwenModel)
                .putString(KEY_SILERO_VOICE, config.sileroVoice)
                .putString(KEY_SILERO_PACK, config.sileroPack)
                .apply()
            Log.d(
                "TTS",
                "saved engine=${config.engine.prefValue} model=${config.model} " +
                    "sid=${config.sid} qwen=${config.qwenModel} silero=${config.sileroVoice} " +
                    "pack=${config.sileroPack} rate=${config.speechRate}",
            )
        }
    }
}

/** Каталоги моделей TTS: filesDir/models/tts/<каталог>/. В APK модели не кладутся. */
object TtsModels {
    const val SUPERTONIC = "supertonic-3-tts-int8"

    private const val BYTES_PER_KB = 1024

    /** Файлы, без которых движок не запустится. */
    val SUPERTONIC_FILES = listOf(
        "duration_predictor.int8.onnx",
        "text_encoder.int8.onnx",
        "vector_estimator.int8.onnx",
        "vocoder.int8.onnx",
        "tts.json",
        "unicode_indexer.bin",
        "voice.bin",
    )

    fun root(context: Context): File {
        val dir = File(context.filesDir, "models/tts")
        dir.mkdirs()
        return dir
    }

    fun dir(
        context: Context,
        model: String,
    ): File = File(root(context), model)

    /** Готова ли модель к работе. */
    fun isReady(dir: File): Boolean = SUPERTONIC_FILES.all { File(dir, it).length() > 0 }

    /** Занято моделями на диске, для диагностики. */
    fun usedBytes(context: Context): Long = root(context).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun logState(context: Context) {
        val dir = dir(context, SUPERTONIC)
        val mb = usedBytes(context) / BYTES_PER_KB / BYTES_PER_KB
        Log.i("TTS", "models=${dir.absolutePath} ready=${isReady(dir)} used=${mb}MB")
    }
}
