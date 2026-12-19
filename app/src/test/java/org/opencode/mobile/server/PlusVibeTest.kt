package org.opencode.mobile.server

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Разбор списка моделей PlusVibe и сборка записи провайдера. */
class PlusVibeModelsTest {
    @Test
    fun `parse понимает объекты строки и голый массив`() {
        val ids =
            PlusVibeModels.parse(
                """{"data":[{"id":"gpt-6.1-sol"},{"id":"anthropic/claude-opus-4.8"},{"id":""},{"id":"gpt-6.1-sol"}]}""",
            )
        assertEquals(listOf("gpt-6.1-sol", "anthropic/claude-opus-4.8"), ids)
        assertEquals(listOf("a", "b"), PlusVibeModels.parse("""{"data":["a","b","a"]}"""))
        assertEquals(listOf("x"), PlusVibeModels.parse("""[{"id":"x"}]"""))
    }

    @Test
    fun `parse сломанного json даёт пусто`() {
        assertTrue(PlusVibeModels.parse("не json").isEmpty())
        assertTrue(PlusVibeModels.parse("{}").isEmpty())
    }

    @Test
    fun `запись провайдера берёт метаданные а неизвестный id получает имя`() {
        val metadata =
            JSONObject(
                """{"anthropic/claude-opus-4.8":{"name":"Claude Opus 4.8","limit":{"context":200000},
                "modalities":{"input":["text","image"]}}}""",
            )
        val entry =
            plusvibe(
                PlusVibeModels.buildProviderEntry(
                    PlusVibePrefs.BASE_URL_RU,
                    listOf("anthropic/claude-opus-4.8", "claude-opus-4.8", "unknown-model"),
                    metadata,
                ),
            )
        assertEquals("@ai-sdk/openai-compatible", entry.getString("npm"))
        assertEquals("PlusVibeAPI", entry.getString("name"))
        assertEquals("{env:PLUSVIBE_API_KEY}", entry.getJSONObject("options").getString("apiKey"))
        assertEquals(PROVIDER_TIMEOUT, entry.getJSONObject("options").getInt("timeout"))
        val models = entry.getJSONObject("models")
        // Точное совпадение ключа и единственное совпадение по суффиксу после `/`
        assertEquals(CONTEXT_LIMIT, models.getJSONObject("anthropic/claude-opus-4.8").getJSONObject("limit").getInt("context"))
        assertEquals(CONTEXT_LIMIT, models.getJSONObject("claude-opus-4.8").getJSONObject("limit").getInt("context"))
        assertEquals("Unknown Model", models.getJSONObject("unknown-model").getString("name"))
    }

    private fun plusvibe(entry: String): JSONObject = JSONObject("{$entry}").getJSONObject("plusvibe")
}

/** Текстовая правка секции provider в управляемом opencode.jsonc. */
class PlusVibeConfigTest {
    @Test
    fun `provider вставляется в корень а повторный план ничего не меняет`() {
        val entry = entry()
        val plan = PlusVibeConfig.planProviderEntry(managed(), entry)
        assertTrue(plan is PlusVibePlan.Write)
        val written = (plan as PlusVibePlan.Write).text
        assertTrue(written.contains("// managed by app"))
        val root = JSONObject(written.replace(Regex("(?m)^\\s*//.*$"), ""))
        assertEquals("opencode/big-pickle", root.getString("model"))
        assertTrue(root.has("permission"))
        assertTrue(root.has("mcp"))
        assertEquals("PlusVibeAPI", root.getJSONObject("provider").getJSONObject("plusvibe").getString("name"))
        assertTrue(PlusVibeConfig.planProviderEntry(written, entry) is PlusVibePlan.Keep)
    }

    @Test
    fun `чужой провайдер переживает вставку`() {
        val text = """{"provider":{"openai":{"npm":"openai"}},"model":"openai/gpt"}"""
        val plan = PlusVibeConfig.planProviderEntry(text, entry()) as PlusVibePlan.Write
        val provider = JSONObject(plan.text).getJSONObject("provider")
        assertTrue(provider.has("openai"))
        assertTrue(provider.has("plusvibe"))
    }

    @Test
    fun `существующий plusvibe заменяется`() {
        val text = """{"provider":{"plusvibe":{"name":"old"}}}"""
        val plan = PlusVibeConfig.planProviderEntry(text, entry()) as PlusVibePlan.Write
        val plusvibe = JSONObject(plan.text).getJSONObject("provider").getJSONObject("plusvibe")
        assertEquals("PlusVibeAPI", plusvibe.getString("name"))
        assertEquals(PlusVibePrefs.BASE_URL_RU, plusvibe.getJSONObject("options").getString("baseURL"))
    }

    @Test
    fun `не объект provider или plusvibe отвергается`() {
        assertTrue(PlusVibeConfig.planProviderEntry("""{"provider":"nope"}""", entry()) is PlusVibePlan.Refuse)
        assertTrue(
            PlusVibeConfig.planProviderEntry("""{"provider":{"plusvibe":"nope"}}""", entry()) is PlusVibePlan.Refuse,
        )
    }

    private fun managed(): String =
        """
        {
          // managed by app
          "model": "opencode/big-pickle",
          "permission": {"bash": "ask"},
          "mcp": {}
        }
        """.trimIndent()

    private fun entry(): String = PlusVibeModels.buildProviderEntry(PlusVibePrefs.BASE_URL_RU, listOf("gpt-6.1-sol"), JSONObject())
}

private const val CONTEXT_LIMIT = 200_000
private const val PROVIDER_TIMEOUT = 600_000
