package dev.rexton.app

import dev.rexton.core.*
import org.json.JSONObject
import java.time.Instant
import kotlin.math.abs

internal data class OilObservations(
    val source: String, val spans: List<EngineSpan>, val warnings: Set<String>,
    val complete: Boolean, val version: Int = OIL_CALCULATION_VERSION
)

private data class RpmPoint(val command: Long, val utc: Long, val mono: Long?, val runningRpm: Boolean,
                            val detected: EngineStateCandidate?)

/** The journal writes the detector transition after the readings for the same B1 response.
 * Hold just one RPM until that transition, the next response, or the end of the poll. */
internal class OilAccumulator(private val maxGapNs: Long = 3 * SECOND_NS) {
    companion object {
        val types = setOf("session_start", "session_end", "kwp_poll_start", "kwp_poll_end",
            "kwp_probe_start", "timeline_marker", "kwp_block", "kwp_reading",
            "kwp_engine_state_transition", "incomplete_record")
        private val breaks = setOf("connection_lost", "reconnect_attempt", "ecu_no_data",
            "ecu_recovery_attempt", "reconnect_success", "ecu_recovery_success")
        private val b1 = setOf("21B1", "21B11")
        fun relevant(row: JSONObject): Boolean = when (val type = row.optString("type")) {
            "kwp_reading" -> row.optString("metric_id") == "rpm"
            "kwp_block" -> row.optString("command") in b1
            "timeline_marker" -> row.optString("marker_kind") in breaks
            else -> type in types
        }
    }

    private val spans = mutableListOf<EngineSpan>()
    private val warnings = linkedSetOf<String>()
    private var session = ""
    private var vehicle = false
    private var epoch = -1L
    private var polling = false
    private var block: JSONObject? = null
    private var pending: RpmPoint? = null
    private var last: RpmPoint? = null
    private var phase: EngineStateCandidate? = null
    private var transition: Pair<Long, EngineStateCandidate>? = null
    private var previous: RpmPoint? = null
    private var segment = false
    private var logicalEnd = 0L
    private var clockShifted = false
    private var damaged = false
    var sawVehicle = false
        private set
    var sawRpm = false
        private set
    var revision = 0L
        private set

    fun snapshot(source: String, complete: Boolean = false) =
        OilObservations(source, unionEngineSpans(spans), warnings.toSet(), complete && !damaged)

    private fun warn(message: String) {
        if (warnings.add(message)) revision++
    }

    fun completed(id: String?, owner: Long, command: Long, state: EngineStateCandidate) {
        if (id == session && owner == epoch && pending?.command == command) flush(state)
    }

    fun endPoll() {
        flush()
        polling = false
        reset()
    }

    private fun reset() {
        phase = null
        previous = null
        last = null
        segment = false
        block = null
        transition = null
    }

    fun accept(row: JSONObject) {
        if (!relevant(row)) return
        val type = row.optString("type")
        val id = row.optString("session_id")
        val owner = row.optLong("connection_epoch", epoch)
        if (type == "session_start") {
            endPoll()
            session = id
            vehicle = id.isNotBlank() && row.optString("data_source") == "vehicle" &&
                row.optString("engine_code", "D27DT") == "D27DT"
            sawVehicle = sawVehicle || vehicle
            epoch = owner
            return
        }
        if (type == "session_end" || type == "kwp_poll_end" || type == "kwp_probe_start") {
            endPoll()
            if (type == "session_end") vehicle = false
            return
        }
        if (type == "incomplete_record") {
            flush()
            reset()
            damaged = true
            warn("Неполная строка журнала")
            return
        }
        if (id != session || row.optString("data_source", "vehicle") != "vehicle" ||
            row.optString("engine_code", "D27DT") != "D27DT") {
            endPoll()
            return
        }
        if (type == "kwp_poll_start") {
            endPoll()
            epoch = owner
            polling = vehicle && epoch >= 0
            return
        }
        if (!polling) return
        if (type == "timeline_marker" || owner != epoch) {
            flush()
            reset()
            epoch = owner
            if (type == "timeline_marker") return
        }
        if (owner < 0) return
        val cmd = row.optLong("command_id", -1)
        when (type) {
            "kwp_block" -> {
                if (row.optString("status") != "RAW_RECEIVED") {
                    flush()
                    reset()
                } else block = row
            }
            "kwp_engine_state_transition" -> {
                val state = EngineStateCandidate.entries.firstOrNull { it.name == row.optString("phase") }
                    ?: EngineStateCandidate.UNKNOWN
                if (cmd < 0 || cmd == last?.command) return
                if (pending?.command == cmd) flush(state)
                else transition = cmd to state
            }
            "kwp_reading" -> {
                sawRpm = true
                val frame = block?.takeIf { it.optLong("command_id", -1) == cmd }
                val point = point(row, frame, cmd)
                if (point != null && (point == pending || point == last)) return
                flush()
                if (point == null) {
                    previous = null
                    segment = false
                    return
                }
                pending = point
                transition?.takeIf { it.first == cmd }?.let { flush(it.second) }
                transition = null
            }
        }
    }

    private fun point(row: JSONObject, frame: JSONObject?, cmd: Long): RpmPoint? {
        if (cmd < 0 || row.optString("command") !in b1 || row.optString("status") != "CANDIDATE_VALUE" ||
            row.optString("ecu", "10") != "10" || row.optString("measurement_source", "OEM_KWP") != "OEM_KWP") return null
        if (row.optString("frame_ref") == "kwp_block" && frame == null) {
            warn("Отсутствует исходный кадр B1")
            return null
        }
        val rpm = row.optDouble("value", Double.NaN)
        if (!rpm.isFinite() || rpm < 0 || rpm > 254 * 32 || rpm % 32 != 0.0) return null
        fun field(key: String): String? = when {
            !row.isNull(key) -> row.getStringOrNumber(key)
            frame != null && !frame.isNull(key) -> frame.getStringOrNumber(key)
            else -> null
        }
        val monoText = field("response_received_monotonic_ns")
        val mono = monoText?.toLongOrNull()
        if (monoText != null && (mono == null || mono < 0)) {
            warn("Повреждена монотонная метка ответа B1")
            return null
        }
        val utc = runCatching { Instant.parse(requireNotNull(field("response_received_at"))).epochNanos() }
            .getOrNull()
        if (utc == null) {
            warn("Нет даты ответа B1")
            return null
        }
        val hex = field("obd_payload_hex")
        val detected = if (hex != null) {
            if (hex.length != 94 || !hex.startsWith("61B1", true) ||
                hex.substring(10, 12).toIntOrNull(16)?.times(32)?.toDouble() != rpm) {
                warn("Обороты не подтверждены кадром B1")
                return null
            }
            EngineStateCandidate.from(hex.substring(70, 72).toIntOrNull(16))
        } else null
        return RpmPoint(cmd, utc, mono, rpm > 0, detected)
    }

    private fun JSONObject.getStringOrNumber(key: String) = get(key).toString()

    private fun flush(change: EngineStateCandidate? = null) {
        val next = pending ?: return
        pending = null
        last = next
        if (change != null) phase = change
        val state = phase ?: next.detected
        if (state == null) warn("Нет состояния двигателя и данных B1 для его определения")
        val prev = previous
        if (state != EngineStateCandidate.RUNNING || !next.runningRpm) {
            previous = null
            segment = false
            return
        }
        previous = next
        if (prev == null) return
        val wall = next.utc - prev.utc
        val delta = when {
            next.mono != null && prev.mono != null -> next.mono - prev.mono
            next.mono == null && prev.mono == null -> {
                warn("Часть времени рассчитана по UTC с пониженной точностью")
                wall
            }
            else -> { segment = false; return }
        }
        if (delta !in 1..maxGapNs) {
            if (delta <= 0) warn("Нарушен порядок времени ответов")
            segment = false
            return
        }
        val start = if (segment) logicalEnd else prev.utc
        val jump = wall <= 0 || abs(wall - delta) > SECOND_NS || next.utc <= start
        if (jump) warn("Часы телефона менялись. Привязка к дате приблизительная")
        clockShifted = jump || (segment && clockShifted)
        logicalEnd = if (clockShifted) start + delta else next.utc
        if (segment) {
            val old = spans.last()
            spans[spans.lastIndex] = EngineSpan(old.start, logicalEnd, old.nanos + delta)
        } else spans += EngineSpan(start, logicalEnd, delta)
        segment = true
        revision++
    }
}
