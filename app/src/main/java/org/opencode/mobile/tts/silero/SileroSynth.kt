package org.opencode.mobile.tts.silero

import org.pytorch.IValue
import org.pytorch.Tensor
import java.io.File
import java.io.FileOutputStream
import org.pytorch.executorch.EValue
import org.pytorch.executorch.Tensor as ExecuTorchTensor

/**
 * Синтез тройкой Silero v5.5_ru из пака RuVoice (этап 1, R&D).
 *
 * Путь: текст → `Symbols.sequence` → `tts_mel.ptl` (мел + длительности) →
 * `backbone.pte` (ConvNeXt вокодера, ExecuTorch/XNNPACK) → `head.ptl`
 * (iSTFT-голова) → PCM. Препроцессор RuVoice (ударения, числа) — этап 2:
 * текст идёт как есть, кривые ударения и «замок на Дону» ожидаемы.
 *
 * Бэкбон считается одним окном на весь мел: фразы теста короткие, запас
 * рабочей памяти XNNPACK рассчитан на ~6000 кадров.
 */
internal class SileroSynth(
    private val runtime: SileroRuntime,
    private val spec: SileroPackSpec,
    private val sampleRate: Int = SileroAudio.DEFAULT_SAMPLE_RATE,
) {
    class Result(
        val samples: FloatArray,
        val sampleRate: Int,
        val ms: Long,
    ) {
        val durationSec: Double get() = samples.size.toDouble() / sampleRate

        /** Real-time factor: время синтеза / длительность аудио. */
        val rtf: Double get() = ms / MILLIS_IN_SEC / durationSec
    }

    fun synthesize(
        text: String,
        voice: String = SileroPackFiles.DEFAULT_VOICE,
    ): Result {
        val speakerId = spec.speakers[voice]
            ?: error("Голоса '$voice' нет в паке: ${spec.speakers.keys.joinToString()}")
        val seq = spec.symbols.sequence(text)
        val started = System.nanoTime()
        val melT = runMel(seq, speakerId).toTuple()[0].toTensor()
        val bands = melT.shape()[1].toInt()
        val frames = melT.shape()[2].toInt()
        val hidden = runBackbone(melT.dataAsFloatArray, bands, frames)
        val audio = runHead(hidden, frames)
        val ms = (System.nanoTime() - started) / NANOS_PER_MS
        return Result(audio, sampleRate, ms)
    }

    private fun melCommon(
        seq: LongArray,
        speakerId: Int,
    ): List<IValue> {
        val n = seq.size.toLong()
        val rates = FloatArray(seq.size) { NEUTRAL_RATE }
        val pitches = FloatArray(seq.size) { NEUTRAL_PITCH }
        return listOf(
            IValue.from(Tensor.fromBlob(seq, longArrayOf(1, n))),
            IValue.from(Tensor.fromBlob(longArrayOf(speakerId.toLong()), longArrayOf(1))),
            IValue.from(sampleRate.toLong()),
            IValue.optionalNull(),
            IValue.from(Tensor.fromBlob(rates, longArrayOf(1, n))),
            IValue.from(Tensor.fromBlob(pitches, longArrayOf(1, n))),
            IValue.optionalNull(),
            IValue.optionalNull(),
            IValue.from(DEVICE_CPU),
            IValue.from(SPEAKER_WILDCARD),
            IValue.from(false),
        )
    }

    /** 11 аргументов как у v5_ru; 12-й (type_ids) есть только у паков с `types`. */
    private fun runMel(
        seq: LongArray,
        speakerId: Int,
    ): IValue {
        val common = melCommon(seq, speakerId)
        return if (spec.types) {
            val n = seq.size.toLong()
            val types = IValue.from(Tensor.fromBlob(LongArray(seq.size), longArrayOf(1, n)))
            runtime.mel.forward(common[0], common[1], common[2], common[3], common[4], common[5], common[6],
                common[7], common[8], common[9], common[10], types, IValue.optionalNull())
        } else {
            runtime.mel.forward(common[0], common[1], common[2], common[3], common[4], common[5], common[6],
                common[7], common[8], common[9], common[10])
        }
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
        return runtime.head
            .forward(
                IValue.from(Tensor.fromBlob(hidden, longArrayOf(1, frames.toLong(), width.toLong()))),
                IValue.from(sampleRate.toLong()),
                IValue.from(NEUTRAL_PITCH.toDouble()),
                IValue.from(true),
            )
            .toTensor()
            .dataAsFloatArray
    }

    companion object {
        private const val NANOS_PER_MS = 1_000_000L
        private const val MILLIS_IN_SEC = 1000.0
        private const val BYTE_BITS = 8
        private const val NEUTRAL_RATE = 1f
        private const val NEUTRAL_PITCH = 1f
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
        val header = java.nio.ByteBuffer.allocate(WAV_HEADER_BYTES).order(java.nio.ByteOrder.LITTLE_ENDIAN)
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
