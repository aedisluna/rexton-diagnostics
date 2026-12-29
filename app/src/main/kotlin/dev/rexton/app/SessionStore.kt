package dev.rexton.app

import java.io.File
import com.google.gson.Gson
import dev.rexton.core.KwpBlock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import dev.rexton.core.KwpResearchProfile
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

data class SavedSession(val id: String,val bytes: Long,val compressed: Boolean = false)
data class ArchiveResult(val compressed: Int,val bytesSaved: Long,val errors: List<String>)
class SessionStore(
    private val directory: File,
    private val observedStatus: (Long) -> String? = { null },
    private val vehicleProfile: () -> VehicleProfile = { VehicleProfile() }
) {
    internal var oilObserver: ((JSONObject) -> Unit)? = null
    private val lock = Any()
    private val archiveLock=Any()
    private var exporters=0
    private var owner = 0L
    private var writer: java.io.BufferedWriter? = null
    @Volatile var active: String? = null; private set
    init { directory.mkdirs() }

    private val summaryState = MutableStateFlow<Map<String, SessionSummary>>(emptyMap())
    internal val summaries = summaryState.asStateFlow()
    private var currentSummary = SessionSummaryBuilder()

    // Closed sessions are immutable. Android may discard the index at any time.
    internal fun indexSession(id: String, cache: File, check: () -> Unit) {
        if (id == active || summaryState.value.containsKey(id)) return
        val info = try {
            withSnapshots(listOf(id)) { sources ->
                val source = sources.single()
                val metadata = File(cache, "trip-v1-$id-${source.bytes}.json")
                val gson = Gson()
                val cached = runCatching {
                    if (metadata.isFile) gson.fromJson(metadata.readText(), SessionSummary::class.java) else null
                }.getOrNull()
                cached ?: run {
                    val reader = SessionSummaryBuilder()
                    eachEvent(source, SessionSummaryBuilder.types, check) { reader.accept(it) }
                    reader.result().copy(rate = null, rateAtMs = null).also { result ->
                        runCatching { metadata.writeText(gson.toJson(result)) }
                    }
                }
            }
        } catch (_: Exception) {
            check()
            SessionSummary(unreadable = true)
        }
        summaryState.update { it + (id to info) }
    }
    fun start(transport: String, connectionOwner: Long = 0L, dataSource: String = "vehicle"): String = synchronized(lock) {
        finish()
        val id = Instant.now().toString().replace(":", "-") + "_" + UUID.randomUUID().toString().take(8)
        writer = File(directory,"$id.jsonl").outputStream().bufferedWriter(Charsets.UTF_8)
        currentSummary = SessionSummaryBuilder()
        active = id
        owner = connectionOwner
        append(JSONObject().put("type", "session_start").put("timestamp", Instant.now()).put("schema_version", 1).put("app_version", BuildConfig.VERSION_NAME).put("app_version_code", BuildConfig.VERSION_CODE).put("data_source", dataSource).put("connection_epoch",connectionOwner).put("transport", transport).put("vehicle", "Rexton 2008 diesel 2.7 D27DT AT").put("ecu_variant_confirmed", false).put("kwp_research_map_id", KwpResearchProfile.ID).let{VehicleProfileJson.sessionEvent(it,vehicleProfile(),observedStatus(connectionOwner))})
        id
    }
    fun append(event: JSONObject,connectionOwner: Long? = null,expectedSession:String?=null, block:KwpBlock?=null) = synchronized(lock) {
        if(expectedSession!=null && expectedSession!=active)return@synchronized
        if(connectionOwner != null && connectionOwner != owner) return@synchronized
        val id = active ?: return@synchronized
        val output=writer ?: error("Файл сессии закрыт")
        event.stripTransportAddress()
        output.write(event.put("session_id",id).toString());output.newLine()
        output.flush() // Keep each complete event readable after a process stop; no per-packet file reopen.
        if (OilAccumulator.relevant(event)) oilObserver?.invoke(event)
        if (event.optString("type") in SessionSummaryBuilder.types) {
            currentSummary.accept(event, block)
            val info = currentSummary.result()
            if (summaryState.value[id] != info) summaryState.update { it + (id to info) }
        }
    }
    fun finish() = synchronized(lock) {
        try {
            if (active != null) {
                val end = JSONObject().put("type", "session_end").put("timestamp", Instant.now())
                currentSummary.result().fuel.takeIf { it.runningMs > 0 }?.let { end.put("fuel_summary", it.exportEstimate()) }
                append(end)
            }
        } finally {
            try { writer?.close() } finally { writer=null;active=null }
        }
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
    fun export(id: String, json: Boolean, output: OutputStream, compactJson: Boolean = false) = withSnapshots(listOf(id)) { sources ->
        val source = sources.single()
        output.bufferedWriter(Charsets.UTF_8).use { writer ->
            SessionExport.write(writer, json, compactJson) { consume -> eachEvent(source, consume = consume) }
        }
    }
    private fun eachEvent(source:ExportSnapshot,types:Set<String>?=null,check:()->Unit={},outline:Boolean=false,
        consume:(JSONObject)->Unit) {
            val snapshot = object : java.io.FilterInputStream(source.file.inputStream()) {
                private var remaining = source.bytes
                override fun read(): Int { if(remaining<=0)return -1;val value=super.read();if(value>=0)remaining--;return value }
                override fun read(bytes: ByteArray, off: Int, len: Int): Int { if(remaining<=0)return -1;val n=super.read(bytes,off,minOf(len.toLong(),remaining).toInt());if(n>0)remaining-=n;return n }
            }
            val input=if(source.compressed)try{GZIPInputStream(snapshot)}catch(e:Exception){snapshot.close();throw e}else snapshot
            input.bufferedReader(Charsets.UTF_8).useLines { lines -> lines.forEach { line ->
                check()
                val prefix = "{\"type\":\""
                // App-generated JSONL puts the type first. Older layouts still use the JSON parser.
                if (types != null && line.startsWith(prefix)) {
                    val typeEnd = line.indexOf('"', prefix.length).takeIf { it >= 0 } ?: line.length
                    val type = line.substring(prefix.length, typeEnd)
                    if (type !in types) return@forEach
                    val timestampPrefix = "\",\"timestamp\":\""
                    if (outline && type != "session_start" && line.startsWith(timestampPrefix, typeEnd)) {
                        val from = typeEnd + timestampPrefix.length
                        val to = line.indexOf('"', from)
                        if (to > from) {
                            consume(JSONObject().put("type", type).put("timestamp", line.substring(from, to)))
                            return@forEach
                        }
                    }
                }
                val event=try{JSONObject(line)}catch(_:Exception){JSONObject().put("type","incomplete_record").put("raw_text",line)}
                if (types == null || event.optString("type") in types) consume(event)
            } }
    }
    fun history(id:String,end:Long?,focus:Long?=null,whole:Boolean=false,viewport:HistoryViewport?=null,
        check:()->Unit):SessionHistory = withSnapshots(listOf(id)) { sources ->
        val source = sources.single()
        val outline: (((JSONObject) -> Unit) -> Unit)? = if (whole || focus != null || viewport != null) {
            { consume -> eachEvent(source, SessionHistory.historyTypes, check, outline = true, consume = consume) }
        } else null
        SessionHistory.read(end,focus,whole,viewport,outline) { consume ->
            eachEvent(source, SessionHistory.historyTypes, check, consume = consume)
        }
    }
    internal fun oilHistory(id: String, check: () -> Unit): OilObservations = withSnapshots(listOf(id)) { files ->
        require(id != active)
        val counter = OilAccumulator()
        var opened = false
        var closed = false
        eachEvent(files.single(), OilAccumulator.types, check) { row ->
            if (row.optString("type") == "session_start") opened = row.optString("session_id") == id
            closed = opened && row.optString("type") == "session_end" && row.optString("session_id") == id
            counter.accept(row)
        }
        counter.endPoll()
        counter.snapshot(id, closed)
    }

    internal fun replay(id: String, check: () -> Unit): LogReplayTrack = withSnapshots(listOf(id)) { sources ->
        require(id != active) { "Сначала завершите запись сессии" }
        val builder = LogReplayBuilder(sessionLabel(id))
        eachEvent(sources.single(), replayEventTypes, check) { row -> builder.accept(row) }
        builder.build()
    }

    internal fun startReport(id: String, check: () -> Unit): StartReport = withSnapshots(listOf(id)) { sources ->
        StartReport.read(id) { consume -> eachEvent(sources.single(), StartReport.eventTypes, check, consume = consume) }
    }
    fun exportZip(id: String,json: Boolean,output: OutputStream) = exportZip(listOf(id),json,output)
    fun exportZip(ids: List<String>, json: Boolean, output: OutputStream, includeUnknown: Boolean = false, compactJson: Boolean = false) {
        // Validate every input and fix all lengths before writing the first entry.
        withSnapshots(ids) { sources ->
            ZipOutputStream(output.buffered(64 * 1024)).use { zip ->
                zip.setLevel(6)
                val extension = if (json) "json" else "csv"
                val writer = zip.bufferedWriter(Charsets.UTF_8)
                for (source in sources) {
                    zip.putNextEntry(ZipEntry("rexton-${source.id}.$extension"))
                    var hasUnmappedResponses = false
                    SessionExport.write(writer, json, compactJson) { consume ->
                        eachEvent(source) { row ->
                            if (includeUnknown && !hasUnmappedResponses && row.isUnmappedLocalResponse()) hasUnmappedResponses = true
                            consume(row)
                        }
                    }
                    writer.flush()
                    zip.closeEntry()
                    if (hasUnmappedResponses) {
                        zip.putNextEntry(ZipEntry("kwp-unknown-${source.id}.json"))
                        SessionExport.write(writer, json = true) { consume ->
                            eachEvent(source, types = setOf(LOCAL_DISCOVERY_RESULT)) { row ->
                                if (row.isUnmappedLocalResponse()) consume(row)
                            }
                        }
                        writer.flush()
                        zip.closeEntry()
                    }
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
}
