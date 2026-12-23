package org.opencode.mobile.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

/** Сериализация снапшота статистики и метка времени кэша. */
class PlusVibeStatsCacheTest {
    @Test
    fun `снапшот целиком переживает кодирование и разбор`() {
        val snapshot = fullSnapshot()
        assertEquals(snapshot, PlusVibeStatsCodec.decode(PlusVibeStatsCodec.encode(snapshot)))
    }

    @Test
    fun `частичный снапшот не выдумывает отсутствующие секции`() {
        val partial =
            PlusVibeStatsSnapshot(
                balance = BALANCE,
                limits = null,
                usage = null,
                savedAt = SAVED_AT,
            )
        val decoded = PlusVibeStatsCodec.decode(PlusVibeStatsCodec.encode(partial)) ?: error("снапшот")
        assertEquals(BALANCE, decoded.balance)
        assertNull(decoded.limits)
        assertNull(decoded.usage)
        assertEquals(SAVED_AT, decoded.savedAt)
    }

    @Test
    fun `битый json и пустой снапшот честно опознаются`() {
        assertNull(PlusVibeStatsCodec.decode("не json"))
        val empty = PlusVibeStatsCodec.decode(PlusVibeStatsCodec.encode(emptySnapshot()))
        assertTrue(empty?.isEmpty ?: error("снапшот"))
    }

    @Test
    fun `метка времени форматируется в часы и минуты`() {
        assertEquals("21:48", PlusVibeStatsCache.clockText(SAVED_AT, ZoneOffset.UTC))
        assertEquals("02:48", PlusVibeStatsCache.clockText(SAVED_AT, ZoneOffset.ofHours(FIVE_HOURS)))
    }
}

private const val SAVED_AT = 1_797_976_080_000L

private const val FIVE_HOURS = 5
private const val AMOUNT = 95.71
private const val BONUS_TOTAL = 95.71
private const val BONUS_ORIGINAL = 100.0
private const val SOFT = 5.0
private const val HARD = 10.0
private const val SYSTEM_HARD = 50.0
private const val PRICE = 0.42
private const val PROMPT = 1000L
private const val COMPLETION = 300L
private const val CACHE = 700L
private const val EXPIRES_AT = "2027-01-17T19:36:12Z"
private const val CURRENCY = "RUB"
private const val MODEL = "gpt-6.1-sol"
private const val ROUTE = "plusvibe"
private const val STATUS = "ok"
private const val ENDPOINT = "/v1/chat/completions"
private const val CREATED_AT = "2026-12-22T10:30:00Z"

private val BALANCE =
    PlusVibeBalance(
        balance = AMOUNT,
        currency = CURRENCY,
        bonusTotal = BONUS_TOTAL,
        bonusOriginal = BONUS_ORIGINAL,
        bonusExpiresAt = EXPIRES_AT,
    )

private val LIMITS =
    PlusVibeLimits(
        softLimitUsd = SOFT,
        hardLimitUsd = HARD,
        systemHardLimitUsd = SYSTEM_HARD,
    )

private val USAGE =
    PlusVibeUsage(
        entries =
            listOf(
                PlusVibeUsageEntry(
                    createdAt = CREATED_AT,
                    model = MODEL,
                    route = ROUTE,
                    promptTokens = PROMPT,
                    completionTokens = COMPLETION,
                    cacheReadTokens = CACHE,
                    priceRub = PRICE,
                    status = STATUS,
                    endpoint = ENDPOINT,
                ),
            ),
    )

private fun fullSnapshot(): PlusVibeStatsSnapshot =
    PlusVibeStatsSnapshot(
        balance = BALANCE,
        limits = LIMITS,
        usage = USAGE,
        savedAt = SAVED_AT,
    )

private fun emptySnapshot(): PlusVibeStatsSnapshot =
    PlusVibeStatsSnapshot(
        balance = null,
        limits = null,
        usage = null,
        savedAt = Instant.EPOCH.toEpochMilli(),
    )
