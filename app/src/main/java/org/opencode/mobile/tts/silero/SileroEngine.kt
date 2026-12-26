package org.opencode.mobile.tts.silero

import java.io.File

/**
 * Скелет движка Silero v5.5_ru в формате пака RuVoice.
 *
 * Пак — это каталог с `pack.json`, `tts_mel.ptl`, `backbone.pte`, `head.ptl`.
 * Этап 1 приносит только разбор манифеста и токенизацию: сами `.ptl`/`.pte`
 * здесь ещё не загружаются, их подключает [loadRuntime].
 */
internal class SileroEngine(
    val dir: File,
) {
    private var cached: SileroPackSpec? = null

    fun manifest(): SileroPackSpec {
        cached?.let { return it }
        val spec = SileroPackSpec.parse(File(dir, SileroPackFiles.PACK_JSON).readText())
        cached = spec
        return spec
    }

    fun isReady(): Boolean = SileroPackFiles.REQUIRED_FILES.all { File(dir, it).length() > 0L }

    /** Текст в последовательность id модели (`sos + текст + eos`). */
    fun tokenize(text: String): LongArray = manifest().symbols.sequence(text)

    /** Загрузить `.ptl`/`.pte` через TorchScript Lite и ExecuTorch. */
    fun loadRuntime(threads: Int = SileroRuntime.DEFAULT_THREADS): SileroRuntime = SileroRuntime.load(dir, threads)
}
