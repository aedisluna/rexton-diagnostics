package dev.rexton.app

import dev.rexton.core.*
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DtcTelemetryCaptureTest {
    @Test fun archivedMilEpisodesRetainRawContextAndDtcStatusOrder() {
        val rows = javaClass.getResourceAsStream("/kwp/dtc-field-dec06.tsv")!!.bufferedReader().use {
            it.readLines().drop(1).map { line -> line.split('\t') }.groupBy { row -> row.first() }
        }
        val firstLists = mutableListOf<KwpDtcRead>()
        for (episode in rows.values) {
            val recorded = mutableListOf<JSONObject>()
            val capture = DtcTelemetryCapture { row, _, _ -> recorded.add(row) }
            val mil = KwpMilTrigger()
            var firstDtc: KwpDtcRead? = null
            for ((index, row) in episode.withIndex()) {
                val millis = row[1].toLong()
                val command = row[2]
                val request = LegacyKwpCommand.entries.firstOrNull { it.wire == command } ?: KwpDtcCommand.READ
                val at = Instant.ofEpochMilli(40_000L + millis).toString()
                val ns = (40_000L + millis) * 1_000_000L
                val reply = ElmReply(request, row[3], ReplyStatus.OK, 1, index.toLong(),
                    ExchangeTime(at, ns - 100_000_000L, at, ns))
                if (request == KwpDtcCommand.READ) {
                    val read = KwpDtcParser.read(reply)
                    assertTrue(read.valid)
                    if (firstDtc == null) firstDtc = read
                    capture.dtc(1, "test", read)
                } else {
                    val block = KwpResponses.parse(reply)
                    assertEquals("RAW_RECEIVED", block.status)
                    capture.sample(1, "test", block)
                    if (request == LegacyKwpCommand.BLOCK_B2) mil.observe(block)?.let {
                        capture.trigger(1, "test", it.firstHighAtNanos, "CHECK_ENGINE",
                            JSONObject().put("type", "kwp_dtc_context_start"), null)
                    }
                }
            }
            capture.finish("TEST_DONE")
            firstLists.add(checkNotNull(firstDtc))
            val start = recorded.single { it.getString("type") == "kwp_dtc_context_start" }
            assertTrue(start.getLong("pre_ms") >= 23_000)
            val before = start.getJSONArray("telemetry")
            assertTrue(before.length() > 20)
            assertTrue(before.getJSONObject(0).getString("raw_hex").isNotEmpty())
            val end = recorded.single { it.getString("type") == "kwp_dtc_context_end" }
            assertTrue(end.getBoolean("post_with_valid_frame_at_10s"))
            assertTrue(recorded.any { it.getString("type") == "kwp_dtc_context_read" })
        }
        assertEquals(listOf("P1235", "P0108"), firstLists[0].codes.map(Dtc::code))
        assertEquals(listOf(0x40, 0x60), firstLists[0].codes.map(Dtc::statusByte))
        assertEquals(listOf(0x60, 0x20), firstLists[1].codes.map(Dtc::statusByte))
        assertEquals(listOf("P1235"), firstLists[2].codes.map(Dtc::code))
    }
}
