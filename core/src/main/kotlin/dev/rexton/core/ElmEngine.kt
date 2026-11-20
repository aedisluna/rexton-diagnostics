package dev.rexton.core

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class PromptFramer(private val maxBytes: Int = 262144) {
    private val buffer = StringBuilder()
    fun feed(bytes: ByteArray): List<String> {
        val frames = mutableListOf<String>()
        for (b in bytes) {
            val c = (b.toInt() and 255).toChar()
            if (c == '>') { frames += buffer.toString(); buffer.setLength(0) }
            else { if (buffer.length >= maxBytes) throw IOException("Ответ ELM превышает $maxBytes байт"); buffer.append(c) }
        }
        return frames
    }
}
object ElmText {
    fun clean(body: String, command: ElmRequest): String = body.replace("\u0000", "").split(Regex("[\r\n]+"))
        .filterNot { it.replace(" ", "").trim().equals(command.wire, true) }.joinToString("\n").trim()
    fun status(body: String): ReplyStatus {
        val upper = body.uppercase()
        return when {
            "STOPPED" in upper -> ReplyStatus.STOPPED
            "UNABLE TO CONNECT" in upper || Regex("BUS INIT.*ERROR").containsMatchIn(upper) -> ReplyStatus.VEHICLE_UNREACHABLE
            listOf("CAN ERROR", "BUS ERROR", "DATA ERROR", "BUFFER FULL", "BUS BUSY", "LV RESET", "<DATA ERROR").any { it in upper } || upper.lines().any { it.trim() == "?" } -> ReplyStatus.ADAPTER_ERROR
            "NO DATA" in upper -> ReplyStatus.NO_DATA
            else -> ReplyStatus.OK
        }
    }
    fun protocolNumber(text: String): Int? = text.trim().uppercase().removePrefix("A").takeIf { it.matches(Regex("[1-9A-C]")) }?.toInt(16)
}

class ElmEngine(
    private val transport: ElmTransport,
    scope: CoroutineScope,
    private val record: (WireEvent) -> Unit = {},
    private val retryCount: Int = 1,
    private val timeoutOverrideMs: Long? = null,
    private val resyncMs: Long = 2000
) {
    private val mutex = Mutex()
    private val frames = Channel<String>(64)
    private var poisoned = false
    private var sequence = 0L
    @Volatile private var activeId: Long? = null
    private val reader = scope.launch {
        val framer = PromptFramer()
        try {
            transport.incoming.collect { bytes ->
                record(WireEvent(Instant.now().toString(), System.nanoTime(), activeId, "RX", bytes.copyOf()))
                framer.feed(bytes).forEach { frames.send(it) }
            }
            frames.close(IOException("Транспорт закрыт"))
        } catch (e: CancellationException) { frames.close(e); throw e }
        catch (e: Exception) { frames.close(e) }
    }
    suspend fun execute(command: ElmRequest): ElmReply = mutex.withLock {
        check(!poisoned) { "Нужно переподключиться: потеряна граница ответа ELM" }
        val retries = if(command.retryable) retryCount else 0
        repeat(retries + 1) { attempt ->
            while (frames.tryReceive().isSuccess) { /* Unsolicited prompts already preserved in raw log. */ }
            val id = ++sequence
            activeId = id
            val bytes = (command.wire + "\r").toByteArray(Charsets.US_ASCII)
            record(WireEvent(Instant.now().toString(), System.nanoTime(), id, "TX", bytes.copyOf()))
            try { transport.write(bytes) } catch (e: Exception) { poison(); throw e }
            val body = try { withTimeoutOrNull(timeoutOverrideMs ?: command.timeoutMs) {
                val parts = mutableListOf(frames.receive())
                while(command.responsePendingService != null && KwpDtcParser.pendingOnly(ElmText.clean(parts.joinToString("\n"),command),command.responsePendingService!!)) {
                    parts += frames.receive()
                }
                parts.joinToString("\n")
            } } catch(e: CancellationException) { poison(); throw e }
            if (body == null) {
                if(!command.retryable) {
                    poison()
                    throw IOException("Результат ${command.wire} неизвестен: таймаут. Повторная отправка запрещена; нужно подключиться заново и прочитать DTC")
                }
                // A retry is safe only after the previous response's actual prompt was received.
                val resynced = withTimeoutOrNull(resyncMs) { frames.receive(); true } == true
                if (!resynced || attempt == retries) {
                    poison()
                    throw IOException("Таймаут ${command.wire}; исходный RX сохранён. Требуется переподключение")
                }
            } else {
                val clean = ElmText.clean(body, command)
                val status = ElmText.status(clean)
                if (status != ReplyStatus.STOPPED || attempt == retries) {
                    activeId = null
                    return@withLock ElmReply(command, clean, status, attempt + 1, id)
                }
            }
        }
        error("Недостижимое состояние очереди")
    }
    private fun poison() { poisoned = true; activeId = null; transport.close() }
    fun close() { poisoned = true; reader.cancel(); transport.close(); frames.close() }
}
