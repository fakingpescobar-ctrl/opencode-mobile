package org.opencode.mobile.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Страж содержимого самопроверки.
 *
 * Прежний self-test был зелёным на сломанном санитайзере: он смотрел только на
 * «текст непустой» и пик файла. Здесь проверяется сам страж — эталон обязан
 * пройти конвейер без замечаний, а испорченный текст — упасть с причиной.
 */
class TtsSelfTestTest {
    @Test
    fun `эталон проходит конвейер без замечаний`() {
        val prepared = TtsSelfTest.prepareForSynth(TtsSelfTest.CONTENT_PROBE)
        assertEquals(emptyList<String>(), TtsSelfTest.speechTextProblems(prepared))
    }

    @Test
    fun `сырой эталон не проходит проверку`() {
        // Так выглядел бы текст, если конвейер перестал работать вовсе:
        // символы словаря, латиница и цифры дошли до синтеза как есть.
        val problems = TtsSelfTest.speechTextProblems(TtsSelfTest.CONTENT_PROBE)
        assertTrue(problems.any { it == "нет «номер»" })
        assertTrue(problems.any { it == "нет «вейв»" })
        assertTrue(problems.contains("осталась латиница"))
        assertTrue(problems.contains("остались цифры"))
    }

    @Test
    fun `висячий предлог ловится по отсутствию точки в конце`() {
        // Если правило «предлог + знак» снова сломается, эталон придёт как
        // «Отчёт лежит в.» — и проверка обязана это заметить.
        val problems =
            TtsSelfTest.speechTextProblems(
                "Дом номер пять, цена сто рублей. вейв ридми си ай. Отчёт лежит в.",
            )
        assertTrue(problems.any { it == "нет «лежит.»" })
    }

    @Test
    fun `одинокая кириллица без дефектов не считается`() {
        // Защита от ложного падения: чистый текст без цифр и латиницы.
        assertEquals(
            emptyList<String>(),
            TtsSelfTest.speechTextProblems("номер рублей вейв ридми си ай лежит."),
        )
    }
}
