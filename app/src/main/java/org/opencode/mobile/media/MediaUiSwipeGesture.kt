package org.opencode.mobile.media

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path

/**
 * A swipe is a stroke with a duration: the same dispatch path as a tap, a longer line.
 *
 * Живёт отдельным файлом, а не рядом с tap: у службы уже упирается в
 * TooManyFunctions, и жест прокрутки — единственная функция, которую можно
 * вынести без потери смысла.
 */
internal fun AccessibilityService.gestureSwipe(
    spec: MediaUiSwipeSpec,
    onSettled: (Boolean) -> Unit,
) {
    val path =
        Path().apply {
            moveTo(spec.fromX.toFloat(), spec.fromY.toFloat())
            lineTo(spec.toX.toFloat(), spec.toY.toFloat())
        }
    val stroke = GestureDescription.StrokeDescription(path, 0, spec.durationMs)
    dispatchGesture(
        GestureDescription.Builder().addStroke(stroke).build(),
        object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(description: GestureDescription?) {
                onSettled(true)
            }

            override fun onCancelled(description: GestureDescription?) {
                onSettled(false)
            }
        },
        null,
    )
}
