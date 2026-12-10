package org.opencode.mobile.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test
import org.opencode.mobile.ui.ChatMsg

/**
 * Кому лента разрешает печать по буквам.
 *
 * Условие `idx == lastIndex` гасло, когда сервер вставлял после ответа пустой
 * live-шаг с вызовами инструментов: печать останавливалась на середине, а
 * когда шаг исчезал — начиналась заново с начала (аудит 10.12).
 */
class ChatFeedPrintableTest {
    @Test
    fun `пустой live-шаг после ответа не гасит печать`() {
        val msgs =
            listOf(
                ChatMsg("user", "вопрос"),
                ChatMsg("assistant", "ответ"),
                ChatMsg("assistant", ""),
            )
        assertEquals(1, printableAnswerIndex(msgs))
    }

    @Test
    fun `новая реплика пользователя отменяет печать старого ответа`() {
        val msgs =
            listOf(
                ChatMsg("assistant", "ответ"),
                ChatMsg("user", "ещё вопрос"),
            )
        assertEquals(-1, printableAnswerIndex(msgs))
    }

    @Test
    fun `ошибка сервера после ответа не перепечатывает его`() {
        val msgs =
            listOf(
                ChatMsg("assistant", "ответ"),
                ChatMsg("error", "превышена квота"),
            )
        assertEquals(-1, printableAnswerIndex(msgs))
    }

    @Test
    fun `печатается только последний непустой ответ`() {
        val msgs =
            listOf(
                ChatMsg("user", "вопрос"),
                ChatMsg("assistant", "первый"),
                ChatMsg("user", "второй вопрос"),
                ChatMsg("assistant", "второй"),
                ChatMsg("assistant", ""),
            )
        assertEquals(3, printableAnswerIndex(msgs))
    }

    @Test
    fun `пустая лента не печатается`() {
        assertEquals(-1, printableAnswerIndex(emptyList()))
    }
}
