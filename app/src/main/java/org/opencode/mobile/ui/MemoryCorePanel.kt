@file:Suppress("MagicNumber", "TooManyFunctions")

package org.opencode.mobile.ui

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.opencode.mobile.engine.GgufCatalog
import org.opencode.mobile.engine.GgufModel
import org.opencode.mobile.engine.GgufStore
import org.opencode.mobile.server.MemoryTools
import org.opencode.mobile.server.MemoryWire
import org.opencode.mobile.server.Workspace
import java.io.File

/**
 * Пульт ядра памяти: карточка с вложенными [DiagSection], внутри — всё, что
 * относится к памяти. Раньше загрузчик GGUF и список записей были двумя
 * соседними секциями диагностики; человек искал «память», а находил «модели
 * LLM» и не понимал, где собственно управлять ядром. Теперь одна точка входа,
 * и открывается она иконкой чипа памяти в шапке чата ([MemoryCoreScreen]).
 *
 * Содержимое раскрывается вложенными [DiagSection], каждая из которых сама
 * запоминает открытое состояние — можно оставить открытой только нужную.
 * Ничего не хардкодим: список инструментов спрашиваем у живого сервера,
 * готовность моделей — из маркеров, статистику — из MCP-вызовов.
 */
@Composable
internal fun MemoryCorePanel(
    context: Context,
    refreshKey: Int,
    ggufState: GgufDownloadState,
    onGgufDownload: (GgufModel) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        // Правила агента лежат рядом с ядром памяти не случайно: именно они
        // определяют, что агент читает перед работой и пишет после правки. Раньше
        // человек не видел файл вообще и просил «написать правило» в чат; теперь
        // путь и редактор доступны прямо в диагностике.
        DiagSection("Правила агента (AGENTS.md)", DiagTone.IDLE) {
            AgentRulesSection(context)
        }
        DiagSection("Состояние ядра", DiagTone.IDLE) {
            CoreStatusSection(refreshKey)
        }
        DiagSection("Обзор памяти (L0/L1)", DiagTone.IDLE) {
            OutlineSection(refreshKey)
        }
        DiagSection("Срез памяти (Resources/Memories/Skills)", DiagTone.IDLE) {
            StateSection(refreshKey)
        }
        DiagSection("Очередь staged (ждут approve)", DiagTone.IDLE) {
            StagedSection(refreshKey)
        }
        DiagSection("LLM-сопроцессор", DiagTone.IDLE) {
            LlmSection(refreshKey)
        }
        DiagSection("Инструменты и вызовы", DiagTone.IDLE) {
            CoreToolsSection(refreshKey)
        }
        DiagSection("Модели LLM (GGUF)", DiagTone.IDLE) {
            GgufModelRows(context, refreshKey, ggufState, onGgufDownload)
        }
        DiagSection("Записи и удаление", DiagTone.IDLE) {
            memorySection()
        }
        DiagSection("Технические детали", DiagTone.IDLE) {
            CoreTechSection()
        }
    }
}

/**
 * Правила агента в корне рабочей папки. Это не «ещё один текст для справки»:
 * [AGENTS.md] подхватывается opencode при старте сессии, поэтому человек может
 * прямо здесь дописать своё правило или поправить моё — без ADB и без просьбы
 * «напиши мне правило в чате». Файл не подменяется шаблоном: если его нет,
 * шаблон только показывается в редакторе и создаётся по кнопке «Сохранить».
 */
@Suppress("LongMethod")
@Composable
internal fun AgentRulesSection(context: Context) {
    val file = remember { File(Workspace.resolve(context), AGENTS_FILE_NAME) }
    var text by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloadKey by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(file.absolutePath, reloadKey) {
        val result =
            withContext(Dispatchers.IO) {
                runCatching {
                    val exists = file.isFile
                    RulesFile(
                        text = if (exists) file.readText() else AGENTS_TEMPLATE,
                        exists = exists,
                        bytes = if (exists) file.length() else 0L,
                    )
                }
            }
        result
            .onSuccess { loaded ->
                text = loaded.text
                error = null
                note =
                    if (loaded.exists) {
                        "${file.absolutePath} · ${fmtBytes(loaded.bytes)}"
                    } else {
                        "файла ещё нет — сохрани, чтобы создать"
                    }
            }
            .onFailure { error = "Не удалось прочитать: ${it.message ?: "ошибка"}" }
    }

    fun save() {
        val value = draft
        scope.launch {
            val result =
                withContext(Dispatchers.IO) {
                    runCatching {
                        file.parentFile?.mkdirs()
                        file.writeText(value)
                        file.length()
                    }
                }
            result
                .onSuccess { bytes ->
                    text = value
                    editing = false
                    error = null
                    note = "Сохранено: ${file.absolutePath} · ${fmtBytes(bytes)}"
                    reloadKey++
                }
                .onFailure { error = "Не удалось сохранить: ${it.message ?: "ошибка"}" }
        }
    }

    InfoRow(
        "Зачем",
        "AGENTS.md — стартовые инструкции агента: как читать память, вести журнал " +
            "и собирать APK. Файл читается новой сессией: после сохранения открой новый " +
            "чат или попроси агента перечитать его. Свои правила можно добавлять, мои — " +
            "менять; не удаляй блок «Память — это мой мозг».",
    )
    note?.let { InfoRow("Файл", it, Color(0xFF7BD88F)) }
    error?.let { InfoRow("Ошибка", it, Color(0xFFFF6F5A)) }
    downloadButton("Открыть редактор AGENTS.md") {
        draft = text ?: AGENTS_TEMPLATE
        editing = true
    }
    downloadButton("Перечитать файл") { reloadKey++ }

    if (editing) {
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("AGENTS.md — правила агента", color = MoltAccent, fontSize = 14.sp) },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        "Путь: ${file.absolutePath}",
                        color = MoltIdle,
                        fontSize = 11.sp,
                    )
                    Text(
                        "Сохраняется на телефоне. Изменения подхватываются новой сессией " +
                            "агента; текущий чат их не перечитывает сам.",
                        color = MoltIdle,
                        fontSize = 11.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        textStyle = TextStyle(color = MoltValue, fontSize = 12.sp, lineHeight = 16.sp),
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 180.dp, max = 360.dp)
                                .verticalScroll(rememberScrollState()),
                    )
                    error?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, color = Color(0xFFFF6F5A), fontSize = 11.sp)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { save() }) { Text("Сохранить") } },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("Отмена") } },
        )
    }
}

/** Шаблон для рабочей папки без AGENTS.md: создаётся только по «Сохранить». */
private const val AGENTS_FILE_NAME = "AGENTS.md"
private const val AGENTS_TEMPLATE =
    "# Правила агента\n\n" +
        "## Память — это мой мозг\n\n" +
        "В начале любой нетривиальной задачи вызывай memory_pack и читай " +
        "MOBILE_AGENT/СОСТОЯНИЕ.md, ЖУРНАЛ.md, ХАРНЕС.md. " +
        "После правки сразу пиши в журнал, состояние и ядро памяти.\n\n" +
        "## Дополнительные правила пользователя\n\n" +
        "Пиши сюда свои пожелания простыми словами: что агент делает сам, " +
        "чего не делает, и в каком виде отвечает.\n"

private data class RulesFile(
    val text: String,
    val exists: Boolean,
    val bytes: Long,
)

/** Живые счётчики индекса плюс интерактивная карта связей. */
@Composable
private fun CoreStatusSection(refreshKey: Int) {
    var index by remember { mutableStateOf<org.opencode.mobile.server.MemoryWire.Index?>(null) }
    var indexError by remember { mutableStateOf<String?>(null) }
    var graph by remember { mutableStateOf<org.opencode.mobile.server.MemoryWire.Graph?>(null) }
    var graphNote by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun reload() {
        index = null
        indexError = null
        graph = null
        graphNote = null
        scope.launch {
            val idx = withContext(Dispatchers.IO) { MemoryTools.coreIndex() }
            index = idx.getOrNull()
            indexError = idx.exceptionOrNull()?.message
            val gr = withContext(Dispatchers.IO) { MemoryTools.coreGraph() }
            graph = gr.getOrNull()
            graphNote = gr.exceptionOrNull()?.message
        }
    }
    LaunchedEffect(refreshKey) { reload() }

    val current = index
    when {
        current != null -> {
            InfoRow(
                "Индекс",
                "${current.files} файлов · ${current.chunks} чанков · ${current.sources} источников",
            )
            InfoRow("Сущности", current.entities.toString())
            InfoRow("Факты", "${current.activeFacts} активных из ${current.facts}")
            InfoRow("Предложения", "${current.open} открытых из ${current.proposals}")
            InfoRow("Версия", current.indexSha.ifBlank { "—" })
            if (current.gateStatus.isNotBlank()) {
                val recall = (current.recall5 * 100).toInt()
                val p95 = kotlin.math.round(current.p95Ms * 10) / 10
                InfoRow(
                    "Гейт",
                    "${current.gateStatus} · recall5 $recall% · p95 $p95 мс",
                    if (current.gateStatus == "pass") Color(0xFF7BD88F) else Color(0xFFFFC107),
                )
            }
        }

        indexError != null -> InfoRow("Индекс", "недоступен: $indexError", Color(0xFFFF6F5A))
        else -> InfoRow("Индекс", "запрос…")
    }
    graph?.let { MemoryGraphView(it) }
    graphNote?.let { InfoRow("Граф", "недоступен: $it", Color(0xFFFF6F5A)) }
    downloadButton("Обновить состояние") { reload() }
}

/**
 * Резидентный LLM-сопроцессор: статус прогретой модели и ручная проверка
 * точечного поиска. В ответе всегда лежит детерминированный pack ядра —
 * это позволяет сравнить «было/стало» одним нажатием, не роняя агент.
 */
@Composable
private fun LlmSection(refreshKey: Int) {
    var status by remember { mutableStateOf("запрос…") }
    var searchOut by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun reload() {
        status = "запрос…"
        scope.launch {
            status =
                withContext(Dispatchers.IO) {
                    MemoryTools.llmStatus().fold(
                        onSuccess = { compactJson(it) },
                        onFailure = { "недоступно: ${it.message}" },
                    )
                }
        }
    }
    LaunchedEffect(refreshKey) { reload() }

    InfoRow("Модель", status)
    InfoRow("Когда вызывается", "только при низкой уверенности ядра; у агента " +
        "обычный путь — детерминированный pack за ~10 мс")
    downloadButton("Обновить статус LLM") { reload() }
    downloadButton("Проверить поиск (LLM + pack ядра)") {
        if (busy) return@downloadButton
        busy = true
        searchOut = "считаю…"
        scope.launch {
            searchOut =
                withContext(Dispatchers.IO) {
                    MemoryTools.llmSearch("куда агент пишет отчёт и как устроена память").fold(
                        onSuccess = { compactJson(it) },
                        onFailure = { "ошибка: ${it.message}" },
                    )
                }
            busy = false
        }
    }
    searchOut?.let { InfoRow("Поиск", it.take(PREVIEW) + if (it.length > PREVIEW) "…" else "") }
}

/** Список инструментов приходит из `tools/list`, а не из константы в Kotlin. */
@Composable
@Suppress("LongMethod")
private fun CoreToolsSection(refreshKey: Int) {
    var tools by remember { mutableStateOf<List<String>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var packOut by remember { mutableStateOf<String?>(null) }
    var benchOut by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun reload() {
        error = null
        scope.launch {
            val r = withContext(Dispatchers.IO) { MemoryTools.coreTools() }
            tools = r.getOrElse { emptyList() }
            error = r.exceptionOrNull()?.message
        }
    }
    LaunchedEffect(refreshKey) { reload() }

    InfoRow("Всего memory_*", tools.size.toString(), if (tools.isEmpty()) Color(0xFFFF6F5A) else Color(0xFF7BD88F))
    if (tools.isEmpty() && error != null) {
        InfoRow("Ошибка", error.orEmpty(), Color(0xFFFF6F5A))
    } else {
        tools.forEach { InfoRow(it, "доступен", Color(0xFF7BD88F)) }
    }
    downloadButton("Обновить список") { reload() }

    downloadButton("Проверить пак (memory_pack, 1024 токена)") {
        if (busy) return@downloadButton
        busy = true
        packOut = "считаю…"
        scope.launch {
            packOut =
                withContext(Dispatchers.IO) {
                    MemoryTools.corePack("архитектура ядра памяти").fold(
                        onSuccess = { compactJson(it) },
                        onFailure = { "ошибка: ${it.message}" },
                    )
                }
            busy = false
        }
    }
    packOut?.let { InfoRow("Пак", it.take(PREVIEW) + if (it.length > PREVIEW) "…" else "") }

    downloadButton("Быстрый бенч (adaptive)") {
        if (busy) return@downloadButton
        busy = true
        benchOut = "считаю…"
        scope.launch {
            benchOut =
                withContext(Dispatchers.IO) {
                    MemoryTools.coreBench("adaptive").fold(
                        onSuccess = { compactJson(it) },
                        onFailure = { "ошибка: ${it.message}" },
                    )
                }
            busy = false
        }
    }
    benchOut?.let { InfoRow("Бенч", it.take(PREVIEW) + if (it.length > PREVIEW) "…" else "") }
}

/**
 * Список GGUF-моделей и кнопки скачивания. Готовность намеренно без хеширования
 * 400 МБ: [GgufStore.isReady] читает только маркер `.ok` и размер, а полный
 * sha256 считается один раз — сразу после закачки.
 */
@Composable
// Каждая ветка ниже — отдельное видимое состояние карточки модели (готова,
// выбрана, скачивается, ошибка). Разнести их — значит потерять цельную картину
// рядом с текстом, который пользователь читает на экране.
@Suppress("LongMethod", "CyclomaticComplexMethod")
private fun GgufModelRows(
    context: Context,
    refreshKey: Int,
    state: GgufDownloadState,
    onDownload: (GgufModel) -> Unit,
) {
    val models = remember { GgufCatalog.load(context) }
    val ready =
        remember(refreshKey, models) {
            models.associateWith { GgufStore.isReady(context, it) }
        }
    var selectedId by remember(refreshKey) { mutableStateOf(GgufStore.selectedId(context)) }
    var note by remember { mutableStateOf<String?>(null) }
    InfoRow("Зачем", "Семантический сопроцессор ядра: селектор точечного поиска и " +
        "переформулировка синонимов. Грузится при старте; чанки выбирает код, " +
        "LLM ядро не заменяет и память не трогает.")
    InfoRow("Каталог", "assets/llm/models.json (" + models.size + " моделей)")
    InfoRow("Источник", "Hugging Face · huggingface.co, точный URL и sha256 в манифесте")
    InfoRow("Рекомендована", GgufCatalog.preferred(), Color(0xFFFFC107))
    InfoRow(
        "Назначена",
        selectedId ?: "нет — выберите модель ниже",
        if (selectedId == null) Color(0xFFFF6F5A) else Color(0xFF7BD88F),
    )
    for (model in models) {
        val isReady = ready[model] == true
        val isSelected = model.id == selectedId
        val size = if (isReady) GgufStore.bytesOnDisk(context, model) else model.size
        InfoRow(
            model.id + if (isSelected) " ★" else "",
            (if (isReady) "готов · " else "нет · ") + fmtBytes(size) + " · " + model.repo + "/" + model.file,
            if (isReady) Color(0xFF7BD88F) else Color(0xFFFF6F5A),
        )
        InfoRow(
            "Назначение",
            model.purpose.ifBlank { "не указано" },
            if (isSelected) Color(0xFFFFC107) else Color(0xFF8A8A8A),
        )
        InfoRow(
            "Скорость",
            if (model.ttftMs > 0) {
                "TTFT " + model.ttftMs + " мс · " + model.decodeTs + " t/s · 24 токена " + model.total24Ms + " мс"
            } else {
                "не замеряно"
            },
        )
        InfoRow("Лицензия", model.license.ifBlank { "не указана" })
        InfoRow("Качество", model.quality.ifBlank { "не проверено" })
        if (isReady) {
            downloadButton(if (isSelected) "Назначена ✓" else "Назначить " + model.id) {
                runCatching { GgufStore.select(context, model) }
                    .onSuccess { selectedId = model.id; note = "Назначена: ${model.id}" }
                    .onFailure { note = "Не удалось назначить: ${it.message}" }
            }
        }
    }
    note?.let { InfoRow("Результат", it, Color(0xFF7BD88F)) }
    when (val dl = state) {
        is GgufDownloadState.Running -> {
            val model = GgufCatalog.byId(context, dl.model)
            InfoRow(
                "Загрузка " + dl.model,
                fmtBytes(dl.done) + " из " + fmtBytes(dl.total),
                Color(0xFFFFC107),
            )
            if (model != null) {
                InfoRow("Откуда", model.repo + "/" + model.file, Color(0xFFFFC107))
            }
        }

        is GgufDownloadState.Failed -> {
            InfoRow("Скачивание не удалось", dl.message, Color(0xFFFF6F5A))
            downloadButton("Повторить (докачка)") {
                GgufCatalog.byId(context, dl.model)?.let(onDownload)
            }
        }

        GgufDownloadState.Idle ->
            for (model in models) {
                if (ready[model] == true) continue
                downloadButton("Скачать " + model.id + " (~" + fmtBytes(model.size) + ")") {
                    onDownload(model)
                }
            }
    }
}

/**
 * Обзор памяти (L0/L1): дерево источников из `memory_outline` + компактная карта.
 * Детерминированный срез индекса, без LLM: помогает понять, что вообще лежит в памяти.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod")
@Composable
private fun OutlineSection(refreshKey: Int) {
    var depth by remember { mutableStateOf("L1") }
    var outline by remember { mutableStateOf<MemoryWire.Outline?>(null) }
    var mapText by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(setOf<String>()) }
    val scope = rememberCoroutineScope()

    fun loadOutline(targetDepth: String = depth) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            val res = withContext(Dispatchers.IO) { MemoryTools.coreOutline(depth = targetDepth, limit = 12) }
            outline = res.getOrNull()
            error = res.exceptionOrNull()?.message
            if (res.isSuccess) depth = targetDepth
            busy = false
        }
    }

    fun loadMap() {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            val res = withContext(Dispatchers.IO) { MemoryTools.coreMap(limit = 20) }
            res.onSuccess { mapText = it }.onFailure { error = it.message }
            busy = false
        }
    }

    LaunchedEffect(refreshKey) {
        if (outline != null) loadOutline(depth)
        if (mapText != null) loadMap()
    }

    InfoRow(
        "Зачем",
        "L0/L1-обзор источников памяти: что проиндексировано, какие заголовки и сущности есть. " +
            "Без обхода всех чанков; данные из memory_outline/memory_map.",
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { loadOutline("L0") }, enabled = !busy) {
            Text(if (depth == "L0" && outline != null) "L0 ✓" else "L0", fontSize = 12.sp)
        }
        TextButton(onClick = { loadOutline("L1") }, enabled = !busy) {
            Text(if (depth == "L1" && outline != null) "L1 ✓" else "L1", fontSize = 12.sp)
        }
    }
    downloadButton(if (busy) "Загружаю…" else "Загрузить обзор ($depth)") { loadOutline(depth) }
    downloadButton("Показать карту (memory_map)") { loadMap() }

    error?.let { InfoRow("Ошибка", it, Color(0xFFFF6F5A)) }

    outline?.let { o ->
        InfoRow("Источники", "${o.matched} из ${o.totalSources} · ${o.totalChunks} чанков")
        InfoRow("Версия индекса", o.indexSha.ifBlank { "—" })
        if (o.items.isEmpty()) {
            InfoRow("Обзор", "источников не найдено")
        } else {
            o.items.forEach { item ->
                OutlineSourceRow(
                    item = item,
                    expanded = expanded.contains(item.path),
                    showStructure = o.depth != "L0",
                    onToggle = {
                        expanded = if (expanded.contains(item.path)) expanded - item.path else expanded + item.path
                    },
                )
            }
        }
    }

    mapText?.let { text ->
        InfoRow("Карта", "memory_map (text)")
        Text(
            text = text.take(PREVIEW) + if (text.length > PREVIEW) "…" else "",
            color = MoltValue,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
    }
}

@Composable
private fun StateSection(refreshKey: Int) {
    var text by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun load() {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            val res = withContext(Dispatchers.IO) { MemoryTools.coreState(budget = 1200) }
            text = res.getOrNull()
            error = res.exceptionOrNull()?.message
            busy = false
        }
    }

    LaunchedEffect(refreshKey) { if (text != null) load() }

    InfoRow(
        "Зачем",
        "Живой снимок из memory_state: Resources / Memories / Skills + связи. " +
            "Это тот же вызов, что делает агент перед задачей, только глазами.",
    )
    downloadButton(if (busy) "Загружаю…" else "Загрузить срез (memory_state)") { load() }
    error?.let { InfoRow("Ошибка", it, Color(0xFFFF6F5A)) }
    text?.let {
        Text(
            text = it.take(1600) + if (it.length > 1600) "…" else "",
            color = MoltValue,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        )
    }
}

/**
 * Очередь staged: записи, которые уже собраны (memory_ingest/commit_session),
 * но памятью ещё не стали. Раньше их можно было одобрить только по id через
 * агента, а мусор чистился SQL. Здесь тот же гейт, но кнопками: approve идёт
 * через held-out gate памяти, reject пишет аудит и возвращается rollback'ом.
 */
@Suppress("LongMethod")
@Composable
private fun StagedSection(refreshKey: Int) {
    var queue by remember { mutableStateOf<MemoryWire.StagedQueue?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busyId by remember { mutableStateOf("") }
    var busyApprove by remember { mutableStateOf(true) }
    var note by remember { mutableStateOf<String?>(null) }
    var loadSeq by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()

    suspend fun reloadQueue() {
        val seq = ++loadSeq
        val res = withContext(Dispatchers.IO) { MemoryTools.stagedList() }
        // Старый ответ не должен перетереть более свежий список.
        if (seq != loadSeq) return
        queue = res.getOrNull()
        error = res.exceptionOrNull()?.message
    }

    fun load() {
        scope.launch { reloadQueue() }
    }

    fun act(
        item: MemoryWire.StagedItem,
        approve: Boolean,
    ) {
        if (busyId.isNotEmpty()) return
        busyId = item.id
        busyApprove = approve
        note = null
        error = null
        scope.launch {
            val res =
                withContext(Dispatchers.IO) {
                    if (approve) MemoryTools.stagedApprove(item.id) else MemoryTools.stagedReject(item.id)
                }
            // Сначала очередь, потом итог: иначе перезагрузка затрёт ошибку действия.
            reloadQueue()
            if (res.isSuccess) {
                note = if (approve) approveNote(res.getOrThrow()) else "Выброшено: вернётся через rollback"
            } else {
                error = res.exceptionOrNull()?.message ?: "Не удалось выполнить действие"
            }
            busyId = ""
        }
    }

    LaunchedEffect(refreshKey) { load() }

    InfoRow(
        "Зачем",
        "Черновики между агентом и памятью (memory_ingest, memory_commit_session). " +
            "Одобрение проходит held-out gate, отклонение пишет аудит staged-reject.",
    )
    StagedList(
        state =
            StagedUiState(
                queue = queue,
                error = error,
                note = note,
                busyId = busyId,
                busyApprove = busyApprove,
            ),
        onRefresh = { load() },
        onAct = { item, approve -> act(item, approve) },
    )
}

/** Состояние секции staged одним объектом: иначе у StagedList слишком много параметров. */
private data class StagedUiState(
    val queue: MemoryWire.StagedQueue?,
    val error: String?,
    val note: String?,
    val busyId: String,
    val busyApprove: Boolean,
)

/** Список очереди, статусы и кнопка обновления. Вынесен ради detekt. */
@Composable
private fun StagedList(
    state: StagedUiState,
    onRefresh: () -> Unit,
    onAct: (MemoryWire.StagedItem, Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("В очереди: ${state.queue?.total ?: "—"}", color = MoltIdle, fontSize = 11.sp)
        TextButton(onClick = onRefresh, enabled = state.busyId.isEmpty()) {
            Text("Обновить", fontSize = 12.sp)
        }
    }
    state.error?.let { InfoRow("Ошибка", it, Color(0xFFFF6F5A)) }
    state.note?.let { InfoRow("Готово", it, MoltAccent) }
    val items = state.queue?.items.orEmpty()
    if (state.queue != null && items.isEmpty()) InfoRow("Очередь", "пуста: одобрять нечего")
    items.forEach { item ->
        StagedRow(item, state.busyId, state.busyApprove, onAct)
    }
}

/** Одна строка очереди: метаданные, превью и две кнопки. Вынесена ради detekt. */
@Composable
private fun StagedRow(
    item: MemoryWire.StagedItem,
    busyId: String,
    busyApprove: Boolean,
    onAct: (MemoryWire.StagedItem, Boolean) -> Unit,
) {
    val busy = busyId == item.id
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(item.kind.uppercase(), color = MoltAccent, fontSize = 10.sp)
            Text(
                item.project.ifBlank { "без проекта" },
                color = MoltIdle,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text("${item.chars} симв", color = MoltIdle, fontSize = 10.sp)
        }
        Text(
            item.preview.ifBlank { item.id },
            color = MoltValue,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        )
        if (item.tags.isNotBlank()) {
            Text(
                "#" + item.tags.replace(",", " #"),
                color = MoltIdle,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { onAct(item, true) }, enabled = busyId.isEmpty()) {
                Text(if (busy && busyApprove) "…" else "Одобрить", fontSize = 12.sp)
            }
            TextButton(onClick = { onAct(item, false) }, enabled = busyId.isEmpty()) {
                Text(if (busy && !busyApprove) "…" else "Выбросить", fontSize = 12.sp, color = Color(0xFFFF6F5A))
            }
        }
    }
}

/**
 * Итог approve без вранья: held-out gate возвращается в ответе, и «Одобрено»
 * при `gate: FAIL` читалось бы как успех, хотя метрика просела.
 */
private fun approveNote(raw: String): String {
    val json = runCatching { JSONObject(raw) }.getOrNull()
    val gate = json?.optJSONObject("gate")
    val status = gate?.optString("status").orEmpty()
    return when {
        json == null -> "Одобрено · ответ не JSON"
        gate == null -> "Одобрено · ответ без gate"
        status.isBlank() -> "Одобрено · gate без статуса"
        else -> "Одобрено · gate: $status"
    }
}

@Suppress("LongMethod")
@Composable
private fun OutlineSourceRow(
    item: MemoryWire.OutlineItem,
    expanded: Boolean,
    showStructure: Boolean,
    onToggle: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .clickable(onClick = onToggle),
    ) {
        Text(
            text = (if (expanded) "▾ " else "▸ ") + item.path,
            color = Color(0xFFE6E6E6),
            fontSize = 12.sp,
            maxLines = if (expanded) 4 else 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = "[${item.kind}] · ${item.chunks} чанков" +
                if (item.memoryLinks > 0) " · связей: ${item.memoryLinks}" else "",
            color = Color(0xFF8A8A8A),
            fontSize = 10.sp,
            modifier = Modifier.padding(start = 14.dp, top = 2.dp),
        )
        if (expanded) {
            if (item.uri.isNotBlank()) {
                Text(
                    text = item.uri,
                    color = Color(0xFF9CDCFE),
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    modifier = Modifier.padding(start = 14.dp, top = 4.dp),
                )
            }
            if (item.keys.isNotEmpty()) {
                Text(
                    text = "keys: ${item.keys.joinToString(", ")}",
                    color = Color(0xFFB0C4DE),
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    modifier = Modifier.padding(start = 14.dp, top = 4.dp),
                )
            }
            if (showStructure && item.headings.isNotEmpty()) {
                Text(
                    text = "headings:",
                    color = MoltIdle,
                    fontSize = 10.sp,
                    modifier = Modifier.padding(start = 14.dp, top = 4.dp),
                )
                item.headings.take(8).forEach { h ->
                    Text(
                        text = "• $h",
                        color = MoltValue,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        modifier = Modifier.padding(start = 22.dp),
                    )
                }
            }
            if (showStructure && item.entities.isNotEmpty()) {
                Text(
                    text = "entities: ${item.entities.take(8).joinToString(", ") { e -> "${e.kind}:${e.name}" }}",
                    color = Color(0xFFFFD08A),
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    modifier = Modifier.padding(start = 14.dp, top = 4.dp),
                )
            }
            if (!showStructure) {
                Text(
                    text = item.l0.ifBlank { "(нет L0)" },
                    color = MoltValue,
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    modifier = Modifier.padding(start = 14.dp, top = 4.dp),
                )
            }
        }
    }
}

/** Не меняющиеся руками факты: пути, порт, whence модели. */
@Composable
private fun CoreTechSection() {
    InfoRow("Транспорт", "JSON-RPC 2.0, 127.0.0.1:4199/mcp, bearer из-environment")
    InfoRow("Каталог моделей", "assets/llm/models.json → " + GgufCatalog.preferred())
    InfoRow("Куда кладём GGUF", "files/musl/ рядом с libllama-bench.so, в APK модели нет")
    InfoRow("Выбор рантайма", "files/musl/active-model.json — читает сопроцессор, не UI")
    InfoRow("Безопасность", "sha256 + размер до маркера .ok; при расхождении файл удаляется")
    Text(
        "Управление записями выше использует MemoryTools: удаление настоящее, " +
            "поэтому перед ним всегда диалог подтверждения.",
        color = Color(0xFF8A8A8A),
        fontSize = 11.sp,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
}

/** JSON в одну строку для InfoRow, чтобы ответ MCP не ломал вёрстку. */
private fun compactJson(raw: String): String =
    raw
        .lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString(" ")
        .ifEmpty { "(пустой ответ)" }

private const val PREVIEW = 400
