package dev.rexton.app

import dev.rexton.core.ColdGlowCoverage
import dev.rexton.core.LegacyKwpDecoder
import dev.rexton.core.StartOutcome
import dev.rexton.core.StartOutcomeReason
import java.time.Instant
import java.util.zip.GZIPOutputStream
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StartReportTest {
    @get:Rule val folder = TemporaryFolder()

    private fun event(type: String, ms: Long, epoch: Int = 1) = JSONObject().put("type", type)
        .put("timestamp", Instant.ofEpochMilli(ms).toString()).put("connection_epoch", epoch)

    private fun reading(ms: Long, metric: String, value: Double) = event("kwp_reading", ms)
        .put("decoder_id", LegacyKwpDecoder.ID).put("status", "CANDIDATE_VALUE")
        .put("metric_id", metric).put("value", value)

    private fun dtc(ms: Long, raw: String, epoch: Int = 1) = event("dtc_result", ms, epoch)
        .put("status", "LIST_RECEIVED").put("command", "1802FF00").put("raw_hex", raw)

    @Test fun glowCoverageUsesValidB2EventsInOldAndNewColdStartLogs() {
        val begin = event("cold_start_begin", 100).put("b2_research", true)
        val b2 = event("kwp_cold_b2_sample", 800)
        val withoutB2 = StartReport.read("before-b2") { emit -> emit(begin) }
        assertEquals(ColdGlowCoverage.NO_VALID_B2, withoutB2.glowCoverage)
        val withB2 = StartReport.read("after-b2") { emit -> emit(begin); emit(b2) }
        assertEquals("PARTIAL_FROM_FIRST_B2", withB2.toJson().getString("glow_coverage"))
        assertNull(StartReport.read("ordinary") { emit -> emit(event("session_start", 0)) }.glowCoverage)
    }

    @Test fun readsWholeSavedSessionAndExportsIndependentReportWithVerifiedDtc() {
        val file = folder.newFile("example.jsonl")
        val dir = file.parentFile!!
        val events = listOf(
            event("session_start", 0).put("data_source", "vehicle").put("app_version", "0.8.9"),
            dtc(20, "88 F1 10 58 02 16 77 40 06 71 60 87"),
            dtc(50, "82 F1 10 58 00 DA"),
            reading(100, "coolant", -4.0), reading(200, "voltage", 12.5),
            reading(200, "rpm", 0.0), reading(700, "rpm", 192.0), reading(700, "voltage", 9.8),
            reading(1200, "rpm", 224.0), reading(1200, "voltage", 10.1),
            reading(1700, "rpm", 768.0), reading(1700, "voltage", 11.6),
            dtc(1800, "82 F1 10 58 00 DB", epoch = 2),
            dtc(1900, "82 F1 10 58 00 DB"),
            reading(2200, "rpm", 768.0), reading(2800, "rpm", 800.0),
            reading(360_000, "rpm", 800.0), event("session_end", 360_100)
        )
        file.writeText(events.joinToString("\n"))
        val raw = file.readBytes()
        val store = SessionStore(dir)
        val report = store.startReport("example") {}
        val exported = report.toJson()
        val attempt = report.attempts.single()
        assertEquals(StartOutcome.SUCCESS, attempt.observed.outcome)
        assertEquals(208.0, attempt.crankingMedian!!, 0.0)
        assertEquals(224.0, attempt.crankingMax!!, 0.0)
        assertEquals(9.8, attempt.minimumVoltage!!.value, 0.0)
        assertEquals(-4.0, attempt.temperatures["coolant"]!!.value, 0.0)
        assertEquals(0.5 to 1.5, attempt.durationBounds)
        assertEquals(listOf("P0671", "P1677"), attempt.dtcBefore!!.codes.map { it.code })
        assertTrue(attempt.dtcAfter!!.codes.isEmpty())
        assertEquals(1900L, attempt.dtcAfter.stamp.timestamp.toEpochMilli())
        assertEquals("1", exported.getString("analysis_version"))
        assertEquals("example", exported.getString("session_id"))
        val exportedAttempt = exported.getJSONArray("attempts").getJSONObject(0)
        assertEquals("example:1", exportedAttempt.getString("attempt_id"))
        val before = exportedAttempt.getJSONObject("dtc").getJSONObject("before")
        assertEquals("60", before.getJSONArray("codes").getJSONObject(0).getString("status_hex"))
        assertTrue(exportedAttempt.getJSONObject("temperature_before").isNull("fuel"))
        assertFalse(exported.has("events"))
        assertArrayEquals(raw, file.readBytes())

        val compressed = folder.newFile("archived.jsonl.gz")
        GZIPOutputStream(compressed.outputStream()).use { it.write(raw) }
        assertEquals(attempt.observed, store.startReport("archived") {}.attempts.single().observed)
    }

    @Test fun invalidRpmBreaksContinuityAndFollowingAttemptBoundsDtcContext() {
        val events = listOf(
            reading(0, "rpm", 0.0), reading(500, "rpm", 160.0), reading(1000, "rpm", 160.0),
            reading(1500, "rpm", 0.0), reading(2000, "rpm", 160.0),
            reading(2500, "rpm", 192.0).put("measurement_source", "STANDARD_OBD_MODE_01"),
            dtc(2600, "82 F1 10 58 00 DB"),
            reading(3000, "rpm", 768.0), reading(3500, "rpm", 768.0), reading(4000, "rpm", 768.0)
        )
        val report = StartReport.read("two") { events.forEach(it) }
        assertEquals(listOf(StartOutcome.FAILED, StartOutcome.INDETERMINATE), report.attempts.map { it.observed.outcome })
        assertNull(report.attempts.first().dtcAfter)
        assertEquals(StartOutcomeReason.COMMUNICATION_GAP, report.attempts.last().observed.reason)
        assertNull(report.attempts.last().durationBounds)
    }
}
