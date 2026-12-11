package org.opencode.mobile.tts

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Самопроверка озвучки без ушей, без панели и без слуха человека.
 *
 * Зачем: «я не слышу озвучки» — это утверждение о динамике, а причина может быть
 * в трёх разных местах: движок не поднялся, фильтр выбросил все фразы, или звук
 * ушёл в никуда (громкость, маршрут, фокус). Отличить их по экрану нельзя:
 * причина отказа движка видна только в плашке панели, а туда агенту не попасть
 * (тап недоступен, `logcat` приложению закрыт).
 *
 * Поэтому проверка делает ровно то, что делает озвучка, но с известным входом:
 * берёт тот же движок из [SpeechFactory], синтезирует заданную фразу, считает
 * длительность и пик, пишет WAV в filesDir и, если попросили, отправляет звук в
 * тот же [AudioTrackPlayer], что играет обычную речь.
 *
 * Три исхода различимы по числам, а не по обещаниям:
 * - `ok = false` + `reason` — движок не поднялся или вернул тишину;
 * - `ok = true, played = false` — синтез есть, звук не отправляли (`play=false`);
 * - `ok = true, played = true` — звук записан в трек; слышит ли его человек,
 *   по-прежнему доказывает только ухо, но отсутствие звука теперь не списать на
 *   «движок молчит».
 */
object TtsSelfTest {
    /** Фраза по умолчанию: короткая, с числами и без разметки — как обычный ответ. */
    const val DEFAULT_TEXT = "Проверка озвучки. Раз, два, три."

    /**
     * Фраза-эталон для проверки текстового пути. В ней есть всё, что раньше
     * уходило в синтез кашей: `№`, `₽`, латиница, число и висячий предлог.
     * Проверяется не текст пользователя, а эталон — иначе самопроверка с
     * произвольной фразой объявляла бы дефектом её содержимое.
     */
    internal const val CONTENT_PROBE =
        "Дом № 5, цена 100 ₽. Файл WAV в README, CI зелёный. Отчёт лежит в ."

    /** Что проверка обязана услышать в подготовленном эталоне. */
    private val REQUIRED_SPEECH = listOf("номер", "рублей", "вейв", "ридми", "си ай", "лежит.")

    /** Символы, которых в словаре голоса нет: им нечего делать в готовом тексте. */
    private const val FORBIDDEN_SPEECH = "№₽#_|[]@\\—–…"

    /** Ниже этого пика сигнал считаем тишиной: -60 dBFS. */
    private const val SILENCE_PEAK = 0.001

    private const val PCM16_MAX = 32767f
    private const val WAV_HEADER_BYTES = 44
    private const val WAV_FMT_CHUNK = 16
    private const val WAV_PCM = 1
    private const val WAV_CHANNELS = 1
    private const val WAV_BITS = 16
    private const val BYTES_PER_SAMPLE = 2
    private const val RIFF_OVERHEAD = 36

    /** Итог одной проверки: всё, что нужно, чтобы не гадать. */
    @Suppress("LongParameterList")
    data class Result(
        val ok: Boolean,
        val reason: String?,
        val engine: String,
        val effective: String,
        val samples: Int,
        val sampleRate: Int,
        val durationSec: Double,
        val peak: Double,
        val file: String?,
        val played: Boolean,
        val synthText: String = "",
        val debug: String = "",
        val textProblems: List<String> = emptyList(),
    )

    /**
     * Плеер проверки живёт между вызовами: [AudioTrackPlayer] один на сеанс, и
     * второй экземпляр на том же потоке — это два трека, дерущихся за устройство.
     */
    @Volatile
    private var player: AudioTrackPlayer? = null

    @Volatile
    private var playerRate = 0

    @Suppress("ReturnCount")
    fun run(
        context: Context,
        text: String = DEFAULT_TEXT,
        play: Boolean = false,
    ): Result {
        val cfg = TtsConfig.read(context)
        val resolved = SpeechFactory.build(context, cfg)
        val synth = resolved.synth
        if (synth == null) {
            return failure(cfg, resolved, resolved.reason ?: "движок не поднялся")
        }
        // Гоняем тот же путь, что и живая озвучка: иначе самопроверка проверяла
        // бы не то, что слышит человек (RUAccent включается в TtsSpeaker только
        // для движков, которые понимают ударения).
        val preparedText = prepareForSynth(text)
        if (preparedText.isBlank()) {
            return failure(cfg, resolved, "фильтр и санитайзер не оставили ни слова")
        }
        // Страж содержимого: «звук есть» ещё не значит «слова те же». Эталон
        // прогоняется тем же конвейером, и если санитайзер перестал переводить
        // «WAV» в «вейв» или «№» — в «номер», проверка падает с причиной, а не
        // молчит зелёным.
        val textProblems = speechTextProblems(prepareForSynth(CONTENT_PROBE))
        val forSynth = prepareAccents(synth, context, preparedText)
        if (forSynth.isBlank()) {
            return failure(cfg, resolved, "подготовка текста вернула пустоту")
        }
        val audio = synth.synthesize(forSynth, cfg.sid, cfg.speechRate)
        if (audio == null) {
            return failure(cfg, resolved, "синтез вернул null")
        }
        val peak = peakOf(audio)
        val file = File(context.filesDir, "tts-test.wav")
        val saved = runCatching { writeWav(file, audio) }.getOrNull()
        val audible = !audio.isEmpty && peak > SILENCE_PEAK
        val played = play && audible && playAudio(audio)
        val ok = audible && textProblems.isEmpty()
        return Result(
            ok = ok,
            reason =
                when {
                    textProblems.isNotEmpty() -> "текст до синтеза искажён: " + textProblems.joinToString(", ")
                    !audible -> "синтез вернул тишину"
                    else -> null
                },
            engine = cfg.engine.prefValue,
            effective = resolved.effective.prefValue,
            samples = audio.samples.size,
            sampleRate = audio.sampleRate,
            durationSec = audio.durationSec.toDouble(),
            peak = peak,
            file = if (saved != null) file.path else null,
            played = played,
            synthText = forSynth,
            debug = RuAccentPreprocessor.debugState() + " | " + RuAccentPreprocessor.omographDebug() +
                " | selfcheck=" + RuAccentPreprocessor.omographSelfCheck(),
            textProblems = textProblems,
        )
    }

    /**
     * Ударения — только движку, который понимает U+0301. Qwen3-TTS читает
     * знак отдельным звуком, поэтому ему текст уходит без него.
     */
    private fun prepareAccents(
        synth: SpeechSynth,
        context: Context,
        text: String,
    ): String =
        if (synth.understandsStress) {
            runCatching {
                RuAccentPreprocessor.reloadIfNeeded(context.applicationContext)
                RuAccentPreprocessor.process(text)
            }.getOrDefault(text)
        } else {
            withoutStressMarks(text)
        }

    /**
     * Тот самый путь, который проходит живой ответ до синтеза: чанкер режет
     * текст и выбрасывает код/таблицы, фильтр убирает разметку, санитайзер
     * переводит латиницу и символы словаря, [RuNumbers] — числа. RUAccent сюда
     * не входит: он ставит ударения значками, и проверка подстрок на нём врёт.
     */
    internal fun prepareForSynth(text: String): String {
        val chunks = SentenceChunker().let { it.push(text) + it.flush() }
        val spoken =
            chunks
                .mapNotNull(SpeechFilter::speechableText)
                .map(SpeechSanitizer::sanitize)
                .filter { it.isNotEmpty() }
        return spoken.map { RuNumbers.convert(it) }.joinToString(" ")
    }

    /**
     * Что не так с готовым текстом. Пустой список — можно синтезировать.
     *
     * Проверки содержательные, а не «строка непустая»: прежний self-test был
     * зелёным даже если «WAV» читался «вав», а «№» — мусором, потому что смотрел
     * только на длину и пик файла. Здесь ловится именно порча текста.
     */
    internal fun speechTextProblems(prepared: String): List<String> {
        val problems = ArrayList<String>()
        for (word in REQUIRED_SPEECH) {
            if (!prepared.contains(word)) problems += "нет «$word»"
        }
        val stale = FORBIDDEN_SPEECH.toList().filter { it in prepared }.distinct()
        if (stale.isNotEmpty()) problems += "остались символы " + stale.joinToString(" ")
        if (prepared.any { it in 'A'..'Z' || it in 'a'..'z' }) problems += "осталась латиница"
        if (prepared.any { it.isDigit() }) problems += "остались цифры"
        return problems
    }

    private fun failure(
        cfg: TtsConfig,
        resolved: SpeechFactory.Resolved,
        reason: String,
    ): Result =
        Result(
            ok = false,
            reason = reason,
            engine = cfg.engine.prefValue,
            effective = resolved.effective.prefValue,
            samples = 0,
            sampleRate = 0,
            durationSec = 0.0,
            peak = 0.0,
            file = null,
            played = false,
        )

    private fun peakOf(audio: TtsAudio): Double = audio.samples.fold(0.0) { acc, value -> maxOf(acc, abs(value).toDouble()) }

    private fun playAudio(audio: TtsAudio): Boolean {
        val current =
            player?.takeIf { playerRate == audio.sampleRate }
                ?: AudioTrackPlayer(audio.sampleRate).also {
                    player = it
                    playerRate = audio.sampleRate
                }
        return current.play(audio)
    }

    /** WAV 16 бит: файл можно отдать человеку и разобрать без приложения. */
    private fun writeWav(
        file: File,
        audio: TtsAudio,
    ) {
        val dataBytes = audio.samples.size * BYTES_PER_SAMPLE
        val header =
            ByteBuffer
                .allocate(WAV_HEADER_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray())
                .putInt(RIFF_OVERHEAD + dataBytes)
                .put("WAVE".toByteArray())
                .put("fmt ".toByteArray())
                .putInt(WAV_FMT_CHUNK)
                .putShort(WAV_PCM.toShort())
                .putShort(WAV_CHANNELS.toShort())
                .putInt(audio.sampleRate)
                .putInt(audio.sampleRate * BYTES_PER_SAMPLE)
                .putShort(BYTES_PER_SAMPLE.toShort())
                .putShort(WAV_BITS.toShort())
                .put("data".toByteArray())
                .putInt(dataBytes)
        val pcm = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in audio.samples) {
            pcm.putShort((sample.coerceIn(-1f, 1f) * PCM16_MAX).toInt().toShort())
        }
        file.outputStream().use { out ->
            out.write(header.array())
            out.write(pcm.array())
        }
    }
}
