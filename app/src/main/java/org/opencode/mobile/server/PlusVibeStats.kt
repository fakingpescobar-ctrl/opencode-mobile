package org.opencode.mobile.server

import org.json.JSONArray
import org.json.JSONObject

private const val ZERO_AMOUNT = 0.0

/** Баланс PlusVibeAPI: деньги на счёте и бонус, у которого есть срок. */
internal data class PlusVibeBalance(
    val balance: Double,
    val currency: String,
    val bonusTotal: Double?,
    val bonusOriginal: Double?,
    val bonusExpiresAt: String?,
) {
    /** Сколько гранта уже израсходовано: исходный бонус минус остаток на счёте. */
    val spent: Double? get() = bonusOriginal?.let { (it - balance).coerceAtLeast(ZERO_AMOUNT) }
}

/** Лимиты подписки в долларах: мягкий, жёсткий и системный потолок. */
internal data class PlusVibeLimits(
    val softLimitUsd: Double?,
    val hardLimitUsd: Double?,
    val systemHardLimitUsd: Double?,
) {
    val isEmpty: Boolean
        get() = softLimitUsd == null && hardLimitUsd == null && systemHardLimitUsd == null
}

/** Одна запись журнала `/usage`. */
internal data class PlusVibeUsageEntry(
    val createdAt: String,
    val model: String,
    val route: String,
    val promptTokens: Long,
    val completionTokens: Long,
    val cacheReadTokens: Long,
    val priceRub: Double,
    val status: String,
    val endpoint: String,
)

/**
 * Разобранный журнал запросов целиком. Агрегаты считаются из самих записей,
 * поэтому вызывающий может передать срез (последние N) и получить итоги ровно
 * по показанному.
 */
internal data class PlusVibeUsage(
    val entries: List<PlusVibeUsageEntry>,
) {
    val requests: Int get() = entries.size

    val promptTokens: Long get() = entries.sumOf { it.promptTokens }

    val completionTokens: Long get() = entries.sumOf { it.completionTokens }

    val cacheReadTokens: Long get() = entries.sumOf { it.cacheReadTokens }

    val priceRub: Double get() = entries.sumOf { it.priceRub }
}

/**
 * Разбор ответов PlusVibeAPI для карточки статистики.
 *
 * Ответы сервера не считаются контрактом: отсутствующее поле превращается в
 * `null` (или пустой список), а не в выдуманный ноль, кривой JSON — в `null`,
 * чтобы карточка показала честную ошибку, а не пустые цифры.
 */
internal object PlusVibeStats {
    private const val DEFAULT_CURRENCY = "RUB"
    private const val NO_AMOUNT = ZERO_AMOUNT
    private const val DATA = "data"
    private const val BALANCE = "balance"
    private const val CURRENCY = "currency"
    private const val BONUS = "bonus"
    private const val BONUS_TOTAL = "total"
    private const val BONUS_ORIGINAL = "original"
    private const val BUCKETS = "buckets"
    private const val EXPIRES_AT = "expires_at"
    private const val SOFT_LIMIT = "soft_limit_usd"
    private const val HARD_LIMIT = "hard_limit_usd"
    private const val SYSTEM_HARD_LIMIT = "system_hard_limit_usd"

    fun parseBalance(body: String): PlusVibeBalance? {
        val root = rootObject(body)?.takeIf { it.has(BALANCE) } ?: return null
        val bonus = root.optJSONObject(BONUS)
        val buckets = bonus?.optJSONArray(BUCKETS)
        return PlusVibeBalance(
            balance = root.amount(BALANCE) ?: NO_AMOUNT,
            currency = root.optString(CURRENCY).ifBlank { DEFAULT_CURRENCY },
            bonusTotal = bonus?.amount(BONUS_TOTAL),
            bonusOriginal = bonus?.amount(BONUS_ORIGINAL) ?: buckets?.firstAmount(BONUS_ORIGINAL),
            bonusExpiresAt = buckets?.firstExpiry(),
        )
    }

    fun parseLimits(body: String): PlusVibeLimits? {
        val root = rootObject(body) ?: return null
        val limits =
            PlusVibeLimits(
                softLimitUsd = root.amount(SOFT_LIMIT),
                hardLimitUsd = root.amount(HARD_LIMIT),
                systemHardLimitUsd = root.amount(SYSTEM_HARD_LIMIT),
            )
        return limits.takeUnless { it.isEmpty }
    }

    fun parseUsage(body: String): PlusVibeUsage? {
        val root = rootObject(body) ?: return null
        val data = root.optJSONArray(DATA)
        val entries =
            if (data == null) {
                emptyList()
            } else {
                (0 until data.length()).mapNotNull { index -> data.optJSONObject(index)?.let(::entry) }
            }
        return PlusVibeUsage(entries)
    }

    private fun entry(item: JSONObject): PlusVibeUsageEntry =
        PlusVibeUsageEntry(
            createdAt = item.optString("createdAt"),
            model = item.optString("model"),
            route = item.optString("route"),
            promptTokens = item.optLong("promptTokens"),
            completionTokens = item.optLong("completionTokens"),
            cacheReadTokens = item.optLong("cacheReadTokens"),
            priceRub = item.amount("priceRub") ?: NO_AMOUNT,
            status = item.optString("status"),
            endpoint = item.optString("endpoint"),
        )

    private fun rootObject(body: String): JSONObject? = runCatching { JSONObject(body) }.getOrNull()

    private fun JSONObject.amount(name: String): Double? =
        if (!has(name) || isNull(name)) null else optDouble(name).takeUnless { it.isNaN() }

    private fun JSONArray.firstExpiry(): String? =
        (0 until length())
            .mapNotNull { index -> optJSONObject(index)?.optString(EXPIRES_AT) }
            .firstOrNull { it.isNotBlank() }

    private fun JSONArray.firstAmount(name: String): Double? =
        (0 until length())
            .mapNotNull { index -> optJSONObject(index)?.amount(name) }
            .firstOrNull()
}
