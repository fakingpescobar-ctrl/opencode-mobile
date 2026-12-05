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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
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
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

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
 * Полноэкранная карточка ядра памяти, открывается иконкой чипа памяти в шапке чата.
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
                CoreCube(Modifier.fillMaxWidth().height(210.dp))
                CoreDescription()
                CoreHero(refreshKey)
                MemoryCorePanel(context, refreshKey, ggufDl, startGgufDownload)
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/**
 * Ядро памяти как изометрический куб из 3×3×3 вокселей: стоит собранным,
 * потом воксели выдвигаются из центра вразнобой — у каждого своя задержка,
 * поэтому куб распадается не разом, — и так же вперемешку собирается обратно.
 * Рисуется кодом, а не гифкой: масштабируется без мыла и берёт цвет из палитры.
 */
@Composable
private fun CoreCube(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "memory-core-cube")
    val phase by
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(durationMillis = 9000, easing = LinearEasing)),
            label = "cube-phase",
        )
    Canvas(modifier) {
        val grid = 3
        val middle = (grid - 1) / 2f
        val half = min(size.width / 8.0f, size.height / 8.8f)
        // От дальних вокселей к ближним: иначе заливка передних граней съедает
        // рёбра тех, что стоят за ними.
        val order =
            (0 until grid * grid * grid).sortedBy { i ->
                i / (grid * grid) + (i / grid) % grid + i % grid
            }
        order.forEach { i ->
            val gx = i / (grid * grid)
            val gy = (i / grid) % grid
            val gz = i % grid
            val dx = gx - middle
            val dy = gy - middle
            val dz = gz - middle
            val baseX = center.x + (dx - dz) * 0.866f * half
            val baseY = center.y + ((dx + dz) * 0.5f - dy) * half
            var dirX = (dx - dz) * 0.866f
            var dirY = (dx + dz) * 0.5f - dy
            val dirLength = sqrt(dirX * dirX + dirY * dirY)
            if (dirLength < 0.01f) {
                // Центральной ячейке направление разлёта достаётся по индексу.
                val angle = i * 2.399f
                dirX = cos(angle)
                dirY = sin(angle)
            } else {
                dirX /= dirLength
                dirY /= dirLength
            }
            val wobble = (i * 0.618f) % 1f
            // Своя задержка у каждого вокселя: куб распадается и собирается
            // не строем, а вразнобой, в случайном порядке.
            val delay = ((i * 0.7548776f) % 1f) * 0.16f
            val burst = scatterAmount((phase - delay + 1f) % 1f)
            val travel = burst * half * (0.7f + wobble * 0.6f)
            val layer = (gx + gz) / (2f * (grid - 1))
            drawCubeCell(
                centerX = baseX + dirX * travel,
                centerY = baseY + dirY * travel,
                half = half * 0.94f,
                color = lerp(Color(0xFF39FF88), Color(0xFF00E5FF), layer * 0.45f),
                alpha = (0.55f + 0.45f * layer) * (1f - burst * 0.25f),
            )
        }
    }
}

/** Насколько куб разлетелся: 0 — собран, 1 — ячейки на максимуме разлёта. */
private fun scatterAmount(phase: Float): Float =
    when {
        phase < 0.28f -> 0f
        phase < 0.50f -> easeOut((phase - 0.28f) / 0.22f)
        phase < 0.70f -> 1f
        phase < 0.88f -> 1f - easeInOut((phase - 0.70f) / 0.18f)
        else -> 0f
    }

private fun easeOut(t: Float): Float = 1f - (1f - t) * (1f - t)

private fun easeInOut(t: Float): Float = t * t * (3f - 2f * t)

/** Одна ячейка куба: три видимые грани, почти прозрачная заливка и светящиеся рёбра. */
private fun DrawScope.drawCubeCell(
    centerX: Float,
    centerY: Float,
    half: Float,
    color: Color,
    alpha: Float,
) {
    val w = 0.866f * half
    val path =
        Path().apply {
            moveTo(centerX, centerY - half)
            lineTo(centerX + w, centerY - half * 0.5f)
            lineTo(centerX, centerY)
            lineTo(centerX - w, centerY - half * 0.5f)
            close()
            moveTo(centerX - w, centerY - half * 0.5f)
            lineTo(centerX, centerY)
            lineTo(centerX, centerY + half)
            lineTo(centerX - w, centerY + half * 0.5f)
            close()
            moveTo(centerX + w, centerY - half * 0.5f)
            lineTo(centerX, centerY)
            lineTo(centerX, centerY + half)
            lineTo(centerX + w, centerY + half * 0.5f)
            close()
        }
    drawPath(path, color.copy(alpha = alpha * 0.06f))
    drawPath(path, color.copy(alpha = alpha * 0.14f), style = Stroke(width = half * 0.30f))
    drawPath(path, color.copy(alpha = alpha * 0.85f), style = Stroke(width = half * 0.06f))
}

/**
 * Полное описание ядра на всю ширину экрана: что это и чем полезно. Настройки
 * идут ниже — сначала человек понимает, что открыл, потом крутит тумблеры.
 */
@Composable
private fun CoreDescription() {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp)) {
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
