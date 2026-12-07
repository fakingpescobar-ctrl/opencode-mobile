package org.opencode.mobile.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.InvertColors
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.OfflineBolt
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.TextFormat
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.opencode.mobile.server.BuildProgress

// Панели шапки. Строкой, а не enum: открыта всегда максимум одна, и живёт она в
// одной переменной activePanel.
internal const val PANEL_MCP = "mcp"
internal const val PANEL_COLOR = "color"
internal const val PANEL_FONT = "font"
internal const val PANEL_SETTINGS = "settings"
internal const val PANEL_STT = "stt"
internal const val PANEL_TTS = "tts"
internal const val PANEL_PERF = "perf"

// testTag-метки полос: якоря для проверки геометрии по дампу uiautomator.
private const val TAG_CTX_GAUGE = "ctx_gauge"
private const val TAG_ZEN_METER = "zen_meter"

/**
 * Что показывает шапка: связь с сервером, счётчики, какая панель открыта и сколько
 * занято контекста и квоты.
 */
internal data class ChatHeaderState(
    val reachable: Boolean?,
    val pingMs: Long,
    val rejected: Boolean,
    val mcpConnected: Int,
    val mcpTotal: Int,
    val activePanel: String?,
    val modelColor: Color,
    val creatingSession: Boolean,
    val diagnostics: Boolean,
    val memoryCore: Boolean,
    val contextTokens: Long,
    val zenUsed: Int,
    val zenExact: Boolean,
    val appearance: ChatAppearance,
    val buildRuns: List<BuildProgress.Run> = emptyList(),
)

/** Куда шапка отдаёт нажатия. */
internal class ChatHeaderActions(
    val onTogglePanel: (String) -> Unit,
    val onDiagnostics: () -> Unit,
    val onMemoryCore: () -> Unit,
    val onNewSession: () -> Unit,
    val onClearAll: () -> Unit,
)

// Шапка чата: строка статуса с иконками, под ней полоса контекста и расход
// дневной квоты. Панели, которые эти иконки открывают, лежат отдельно
// (ChatPanels/VoicePanels) — здесь только то, что видно всегда.
@Composable
internal fun ChatHeader(
    state: ChatHeaderState,
    actions: ChatHeaderActions,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        // Статус связи с сервером и пинг: «Online 42ms» зелёным, «Offline»
        // красным. Отдельная от ContextGauge строка — индикатор занятости
        // контекста уехал ниже, чтобы шапка не расползалась: раньше круг
        // занимал всю свободную ширину и отжимал индикаторы вправо.
        QuotaBadge(
            reachable = state.reachable,
            pingMs = state.pingMs,
            rejected = state.rejected,
            modifier = Modifier.weight(1f),
        )
        Indicators(state, actions)
        AppearanceIcons(state, actions)
        ServiceIcons(state, actions)
    }
    GaugeRows(state)
}

// Индикатор подключённого: MCP-серверы. Карточка Moltbook уехала в диагностику —
// в шапке на 363 dp не было места ни ей, ни её счётчику без обмена ширины.
@Composable
private fun Indicators(
    state: ChatHeaderState,
    actions: ChatHeaderActions,
) {
    // «N MCP» + мигающая точка. Зелёный — все N подключённых серверов работают;
    // красный — какой-то из них не работает (или их нет вовсе).
    MCPIndicator(
        connected = state.mcpConnected,
        total = state.mcpTotal,
        onClick = { actions.onTogglePanel(PANEL_MCP) },
        modifier = Modifier.padding(start = 2.dp),
    )
    // Чип памяти: полноэкранная карточка ядра памяти. Стоит ровно между MCP и
    // молнией, как просил оператор, поэтому соседние чипы ужаты на 2 dp —
    // иначе QuotaBadge в weight(1f) обрезал бы «Online» и пинг.
    MemoryCoreChip(
        active = state.memoryCore,
        onClick = actions.onMemoryCore,
    )
    // Молния: открывает живые метрики (GPU/CPU/RAM + график ядер). Иконка
    // OfflineBolt из того же material-набора. Стоит ПОСЛЕ MCP, чтобы не
    // теснить цифры пинга слева.
    PerformanceChip(
        active = state.activePanel == PANEL_PERF,
        onClick = { actions.onTogglePanel(PANEL_PERF) },
    )
}

// Иконка ядра памяти: чип памяти (Icons.Filled.Memory) в том же наборе и с
// той же подсветкой открытого экрана, что у остальных кнопок шапки.
// Tap закрывает клавиатуру: карточка полноэкранная.
@Composable
private fun MemoryCoreChip(
    active: Boolean,
    onClick: () -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    Icon(
        imageVector = Icons.Filled.Memory,
        contentDescription = "Ядро памяти (MemoryCore)",
        tint = if (active) Color.White else Color(0xFFBDBDBD),
        modifier =
            iconModifier(active)
                .clickable {
                    keyboard?.hide()
                    focusManager.clearFocus()
                    onClick()
                }
                .padding(2.dp),
    )
}

// Чип производительности: молния в круге (Icons.Filled.OfflineBolt) — тот же
// material-набор, что у остальных кнопок шапки, вместо текстового ⚡.
@Composable
private fun PerformanceChip(
    active: Boolean,
    onClick: () -> Unit,
) {
    Icon(
        imageVector = Icons.Filled.OfflineBolt,
        contentDescription = "Производительность",
        tint = if (active) Color.White else Color(0xFFBDBDBD),
        modifier =
            iconModifier(active)
                .clickable(onClick = onClick)
                .padding(2.dp),
    )
}

// Оформление ответов модели: цвет и шрифт. Иконка цвета тонируется ТЕКУЩИМ
// выбранным цветом, иконка шрифта — им же, но только когда панель открыта.
@Composable
private fun AppearanceIcons(
    state: ChatHeaderState,
    actions: ChatHeaderActions,
) {
    HeaderIcon(
        icon = Icons.Filled.InvertColors,
        description = "Цвет ответов модели",
        tint = state.modelColor,
        active = state.activePanel == PANEL_COLOR,
        onClick = { actions.onTogglePanel(PANEL_COLOR) },
    )
    HeaderIcon(
        icon = Icons.Filled.TextFormat,
        description = "Шрифт ответов модели",
        tint = if (state.activePanel == PANEL_FONT) state.modelColor else Color(0xFF8A8A8A),
        active = state.activePanel == PANEL_FONT,
        onClick = { actions.onTogglePanel(PANEL_FONT) },
    )
}

// Служебные: настройки гейджа, голосовой ввод, диагностика, новая сессия.
@Composable
private fun ServiceIcons(
    state: ChatHeaderState,
    actions: ChatHeaderActions,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    HeaderIcon(
        icon = Icons.Filled.Info,
        description = "Настройки полосок контекста и квоты",
        tint = if (state.activePanel == PANEL_SETTINGS) Color.White else Color(0xFFBDBDBD),
        active = state.activePanel == PANEL_SETTINGS,
        onClick = { actions.onTogglePanel(PANEL_SETTINGS) },
    )
    HeaderIcon(
        icon = Icons.Filled.Mic,
        description = "Распознавание речи (STT)",
        tint = if (state.activePanel == PANEL_STT) Color.White else Color(0xFFBDBDBD),
        active = state.activePanel == PANEL_STT,
        onClick = { actions.onTogglePanel(PANEL_STT) },
    )
    HeaderIcon(
        icon = Icons.Filled.VolumeUp,
        description = "Озвучка ответов (TTS)",
        tint = if (state.activePanel == PANEL_TTS) Color.White else Color(0xFFBDBDBD),
        active = state.activePanel == PANEL_TTS,
        onClick = { actions.onTogglePanel(PANEL_TTS) },
    )
    // Диагностика: состояние сервера, STT-модели и хвост лога serve. Полноэкранный
    // оверлей рисуется поверх всего, поэтому клавиатуру и фокус прячем здесь:
    // корневой Surface сдвинут imePadding(), иначе оверлей «съехал» бы вверх.
    HeaderIcon(
        icon = Icons.Filled.Settings,
        description = "Диагностика",
        tint = if (state.diagnostics) Color.White else Color(0xFFBDBDBD),
        active = state.diagnostics,
        onClick = {
            keyboard?.hide()
            focusManager.clearFocus()
            actions.onDiagnostics()
        },
    )
    // Тап — создать свежую сессию (старые остаются в списке); long-press —
    // «очистить все сессии» (диалог подтверждения).
    NewSessionIcon(
        tint = if (state.creatingSession) Color(0xFF7BD88F) else Color(0xFFBDBDBD),
        onClick = { actions.onNewSession() },
        onLongClick = { actions.onClearAll() },
    )
}

// Полоса заполнения контекста и расход дневной Zen-квоты. Обе — под шапкой, в её
// же стиле: в ряд иконок они не влезают и ломают выравнивание по центру.
@Composable
private fun GaugeRows(state: ChatHeaderState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        ContextGauge(
            filled = state.contextTokens,
            limit = CONTEXT_LIMIT,
            shape = state.appearance.ctxShape,
            palette = state.appearance.palette,
            modifier = Modifier.weight(1f).testTag(TAG_CTX_GAUGE),
        )
    }
    // Зазор настраивается пользователем, чтобы полосы читались как блок, но не
    // слипались.
    ZenMeter(
        used = state.zenUsed,
        exact = state.zenExact,
        shape = state.appearance.zenShape,
        palette = state.appearance.palette,
        modifier = Modifier.padding(top = state.appearance.barGap.dp).testTag(TAG_ZEN_METER),
    )
    BuildProgressRows(state.buildRuns)
}

/**
 * Живой прогресс сборок: только пока прогон активен.
 *
 * Показываем шаги, а не проценты: «4/7» — это то, что реально известно из API.
 * Остаток времени — медиана прошлых прогонов, поэтому с «~»: обещать точную
 * минуту тут нечестно.
 */
@Composable
private fun BuildProgressRows(runs: List<BuildProgress.Run>) {
    runs.forEach { run ->
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Text(
                text = run.workflow,
                color = Color(0xFF7BD88F),
                fontSize = 11.sp,
                modifier = Modifier.width(52.dp),
            )
            LinearProgressIndicator(
                progress = { run.progress },
                modifier = Modifier.weight(1f).height(4.dp),
                color = Color(0xFF7BD88F),
                trackColor = Color(0xFF263238),
            )
            Text(
                text = run.etaText?.let { "${run.stepsText} · $it" } ?: run.stepsText,
                color = Color(0xFFBDBDBD),
                fontSize = 11.sp,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

// Иконка шапки. Один и тот же размер, зазор и подсветка открытой панели — шесть
// копий этих девяти строк расходились бы при любой правке.
@Composable
private fun HeaderIcon(
    icon: ImageVector,
    description: String,
    tint: Color,
    active: Boolean,
    onClick: () -> Unit,
) {
    Icon(
        imageVector = icon,
        contentDescription = description,
        tint = tint,
        modifier = iconModifier(active).clickable(onClick = onClick).padding(2.dp),
    )
}

// «Новая сессия» — единственная иконка с двумя действиями, поэтому отдельно:
// combinedClickable вместо clickable, и подсветки открытой панели у неё нет.
@Composable
private fun NewSessionIcon(
    tint: Color,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Icon(
        imageVector = Icons.Filled.Add,
        contentDescription = "Новая сессия (long-press — очистить все сессии)",
        tint = tint,
        modifier =
            iconModifier(active = false)
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(2.dp),
    )
}

// @Composable не ради состояния, а ради того же правила detekt: dp и цвет внутри
// вёрстки — значения дизайна, а не забытая математика.
@Composable
private fun iconModifier(active: Boolean): Modifier =
    Modifier
        .padding(start = 3.dp)
        .size(20.dp)
        .clip(CircleShape)
        .background(if (active) Color(0xFF3A3A3A) else Color.Transparent)
