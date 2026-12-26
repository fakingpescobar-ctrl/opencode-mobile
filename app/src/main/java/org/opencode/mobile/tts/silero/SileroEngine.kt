package org.opencode.mobile.tts.silero

import java.io.File

/**
 * Скелет движка Silero v5.5_ru в формате пака RuVoice.
 *
 * Пак — это каталог с `pack.json`, `tts_mel.ptl`, `backbone.pte`, `head.ptl`.
 * Этап 1 приносит только разбор манифеста и токенизацию: сами `.ptl`/`.pte`
 * здесь ещё не загружаются, их подключит следующий инкремент.
 */
internal class SileroEngine(val dir: File) {
    private var cached: SileroPackSpec? = null

    fun manifest(): SileroPackSpec =
        cached ?: SileroPackSpec.parse(File(dir, SileroPackFiles.PACK_JSON).readText()).also { cached = it }

    fun isReady(): Boolean = SileroPackFiles.REQUIRED_FILES.all { File(dir, it).length() > 0L }

    /** Текст в последовательность id модели (`sos + текст + eos`). */
    fun tokenize(text: String): LongArray = manifest().symbols.sequence(text)
}
