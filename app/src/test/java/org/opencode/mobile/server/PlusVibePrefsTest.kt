package org.opencode.mobile.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Маскировка ключа PlusVibe и склейка id провайдера в живом списке моделей. */
class PlusVibePrefsTest {
    @Test
    fun `masked не показывает ключ целиком`() {
        val key = "pv_secret_key_123456"
        val masked = PlusVibePrefs.masked(key)
        assertFalse(masked.contains(key))
        assertTrue(masked.startsWith("pv_s"))
        assertTrue(PlusVibePrefs.masked("short").isNotEmpty())
        assertFalse(PlusVibePrefs.masked("short").contains("short"))
        assertEquals("", PlusVibePrefs.masked(""))
    }

    @Test
    fun `id plusvibe со слешем не ломается`() {
        val models =
            ModelList.parse("""{"data":[{"id":"anthropic/claude-opus-4.8","providerID":"plusvibe"}]}""")
        assertEquals("plusvibe/anthropic/claude-opus-4.8", models.single().id)
    }

    @Test
    fun `старые формы ответа не сломаны`() {
        val bare = ModelList.parse("""{"data":[{"id":"big-pickle","providerID":"opencode"}]}""")
        assertEquals("opencode/big-pickle", bare.single().id)
        val full = ModelList.parse("""{"data":[{"id":"opencode/glm-5.3-flash-free","providerID":"opencode"}]}""")
        assertEquals("opencode/glm-5.3-flash-free", full.single().id)
        val noProvider = ModelList.parse("""{"data":[{"id":"some/model"}]}""")
        assertEquals("some/model", noProvider.single().id)
    }
}
