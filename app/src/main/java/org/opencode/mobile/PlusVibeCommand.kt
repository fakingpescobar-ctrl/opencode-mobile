package org.opencode.mobile

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Состояние экрана «PlusVibe · Статистика».
 *
 * Тот же принцип, что у [MemoryCoreCommand]: «открыто/закрыто» живёт в команде,
 * а не в `remember` оверлея, поэтому экран переживает рекомпозицию и его можно
 * открыть не только иконкой в шапке.
 */
object PlusVibeCommand {
    private val state = MutableStateFlow(false)

    /** Текущее состояние: `true` — карточка статистики показана. */
    val visible: StateFlow<Boolean> = state.asStateFlow()

    /** Показать (`true`) или скрыть (`false`) карточку; возвращает состояние после вызова. */
    fun setOpen(open: Boolean): Boolean {
        state.value = open
        return state.value
    }

    /** Переключить — это действие иконки кошелька в шапке чата. */
    fun toggle(): Boolean = setOpen(!state.value)
}
