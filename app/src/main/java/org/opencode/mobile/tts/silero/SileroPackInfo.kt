package org.opencode.mobile.tts.silero

import android.content.Context
import org.opencode.mobile.tts.silero.text.SileroTextAssets

/**
 * Сведения об установленном паке Silero для карточки настроек: голоса из
 * манифеста, название/версия и занятое место на диске. Отдельно от
 * [SileroPackStore], чтобы не раздувать его API скачивания.
 */
internal object SileroPackInfo {
    /** Голоса из манифеста установленного пака; пусто — пака нет или он не читается. */
    fun voices(context: Context): List<String> =
        runCatching { SileroEngine(SileroPackStore.packDir(context)).manifest().speakers.keys.toList() }
            .getOrDefault(emptyList())

    /** Название/версия пака из манифеста (например «Штатные голоса Silero v5.5»); null — пака нет. */
    fun title(context: Context): String? =
        runCatching { SileroEngine(SileroPackStore.packDir(context)).manifest().title }.getOrNull()

    /** Занято паком и данными препроцессора на диске (байты). */
    fun packBytes(context: Context): Long =
        listOf(SileroPackStore.packDir(context), SileroTextAssets.dir(context)).fold(0L) { total, dir ->
            if (!dir.exists()) total else total + dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
}
