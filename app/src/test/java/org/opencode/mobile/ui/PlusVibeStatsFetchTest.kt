package org.opencode.mobile.ui

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.opencode.mobile.server.PlusVibeBalance
import org.opencode.mobile.server.PlusVibeLimits
import org.opencode.mobile.server.PlusVibeUsage
import java.util.concurrent.atomic.AtomicInteger

/** Параллельная загрузка трёх секций статистики. */
class PlusVibeStatsFetchTest {
    @Test
    fun `запросы идут одновременно, а падение секции не стирает остальные`() =
        runBlocking {
            val active = AtomicInteger()
            val peak = AtomicInteger()
            val fetched =
                fetchStats(
                    balance = { gate(active, peak, Result.success(BALANCE)) },
                    limits = {
                        gate(active, peak, Result.failure<PlusVibeLimits>(RuntimeException(LIMITS_DOWN)))
                    },
                    usage = { gate(active, peak, Result.success(USAGE)) },
                )
            assertEquals(LOADERS, peak.get())
            assertEquals(BALANCE, fetched.balance.getOrNull())
            assertTrue(fetched.limits.isFailure)
            assertEquals(USAGE, fetched.usage.getOrNull())
        }
}

private const val LOADERS = 3
private const val DELAY_MS = 50L
private const val LIMITS_DOWN = "limits down"
private const val AMOUNT = 95.71
private const val CURRENCY = "RUB"

private val BALANCE =
    PlusVibeBalance(
        balance = AMOUNT,
        currency = CURRENCY,
        bonusTotal = null,
        bonusOriginal = null,
        bonusExpiresAt = null,
    )

private val USAGE = PlusVibeUsage(entries = emptyList())

/**
 * Отмечает одновременность: если запросы пойдут друг за другом, пик будет 1.
 * Задержка даёт остальным двум стартовать, пока этот ещё «в сети».
 */
private suspend fun <T> gate(
    active: AtomicInteger,
    peak: AtomicInteger,
    value: T,
): T {
    val now = active.incrementAndGet()
    peak.updateAndGet { max -> maxOf(max, now) }
    delay(DELAY_MS)
    active.decrementAndGet()
    return value
}
