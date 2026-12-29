package dev.rexton.app

import com.google.gson.Gson
import dev.rexton.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant

internal data class OilState(
    val book: OilBook = OilBook(), val spans: List<EngineSpan> = emptyList(),
    val warnings: Set<String> = emptySet(), val busy: Boolean = true, val message: String? = null,
    val error: String? = null, val bookReadable: Boolean = false
)

/** One local D27DT profile. No adapter address, VIN, frames or notes in the observation index. */
internal class OilFiles(private val dir: File) {
    private val gson = Gson()
    private val journal = File(dir, "changes.json")
    fun book(): OilBook = if (!journal.exists()) OilBook() else
        requireNotNull(gson.fromJson(journal.readText(), OilBook::class.java)).validated(instantAt(Long.MAX_VALUE))
    fun save(book: OilBook) = write(journal, gson.toJson(book))

    fun load(accept: (String, OilObservations) -> Unit): Int {
        var failures = 0
        dir.listFiles().orEmpty().filter { it.name.startsWith("run-") && it.extension == "json" }.forEach { f ->
            try {
                val result = gson.fromJson(f.readText(), OilObservations::class.java)
                require(result.source.isNotBlank() && result.version > 0)
                requireNotNull(result.warnings)
                require(result.spans.all { it.start < it.end && it.nanos > 0 })
                accept(f.nameWithoutExtension, result)
            } catch (_: Exception) { failures++ }
        }
        return failures
    }

    fun key(source: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(source.toByteArray())
        return "run-" + hash.joinToString("") { "%02x".format(it) }
    }

    fun save(key: String, observations: OilObservations) =
        write(File(dir, "$key.json"), gson.toJson(observations))

    private fun write(target: File, json: String) {
        dir.mkdirs()
        val tmp = File.createTempFile("oil-", ".tmp", dir)
        try {
            FileOutputStream(tmp).use { out -> out.write(json.toByteArray()); out.fd.sync() }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
    }
}

/** All mutations are serialized off the UI/ELM threads. Long scans run separately from live checkpoints. */
internal class OilRepository(
    dir: File, private val store: SessionStore, private val scope: CoroutineScope,
    private val checkpointMs: Long = 20_000L
) {
    private val files = OilFiles(dir)
    private val queue = Channel<() -> Unit>(Channel.UNLIMITED)
    private val mutable = MutableStateFlow(OilState())
    val state = mutable.asStateFlow()
    private val closed = mutableMapOf<String, OilObservations>()
    private var history = emptyList<EngineSpan>()
    private var historyWarnings = emptySet<String>()
    private var live = OilAccumulator()
    private var source: String? = null
    private var checkpoint: Job? = null
    private var dirty = false

    init {
        store.oilObserver = { row -> queue.trySend { observe(row) } }
        scope.launch(Dispatchers.IO) {
            try {
                mutable.value = mutable.value.copy(book = files.book(), bookReadable = true)
            } catch (_: Exception) {
                mutable.value = mutable.value.copy(error = "Журнал замен не прочитан. Исходный файл сохранён.")
            }
            val failed = files.load { key, saved -> closed[key] = saved }
            rebuild()
            scan(false, failed)
            for (job in queue) try {
                job()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mutable.value = mutable.value.copy(error = "Ошибка учёта. Проверьте хранилище и повторите пересчёт.")
            }
        }
    }

    private fun rebuild() {
        history = unionEngineSpans(closed.values.flatMap { it.spans })
        historyWarnings = closed.values.flatMapTo(mutableSetOf()) { it.warnings }
        publish()
    }

    private fun publish() {
        val current = live.snapshot(source.orEmpty())
        val spans = when {
            current.spans.isEmpty() -> history
            history.isEmpty() || history.last().end <= current.spans.first().start -> history + current.spans
            else -> unionEngineSpans(history + current.spans)
        }
        mutable.value = mutable.value.copy(spans = spans, warnings = historyWarnings + current.warnings)
    }

    private fun observe(row: JSONObject) {
        val kind = row.optString("type")
        if (kind == "session_start") {
            live = OilAccumulator()
            source = row.optString("session_id")
        }
        val revision = live.revision
        live.accept(row)
        changed(revision)
        when (kind) {
            "kwp_poll_end", "kwp_probe_start", "timeline_marker" -> checkpoint(false)
            "session_end" -> checkpoint(true)
        }
    }

    fun completed(id: String?, owner: Long, command: Long, phase: EngineStateCandidate) {
        queue.trySend {
            val revision = live.revision
            live.completed(id, owner, command, phase)
            changed(revision)
        }
    }

    private fun changed(before: Long) {
        if (before == live.revision) return
        dirty = true
        publish()
        if (checkpoint == null) {
            checkpoint = scope.launch(Dispatchers.IO) {
                delay(checkpointMs)
                queue.send { checkpoint(false) }
            }
        }
    }

    private fun checkpoint(complete: Boolean) {
        val id = source ?: return
        checkpoint?.cancel()
        checkpoint = null
        if (!dirty && !complete) return
        val result = live.snapshot(id, complete)
        val key = files.key(id)
        files.save(key, result)
        dirty = false
        if (complete) {
            closed[key] = result
            source = null
            live = OilAccumulator()
            rebuild()
        }
    }

    suspend fun save(book: OilBook): String? {
        val result = CompletableDeferred<String?>()
        queue.send {
            result.complete(try {
                check(mutable.value.bookReadable) { "Журнал замен недоступен" }
                val checked = book.validated(Instant.now())
                files.save(checked)
                mutable.value = mutable.value.copy(book = checked, message = null)
                null
            } catch (e: Exception) { e.message ?: "Запись не сохранена" })
        }
        return result.await()
    }

    fun rescan() {
        queue.trySend { if (!mutable.value.busy) scan(true) }
    }

    private fun scan(force: Boolean, initialFailures: Int = 0) {
        mutable.value = mutable.value.copy(busy = true, message = null)
        val current = closed.filterValues { it.complete && it.version == OIL_CALCULATION_VERSION }.keys
        val ids = store.list().map { it.id }.filter { it != store.active }
        scope.launch(Dispatchers.IO) {
            val results = mutableListOf<Pair<String, OilObservations>>()
            var failures = initialFailures
            for (id in ids) {
                val key = files.key(id)
                if (!force && key in current) continue
                try {
                    val observations = store.oilHistory(id) { ensureActive() }
                    results += key to observations
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { failures++ }
            }
            queue.send { install(results, failures, if (force) "Пересчёт завершён" else null) }
        }
    }

    fun importArchive(cache: File, open: () -> InputStream) {
        queue.trySend {
            if (!mutable.value.busy) {
                mutable.value = mutable.value.copy(busy = true, message = null)
                scope.launch(Dispatchers.IO) {
                    val results = mutableListOf<Pair<String, OilObservations>>()
                    var failures = 0
                    try {
                        val temp = File.createTempFile("oil-import-", ".tmp", cache)
                        try {
                            open().use { LogReplayInput.copy(it, temp) { ensureActive() } }
                            val members = LogReplayInput.members(temp)
                            for (member in members.ifEmpty { listOf(null) }) {
                                try {
                                    val data = LogReplayInput.oil(temp, member) { ensureActive() }
                                    results += files.key("import:" + data.source) to data
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { failures++ }
                            }
                        } finally { temp.delete() }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failures++ }
                    queue.send { install(results, failures, "Прочитано журналов: ${results.size}") }
                }
            }
        }
    }

    private fun install(results: List<Pair<String, OilObservations>>, failed: Int, message: String?) {
        var failures = failed
        for ((key, data) in results) {
            val old = closed[key]
            // Never discard a checkpoint when a recovered file is shorter, or a partial export
            // when another part of the same session arrives.
            val completeLocal = data.complete && key == files.key(data.source)
            val combined = if (old == null || completeLocal) data else data.copy(
                spans = unionEngineSpans(data.spans + old.spans), warnings = data.warnings + old.warnings)
            // Inactive JSONL files never reopen. Even an interrupted session has now been
            // indexed to EOF. A manual rescan remains available after file restoration.
            val merged = combined.copy(complete = true)
            if (merged == old) continue
            try {
                files.save(key, merged)
                closed[key] = merged
            } catch (_: Exception) { failures++ }
        }
        rebuild()
        val text = if (failures == 0) message else
            "Не удалось обработать файлов: $failures. Нужны журналы OBD с автомобиля. Ранее учтённое время сохранено."
        mutable.value = mutable.value.copy(busy = false, message = text)
    }
}
