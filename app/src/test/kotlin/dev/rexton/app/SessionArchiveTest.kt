package dev.rexton.app

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.concurrent.*
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipInputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionArchiveTest {
    private fun populate(store: SessionStore): String {
        val id=store.start("sim",1,"synthetic")
        repeat(200){store.append(JSONObject().put("type","wire").put("raw_hex","0D3E").put("raw_text","line\r\n>").put("sequence",it))}
        store.finish();return id
    }
    @Test fun compressionPreservesEveryByteAndAllExportFormats() {
        val dir=Files.createTempDirectory("rexton-storage").toFile();val store=SessionStore(dir);val id=populate(store)
        val raw=java.io.File(dir,"$id.jsonl").readBytes()
        val before=listOf(true,false).map{json->ByteArrayOutputStream().also{store.export(id,json,it)}.toByteArray()}
        val result=store.archiveClosed();assertEquals(1,result.compressed);assertTrue(result.errors.isEmpty());assertTrue(result.bytesSaved>0)
        assertFalse(java.io.File(dir,"$id.jsonl").exists())
        GZIPInputStream(java.io.File(dir,"$id.jsonl.gz").inputStream()).use{assertArrayEquals(raw,it.readBytes())}
        assertTrue(store.list().single().compressed)
        for((i,json) in listOf(true,false).withIndex()) {
            val output=ByteArrayOutputStream();store.export(id,json,output);assertArrayEquals(before[i],output.toByteArray())
            val zip=ByteArrayOutputStream();store.exportZip(id,json,zip)
            ZipInputStream(zip.toByteArray().inputStream()).use{it.nextEntry;assertArrayEquals(before[i],it.readBytes())}
        }
    }
    @Test fun activeRecordingIsNeverReplacedAndMixedBatchStillWorks() {
        val dir=Files.createTempDirectory("rexton-storage-active").toFile();val store=SessionStore(dir);val old=populate(store);val live=store.start("sim",2,"synthetic")
        assertEquals(1,store.archiveClosed().compressed);assertTrue(java.io.File(dir,"$live.jsonl").exists());assertFalse(java.io.File(dir,"$live.jsonl.gz").exists())
        store.append(JSONObject().put("type","still_live"),2)
        val output=ByteArrayOutputStream();store.exportZip(listOf(old,live),true,output)
        ZipInputStream(output.toByteArray().inputStream()).use { z ->z.nextEntry;z.readBytes();assertEquals("rexton-$live.json",z.nextEntry.name);assertTrue(z.readBytes().toString(Charsets.UTF_8).contains("still_live")) }
        store.finish()
    }
    @Test fun anExportLeaseProtectsLaterFilesUntilTheWholeBatchFinishes() {
        val dir=Files.createTempDirectory("rexton-storage-lease").toFile();val store=SessionStore(dir);val id=populate(store)
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val executor=Executors.newSingleThreadExecutor()
        try {
            val stream=object:ByteArrayOutputStream(){override fun write(b:ByteArray,off:Int,len:Int){entered.countDown();check(release.await(5,TimeUnit.SECONDS));super.write(b,off,len)}}
            val export=executor.submit{store.exportZip(listOf(id),true,stream)};assertTrue(entered.await(3,TimeUnit.SECONDS))
            assertEquals(0,store.archiveClosed().compressed);assertTrue(java.io.File(dir,"$id.jsonl").exists())
            release.countDown();export.get(5,TimeUnit.SECONDS);assertEquals(1,store.archiveClosed().compressed)
        } finally {release.countDown();executor.shutdownNow()}
    }
    @Test fun corruptedExistingGzipNeverDestroysTheOriginal() {
        val dir=Files.createTempDirectory("rexton-storage-corrupt").toFile();val store=SessionStore(dir);val id=populate(store);val source=java.io.File(dir,"$id.jsonl");val bytes=source.readBytes()
        java.io.File(dir,"$id.jsonl.gz").writeText("broken")
        val result=store.archiveClosed();assertEquals(0,result.compressed);assertFalse(result.errors.isEmpty());assertArrayEquals(bytes,source.readBytes());assertFalse(store.list().single().compressed)
    }
    @Test fun aVerifiedDuplicateAfterInterruptedCommitCanBeFinished() {
        val dir=Files.createTempDirectory("rexton-storage-recover").toFile();val store=SessionStore(dir);val id=populate(store);val source=java.io.File(dir,"$id.jsonl")
        GZIPOutputStream(java.io.File(dir,"$id.jsonl.gz").outputStream()).use{it.write(source.readBytes())}
        assertEquals(1,store.list().size);assertEquals(1,store.archiveClosed().compressed);assertFalse(source.exists())
    }
    @Test fun damagedArchivedInputFailsExportInsteadOfReportingSuccess() {
        val dir=Files.createTempDirectory("rexton-storage-crc").toFile();val store=SessionStore(dir);val id=populate(store);store.archiveClosed()
        val file=java.io.File(dir,"$id.jsonl.gz");val data=file.readBytes();data[data.size-8]=(data[data.size-8].toInt() xor 1).toByte();file.writeBytes(data)
        assertThrows(java.io.IOException::class.java){store.export(id,true,ByteArrayOutputStream())}
        assertTrue(file.exists())
    }
}
