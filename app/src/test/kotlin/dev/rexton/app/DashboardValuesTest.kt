package dev.rexton.app

import dev.rexton.core.*
import org.junit.Assert.*
import org.junit.Test

class DashboardValuesTest {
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
}
