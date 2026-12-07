package org.opencode.mobile.server

import org.json.JSONObject

/**
 * Формы JSON-RPC локальной памяти: конверт `tools/call` -> текст -> запись.
 *
 * Почему это отдельный объект, а не разбор на месте в UI. Любой отказ памяти
 * приходит с одним и тем же HTTP 200, и разница только внутри тела: ошибка
 * JSON-RPC в корне, `result.isError` в результате инструмента и, наконец,
 * обычный `result.content[0].text`. Секция диагностики, которая разбирает это
 * сама, проверяется только руками на устройстве, а «пустая память» и
 * «сломанный разбор» выглядят на экране одинаково - пустым списком. Здесь
 * разбор чистый (ни сети, ни Android), поэтому покрыт JVM-тестами
 * [MemoryWireTest].
 */
@Suppress("TooManyFunctions")
internal object MemoryWire {
    /** Одна запись в том виде, в каком её отдаёт `local_memory_list`. */
    data class Record(
        val id: String,
        val content: String,
        val type: String,
        val project: String,
        val tags: String,
        val created: Long,
        val trust: String,
        val superseded: Boolean,
    )

    /** Счётчики из `local_memory_stats`. */
    data class Stats(
        val memories: Int,
        val edges: Int,
        val superseded: Int,
        val autoApplyable: Int,
        val needsHuman: Int,
    )

    /** Одно ребро графа из `memory_graph`: узел → узел, тип связи. */
    data class Edge(
        val from: String,
        val to: String,
        val relation: String,
    )

    /**
     * Снимок графа: срез для карты и полные счётчики.
     *
     * [edges] — только первые `limit` рёбер, их рисует 3D-карта. [totalEdges] и
     * [totalNodes] — сколько всего в памяти. Без них подпись «связей 200»
     * читалась как «в памяти всего 200 связей», хотя это лимит отрисовки.
     */
    data class Graph(
        val edges: List<Edge>,
        val totalNodes: Int,
        val totalEdges: Int,
    )

    /** Сводка индекса из `memory_index_stats`: файлы, чанки, факты и гейт. */
    data class Index(
        val files: Int,
        val chunks: Int,
        val sources: Int,
        val entities: Int,
        val facts: Int,
        val activeFacts: Int,
        val proposals: Int,
        val open: Int,
        val indexSha: String,
        val gateStatus: String,
        val recall5: Double,
        val p95Ms: Double,
    )

    /** Один элемент outline (L0/L1): источник с заголовками/сущностями. */
    data class OutlineEntity(
        val kind: String,
        val name: String,
    )

    data class OutlineItem(
        val uri: String,
        val path: String,
        val kind: String,
        val chunks: Int,
        val keys: List<String>,
        val l0: String,
        val headings: List<String>,
        val entities: List<OutlineEntity>,
        val memoryLinks: Int,
    )

    /** Результат `memory_outline`: дерево источников памяти для обзора. */
    data class Outline(
        val depth: String,
        val totalSources: Int,
        val totalChunks: Int,
        val matched: Int,
        val indexSha: String,
        val items: List<OutlineItem>,
        val text: String,
    )

    private const val CONTENT = "content"
    private const val TEXT = "text"
    private const val NOT_JSON = "ответ памяти - не JSON"

    /** Одна запись очереди staged: ещё не память, но уже не черновик. */
    data class StagedItem(
        val id: String,
        val kind: String,
        val project: String,
        val tags: String,
        val provenance: String,
        val reason: String,
        val at: Long,
        val chars: Int,
        val preview: String,
        val autoApplyable: Boolean,
    )

    /** Очередь целиком: total считает сервер, items — видимый срез. */
    data class StagedQueue(
        val total: Int,
        val items: List<StagedItem>,
    )

    /** Тело запроса `tools/call` для одного инструмента. */
    fun call(
        name: String,
        args: JSONObject = JSONObject(),
        id: Int = 1,
    ): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", name).put("arguments", args))
            .toString()

    /**
     * Достаёт текст ответа инструмента из конверта.
     *
     * Отказ инструмента - это НЕ пустой результат: `isError` без текста всё
     * равно бросает, иначе UI показал бы «записей нет» там, где память
     * отказалась отвечать.
     */
    fun toolText(body: String): String {
        val envelope = envelope(parse(body))
        val items = envelope.optJSONArray(CONTENT)
        val frame = items?.optJSONObject(0)
        val text = frame?.optString(TEXT).orEmpty()
        val failed = envelope.optBoolean("isError")
        val reason = text.ifBlank { "ошибка памяти" }
        check(!failed) { reason }
        return text
    }

    /** Список записей из ответа `local_memory_list`. */
    fun records(text: String): List<Record> {
        val array = parse(text).optJSONArray("memories") ?: return emptyList()
        return (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let(::record) }
    }

    /** Счётчики из ответа `local_memory_stats`. */
    fun stats(text: String): Stats {
        val root = parse(text)
        return Stats(
            memories = root.optInt("memories"),
            edges = root.optInt("edges"),
            superseded = root.optInt("superseded"),
            autoApplyable = root.optInt("auto_applyable"),
            needsHuman = root.optInt("needs_human"),
        )
    }

    /** Снимок графа: рёбра среза плюс полные счётчики узлов и связей. */
    fun graph(text: String): Graph {
        val root = parse(text)
        val edges = edgeList(root)
        val nodes = HashSet<String>()
        for (e in edges) {
            nodes.add(e.from)
            nodes.add(e.to)
        }
        return Graph(
            edges = edges,
            // Старый сервер полей не присылает — тогда честная граница = срез.
            totalNodes = root.optInt("total_nodes", nodes.size),
            totalEdges = root.optInt("total_edges", edges.size),
        )
    }

    /** Сводка индекса из ответа `memory_index_stats`. */
    fun index(text: String): Index {
        val root = parse(text)
        val gate = root.optJSONObject("gate")
        return Index(
            files = root.optInt("files"),
            chunks = root.optInt("chunks"),
            sources = root.optInt("sources"),
            entities = root.optInt("entities"),
            facts = root.optInt("facts"),
            activeFacts = root.optInt("active_facts"),
            proposals = root.optInt("proposals"),
            open = root.optInt("open"),
            indexSha = root.optString("index_sha"),
            gateStatus = gate?.optString("status").orEmpty(),
            recall5 = gate?.optDouble("recall5", 0.0) ?: 0.0,
            p95Ms = gate?.optDouble("p95_ms", 0.0) ?: 0.0,
        )
    }

    /** Обзор источников из ответа `memory_outline`. */
    fun outline(text: String): Outline {
        val root = parse(text)
        val array = root.optJSONArray("items")
        val items =
            if (array == null) {
                emptyList()
            } else {
                (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let(::outlineItem) }
            }
        return Outline(
            depth = root.optString("depth", "L1"),
            totalSources = root.optInt("totalSources"),
            totalChunks = root.optInt("totalChunks"),
            matched = root.optInt("matched", items.size),
            indexSha = root.optString("index_sha"),
            items = items,
            text = root.optString("text"),
        )
    }

    /** Компактная карта из `memory_map` (text=true): сервер отдаёт поле text. */
    fun mapText(text: String): String {
        val root = parse(text)
        val body = root.optString("text")
        return if (body.isNotBlank()) body else text
    }

    /** Снимок `memory_state`: отдаём компактный text (Resources/Memories/Skills). */
    fun stateText(text: String): String {
        val root = parse(text)
        val body = root.optString("text")
        return if (body.isNotBlank()) body else text
    }

    /** Очередь staged из `memory_staged_list`: что ждёт approve. */
    fun staged(text: String): StagedQueue {
        val root = parse(text)
        val array = root.optJSONArray("items") ?: return StagedQueue(root.optInt("total"), emptyList())
        val items =
            (0 until array.length())
                .mapNotNull { index ->
                    array.optJSONObject(index)?.let { row ->
                        StagedItem(
                            id = row.optString("id"),
                            kind = row.optString("kind", "doc"),
                            project = row.optString("project"),
                            tags = row.optString("tags"),
                            provenance = row.optString("provenance"),
                            reason = row.optString("reason"),
                            at = row.optLong("at"),
                            chars = row.optInt("chars"),
                            preview = row.optString("preview"),
                            autoApplyable = row.optBoolean("auto_applyable"),
                        )
                    }
                }
                .filter { it.id.isNotBlank() }
        return StagedQueue(total = root.optInt("total", items.size), items = items)
    }

    private fun outlineItem(row: JSONObject): OutlineItem {
        val keys = stringList(row.optJSONArray("keys"))
        val headings = stringList(row.optJSONArray("headings"))
        val entities =
            row.optJSONArray("entities")?.let { array ->
                (0 until array.length()).mapNotNull { i ->
                    val e = array.optJSONObject(i) ?: return@mapNotNull null
                    val name = e.optString("name")
                    if (name.isBlank()) return@mapNotNull null
                    OutlineEntity(kind = e.optString("kind"), name = name)
                }
            } ?: emptyList()
        return OutlineItem(
            uri = row.optString("uri"),
            path = row.optString("path"),
            kind = row.optString("kind"),
            chunks = row.optInt("chunks"),
            keys = keys,
            l0 = row.optString("l0"),
            headings = headings,
            entities = entities,
            memoryLinks = row.optInt("memory_links"),
        )
    }

    private fun stringList(array: org.json.JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length())
            .mapNotNull { i -> array.optString(i).takeIf { it.isNotBlank() } }
    }

    private fun edgeList(root: JSONObject): List<Edge> {
        val array = root.optJSONArray("edges") ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { row ->
                Edge(
                    from = row.optString("from"),
                    to = row.optString("to"),
                    relation = row.optString("relation").ifBlank { "related" },
                )
            }
        }.filter { it.from.isNotBlank() && it.to.isNotBlank() }
    }

    private fun envelope(root: JSONObject): JSONObject {
        root.optJSONObject("error")?.let { error(it.optString("message", "ошибка памяти")) }
        return checkNotNull(root.optJSONObject("result")) { "в ответе памяти нет result" }
    }

    private fun record(row: JSONObject): Record =
        Record(
            id = row.optString("id"),
            content = row.optString(CONTENT),
            type = row.optString("type"),
            project = row.optString("project"),
            tags = row.optString("tags"),
            created = row.optLong("created"),
            trust = row.optString("trust"),
            // Вытесненная запись приходит двумя признаками: числом superseded и
            // идентификатором замены. Верю обоим: сервер может прислать только один.
            superseded = row.optInt("superseded") == 1 || row.optString("superseded_by").isNotEmpty(),
        )

    private fun parse(text: String): JSONObject =
        runCatching { JSONObject(text) }.getOrElse { throw IllegalStateException("$NOT_JSON: ${it.message}") }
}
