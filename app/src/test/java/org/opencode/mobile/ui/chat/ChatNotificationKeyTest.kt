package org.opencode.mobile.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.opencode.mobile.ui.ChatMsg

/**
 * Уведомление о новом ответе не должно зависеть от индекса в ленте.
 *
 * Лента обрезается до MAX_SHOWN (120) сообщений, поэтому после заполнения окна
 * индекс последнего ответа навсегда остаётся 119. Пока признаком «уже
 * уведомили» был индекс, вибрация и звук после 120 сообщений переставали
 * работать до перезапуска приложения. Тест фиксирует, что ключ ответа при
 * сдвиге окна меняется, хотя индекс — нет.
 */
class ChatNotificationKeyTest {
    private fun answer(n: Int) = ChatMsg(role = "assistant", text = "ответ $n", id = "m$n")

    @Test
    fun `после сдвига окна ключ меняется, хотя индекс тот же`() {
        val before = (0 until 120).map(::answer)
        val after = (1..120).map(::answer)

        val first = lastAnswerOf(before)
        val second = lastAnswerOf(after)

        assertEquals(119, first?.index)
        assertEquals(119, second?.index)
        assertEquals("m119", first?.key)
        assertEquals("m120", second?.key)
        assertNotEquals(first?.key, second?.key)
    }

    @Test
    fun `ответ с причиной отказа не считается завершённым`() {
        val messages =
            listOf(
                answer(1),
                ChatMsg(role = "assistant", text = "текст", notice = "модель устарела", id = "m2"),
            )
        assertEquals("m1", lastAnswerOf(messages)?.key)
    }

    @Test
    fun `пустая лента и лента без ответов не дают ключа`() {
        assertNull(lastAnswerOf(emptyList()))
        assertNull(lastAnswerOf(listOf(ChatMsg(role = "user", text = "вопрос", id = "u1"))))
    }

    @Test
    fun `клиентская реплика без id получает fallback-ключ`() {
        val messages = listOf(ChatMsg(role = "assistant", text = "без идентификатора"))
        assertEquals("assistant:18", lastAnswerOf(messages)?.key)
    }
}
