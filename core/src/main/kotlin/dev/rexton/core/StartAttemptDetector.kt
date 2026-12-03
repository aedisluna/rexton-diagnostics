package dev.rexton.core

import java.time.Duration
import java.time.Instant

data class StartStamp(val timestamp: Instant, val epoch: Long?, val monotonicNanos: Long?) {
    fun sharesMonotonicClock(other: StartStamp): Boolean =
        epoch == other.epoch && monotonicNanos != null && other.monotonicNanos != null

    fun secondsUntil(other: StartStamp): Double = if (sharesMonotonicClock(other)) {
        (other.monotonicNanos!! - monotonicNanos!!) / 1e9
    } else {
        val duration = Duration.between(timestamp, other.timestamp)
        duration.seconds + duration.nano / 1e9
    }
}

data class StartSample(val stamp: StartStamp, val value: Double, val commandId: Long? = null)
enum class StartOutcome { SUCCESS, FAILED, INDETERMINATE }
enum class StartOutcomeReason {
    SUSTAINED_RUNNING_OBSERVED, RETURNED_TO_ZERO, INSUFFICIENT_START_EVIDENCE,
    COMMUNICATION_GAP, POLLING_ENDED, END_OF_LOG
}

data class ObservedStart(
    val lastZero: StartSample,
    val firstPositive: StartSample,
    val firstRunning: StartSample?,
    val cranking: List<StartSample>,
    val lastObserved: StartSample,
    val transition: StartSample,
    val outcome: StartOutcome,
    val reason: StartOutcomeReason
)

/** Classifies RPM transitions in recorded order. No transport or wall-clock scheduling. */
class StartAttemptDetector(private val onAttempt: (ObservedStart) -> Unit) {
    private class Pending(val lastZero: StartSample, val firstPositive: StartSample) {
        val cranking = mutableListOf<StartSample>()
        var firstRunning: StartSample? = null
        var runningSince: StartSample? = null
        var runningSamples = 0
    }

    private var previous: StartSample? = null
    private var pending: Pending? = null

    fun record(sample: StartSample) {
        val prior = previous
        if (prior != null && (prior.stamp.epoch != sample.stamp.epoch ||
                prior.stamp.secondsUntil(sample.stamp).let { it <= 0.0 || it > MAX_GAP_SECONDS })) {
            interrupt()
        }
        previous?.let { last ->
            if (pending == null && last.value == 0.0 && sample.value > 0) pending = Pending(last, sample)
        }
        pending?.let { start ->
            when {
                sample.value == 0.0 -> {
                    val failed = start.cranking.size >= 2 && start.firstRunning == null
                    complete(
                        sample, sample,
                        if (failed) StartOutcome.FAILED else StartOutcome.INDETERMINATE,
                        if (failed) StartOutcomeReason.RETURNED_TO_ZERO else StartOutcomeReason.INSUFFICIENT_START_EVIDENCE
                    )
                }
                sample.value < ENGINE_RUNNING_RPM_THRESHOLD -> {
                    start.cranking += sample
                    start.runningSince = null
                    start.runningSamples = 0
                }
                else -> {
                    if (start.firstRunning == null) start.firstRunning = sample
                    val since = start.runningSince ?: sample.also { start.runningSince = it }
                    start.runningSamples++
                    if (start.runningSamples >= 3 && since.stamp.secondsUntil(sample.stamp) >= 1.0) {
                        complete(sample, since, StartOutcome.SUCCESS, StartOutcomeReason.SUSTAINED_RUNNING_OBSERVED)
                    }
                }
            }
        }
        previous = sample
    }

    fun interrupt(reason: StartOutcomeReason = StartOutcomeReason.COMMUNICATION_GAP) {
        previous?.let { complete(it, it, StartOutcome.INDETERMINATE, reason) }
        previous = null
    }

    fun finish() = interrupt(StartOutcomeReason.END_OF_LOG)

    private fun complete(last: StartSample, transition: StartSample, outcome: StartOutcome, reason: StartOutcomeReason) {
        val start = pending ?: return
        pending = null
        onAttempt(ObservedStart(start.lastZero, start.firstPositive, start.firstRunning, start.cranking.toList(),
            last, transition, outcome, reason))
    }

    companion object {
        const val MAX_GAP_SECONDS = 2.5
    }
}
