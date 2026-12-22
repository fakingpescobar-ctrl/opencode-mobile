package org.opencode.mobile.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Разбор ответов PlusVibeAPI для карточки статистики. */
class PlusVibeStatsTest {
    @Test
    fun `balance разбирает суммы валюту бонус и срок`() {
        val parsed = PlusVibeStats.parseBalance(BALANCE_JSON) ?: error("balance должен разобраться")
        assertEquals(BALANCE, parsed.balance, DELTA)
        assertEquals(CURRENCY, parsed.currency)
        assertEquals(BONUS_TOTAL, parsed.bonusTotal)
        assertEquals(BONUS_ORIGINAL, parsed.bonusOriginal)
        assertEquals(EXPIRES_AT, parsed.bonusExpiresAt)
        assertEquals(BONUS_ORIGINAL - BALANCE, parsed.spent ?: error("spent"), DELTA)
    }

    @Test
    fun `balance без бонуса и с кривым json`() {
        val plain = PlusVibeStats.parseBalance("""{"balance":0,"currency":""}""")
        assertEquals(ZERO, plain?.balance ?: error("balance"), DELTA)
        assertEquals(DEFAULT_CURRENCY, plain?.currency)
        assertNull(plain?.bonusExpiresAt)
        assertNull(plain?.spent)
        assertNull(PlusVibeStats.parseBalance("""{"currency":"RUB"}"""))
        assertNull(PlusVibeStats.parseBalance("не json"))
        assertNull(PlusVibeStats.parseBalance("[]"))
    }

    @Test
    fun `balance берёт первый срок и original из buckets`() {
        val parsed =
            PlusVibeStats.parseBalance(
                """{"balance":1,"bonus":{"buckets":[{"expires_at":"","original":$BUCKET_ORIGINAL},{"expires_at":"$EXPIRES_AT"}]}}""",
            )
        assertEquals(EXPIRES_AT, parsed?.bonusExpiresAt)
        assertEquals(BUCKET_ORIGINAL, parsed?.bonusOriginal)
    }

    @Test
    fun `usage разбирает записи и считает агрегаты`() {
        val parsed = PlusVibeStats.parseUsage(USAGE_JSON) ?: error("usage должен разобраться")
        assertEquals(2, parsed.requests)
        assertEquals(PROMPT + PROMPT_TWO, parsed.promptTokens)
        assertEquals(COMPLETION + COMPLETION_TWO, parsed.completionTokens)
        assertEquals(CACHE, parsed.cacheReadTokens)
        assertEquals(PRICE + PRICE_TWO, parsed.priceRub, DELTA)
        assertEquals(MODEL, parsed.entries.first().model)
        assertEquals(ROUTE, parsed.entries.first().route)
        assertEquals(STATUS, parsed.entries.first().status)
    }

    @Test
    fun `usage с пустым data и мусорными записями`() {
        assertEquals(0, PlusVibeStats.parseUsage("""{"data":[]}""")?.requests)
        assertEquals(0, PlusVibeStats.parseUsage("{}")?.requests)
        val mixed = PlusVibeStats.parseUsage("""{"data":[1,"x",{"model":"m"}]}""")
        assertEquals(1, mixed?.requests)
        assertEquals(ZERO, mixed?.priceRub ?: error("price"), DELTA)
        assertNull(PlusVibeStats.parseUsage("не json"))
    }

    @Test
    fun `limits разбирает потолки и не выдумывает отсутствующие`() {
        val parsed = PlusVibeStats.parseLimits(LIMITS_JSON) ?: error("limits должны разобраться")
        assertEquals(SOFT, parsed.softLimitUsd)
        assertEquals(HARD, parsed.hardLimitUsd)
        assertEquals(SYSTEM_HARD, parsed.systemHardLimitUsd)
        val partial = PlusVibeStats.parseLimits("""{"hard_limit_usd":$HARD}""")
        assertEquals(HARD, partial?.hardLimitUsd)
        assertNull(partial?.softLimitUsd)
        assertNull(PlusVibeStats.parseLimits("{}"))
        assertNull(PlusVibeStats.parseLimits("не json"))
        assertTrue(PlusVibeStats.parseLimits("""{"soft_limit_usd":"много"}""") == null)
    }
}

private const val DELTA = 0.0001
private const val ZERO = 0.0
private const val CURRENCY = "RUB"
private const val DEFAULT_CURRENCY = "RUB"
private const val BALANCE = 95.71
private const val BONUS_TOTAL = 95.71
private const val BONUS_ORIGINAL = 100.0
private const val BUCKET_ORIGINAL = 5.0
private const val EXPIRES_AT = "2027-01-17T19:36:12Z"
private const val PROMPT = 1000L
private const val PROMPT_TWO = 20L
private const val COMPLETION = 300L
private const val COMPLETION_TWO = 5L
private const val CACHE = 700L
private const val PRICE = 0.42
private const val PRICE_TWO = 0.01
private const val MODEL = "gpt-6.1-sol"
private const val ROUTE = "plusvibe"
private const val STATUS = "ok"
private const val SOFT = 5.0
private const val HARD = 10.0
private const val SYSTEM_HARD = 50.0

private val BALANCE_JSON =
    """
    {
      "balance": $BALANCE,
      "currency": "$CURRENCY",
      "bonus": {
        "total": $BONUS_TOTAL,
        "original": $BONUS_ORIGINAL,
        "buckets": [{"expires_at": "$EXPIRES_AT"}]
      }
    }
    """.trimIndent()

private val USAGE_JSON =
    """
    {"data":[
      {"createdAt":"2026-12-22T10:30:00Z","model":"$MODEL","route":"$ROUTE",
       "promptTokens":$PROMPT,"completionTokens":$COMPLETION,"cacheReadTokens":$CACHE,
       "priceRub":$PRICE,"status":"$STATUS","endpoint":"/v1/chat/completions"},
      {"createdAt":"2026-12-22T10:29:00Z","model":"$MODEL","route":"$ROUTE",
       "promptTokens":$PROMPT_TWO,"completionTokens":$COMPLETION_TWO,"cacheReadTokens":0,
       "priceRub":$PRICE_TWO,"status":"error","endpoint":"/v1/chat/completions"}
    ]}
    """.trimIndent()

private val LIMITS_JSON =
    """
    {"soft_limit_usd":$SOFT,"hard_limit_usd":$HARD,"system_hard_limit_usd":$SYSTEM_HARD}
    """.trimIndent()
