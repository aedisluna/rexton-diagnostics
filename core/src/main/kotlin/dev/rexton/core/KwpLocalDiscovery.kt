package dev.rexton.core

import kotlinx.coroutines.delay

sealed interface KwpExplorerRead : ElmRequest {
    val service: Int
    val identifier: Int
    override val wire: String get() = "%02X%02X".format(service, identifier)
    override val timeoutMs: Long get() = 7_000
    override val retryable: Boolean get() = false
    override val responsePendingService: Int get() = service
}

data class KwpLocalRead(override val identifier: Int) : KwpExplorerRead {
    init { require(identifier in 0x00..0xFF) }
    override val service: Int get() = 0x21
}

data class KwpIdentificationRead(val option: KwpIdentificationOption) : KwpExplorerRead {
    override val identifier: Int get() = option.identifier
    override val service: Int get() = 0x1A
}

/** Read-only options from the exact profile and its generic ECUXML include. */
enum class KwpIdentificationOption(val identifier: Int) {
    PROFILE_DATA_TABLE(0x80), PROFILE_SCALING_TABLE(0x81),
    INHERITED_VIN(0x90), INHERITED_ECU_NAME(0x91), INHERITED_CALIBRATION_ID(0x9A)
}

enum class KwpLocalRange(val label: String, val identifiers: List<Int>) {
    PRIORITY("B3–BF", (0xB3..0xBF).toList()),
    FULL("00–FF", (0xB3..0xBF).toList() + (0x00..0xB2) + (0xC0..0xFF))
}

class KwpExplorerPlan private constructor(val kind: String, val label: String, val requests: List<KwpExplorerRead>) {
    companion object {
        fun range(range: KwpLocalRange) = KwpExplorerPlan(range.name, range.label, range.identifiers.map(::KwpLocalRead))
        fun single(identifier: Int): KwpExplorerPlan {
            val request = KwpLocalRead(identifier)
            return KwpExplorerPlan("SINGLE", request.wire, listOf(request))
        }
        fun identification() = KwpExplorerPlan("IDENTIFICATION", "ECU Identification", KwpIdentificationOption.entries.map(::KwpIdentificationRead))
    }
}

enum class KwpLocalStatus {
    SUPPORTED, NEGATIVE_RESPONSE, NO_DATA, ADAPTER_TIMEOUT, VEHICLE_UNREACHABLE, ADAPTER_ERROR, UNVERIFIED_RESPONSE
}

enum class KwpLocalEnd {
    RUNNING, COMPLETED, STOPPED, ECU_UNREACHABLE, ADAPTER_TIMEOUT, ADAPTER_ERROR, CONNECTION_LOST,
    VEHICLE_MOVING, SPEED_UNVERIFIED
}

enum class KwpExplorerRole { DISCOVERY, IDENTIFICATION, LIVENESS, PARKED_CHECK, ENGINE_STATE }

data class KwpExplorerObservation(
    val speed: Int? = null,
    val speedCommandId: Long? = null,
    val speedAt: String? = null,
    val engineState: EngineStateCandidate = EngineStateCandidate.UNKNOWN,
    val engineCommandId: Long? = null,
    val engineAt: String? = null
)

data class KwpLocalExchange(
    val request: KwpExplorerRead,
    val reply: ElmReply,
    val status: KwpLocalStatus,
    val frames: List<ObdMessage>,
    val negativeCodes: List<Int>,
    val latencyMs: Double,
    val issues: List<String>
) {
    internal val data: List<Int>?
        get() = if (status == KwpLocalStatus.SUPPORTED)
            frames.filter { it.payload.take(2) == listOf(request.service + 0x40, request.identifier) }
                .map { it.payload.drop(2) }.distinct().singleOrNull() else null
}

object KwpLocalDiscovery {
    private const val OBSERVATION_NANOS = 1_500_000_000L

    suspend fun scan(
        plan: KwpExplorerPlan,
        allowed: () -> Boolean,
        query: suspend (KwpExplorerRead) -> ElmReply,
        save: (KwpLocalExchange, KwpExplorerRole, KwpExplorerObservation) -> Unit
    ): KwpLocalEnd {
        var observation = KwpExplorerObservation()
        var lastCheck: Long? = null

        suspend fun exchange(request: KwpExplorerRead, role: KwpExplorerRole): KwpLocalExchange {
            val started = System.nanoTime()
            val reply = query(request)
            val elapsedMs = (System.nanoTime() - (reply.timing?.sentNanos ?: started)) / 1_000_000.0
            val result = interpret(request, reply, elapsedMs)
            val receivedAt = reply.timing?.receivedAt
            when (role) {
                KwpExplorerRole.PARKED_CHECK, KwpExplorerRole.LIVENESS -> {
                    val speed = result.data?.takeIf { it.size == KwpResearchProfile.fingerprint.b0DataBytes }
                        ?.get(21)?.takeUnless { it == 0xFF }
                    observation = observation.copy(speed = speed, speedCommandId = reply.commandId, speedAt = receivedAt)
                }
                KwpExplorerRole.ENGINE_STATE -> {
                    val raw = result.data?.takeIf { it.size == KwpResearchProfile.fingerprint.b1DataBytes }?.get(33)
                    observation = observation.copy(engineState = EngineStateCandidate.from(raw),
                        engineCommandId = reply.commandId, engineAt = receivedAt)
                }
                else -> Unit
            }
            save(result, role, observation)
            return result
        }

        suspend fun checkParked(role: KwpExplorerRole): KwpLocalEnd? {
            delay(20)
            if (!allowed()) return KwpLocalEnd.STOPPED
            val check = exchange(KwpLocalRead(0xB0), role)
            return terminalFailure(check.status) ?: when {
                check.status != KwpLocalStatus.SUPPORTED -> KwpLocalEnd.ECU_UNREACHABLE
                observation.speed == null -> KwpLocalEnd.SPEED_UNVERIFIED
                observation.speed != 0 -> KwpLocalEnd.VEHICLE_MOVING
                else -> null
            }
        }

        for (request in plan.requests) {
            if (lastCheck?.let { System.nanoTime() - it >= OBSERVATION_NANOS } != false) {
                checkParked(KwpExplorerRole.PARKED_CHECK)?.let { return it }
                delay(20)
                if (!allowed()) return KwpLocalEnd.STOPPED
                val engine = exchange(KwpLocalRead(0xB1), KwpExplorerRole.ENGINE_STATE)
                terminalFailure(engine.status)?.let { return it }
                lastCheck = System.nanoTime()
            }
            delay(20)
            if (!allowed()) return KwpLocalEnd.STOPPED
            val role = if (request is KwpIdentificationRead) KwpExplorerRole.IDENTIFICATION else KwpExplorerRole.DISCOVERY
            val result = exchange(request, role)
            terminalFailure(result.status)?.let { return it }
            if (result.status in setOf(KwpLocalStatus.NO_DATA, KwpLocalStatus.UNVERIFIED_RESPONSE)) {
                checkParked(KwpExplorerRole.LIVENESS)?.let { return it }
            }
        }
        return KwpLocalEnd.COMPLETED
    }

    private fun terminalFailure(status: KwpLocalStatus): KwpLocalEnd? = when (status) {
        KwpLocalStatus.ADAPTER_TIMEOUT -> KwpLocalEnd.ADAPTER_TIMEOUT
        KwpLocalStatus.ADAPTER_ERROR -> KwpLocalEnd.ADAPTER_ERROR
        KwpLocalStatus.VEHICLE_UNREACHABLE -> KwpLocalEnd.ECU_UNREACHABLE
        else -> null
    }

    internal fun interpret(request: KwpExplorerRead, reply: ElmReply, elapsedMs: Double): KwpLocalExchange {
        val parsed = ObdParser.parse(reply.body, 5)
        val valid = parsed.messages.filter(KwpResponses::fromTarget)
        val negativePrefix = listOf(0x7F, request.service)
        val positivePrefix = listOf(request.service + 0x40, request.identifier)
        val negatives = valid.mapNotNull { frame ->
            frame.payload.takeIf { it.size == 3 && it.take(2) == negativePrefix }?.last()
        }.distinct()
        val terminal = valid.map { it.payload }.filterNot { it == negativePrefix + 0x78 }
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
            terminal.all { it.take(2) == positivePrefix } -> KwpLocalStatus.SUPPORTED
            terminal.all { it.size == 3 && it.take(2) == negativePrefix } -> KwpLocalStatus.NEGATIVE_RESPONSE
            else -> KwpLocalStatus.UNVERIFIED_RESPONSE
        }
        val latency = if (status == KwpLocalStatus.ADAPTER_TIMEOUT) elapsedMs else reply.timing?.durationMs ?: elapsedMs
        return KwpLocalExchange(request, reply, status, parsed.messages, negatives, latency, issues)
    }
}
