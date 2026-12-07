package dev.rexton.core

import kotlinx.coroutines.delay

// Source: Car Scanner 2.2.42 profile 601; applicability to the user's ECU is unverified.
// 1081 selects a diagnostic session; 3E is tester-present. No ECU write, clear,
// security-access, reset, coding or actuator commands are sent by this probe.
enum class LegacyKwpCommand(override val wire: String, override val timeoutMs: Long = 7000) : ElmRequest {
    PROTOCOL("ATSP5"), LONG_MESSAGES("ATAL"), HEADER("ATSH8110F1"),
    RESPONSE_TIME("ATST32"), NO_AUTO_WAKEUP("ATSW00"), BAUD("ATIB10"),
    FAST_INIT("ATFI"), SESSION("1081"), TESTER_PRESENT("3E"),
    BLOCK_B0("21B0"), BLOCK_B1("21B1"),
    BLOCK_B0_ONE_REPLY("21B01"), BLOCK_B1_ONE_REPLY("21B11"),
    BLOCK_B2("21B2")
}

// Only the ELM response-count hint changes; ECU payloads remain 21B0/21B1.
enum class KwpPollingMode(val cycleDelayMs: Long, val singleResponse: Boolean) {
    FAST(0,true), COMPATIBLE(0,false), SLOW(1000,false)
}

enum class KwpPollingBlock(val command: LegacyKwpCommand, private val fast: LegacyKwpCommand = command) {
    B0(LegacyKwpCommand.BLOCK_B0, LegacyKwpCommand.BLOCK_B0_ONE_REPLY),
    B1(LegacyKwpCommand.BLOCK_B1, LegacyKwpCommand.BLOCK_B1_ONE_REPLY),
    B2(LegacyKwpCommand.BLOCK_B2);

    fun request(mode: KwpPollingMode): LegacyKwpCommand = if (mode.singleResponse) fast else command

    companion object {
        val standardCycle = setOf(B0, B1)
        val all = entries.toSet()

        fun cycle(selection: Set<KwpPollingBlock>): Set<KwpPollingBlock> =
            (selection - B2).ifEmpty { selection }
    }
}

data class KwpBlock(val reply: ElmReply, val messages: List<ObdMessage>, val status: String, val issues: List<String>)
data class KwpProbeReport(
    val ecuResponded: Boolean,
    val detail: String,
    val blocks: List<KwpBlock>,
    val requested: Set<KwpPollingBlock> = KwpPollingBlock.standardCycle
) {
    private val required = requested.map { it.command }.toSet()
    private val responses = blocks.filter { KwpResponses.baseCommand(it.reply.command) in required }
    val complete: Boolean get() = required.isNotEmpty() && responses.size == required.size &&
        responses.map { KwpResponses.baseCommand(it.reply.command) }.toSet() == required &&
        responses.all { it.status == "RAW_RECEIVED" }
    val singleResponseEligible: Boolean get() = complete && responses.all {
        it.reply.command == LegacyKwpCommand.BLOCK_B2 || it.messages.size == 1
    }
}

class LegacyKwpProbe(private val query: suspend (ElmRequest) -> ElmReply, private val onBlock: (KwpBlock) -> Unit = {}) {
    suspend fun run(requested: Set<KwpPollingBlock> = KwpPollingBlock.standardCycle, stop: () -> Boolean = { false }): KwpProbeReport {
        fun finish(text: String) = KwpProbeReport(false, text, emptyList(), requested)
        for (cmd in listOf(Command.RESET, Command.ECHO_OFF, Command.LINEFEED_OFF, Command.HEADERS_ON, Command.SPACES_OFF,
            LegacyKwpCommand.PROTOCOL, LegacyKwpCommand.LONG_MESSAGES, LegacyKwpCommand.HEADER,
            LegacyKwpCommand.RESPONSE_TIME, LegacyKwpCommand.NO_AUTO_WAKEUP, LegacyKwpCommand.BAUD, LegacyKwpCommand.FAST_INIT)) {
            if (stop()) return finish("Остановлено после ответа; для новой попытки повторите K-line-пробник")
            delay(20)
            if(stop())return finish("Остановлено до следующей команды")
            val r = query(cmd)
            val accepted = r.status == ReplyStatus.OK && when (cmd) {
                Command.RESET -> r.body.isNotBlank()
                LegacyKwpCommand.FAST_INIT -> r.body.trim() == "OK" || r.body.trim().matches(Regex("BUS INIT:.*OK", RegexOption.IGNORE_CASE))
                else -> r.body.trim() == "OK"
            }
            if (!accepted) return finish("K-line: ${cmd.wire}: ${r.body.ifBlank { r.status.name }}. Связь с ECU не подтверждена")
        }
        for ((cmd, marker) in listOf(LegacyKwpCommand.SESSION to listOf(0x50,0x81), LegacyKwpCommand.TESTER_PRESENT to listOf(0x7E))) {
            if (stop()) return finish("Остановлено после ответа; для новой попытки повторите K-line-пробник")
            delay(20)
            if(stop())return finish("Остановлено до следующей команды")
            val r = query(cmd)
            if (!KwpResponses.matchesPositive(r, marker)) {
                return finish("K-line: нет подтверждения ${cmd.wire}; ${r.body}. Данные ECU не получены")
            }
        }
        return readCycle(requested = requested, stop = stop)
    }
    suspend fun readCycle(
        mode: KwpPollingMode = KwpPollingMode.COMPATIBLE,
        requested: Set<KwpPollingBlock> = KwpPollingBlock.standardCycle,
        stop: () -> Boolean = { false }
    ): KwpProbeReport {
        val blocks = mutableListOf<KwpBlock>()
        fun finish(text: String) = KwpProbeReport(blocks.any { it.status == "RAW_RECEIVED" }, text, blocks.toList(), requested)
        if(stop())return finish("Остановлено перед циклом")
        if(mode.cycleDelayMs>0)delay(mode.cycleDelayMs)
        val ordered = KwpPollingBlock.entries.filter { it in requested }
        if (ordered.isEmpty()) return finish("Блоки опроса не выбраны")
        val commands = ordered.map { it.request(mode) }
        for(cmd in commands) {
            if(stop())return finish("Остановлено после текущего ответа; сохранён частичный результат")
            delay(20)
            if(stop())return finish("Остановлено до следующей команды")
            val block=KwpResponses.parse(query(cmd))
            blocks+=block;onBlock(block)
            if (block.status != "RAW_RECEIVED") {
                return finish("K-line: ${cmd.wire} · ${block.status}. Сырые данные сохранены")
            }
        }
        return finish("ECU 10 ответил на ${ordered.joinToString("/")}. Предварительные показания доступны на панели")
    }

    suspend fun readB2(): KwpBlock = KwpResponses.parse(query(LegacyKwpCommand.BLOCK_B2)).also(onBlock)
}

/** One validator is shared by one-shot reads, polling, and numeric decoding. */
object KwpResponses {
    internal fun matchesPositive(reply: ElmReply, prefix: List<Int>): Boolean {
        if (reply.status != ReplyStatus.OK) return false
        val parsed = ObdParser.parse(reply.body, 5)
        return parsed.issues.isEmpty() && parsed.messages.isNotEmpty() &&
            parsed.messages.all { fromTarget(it) && it.payload.take(prefix.size) == prefix }
    }

    fun baseCommand(request: ElmRequest): LegacyKwpCommand? = when(request) {
        LegacyKwpCommand.BLOCK_B0,LegacyKwpCommand.BLOCK_B0_ONE_REPLY->LegacyKwpCommand.BLOCK_B0
        LegacyKwpCommand.BLOCK_B1,LegacyKwpCommand.BLOCK_B1_ONE_REPLY->LegacyKwpCommand.BLOCK_B1
        LegacyKwpCommand.BLOCK_B2 -> LegacyKwpCommand.BLOCK_B2
        else->null
    }
    fun parse(reply: ElmReply): KwpBlock {
        val id = when (baseCommand(reply.command)) {
            LegacyKwpCommand.BLOCK_B0 -> 0xB0
            LegacyKwpCommand.BLOCK_B1 -> 0xB1
            LegacyKwpCommand.BLOCK_B2 -> 0xB2
            else -> return KwpBlock(reply, emptyList(), "UNVERIFIED_RESPONSE", listOf("Неизвестный запрос блока"))
        }
        val p=if(reply.status==ReplyStatus.OK)ObdParser.parse(reply.body,5)else ParseResult(emptyList(),listOf(reply.status.name))
        val valid=p.issues.isEmpty() && p.messages.isNotEmpty() && p.messages.all {
            fromTarget(it) && it.payload.size>2 && it.payload.take(2)==listOf(0x61,id)
        } && p.messages.map{it.payload}.distinct().size==1
        return KwpBlock(reply,p.messages,if(valid)"RAW_RECEIVED"else if(p.messages.any{it.payload.firstOrNull()==0x7F})"NEGATIVE_RESPONSE"else if(reply.status!=ReplyStatus.OK)reply.status.name else"UNVERIFIED_RESPONSE",p.issues)
    }
    internal fun fromTarget(m: ObdMessage): Boolean {
        if(m.ecu!="10" || !m.payloadBoundaryKnown || !m.rawHex.drop(2).startsWith("F110"))return false
        val bytes=runCatching{m.rawHex.chunked(2).map{it.toInt(16)}}.getOrNull() ?: return false
        if (bytes.size < 5 || bytes[0] and 0xC0 != 0x80) return false
        val compactLength = bytes[0] and 0x3F
        val headerLength = if (compactLength == 0) 4 else 3
        val claimedLength = if (headerLength == 4) bytes[3] else compactLength
        return claimedLength == m.payload.size && bytes.size == headerLength + claimedLength + 1 &&
            bytes.dropLast(1).sum() and 255 == bytes.last() && bytes.drop(headerLength).dropLast(1) == m.payload
    }
}
