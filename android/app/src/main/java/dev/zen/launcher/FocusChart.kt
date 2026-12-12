package dev.zen.launcher

import kotlin.math.ln

// Three equal, whole-minute intervals keep the labels legible at every scale.
private val chartSteps = intArrayOf(3, 6, 15, 30, 45, 60, 90, 120, 180, 240, 360, 540, 720, 900, 1080, 1260, 1440)

internal fun chartCeilingMinutes(maxMs: Long): Int {
    if (maxMs <= 0) return chartSteps.first()
    val minutes = 1 + (maxMs - 1) / 60_000
    return chartSteps.firstOrNull { it >= minutes }
        ?: (((minutes + 179) / 180).coerceAtMost(Int.MAX_VALUE / 180L) * 180).toInt()
}

/** Use one scale across months, with visible short sessions and headroom up to four hours. */
internal fun calendarDayTint(ms: Long): Float {
    if (ms <= 0) return 0f
    val fraction = ln(1.0 + ms / 360_000.0) / ln(41.0)
    return (.07 + .35 * fraction.coerceIn(0.0, 1.0)).toFloat()
}

internal fun chartIndexAt(x: Float, width: Float, count: Int): Int =
    (x / width.coerceAtLeast(1f) * count).toInt().coerceIn(0, count - 1)
