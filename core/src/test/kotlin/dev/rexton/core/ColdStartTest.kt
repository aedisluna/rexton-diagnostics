package dev.rexton.core

import org.junit.Assert.*
import org.junit.Test

class ColdStartTest {
    @Test fun ratesFollowValidArrivalsIndependentlyAndResetOnMissingData() {
        val tracker=ColdStartTracker()
        assertNull(tracker.sampleRate("rpm",0,true))
        assertNull(tracker.sampleRate("pressure",100_000_000,true))
        assertEquals(2.0,tracker.sampleRate("rpm",500_000_000,true)!!,0.0)
        assertEquals(1.0,tracker.sampleRate("pressure",1_100_000_000,true)!!,0.0)
        assertNull(tracker.sampleRate("rpm",1_500_000_000,false))
        assertNull(tracker.sampleRate("rpm",5_000_000_000,true))
        assertEquals(4.0,tracker.sampleRate("rpm",5_250_000_000,true)!!,0.0)
    }

    @Test fun recordingClassifiesObservedProgressAndAllowsRepeatedAttempts() {
        val t=ColdStartTracker()
        assertEquals(ColdStartPhase.ENGINE_STOPPED,t.phase(0.0,0L))
        assertEquals(ColdStartPhase.CRANKING_STARTED,t.phase(160.0,500_000_000))
        assertEquals(ColdStartPhase.SUSTAINED_CRANKING,t.phase(160.0,1_000_000_000))
        assertEquals(ColdStartPhase.POSSIBLE_FIRST_FIRING,t.phase(192.0,1_500_000_000))
        assertEquals(ColdStartPhase.ENGINE_STOPPED,t.phase(0.0,2_000_000_000))
        assertEquals(ColdStartPhase.CRANKING_STARTED,t.phase(160.0,3_000_000_000))
        assertEquals(ColdStartPhase.RUNNING,t.phase(768.0,4_000_000_000))
        assertEquals(ColdStartPhase.IDLE_STABILIZING,t.phase(800.0,5_000_000_000))
        assertEquals(ColdStartPhase.AFTER_START,t.phase(768.0,14_000_000_000))
    }

    @Test fun fallbackStopsFailedPidsAndPreservesAnIndependentSource() {
        val schedule=ColdStartPidSchedule(setOf(StartPid.RPM,StartPid.RAIL_GAUGE,StartPid.RAIL_ABSOLUTE,StartPid.COOLANT))
        assertEquals(StartPid.RPM,schedule.next())
        assertEquals(StartPid.RAIL_GAUGE,schedule.next())
        schedule.stopPolling(StartPid.RPM)
        assertEquals(StartPid.RAIL_GAUGE,schedule.next())
        schedule.stopPolling(StartPid.RAIL_GAUGE)
        assertEquals(StartPid.RAIL_ABSOLUTE,schedule.next())
        schedule.stopPolling(StartPid.RAIL_ABSOLUTE)
        assertNull(schedule.next())
    }

    @Test fun resolutionComesFromDistinctValuesInAnyOrder() {
        val resolution=RpmResolution()
        resolution.observe(160.0)
        resolution.observe(160.0)
        assertNull(resolution.minStep)
        resolution.observe(192.0)
        assertEquals(32.0,resolution.minStep!!,0.0)
        assertFalse(resolution.nonMultipleOf32)
        resolution.observe(160.25)
        assertEquals(.25,resolution.minStep!!,0.0)
        assertTrue(resolution.nonMultipleOf32)
    }
}
