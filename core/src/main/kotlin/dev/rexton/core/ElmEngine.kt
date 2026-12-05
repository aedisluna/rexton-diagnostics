package dev.rexton.core

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class OwnedPrompt(val body: String, val commandId: Long?)
private data class TimedPrompt(val frame: OwnedPrompt, val timestamp: String, val nanos: Long)

class PromptFramer(private val maxBytes: Int = 262144) {
    private val buffer = StringBuilder()
    private var owner: Long? = null
    private var ownerAssigned = false
    fun feed(bytes: ByteArray): List<String> = feedOwned(bytes,null).map{it.body}
    internal fun feedOwned(bytes: ByteArray, commandId: Long?): List<OwnedPrompt> {
        val result=mutableListOf<OwnedPrompt>()
        for(b in bytes) {
            val c=(b.toInt() and 255).toChar()
            // Leading CR/LF from an idle adapter do not own the next reply's content.
            if(!ownerAssigned && !c.isWhitespace()) { owner=commandId;ownerAssigned=true }
            if(c=='>') {
                result+=OwnedPrompt(buffer.toString(),owner)
                buffer.setLength(0);owner=null;ownerAssigned=false
            } else {
                if(buffer.length>=maxBytes)throw IOException("Ответ ELM превышает $maxBytes байт")
                buffer.append(c)
            }
        }
        return result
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
    private val resyncMs: Long = 2000,
    private val onUnsolicited: (Long)->Unit = {},
    private val onFailure: (String)->Unit = {}
) {
    private val mutex = Mutex()
    private val frames = Channel<TimedPrompt>(64)
    @Volatile private var poisoned = false
    @Volatile private var readerFailure: Exception? = null
    private var unsolicitedCount=0L
    private var sequence = 0L
    @Volatile private var activeId: Long? = null
    private val reader = scope.launch {
        val framer = PromptFramer()
        try {
            transport.incoming.collect { bytes ->
                val packetOwner=activeId
                val receivedNanos=System.nanoTime()
                val receivedAt=Instant.now().toString()
                record(WireEvent(receivedAt,receivedNanos,packetOwner,"RX",bytes.copyOf()))
                for(frame in framer.feedOwned(bytes,packetOwner)) {
                    if(frame.commandId!=null && frame.commandId==activeId) {
                        // Never suspend the RX reader behind a protocol queue.
                        if(frames.trySend(TimedPrompt(frame,receivedAt,receivedNanos)).isFailure)throw IOException("Слишком много ответов ELM; raw сохранён, требуется переподключение")
                    } else if(frame.body.isNotBlank()) {
                        unsolicitedCount++
                        if(unsolicitedCount==1L || unsolicitedCount%64L==0L)onUnsolicited(unsolicitedCount)
                    }
                }
            }
            throw IOException("Транспорт закрыт")
        } catch(e:CancellationException) { frames.close(e);throw e }
        catch(e:Exception) {
            if(!poisoned) {
                readerFailure=e;poisoned=true;activeId=null
                frames.close(e)
                runCatching{transport.close()}
                runCatching{onFailure(e.message ?: "Ошибка чтения ELM")}
            } else frames.close(e)
        }
    }
    private suspend fun receive(id: Long): TimedPrompt {
        while(true) {
            val frame=frames.receive()
            readerFailure?.let{throw it}
            if(frame.frame.commandId==id)return frame
            // Previous owners' bytes are retained in raw, never used as this reply.
        }
    }

    suspend fun execute(command: ElmRequest): ElmReply = mutex.withLock {
        check(!poisoned) { "Нужно переподключиться: потеряна граница ответа ELM" }
        val retries = if(command.retryable) retryCount else 0
        repeat(retries + 1) { attempt ->
            while (frames.tryReceive().isSuccess) { /* Unsolicited prompts already preserved in raw log. */ }
            val id = ++sequence
            activeId = id
            val bytes = (command.wire + "\r").toByteArray(Charsets.US_ASCII)
            val sentNanos=System.nanoTime()
            val sentAt=Instant.now().toString()
            record(WireEvent(sentAt, sentNanos, id, "TX", bytes.copyOf()))
            fun timing(prompt: TimedPrompt?) = ExchangeTime(sentAt,sentNanos,prompt?.timestamp,prompt?.nanos)
            try { transport.write(bytes) } catch (e: Exception) { poison(); throw e }
            val parts = mutableListOf<TimedPrompt>()
            val prompts = try { withTimeoutOrNull(timeoutOverrideMs ?: command.timeoutMs) {
                parts += receive(id)
                while(command.responsePendingService != null && KwpDtcParser.pendingOnly(ElmText.clean(parts.joinToString("\n"){it.frame.body},command),command.responsePendingService!!)) {
                    parts += receive(id)
                }
                parts
            } } catch(e: CancellationException) { poison(); throw e }
            if (prompts == null) {
                if (command is KwpExplorerRead) {
                    // Preserve any pending reply and its command id. No later request can own a late prompt.
                    poisoned = true
                    activeId = null
                    val clean = ElmText.clean(parts.joinToString("\n") { it.frame.body }, command)
                    return@withLock ElmReply(command, clean, ReplyStatus.TIMEOUT, attempt+1, id, timing(parts.lastOrNull()))
                }
                if(command is StartPidRequest) {
                    val late = try { withTimeoutOrNull(resyncMs) {
                        var prompt=receive(id)
                        while(KwpDtcParser.pendingOnly(ElmText.clean(prompt.frame.body,command),command.responsePendingService)) {
                            prompt=receive(id)
                        }
                        prompt
                    } } catch(e: CancellationException) { poison(); throw e }
                    if(late == null) {
                        val result=ElmReply(command,"",ReplyStatus.TIMEOUT,attempt+1,id,timing(null))
                        // Return the timeout for logging. A subsequent command must use a fresh transport.
                        poisoned=true
                        activeId=null
                        return@withLock result
                    }
                    activeId=null
                    return@withLock ElmReply(command,ElmText.clean(late.frame.body,command),ReplyStatus.TIMEOUT,attempt+1,id,timing(late))
                }
                if(!command.retryable) {
                    poison()
                    throw IOException("Результат ${command.wire} неизвестен: таймаут. Повторная отправка запрещена; нужно подключиться заново и прочитать DTC")
                }
                // A retry is safe only after the previous response's actual prompt was received.
                val resynced = withTimeoutOrNull(resyncMs) { receive(id); true } == true
                if (!resynced || attempt == retries) {
                    poison()
                    throw IOException("Таймаут ${command.wire}; исходный RX сохранён. Требуется переподключение")
                }
            } else {
                val clean = ElmText.clean(prompts.joinToString("\n"){it.frame.body}, command)
                val status = ElmText.status(clean)
                if (status != ReplyStatus.STOPPED || attempt == retries) {
                    activeId = null
                    return@withLock ElmReply(command, clean, status, attempt + 1, id, timing(prompts.last()))
                }
            }
        }
        error("Недостижимое состояние очереди")
    }
    private fun poison() { poisoned = true; activeId = null; transport.close() }
    fun close() { poisoned = true; reader.cancel(); transport.close(); frames.close() }
}
