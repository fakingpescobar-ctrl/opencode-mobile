package org.opencode.mobile.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.opencode.mobile.server.PlusVibeUsage
import org.opencode.mobile.server.PlusVibeUsageEntry

/** Сколько последних запросов показывать в карточке. */
private const val USAGE_LIMIT = 20

private const val TIME_LENGTH = 16

private val SUCCESS_STATUSES = setOf("ok", "success", "completed", "200")

/** Журнал запросов: агрегат по показанному срезу и сами записи. */
@Composable
internal fun PlusVibeUsageCard(usage: PlusVibeUsage?) {
    StatsCard("ПОСЛЕДНИЕ ЗАПРОСЫ") {
        when {
            usage == null -> Text("…", color = Color(0xFF8A8A8A), fontSize = 11.sp)
            usage.entries.isEmpty() -> Text("Запросов пока нет", color = Color(0xFF8A8A8A), fontSize = 11.sp)
            else -> UsageList(usage)
        }
    }
}

@Composable
private fun UsageList(usage: PlusVibeUsage) {
    val shown = usage.entries.take(USAGE_LIMIT)
    val totals = PlusVibeUsage(shown)
    Text(
        "${totals.requests} запросов · ${totals.promptTokens} + ${totals.completionTokens} токенов · " +
            rubText(totals.priceRub),
        color = Color(0xFFE0E0E0),
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
    )
    Text(
        "cache read: ${totals.cacheReadTokens}",
        color = Color(0xFF8A8A8A),
        fontSize = 10.sp,
    )
    Spacer(Modifier.height(4.dp))
    shown.forEach { entry -> PlusVibeUsageRow(entry) }
    if (usage.entries.size > shown.size) {
        Text(
            "показаны последние ${shown.size} из ${usage.entries.size}",
            color = Color(0xFF8A8A8A),
            fontSize = 10.sp,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

/** Одна запись журнала: время/статус, модель, токены и цена. */
@Composable
private fun PlusVibeUsageRow(entry: PlusVibeUsageEntry) {
    val endpoint = entry.endpoint.ifBlank { "—" }
    val route = entry.route.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                entry.createdAt.replace('T', ' ').take(TIME_LENGTH),
                color = Color(0xFF8A8A8A),
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f),
            )
            Text(
                entry.status.ifBlank { "?" },
                color =
                    if (entry.status.lowercase() in SUCCESS_STATUSES) {
                        Color(0xFF7BD88F)
                    } else {
                        Color(0xFFFF6F5A)
                    },
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Text(
            entry.model.ifBlank { "модель не указана" },
            color = Color(0xFF6FA8FF),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            "prompt ${entry.promptTokens} · completion ${entry.completionTokens} · cache ${entry.cacheReadTokens}",
            color = Color(0xFF9A9A9A),
            fontSize = 10.sp,
        )
        Text(
            "${rubText(entry.priceRub)} · $endpoint$route",
            color = Color(0xFF8A8A8A),
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
