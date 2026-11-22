package dev.rexton.app

import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.Base64
import java.util.Random
import java.util.concurrent.*
import java.util.zip.ZipInputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MultiSessionZipExportTest {
    @Test fun everySessionUnpacksToItsOwnUnchangedJsonOrCsv() {
        val store=SessionStore(Files.createTempDirectory("rexton-multi").toFile())
        val first=store.start("sim",1,"synthetic")
        store.append(JSONObject().put("type","wire").put("raw_hex","0D3E").put("raw_text","RX\r\n>").put("value",JSONObject.NULL),1)
        val second=store.start("sim",2,"synthetic")
        store.append(JSONObject().put("type","reading").put("value",83).put("unit","°C"),2)
        store.finish()
        for(json in listOf(true,false)) {
            val ids=listOf(second,first)
            val output=ByteArrayOutputStream();store.exportZip(ids,json,output)
            ZipInputStream(output.toByteArray().inputStream()).use { zip ->
                ids.forEach { id ->
                    assertEquals("rexton-$id.${if(json)"json"else"csv"}",zip.nextEntry.name)
                    val expected=ByteArrayOutputStream();store.export(id,json,expected)
                    assertArrayEquals(expected.toByteArray(),zip.readBytes())
                }
                assertNull(zip.nextEntry)
            }
        }
    }
    @Test fun allLengthsAreFixedBeforeCompressingTheFirstSession() {
        val store=SessionStore(Files.createTempDirectory("rexton-multi-live").toFile())
        val first=store.start("sim",1,"synthetic");val random=Random(42)
        // Incompressible data fills the 64 KiB output buffer before the next entry is read.
        repeat(256) {
            val bytes=ByteArray(1024);random.nextBytes(bytes)
            store.append(JSONObject().put("type","noise").put("data",Base64.getEncoder().encodeToString(bytes)),1)
        }
        val second=store.start("sim",2,"synthetic")
        store.append(JSONObject().put("type","before_snapshot"),2)
        val started=CountDownLatch(1);val release=CountDownLatch(1);val pool=Executors.newFixedThreadPool(2)
        val output=object:ByteArrayOutputStream() {
            override fun write(b:ByteArray,off:Int,len:Int) {
                started.countDown();check(release.await(5,TimeUnit.SECONDS));super.write(b,off,len)
            }
        }
        try {
            val exporting=pool.submit{store.exportZip(listOf(first,second),true,output)}
            assertTrue(started.await(3,TimeUnit.SECONDS))
            pool.submit{store.append(JSONObject().put("type","after_snapshot"),2)}.get(2,TimeUnit.SECONDS)
            release.countDown();exporting.get(5,TimeUnit.SECONDS)
            ZipInputStream(output.toByteArray().inputStream()).use { zip ->
                assertEquals("rexton-$first.json",zip.nextEntry.name);zip.readBytes()
                assertEquals("rexton-$second.json",zip.nextEntry.name)
                val text=zip.readBytes().toString(Charsets.UTF_8)
                assertTrue(text.contains("before_snapshot"));assertFalse(text.contains("after_snapshot"));assertNull(zip.nextEntry)
            }
        } finally {release.countDown();pool.shutdownNow();store.finish()}
    }
    @Test fun badSelectionFailsBeforeWritingAndDuplicatesAreExportedOnce() {
        val store=SessionStore(Files.createTempDirectory("rexton-multi-invalid").toFile())
        val id=store.start("sim");store.finish()
        for(ids in listOf(emptyList(),listOf(id,"../escape"))) {
            val output=ByteArrayOutputStream()
            assertThrows(IllegalArgumentException::class.java){store.exportZip(ids,true,output)}
            assertEquals(0,output.size())
        }
        val missing=ByteArrayOutputStream()
        assertThrows(FileNotFoundException::class.java){store.exportZip(listOf(id,"missing-session"),true,missing)}
        assertEquals(0,missing.size())
        val packed=ByteArrayOutputStream();store.exportZip(listOf(id,id),true,packed)
        ZipInputStream(packed.toByteArray().inputStream()).use { zip ->
            assertEquals("rexton-$id.json",zip.nextEntry.name);zip.readBytes();assertNull(zip.nextEntry)
        }
    }
}
