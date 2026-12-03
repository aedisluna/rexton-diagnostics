package dev.rexton.core

/**
 * One instance belongs to one ordinary polling run. Only fresh OEM RPM samples
 * from that run can establish engine activity or time the stop.
 */
class EngineStopAutoPause {
    private var lastSampleNanos: Long? = null
    private var runningSinceNanos: Long? = null
    private var stoppedSinceNanos: Long? = null
    private var observedRunning = false

    fun interrupt() {
        runningSinceNanos = null
        stoppedSinceNanos = null
    }

    fun observe(rpm: Double?, receivedNanos: Long?): Boolean {
        if (rpm == null || !rpm.isFinite() || rpm < 0 || receivedNanos == null) {
            interrupt()
            return false
        }

        val previous = lastSampleNanos
        if (previous != null) {
            if (receivedNanos <= previous) {
                interrupt()
                return false
            }
            if (receivedNanos - previous > MAX_SAMPLE_GAP_NANOS) interrupt()
        }
        lastSampleNanos = receivedNanos

        if (rpm >= ENGINE_RUNNING_RPM_THRESHOLD) {
            val since = runningSinceNanos ?: receivedNanos.also { runningSinceNanos = it }
            if (receivedNanos - since >= MIN_RUNNING_NANOS) observedRunning = true
        } else {
            runningSinceNanos = null
        }

        if (rpm != 0.0 || !observedRunning) {
            stoppedSinceNanos = null
            return false
        }
        val since = stoppedSinceNanos ?: receivedNanos.also { stoppedSinceNanos = it }
        return receivedNanos - since >= STOPPED_NANOS
    }

    private companion object {
        const val MIN_RUNNING_NANOS = 1_000_000_000L
        const val MAX_SAMPLE_GAP_NANOS = 5_000_000_000L
        const val STOPPED_NANOS = 180_000_000_000L
    }
}
