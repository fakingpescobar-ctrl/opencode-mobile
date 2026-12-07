package org.opencode.mobile.server

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Формы ответов локальной памяти: конверт `tools/call`, список записей, счётчики.
 *
 * Проверяемость здесь не косметика. Отказы памяти приходят с HTTP 200, и
 * разница только в теле; ошибка разбора выглядит на экране диагностики ровно
 * как «память пуста». Значит без этих тестов «кнопка забыть не удаляет» или
 * «список всегда пустой» ловятся только глазами на устройстве - и, скорее
 * всего, не ловятся вовсе.
 *
 * Тесты чистые: ни сети, ни Android, только строки, которые сервер реально
 * отдаёт (формы сняты с `memory.js`: `handleMessage` -> `content[0].text`,
 * `list()` -> `{memories, apply_rule, scan_truncated}`, `stats()` -> счётчики).
 */
class MemoryWireTest {
    private fun envelope(
        text: String,
        isError: Boolean = false,
    ): String {
        val item = JSONObject().put("type", "text").put("text", text)
        val content = JSONArray().put(item)
        val result = JSONObject().put("content", content).put("isError", isError)
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("result", result)
            .toString()
    }

    @Test
    fun `запрос собирается как tools-call с аргументами`() {
        val body = JSONObject(MemoryWire.call("local_memory_list", JSONObject().put("limit", 20), id = 7))
        assertEquals("2.0", body.getString("jsonrpc"))
        assertEquals(7, body.getInt("id"))
        assertEquals("tools/call", body.getString("method"))
        val params = body.getJSONObject("params")
        assertEquals("local_memory_list", params.getString("name"))
        assertEquals(20, params.getJSONObject("arguments").getInt("limit"))
    }

    @Test
    fun `текст инструмента достаётся из конверта`() {
        assertEquals("""{"memories":[]}""", MemoryWire.toolText(envelope("""{"memories":[]}""")))
    }

    @Test
    fun `ошибка JSON-RPC в корне не превращается в пустой список`() {
        val body =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("error", JSONObject().put("code", -32603).put("message", "DB is locked"))
                .toString()
        val error = runCatching { MemoryWire.toolText(body) }.exceptionOrNull()
        assertTrue("ожидали отказ, получили ${error?.message}", error is IllegalStateException)
        assertEquals("DB is locked", error?.message)
    }

    @Test
    fun `isError с текстом отдаёт текст причины`() {
        val error = runCatching { MemoryWire.toolText(envelope("no such memory: mem:1", isError = true)) }
        assertEquals("no such memory: mem:1", error.exceptionOrNull()?.message)
    }

    @Test
    fun `isError без текста всё равно отказ, а не пустая память`() {
        val error = runCatching { MemoryWire.toolText(envelope("", isError = true)) }
        assertTrue(error.isFailure)
        assertTrue(
            "сообщение не должно быть пустым: ${error.exceptionOrNull()?.message}",
            !error.exceptionOrNull()?.message.isNullOrBlank(),
        )
    }

    @Test
    fun `ответ без result - ошибка, а не пустой список`() {
        val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).toString()
        assertTrue(runCatching { MemoryWire.toolText(body) }.isFailure)
    }

    @Test
    fun `не JSON - понятная причина, а не JSONException наружу`() {
        val error = runCatching { MemoryWire.toolText("<html>502</html>") }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertTrue("сообщение: ${error?.message}", error?.message?.startsWith("ответ памяти - не JSON") == true)
    }

    @Test
    fun `список разбирается со всеми полями записи`() {
        val text =
            """
            {"memories":[{"id":"mem:1","content":"правило проекта","type":"learned-pattern",
            "tags":"ui,chat","project":"opencode-mobile","created":1761000000000,
            "provenance":"own","trust":"own","superseded":0,"superseded_by":""}],"scan_truncated":false}
            """.trimIndent()
        val records = MemoryWire.records(text)
        assertEquals(1, records.size)
        val record = records.single()
        assertEquals("mem:1", record.id)
        assertEquals("правило проекта", record.content)
        assertEquals("learned-pattern", record.type)
        assertEquals("opencode-mobile", record.project)
        assertEquals("ui,chat", record.tags)
        assertEquals(1761000000000L, record.created)
        assertEquals("own", record.trust)
        assertFalse(record.superseded)
    }

    @Test
    fun `вытесненная запись узнаётся по числу и по идентификатору замены`() {
        val byFlag = MemoryWire.records("""{"memories":[{"id":"mem:1","content":"a","superseded":1}]}""")
        val byId = MemoryWire.records("""{"memories":[{"id":"mem:2","content":"b","superseded_by":"mem:9"}]}""")
        assertTrue(byFlag.single().superseded)
        assertTrue(byId.single().superseded)
    }

    @Test
    fun `пустая память - это пустой список, а не отказ`() {
        assertEquals(emptyList<MemoryWire.Record>(), MemoryWire.records("""{"memories":[]}"""))
        assertEquals(emptyList<MemoryWire.Record>(), MemoryWire.records("{}"))
    }

    @Test
    fun `запись без служебных полей не роняет разбор`() {
        val record = MemoryWire.records("""{"memories":[{"id":"mem:1","content":"только текст"}]}""").single()
        assertEquals("", record.type)
        assertEquals("", record.project)
        assertEquals(0L, record.created)
        assertFalse(record.superseded)
    }

    @Test
    fun `счётчики разбираются, включая раскладку доверия`() {
        val text =
            """
            {"memories":42,"edges":17,"by_trust":{"own":20,"operator":5,"external":10,"unknown":7},
            "superseded":3,"auto_applyable":25,"needs_human":17,"apply_rule":"..."}
            """.trimIndent()
        val stats = MemoryWire.stats(text)
        assertEquals(42, stats.memories)
        assertEquals(17, stats.edges)
        assertEquals(3, stats.superseded)
        assertEquals(25, stats.autoApplyable)
        assertEquals(17, stats.needsHuman)
    }

    @Test
    fun `снимок графа отдаёт срез для карты и полные счётчики`() {
        val graph =
            MemoryWire.graph(
                """
                {"nodes":["a","b"],"edges":[{"from":"a","to":"b","relation":"part_of"}],
                "total_nodes":352,"total_edges":1275}
                """.trimIndent(),
            )
        assertEquals(1, graph.edges.size)
        assertEquals("part_of", graph.edges.single().relation)
        assertEquals(352, graph.totalNodes)
        assertEquals(1275, graph.totalEdges)
    }

    @Test
    fun `старый сервер без счётчиков - границы равны срезу`() {
        val graph = MemoryWire.graph("""{"edges":[{"from":"a","to":"b"},{"from":"b","to":"c"}]}""")
        assertEquals(3, graph.totalNodes)
        assertEquals(2, graph.totalEdges)
        assertEquals("related", graph.edges.first().relation)
    }

    @Test
    fun `индекс разбирается в поля, а не остаётся строкой`() {
        val text =
            """
            {"files":6,"chunks":174,"sources":6,"entities":601,"facts":3,"active_facts":1,
            "proposals":29,"open":18,"index_sha":"1a21","gate":{"status":"pass",
            "recall5":0.833,"p95_ms":7.893}}
            """.trimIndent()
        val index = MemoryWire.index(text)
        assertEquals(6, index.files)
        assertEquals(174, index.chunks)
        assertEquals(6, index.sources)
        assertEquals(601, index.entities)
        assertEquals(3, index.facts)
        assertEquals(1, index.activeFacts)
        assertEquals(29, index.proposals)
        assertEquals(18, index.open)
        assertEquals("1a21", index.indexSha)
        assertEquals("pass", index.gateStatus)
        assertEquals(0.833, index.recall5, 0.0001)
    }

    @Test
    fun `outline разбирает источники заголовки и сущности`() {
        val text =
            """
            {"ok":true,"depth":"L1","totalSources":6,"totalChunks":174,"matched":2,"index_sha":"abc123",
             "items":[
               {"path":"MOBILE_AGENT/ХАРНЕС.md","kind":"md","chunks":20,
                "keys":["memory","pack","android"],
                "l0":"[md] MOBILE_AGENT/ХАРНЕС.md (20 chunks) | memory pack",
                "headings":["# Harness","## Build"],
                "entities":[{"kind":"project","name":"opencode"},{"kind":"concept","name":"memory"}],
                "memory_links":3},
               {"path":"README.md","kind":"md","chunks":5,"keys":["build"],"l0":"[md] README.md (5 chunks) | build"}
             ],
             "text":"OUTLINE L1: 2/6 sources"}
            """.trimIndent()
        val outline = MemoryWire.outline(text)
        assertEquals("L1", outline.depth)
        assertEquals(6, outline.totalSources)
        assertEquals(174, outline.totalChunks)
        assertEquals(2, outline.matched)
        assertEquals("abc123", outline.indexSha)
        assertEquals(2, outline.items.size)
        val first = outline.items[0]
        assertEquals("MOBILE_AGENT/ХАРНЕС.md", first.path)
        assertEquals(listOf("memory", "pack", "android"), first.keys)
        assertEquals(listOf("# Harness", "## Build"), first.headings)
        assertEquals(2, first.entities.size)
        assertEquals("opencode", first.entities[0].name)
        assertEquals(3, first.memoryLinks)
        val second = outline.items[1]
        assertEquals(0, second.memoryLinks)
        assertTrue(second.headings.isEmpty())
        assertTrue(outline.text.contains("OUTLINE"))
    }

    @Test
    fun `outline без items не падает и mapText достаёт текст`() {
        val empty = MemoryWire.outline("{}")
        assertEquals(0, empty.items.size)
        assertEquals("L1", empty.depth)
        val map = MemoryWire.mapText("""{"text":"КАРТА ПАМЯТИ: 1 источник","sha":"aa"}""")
        assertEquals("КАРТА ПАМЯТИ: 1 источник", map)
        val fallback = MemoryWire.mapText("""{"no":"text"}""")
        assertTrue(fallback.contains("no"))
    }

    @Test
    fun `очередь staged разбирается с проектом тегами и превью`() {
        val text =
            """
            {"ok":true,"total":2,"count":2,"items":[
              {"id":"stage:session:aa","kind":"doc","project":"opencode-mobile","tags":"verify,staged",
               "provenance":"own-runtime","reason":"session-commit","at":1796630961265,"sha":"df5e",
               "auto_applyable":true,"chars":168,"preview":"## Summary Живая проверка"},
              {"id":"stage-ext","kind":"doc","provenance":"web","auto_applyable":false,"chars":41,
               "preview":"внешний совет"}
            ]}
            """.trimIndent()
        val queue = MemoryWire.staged(text)
        assertEquals(2, queue.total)
        assertEquals(2, queue.items.size)
        val first = queue.items[0]
        assertEquals("stage:session:aa", first.id)
        assertEquals("opencode-mobile", first.project)
        assertEquals("verify,staged", first.tags)
        assertEquals("session-commit", first.reason)
        assertEquals(168, first.chars)
        assertTrue(first.autoApplyable)
        assertTrue(first.preview.startsWith("## Summary"))
        val second = queue.items[1]
        assertEquals("", second.project)
        assertFalse(second.autoApplyable)
    }

    @Test
    fun `пустая очередь сохраняет total и не роняет разбор`() {
        val empty = MemoryWire.staged("""{"ok":true,"total":3,"count":0,"items":[]}""")
        assertEquals(3, empty.total)
        assertTrue(empty.items.isEmpty())
        val absent = MemoryWire.staged("""{"ok":true,"total":0}""")
        assertEquals(0, absent.total)
        assertTrue(absent.items.isEmpty())
    }

    @Test
    fun `запись staged без id отбрасывается, остальные остаются`() {
        val queue =
            MemoryWire.staged(
                """{"total":2,"items":[{"preview":"без id"},{"id":"stage:ok","kind":"fact"}]}""",
            )
        assertEquals(1, queue.items.size)
        assertEquals("stage:ok", queue.items.single().id)
        assertEquals("fact", queue.items.single().kind)
    }
}
