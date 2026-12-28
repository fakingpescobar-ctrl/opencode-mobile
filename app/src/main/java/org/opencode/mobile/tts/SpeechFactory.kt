package org.opencode.mobile.tts

import android.content.Context
import android.util.Log
import org.opencode.mobile.tts.silero.SileroAudio
import org.opencode.mobile.tts.silero.SileroPackSpec
import org.opencode.mobile.tts.silero.SileroPackStore
import org.opencode.mobile.tts.silero.SileroPacks
import org.opencode.mobile.tts.silero.SileroPhraseCache
import org.opencode.mobile.tts.silero.SileroSelfTest
import org.opencode.mobile.tts.silero.SileroStats
import org.opencode.mobile.tts.silero.SileroSynth

/**
 * Выбор движка синтеза по настройкам.
 *
 * Отдельно от [TtsNarrator], потому что это разовая задача «какой движок под
 * настройки юзера», а в TtsNarrator вокруг неё — фоновая загрузка, очередь и
 * дифф по префиксу. Смешанные в одном методе они читались как спагетти.
 */
internal object SpeechFactory {
    private const val TAG = "TTS"

    /** Кэш коротких фраз Silero; живёт между пересборками, ключ — пак/голос/темп. */
    private val sileroPhrases = SileroPhraseCache()

    /**
     * Движок, который реально поднялся, и разница с тем, что выбрал юзер.
     *
     * Раньше откат был предсказанием по наличию ключа и файлов модели. Это врало:
     * битая или недокачанная модель проходит `isReady` (длины файлов > 0), а
     * `SupertonicTts.loadOrNull` затем возвращает null. Настоящая причина отката
     * известна только тому, кто грузил движок, поэтому её и возвращает он.
     */
    data class Resolved(
        val synth: SpeechSynth?,
        /**
         * Движок, к которому сводится настройка. Может отличаться от выбранного:
         * облако без ключа уходит в локальный. При `synth == null` это движок,
         * который ЗАПУЩЕН БЫ БЫЛ, а не тот, кто говорит, — говорит тот, кто молчит.
         */
        val effective: TtsEngine,
        /** null — озвучка идёт выбранным движком. Иначе — что и почему подменили. */
        val reason: String?,
    )

    /**
     * Локальный движок: Supertonic.
     *
     * Если модель не скачана или не читается, synth = null — озвучка молчит.
     * Раньше здесь был тихий откат на системный Android TTS, и это стоило
     * пользователю доверия: чужой голос хрипел и пердил, а выглядел как
     * наш (14.10.2026). Молчание с внятной причиной в плашке честнее.
     *
     * Нужен и для выбора движка, и как страховка облака, поэтому вынесен в
     * отдельный метод: раньше логика жила внутри when и её нельзя было
     * переиспользовать второму месту.
     */
    fun local(
        context: Context,
        cfg: TtsConfig,
    ): Resolved {
        val engine = SupertonicTts.loadOrNull(cfg.modelDir(context))
        if (engine != null) {
            val synth = object : SpeechSynth {
                override val sampleRate: Int get() = engine.sampleRate

                /** Supertonic — единственный движок, который понимает U+0301. */
                override val understandsStress: Boolean get() = true

                override fun synthesize(
                    text: String,
                    sid: Int,
                    speed: Float,
                ) = engine.synthesize(text, sid, speed)
            }
            return Resolved(synth, TtsEngine.Sherpa, null)
        }
        // Причина формулируется по факту загрузки, а не по isReady: сюда попадает
        // и «модели нет», и «модель есть, но не читается».
        val cause = if (cfg.modelInstalled(context)) "не читается" else "не скачана"
        return Resolved(
            null,
            TtsEngine.Sherpa,
            "Supertonic $cause — озвучка молчит, скачай модель в Настройки -> Диагностика",
        )
    }

    /** Движок по настройкам; synth = null означает озвучку выключена ([TtsEngine.Off]). */
    fun build(
        context: Context,
        cfg: TtsConfig,
    ): Resolved =
        when (cfg.engine) {
            TtsEngine.Off -> Resolved(null, TtsEngine.Off, null)
            TtsEngine.Sherpa -> local(context, cfg)
            TtsEngine.Silero -> silero(context, cfg)
            TtsEngine.Qwen3G4 -> qwen(context, cfg)
            TtsEngine.ElevenLabs -> cloud(context, cfg)
        }

    /**
     * Локальный Silero v5.5_ru (пак RuVoice): препроцессор ударений/чисел и своя
     * тройка моделей. Без скачанного пака — честная причина, как у остальных.
     */
    private fun silero(
        context: Context,
        cfg: TtsConfig,
    ): Resolved {
        val pack = SileroPacks.byId(cfg.sileroPack)
        val ready = SileroPackStore.isReady(context, pack)
        val engine = if (ready) runCatching { SileroSelfTest.engine(context, pack.id) }.getOrNull() else null
        val synth = engine?.let { buildSileroSynth(it, validVoice(cfg.sileroVoice, it.spec)) }
        return when {
            !ready ->
                Resolved(
                    null,
                    TtsEngine.Silero,
                    "Silero: пак голосов не скачан — запусти самотест в карточке Silero",
                )

            synth == null -> Resolved(null, TtsEngine.Silero, "Silero: модели не загрузились")
            else -> Resolved(synth, TtsEngine.Silero, null)
        }
    }

    /** Голос должен быть из пака: чужое имя после смены набора не валит синтез. */
    private fun validVoice(
        voice: String,
        spec: SileroPackSpec,
    ): String =
        if (voice in spec.speakers) {
            voice
        } else {
            spec.defaultVoice ?: spec.speakers.keys.firstOrNull() ?: voice
        }

    private fun buildSileroSynth(
        engine: SileroSynth,
        voice: String,
    ): SpeechSynth {
        val pack = engine.spec.id
        return object : SpeechSynth {
            override val sampleRate: Int get() = SileroAudio.DEFAULT_SAMPLE_RATE

            /** Темп задаётся rates и длительностями пауз в tts_mel, без сдвига высоты голоса. */
            override fun synthesize(
                text: String,
                sid: Int,
                speed: Float,
            ): TtsAudio? =
                runCatching {
                    val key = if (SileroPhraseCache.eligible(text)) SileroPhraseCache.key(text, voice, speed, pack) else null
                    if (key != null) {
                        sileroPhrases.get(key)?.let { return@runCatching TtsAudio(it.samples, it.sampleRate) }
                    }
                    val result = engine.synthesize(text, voice, speed)
                    SileroStats.record(System.currentTimeMillis(), voice, result)
                    if (key != null) sileroPhrases.put(key, result.samples, result.sampleRate)
                    TtsAudio(result.samples, result.sampleRate)
                }.getOrNull()
        }
    }

    /**
     * Локальный Qwen3-TTS G4: поднимает резидентный `tts-server`.
     *
     * Скачанный пакет проверяется по точным размерам файлов ([Qwen3G4Models.isReady]),
     * а не по «файл существует»: недокачанный `.gguf` иначе падал бы внутри
     * сервера невнятной ошибкой. Причина отказа сервера берётся из
     * [Qwen3G4Tts.lastError], а не придумывается здесь.
     */
    private fun qwen(
        context: Context,
        cfg: TtsConfig,
    ): Resolved {
        val dir = cfg.modelDir(context)
        if (!Qwen3G4Models.isReady(dir)) {
            return Resolved(
                null,
                TtsEngine.Qwen3G4,
                "Qwen3-TTS G4 не скачана — скачай модель в Настройки -> Диагностика",
            )
        }
        val client = Qwen3G4Tts.start(context, dir)
        if (client == null) {
            return Resolved(
                null,
                TtsEngine.Qwen3G4,
                Qwen3G4Tts.lastError ?: "Qwen3-TTS G4: tts-server не поднялся",
            )
        }
        return Resolved(client, TtsEngine.Qwen3G4, null)
    }

    private fun cloud(
        context: Context,
        cfg: TtsConfig,
    ): Resolved {
        // Ключ проверяем именно load(), а не hasKey: hasKey смотрит только наличие
        // блоба в prefs и врёт, когда блоб есть, а расшифровать его нечем
        // (потерянный AndroidKeyStore после сброса экрана блокировки).
        val key = ElevenLabsSecret.load(context)
        if (key == null) {
            // Ключ не введён — это ошибка настройки, а не повод оставить юзера без
            // озвучки: уходим на локальный движок и говорим об этом и в лог, и в UI.
            val local = local(context, cfg)
            val reason = "API-ключ ElevenLabs не задан или не читается — " +
                if (local.synth != null) {
                    "читает локальный движок Supertonic"
                } else {
                    "озвучка молчит, введи ключ в Настройках"
                }
            Log.w(TAG, "откат движка: $reason")
            return Resolved(local.synth, local.effective, reason)
        }
        val cloud = ElevenLabsTts(
            context = context,
            apiKey = key,
            voiceId = cfg.elevenVoice,
            modelId = cfg.elevenModel,
            // Фабрика, а не готовый движок: облако поднимает локальный только если
            // сеть реально не ответила. Заранее поднимать Supertonic нельзя — это
            // 139 МБ и ~2 с старта ради неиспользуемой страховки.
            fallbackFactory = { local(context, cfg).synth },
        )
        // reason = null: облако поднялось. Откат на локальный при сетевой ошибке
        // случается позже, во время синтеза, и про него ElevenLabsTts пишет в лог
        // сам (markNetworkDown) - на момент сборки движка этого ещё не известно,
        // и врать в UI было бы хуже молчания.
        return Resolved(cloud, TtsEngine.ElevenLabs, null)
    }
}
