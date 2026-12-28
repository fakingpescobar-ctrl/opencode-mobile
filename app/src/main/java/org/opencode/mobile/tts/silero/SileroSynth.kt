package org.opencode.mobile.tts.silero

import org.opencode.mobile.tts.TtsConfig
import org.opencode.mobile.tts.silero.text.Ssml
import org.pytorch.IValue
import org.pytorch.Tensor
import org.pytorch.executorch.EValue
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import org.pytorch.executorch.Tensor as ExecuTorchTensor

/**
 * Синтез тройкой Silero v5.5_ru из пака RuVoice (этап 1, R&D).
 *
 * Путь: текст → (опционально [SileroTextRuntime]: нормализация, ударения,
 * омографы) → `Symbols.sequence` → `tts_mel.ptl` (мел + длительности) →
 * `backbone.pte` (ConvNeXt вокодера, ExecuTorch/XNNPACK) → `head.ptl`
 * (iSTFT-голова) → PCM. Без препроцессора текст идёт как есть (этап 1).
 *
 * Бэкбон считается одним окном на весь мел: фразы теста короткие, запас
 * рабочей памяти XNNPACK рассчитан на ~6000 кадров.
 */
internal class SileroSynth(
    private val runtime: SileroRuntime,
    /** Манифест пака, под которым собран синтез: для валидации голоса снаружи. */
    internal val spec: SileroPackSpec,
    private val sampleRate: Int = SileroAudio.DEFAULT_SAMPLE_RATE,
    private val preprocessor: SileroTextRuntime? = null,
) {
    class Result(
        val samples: FloatArray,
        val sampleRate: Int,
        val ms: Long,
        val modelText: String = "",
    ) {
        val durationSec: Double get() = samples.size.toDouble() / sampleRate

        /** Real-time factor: время синтеза / длительность аудио. */
        val rtf: Double get() = ms / MILLIS_IN_SEC / durationSec
    }

    fun synthesize(
        text: String,
        voice: String = SileroPackFiles.DEFAULT_VOICE,
        speed: Float = 1f,
    ): Result {
        val speakerId = spec.speakers[voice]
            ?: error("Голоса '$voice' нет в паке: ${spec.speakers.keys.joinToString()}")
        return if (Ssml.isSsml(text)) {
            synthesizeSsml(text, voice, speakerId, speed)
        } else {
            render(text, voice, speakerId, speed)
        }
    }

    /**
     * SSML (`<speak>…`): `Ssml.parse` режет вход на сегменты и кладёт в текст
     * маркеры `{prosody:R:P}`/`*…*`; каждый сегмент синтезируется обычным путём,
     * после него добавляется тишина на `<break time/strength>` и паузу абзаца
     * (300 мс, как paragraphPauseMs RuVoice).
     */
    private fun synthesizeSsml(
        text: String,
        voice: String,
        speakerId: Int,
        speed: Float,
    ): Result {
        val parts = ArrayList<FloatArray>()
        val texts = ArrayList<String>()
        var total = 0
        var ms = 0L
        for (segment in Ssml.parse(text)) {
            if (segment.text.isNotBlank()) {
                val part = render(segment.text, voice, speakerId, speed)
                parts += part.samples
                total += part.samples.size
                ms += part.ms
                if (part.modelText.isNotEmpty()) texts += part.modelText
            }
            val pauseMs = segment.breakMs + if (segment.paragraph) PARAGRAPH_PAUSE_MS else 0
            val silence = silenceSamples(pauseMs)
            if (silence > 0) {
                parts += FloatArray(silence)
                total += silence
            }
        }
        val samples = FloatArray(total)
        var offset = 0
        for (part in parts) {
            part.copyInto(samples, offset)
            offset += part.size
        }
        return Result(samples, sampleRate, ms, texts.joinToString(" "))
    }

    /** Один кусок текста: препроцессор → tts_mel → вокодер → голова. */
    private fun render(
        text: String,
        voice: String,
        speakerId: Int,
        speed: Float,
    ): Result {
        val prepared = preprocessor?.prepare(text, voice, spec)
        val modelText = prepared?.text ?: text
        val seq = spec.symbols.sequence(modelText)
        val started = System.nanoTime()
        val melT = runMel(seq, speakerId, prepared, speed).toTuple()[0].toTensor()
        val bands = melT.shape()[1].toInt()
        val frames = melT.shape()[2].toInt()
        val hidden = runBackbone(melT.dataAsFloatArray, bands, frames)
        val audio = runHead(hidden, frames)
        val ms = (System.nanoTime() - started) / NANOS_PER_MS
        return Result(audio, sampleRate, ms, modelText)
    }

    private fun silenceSamples(ms: Int): Int = if (ms <= 0) 0 else (ms.toDouble() * sampleRate / MILLIS_IN_SEC).roundToInt()

    /**
     * 11 аргументов как у v5_ru; 12-й (type_ids) и 13-й (focus_mask) есть только у
     * паков с `types`. rates/pitches — коэффициенты темпа и высоты по символам,
     * symbDurs — явные длительности символов в кадрах (паузы знаков и `{pause:N}`),
     * focus — логическое ударение по символам (`*слово*`). Без препроцессора —
     * нейтральные значения, как в этапе 1. Глобальный [speed] умножает rates и
     * пропорционально укорачивает явные паузы: темп меняется без сдвига высоты.
     */
    private fun runMel(
        seq: LongArray,
        speakerId: Int,
        prepared: SileroTextRuntime.Prepared?,
        speed: Float,
    ): IValue {
        val tempo = speed.coerceIn(TtsConfig.MIN_SPEECH_RATE, TtsConfig.MAX_SPEECH_RATE)
        val n = seq.size.toLong()
        val sourceRates = prepared?.rates
        val rates = FloatArray(seq.size) { i ->
            (sourceRates?.get(i) ?: NEUTRAL_RATE) * tempo
        }
        val pitches = prepared?.pitches ?: FloatArray(seq.size) { NEUTRAL_PITCH }
        val seqArg = IValue.from(Tensor.fromBlob(seq, longArrayOf(1, n)))
        val speakerArg = IValue.from(Tensor.fromBlob(longArrayOf(speakerId.toLong()), longArrayOf(1)))
        val sampleRateArg = IValue.from(sampleRate.toLong())
        val durationsArg = scaledDurations(prepared, tempo)
        val ratesArg = IValue.from(Tensor.fromBlob(rates, longArrayOf(1, n)))
        val pitchesArg = IValue.from(Tensor.fromBlob(pitches, longArrayOf(1, n)))
        val pitchAdjustArg = IValue.optionalNull()
        val focusArg = IValue.optionalNull()
        val deviceArg = IValue.from(DEVICE_CPU)
        val speakerWildcardArg = IValue.from(SPEAKER_WILDCARD)
        val flagsArg = IValue.from(false)
        return if (spec.types) {
            val typeIds = prepared?.typeIds ?: LongArray(seq.size)
            val focusMask = prepared?.focus ?: LongArray(seq.size)
            val typeIdsArg = IValue.from(Tensor.fromBlob(typeIds, longArrayOf(1, n)))
            val focusMaskArg = if (focusMask.all { it == 0L }) {
                IValue.optionalNull()
            } else {
                IValue.from(Tensor.fromBlob(focusMask, longArrayOf(1, n)))
            }
            runtime.mel.forward(
                seqArg,
                speakerArg,
                sampleRateArg,
                durationsArg,
                ratesArg,
                pitchesArg,
                pitchAdjustArg,
                focusArg,
                deviceArg,
                speakerWildcardArg,
                flagsArg,
                typeIdsArg,
                focusMaskArg,
            )
        } else {
            runtime.mel.forward(
                seqArg,
                speakerArg,
                sampleRateArg,
                durationsArg,
                ratesArg,
                pitchesArg,
                pitchAdjustArg,
                focusArg,
                deviceArg,
                speakerWildcardArg,
                flagsArg,
            )
        }
    }

    /** Явные паузы знаков и `{pause:N}` укорачиваются вместе с общим темпом. */
    private fun scaledDurations(
        prepared: SileroTextRuntime.Prepared?,
        tempo: Float,
    ): IValue {
        val durs = prepared?.symbDurs?.takeIf { it.isNotEmpty() } ?: return IValue.optionalNull()
        return IValue.dictLongKeyFrom(
            durs.mapValues { (_, frames) ->
                IValue.from(maxOf(MIN_PAUSE_FRAMES, (frames / tempo).roundToLong()))
            },
        )
    }

    private fun runBackbone(
        mel: FloatArray,
        bands: Int,
        frames: Int,
    ): FloatArray {
        val out = runtime.backbone.forward(
            EValue.from(ExecuTorchTensor.fromBlob(mel, longArrayOf(1, bands.toLong(), frames.toLong()))),
        )
        return out[0].toTensor().dataAsFloatArray
    }

    private fun runHead(
        hidden: FloatArray,
        frames: Int,
    ): FloatArray {
        val width = hidden.size / frames
        val out = runtime.head.forward(
            IValue.from(Tensor.fromBlob(hidden, longArrayOf(1, frames.toLong(), width.toLong()))),
            IValue.from(sampleRate.toLong()),
            IValue.from(NEUTRAL_PITCH.toDouble()),
            IValue.from(true),
        )
        return out.toTensor().dataAsFloatArray
    }

    companion object {
        private const val NANOS_PER_MS = 1_000_000L
        private const val MILLIS_IN_SEC = 1000.0
        private const val NEUTRAL_RATE = 1f
        private const val NEUTRAL_PITCH = 1f
        private const val MIN_PAUSE_FRAMES = 1L
        private const val PARAGRAPH_PAUSE_MS = 300
        private const val DEVICE_CPU = "cpu"
        private const val SPEAKER_WILDCARD = -1L
    }
}

/** Запись PCM16 mono WAV — для живой пробы этапа 1. */
internal object SileroWav {
    private const val PCM16_MAX = 32767f
    private const val WAV_HEADER_BYTES = 44
    private const val WAV_FMT_CHUNK = 16
    private const val WAV_PCM = 1
    private const val WAV_CHANNELS = 1
    private const val WAV_BITS = 16
    private const val BYTES_PER_SAMPLE = 2
    private const val BYTE_BITS = 8
    private const val RIFF_OVERHEAD = 36

    fun write(
        file: File,
        samples: FloatArray,
        sampleRate: Int,
    ) {
        val dataBytes = samples.size * BYTES_PER_SAMPLE
        FileOutputStream(file).use { out ->
            out.writeWavHeader(sampleRate, dataBytes)
            val pcm = ByteArray(dataBytes)
            for (i in samples.indices) {
                val v = samples[i].coerceIn(-1f, 1f)
                val int = (v * PCM16_MAX).toInt()
                pcm[i * 2] = int.toByte()
                pcm[i * 2 + 1] = (int shr BYTE_BITS).toByte()
            }
            out.write(pcm)
        }
    }

    private fun FileOutputStream.writeWavHeader(
        sampleRate: Int,
        dataBytes: Int,
    ) {
        val byteRate = sampleRate * WAV_CHANNELS * BYTES_PER_SAMPLE
        val header = java.nio.ByteBuffer
            .allocate(WAV_HEADER_BYTES)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(dataBytes + RIFF_OVERHEAD)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(WAV_FMT_CHUNK)
        header.putShort(WAV_PCM.toShort())
        header.putShort(WAV_CHANNELS.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort((WAV_CHANNELS * BYTES_PER_SAMPLE).toShort())
        header.putShort(WAV_BITS.toShort())
        header.put("data".toByteArray())
        header.putInt(dataBytes)
        write(header.array())
    }
}
