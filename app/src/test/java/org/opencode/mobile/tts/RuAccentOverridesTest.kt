package org.opencode.mobile.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Исключения ударений: «репо» — это «ре́по», а не «репо́» из словаря.
 *
 * Проверяем именно позицию гласной и принудительную отметку: если таблицу
 * потеряют или индекс съедет, Supertonic снова получит «репо́» и слово
 * прозвучит как пропавшее.
 */
class RuAccentOverridesTest {
    @Test
    fun `репо получает ударение на первый слог`() {
        assertEquals(1, RuAccentOverrides.stressPos("репо"))
    }

    @Test
    fun `репо всегда отмечается ударением`() {
        assertTrue(RuAccentOverrides.isPinned("репо"))
    }

    @Test
    fun `обычные слова таблицей не трогаются`() {
        assertNull(RuAccentOverrides.stressPos("репа"))
        assertFalse(RuAccentOverrides.isPinned("репа"))
    }
}
