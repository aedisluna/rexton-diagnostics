package dev.rexton.app

import dev.rexton.core.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LogReplayTest {
    @get:Rule val temp = TemporaryFolder()

    private fun frame(payload: List<Int>): String {
        val bytes = listOf(0x80 + payload.size, 0xF1, 0x10) + payload
        return (bytes + (bytes.sum() and 255)).joinToString("") { "%02X".format(it) }
    }

    private fun event(type: String, second: Long, epoch: Int = 2): JSONObject =
        JSONObject().put("type", type).put("timestamp", Instant.EPOCH.plusSeconds(second).toString())
            .put("connection_epoch", epoch).put("command_id", second + 1)

    private fun block(second: Long, id: Int, data: List<Int>, epoch: Int = 2): JSONObject =
        event("kwp_block", second, epoch).put("command", "21%02X".format(id)).put("status", "RAW_RECEIVED")
            .put("raw_hex", frame(listOf(0x61, id) + data))

    private fun b2(second: Long, raw: Int, epoch: Int = 2) =
        block(second, 0xB2, List(26) { if (it == 24) raw else 0 }, epoch)

    @Test fun recomputesKwpAndMilPreservingEpochsAndSeek() {
        val builder = LogReplayBuilder("test")
        builder.accept(event("session_start", 0).put("data_source", "vehicle"))
        builder.accept(block(0, 0xB0, List(28) { if (it == 18) 138 else 0 }))
        listOf(b2(1, 0), b2(2, 0), b2(3, 1), b2(4, 1), b2(5, 1, 3), b2(6, 1, 3)).forEach(builder::accept)
        val track = builder.build()
        val point = track.points[track.indexAt(4_000)]
        assertEquals(1, track.milRises.size)
        assertTrue(point.milRise)
        val b0 = point.kwp.getValue(LegacyKwpCommand.BLOCK_B0).block(0)!!
        assertEquals(13.8, LegacyKwpDecoder.decode(b0.reply, "t").single { it.metric.id == "voltage" }.value!!, 0.001)
        assertEquals("3", track.points.last().event.epoch)
        assertFalse(track.points.last().kwp.containsKey(LegacyKwpCommand.BLOCK_B0))
        assertEquals(6_000L, track.durationMs)
    }

    @Test fun revalidatesNegativeAndCorruptedFramesAndPreservesCurrentDtc() {
        val builder = LogReplayBuilder("decoder")
        builder.accept(block(0, 0xB0, List(28) { 0 }).put("raw_hex", "9EF11061B000"))
        builder.accept(event("kwp_block", 1).put("command", "21B1").put("status", "NEGATIVE_RESPONSE")
            .put("raw_hex", frame(listOf(0x7F, 0x21, 0x12))))
        builder.accept(event("dtc_result", 1).put("command", "1802FF00").put("status", "LIST_RECEIVED")
            .put("raw_text", frame(listOf(0x58, 1, 0x12, 0x35, 0x60))))
        builder.accept(event(LOCAL_DISCOVERY_RESULT, 2).put("command", "21A4").put("scan_role", "DISCOVERY")
            .put("status", "NEGATIVE_RESPONSE").put("raw_hex", frame(listOf(0x7F, 0x21, 0x33))))
        val points = builder.build().points
        assertEquals("UNVERIFIED_RESPONSE", points[0].event.block(0)?.status)
        val negative = points[1].event.block(1_000)
        assertEquals("NEGATIVE_RESPONSE", negative?.status)
        assertEquals(listOf(0x7F, 0x21, 0x12), negative?.messages?.single()?.payload)
        assertEquals("P1235", points[3].dtc?.troubleCodes(2_000)?.codes?.single()?.code)
        assertEquals(listOf(0x33), points[3].event.discovery(2_000)?.negativeCodes)
    }

    @Test fun readsPrettyJsonJsonlGzipAndChecksThatZipMembersStaySeparate() {
        val first = block(0, 0xB0, List(28) { 0 })
        val second = b2(3, 1)
        val wrapper = JSONObject().put("schema_version", 1).put("events", JSONArray(listOf(first, second)))
        val json = temp.newFile("log.json").apply { writeText(wrapper.toString(2)) }
        val lines = temp.newFile("log.jsonl").apply { writeText("$first\n$second\n") }
        val gzip = temp.newFile("log.jsonl.gz").also {
            GZIPOutputStream(it.outputStream()).use { it.write(lines.readBytes()) }
        }
        for (file in listOf(json, lines, gzip)) {
            assertEquals(2, LogReplayInput.load(file, file.name, null) {}.points.size)
        }
        val zip = temp.newFile("capture.zip")
        ZipOutputStream(zip.outputStream()).use { stream ->
            for ((name, value) in listOf("two.json" to second, "one.json" to first, "kwp-unknown-x.json" to first)) {
                stream.putNextEntry(ZipEntry(name))
                stream.write(JSONObject().put("events", JSONArray(listOf(value))).toString().toByteArray())
                stream.closeEntry()
            }
        }
        assertEquals(listOf("one.json", "two.json"), LogReplayInput.members(zip))
        assertEquals("21B2", LogReplayInput.load(zip, "capture", "two.json") {}.points.single().event.command)
    }

    @Test fun rejectsTruncatedExportAndMixedSessionIds() {
        val json = temp.newFile().apply { writeText("{\"events\":[${b2(0, 0)}") }
        assertThrows(Exception::class.java) { LogReplayInput.load(json, "broken", null) {} }
        val builder = LogReplayBuilder("mixed")
        builder.accept(b2(0, 0).put("session_id", "one"))
        assertThrows(IllegalArgumentException::class.java) {
            builder.accept(b2(1, 0).put("session_id", "two"))
        }
    }

    @Test fun importsOptionalVehicleArchiveWithoutBundlingPrivateLogs() {
        val archive = System.getenv("REXTON_REPLAY_FIXTURE")?.let { java.io.File(it) }
        assumeTrue(archive?.isFile == true)
        val members = LogReplayInput.members(archive!!)
        val captures = members.map { LogReplayInput.load(archive, archive.name, it) {} }
        assertEquals(4, captures.size)
        assertTrue(captures.any { track -> track.points.count { it.event.type == LOCAL_DISCOVERY_RESULT } >= 382 })
        assertTrue(captures.any { it.milRises.size == 4 })
    }
}
