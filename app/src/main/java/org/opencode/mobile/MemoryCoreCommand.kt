package org.opencode.mobile

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Состояние экрана «Ядро памяти».
 *
 * Живёт отдельно от [DiagnosticsCommand] по той же причине: экран открывается
 * иконкой в шапке чата, а не панелью под ней, поэтому «открыто/закрыто» должно
 * переживать рекомпозицию и не зависеть от локального состояния ChatOverlay.
 */
object MemoryCoreCommand {
    private val state = MutableStateFlow(false)

    /** Текущее состояние: `true` — экран «Ядро памяти» показан. */
    val visible: StateFlow<Boolean> = state.asStateFlow()

    /** Показать (`true`) или скрыть (`false`) экран; возвращает состояние после вызова. */
    fun setOpen(open: Boolean): Boolean {
        state.value = open
        return state.value
    }

    /** Переключить — это действие иконки мозга в шапке чата. */
    fun toggle(): Boolean = setOpen(!state.value)
}
