package dev.rexton.core

import kotlinx.coroutines.delay

/** Only this core module can construct dynamic commands; their service is always read-only 01. */
class Mode01InventoryRequest internal constructor(val pid: Int) : ElmRequest {
    init { require(pid in 0..255) }
    override val wire = "01%02X".format(pid)
    override val timeoutMs = if (pid == 0) 20000L else 3500L
}

data class SupportedRange(val ecu: String?, val base: Int, val supported: Set<Int>)

class PidInventoryPlan {
    private val observed = linkedMapOf<Pair<String?, Int>, SupportedRange>()
    private val invalidContinuations = mutableSetOf<String?>()
    private val conflictingMaps = mutableSetOf<Pair<String?, Int>>()
    val ranges: List<SupportedRange> get() = observed.values.toList()
    fun bitmapRequest(base: Int): ElmRequest {
        require(PidBitmap.isBitmap(base))
        require(base == 0 || observed.values.any { it.base == base - 32 && base in it.supported }) { "Следующий диапазон не объявлен ECU" }
        return Mode01InventoryRequest(base)
    }
    fun observe(message: ObdMessage, base: Int): Boolean {
        if (!message.payloadBoundaryKnown) return false
        val supported = PidBitmap.decode(message.payload, base) ?: return false
        if (base != 0 && observed[message.ecu to (base - 32)]?.supported?.contains(base) != true) return false
        val key = message.ecu to base
        if (key in conflictingMaps) return false
        val previous = observed[key]
        if (previous != null && previous.supported != supported) {
            conflictingMaps += key
            observed.keys.removeAll { it.first == message.ecu && it.second >= base }
            return false
        }
        observed[key] = SupportedRange(message.ecu, base, supported)
        if (base == 0xE0 && message.payload.last() and 1 != 0) invalidContinuations += message.ecu
        return true
    }
    fun nextBitmapAfter(base: Int): Boolean = base < 0xE0 && observed.values.any { it.base == base && base + 32 in it.supported }
    fun advertisedEcus(pid: Int): Set<String?> = observed.values.filter { pid in it.supported }.map { it.ecu }.toSet()
    fun advertisedPids(): List<Int> = observed.values.flatMap { it.supported }.distinct().filterNot(PidBitmap::isBitmap).sorted()
    fun pidRequest(pid: Int): ElmRequest {
        require(pid in 1..255 && !PidBitmap.isBitmap(pid))
        require(advertisedEcus(pid).isNotEmpty()) { "PID не объявлен ни одним ECU" }
        return Mode01InventoryRequest(pid)
    }
    fun discoveryComplete(): Boolean = observed.isNotEmpty() && invalidContinuations.isEmpty() && conflictingMaps.isEmpty() && observed.values.all {
        val next = it.base + 32
        next !in it.supported || observed.containsKey(it.ecu to next)
    }
}

enum class InventoryStatus {
    DECODED, RAW_UNDECODED, EMPTY_DATA, SHORT_DATA, UNVERIFIED_BOUNDARY,
    NOT_ADVERTISED_RESPONSE, AMBIGUOUS, NO_DATA, STOPPED, VEHICLE_UNREACHABLE, ADAPTER_ERROR, NEGATIVE_RESPONSE, NO_RESPONSE
}
data class InventorySample(
    val ecu: String?, val pid: Int, val advertised: Boolean, val status: InventoryStatus,
    val commandId: Long, val messages: List<ObdMessage>, val value: Double?, val unit: String?, val issues: List<String>
)
enum class InventoryStop { COMPLETE, USER_STOP, TIME_BUDGET, NO_BITMAP }
data class InventoryReport(
    val ranges: List<SupportedRange>, val samples: List<InventorySample>, val attemptedPids: Int,
    val advertisedPids: Int, val supportDiscoveryComplete: Boolean, val stop: InventoryStop
)
sealed interface InventoryEvent {
    data class Progress(val phase: String, val completed: Int, val total: Int, val pid: Int?) : InventoryEvent
    data class Bitmap(val reply: ElmReply, val parsed: ParseResult, val ranges: List<SupportedRange>) : InventoryEvent
    data class Sample(val value: InventorySample) : InventoryEvent
}

/** Functional Mode 01 requests: each union PID once, each reply retains its ECU and advertised flag. */
class PidInventoryScanner(
    private val query: suspend (ElmRequest) -> ElmReply,
    private val protocol: () -> Int?,
    private val event: (InventoryEvent) -> Unit = {},
    private val pauseMs: Long = 200,
    private val budgetMs: Long? = null,
    private val nanoTime: () -> Long = System::nanoTime
) {
    suspend fun scan(stopRequested: () -> Boolean = { false }): InventoryReport {
        val plan = PidInventoryPlan()
        val samples = mutableListOf<InventorySample>()
        var attempted = 0
        val started = nanoTime()
        fun stopReason(): InventoryStop? = when {
            stopRequested() -> InventoryStop.USER_STOP
            budgetMs != null && (nanoTime() - started) / 1000000 >= budgetMs -> InventoryStop.TIME_BUDGET
            else -> null
        }
        fun report(stop: InventoryStop) = InventoryReport(plan.ranges, samples.toList(), attempted, plan.advertisedPids().size, plan.discoveryComplete(), stop)
        for (base in 0..0xE0 step 32) {
            stopReason()?.let { return report(it) }
            if (base != 0 && !plan.nextBitmapAfter(base - 32)) break
            event(InventoryEvent.Progress("Карты поддержки", base / 32, 8, base))
            val reply = query(plan.bitmapRequest(base))
            val parsed = if (reply.status == ReplyStatus.OK) ObdParser.parse(reply.body, protocol()) else ParseResult(emptyList(), listOf(reply.status.name))
            parsed.messages.forEach { plan.observe(it, base) }
            event(InventoryEvent.Bitmap(reply, parsed, plan.ranges))
            delay(pauseMs)
        }
        stopReason()?.let { return report(it) }
        if (plan.ranges.isEmpty()) return report(InventoryStop.NO_BITMAP)
        val pids = plan.advertisedPids()
        for (pid in pids) {
            stopReason()?.let { return report(it) }
            event(InventoryEvent.Progress("Чтение PID", attempted, pids.size, pid))
            val reply = query(plan.pidRequest(pid))
            val parsed = if (reply.status == ReplyStatus.OK) ObdParser.parse(reply.body, protocol()) else ParseResult(emptyList(), listOf(reply.status.name))
            val relevant = parsed.messages.filter { it.payload.take(2) == listOf(0x41, pid) || it.payload.take(2) == listOf(0x7F, 0x01) }
            val expectedEcus = plan.advertisedEcus(pid)
            for (ecu in expectedEcus + relevant.map { it.ecu }) {
                val messages = relevant.filter { it.ecu == ecu }
                val positives = messages.filter { it.payload.take(2) == listOf(0x41, pid) }
                val negatives = messages.filter { it.payload.firstOrNull() == 0x7F }
                val advertised = ecu in expectedEcus
                val definition = StandardPids.dashboard.find { it.pid == pid }
                val data = positives.firstOrNull()?.payload?.drop(2)
                val ambiguous = positives.map { it.payload }.distinct().size > 1 || positives.isNotEmpty() && negatives.isNotEmpty()
                val status = when {
                    !advertised -> InventoryStatus.NOT_ADVERTISED_RESPONSE
                    reply.status == ReplyStatus.NO_DATA -> InventoryStatus.NO_DATA
                    reply.status == ReplyStatus.STOPPED -> InventoryStatus.STOPPED
                    reply.status == ReplyStatus.VEHICLE_UNREACHABLE -> InventoryStatus.VEHICLE_UNREACHABLE
                    reply.status != ReplyStatus.OK -> InventoryStatus.ADAPTER_ERROR
                    ambiguous -> InventoryStatus.AMBIGUOUS
                    negatives.isNotEmpty() -> InventoryStatus.NEGATIVE_RESPONSE
                    positives.isEmpty() -> InventoryStatus.NO_RESPONSE
                    positives.any { !it.payloadBoundaryKnown } -> InventoryStatus.UNVERIFIED_BOUNDARY
                    data.isNullOrEmpty() -> InventoryStatus.EMPTY_DATA
                    definition != null && data.size < definition.bytes -> InventoryStatus.SHORT_DATA
                    definition != null -> InventoryStatus.DECODED
                    else -> InventoryStatus.RAW_UNDECODED
                }
                val value = if (status == InventoryStatus.DECODED) definition?.decode(data!!) else null
                val sample = InventorySample(ecu, pid, advertised, status, reply.commandId, messages, value, definition?.unit, parsed.issues)
                samples += sample; event(InventoryEvent.Sample(sample))
            }
            attempted++
            event(InventoryEvent.Progress("Чтение PID", attempted, pids.size, pid))
            delay(pauseMs)
        }
        return report(InventoryStop.COMPLETE)
    }
}
