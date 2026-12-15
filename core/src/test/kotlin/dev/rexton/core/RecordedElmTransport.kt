package dev.rexton.core
// Offline fixture. Excluded from the APK distributed to the vehicle owner.

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

data class ReplayFragment(val atMicros: Long, val bytes: ByteArray)
data class ReplayExchange(
    val request: ElmRequest, val status: ReplyStatus, val body: String, val fragments: List<ReplayFragment>
)
data class ElmRecording(val kind: String, val exchanges: List<ReplayExchange>) {
    companion object {
        fun parse(text: String): ElmRecording {
            val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
            require(lines.firstOrNull() == "# rexton-replay-v1") { "Неизвестный формат записи" }
            val kind = lines.getOrNull(1)?.removePrefix("# kind=")
            require(kind in listOf("kwp", "standard", "inventory")) { "Неизвестный тип записи" }
            fun unhex(hex: String): ByteArray {
                require(hex.length % 2 == 0 && hex.all { it in "0123456789ABCDEF" }) { "Некорректный hex" }
                return hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            }
            val exchanges = lines.drop(2).filterNot { it.startsWith("#") }.map { line ->
                val cells = line.split('\t')
                require(cells.size == 4) { "Некорректная строка записи" }
                val request = (Command.entries + LegacyKwpCommand.entries).firstOrNull { it.wire == cells[0] }
                    ?: cells[0].takeIf { it.matches(Regex("01[0-9A-F]{2}")) }
                        ?.let { Mode01InventoryRequest(it.drop(2).toInt(16)) }
                    ?: throw IllegalArgumentException("Команда записи не поддерживается: ${cells[0]}")
                val fragments = cells[3].split('|').map { part ->
                    val pair = part.split(':')
                    require(pair.size == 2)
                    ReplayFragment(pair[0].toLong(), unhex(pair[1]))
                }
                require(fragments.isNotEmpty() && fragments.all { it.atMicros in 0..60_000_000 && it.bytes.isNotEmpty() })
                require(fragments.zipWithNext().all { (a, b) -> a.atMicros <= b.atMicros })
                ReplayExchange(request, ReplyStatus.valueOf(cells[1]), unhex(cells[2]).toString(Charsets.UTF_8), fragments)
            }
            require(exchanges.isNotEmpty()) { "Запись пуста" }
            return ElmRecording(kind!!, exchanges)
        }
    }
}

/** Replays a strict transcript. Never falls back to generated data or a Bluetooth transport. */
class RecordedElmTransport(
    private val scope: CoroutineScope,
    private val recording: ElmRecording,
    private val splitBytes: Int? = null
) : ElmTransport {
    init { require(splitBytes == null || splitBytes > 0) }
    private val channel = Channel<ByteArray>(Channel.UNLIMITED)
    private var cursor = 0
    private var closed = false
    private var delivery: Job? = null
    override val incoming = channel.receiveAsFlow()
    override val name = "Запись Rexton · ${recording.kind}"
    val exhausted: Boolean get() = cursor == recording.exchanges.size
    fun requireExhausted() { check(exhausted) { "В записи осталось команд: ${recording.exchanges.size - cursor}" } }

    override suspend fun write(bytes: ByteArray) {
        check(!closed) { "Воспроизведение закрыто" }
        val next = recording.exchanges.getOrNull(cursor) ?: throw IOException("Запись закончилась; запустите её заново")
        val actual = bytes.toString(Charsets.US_ASCII)
        if (actual != next.request.wire + "\r") {
            throw IOException("Расхождение с записью #${cursor + 1}: ожидалось ${next.request.wire}, получено ${actual.trim()}")
        }
        cursor++
        delivery = scope.launch {
            var previous = 0L
            for (fragment in next.fragments) {
                // Round absolute timestamps instead of accumulating rounding error between notifications.
                val atMillis = fragment.atMicros / 1000
                delay(atMillis - previous)
                previous = atMillis
                if (splitBytes == null) channel.send(fragment.bytes.copyOf())
                else fragment.bytes.toList().chunked(splitBytes).forEach { channel.send(it.toByteArray()) }
            }
        }
    }
    override fun close() {
        closed = true
        delivery?.cancel()
        channel.close()
    }
}
