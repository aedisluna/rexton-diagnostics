package dev.rexton.app

import java.io.File
import dev.rexton.core.VehicleProfile
import java.io.OutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.time.Instant
import java.util.UUID
import org.json.JSONObject
import org.json.JSONArray

data class SavedSession(val id: String,val bytes: Long,val compressed: Boolean = false)
data class ArchiveResult(val compressed: Int,val bytesSaved: Long,val errors: List<String>)
class SessionStore(private val directory: File,private val vehicleProfile:()->VehicleProfile={VehicleProfile()}) {
    private val lock = Any()
    private val archiveLock=Any()
    private var exporters=0
    private var owner = 0L
    private var writer: java.io.BufferedWriter? = null
    @Volatile var active: String? = null; private set
    init { directory.mkdirs() }
    fun start(transport: String, connectionOwner: Long = 0L, dataSource: String = "vehicle"): String = synchronized(lock) {
        finish()
        val id = Instant.now().toString().replace(":", "-") + "_" + UUID.randomUUID().toString().take(8)
        writer = File(directory,"$id.jsonl").outputStream().bufferedWriter(Charsets.UTF_8)
        active = id
        owner = connectionOwner
        append(JSONObject().put("type", "session_start").put("timestamp", Instant.now()).put("schema_version", 1).put("app_version", BuildConfig.VERSION_NAME).put("app_version_code", BuildConfig.VERSION_CODE).put("data_source", dataSource).put("connection_epoch",connectionOwner).put("transport", transport).put("vehicle", "Rexton 2008 diesel 2.7 D27DT AT").put("ecu_variant_confirmed", false).let{VehicleProfileJson.sessionEvent(it,vehicleProfile())})
        id
    }
    fun append(event: JSONObject,connectionOwner: Long? = null,expectedSession:String?=null) = synchronized(lock) {
        if(expectedSession!=null && expectedSession!=active)return@synchronized
        if(connectionOwner != null && connectionOwner != owner) return@synchronized
        val id = active ?: return@synchronized
        val output=writer ?: error("Файл сессии закрыт")
        output.write(event.put("session_id",id).toString());output.newLine()
        output.flush() // Keep each complete event readable after a process stop; no per-packet file reopen.
    }
    fun finish() = synchronized(lock) {
        try { if (active != null) append(JSONObject().put("type", "session_end").put("timestamp", Instant.now())) } finally { try { writer?.close() } finally { writer=null;active=null } }
    }
    fun rebindOwner(connectionOwner: Long) = synchronized(lock) { owner=connectionOwner }
    fun list(): List<SavedSession> = synchronized(lock) {
        directory.listFiles().orEmpty().filter{it.name.endsWith(".jsonl") || it.name.endsWith(".jsonl.gz")}
            .groupBy{it.name.removeSuffix(".gz").removeSuffix(".jsonl")}.map { (id,files) ->
                val file=files.firstOrNull{it.extension=="jsonl"} ?: files.first()
                SavedSession(id,file.length(),file.name.endsWith(".gz"))
            }.sortedByDescending{it.id}
    }
    private data class ExportSnapshot(val id: String,val file: File,val bytes: Long,val compressed: Boolean)
    private fun <T> withSnapshots(ids: List<String>,block: (List<ExportSnapshot>)->T): T {
        val sources=synchronized(lock) {
            require(ids.isNotEmpty()) { "Не выбраны сессии" }
            val files=ids.distinct().map { id ->
                require(id.matches(Regex("[A-Za-z0-9_.-]+"))) { "Некорректный идентификатор сессии" }
                val plain=File(directory,"$id.jsonl")
                val file=if(plain.isFile)plain else File(directory,"$id.jsonl.gz")
                if(!file.isFile)throw java.io.FileNotFoundException("Сессия недоступна: $id")
                ExportSnapshot(id,file,file.length(),file.name.endsWith(".gz"))
            }
            exporters++
            files
        }
        try { return block(sources) } finally { synchronized(lock){exporters--} }
    }
    fun export(id: String,json: Boolean,output: OutputStream) = withSnapshots(listOf(id)){export(it.single(),json,output)}
    private fun export(source: ExportSnapshot,json: Boolean,output: OutputStream) {
        val columns = listOf("timestamp","monotonic_nanos","session_id","type","data_source","command_id","command","direction","status","raw_layer","raw_hex","obd_payload_hex","frames","raw_text","pid","advertised","value","unit","protocol","profile","ecu","category","code","description","manual","manual_page","source_url","attempted_pids","advertised_pids","support_discovery_complete","sample_rows","detail","metric_id","decoder_id","validation","raw_value","byte_offset","byte_offset_origin","formula","elm_command","cycle_ms","cycle_hz","cycle_delay_ms","polling_mode","single_response_hint","command_ids","app_version","app_version_code","dtc_status_byte","pre_clear_codes","post_clear_codes","count","connection_epoch","marker_id","marker_kind","related_marker_id","telemetry","candidate_fields","known_dtcs","dtc_snapshot_status","related_command_ids","previous_valid_read_timestamp","detected_at","changed","baseline","engine_code","engine_source","ecu_identification_status","ecu_variant_confirmed","vehicle_profile","measurement_source","confidence","pressure_role","request_sent_at","request_sent_monotonic_ns","response_received_at","response_received_monotonic_ns","request_duration_ms","sample_hz","phase","phase_confidence","comparison_status","oem_command_id","oem_raw_hex","oem_rpm","observation_delta_ms","rpm_min_step","rpm_non_multiple_of_32","bitmap_supported_pids","mode01_comparison")
        output.bufferedWriter(Charsets.UTF_8).use { writer ->
            if (json) writer.write("{\"schema_version\":1,\"events\":[\n")
            else { writer.write("\uFEFF"); writer.write(columns.joinToString(",")); writer.newLine() }
            var first = true
            eachEvent(source) { event ->
                removeSourceRefs(event)
                if (json) { if (!first) writer.write(",\n"); writer.write(event.toString()); first = false }
                else { writer.write(columns.joinToString(",") { key -> csv(event.opt(key)) }); writer.newLine() }
            }
            if (json) writer.write("\n]}\n")
        }
    }
    // Events are freshly parsed for export; original JSONL/GZIP and raw strings stay untouched.
    private fun removeSourceRefs(value:Any?) {
        when(value) {
            is JSONObject -> { value.remove("source_refs");value.keys().forEach{removeSourceRefs(value.opt(it))} }
            is JSONArray -> repeat(value.length()){removeSourceRefs(value.opt(it))}
        }
    }
    private fun eachEvent(source:ExportSnapshot,consume:(JSONObject)->Unit) {
            val snapshot = object : java.io.FilterInputStream(source.file.inputStream()) {
                private var remaining = source.bytes
                override fun read(): Int { if(remaining<=0)return -1;val value=super.read();if(value>=0)remaining--;return value }
                override fun read(bytes: ByteArray, off: Int, len: Int): Int { if(remaining<=0)return -1;val n=super.read(bytes,off,minOf(len.toLong(),remaining).toInt());if(n>0)remaining-=n;return n }
            }
            val input=if(source.compressed)try{GZIPInputStream(snapshot)}catch(e:Exception){snapshot.close();throw e}else snapshot
            input.bufferedReader(Charsets.UTF_8).useLines { lines -> lines.forEach { line ->
                val event=try{JSONObject(line)}catch(_:Exception){JSONObject().put("type","incomplete_record").put("raw_text",line)}
                consume(event)
            } }
    }
    fun history(id:String,end:Long?,focus:Long?=null,check:()->Unit):SessionHistory = withSnapshots(listOf(id)) { sources ->
        SessionHistory.read(end,focus){consume->eachEvent(sources.single()){event->check();consume(event)}}
    }
    fun exportZip(id: String,json: Boolean,output: OutputStream) = exportZip(listOf(id),json,output)
    fun exportZip(ids: List<String>,json: Boolean,output: OutputStream) {
        // Validate every input and fix all lengths before writing the first entry.
        withSnapshots(ids) { sources ->
        ZipOutputStream(output.buffered(64*1024)).use { zip ->
            zip.setLevel(6)
            // The formatter closes its writer, but the archive must stay open between entries.
            val entry=object:OutputStream() {
                override fun write(b: Int)=zip.write(b)
                override fun write(b: ByteArray,off: Int,len: Int)=zip.write(b,off,len)
                override fun flush()=zip.flush()
                override fun close()=flush()
            }
            sources.forEach { source ->
                zip.putNextEntry(ZipEntry("rexton-${source.id}.${if(json)"json"else"csv"}"))
                export(source,json,entry)
                zip.closeEntry()
            }
        }
        }
    }
    private fun digest(input: InputStream): Pair<Long,String> = input.use {
        val hash=MessageDigest.getInstance("SHA-256");val buffer=ByteArray(64*1024);var size=0L
        while(true){val n=it.read(buffer);if(n<0)break;hash.update(buffer,0,n);size+=n}
        size to hash.digest().joinToString(""){b->"%02x".format(b)}
    }
    /** Closed files only. Verify the entire gzip before atomically installing it and removing the source. */
    fun archiveClosed(): ArchiveResult = synchronized(archiveLock) {
        var count=0;var saved=0L;val errors=mutableListOf<String>()
        directory.listFiles().orEmpty().filter{it.name.startsWith("rexton-archive-") && it.name.endsWith(".tmp")}.forEach{it.delete()}
        val files=synchronized(lock){directory.listFiles().orEmpty().filter{it.extension=="jsonl" && it.nameWithoutExtension!=active}}
        for(file in files) {
            val id=file.nameWithoutExtension
            if(!synchronized(lock){active!=id && exporters==0 && file.isFile})continue
            var temporary: File?=null
            try {
                val original=digest(file.inputStream())
                val target=File(directory,"$id.jsonl.gz")
                val packed=if(target.isFile)target else {
                    val tmp=File.createTempFile("rexton-archive-",".tmp",directory);temporary=tmp
                    java.io.FileOutputStream(tmp).use { output ->
                        val zip=GZIPOutputStream(output,64*1024)
                        try { file.inputStream().use{it.copyTo(zip,64*1024)};zip.finish();zip.flush();output.fd.sync() }
                        finally { zip.close() }
                    }
                    tmp
                }
                check(digest(GZIPInputStream(packed.inputStream()))==original){"Проверка GZIP не пройдена; исходный журнал сохранён"}
                if(packed.length()>=original.first && packed!=target)continue
                synchronized(lock) commit@ {
                    if(active==id || exporters!=0 || !file.isFile || file.length()!=original.first)return@commit
                    if(packed!=target)check(packed.renameTo(target)){"Не удалось установить архив; исходный журнал сохранён"}
                    check(file.delete()){ "Не удалось удалить проверенный несжатый дубликат; обе копии сохранены" }
                    count++;saved+=original.first-target.length()
                }
            } catch(e:Exception){errors+="$id: ${e.message ?: e.javaClass.simpleName}"}
            finally { temporary?.let{if(it.exists())it.delete()} }
        }
        ArchiveResult(count,saved,errors)
    }
    companion object {
        fun csv(value: Any?): String {
            if (value == null || value == JSONObject.NULL) return ""
            var text = value.toString()
            if (value !is Number && text.trimStart().firstOrNull() in listOf('=','+','-','@')) text = "'" + text
            return "\"" + text.replace("\"", "\"\"") + "\""
        }
    }
}
