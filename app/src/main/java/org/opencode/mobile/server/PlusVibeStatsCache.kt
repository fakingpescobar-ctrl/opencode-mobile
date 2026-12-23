package org.opencode.mobile.server

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Последний удачный снимок статистики и время, когда он получен. */
internal data class PlusVibeStatsSnapshot(
    val balance: PlusVibeBalance?,
    val limits: PlusVibeLimits?,
    val usage: PlusVibeUsage?,
    val savedAt: Long,
) {
    val isEmpty: Boolean
        get() = balance == null && limits == null && usage == null
}

/**
 * Снапшот статистики между открытиями карточки.
 *
 * Кэш нужен, чтобы экран рисовал прошлые цифры сразу, не пережидая DNS+TLS до
 * PlusVibeAPI: сеть догоняет их в фоне. Лежит в SharedPreferences, а не только
 * в памяти процесса, — открытие после убийства процесса тоже должно быть
 * мгновенным.
 */
internal object PlusVibeStatsCache {
    private const val PREFS = "plusvibe_stats"
    private const val SNAPSHOT = "snapshot"
    private const val CLOCK_PATTERN = "HH:mm"

    private val clock = DateTimeFormatter.ofPattern(CLOCK_PATTERN, Locale.US)

    fun load(context: Context): PlusVibeStatsSnapshot? =
        prefs(context)
            .getString(SNAPSHOT, null)
            ?.let(PlusVibeStatsCodec::decode)
            ?.takeUnless { it.isEmpty }

    fun save(
        context: Context,
        snapshot: PlusVibeStatsSnapshot,
    ) {
        prefs(context)
            .edit()
            .putString(SNAPSHOT, PlusVibeStatsCodec.encode(snapshot))
            .apply()
    }

    /** Время снапшота для пометки «данные на 21:48». */
    fun clockText(
        savedAt: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String = Instant.ofEpochMilli(savedAt).atZone(zone).format(clock)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
