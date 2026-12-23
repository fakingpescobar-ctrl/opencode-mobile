package org.opencode.mobile.ui

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencode.mobile.server.PlusVibeBalance
import org.opencode.mobile.server.PlusVibeClient
import org.opencode.mobile.server.PlusVibeLimits
import org.opencode.mobile.server.PlusVibePrefs
import org.opencode.mobile.server.PlusVibeStatsCache
import org.opencode.mobile.server.PlusVibeStatsSnapshot
import org.opencode.mobile.server.PlusVibeUsage

/**
 * Всё, что карточка статистики показывает: три ответа сервера, состояние
 * загрузки и время последнего удачного снапшота.
 *
 * [cached] поднимает прошлые цифры сразу при открытии: экран не мигает пустым
 * «Загружаю…», пока сеть догоняет их в фоне.
 */
@Stable
internal class PlusVibeStatsState(
    cached: PlusVibeStatsSnapshot? = null,
) {
    var balance by mutableStateOf(cached?.balance)
    var limits by mutableStateOf(cached?.limits)
    var usage by mutableStateOf(cached?.usage)
    var savedAt by mutableStateOf(cached?.savedAt)
    var keyMissing by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var loaded by mutableStateOf(cached != null)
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

    private suspend fun fetch(
        baseUrl: String,
        key: String,
    ): Fetched =
        fetchStats(
            balance = { PlusVibeClient.fetchBalance(context, baseUrl, key) },
            limits = { PlusVibeClient.fetchLimits(context, baseUrl, key) },
            usage = { PlusVibeClient.fetchUsage(context, baseUrl, key) },
        )

    private fun apply(fetched: Fetched) {
        fetched.balance.onSuccess { state.balance = it }
        fetched.limits.onSuccess { state.limits = it }
        fetched.usage.onSuccess { state.usage = it }
        val results = listOf(fetched.balance, fetched.limits, fetched.usage)
        if (results.any { it.isSuccess }) rememberSnapshot()
        val failure = results.firstOrNull { it.isFailure }
        state.error = failure?.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
    }

    /**
     * Удачная часть ответа продлевает снапшот: неудача секции не стирает
     * соседние.
     */
    private fun rememberSnapshot() {
        val snapshot =
            PlusVibeStatsSnapshot(
                balance = state.balance,
                limits = state.limits,
                usage = state.usage,
                savedAt = System.currentTimeMillis(),
            )
        state.savedAt = snapshot.savedAt
        PlusVibeStatsCache.save(context, snapshot)
    }
}

/** Три ответа одного прохода: каждый разбирается отдельно. */
internal data class Fetched(
    val balance: Result<PlusVibeBalance>,
    val limits: Result<PlusVibeLimits>,
    val usage: Result<PlusVibeUsage>,
)

/**
 * Три запроса одновременно: общее время — максимум, а не сумма трёх
 * DNS+TLS+ответов через туннель. Каждый [Result] независим: падение одной
 * секции не стирает остальные.
 *
 * Загрузчики переданы лямбдами, а не спрятаны в клиент: так JVM-тест может
 * проверить и одновременность, и независимость результатов без Android и сети.
 */
internal suspend fun fetchStats(
    balance: suspend () -> Result<PlusVibeBalance>,
    limits: suspend () -> Result<PlusVibeLimits>,
    usage: suspend () -> Result<PlusVibeUsage>,
): Fetched =
    coroutineScope {
        val balanceJob = async { balance() }
        val limitsJob = async { limits() }
        val usageJob = async { usage() }
        Fetched(balanceJob.await(), limitsJob.await(), usageJob.await())
    }
