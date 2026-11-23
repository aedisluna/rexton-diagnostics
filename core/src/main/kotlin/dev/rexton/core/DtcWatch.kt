package dev.rexton.core

data class DtcChange(val previousTimestamp: String?,val timestamp: String,
    val before: List<Dtc>?,val after: List<Dtc>) {
    val baseline: Boolean get()=before==null
}

/** Monotonic scheduling, bounded failure backoff, and last VALID list shared with manual reads. */
class DtcWatch(private val now: ()->Long = System::nanoTime) {
    companion object { val intervals=listOf(0,5,10,15,30) }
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
    @Synchronized fun observe(read:KwpDtcRead,timestamp:String): DtcChange? {
        lastAttempt=now();failed=!read.valid
        if(!read.valid)return null // NO DATA does not mean an empty list.
        val codes=read.codes.sortedWith(compareBy({it.ecu},{it.code},{it.statusByte}))
        val change=if(previous!=codes)DtcChange(previousTimestamp,timestamp,previous,codes)else null
        previous=codes;previousTimestamp=timestamp
        return change
    }
}
