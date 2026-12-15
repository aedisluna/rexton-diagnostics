package dev.rexton.app

import dev.rexton.core.*
import java.io.ByteArrayOutputStream
import java.io.StringWriter
import java.nio.file.Files
import java.util.zip.ZipInputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalDiscoveryExportTest {
    @Test fun observedProfileExportKeepsIdentificationLayoutAndRawDateBytes() {
        val data40 = "71361222727028061709FDSW123456789".map(Char::code) + listOf(0x00, 0x80, 0x6F)
        val data80 = "TESTREXTN00000001HCC74A02".map(Char::code) + listOf(0x26, 0x80, 0x06)
        val snapshot = KwpObservedSnapshot(9)
            .withSample(KwpObservedSample(0x40, data40, 4, "test"))
            .withSample(KwpObservedSample(0x80, data80, 5, "test", service = 0x1A))
            .withSample(KwpObservedSample(0x81, (0..13).toList(), 6, "test", service = 0x1A))
            .withSample(KwpObservedSample(0x90, List(17) { 0 }, 7, "test", service = 0x1A))

        val profile = JSONObject().observedEcu(snapshot)
        assertEquals(KwpObservedProfile.ID, profile.getString("matching_profile_signature"))
        val samples = profile.getJSONArray("samples")
        assertEquals(KwpObservedProfile.MATCHED_STATUS, profile.getString("ecu_identification_status"))
        assertFalse(profile.getBoolean("ecu_variant_confirmed"))
        val byCommand = (0 until samples.length()).map(samples::getJSONObject).associateBy { it.getString("command") }
        val response = byCommand.getValue("1A80")
        assertTrue(response.getBoolean("vin_valid"))
        assertEquals("000102030405060708090A0B0C0D", byCommand.getValue("1A81").getString("data_hex"))
        val vinResponse = byCommand.getValue("1A90")
        assertEquals("00".repeat(17), vinResponse.getString("vin_raw_hex"))
        assertEquals("EMPTY", vinResponse.getString("vin_status"))
        assertFalse(vinResponse.getBoolean("vin_valid"))
        val layout = response.getJSONObject("layout")
        assertEquals("STATIC_SOURCE_SUPPORTED", layout.getString("confidence"))
        val identity = layout.getJSONObject("scandoc_identification")
        assertEquals("TESTREXTN00000001", identity.getString("vin"))
        assertEquals("HCC74", identity.getString("software_number"))
        assertEquals("A02", identity.getString("software_version"))
        assertEquals("268006", identity.getString("programming_date_raw_hex"))
        assertTrue(identity.getBoolean("hcc74_selector_matches"))
    }

    @Test fun zipAlsoExportsOnlyUnmappedPositiveResponsesInASeparateFile() {
        val dir = Files.createTempDirectory("rexton-unknown-local-ids").toFile()
        val store = SessionStore(dir)
        val session = store.start("test", 4, "synthetic")
        try {
            fun row(id: String, status: String, role: String = "DISCOVERY"): JSONObject =
                JSONObject().put("type", LOCAL_DISCOVERY_RESULT).put("status", status)
                    .put("scan_role", role).put("local_identifier", id).put("raw_hex", "84F11061${id}1234")

            store.append(row("B3", "SUPPORTED"), 4)
            store.append(row("B3", "SUPPORTED"), 4)
            store.append(row("B4", "NEGATIVE_RESPONSE"), 4)
            store.append(row("B0", "SUPPORTED"), 4)
            store.append(row("B0", "SUPPORTED", "LIVENESS"), 4)
            val output = ByteArrayOutputStream()
            store.exportZip(listOf(session), false, output, includeUnknown = true)
            ZipInputStream(output.toByteArray().inputStream()).use { zip ->
                assertEquals("rexton-$session.csv", zip.nextEntry.name)
                assertTrue(zip.readBytes().decodeToString().contains("NEGATIVE_RESPONSE"))
                assertEquals("kwp-unknown-$session.json", zip.nextEntry.name)
                val unknown = JSONObject(zip.readBytes().decodeToString()).getJSONArray("events")
                assertEquals(2, unknown.length())
                repeat(unknown.length()) { n ->
                    val event = unknown.getJSONObject(n)
                    assertEquals("B3", event.getString("local_identifier"))
                    assertEquals("84F11061B31234", event.getString("raw_hex"))
                    assertEquals(session, event.getString("session_id"))
                }
                assertNull(zip.nextEntry)
            }
        } finally { store.finish() }
    }

    @Test fun scanMetadataAndRawEventsSurviveJsonAndCsv() {
        val request = KwpLocalRead(0xBF)
        val frame = ObdMessage("10", listOf(0x7F, 0x21, 0x31), "83F1107F213155")
        val reply = ElmReply(request, frame.rawHex, ReplyStatus.OK, 1, 7,
            ExchangeTime("sent", 0, "received", 12_500_000))
        val exchange = KwpLocalExchange(request, reply, KwpLocalStatus.NEGATIVE_RESPONSE,
            listOf(frame), listOf(0x31), 12.5, emptyList())
        val result = JSONObject().put("type", "kwp_local_discovery_result").put("scan_id", "scan-a")
            .localDiscoveryExchange(exchange, KwpExplorerRole.DISCOVERY,
                KwpExplorerObservation(0, 5, "speed", EngineStateCandidate.RUNNING, 6, "engine"))
        val raw = JSONObject().put("type", "wire").put("scan_id", "scan-a").put("direction", "TX")
            .put("command_id", 7).put("raw_hex", "323142460D")
        fun export(json: Boolean): String = StringWriter().also { output ->
            output.buffered().use { writer -> SessionExport.write(writer, json) { emit -> emit(raw); emit(result) } }
        }.toString()

        val events = JSONObject(export(true)).getJSONArray("events")
        val wire = events.getJSONObject(0)
        val row = events.getJSONObject(1)
        assertEquals(wire.getString("scan_id"), row.getString("scan_id"))
        assertEquals(wire.getLong("command_id"), row.getLong("command_id"))
        assertEquals("323142460D", wire.getString("raw_hex"))
        assertEquals("21BF", row.getString("command"))
        assertEquals("REQUESTED", row.getString("scan_request_kind"))
        val check = JSONObject().localDiscoveryExchange(exchange, KwpExplorerRole.PARKED_CHECK, KwpExplorerObservation())
        assertEquals("SERVICE_CHECK", check.getString("scan_request_kind"))
        assertEquals("7F2131", row.getString("obd_payload_hex"))
        assertEquals(3, row.getInt("response_length_bytes"))
        assertEquals("83F110", row.getString("response_header_hex"))
        assertTrue(row.isNull("response_data_length_bytes"))
        assertEquals("21", row.getString("diagnostic_service"))
        assertEquals("KWP_1081_SELECTED", row.getString("diagnostic_session"))
        assertEquals(0, row.getInt("vehicle_speed_kmh"))
        assertEquals("RUNNING", row.getString("engine_state"))
        assertEquals(12.5, row.getDouble("latency_ms"), 0.001)
        assertEquals(0x31, row.getInt("negative_response_code"))
        assertEquals(frame.rawHex, row.getJSONArray("frames").getJSONObject(0).getString("raw_hex"))
        val csv = export(false)
        assertTrue(csv.contains("local_identifier,adapter_status,response_length_bytes,latency_ms,negative_response_code"))
        assertTrue(csv.contains("\"DISCOVERY\""))
        assertTrue(csv.contains("\"323142460D\""))
        assertTrue(csv.contains("\"7F2131\""))
    }
}
