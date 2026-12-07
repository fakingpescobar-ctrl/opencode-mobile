package org.opencode.mobile.media

/** Проверенный свайп по экранным координатам: прокрутка там, где в дереве нет кнопки. */
data class MediaUiSwipeSpec(
    val fromX: Int,
    val fromY: Int,
    val toX: Int,
    val toY: Int,
    val durationMs: Long,
)

/**
 * Граница доверия для `POST /v1/ui/swipe`.
 *
 * Координаты проверяются до службы: жест по отрицательной или нулевой длине не
 * «немного не туда», а ошибка вызова, и Unterminated-жест лучше не отправлять.
 */
object MediaUiSwipeRequestValidator {
    const val DEFAULT_DURATION_MS = 300L
    const val MIN_DURATION_MS = 100L
    const val MAX_DURATION_MS = 2_000L
    const val MAX_COORDINATE = 20_000

    fun swipe(
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int,
        durationMs: Long?,
    ): MediaUiSwipeSpec {
        requireCoordinate("from_x", fromX)
        requireCoordinate("from_y", fromY)
        requireCoordinate("to_x", toX)
        requireCoordinate("to_y", toY)
        require(fromX != toX || fromY != toY) { "swipe start and end must differ" }
        val duration = durationMs ?: DEFAULT_DURATION_MS
        require(duration in MIN_DURATION_MS..MAX_DURATION_MS) {
            "duration_ms must be between $MIN_DURATION_MS and $MAX_DURATION_MS"
        }
        return MediaUiSwipeSpec(fromX, fromY, toX, toY, duration)
    }

    private fun requireCoordinate(
        name: String,
        value: Int,
    ) {
        require(value in 0..MAX_COORDINATE) { "$name must be between 0 and $MAX_COORDINATE" }
    }
}
