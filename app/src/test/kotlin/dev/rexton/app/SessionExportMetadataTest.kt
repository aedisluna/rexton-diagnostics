package dev.rexton.app

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionExportMetadataTest {
    private fun assertSameJson(expected:Any?,actual:Any?) {
        when(expected) {
            is JSONObject -> {
                assertTrue(actual is JSONObject);val objectValue=actual as JSONObject
                assertEquals(expected.keys().asSequence().toSet(),objectValue.keys().asSequence().toSet())
                expected.keys().forEach{assertSameJson(expected.get(it),objectValue.get(it))}
            }
            is JSONArray -> {
                assertTrue(actual is JSONArray);val arrayValue=actual as JSONArray
                assertEquals(expected.length(),arrayValue.length());repeat(expected.length()){assertSameJson(expected.get(it),arrayValue.get(it))}
            }
            else -> assertEquals(expected,actual)
        }
    }
    private fun expected()=JSONObject("""{
        "type":"timeline_marker","marker_kind":"user","connection_epoch":7,
        "raw_text":"literal source_refs stays in raw; x,\"quoted\"\r\n>","raw_hex":"0D3E",
        "source_url":"manual://dtc","manual":"workshop","manual_page":42,
        "telemetry":[
            {"value":0,"unit":"km/h","command_id":25,"timestamp":"2026-01-01T00:00:00Z","decoder_id":"test-decoder"},
            {"value":null,"unit":"V","status":"UNVERIFIED_RAW_FF","raw_value":255}
        ],
        "candidate_fields":[{"role_confirmed":false,"byte_offsets":[2,19,20],"value":-0.3,"formula":"test formula"}],
        "known_dtcs":[],"future":{"items":[[{},null,0]]}
    }""")
    private fun legacy():JSONObject=expected().apply {
        put("source_refs",JSONArray(listOf("top-reference")))
        getJSONArray("telemetry").getJSONObject(0).put("source_refs",JSONArray(listOf("reading-reference")))
        getJSONArray("candidate_fields").getJSONObject(0).put("source_refs",JSONArray(listOf("candidate-reference")))
        getJSONObject("future").getJSONArray("items").getJSONArray(0).getJSONObject(0).put("source_refs",JSONArray(listOf("future-reference")))
    }
    @Test fun oldPlainAndGzipExportOnlyDropsReferenceKeysAndNeverRewritesInput() {
        for(compressed in listOf(false,true)) {
            val dir=Files.createTempDirectory("rexton-export-metadata").toFile();val store=SessionStore(dir)
            val id=store.start("sim",7,"synthetic");val original=legacy();val before=original.toString()
            store.append(original,7);store.finish()
            assertEquals(before,JSONObject(original.toString()).apply{remove("session_id")}.toString())
            if(compressed)assertEquals(1,store.archiveClosed().compressed)
            val file=java.io.File(dir,"$id.jsonl"+if(compressed)".gz"else"");val bytes=file.readBytes()
            val expected=expected().put("session_id",id)
            for(json in listOf(true,false)) {
                val output=ByteArrayOutputStream();store.export(id,json,output)
                val text=output.toString("UTF-8")
                if(json) {
                    val events=JSONObject(text).getJSONArray("events");assertEquals(3,events.length())
                    assertSameJson(expected,events.getJSONObject(1))
                }else {
                    assertFalse(text.lineSequence().first().contains("source_refs"))
                    assertFalse(text.contains("reading-reference"));assertFalse(text.contains("candidate-reference"))
                    assertTrue(text.contains("literal source_refs stays in raw"))
                    assertTrue(text.contains("manual://dtc"));assertTrue(text.contains("UNVERIFIED_RAW_FF"))
                }
                val packed=ByteArrayOutputStream();store.exportZip(id,json,packed)
                ZipInputStream(packed.toByteArray().inputStream()).use { zip ->
                    assertEquals("rexton-$id.${if(json)"json"else"csv"}",zip.nextEntry.name)
                    assertArrayEquals(output.toByteArray(),zip.readBytes());assertNull(zip.nextEntry)
                }
                assertArrayEquals(bytes,file.readBytes())
            }
        }
    }
    @Test fun batchZipCleansEachLegacySessionIncludingActiveSnapshot() {
        val dir=Files.createTempDirectory("rexton-export-batch-metadata").toFile();val store=SessionStore(dir)
        val first=store.start("sim",7,"synthetic");store.append(legacy(),7)
        val second=store.start("sim",8,"synthetic");store.append(legacy(),8)
        try {
            val packed=ByteArrayOutputStream();store.exportZip(listOf(first,second),true,packed)
            ZipInputStream(packed.toByteArray().inputStream()).use { zip ->
                for((id,count) in listOf(first to 3,second to 2)) {
                    assertEquals("rexton-$id.json",zip.nextEntry.name)
                    val rows=JSONObject(zip.readBytes().toString(Charsets.UTF_8)).getJSONArray("events")
                    assertEquals(count,rows.length());assertSameJson(expected().put("session_id",id),rows.getJSONObject(1))
                }
                assertNull(zip.nextEntry)
            }
            store.append(JSONObject().put("type","after_export"),8)
            assertTrue(java.io.File(dir,"$second.jsonl").readText().contains("after_export"))
        } finally {store.finish()}
    }
}
