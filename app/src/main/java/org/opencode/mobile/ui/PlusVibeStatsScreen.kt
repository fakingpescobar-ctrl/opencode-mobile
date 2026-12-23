package org.opencode.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.opencode.mobile.server.PlusVibeStatsCache

/**
 * Полноэкранная карточка «PlusVibe · Статистика»: баланс, лимиты и последние
 * запросы платного провайдера. Открывается иконкой кошелька в шапке чата.
 */
@Composable
internal fun PlusVibeStatsScreen(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = remember { PlusVibeStatsState(PlusVibeStatsCache.load(context)) }
    val actions = remember(state) { PlusVibeStatsActions(context, scope, state) }
    var refreshKey by remember { mutableIntStateOf(0) }
    LaunchedEffect(refreshKey) { actions.load() }
    Surface(modifier.fillMaxSize(), color = Color(0xFF0F0F0F)) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            StatsHeader(
                busy = state.busy,
                onClose = onClose,
                onRefresh = { refreshKey++ },
            )
            Spacer(Modifier.height(6.dp))
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                StatsBody(state) { refreshKey++ }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun StatsHeader(
    busy: Boolean,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        RoundIcon(Icons.Filled.ArrowBack, "Назад", onClose)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = "PlusVibe₽",
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
                style =
                    TextStyle(
                        brush =
                            Brush.horizontalGradient(
                                listOf(
                                    Color(0xFF39FF88),
                                    Color(0xFFFFC107),
                                    Color(0xFF00E5FF),
                                ),
                            ),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Black,
                        fontSize = 20.sp,
                        letterSpacing = 0.5.sp,
                    ),
            )
            Text(
                text = "платный провайдер · баланс и запросы",
                color = Color(0xFF8A8A8A),
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        RoundIcon(Icons.Filled.Refresh, if (busy) "Обновляю…" else "Обновить статистику", onRefresh)
    }
}

@Composable
private fun RoundIcon(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .padding(start = 6.dp)
            .size(34.dp)
            .clip(CircleShape)
            .background(Color(0xFF1C1C1C))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, tint = Color(0xFFBDBDBD))
    }
}

@Composable
private fun StatsBody(
    state: PlusVibeStatsState,
    onRetry: () -> Unit,
) {
    when {
        state.keyMissing -> KeyMissing()
        !state.loaded -> Text("Загружаю статистику…", color = Color(0xFF8A8A8A), fontSize = 12.sp)
        state.balance == null && state.limits == null && state.usage == null && state.error != null ->
            ErrorBlock(state.error.orEmpty(), onRetry)
        else -> {
            state.savedAt?.let { SnapshotStamp(it, onRetry) }
            PlusVibeBalanceCard(state.balance)
            PlusVibeLimitsCard(state.limits)
            PlusVibeUsageCard(state.usage)
            state.error?.let { PartialError(it, onRetry) }
        }
    }
}

/**
 * Пометка кэша: «данные на 21:48 · обновить». Показывается, когда цифры уже
 * есть (из снапшота или из сети), и даёт ручное обновление рядом с ними.
 */
@Composable
private fun SnapshotStamp(
    savedAt: Long,
    onRefresh: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "данные на ${PlusVibeStatsCache.clockText(savedAt)}",
            color = Color(0xFF8A8A8A),
            fontSize = 10.sp,
            modifier = Modifier.weight(1f),
        )
        Text(
            "обновить",
            color = Color(0xFF6FA8FF),
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.clickable(onClick = onRefresh),
        )
    }
}

@Composable
private fun KeyMissing() {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF191919))
            .padding(14.dp),
    ) {
        Text(
            "Ключ не настроен",
            color = Color(0xFFFFC107),
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            "Диагностика → PlusVibeAPI: вставь ключ и загрузи модели, " +
                "потом вернись сюда.",
            color = Color(0xFF9A9A9A),
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun ErrorBlock(
    message: String,
    onRetry: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF2A1414))
            .padding(14.dp),
    ) {
        Text("Статистика не загрузилась", color = Color(0xFFFF6F5A), fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Text(message, color = Color(0xFFE0B0A8), fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        RetryButton(onRetry)
    }
}

@Composable
private fun PartialError(
    message: String,
    onRetry: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Часть данных не загрузилась: $message",
            color = Color(0xFFFF6F5A),
            fontSize = 10.sp,
            modifier = Modifier.weight(1f),
        )
        RetryButton(onRetry)
    }
}

@Composable
private fun RetryButton(onRetry: () -> Unit) {
    Text(
        "Повторить",
        color = Color(0xFF6FA8FF),
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 6.dp).clickable(onClick = onRetry),
    )
}
