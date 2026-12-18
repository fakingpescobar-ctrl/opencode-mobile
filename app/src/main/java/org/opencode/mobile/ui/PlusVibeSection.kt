package org.opencode.mobile.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.Color
import org.opencode.mobile.server.PlusVibePrefs

/**
 * Секция PlusVibeAPI в диагностике: ключ, регион, живой список моделей и
 * включение выбранной модели с перезапуском serve.
 *
 * Ключ никогда не показывается целиком и не логируется; в конфиг он попадает
 * только ссылкой `{env:PLUSVIBE_API_KEY}`, а само значение serve получает
 * переменной окружения при старте.
 */
@Composable
internal fun PlusVibeSection(context: Context) {
    val saved = remember { PlusVibePrefs.read(context) }
    val state = remember { PlusVibeState(saved) }
    val scope = rememberCoroutineScope()
    val actions = remember(state) { PlusVibeActions(context, scope, state) }
    val hasKey = state.savedKey.isNotEmpty()
    val tone = if (hasKey && state.selected.isNotEmpty()) DiagTone.OK else DiagTone.IDLE
    DiagSection("PlusVibeAPI", tone) {
        InfoRow(
            "Ключ",
            if (hasKey) PlusVibePrefs.masked(state.savedKey) else "не задан",
            if (hasKey) DiagTone.OK.color() else MoltIdle,
        )
        PlusVibeRegionRow(state.baseUrl, actions::useRegion)
        PlusVibeKeyField(state.keyInput) { state.keyInput = it }
        downloadButton(
            if (state.busy) "Загружаю модели…" else "Сохранить ключ и загрузить модели",
        ) { actions.load() }
        downloadButton(
            if (state.busy) {
                "Применяю и перезапускаю…"
            } else {
                "Включить PlusVibe на выбранной модели · перезапуск"
            },
        ) { actions.enable() }
        PlusVibeStatus(state.status, statusColor(state.status, state.busy))
        PlusVibeModelsBlock(state.models, state.selected, state.showAll, actions::select, actions::toggleShowAll)
        PlusVibeHint()
    }
}

/** Цвет статуса: в работе нейтральный, у принятого ответа обычный, у отказа красный. */
private fun statusColor(
    status: String,
    busy: Boolean,
): Color =
    when {
        busy -> MoltIdle
        SUCCESS_MARKERS.any { status.startsWith(it) } -> MoltValue
        else -> DiagTone.BAD.color()
    }

private val SUCCESS_MARKERS = listOf("Найдено", "PlusVibe включён", "применено", "выбор сохранён")
