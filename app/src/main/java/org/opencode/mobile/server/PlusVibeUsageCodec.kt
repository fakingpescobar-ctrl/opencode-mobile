package org.opencode.mobile.server

import org.json.JSONArray
import org.json.JSONObject

/** JSON-кодек журнала `/usage` для снапшота статистики. */
internal object PlusVibeUsageCodec {
    private const val ENTRIES = "entries"
    private const val CREATED_AT = "createdAt"
    private const val MODEL = "model"
    private const val ROUTE = "route"
    private const val PROMPT_TOKENS = "promptTokens"
    private const val COMPLETION_TOKENS = "completionTokens"
    private const val CACHE_READ_TOKENS = "cacheReadTokens"
    private const val PRICE_RUB = "priceRub"
    private const val STATUS = "status"
    private const val ENDPOINT = "endpoint"

    fun json(value: PlusVibeUsage): JSONObject =
        JSONObject().put(ENTRIES, JSONArray(value.entries.map(::entryJson)))

    fun parse(item: JSONObject): PlusVibeUsage {
        val entries = item.optJSONArray(ENTRIES)
        return PlusVibeUsage(
            if (entries == null) {
                emptyList()
            } else {
                (0 until entries.length()).mapNotNull { index ->
                    entries.optJSONObject(index)?.let(::entry)
                }
            },
        )
    }

    private fun entryJson(value: PlusVibeUsageEntry): JSONObject =
        JSONObject()
            .put(CREATED_AT, value.createdAt)
            .put(MODEL, value.model)
            .put(ROUTE, value.route)
            .put(PROMPT_TOKENS, value.promptTokens)
            .put(COMPLETION_TOKENS, value.completionTokens)
            .put(CACHE_READ_TOKENS, value.cacheReadTokens)
            .put(PRICE_RUB, value.priceRub)
            .put(STATUS, value.status)
            .put(ENDPOINT, value.endpoint)

    private fun entry(item: JSONObject): PlusVibeUsageEntry =
        PlusVibeUsageEntry(
            createdAt = item.optString(CREATED_AT),
            model = item.optString(MODEL),
            route = item.optString(ROUTE),
            promptTokens = item.optLong(PROMPT_TOKENS),
            completionTokens = item.optLong(COMPLETION_TOKENS),
            cacheReadTokens = item.optLong(CACHE_READ_TOKENS),
            priceRub = item.optDouble(PRICE_RUB),
            status = item.optString(STATUS),
            endpoint = item.optString(ENDPOINT),
        )
}
