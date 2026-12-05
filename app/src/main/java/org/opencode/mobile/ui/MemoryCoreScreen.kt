@file:Suppress("MagicNumber")

package org.opencode.mobile.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencode.mobile.engine.GgufModel
import org.opencode.mobile.engine.GgufStore
import org.opencode.mobile.server.MemoryTools
import org.opencode.mobile.server.MemoryWire
import kotlin.math.cos
import kotlin.math.sin

/**
 * Состояние закачки GGUF-модели для ядра памяти. Отдельное от STT/озвучки:
 * модели весят до 400 МБ и лежат рядом с `.so`, а не в каталоге моделей STT.
 */
internal sealed interface GgufDownloadState {
    data object Idle : GgufDownloadState

    data class Running(
        val model: String,
        val done: Long,
        val total: Long,
    ) : GgufDownloadState

    data class Failed(
        val model: String,
        val message: String,
    ) : GgufDownloadState
}

/**
 * Полноэкранная карточка ядра памяти, открывается иконкой 🧠 в шапке чата.
 *
 * Раньше пульт жил глубоко в диагностике; теперь это отдельный экран с
 * собственной шапкой. Содержимое не дублируется: [MemoryCorePanel] тот же,
 * что показывался в диагностике, — просто вынесен на первый план.
 */
@Composable
internal fun MemoryCoreScreen(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refreshKey by remember { mutableIntStateOf(0) }
    var ggufDl by remember { mutableStateOf<GgufDownloadState>(GgufDownloadState.Idle) }
    val startGgufDownload: (GgufModel) -> Unit = { model ->
        if (ggufDl !is GgufDownloadState.Running) {
            ggufDl = GgufDownloadState.Running(model.id, 0L, model.size)
            scope.launch {
                try {
                    GgufStore.download(context, model) { done, total ->
                        ggufDl = GgufDownloadState.Running(model.id, done, total)
                    }
                    ggufDl = GgufDownloadState.Idle
                    refreshKey++
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    ggufDl = GgufDownloadState.Failed(model.id, e.message ?: e.javaClass.simpleName)
                }
            }
        }
    }

    Surface(modifier.fillMaxSize(), color = Color(0xFF0F0F0F)) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF1C1C1C))
                        .clickable(onClick = onClose),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.ArrowBack,
                        contentDescription = "Назад",
                        tint = Color(0xFFE0E0E0),
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "MemoryCore⚡",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Clip,
                        style =
                            TextStyle(
                                brush =
                                    Brush.horizontalGradient(
                                        listOf(
                                            Color(0xFF39FF88),
                                            Color(0xFF00E5FF),
                                            Color(0xFFFFC107),
                                        ),
                                    ),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Black,
                                fontSize = 20.sp,
                                letterSpacing = 0.5.sp,
                            ),
                    )
                    Text(
                        text = "память агента · SQLite + FTS5",
                        color = Color(0xFF8A8A8A),
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                CoreOrb()
                Box(
                    Modifier
                        .padding(start = 6.dp)
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF1C1C1C))
                        .clickable { refreshKey++ },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "Обновить состояние памяти",
                        tint = Color(0xFFBDBDBD),
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                CoreDescription()
                CoreHero(refreshKey)
                MemoryCorePanel(context, refreshKey, ggufDl, startGgufDownload)
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/**
 * Анимированное ядро: светящийся шар в двух орбитах и частицы. Маленькое
 * (64 dp), потому что стоит рядом с названием в шапке, а не отдельным экраном;
 * крутится, пока карточка открыта — на закрытом экране анимации нет.
 */
@Composable
private fun CoreOrb(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "memory-core-orb")
    val phase by
        transition.animateFloat(
            initialValue = 0f,
            targetValue = (2 * Math.PI).toFloat(),
            animationSpec = infiniteRepeatable(tween(durationMillis = 9000, easing = LinearEasing)),
            label = "orb-phase",
        )
    Canvas(modifier.size(64.dp)) {
        val c = center
        val radius = size.minDimension / 2f
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(Color(0x5539FF88), Color(0x0039FF88)),
                    center = c,
                    radius = radius,
                ),
            radius = radius,
            center = c,
        )
        repeat(2) { ring ->
            val rx = radius * (0.62f + ring * 0.14f)
            val breathe = 0.85f + 0.15f * sin(phase + ring)
            val ry = rx * (0.30f + 0.08f * ring) * breathe
            drawOval(
                color = Color(0x5539FF88),
                topLeft = Offset(c.x - rx, c.y - ry),
                size = Size(rx * 2f, ry * 2f),
                style = Stroke(width = 1.dp.toPx()),
            )
        }
        val core = radius * 0.30f
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(Color(0xFFE6FFF1), Color(0xFF39FF88), Color(0xFF0B5E36)),
                    center = Offset(c.x - core * 0.25f, c.y - core * 0.25f),
                    radius = core * 1.6f,
                ),
            radius = core,
            center = c,
        )
        repeat(16) { i ->
            val angle = phase * (1f + (i % 4) * 0.12f) + i * 0.72f
            val rx = radius * (0.58f + (i % 3) * 0.12f)
            val ry = rx * 0.38f
            val depth = (sin(angle) + 1f) / 2f
            drawCircle(
                color = Color(0xFF39FF88).copy(alpha = 0.25f + 0.75f * depth),
                radius = 1.2f + 1.8f * depth,
                center = Offset(c.x + cos(angle) * rx, c.y + sin(angle) * ry),
            )
        }
    }
}

/**
 * Полное описание ядра на всю ширину экрана: что это и чем полезно. Настройки
 * идут ниже — сначала человек понимает, что открыл, потом крутит тумблеры.
 */
@Composable
private fun CoreDescription() {
    Column(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp)) {
        Text(
            text =
                "Локальная память агента, которая не исчезает вместе с чатом. " +
                    "SQLite + FTS5, гибридный поиск и граф связей — всё на телефоне, без облака.",
            color = Color(0xFFD6D6D6),
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
        Spacer(Modifier.height(8.dp))
        CoreFeature(
            "Переживает сессии",
            "Правила, решения, найденные причины и уроки лежат в базе, а не в контексте модели.",
        )
        CoreFeature(
            "Гибридный поиск",
            "BM25, векторная близость, граф, свежесть и доверие источника. На выходе — " +
                "пак под бюджет токенов с объяснением why.",
        )
        CoreFeature(
            "Граф памяти",
            "Записи связаны с файлами, понятиями и тегами. Карту графа можно вращать " +
                "и тапать по узлам.",
        )
        CoreFeature(
            "Свои и чужие",
            "Provenance и trust: внешние советы не применяются сами, а спорные версии " +
                "уходят человеку.",
        )
        CoreFeature(
            "Без тихих потерь",
            "Аудит, предложения и откат. Удаление записи — только вручную и с подтверждением.",
        )
        CoreFeature(
            "Экономия контекста",
            "Чанки выбирает детерминированный код; LLM подключается только при низкой уверенности.",
        )
        CoreFeature(
            "Приватно",
            "Модель и память работают на устройстве, наружу ничего не уходит.",
        )
    }
}

@Composable
private fun CoreFeature(
    title: String,
    body: String,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier
                .padding(top = 5.dp)
                .size(5.dp)
                .clip(CircleShape)
                .background(Color(0xFF39FF88)),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Color(0xFF7BD88F), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Text(body, color = Color(0xFF9A9A9A), fontSize = 11.sp, lineHeight = 15.sp)
        }
    }
}

/**
 * Три главных числа ядра: записи, связи, узлы. Считаются из живых MCP-вызовов,
 * а не из подписей карты: карта рисует срез в 200 рёбер, и её «202 узла» —
 * это не размер памяти. Ошибка показывается текстом, а не нулями: ноль —
 * это утверждение «пусто», а не «не удалось спросить».
 */
@Composable
private fun CoreHero(refreshKey: Int) {
    var stats by remember { mutableStateOf<MemoryWire.Stats?>(null) }
    var graph by remember { mutableStateOf<MemoryWire.Graph?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(refreshKey) {
        val result =
            withContext(Dispatchers.IO) {
                runCatching {
                    MemoryTools.stats().getOrThrow() to MemoryTools.coreGraph().getOrThrow()
                }
            }
        result
            .onSuccess { (s, g) ->
                stats = s
                graph = g
                error = null
            }
            .onFailure { error = it.message ?: "память недоступна" }
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 6.dp)) {
        HeroTile("Записи", stats?.memories, Color(0xFF7BD88F), Modifier.weight(1f))
        Spacer(Modifier.width(6.dp))
        HeroTile("Связи", stats?.edges, Color(0xFF6FA8FF), Modifier.weight(1f))
        Spacer(Modifier.width(6.dp))
        HeroTile("Узлы", graph?.totalNodes, Color(0xFFFFC107), Modifier.weight(1f))
    }
    error?.let {
        Text(
            "Память недоступна: $it",
            color = Color(0xFFFF6F5A),
            fontSize = 11.sp,
            modifier = Modifier.padding(bottom = 4.dp),
        )
    }
}

@Composable
private fun HeroTile(
    label: String,
    value: Int?,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF191919))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(
            text = value?.toString() ?: "…",
            color = color,
            fontSize = 19.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(text = label, color = Color(0xFF8A8A8A), fontSize = 10.sp)
    }
}
