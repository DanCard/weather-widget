package com.weatherwidget.shared.graph

/**
 * Splits an observed temperature curve into contiguous runs wherever consecutive actual samples
 * are separated by more than [MAX_BRIDGE_MS], so neither Android nor desktop draws a straight
 * line across multi-hour observation gaps (e.g. after device power-off or long sleep).
 *
 * Matches `ActualTemperatureSeriesBuilder`'s 3-hour carry/interpolation/extrapolation horizon
 * (plans/261220-official-dominant-and-actual-line-gaps.md).
 */
object ActualTemperatureLineSegments {
    const val MAX_BRIDGE_MS = 3 * 60 * 60 * 1000L

    fun <T> split(
        points: List<T>,
        timeMsOf: (T) -> Long,
        maxBridgeMs: Long = MAX_BRIDGE_MS,
    ): List<List<T>> {
        if (points.isEmpty()) return emptyList()
        val result = mutableListOf<MutableList<T>>()
        var current = mutableListOf(points.first())
        result += current
        for (i in 1 until points.size) {
            val prev = points[i - 1]
            val next = points[i]
            if (timeMsOf(next) - timeMsOf(prev) > maxBridgeMs) {
                current = mutableListOf()
                result += current
            }
            current += next
        }
        return result
    }
}
