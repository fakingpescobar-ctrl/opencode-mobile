package org.opencode.mobile.tts.silero

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SileroPhraseCacheTest {
    @Test
    fun roundTrip() {
        val cache = SileroPhraseCache(budgetBytes = 4096)
        val samples = floatArrayOf(0.1f, -0.2f, 0.3f)
        cache.put("k", samples, 48_000)
        val hit = checkNotNull(cache.get("k"))
        assertEquals(48_000, hit.sampleRate)
        assertArrayEquals(samples, hit.samples, 0f)
    }

    @Test
    fun evictsLeastRecentlyUsed() {
        // 100 сэмплов = 464 б с заголовком; в лимит 1900 б влезает четыре фразы.
        val cache = SileroPhraseCache(budgetBytes = 1900)
        val small = FloatArray(100)
        for (key in listOf("a", "b", "c", "d")) cache.put(key, small, 48_000)
        assertEquals(4, cache.size)
        assertNotNull(cache.get("a"))
        cache.put("e", small, 48_000)
        assertEquals(4, cache.size)
        assertNull(cache.get("b"))
        assertNotNull(cache.get("a"))
        assertNotNull(cache.get("c"))
        assertNotNull(cache.get("d"))
        assertNotNull(cache.get("e"))
    }

    @Test
    fun rejectsTooLargeEntry() {
        val cache = SileroPhraseCache(budgetBytes = 1000)
        cache.put("big", FloatArray(10_000), 48_000)
        assertNull(cache.get("big"))
        assertEquals(0, cache.size)
    }

    @Test
    fun eligibleOnlyShortPlainText() {
        assertTrue(SileroPhraseCache.eligible("Готово."))
        assertFalse(SileroPhraseCache.eligible(""))
        assertFalse(SileroPhraseCache.eligible("а".repeat(SileroPhraseCache.MAX_TEXT + 1)))
        assertFalse(SileroPhraseCache.eligible("<speak>Готово.</speak>"))
    }

    @Test
    fun keyDependsOnVoiceSpeedPackAndText() {
        val base = SileroPhraseCache.key("Готово.", "ru_roman", 1.2f, "cis_ru")
        assertEquals(base, SileroPhraseCache.key("Готово.", "ru_roman", 1.2f, "cis_ru"))
        assertNotEquals(base, SileroPhraseCache.key("Готово.", "ru_aigul", 1.2f, "cis_ru"))
        assertNotEquals(base, SileroPhraseCache.key("Готово.", "ru_roman", 1f, "cis_ru"))
        assertNotEquals(base, SileroPhraseCache.key("Готово.", "ru_roman", 1.2f, "ru"))
        assertNotEquals(base, SileroPhraseCache.key("Проверка.", "ru_roman", 1.2f, "cis_ru"))
    }
}
