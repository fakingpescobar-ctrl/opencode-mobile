@file:Suppress("MagicNumber")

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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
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
                        text = "Ядро памяти",
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "SQLite · FTS5 · граф · записи агента",
                        color = Color(0xFF8A8A8A),
                        fontSize = 11.sp,
                    )
                }
                Box(
                    Modifier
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
                CoreHero(refreshKey)
                MemoryCorePanel(context, refreshKey, ggufDl, startGgufDownload)
                Spacer(Modifier.height(24.dp))
            }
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
