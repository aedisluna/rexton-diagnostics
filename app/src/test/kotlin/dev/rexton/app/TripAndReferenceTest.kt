package dev.rexton.app

import dev.rexton.core.ManualDefinition
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.zip.ZipFile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TripAndReferenceTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun engineIndexUsesModelSourceAndPreservesDisagreement() {
        val index = File("src/main/assets/dtc-xdi-2004.tsv").useLines(block = ::readXdiIndex)
        assertEquals(177, index.distinctBy { it.code }.size)
        val json = JSONArray(File("src/main/assets/dtc-manual.json").readText())
        val catalog = index + (0 until json.length()).map { i ->
            val o = json.getJSONObject(i)
            ManualDefinition(o.getString("code"), o.getString("description"), o.getString("manual"),
                o.getString("edition"), o.getString("page"), o.getString("ecuProfile"), o.getString("sourceUrl"))
        }
        assertEquals(186, catalog.distinctBy { it.code }.size)
        val turbo = engineReference(catalog, "P1235", "10", true, null)!!
        assertEquals("524", turbo.page)
        assertTrue(turbo.description.contains("VGT"))
        assertTrue(turbo.sourceUrl.endsWith("?page=524"))
        assertEquals(XDI_MANUAL, JSONObject().withReference(turbo, "UNKNOWN").getString("manual_profile"))
        assertNull(engineReference(catalog,"P1235","11",true,"11"))
        assertNull(engineReference(catalog,"P1235","10",false,null))
        assertNull(engineReference(catalog,"P3333","10",true,null))
        assertEquals(turbo, engineReference(catalog,"P1235","7E8",false,"7E8"))
        assertEquals(2, references(catalog,"P0671","UNKNOWN").size)
        assertTrue(references(catalog,"P0671","UNKNOWN").first().description.contains("№1"))
        assertTrue(references(catalog,"P0671","D27DT_EU4").first().description.contains("№3"))
    }

    private fun row(type: String, ms: Long) = JSONObject().put("type", type)
        .put("timestamp", Instant.EPOCH.plusMillis(ms).toString()).put("connection_epoch", 1)
        .put("response_received_monotonic_ns", ms * 1_000_000L)

    private fun sample(ms: Long): JSONObject {
        val values = mapOf(2 to 20, 3 to 25, 33 to 2)
        val payload = listOf(0x61, 0xB1) + List(45) { values[it] ?: 0 }
        val bytes = listOf(0xAF, 0xF1, 0x10) + payload
        val raw = (bytes + (bytes.sum() and 255)).joinToString("") { "%02X".format(it) }
        return row("kwp_block", ms).put("command", "21B1").put("command_id", ms)
            .put("status","RAW_RECEIVED").put("raw_hex",raw)
            .put("obd_payload_hex",payload.joinToString("") { "%02X".format(it) })
    }

    @Test fun liveCompressedReplayAndCompactJsonAgreeAndRestartAtPause() {
        val dir = temp.newFolder()
        val store = SessionStore(dir)
        val id = store.start("test", 1)
        val first = sample(1000)
        store.append(first)
        store.append(JSONObject(first.toString()).put("type","kwp_reading").put("metric_id","rpm")
            .put("value",800).put("status","CANDIDATE_VALUE"))
        store.append(JSONObject(first.toString()).put("type","kwp_reading").put("connection_epoch",2))
        store.append(sample(2000))
        store.append(row("kwp_poll_end", 2200))
        store.append(sample(3000))
        store.append(sample(4000))
        val trip = store.summaries.value.getValue(id)
        assertTrue(trip.trip && trip.rpm && trip.plots && trip.replay)
        assertEquals(2000L, trip.fuel.runningMs)
        assertNull(trip.fuel.per100)
        store.finish()
        val full = ByteArrayOutputStream()
        store.export(id, true, full)
        val file = temp.newFile()
        store.export(id, true, file.outputStream(), compactJson = true)
        val result = JSONObject(file.readText())
        val events = result.getJSONArray("events")
        assertTrue(file.length() < full.size())
        assertTrue(events.getJSONObject(1).has("raw_hex"))
        assertFalse(events.getJSONObject(2).has("raw_hex"))
        assertEquals("kwp_block", events.getJSONObject(2).getString("frame_ref"))
        assertTrue(events.getJSONObject(3).has("raw_hex"))
        assertTrue(events.getJSONObject(events.length()-1).getJSONObject("fuel_summary").isNull("litres_per_100km"))
        assertEquals(trip.fuel, LogReplayInput.load(file, "test", null) {}.fuel)
        store.archiveClosed()
        val restored = SessionStore(dir)
        val cache = temp.newFolder()
        restored.indexSession(id,cache) {}
        assertEquals(trip.fuel,restored.summaries.value.getValue(id).fuel)
        val next = SessionStore(dir)
        next.indexSession(id,cache) {}
        assertEquals(trip.fuel,next.summaries.value.getValue(id).fuel)
        assertEquals(trip.fuel,restored.replay(id) {}.fuel)
        val synthetic = store.start("test",1,"synthetic")
        store.append(sample(10))
        store.append(sample(1000))
        store.finish()
        assertFalse(store.summaries.value.getValue(synthetic).trip)
        assertEquals(0L,store.summaries.value.getValue(synthetic).fuel.runningMs)
    }

    @Test fun transportAddressIsRemovedFromNewLogsAndLegacyExportsOnlyInMetadata() {
        val dir = temp.newFolder()
        val store = SessionStore(dir)
        val address = "02:00:00:00:00:01"
        val id = store.start("BLE $address")
        store.finish()
        val raw = File(dir, "$id.jsonl")
        assertFalse(raw.readText().contains(address))
        val legacy = row("wire", 0).put("transport","Classic SPP $address").put("raw_hex","01FF")
        raw.appendText(legacy.toString() + "\n")
        for (json in listOf(true, false)) {
            val result = ByteArrayOutputStream()
            store.export(id, json, result)
            val text = result.toString("UTF-8")
            assertFalse(text.contains(address))
            assertTrue(text.contains("Classic SPP") && text.contains("01FF"))
        }
        assertTrue(raw.readText().contains(address))
    }

    @Test fun csvRetainsExtraFieldsAndAttempts() {
        val writer = java.io.StringWriter()
        writer.buffered().use { out -> SessionExport.write(out, false) { emit ->
            emit(row("reply",0).put("attempt",2).put("transport","BLE").put("future","extra-value"))
        } }
        val text = writer.toString()
        assertTrue(text.contains("transport,attempt"))
        assertTrue(text.contains("\"BLE\",\"2\""))
        assertTrue(text.contains("extra-value"))
    }

    @Test fun clearEventsArePairedButStandaloneResultsAndMilAreKept() {
        val events = listOf(row("dtc_clear_start",10).put("pre_clear_codes",JSONArray().put("P1235")),
            row("timeline_marker",20).put("marker_kind","dtc_clear_start").put("marker_id","a"),
            row("dtc_clear_result",1000).put("status","OUTCOME_UNKNOWN"),
            row("timeline_marker",1100).put("marker_kind","dtc_watch_start"),
            row("timeline_marker",1200).put("marker_kind","dtc_watch_start").put("detail","Check Engine"))
        val history = SessionHistory.read(null) { events.forEach(it) }
        assertEquals(listOf("dtc_clear_start","dtc_clear_result","mil_rise"),history.events.map { it.kind })
        assertEquals("a",history.events.first().markerId)
        assertEquals(listOf("P1235"), history.events.first().codes)
    }

    @Test fun optionalLocalDriveReplaysWithFuel() {
        val archive = System.getenv("REXTON_FUEL_ZIP")?.let(::File) ?: return
        val member = ZipFile(archive).use { zip -> zip.entries().asSequence()
            .filter { it.name.substringAfterLast('/').startsWith("rexton-") && it.name.endsWith(".json") }
            .maxBy { it.size }.name }
        val track = LogReplayInput.load(archive, "drive", member) {}
        val trip = track.fuel
        assertTrue(trip.runningMs > 0 && trip.pairedMs > 0)
        assertTrue(trip.litres > 0 && trip.km > 0.1)
        println("Vehicle replay: ${track.points.size} points, ${trip.litres} L, ${trip.km} km, ${trip.per100} L/100km")
    }
}
