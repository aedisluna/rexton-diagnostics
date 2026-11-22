package dev.rexton.app

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.*
import java.util.zip.ZipInputStream
import java.util.zip.ZipFile
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionZipExportTest {
    @Test fun jsonAndCsvUnpackToExactlyTheirPlainExports() {
        val store=SessionStore(Files.createTempDirectory("rexton-zip").toFile());val id=store.start("sim",1,"synthetic")
        store.append(JSONObject().put("type","wire").put("direction","RX").put("raw_hex","0D3E").put("raw_text","x,\"quoted\"\r\n>").put("value",JSONObject.NULL).put("unit","°C"),1)
        store.finish()
        for(json in listOf(true,false)) {
            val plain=ByteArrayOutputStream();store.export(id,json,plain)
            val packed=ByteArrayOutputStream();store.exportZip(id,json,packed)
            ZipInputStream(packed.toByteArray().inputStream()).use { zip ->
                assertEquals("rexton-$id.${if(json)"json"else"csv"}",zip.nextEntry.name)
                assertArrayEquals(plain.toByteArray(),zip.readBytes());assertNull(zip.nextEntry)
            }
            val file=Files.createTempFile("rexton-zip-verified",".zip").toFile();file.writeBytes(packed.toByteArray())
            ZipFile(file).use { zip -> assertEquals(1,zip.size());assertArrayEquals(plain.toByteArray(),zip.getInputStream(zip.entries().nextElement()).readBytes()) }
        }
    }
    @Test fun snapshotExcludesLaterEventsAndDoesNotLockRecording() {
        val store=SessionStore(Files.createTempDirectory("rexton-zip-live").toFile());val id=store.start("sim")
        repeat(1000){store.append(JSONObject().put("type","before").put("value",it))}
        val started=CountDownLatch(1);val release=CountDownLatch(1);val pool=Executors.newFixedThreadPool(2)
        val output=object:ByteArrayOutputStream(){override fun write(b:ByteArray,off:Int,len:Int){started.countDown();check(release.await(5,TimeUnit.SECONDS));super.write(b,off,len)}}
        try {
            val exporting=pool.submit{store.exportZip(id,true,output)}
            assertTrue(started.await(3,TimeUnit.SECONDS))
            pool.submit{store.append(JSONObject().put("type","after"))}.get(2,TimeUnit.SECONDS)
            release.countDown();exporting.get(5,TimeUnit.SECONDS)
            ZipInputStream(output.toByteArray().inputStream()).use { zip -> zip.nextEntry;val text=zip.readBytes().toString(Charsets.UTF_8);assertEquals(1001,JSONObject(text).getJSONArray("events").length());assertFalse(text.contains("\"after\"")) }
        } finally {release.countDown();pool.shutdownNow();store.finish()}
    }
    @Test fun truncatedTailIsKeptInsideTheArchive() {
        val dir=Files.createTempDirectory("rexton-zip-tail").toFile();val store=SessionStore(dir);val id=store.start("sim");store.finish();java.io.File(dir,"$id.jsonl").appendText("{incomplete")
        val output=ByteArrayOutputStream();store.exportZip(id,true,output)
        ZipInputStream(output.toByteArray().inputStream()).use { zip -> zip.nextEntry;val events=JSONObject(zip.readBytes().toString(Charsets.UTF_8)).getJSONArray("events");assertEquals("incomplete_record",events.getJSONObject(2).getString("type")) }
    }
    @Test fun repeatedMetadataCompressesWithoutDiscardingEvents() {
        val store=SessionStore(Files.createTempDirectory("rexton-zip-size").toFile());val id=store.start("sim")
        repeat(4000){store.append(JSONObject().put("type","wire").put("raw_hex","83F11054FF00D7").put("raw_text","83F11054FF00D7\r>").put("sequence",it))};store.finish()
        val plain=ByteArrayOutputStream();store.export(id,true,plain);val packed=ByteArrayOutputStream();store.exportZip(id,true,packed)
        assertTrue(packed.size()*5<plain.size())
        ZipInputStream(packed.toByteArray().inputStream()).use { zip -> zip.nextEntry;assertEquals(4002,JSONObject(zip.readBytes().toString(Charsets.UTF_8)).getJSONArray("events").length()) }
    }
    @Test fun unsafeIdAndOutputErrorsAreNotReportedAsSuccess() {
        val store=SessionStore(Files.createTempDirectory("rexton-zip-errors").toFile());val id=store.start("sim")
        assertThrows(IllegalArgumentException::class.java){store.exportZip("../escape",true,ByteArrayOutputStream())}
        assertThrows(IOException::class.java){store.exportZip(id,true,object:java.io.OutputStream(){override fun write(b:Int){throw IOException("disk full")}})}
        store.append(JSONObject().put("type","still_recording"));store.finish()
        val plain=ByteArrayOutputStream();store.export(id,true,plain);assertTrue(plain.toString("UTF-8").contains("still_recording"))
    }
}
