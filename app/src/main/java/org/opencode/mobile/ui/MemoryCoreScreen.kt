@file:Suppress("MagicNumber")

package org.opencode.mobile.ui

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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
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
 * Ядро памяти как изометрический куб из 3×3×3 вокселей. У каждого вокселя
 * свой ритм и свой период: он выдвигается из центра и возвращается тогда,
 * когда ему выпало, поэтому картинка не читается как один общий цикл.
 * Раз в ~18 с все воксели сходятся в идеальный куб и снова расползаются,
 * а вылетающий воксель вспыхивает ярче. Рисуется кодом, а не гифкой —
 * масштабируется без мыла и берёт цвет из палитры экрана.
 */
@Composable
private fun CoreCube(modifier: Modifier = Modifier) {
    // Живые часы кадра вместо бесконечного tween: у вокселей разные периоды,
    // и привязанная к одному циклу анимация выглядела бы строем.
    var time by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var start = 0L
        while (true) {
            withFrameNanos { frame ->
                if (start == 0L) start = frame
                time = (frame - start) / 1_000_000_000f
            }
        }
    }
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
            // Четыре независимых «случайных» числа на воксель: период, сдвиг,
            // дальность и длительность вылета. Периоды несоизмеримы, поэтому
            // общего такта не слышно.
            val seedA = (i * 0.6180339f) % 1f
            val seedB = (i * 0.7548776f) % 1f
            val seedC = (i * 0.4142135f) % 1f
            val seedD = (i * 0.2718281f) % 1f
            val period = 3.0f + seedA * 5.0f
            val phase = (time / period + seedB) % 1f
            val window = 0.14f + seedD * 0.12f
            val pulse = if (phase < window) sin(phase / window * Math.PI.toFloat()) else 0f

            // Редкий общий «сбор»: раз в ~18 с все воксели плавно съезжаются
            // в идеальный куб, держатся собранными и снова расползаются.
            val gatherPeriod = 18f
            val gp = (time / gatherPeriod) % 1f
            val gather = when {
                gp < 0.04f -> smooth01(gp / 0.04f)
                gp < 0.08f -> 1f
                gp < 0.12f -> 1f - smooth01((gp - 0.08f) / 0.04f)
                else -> 0f
            }
            val livePulse = pulse * (1f - gather)

            val travel = livePulse * half * (0.45f + seedC * 1.15f)
            val layer = (gx + gz) / (2f * (grid - 1))
            val baseColor = lerp(Color(0xFF39FF88), Color(0xFF00E5FF), layer * 0.45f)
            // Вылетевший воксель вспыхивает ярче и чуть выбеливается к белому.
            val flash = livePulse
            val color = lerp(baseColor, Color(0xFFEFFFFF), flash * 0.55f)
            val alpha = ((0.55f + 0.45f * layer) * (1f + flash * 0.35f)).coerceAtMost(1f)
            drawCubeCell(
                centerX = baseX + dirX * travel,
                centerY = baseY + dirY * travel,
                half = half * 0.94f,
                color = color,
                alpha = alpha,
            )
        }
    }
}

/** Плавный шаг 0..1 для мягкого входа/выхода общего «сбора». */
private fun smooth01(t: Float): Float {
    val x = t.coerceIn(0f, 1f)
    return x * x * (3f - 2f * x)
}

/** Один воксель куба: три видимые грани, почти прозрачная заливка и светящиеся рёбра. */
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
