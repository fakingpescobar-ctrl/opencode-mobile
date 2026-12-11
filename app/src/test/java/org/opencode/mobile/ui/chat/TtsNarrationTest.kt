package org.opencode.mobile.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Правила курсора озвучки.
 *
 * Все они проверялись только ушами на телефоне: приложение читало вслух историю на
 * старте, теряло первый ответ при смене сессии, глотало предыдущее сообщение оборота
 * (регрессия a2e85b9), гасило речь на каждом шаге thinking и — 10.12 — заново
 * читало оборот, когда из окна последних 50 реплик вылетал вопрос.
 */
class TtsNarrationTest {
    private val tts = TtsNarration()

    @Test
    fun `первый снапшот не читает историю`() {
        val plan = tts.onSnapshot(input(lastUserId = "u1", assistants = listOf(line("a1", "старый ответ"))))

        assertFalse(plan.speak)
        assertFalse(plan.stop)
    }

    @Test
    fun `новый вопрос вооружает и гасит старую речь`() {
        tts.onSnapshot(input(lastUserId = "u1", assistants = listOf(line("a1", "старый ответ"))))

        val plan = tts.onSnapshot(input(lastUserId = "u2"))

        assertTrue(plan.speak)
        assertTrue(plan.stop)
    }

    @Test
    fun `смена сессии гасит речь и не вооружает`() {
        tts.onSnapshot(input(lastUserId = "u1"))
        tts.onSnapshot(input(lastUserId = "u2"))
        tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "ответ"))))

        val plan = tts.onSnapshot(input(session = "B", lastUserId = "q1", assistants = listOf(line("b1", "чужой ответ"))))

        assertTrue(plan.stop)
        assertFalse(plan.speak)
    }

    @Test
    fun `после смены сессии середина ответа не читается, а следующее сообщение — да`() {
        tts.onSnapshot(input(lastUserId = "u1"))
        // Смена сессии и новый вопрос приходят одним снапшотом: id вопроса уже
        // новый, но это тот же оборот.
        tts.onSnapshot(input(session = "B", lastUserId = "q1", thinking = true))

        // Середина чужого ответа уже шла до нас: читать её с начала — повтор.
        val midTurn =
            tts.onSnapshot(
                input(session = "B", lastUserId = "q1", thinking = true, assistants = listOf(line("b1", "начало"))),
            )
        // Следующая реплика оборота — уже наше «новое».
        val next =
            tts.onSnapshot(
                input(
                    session = "B",
                    lastUserId = "q1",
                    thinking = true,
                    assistants = listOf(line("b1", "начало"), line("b2", "продолжение")),
                ),
            )

        assertTrue(midTurn.speak)
        assertNull(midTurn.liveText)
        assertEquals("продолжение", next.liveText)
    }

    @Test
    fun `первое сообщение оборота озвучивается целиком`() {
        tts.onSnapshot(input(lastUserId = "u1"))
        tts.onSnapshot(input(lastUserId = "u2"))

        val plan = tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз"))))

        assertFalse(plan.finishPrevious)
        assertTrue(plan.finalMessages.isEmpty())
        assertEquals("раз", plan.liveText)
    }

    @Test
    fun `новое сообщение доигрывает предыдущее`() {
        tts.onSnapshot(input(lastUserId = "u1"))
        tts.onSnapshot(input(lastUserId = "u2"))
        tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз"))))

        val plan = tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз"), line("a2", "два"))))

        assertTrue(plan.finishPrevious)
        assertTrue(plan.finalMessages.isEmpty())
        assertEquals("два", plan.liveText)
    }

    @Test
    fun `пропущенное сообщение отдаётся как final`() {
        tts.onSnapshot(input(lastUserId = "u1"))
        tts.onSnapshot(input(lastUserId = "u2"))
        tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз"))))

        // Два новых сообщения за один снапшот: предыдущее доигрываем, пропущенное
        // отдаём целиком, последнее — как растущее.
        val plan =
            tts.onSnapshot(
                input(
                    lastUserId = "u2",
                    assistants = listOf(line("a1", "раз"), line("a2", "два"), line("a3", "три")),
                ),
            )

        assertTrue(plan.finishPrevious)
        assertEquals(listOf("два"), plan.finalMessages)
        assertEquals("три", plan.liveText)
    }

    @Test
    fun `растущее сообщение уходит на каждом снапшоте`() {
        tts.onSnapshot(input(lastUserId = "u1"))
        tts.onSnapshot(input(lastUserId = "u2"))
        tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз"))))

        val same = tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз"))))
        val grown = tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз и два"))))

        assertEquals("раз", same.liveText)
        assertFalse(same.finishPrevious)
        assertEquals("раз и два", grown.liveText)
        assertFalse(grown.finishPrevious)
    }

    @Test
    fun `thinking не объявляет ответ финальным`() {
        tts.onSnapshot(input(lastUserId = "u1"))
        tts.onSnapshot(input(lastUserId = "u2"))

        val plan = tts.onSnapshot(input(lastUserId = "u2", thinking = true, assistants = listOf(line("a1", "половина"))))

        assertEquals("половина", plan.liveText)
        assertFalse(plan.liveIsFinal)
    }

    @Test
    fun `завершённый ход объявляет ответ финальным`() {
        tts.onSnapshot(input(lastUserId = "u1"))
        tts.onSnapshot(input(lastUserId = "u2"))

        val plan = tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "ответ"))))

        assertTrue(plan.liveIsFinal)
    }

    @Test
    fun `пустой оборот ничего не отдаёт нарратору`() {
        tts.onSnapshot(input(lastUserId = "u1"))
        tts.onSnapshot(input(lastUserId = "u2"))

        val plan = tts.onSnapshot(input(lastUserId = "u2"))

        assertTrue(plan.speak)
        assertNull(plan.liveText)
        assertTrue(plan.finalMessages.isEmpty())
    }

    @Test
    fun `вылет вопроса из окна реплик не сбрасывает оборот`() {
        // Регрессия 10.12: сервер отдаёт только последние 50 реплик, и на длинном
        // ответе user-сообщение вылетает из окна. Со счётчиком это выглядело как
        // новый вопрос: речь гасла и весь оборот читался заново.
        tts.onSnapshot(input(lastUserId = "u1"))
        tts.onSnapshot(input(lastUserId = "u2"))
        tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз"))))
        tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз"), line("a2", "два"))))

        val plan = tts.onSnapshot(input(lastUserId = null, assistants = listOf(line("a1", "раз"), line("a2", "два"))))

        assertFalse(plan.stop)
        assertFalse(plan.finishPrevious)
        assertEquals("два", plan.liveText)
    }

    @Test
    fun `сдвиг окна реплик не режет новый текст`() {
        tts.onSnapshot(input(lastUserId = "u1"))
        tts.onSnapshot(input(lastUserId = "u2"))
        tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз"))))
        tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз"), line("a2", "два"))))

        val plan =
            tts.onSnapshot(
                input(lastUserId = null, assistants = listOf(line("a1", "раз"), line("a2", "два"), line("a3", "три"))),
            )

        assertFalse(plan.stop)
        assertTrue(plan.finishPrevious)
        assertEquals("три", plan.liveText)
    }

    @Test
    fun `окно откатилось на уже сказанную реплику — молчим`() {
        tts.onSnapshot(input(lastUserId = "u1"))
        tts.onSnapshot(input(lastUserId = "u2"))
        tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз"))))
        tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз"), line("a2", "два"))))

        // Новая реплика пропала из ленты: последней снова стала сказанная.
        val plan = tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "раз"))))

        assertNull(plan.liveText)
        assertFalse(plan.finishPrevious)
        assertTrue(plan.finalMessages.isEmpty())
    }

    @Test
    fun `после нового вопроса прошлый ответ не читается`() {
        tts.onSnapshot(input(lastUserId = "u1", assistants = listOf(line("a1", "старый ответ"))))
        tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "старый ответ"))))

        val stillOld =
            tts.onSnapshot(input(lastUserId = "u2", thinking = true, assistants = listOf(line("a1", "старый ответ"))))
        val firstNew =
            tts.onSnapshot(
                input(lastUserId = "u2", thinking = true, assistants = listOf(line("a1", "старый ответ"), line("a2", "новый"))),
            )

        assertNull(stillOld.liveText)
        assertTrue(firstNew.finishPrevious)
        assertTrue(firstNew.finalMessages.isEmpty())
        assertEquals("новый", firstNew.liveText)
    }

    @Test
    fun `пустая реплика не сбивает курсор`() {
        tts.onSnapshot(input(lastUserId = "u1"))
        tts.onSnapshot(input(lastUserId = "u2"))
        tts.onSnapshot(input(lastUserId = "u2", thinking = true, assistants = listOf(line("a1", "раз"))))

        // Новый tool-шаг: реплика есть, текста ещё нет.
        val blank = tts.onSnapshot(input(lastUserId = "u2", thinking = true, assistants = listOf(line("a1", "раз"), line("a2", ""))))
        // Тот же id, текст доехал.
        val filled =
            tts.onSnapshot(input(lastUserId = "u2", thinking = true, assistants = listOf(line("a1", "раз"), line("a2", "два"))))

        assertTrue(blank.finishPrevious)
        assertEquals("", blank.liveText)
        assertFalse(filled.finishPrevious)
        assertEquals("два", filled.liveText)
    }

    @Test
    fun `пропущенная реплика не возвращается после исчезновения пустого шага`() {
        // Регрессия 10.12: новый вопрос пропускает старый ответ a1; начался
        // пустой tool-шаг a2, и он же выпал из ленты (пустой завершённый шаг
        // не хранится). Последней снова стала a1 — и читалась целиком заново.
        tts.onSnapshot(input(lastUserId = "u1", assistants = listOf(line("a1", "старый ответ"))))
        tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "старый ответ"))))
        val blank =
            tts.onSnapshot(
                input(
                    lastUserId = "u2",
                    thinking = true,
                    assistants = listOf(line("a1", "старый ответ"), line("a2", "")),
                ),
            )
        val back = tts.onSnapshot(input(lastUserId = "u2", thinking = true, assistants = listOf(line("a1", "старый ответ"))))

        assertTrue(blank.finishPrevious)
        assertNull(back.liveText)
        assertFalse(back.finishPrevious)
    }

    @Test
    fun `включение озвучки на ходу не читает прошлый ответ, а следующий — читает`() {
        // Регрессия 11.12: цикл озвучки запускается один раз и запоминал
        // выключенное состояние; после включения в панели чат молчал.
        // Пока озвучка выключена, курсор стоит; на включении разоружается,
        // поэтому прошлый готовый ответ остаётся историей.
        tts.onSnapshot(input(lastUserId = "u1"))
        tts.onSnapshot(input(lastUserId = "u2"))
        tts.onSnapshot(input(lastUserId = "u2", assistants = listOf(line("a1", "старый ответ"))))

        val off =
            tts.onSnapshot(
                input(lastUserId = "u2", enabled = false, assistants = listOf(line("a1", "старый ответ"))),
            )
        assertFalse(off.speak)
        assertNull(off.liveText)

        val quiet =
            tts.onSnapshot(
                input(lastUserId = "u2", enabled = true, assistants = listOf(line("a1", "старый ответ"))),
            )
        assertNull(quiet.liveText)

        tts.onSnapshot(input(lastUserId = "u3", assistants = listOf(line("a1", "старый ответ"))))
        val next =
            tts.onSnapshot(
                input(
                    lastUserId = "u3",
                    assistants = listOf(line("a1", "старый ответ"), line("a2", "новый ответ")),
                ),
            )

        assertEquals("новый ответ", next.liveText)
        assertTrue(next.finalMessages.isEmpty())
    }

    private fun line(
        id: String,
        text: String,
    ) = NarrationLine(id, text)

    private fun input(
        session: String? = "A",
        lastUserId: String?,
        thinking: Boolean = false,
        assistants: List<NarrationLine> = emptyList(),
        enabled: Boolean = true,
    ) = NarrationInput(
        sessionId = session,
        lastUserId = lastUserId,
        thinking = thinking,
        assistants = assistants,
        enabled = enabled,
    )
}
