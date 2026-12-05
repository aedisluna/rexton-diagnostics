package dev.rexton.core

import kotlinx.coroutines.delay

data class KwpLocalRead(val identifier: Int) : ElmRequest {
    init { require(identifier in 0x00..0xFF) }

    override val wire = "21%02X".format(identifier)
    override val timeoutMs = 7_000L
    override val retryable = false
    override val responsePendingService = 0x21
}

enum class KwpLocalRange(val label: String, val identifiers: List<Int>) {
    PRIORITY("B3–BF", (0xB3..0xBF).toList()),
    FULL("00–FF", (0xB3..0xBF).toList() + (0x00..0xB2) + (0xC0..0xFF))
}

enum class KwpLocalStatus {
    SUPPORTED, NEGATIVE_RESPONSE, NO_DATA, ADAPTER_TIMEOUT, VEHICLE_UNREACHABLE, ADAPTER_ERROR, UNVERIFIED_RESPONSE
}

enum class KwpLocalEnd { RUNNING, COMPLETED, STOPPED, ECU_UNREACHABLE, ADAPTER_TIMEOUT, ADAPTER_ERROR, CONNECTION_LOST }

data class KwpLocalExchange(
    val request: KwpLocalRead,
    val reply: ElmReply,
    val status: KwpLocalStatus,
    val frames: List<ObdMessage>,
    val negativeCodes: List<Int>,
    val latencyMs: Double,
    val issues: List<String>
)

object KwpLocalDiscovery {
    suspend fun scan(
        range: KwpLocalRange,
        allowed: () -> Boolean,
        query: suspend (KwpLocalRead) -> ElmReply,
        save: (KwpLocalExchange, livenessCheck: Boolean) -> Unit
    ): KwpLocalEnd {
        suspend fun exchange(identifier: Int, livenessCheck: Boolean): KwpLocalExchange {
            val request = KwpLocalRead(identifier)
            val started = System.nanoTime()
            val reply = query(request)
            val elapsedMs = (System.nanoTime() - (reply.timing?.sentNanos ?: started)) / 1_000_000.0
            return interpret(request, reply, elapsedMs).also { save(it, livenessCheck) }
        }

        for (identifier in range.identifiers) {
            delay(20)
            if (!allowed()) return KwpLocalEnd.STOPPED
            val result = exchange(identifier, false)
            when (result.status) {
                KwpLocalStatus.SUPPORTED, KwpLocalStatus.NEGATIVE_RESPONSE -> Unit
                KwpLocalStatus.ADAPTER_TIMEOUT -> return KwpLocalEnd.ADAPTER_TIMEOUT
                KwpLocalStatus.ADAPTER_ERROR -> return KwpLocalEnd.ADAPTER_ERROR
                KwpLocalStatus.VEHICLE_UNREACHABLE -> return KwpLocalEnd.ECU_UNREACHABLE
                KwpLocalStatus.NO_DATA, KwpLocalStatus.UNVERIFIED_RESPONSE -> {
                    delay(20)
                    if (!allowed()) return KwpLocalEnd.STOPPED
                    // A silent identifier can be unsupported. Check the known block without changing the session.
                    val check = exchange(0xB0, true)
                    when (check.status) {
                        KwpLocalStatus.SUPPORTED -> Unit
                        KwpLocalStatus.ADAPTER_TIMEOUT -> return KwpLocalEnd.ADAPTER_TIMEOUT
                        KwpLocalStatus.ADAPTER_ERROR -> return KwpLocalEnd.ADAPTER_ERROR
                        else -> return KwpLocalEnd.ECU_UNREACHABLE
                    }
                }
            }
        }
        return KwpLocalEnd.COMPLETED
    }

    internal fun interpret(request: KwpLocalRead, reply: ElmReply, elapsedMs: Double): KwpLocalExchange {
        val parsed = ObdParser.parse(reply.body, 5)
        val valid = parsed.messages.filter(KwpResponses::fromTarget)
        val negatives = valid.mapNotNull { frame ->
            frame.payload.takeIf { it.size == 3 && it.take(2) == listOf(0x7F, 0x21) }?.last()
        }.distinct()
        val terminal = valid.map { it.payload }.filterNot { it == listOf(0x7F, 0x21, 0x78) }
        val issues = parsed.issues + buildList {
            if (reply.command != request) add("Ответ относится к другой команде")
            if (valid.size != parsed.messages.size) add("Адрес ECU 10 или контрольная сумма не подтверждены")
        }
        val status = when {
            reply.status == ReplyStatus.TIMEOUT -> KwpLocalStatus.ADAPTER_TIMEOUT
            reply.status == ReplyStatus.NO_DATA -> KwpLocalStatus.NO_DATA
            reply.status == ReplyStatus.VEHICLE_UNREACHABLE -> KwpLocalStatus.VEHICLE_UNREACHABLE
            reply.status in listOf(ReplyStatus.ADAPTER_ERROR, ReplyStatus.STOPPED) -> KwpLocalStatus.ADAPTER_ERROR
            issues.isNotEmpty() || terminal.isEmpty() -> KwpLocalStatus.UNVERIFIED_RESPONSE
            terminal.all { it.take(2) == listOf(0x61, request.identifier) } -> KwpLocalStatus.SUPPORTED
            terminal.all { it.size == 3 && it.take(2) == listOf(0x7F, 0x21) } -> KwpLocalStatus.NEGATIVE_RESPONSE
            else -> KwpLocalStatus.UNVERIFIED_RESPONSE
        }
        val latency = if (status == KwpLocalStatus.ADAPTER_TIMEOUT) elapsedMs else reply.timing?.durationMs ?: elapsedMs
        return KwpLocalExchange(request, reply, status, parsed.messages, negatives, latency, issues)
    }
}
