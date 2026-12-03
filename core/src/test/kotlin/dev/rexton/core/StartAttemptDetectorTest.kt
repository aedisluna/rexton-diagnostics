package dev.rexton.core

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StartAttemptDetectorTest {
    private fun sample(ms: Long, rpm: Double, epoch: Long = 1, nanos: Long? = null) =
        StartSample(StartStamp(Instant.ofEpochMilli(ms), epoch, nanos), rpm)

    @Test fun failedAttemptAndLaterSuccessHaveSeparateTransitions() {
        val starts = mutableListOf<ObservedStart>()
        val detector = StartAttemptDetector(starts::add)
        listOf(
            sample(0, 0.0), sample(400, 160.0), sample(800, 160.0), sample(1200, 0.0),
            sample(1800, 192.0), sample(2200, 224.0), sample(2600, 768.0),
            sample(3200, 800.0), sample(3700, 768.0), sample(4200, 0.0)
        ).forEach(detector::record)
        detector.finish()

        assertEquals(listOf(StartOutcome.FAILED, StartOutcome.SUCCESS), starts.map { it.outcome })
        assertEquals(1200L, starts.first().transition.stamp.timestamp.toEpochMilli())
        assertEquals(2600L, starts.last().transition.stamp.timestamp.toEpochMilli())
        assertEquals(3700L, starts.last().lastObserved.stamp.timestamp.toEpochMilli())
    }

    @Test fun discontinuitiesDoNotTurnLostCrankingIntoAFailedOrSuccessfulAttempt() {
        val starts = mutableListOf<ObservedStart>()
        val detector = StartAttemptDetector(starts::add)
        listOf(sample(0, 0.0), sample(500, 160.0), sample(950, 192.0)).forEach(detector::record)
        detector.interrupt()
        listOf(sample(1500, 768.0, 2), sample(2000, 768.0, 2), sample(2500, 768.0, 2),
            sample(3000, 0.0, 2), sample(5700, 160.0, 2), sample(6100, 160.0, 3)).forEach(detector::record)
        detector.finish()

        val interrupted = starts.single()
        assertEquals(StartOutcome.INDETERMINATE, interrupted.outcome)
        assertEquals(StartOutcomeReason.COMMUNICATION_GAP, interrupted.reason)
        assertEquals(950L, interrupted.lastObserved.stamp.timestamp.toEpochMilli())
    }

    @Test fun briefRunningSpikeIsIndeterminateAndStartupAlreadyRunningDoesNotCreateAnAttempt() {
        val starts = mutableListOf<ObservedStart>()
        val detector = StartAttemptDetector(starts::add)
        listOf(sample(0, 800.0), sample(600, 768.0), sample(1200, 0.0), sample(1800, 160.0),
            sample(2200, 416.0), sample(2600, 0.0)).forEach(detector::record)
        detector.finish()
        assertEquals(StartOutcomeReason.INSUFFICIENT_START_EVIDENCE, starts.single().reason)
    }

    @Test fun monotonicClockSurvivesWallClockJumpAndAllowsSuccessWithCrankingMissed() {
        val starts = mutableListOf<ObservedStart>()
        val detector = StartAttemptDetector(starts::add)
        listOf(sample(20000, 0.0, nanos = 100_000_000), sample(10, 768.0, nanos = 600_000_000),
            sample(510, 768.0, nanos = 1_100_000_000), sample(1010, 800.0, nanos = 1_600_000_000))
            .forEach(detector::record)
        detector.finish()
        val attempt = starts.single()
        assertEquals(StartOutcome.SUCCESS, attempt.outcome)
        assertTrue(attempt.cranking.isEmpty())
    }
}
