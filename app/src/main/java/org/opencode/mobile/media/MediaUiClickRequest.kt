package org.opencode.mobile.media

/** Проверенная команда «найди узел в окне приложения и нажми» для моста агента. */
data class MediaUiClickSpec(
    val target: MediaUiTarget,
    val action: MediaUiAction,
    val timeoutMs: Long,
)

/**
 * Граница доверия для `POST /v1/ui/click`.
 *
 * Проверки селекторов и таймаута живут здесь, а не в обработчике маршрута: у нажатия
 * в чужом окне цена ошибки выше, чем у чтения статуса, поэтому «нашлось что-то
 * похожее» не должно доходить до [MediaUiAutomationService].
 */
object MediaUiClickRequestValidator {
    const val DEFAULT_TIMEOUT_MS = 5_000L

    @Suppress("LongParameterList")
    fun click(
        packageName: String,
        textContains: List<String>,
        contentDescriptions: List<String>,
        resourceIds: List<String>,
        bounds: MediaUiBounds?,
        action: String?,
        text: String?,
        timeoutMs: Long?,
    ): MediaUiClickSpec {
        val cleanPackage = packageName.trim()
        require(cleanPackage.isNotEmpty()) { "package is required" }
        val kind = action?.trim()?.takeIf { it.isNotEmpty() } ?: MediaUiAction.CLICK
        val parsedAction = MediaUiAction.parse(kind, text)
        val budget = timeoutMs ?: DEFAULT_TIMEOUT_MS
        require(budget in MediaUiJob.MIN_TIMEOUT_MS..MediaUiJob.MAX_TIMEOUT_MS) {
            "timeout_ms must be between ${MediaUiJob.MIN_TIMEOUT_MS} and ${MediaUiJob.MAX_TIMEOUT_MS}"
        }
        val target =
            MediaUiTarget(
                packageName = cleanPackage,
                textContains = textContains.map(String::trim).filter(String::isNotEmpty),
                contentDescriptions = contentDescriptions.map(String::trim).filter(String::isNotEmpty),
                resourceIds = resourceIds.map(String::trim).filter(String::isNotEmpty),
                bounds = bounds,
            )
        require(!parsedAction.requiresSelector || target.hasSelector) {
            "a ${parsedAction.kind} job needs a selector: text, content_description, resource_id or bounds"
        }
        return MediaUiClickSpec(target, parsedAction, budget)
    }
}
