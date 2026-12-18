package org.opencode.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.opencode.mobile.server.PlusVibePrefs

/** Сколько моделей показывать до «Показать все». */
private const val MODEL_PREVIEW = 12

/** Выбор региона: два чипа, текущий шлюз подсвечен. */
@Composable
internal fun PlusVibeRegionRow(
    baseUrl: String,
    onRegion: (String) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("Регион", color = MoltIdle, fontSize = TINY, lineHeight = TINY_LINE)
        Spacer(Modifier.width(4.dp))
        PlusVibeChip("RU", baseUrl == PlusVibePrefs.BASE_URL_RU) { onRegion(PlusVibePrefs.BASE_URL_RU) }
        PlusVibeChip("GW", baseUrl == PlusVibePrefs.BASE_URL_GW) { onRegion(PlusVibePrefs.BASE_URL_GW) }
    }
    Text(
        baseUrl,
        color = MoltValue,
        fontSize = TINY,
        lineHeight = TINY_LINE,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** Поле ввода API-ключа: тёмная плашка, как у полей Moltbook. */
@Composable
internal fun PlusVibeKeyField(
    value: String,
    onChange: (String) -> Unit,
) {
    Text("API-ключ", color = MoltIdle, fontSize = TINY, lineHeight = TINY_LINE)
    Box(
        Modifier
            .fillMaxWidth()
            .padding(top = 2.dp)
            .background(MoltChipOff, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 5.dp),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = TextStyle(color = MoltValue, fontSize = SMALL, lineHeight = SMALL_LINE),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text("pv_…", color = MoltIdle, fontSize = SMALL, lineHeight = SMALL_LINE)
                }
                inner()
            },
        )
    }
}

/** Статус последнего действия одной мелкой строкой. */
@Composable
internal fun PlusVibeStatus(
    status: String,
    color: Color,
) {
    if (status.isEmpty()) return
    Text(
        status,
        color = color,
        fontSize = TINY,
        lineHeight = TINY_LINE,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = 4.dp),
    )
}

/**
 * Список моделей: выбранная всегда сверху, остальные в порядке сервера.
 * Длинный список сворачивается до [MODEL_PREVIEW], чтобы секция не занимала
 * пол-экрана диагностики.
 */
@Composable
internal fun PlusVibeModelsBlock(
    models: List<String>,
    selected: String,
    showAll: Boolean,
    onSelect: (String) -> Unit,
    onToggleShowAll: () -> Unit,
) {
    if (models.isEmpty()) return
    Text(
        "МОДЕЛИ · ${models.size}",
        color = MoltIdle,
        fontSize = TINY,
        lineHeight = TINY_LINE,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.5.sp,
        modifier = Modifier.padding(top = 5.dp),
    )
    val ordered = listOfNotNull(selected.takeIf { it in models }) + models.filter { it != selected }
    val shown = if (showAll) ordered else ordered.take(MODEL_PREVIEW)
    shown.forEach { id ->
        PlusVibeModelRow(id, id == selected) { onSelect(id) }
    }
    if (models.size > MODEL_PREVIEW) {
        PlusVibeChip(
            if (showAll) "Свернуть" else "Показать все (${models.size})",
            active = false,
            onClick = onToggleShowAll,
        )
    }
}

/** Строка модели: маркер выбора и id (длинный id обрезается многоточием). */
@Composable
internal fun PlusVibeModelRow(
    id: String,
    selected: Boolean,
    onPick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onPick).padding(vertical = 2.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            if (selected) "\u25CF" else "\u25CB",
            color = if (selected) MoltAccent else MoltIdle,
            fontSize = TINY,
            lineHeight = TINY_LINE,
        )
        Spacer(Modifier.width(5.dp))
        Text(
            id,
            color = if (selected) MoltAccent else MoltValue,
            fontSize = SMALL,
            lineHeight = SMALL_LINE,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/** Подсказка о том, что модели PlusVibe видны и в «Моделях агента». */
@Composable
internal fun PlusVibeHint() {
    Text(
        "После включения модели PlusVibe появятся и в секции «Модели агента» — " +
            "там можно развести тяжёлую/лёгкую/служебную роли.",
        color = MoltIdle,
        fontSize = TINY,
        lineHeight = TINY_LINE,
        modifier = Modifier.padding(top = 5.dp),
    )
}

/** Маленький чип-кнопка в стиле диагностики. */
@Composable
internal fun PlusVibeChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val background = if (active) MoltAccent.copy(alpha = 0.2f) else MoltChipOff
    Box(
        Modifier
            .background(background, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            label,
            color = if (active) MoltAccent else MoltIdle,
            fontSize = SMALL,
            lineHeight = SMALL_LINE,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}
