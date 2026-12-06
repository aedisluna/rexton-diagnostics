package dev.rexton.core

data class DtcStatusChange(val ecu: String?, val code: String, val before: Set<Int?>, val after: Set<Int?>)

data class DtcChange(val previousTimestamp: String?, val timestamp: String,
    val before: List<Dtc>?, val after: List<Dtc>, val compositionChanged: Boolean,
    val statusChanges: List<DtcStatusChange>) {
    val baseline: Boolean get() = before == null
}

enum class DtcWatchMode(val seconds: Int?) {
    OFF(0), EVERY_5(5), EVERY_10(10), EVERY_15(15), EVERY_30(30), CHECK_ENGINE(null)
}

/** Monotonic scheduling, bounded failure backoff, and last VALID list shared with manual reads. */
class DtcWatch(private val now: ()->Long = System::nanoTime) {
    companion object { val intervals = DtcWatchMode.entries.mapNotNull { it.seconds } }
    private var lastAttempt: Long?=null
    private var failed=false
    private var previous: List<Dtc>?=null
    private var previousTimestamp: String?=null
    @Synchronized fun reset() { lastAttempt=null;failed=false;previous=null;previousTimestamp=null }
    @Synchronized fun due(seconds:Int): Boolean {
        require(seconds in intervals)
        if(seconds==0)return false
        val elapsed=lastAttempt?.let{now()-it} ?: return true
        return elapsed>=maxOf(seconds,if(failed)30 else 0)*1_000_000_000L
    }
    @Synchronized fun dueForMil(firstHighAtNanos: Long): Boolean {
        val attempt = lastAttempt ?: return true
        return now() - attempt >= 0L && attempt < firstHighAtNanos &&
            (!failed || now() - attempt >= 30_000_000_000L)
    }

    @Synchronized fun observe(read:KwpDtcRead,timestamp:String): DtcChange? {
        lastAttempt=now();failed=!read.valid
        if(!read.valid)return null // NO DATA does not mean an empty list.
        fun statuses(codes: List<Dtc>) = codes.groupBy { it.ecu to it.code.uppercase(java.util.Locale.ROOT) }
            .mapValues { (_, entries) -> entries.map(Dtc::statusByte).toSet() }

        val before = previous
        val codes = read.codes.toList()
        val oldStatuses = before?.let(::statuses).orEmpty()
        val newStatuses = statuses(codes)
        val compositionChanged = before != null && oldStatuses.keys != newStatuses.keys
        val statusChanges = oldStatuses.keys.intersect(newStatuses.keys).mapNotNull { key ->
            val old = oldStatuses.getValue(key)
            val new = newStatuses.getValue(key)
            if (old == new) null else DtcStatusChange(key.first, key.second, old, new)
        }
        val change = if (before == null || compositionChanged || statusChanges.isNotEmpty())
            DtcChange(previousTimestamp, timestamp, before, codes, compositionChanged, statusChanges) else null
        previous = codes
        previousTimestamp = timestamp
        return change
    }
}
