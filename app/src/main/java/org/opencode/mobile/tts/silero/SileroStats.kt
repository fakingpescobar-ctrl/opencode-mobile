package org.opencode.mobile.tts.silero

/**
 * Итог последнего самотеста Silero — для инфо-строки карточки движка в настройках
 * (RTF последнего синтеза, длительность, голос, текст для модели).
 *
 * Отдельно от [SileroSelfTest]: читателю UI не нужны загрузчики моделей, а сам
 * снимок проверяется JVM-тестом без Android.
 */
internal object SileroStats {
    data class Last(
        val at: Long,
        val ms: Long,
        val rtf: Double,
        val samples: Int,
        val sampleRate: Int,
        val voice: String,
        val modelText: String,
    )

    @Volatile
    private var latest: Last? = null

    fun last(): Last? = latest

    fun record(
        at: Long,
        voice: String,
        result: SileroSynth.Result,
    ) {
        latest =
            Last(
                at = at,
                ms = result.ms,
                rtf = result.rtf,
                samples = result.samples.size,
                sampleRate = result.sampleRate,
                voice = voice,
                modelText = result.modelText,
            )
    }

    fun reset() {
        latest = null
    }
}
