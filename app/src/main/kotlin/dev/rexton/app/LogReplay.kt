package dev.rexton.app

import dev.rexton.core.*
import org.json.JSONObject

private val kwpCommands = LegacyKwpCommand.entries.associateBy { it.wire }
private val standardMetrics = StandardPids.dashboard.associateBy { it.pid }
private val sessionBoundaries = setOf("connection_lost", "ecu_no_data", "reconnect_attempt", "ecu_recovery_attempt")
private val replayMarkers = setOf("timeline_marker", "kwp_engine_state_transition", "cold_start_phase",
    "dtc_clear_result", "dtc_watch_result", "kwp_local_discovery_end")
internal val replayEventTypes = replayMarkers + sessionBoundaries +
    setOf("session_start", "kwp_poll_start", "kwp_probe_start", "kwp_poll_end", "kwp_block", "reading", "dtc_result", LOCAL_DISCOVERY_RESULT)

internal data class ReplayLogEvent(
    val type: String,
    val timestamp: String,
    val epoch: String?,
    val command: String,
    val commandId: Long,
    val status: String,
    val recordedStatus: String,
    val body: String,
    val payload: String,
    val ecu: String?,
    val pid: Int?,
    val label: String
) {
    fun reply(request: ElmRequest, positionMs: Long): ElmReply {
        val adapterStatus = ReplyStatus.entries.firstOrNull { it.name == status } ?: ReplyStatus.OK
        return ElmReply(request, body, adapterStatus, 1, commandId,
            ExchangeTime(timestamp, positionMs * 1_000_000L, timestamp, positionMs * 1_000_000L))
    }

    fun block(positionMs: Long): KwpBlock? {
        val request = kwpCommands[command]?.takeIf { KwpResponses.baseCommand(it) != null } ?: return null
        return KwpResponses.parse(reply(request, positionMs))
    }

    fun troubleCodes(positionMs: Long): KwpDtcRead? = if (command == KwpDtcCommand.READ.wire)
        KwpDtcParser.read(reply(KwpDtcCommand.READ, positionMs)) else null

    fun discovery(positionMs: Long): KwpLocalExchange? {
        val id = command.takeLast(2).toIntOrNull(16) ?: return null
        val request = when {
            command.length == 4 && command.startsWith("21") -> KwpLocalRead(id)
            command.length == 4 && command.startsWith("1A") ->
                KwpIdentificationOption.entries.firstOrNull { it.identifier == id }?.let(::KwpIdentificationRead)
            else -> null
        } ?: return null
        return KwpLocalDiscovery.interpret(request, reply(request, positionMs), 0.0)
    }

    fun standard(): Reading? {
        val metric = standardMetrics[pid] ?: return null
        val bytes = payload.chunked(2).mapNotNull { it.toIntOrNull(16) }
        val value = bytes.takeIf { payload.length == it.size * 2 && it.size == metric.bytes + 2 &&
            it.take(2) == listOf(0x41, metric.pid) }?.let { metric.decode(it.drop(2)) }
        return Reading(ecu, metric.pid, metric.title, value, metric.unit, status, timestamp)
    }
}

internal data class LogReplayPoint(
    val positionMs: Long,
    val event: ReplayLogEvent,
    val kwp: Map<LegacyKwpCommand, ReplayLogEvent>,
    val standard: Map<Pair<String?, Int>, ReplayLogEvent>,
    val dtc: ReplayLogEvent?,
    val milRise: Boolean
)

internal data class LogReplayTrack(
    val name: String,
    val points: List<LogReplayPoint>,
    val captureSource: String,
    val hadClockAdjustments: Boolean,
    val fuel: FuelTotals = FuelTotals()
) {
    val durationMs: Long get() = points.last().positionMs
    val milRises = points.indices.filter { points[it].milRise }

    fun indexAt(positionMs: Long): Int {
        var low = 0
        var high = points.size
        while (low < high) {
            val middle = (low + high) / 2
            if (points[middle].positionMs <= positionMs) low = middle + 1 else high = middle
        }
        return (low - 1).coerceAtLeast(0)
    }
}

internal class LogReplayBuilder(private val name: String) {
    private val points = mutableListOf<LogReplayPoint>()
    private var positionMs = 0L
    private var epoch: String? = null
    private var seenStart = false
    private var sessionId: String? = null
    private var source = ""
    private var clockAdjusted = false
    private var lastTime: Long? = null
    private var lastMonotonicMs: Long? = null
    private var kwp = emptyMap<LegacyKwpCommand, ReplayLogEvent>()
    private var standard = emptyMap<Pair<String?, Int>, ReplayLogEvent>()
    private var dtc: ReplayLogEvent? = null
    private val mil = KwpMilTrigger()

    private val summary = SessionSummaryBuilder()

    fun accept(row: JSONObject) {
        if (row.optString("type") in SessionSummaryBuilder.types) summary.accept(row)
        val type = row.optString("type")
        val id = row.text("session_id")
        if (type == "session_start") {
            require(!seenStart) { "В одном журнале найдено несколько сессий. Откройте отдельные записи из ZIP." }
            seenStart = true
            source = row.optString("data_source")
        }
        require(sessionId == null || id == null || id == sessionId) { "Журнал содержит записи разных сессий" }
        if (sessionId == null) sessionId = id

        val command = row.text("command").orEmpty()
        val block = kwpCommands[command]?.let(KwpResponses::baseCommand).takeIf { type == "kwp_block" }
        val pid = row.text("pid")?.toIntOrNull(16)?.takeIf { it in standardMetrics && type == "reading" }
        val troubleCodes = type == "dtc_result" && command == KwpDtcCommand.READ.wire
        val discovery = type == LOCAL_DISCOVERY_RESULT && row.optString("scan_role") in listOf("DISCOVERY", "IDENTIFICATION")
        val boundary = row.optString("marker_kind") in sessionBoundaries || type in sessionBoundaries
        if (type == "kwp_poll_end") mil.reset()
        if (block == null && pid == null && !troubleCodes && !discovery && !boundary && type !in replayMarkers) return
        val (timestamp, timeMs) = listOfNotNull(row.text("response_received_at"), row.text("timestamp"))
            .firstNotNullOfOrNull { text -> historyTime(text)?.let { text to it } } ?: return
        val newEpoch = row.text("connection_epoch") ?: epoch
        val monotonicMs = row.text("response_received_monotonic_ns")?.toLongOrNull()?.div(1_000_000)
        val wallGap = lastTime?.let { timeMs - it } ?: 0L
        val monotonicGap = lastMonotonicMs?.let { last ->
            monotonicMs?.let { (it - last).takeIf { gap -> gap >= 0 && newEpoch == epoch } }
        }
        val step = if (wallGap < 0 || monotonicGap != null && kotlin.math.abs(wallGap - monotonicGap) > 500) {
            clockAdjusted = true
            monotonicGap ?: wallGap.coerceAtLeast(0)
        } else wallGap
        positionMs = Math.addExact(positionMs, step.coerceAtLeast(0))
        lastTime = timeMs
        lastMonotonicMs = monotonicMs
        if (newEpoch != epoch || boundary) {
            kwp = emptyMap()
            standard = emptyMap()
            dtc = null
            mil.reset()
        }
        epoch = newEpoch

        val event = ReplayLogEvent(type, timestamp, epoch, command,
            row.text("command_id")?.toLongOrNull() ?: -1L - points.size,
            row.text("adapter_status") ?: row.text("status").takeIf { status ->
                status in setOf("TIMEOUT", "NO_DATA", "STOPPED", "VEHICLE_UNREACHABLE", "ADAPTER_ERROR")
            }.orEmpty(),
            row.text("status").orEmpty(),
            row.text("raw_text") ?: row.text("raw_hex").orEmpty(),
            row.text("obd_payload_hex").orEmpty(), row.text("ecu"), pid,
            when (type) {
                "timeline_marker" -> TimelineEvents.title(row.optString("marker_kind"))
                "kwp_engine_state_transition" -> "Состояние ECU · " + row.optString("phase")
                "dtc_watch_result" -> "Чтение DTC · " + row.optString("trigger", "запись")
                "cold_start_phase" -> ColdStartPhase.entries.firstOrNull { it.name == row.optString("phase") }?.title().orEmpty()
                "dtc_clear_result" -> "Сохранённый результат сброса DTC"
                "kwp_local_discovery_end" -> "Завершение ECU Explorer"
                else -> row.optString("detail").take(200)
            }
        )
        var rise = false
        if (block != null) {
            kwp = kwp + (block to event)
            if (block == LegacyKwpCommand.BLOCK_B2) {
                rise = event.block(positionMs)?.let(mil::observe) != null
            }
        }
        if (pid != null) {
            val key = event.ecu to pid
            if (standard.size < 64 || key in standard) standard = standard + (key to event)
        }
        if (troubleCodes) dtc = event
        require(points.size < 150_000) { "В журнале больше 150 000 событий для воспроизведения" }
        points += LogReplayPoint(positionMs, event, kwp, standard, dtc, rise)
    }

    fun build(): LogReplayTrack {
        require(points.any { it.kwp.isNotEmpty() || it.standard.isNotEmpty() || it.dtc != null ||
            it.event.type == LOCAL_DISCOVERY_RESULT }) { "В журнале нет кадров или показаний для воспроизведения" }
        return LogReplayTrack(name, points.toList(), source, clockAdjusted, summary.result().fuel)
    }
}

private fun JSONObject.text(key: String) = if (isNull(key)) null else optString(key).takeIf(String::isNotBlank)
