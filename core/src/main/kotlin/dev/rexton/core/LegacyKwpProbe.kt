package dev.rexton.core

import kotlinx.coroutines.delay

// Source: Car Scanner 2.2.42 profile 601; applicability to the user's ECU is unverified.
// 1081 selects a diagnostic session; 3E is tester-present. No ECU write, clear,
// security-access, reset, coding, actuator or arbitrary identifier commands exist here.
enum class LegacyKwpCommand(override val wire: String, override val timeoutMs: Long = 7000) : ElmRequest {
    PROTOCOL("ATSP5"), LONG_MESSAGES("ATAL"), HEADER("ATSH8110F1"),
    RESPONSE_TIME("ATST32"), NO_AUTO_WAKEUP("ATSW00"), BAUD("ATIB10"),
    FAST_INIT("ATFI"), SESSION("1081"), TESTER_PRESENT("3E"),
    BLOCK_B0("21B0"), BLOCK_B1("21B1")
}

data class KwpBlock(val reply: ElmReply, val messages: List<ObdMessage>, val status: String, val issues: List<String>)
data class KwpProbeReport(val ecuResponded: Boolean, val detail: String, val blocks: List<KwpBlock>)

class LegacyKwpProbe(private val query: suspend (ElmRequest) -> ElmReply, private val onBlock: (KwpBlock) -> Unit = {}) {
    suspend fun run(stop: () -> Boolean = { false }): KwpProbeReport {
        val blocks = mutableListOf<KwpBlock>()
        fun finish(text: String) = KwpProbeReport(blocks.any { it.status == "RAW_RECEIVED" }, text, blocks.toList())
        for (cmd in listOf(Command.RESET, Command.ECHO_OFF, Command.LINEFEED_OFF, Command.HEADERS_ON, Command.SPACES_OFF,
            LegacyKwpCommand.PROTOCOL, LegacyKwpCommand.LONG_MESSAGES, LegacyKwpCommand.HEADER,
            LegacyKwpCommand.RESPONSE_TIME, LegacyKwpCommand.NO_AUTO_WAKEUP, LegacyKwpCommand.BAUD, LegacyKwpCommand.FAST_INIT)) {
            if (stop()) return finish("Остановлено после ответа; для новой попытки повторите K-line-пробник")
            delay(20)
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
            val r = query(cmd)
            val p = ObdParser.parse(r.body, 5)
            if (r.status != ReplyStatus.OK || p.issues.isNotEmpty() || p.messages.isEmpty() || p.messages.any { !fromTarget(it) || it.payload.take(marker.size) != marker }) {
                return finish("K-line: нет подтверждения ${cmd.wire}; ${r.body}. Данные ECU не получены")
            }
        }
        for (cmd in listOf(LegacyKwpCommand.BLOCK_B0, LegacyKwpCommand.BLOCK_B1)) {
            if (stop()) return finish("Остановлено после текущего ответа; сохранён частичный результат")
            delay(20)
            val r = query(cmd)
            val p = if (r.status == ReplyStatus.OK) ObdParser.parse(r.body,5) else ParseResult(emptyList(),listOf(r.status.name))
            val id = cmd.wire.drop(2).toInt(16)
            val valid = p.issues.isEmpty() && p.messages.isNotEmpty() && p.messages.all {
                fromTarget(it) && it.payload.size > 2 && it.payload.take(2) == listOf(0x61,id)
            } && p.messages.map { it.payload }.distinct().size == 1
            val block = KwpBlock(r,p.messages,if(valid) "RAW_RECEIVED" else if(p.messages.any { it.payload.firstOrNull()==0x7F }) "NEGATIVE_RESPONSE" else if(r.status!=ReplyStatus.OK) r.status.name else "UNVERIFIED_RESPONSE",p.issues)
            blocks += block; onBlock(block)
            if(cmd==LegacyKwpCommand.BLOCK_B0 && !valid) return finish("K-line: не получен проверенный ответ 61B0 от ECU 10. Сырые данные сохранены")
        }
        return finish(if(blocks.all { it.status=="RAW_RECEIVED" }) "ECU 10 ответил на два K-line-чтения. Формулы и вариант ECU ещё не подтверждены" else "ECU 10 ответил на 21B0; остальные блоки получены частично. Смотрите статусы и raw")
    }
    private fun fromTarget(m: ObdMessage): Boolean {
        if(m.ecu!="10" || !m.payloadBoundaryKnown || !m.rawHex.drop(2).startsWith("F110")) return false
        val bytes=m.rawHex.chunked(2).map { it.toInt(16) }
        val headerLength=if(bytes[0] and 0x3F==0)4 else 3
        // This explicit ATH1 profile requires the full checksum observed in the vehicle trace.
        return bytes.size==headerLength+m.payload.size+1 && bytes.dropLast(1).sum() and 255==bytes.last()
    }
}
