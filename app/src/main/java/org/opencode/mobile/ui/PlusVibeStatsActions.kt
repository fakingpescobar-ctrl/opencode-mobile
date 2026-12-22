package org.opencode.mobile.ui

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencode.mobile.server.PlusVibeBalance
import org.opencode.mobile.server.PlusVibeClient
import org.opencode.mobile.server.PlusVibeLimits
import org.opencode.mobile.server.PlusVibePrefs
import org.opencode.mobile.server.PlusVibeUsage

/** Всё, что карточка статистики показывает: три ответа сервера и состояние загрузки. */
@Stable
internal class PlusVibeStatsState {
    var balance by mutableStateOf<PlusVibeBalance?>(null)
    var limits by mutableStateOf<PlusVibeLimits?>(null)
    var usage by mutableStateOf<PlusVibeUsage?>(null)
    var keyMissing by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var loaded by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
}

/**
 * Загрузка статистики PlusVibeAPI.
 *
 * Ключ и базовый URL читаются из [PlusVibePrefs] при каждом обновлении: человек
 * мог поменять их в диагностике, пока карточка открыта. Сеть уходит в IO, а
 * неудача одной секции не стирает уже показанные данные остальных.
 */
internal class PlusVibeStatsActions(
    private val context: Context,
    private val scope: CoroutineScope,
    private val state: PlusVibeStatsState,
) {
    fun load() {
        if (state.busy) return
        state.busy = true
        state.error = null
        scope.launch {
            val key = PlusVibePrefs.apiKey(context)
            val baseUrl = PlusVibePrefs.baseUrl(context)
            if (key.isEmpty()) {
                state.keyMissing = true
                state.loaded = true
                state.busy = false
                return@launch
            }
            state.keyMissing = false
            apply(withContext(Dispatchers.IO) { fetch(baseUrl, key) })
            state.loaded = true
            state.busy = false
        }
    }

    private fun fetch(
        baseUrl: String,
        key: String,
    ): Fetched =
        Fetched(
            balance = PlusVibeClient.fetchBalance(context, baseUrl, key),
            limits = PlusVibeClient.fetchLimits(context, baseUrl, key),
            usage = PlusVibeClient.fetchUsage(context, baseUrl, key),
        )

    private fun apply(fetched: Fetched) {
        fetched.balance.onSuccess { state.balance = it }
        fetched.limits.onSuccess { state.limits = it }
        fetched.usage.onSuccess { state.usage = it }
        val failure = listOf(fetched.balance, fetched.limits, fetched.usage).firstOrNull { it.isFailure }
        state.error = failure?.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
    }
}

/** Три ответа одного прохода: каждый разбирается отдельно. */
private data class Fetched(
    val balance: Result<PlusVibeBalance>,
    val limits: Result<PlusVibeLimits>,
    val usage: Result<PlusVibeUsage>,
)
