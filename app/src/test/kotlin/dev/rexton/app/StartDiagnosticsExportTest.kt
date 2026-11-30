package dev.rexton.app

import dev.rexton.core.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StartDiagnosticsExportTest {
    @Test fun exchangeTimingAndZeroPressureSurviveAndStaySeparateFromTheOemCandidate() {
        val time=ExchangeTime("2026-11-30T06:00:00Z",1_000_000,"2026-11-30T06:00:00.080Z",81_000_000)
        val reply=ElmReply(StartPidRequest(0x23),"84F11041230000E9",ReplyStatus.OK,1,12,time)
        val sample=StartPidDiscovery.interpret(reply.command as StartPidRequest,reply,5,"10")
        val row=JSONObject().put("type","cold_start_pid").put("timestamp",time.receivedAt).mode01(sample)
        assertEquals("fuelRailPressureActual",row.getString("metric_id"))
        assertEquals(0.0,row.getDouble("value"),0.0)
        assertEquals("STANDARD_OBD_MODE_01",row.getString("measurement_source"))
        assertEquals(80.0,row.getDouble("request_duration_ms"),0.0)
        assertEquals(time.sentAt,row.getString("request_sent_at"))
        assertEquals(reply.body,row.getString("raw_hex"))

        val legacy=LegacyKwpDecoder.metrics.first{it.id=="rail_pressure"}
        val candidate=KwpReading(legacy,"10",250.0,25,"CANDIDATE_VALUE","legacy","payload",time.sentAt)
        val oem=KwpReadingExport.event(JSONObject().put("type","kwp_reading"),candidate,11)
        assertEquals("rail_pressure",oem.getString("metric_id"))
        assertEquals("UNVERIFIED_TARGET_CANDIDATE",oem.getString("pressure_role"))
        val history=SessionHistory.read(null){consume->listOf(oem,row).forEach(consume)}
        assertEquals(0.0,history.series.single{it.id=="fuelRailPressureActual"}.points.single().value!!,0.0)
        assertEquals(250.0,history.series.single{it.id=="rail_pressure"}.points.single().value!!,0.0)
        assertFalse(history.series.any{it.id in listOf("fuelRailPressureTarget","fuelRailPressureDeviation")})
    }
}
