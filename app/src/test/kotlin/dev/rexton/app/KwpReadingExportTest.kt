package dev.rexton.app

import dev.rexton.core.*
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class KwpReadingExportTest {
    @Test fun exportDistinguishesRealZeroFromUnavailableAndRetainsDecoderEvidence() {
        // A complete valid frame with speed 0, coolant -50 and an unverified FF voltage byte.
        val data=MutableList(28){0};data[18]=255
        val bytes=listOf(0x9E,0xF1,0x10,0x61,0xB0)+data
        val raw=(bytes+listOf(bytes.sum() and 255)).joinToString(""){"%02X".format(it)}
        val readings=LegacyKwpDecoder.decode(ElmReply(LegacyKwpCommand.BLOCK_B0,raw,ReplyStatus.OK,1,42),"2026-11-16T16:17:00Z")
        val store=SessionStore(Files.createTempDirectory("rexton-kwp-export").toFile())
        val id=store.start("ELM simulator",9,"synthetic")
        readings.forEach { reading ->
            store.append(KwpReadingExport.event(JSONObject().put("type","kwp_reading").put("protocol","ISO 14230-4 KWP").put("data_source","synthetic"),reading,42),9)
        }
        store.append(KwpReadingExport.event(JSONObject().put("type","kwp_reading"),LegacyKwpDecoder.unavailable("later","STALE_OR_INTERRUPTED").first(),null),9)
        store.finish()
        val out=ByteArrayOutputStream();store.export(id,true,out)
        val events=JSONObject(out.toString("UTF-8")).getJSONArray("events")
        val metrics=(0 until events.length()).map{events.getJSONObject(it)}.filter{it.optString("type")=="kwp_reading"}
        val speed=metrics.single{it.getString("metric_id")=="speed"}
        assertEquals(0.0,speed.getDouble("value"),0.0)
        assertEquals("CANDIDATE_VALUE",speed.getString("status"))
        assertEquals("10",speed.getString("ecu"));assertEquals(42,speed.getLong("command_id"))
        assertEquals(raw,speed.getString("raw_hex"));assertEquals("ISO 14230-4 KWP",speed.getString("protocol"))
        assertEquals("2026-11-16T16:17:00Z",speed.getString("timestamp"))
        assertEquals("data_after_61xx_zero_based",speed.getString("byte_offset_origin"))
        assertEquals(LegacyKwpDecoder.VALIDATION,speed.getString("validation"))
        assertFalse(speed.has("source_refs"))
        assertEquals(-50.0,metrics.single{it.getString("metric_id")=="coolant"}.getDouble("value"),0.0)
        val voltage=metrics.single{it.getString("metric_id")=="voltage"}
        assertTrue(voltage.isNull("value"));assertEquals(255,voltage.getInt("raw_value"))
        assertEquals("UNVERIFIED_RAW_FF",voltage.getString("status"))
        val stale=metrics.last();assertTrue(stale.isNull("value"));assertTrue(stale.isNull("command_id"));assertTrue(stale.isNull("raw_hex"))
        val csv=ByteArrayOutputStream();store.export(id,false,csv)
        val text=csv.toString("UTF-8")
        assertTrue(text.contains("decoder_id,validation,raw_value,byte_offset,byte_offset_origin,formula,elm_command"))
        assertTrue(text.contains("CANDIDATE_VALUE"));assertTrue(text.contains("UNVERIFIED_RAW_FF"))
        assertTrue(text.contains(raw));assertTrue(text.contains("STATIC_SOURCES_AGREE_VEHICLE_CALIBRATION_PENDING"))
        assertFalse(text.contains("source_refs"));assertFalse(text.contains("77ab25a82af3f062914d07a7c2dc72e5b83c2dc5"))
    }
    @Test fun newMetricsExportZeroWithCanonicalPidAndActualElmHint() {
        val data=MutableList(45){0};data[4]=50
        val bytes=listOf(0xAF,0xF1,0x10,0x61,0xB1)+data
        val raw=(bytes+listOf(bytes.sum() and 255)).joinToString(""){"%02X".format(it)}
        val command=LegacyKwpCommand.BLOCK_B1_ONE_REPLY
        val readings=LegacyKwpDecoder.decode(ElmReply(command,raw,ReplyStatus.OK,1,77),"t")
        val store=SessionStore(Files.createTempDirectory("rexton-fast-export").toFile())
        val id=store.start("test",1,"synthetic")
        readings.forEach{store.append(KwpReadingExport.event(JSONObject().put("type","kwp_reading"),it,77,command),1)}
        store.finish()
        val out=ByteArrayOutputStream();store.export(id,true,out)
        val events=JSONObject(out.toString("UTF-8")).getJSONArray("events")
        for(id in listOf("rail_pressure","calculated_torque")) {
            val event=(0 until events.length()).map{events.getJSONObject(it)}.single{it.optString("metric_id")==id}
            assertEquals(0.0,event.getDouble("value"),0.0)
            assertEquals("21B1",event.getString("command"));assertEquals("21B11",event.getString("elm_command"))
            assertEquals("CANDIDATE_VALUE",event.getString("status"));assertEquals(LegacyKwpDecoder.ID,event.getString("decoder_id"))
        }
        val csv=ByteArrayOutputStream();store.export(id,false,csv)
        assertTrue(csv.toString("UTF-8").contains("elm_command"));assertTrue(csv.toString("UTF-8").contains("21B11"))
    }

}
