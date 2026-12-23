package dev.rexton.app

import dev.rexton.core.*
import org.junit.Assert.*
import org.junit.Test

class DashboardValuesTest {
    @Test fun automaticPauseHasItsOwnStatusOnDashboardAndInNotification() {
        val state = DiagnosticState(connected = true, legacyProfile = true, engineStopAutoPaused = true)
        assertEquals("Автопауза после остановки двигателя", kwpDashboardSummary(state).status)
        assertEquals("Автопауза после остановки двигателя", RecordingPolicy.notificationText(state))
        val active = state.copy(polling = true, backgroundRequested = true, backgroundActive = true, recording = "drive")
        assertEquals("Идут опрос и запись", kwpDashboardSummary(active).status)
        assertEquals("Опрос идёт", kwpDashboardSummary(active.copy(recording=null)).status)
        assertTrue(RecordingPolicy.needsWakeLock(active))
        assertFalse(RecordingPolicy.needsWakeLock(active.copy(polling = false)))
    }
    private fun reading(value: Double?,status: String)=KwpReading(LegacyKwpDecoder.metrics.first(),"10",value,0,status,null,null,"2026-11-20T00:00:00Z")
    @Test fun realZeroIsVisibleButAbsentOrInvalidDataNeverBecomesZero() {
        assertEquals(0.0,kwpTileValue(reading(0.0,"CANDIDATE_VALUE"),true)!!,0.0)
        assertNull(kwpTileValue(reading(null,"NO_DATA"),true))
        for(status in listOf("STALE_OR_INTERRUPTED","AWAITING_DATA","UNRECOGNIZED_LAYOUT","UNVERIFIED_RAW_FF"))assertNull(kwpTileValue(reading(800.0,status),true))
    }
    @Test fun disconnectedLiveValuesAreHiddenButHistoricalReplayRemainsVisible() {
        val r=reading(800.0,"CANDIDATE_VALUE")
        assertNull(kwpTileValue(r,false))
        assertEquals(800.0,kwpTileValue(r,false,recordingPlayback=true)!!,0.0)
        assertNull(kwpTileValue(r.copy(status="STALE_OR_INTERRUPTED"),false,recordingPlayback=true))
    }

    @Test fun connectionLossAndRecoveryDoNotLookLikeManualPause() {
        val stale = reading(null,"STALE_OR_INTERRUPTED")
        val offline = DiagnosticState(legacyProfile=true,kwpReadings=listOf(stale))
        assertEquals(KwpDashboardSummary("Нет соединения"),kwpDashboardSummary(offline))
        assertEquals(KwpDashboardSummary("Восстановление связи…"),kwpDashboardSummary(offline.copy(reconnecting=true)))
        assertEquals(KwpDashboardSummary("Восстановление ответа ECU…"),
            kwpDashboardSummary(offline.copy(connected=true,polling=true,ecuRecovering=true,kwpCycleMs=400.0)))
        assertEquals(KwpDashboardSummary("Опрос остановлен"),kwpDashboardSummary(offline.copy(connected=true)))
    }

    @Test fun lastDisplayedTimeComesFromAReadingRatherThanAFailedAttempt() {
        val sample = reading(0.0,"CANDIDATE_VALUE")
        val failure = reading(null,"NO_DATA").copy(updated="2026-11-20T00:01:00Z")
        val state = DiagnosticState(connected=true,legacyProfile=true,kwpReadings=listOf(sample,failure))
        val detail = "Последнее показание в ${displayTime(sample.updated)}"
        assertEquals(detail,kwpDashboardSummary(state).detail)
        assertEquals(KwpDashboardSummary("Запись поездки",detail),
            kwpDashboardSummary(state.copy(connected=false,dataSource="recording")))
        assertEquals(KwpDashboardSummary("Опрос на паузе",detail),
            kwpDashboardSummary(state.copy(kwpReadings=listOf(sample))))
    }
}
