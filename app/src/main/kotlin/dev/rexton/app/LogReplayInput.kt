package dev.rexton.app

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile

internal object LogReplayInput {
    private const val BYTE_LIMIT = 256L * 1024 * 1024
    private val eventKeys = setOf("type", "timestamp", "response_received_at", "response_received_monotonic_ns",
        "session_id", "data_source", "connection_epoch", "command", "command_id", "status", "adapter_status",
        "raw_hex", "raw_text", "obd_payload_hex", "ecu", "pid", "scan_role", "marker_kind", "phase", "trigger", "detail",
        "metric_id", "value", "frame_ref", "engine_code", "measurement_source")

    fun copy(input: InputStream, target: File, check: () -> Unit) {
        input.limited().use { source ->
            target.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    check()
                    val length = source.read(buffer)
                    if (length < 0) break
                    output.write(buffer, 0, length)
                }
            }
        }
    }

    fun members(file: File): List<String> {
        val signature = file.inputStream().use { it.readNBytes(4) }
        if (signature.size < 4 || signature[0] != 0x50.toByte() || signature[1] != 0x4B.toByte()) {
            return emptyList()
        }
        return ZipFile(file).use { zip ->
            val names = zip.entries().asSequence().filter { entry ->
                val name = entry.name.substringAfterLast('/').lowercase()
                !entry.isDirectory && !name.startsWith("kwp-unknown-") &&
                    listOf(".json", ".jsonl", ".jsonl.gz").any(name::endsWith)
            }.map { it.name }.take(101).toList()
            require(names.size <= 100) { "В архиве больше 100 журналов. Выберите меньший ZIP." }
            require(names.isNotEmpty()) { "В ZIP нет JSON-журналов Rexton" }
            require(names.distinct().size == names.size) { "В ZIP повторяются имена журналов" }
            names.sorted()
        }
    }

    fun load(file: File, name: String, member: String?, check: () -> Unit): LogReplayTrack =
        if (member == null) {
            file.inputStream().use { read(it, name, check) }
        } else ZipFile(file).use { zip ->
            val entry = zip.getEntry(member) ?: error("Журнал в ZIP недоступен")
            require(entry.size <= BYTE_LIMIT) { "Распакованный журнал больше 256 МиБ" }
            zip.getInputStream(entry).use { read(it, member.substringAfterLast('/'), check) }
        }

    private fun read(input: InputStream, name: String, check: () -> Unit): LogReplayTrack {
        val builder = LogReplayBuilder(name)
        readEvents(input, check, builder::accept)
        return builder.build()
    }

    fun oil(file: File, member: String?, check: () -> Unit): OilObservations {
        val counter = OilAccumulator()
        var source: String? = null
        fun parse(input: InputStream) {
            readEvents(input, check) { row ->
                val id = row.optString("session_id")
                if (row.optString("type") == "session_start") {
                    require(source == null && id.isNotBlank()) { "Неверное начало сессии" }
                    source = id
                }
                require(id.isBlank() || id == source) { "Смешаны разные сессии" }
                counter.accept(row)
            }
        }
        if (member == null) file.inputStream().use(::parse)
        else ZipFile(file).use { zip ->
            val entry = zip.getEntry(member) ?: error("Журнал в ZIP недоступен")
            require(entry.size <= BYTE_LIMIT) { "Распакованный журнал больше 256 МиБ" }
            zip.getInputStream(entry).use(::parse)
        }
        counter.endPoll()
        require(counter.sawVehicle && counter.sawRpm) { "Нет записей оборотов D27DT с автомобиля" }
        return counter.snapshot(requireNotNull(source), true)
    }

    private fun readEvents(input: InputStream, check: () -> Unit, accept: (JSONObject) -> Unit) {
        val source = input.buffered()
        source.mark(2)
        val gzip = source.read() == 0x1F && source.read() == 0x8B
        source.reset()
        JsonReader((if (gzip) GZIPInputStream(source) else source).limited().reader(Charsets.UTF_8)).use { json ->
            json.strictness = Strictness.STRICT
            require(json.peek() == JsonToken.BEGIN_OBJECT) { "Ожидается журнал Rexton в JSON или JSONL" }
            json.beginObject()
            var wrapped = false
            var headerVersion: Int? = null
            val first = JSONObject()
            while (json.hasNext()) {
                check()
                when (val key = json.nextName()) {
                    "schema_version" -> headerVersion = json.nextInt()
                    "events" -> {
                        require(!wrapped) { "В журнале повторяется массив событий" }
                        wrapped = true
                        json.beginArray()
                        while (json.hasNext()) {
                            check()
                            accept(json.readEvent())
                        }
                        json.endArray()
                    }
                    else -> json.readField(first, key)
                }
            }
            json.endObject()
            require(headerVersion == null || headerVersion == 1) { "Эта версия журнала пока не поддерживается" }
            if (!wrapped) {
                accept(first)
                while (true) {
                    check()
                    // JSONL permits multiple roots; each object is parsed in strict mode.
                    json.strictness = Strictness.LENIENT
                    val next = json.peek()
                    if (next == JsonToken.END_DOCUMENT) break
                    require(next == JsonToken.BEGIN_OBJECT) { "После события ожидается JSON-объект" }
                    json.strictness = Strictness.STRICT
                    accept(json.readEvent())
                }
            } else require(json.peek() == JsonToken.END_DOCUMENT) { "Лишние данные после списка событий" }
        }
    }

    private fun JsonReader.readEvent(): JSONObject {
        val row = JSONObject()
        beginObject()
        while (hasNext()) readField(row, nextName())
        endObject()
        return row
    }

    private fun JsonReader.readField(row: JSONObject, key: String) {
        if (key in eventKeys && (peek() == JsonToken.STRING || peek() == JsonToken.NUMBER)) {
            val value = nextString()
            if (value.length <= 16_384) row.put(key, value)
        } else skipValue()
    }

    private fun InputStream.limited() = object : FilterInputStream(this) {
        private var remaining = BYTE_LIMIT

        override fun read(): Int {
            val value = super.read()
            if (value != -1) decrement(1)
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = super.read(buffer, offset, minOf(length.toLong(), remaining + 1).toInt())
            if (count > 0) decrement(count)
            return count
        }

        private fun decrement(count: Int) {
            remaining -= count
            require(remaining >= 0) { "Размер журнала превышает 256 МиБ" }
        }
    }
}
