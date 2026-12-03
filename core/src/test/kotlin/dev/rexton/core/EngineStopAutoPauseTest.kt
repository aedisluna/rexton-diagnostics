package dev.rexton.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineStopAutoPauseTest {
    @Test fun pausesAfterThreeMinutesOfFreshZeroRpmFollowingEngineOperation() {
        val timer = afterRunning()
        zeroThrough(timer, 2, 181)
        assertTrue(timer.observe(0.0, seconds(182)))
    }

    @Test fun ignitionOnAndFailedCrankingDoNotArmTheTimer() {
        val timer = EngineStopAutoPause()
        zeroThrough(timer, 0, 185)
        assertFalse(timer.observe(192.0, seconds(186)))
        assertFalse(timer.observe(448.0, seconds(187)))
        zeroThrough(timer, 188, 369)
    }

    @Test fun restartCancelsCountdownAndNextStopGetsAFullDelay() {
        val timer = afterRunning()
        zeroThrough(timer, 2, 181)
        assertFalse(timer.observe(768.0, seconds(182)))
        zeroThrough(timer, 183, 362)
        assertTrue(timer.observe(0.0, seconds(363)))
    }

    @Test fun missingOrRepeatedSamplesRestartTheCountdown() {
        val timer = afterRunning()
        zeroThrough(timer, 2, 181)
        assertFalse(timer.observe(null, seconds(182)))
        assertFalse(timer.observe(0.0, seconds(181)))
        zeroThrough(timer, 183, 362)
        assertTrue(timer.observe(0.0, seconds(363)))
    }

    @Test fun stalledSamplingAndRecoveryDoNotCountTowardTheDelay() {
        val timer = afterRunning()
        zeroThrough(timer, 2, 181)
        zeroThrough(timer, 188, 367)
        timer.interrupt()
        zeroThrough(timer, 368, 547)
        assertTrue(timer.observe(0.0, seconds(548)))
    }

    private fun afterRunning() = EngineStopAutoPause().also {
        assertFalse(it.observe(736.0, seconds(0)))
        assertFalse(it.observe(736.0, seconds(1)))
    }

    private fun zeroThrough(timer: EngineStopAutoPause, from: Long, to: Long) {
        for (elapsed in from..to) {
            assertFalse("Paused at ${elapsed}s", timer.observe(0.0, seconds(elapsed)))
        }
    }

    private fun seconds(value: Long) = value * 1_000_000_000L
}
