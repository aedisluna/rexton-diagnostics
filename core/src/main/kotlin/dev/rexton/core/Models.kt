package dev.rexton.core

import kotlinx.coroutines.flow.Flow

interface ElmTransport {
    val incoming: Flow<ByteArray>
    val name: String
    suspend fun write(bytes: ByteArray)
    fun close()
}

sealed interface ElmRequest {
    val wire: String
    val timeoutMs: Long
    val retryable: Boolean get() = true
    val responsePendingService: Int? get() = null
}

enum class Command(override val wire: String, override val timeoutMs: Long = 3500) : ElmRequest {
    RESET("ATZ", 5000), ECHO_OFF("ATE0"), LINEFEED_OFF("ATL0"), SPACES_OFF("ATS0"),
    HEADERS_ON("ATH1"), AUTO_PROTOCOL("ATSP0"), IDENTITY("ATI"), DESCRIPTION("AT@1"),
    PROTOCOL("ATDP"), PROTOCOL_NUMBER("ATDPN"),
    SUPPORTED_00("0100", 20000), SUPPORTED_20("0120"), SUPPORTED_40("0140"),
    RPM("010C"), SPEED("010D"), COOLANT("0105"), INTAKE_PRESSURE("010B"),
    STORED_DTC("03", 7000), PENDING_DTC("07", 7000), PERMANENT_DTC("0A", 7000);
    companion object { fun fromWire(value: String): Command = entries.singleOrNull { it.wire == value } ?: error("Команда запрещена: $value") }
}

enum class ReplyStatus { OK, NO_DATA, STOPPED, VEHICLE_UNREACHABLE, ADAPTER_ERROR, NEGATIVE_RESPONSE, TIMEOUT }
data class ExchangeTime(val sentAt: String, val sentNanos: Long, val receivedAt: String?, val receivedNanos: Long?) {
    val durationMs: Double? get() = receivedNanos?.let { (it - sentNanos) / 1_000_000.0 }
}
data class ElmReply(val command: ElmRequest, val body: String, val status: ReplyStatus, val attempt: Int,
    val commandId: Long, val timing: ExchangeTime? = null)
data class WireEvent(val timestamp: String, val monotonicNanos: Long, val commandId: Long?, val direction: String, val bytes: ByteArray)
data class ObdMessage(val ecu: String?, val payload: List<Int>, val rawHex: String, val payloadBoundaryKnown: Boolean = true)
data class ParseResult(val messages: List<ObdMessage>, val issues: List<String>)
data class PidDefinition(val pid: Int, val title: String, val unit: String, val bytes: Int, val command: Command) {
    fun decode(data: List<Int>): Double? {
        if (data.size < bytes) return null
        return when (pid) { 0x0C -> (data[0] * 256 + data[1]) / 4.0; 0x0D -> data[0].toDouble(); 0x05 -> data[0] - 40.0; 0x0B -> data[0].toDouble(); else -> null }
    }
}
object StandardPids {
    val dashboard = listOf(
        PidDefinition(0x0C, "Обороты двигателя", "об/мин", 2, Command.RPM),
        PidDefinition(0x0D, "Скорость", "км/ч", 1, Command.SPEED),
        PidDefinition(0x05, "Температура ОЖ", "°C", 1, Command.COOLANT),
        PidDefinition(0x0B, "Абсолютное давление во впуске", "кПа", 1, Command.INTAKE_PRESSURE)
    )
}

data class Dtc(val code: String, val ecu: String?, val category: String, val statusByte: Int? = null)
data class DtcDecode(val codes: List<Dtc>, val valid: Boolean, val error: String? = null)
data class ManualDefinition(val code: String, val description: String, val manual: String, val edition: String, val page: String, val ecuProfile: String, val sourceUrl: String) {
    init { require(code.matches(Regex("[PCBU][0-3][0-9A-F]{3}"))); require(listOf(description, manual, edition, page, ecuProfile, sourceUrl).all { it.isNotBlank() }) }
}
interface EcuProfile { val id: String; val title: String; val commands: Set<Command> }
object StandardReadOnlyProfile : EcuProfile {
    override val id = "standard-obd-readonly"
    override val title = "Стандартный OBD-II / EOBD"
    override val commands = Command.entries.toSet()
}
fun ByteArray.hex(): String = joinToString("") { "%02X".format(it.toInt() and 255) }
