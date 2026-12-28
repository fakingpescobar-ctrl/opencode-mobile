package org.opencode.mobile.tts.silero

import android.content.Context
import org.opencode.mobile.tts.silero.text.SileroTextAssets

/**
 * Сведения об установленном паке Silero для карточки настроек: голоса из
 * манифеста, название/версия и занятое место на диске. Отдельно от
 * [SileroPackStore], чтобы не раздувать его API скачивания. Все методы
 * принимают дескриптор пака [SileroPackDef] — карточка показывает выбранный.
 */
internal object SileroPackInfo {
    /** Голоса из манифеста установленного пака; пусто — пака нет или он не читается. */
    fun voices(
        context: Context,
        def: SileroPackDef,
    ): List<String> = manifest(context, def)?.speakers?.keys?.toList() ?: emptyList()

    /** Название/версия пака из манифеста; null — пака нет. */
    fun title(
        context: Context,
        def: SileroPackDef,
    ): String? = manifest(context, def)?.title

    /** Голос по умолчанию из манифеста; null — в паке поле `default` не задано. */
    fun defaultVoice(
        context: Context,
        def: SileroPackDef,
    ): String? = manifest(context, def)?.defaultVoice

    /** Занято паком и данными препроцессора на диске (байты). */
    fun packBytes(
        context: Context,
        def: SileroPackDef,
    ): Long =
        listOf(SileroPackStore.packDir(context, def), SileroTextAssets.dir(context)).fold(0L) { total, dir ->
            if (!dir.exists()) total else total + dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }

    private fun manifest(
        context: Context,
        def: SileroPackDef,
    ): SileroPackSpec? = runCatching { SileroEngine(SileroPackStore.packDir(context, def)).manifest() }.getOrNull()
}
