package org.opencode.mobile.server

import org.json.JSONObject

/**
 * JSON-кодек снапшота статистики.
 *
 * Отделён от [PlusVibeStatsCache], чтобы проверяться JVM-тестом без Android:
 * сохранение и восстановление должны быть симметричны, иначе кэш после
 * перезапуска покажет чужие или обнулённые цифры.
 */
internal object PlusVibeStatsCodec {
    private const val SAVED_AT = "savedAt"
    private const val BALANCE = "balance"
    private const val LIMITS = "limits"
    private const val USAGE = "usage"
    private const val AMOUNT = "amount"
    private const val CURRENCY = "currency"
    private const val BONUS_TOTAL = "bonusTotal"
    private const val BONUS_ORIGINAL = "bonusOriginal"
    private const val BONUS_EXPIRES_AT = "bonusExpiresAt"
    private const val SOFT_LIMIT = "softLimitUsd"
    private const val HARD_LIMIT = "hardLimitUsd"
    private const val SYSTEM_HARD_LIMIT = "systemHardLimitUsd"

    fun encode(snapshot: PlusVibeStatsSnapshot): String =
        JSONObject()
            .put(SAVED_AT, snapshot.savedAt)
            .put(BALANCE, snapshot.balance?.let(::balanceJson) ?: JSONObject.NULL)
            .put(LIMITS, snapshot.limits?.let(::limitsJson) ?: JSONObject.NULL)
            .put(USAGE, snapshot.usage?.let(PlusVibeUsageCodec::json) ?: JSONObject.NULL)
            .toString()

    fun decode(raw: String): PlusVibeStatsSnapshot? {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return PlusVibeStatsSnapshot(
            balance = root.optJSONObject(BALANCE)?.let(::balance),
            limits = root.optJSONObject(LIMITS)?.let(::limits),
            usage = root.optJSONObject(USAGE)?.let(PlusVibeUsageCodec::parse),
            savedAt = root.optLong(SAVED_AT),
        )
    }

    private fun balanceJson(value: PlusVibeBalance): JSONObject =
        JSONObject()
            .put(AMOUNT, value.balance)
            .put(CURRENCY, value.currency)
            .put(BONUS_TOTAL, value.bonusTotal ?: JSONObject.NULL)
            .put(BONUS_ORIGINAL, value.bonusOriginal ?: JSONObject.NULL)
            .put(BONUS_EXPIRES_AT, value.bonusExpiresAt ?: JSONObject.NULL)

    private fun balance(item: JSONObject): PlusVibeBalance =
        PlusVibeBalance(
            balance = item.optDouble(AMOUNT),
            currency = item.optString(CURRENCY),
            bonusTotal = item.nullableDouble(BONUS_TOTAL),
            bonusOriginal = item.nullableDouble(BONUS_ORIGINAL),
            bonusExpiresAt = item.nullableString(BONUS_EXPIRES_AT),
        )

    private fun limitsJson(value: PlusVibeLimits): JSONObject =
        JSONObject()
            .put(SOFT_LIMIT, value.softLimitUsd ?: JSONObject.NULL)
            .put(HARD_LIMIT, value.hardLimitUsd ?: JSONObject.NULL)
            .put(SYSTEM_HARD_LIMIT, value.systemHardLimitUsd ?: JSONObject.NULL)

    private fun limits(item: JSONObject): PlusVibeLimits =
        PlusVibeLimits(
            softLimitUsd = item.nullableDouble(SOFT_LIMIT),
            hardLimitUsd = item.nullableDouble(HARD_LIMIT),
            systemHardLimitUsd = item.nullableDouble(SYSTEM_HARD_LIMIT),
        )

    private fun JSONObject.nullableDouble(name: String): Double? =
        if (!has(name) || isNull(name)) null else optDouble(name)

    private fun JSONObject.nullableString(name: String): String? =
        if (!has(name) || isNull(name)) null else optString(name)
}
