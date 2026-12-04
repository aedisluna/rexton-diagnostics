package dev.rexton.app

data class HistoryViewport(val start: Long, val end: Long) {
    val span: Long get() = end - start

    fun zoom(factor: Double, bounds: HistoryViewport): HistoryViewport {
        val width = (span * factor).toLong().coerceIn(minOf(2_000, bounds.span), bounds.span)
        return fit(start + (span - width) / 2, width, bounds)
    }

    fun move(offset: Long, bounds: HistoryViewport): HistoryViewport = fit(start + offset, span, bounds)

    private fun fit(left: Long, width: Long, bounds: HistoryViewport): HistoryViewport {
        val start = left.coerceIn(bounds.start, bounds.end - width)
        return HistoryViewport(start, start + width)
    }
}

/** Preserves first/last and extrema per bucket, while remembering breaks in the original series. */
internal class HistoryBuckets(private val start: Long, private val width: Long) {
    private class Bucket(val first: HistoryPoint) {
        var last = first
        private var low: HistoryPoint? = first.takeIf { it.value != null }
        private var high: HistoryPoint? = low

        fun add(point: HistoryPoint) {
            last = point
            val value = point.value ?: return
            if (value < (low?.value ?: Double.POSITIVE_INFINITY)) low = point
            if (value > (high?.value ?: Double.NEGATIVE_INFINITY)) high = point
        }

        fun points(): List<HistoryPoint> = listOfNotNull(first, low, high, last).distinct().sortedBy { it.time }
    }

    private val buckets = sortedMapOf<Long, Bucket>()
    private var previous: HistoryPoint? = null
    private var segment = 0

    fun add(point: HistoryPoint) {
        if (previous?.let { !SessionHistory.connected(it, point) } == true) segment++
        previous = point
        val marked = point.copy(segment = segment)
        buckets.getOrPut((point.time - start) / width) { Bucket(marked) }.add(marked)
    }

    fun points(): List<HistoryPoint> = buckets.values.flatMap { it.points() }
}
