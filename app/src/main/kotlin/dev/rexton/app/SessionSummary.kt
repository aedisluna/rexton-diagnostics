package dev.rexton.app

import dev.rexton.core.*
import org.json.JSONObject

internal fun FuelTotals.exportEstimate(): JSONObject = JSONObject()
    .put("method", "d27dt_b1_estimate_v1").put("density_kg_l", 0.834)
    .put("litres", litres).put("running_ms", runningMs).put("litres_per_hour", hourly ?: JSONObject.NULL)
    .put("paired_litres", pairedLitres).put("paired_ms", pairedMs).put("distance_km", if (pairedMs > 0) km else JSONObject.NULL)
    .put("litres_per_100km", per100 ?: JSONObject.NULL).put("average_speed_kmh", averageSpeed ?: JSONObject.NULL)
    .put("stationary_litres", if (pairedMs > 0) stationaryLitres else JSONObject.NULL)
    .put("stationary_ms", if (pairedMs > 0) stationaryMs else JSONObject.NULL)

internal data class SessionSummary(
    val source: String = "",
    val replay: Boolean = false,
    val plots: Boolean = false,
    val rpm: Boolean = false,
    val fuel: FuelTotals = FuelTotals(),
    val rate: Double? = null,
    val rateAtMs: Long? = null,
    val unreadable: Boolean = false
) {
    val trip get() = source == "vehicle" && (plots || replay || rpm)
    val label get() = when {
        unreadable -> "Ошибка чтения"
        source == "synthetic" -> "Симулятор"
        source == "recording" -> "Тест воспроизведения"
        source != "vehicle" -> "Источник неизвестен"
        !trip -> "Подключение"
        else -> "Автомобиль"
    }
}

/** Same incremental reducer for the active file and for old JSONL/GZIP logs. */
internal class SessionSummaryBuilder {
    private var info = SessionSummary()
    private val tracker = FuelTracker()
    private var monotonic: Boolean? = null
    fun result() = info.copy(fuel = tracker.totals, rate = tracker.lastRate, rateAtMs = tracker.lastRateAt)

    fun accept(row: JSONObject, validated: KwpBlock? = null) {
        when (row.optString("type")) {
            "session_start" -> info = info.copy(source = row.optString("data_source"))
            "kwp_poll_end", "kwp_poll_start", "kwp_probe_start", "session_end", "incomplete_record" -> tracker.interrupt()
            "timeline_marker" -> if (row.optString("marker_kind") in breaks) tracker.interrupt()
            "dtc_result" -> if (row.optString("command") == KwpDtcCommand.READ.wire) info = info.copy(replay = true)
            LOCAL_DISCOVERY_RESULT -> if (row.optString("scan_role") in setOf("DISCOVERY","IDENTIFICATION"))
                info = info.copy(replay = true)
            "reading" -> if (StandardPids.dashboard.any { it.pid == row.optString("pid").toIntOrNull(16) })
                info = info.copy(replay = true)
            "kwp_reading" -> if (!row.isNull("value") && row.optString("status") == "CANDIDATE_VALUE") {
                val id = row.optString("metric_id")
                if (LegacyKwpDecoder.metrics.any { it.id == id })
                    info = info.copy(plots = true, rpm = info.rpm || id == "rpm")
            }
            "start_pid_discovery", "cold_start_pid" -> if (!row.isNull("value")) info = info.copy(plots = true)
            "kwp_block" -> {
                val command = commands[row.optString("command")] ?: return
                if (!info.replay) info = info.copy(replay = true)
                if (command == LegacyKwpCommand.BLOCK_B2) return
                if (row.optString("status") != "RAW_RECEIVED") return tracker.interrupt()
                val block = validated ?: KwpResponses.parse(ElmReply(command,
                    row.optString("raw_hex").takeUnless { it.isBlank() || it == "null" } ?: row.optString("raw_text"),
                    ReplyStatus.OK, 1, row.optLong("command_id")))
                if (block.status != "RAW_RECEIVED") return tracker.interrupt()
                if (!info.plots && KwpFieldInspector.inspect(block).isNotEmpty()) info = info.copy(plots = true)
                if (info.source != "vehicle") return
                val nanos = row.optLong("response_received_monotonic_ns", -1)
                if (monotonic != (nanos >= 0)) tracker.interrupt()
                monotonic = nanos >= 0
                val at = if (nanos >= 0) nanos / 1_000_000L else
                    historyTime(row.optString("response_received_at")) ?: historyTime(row.optString("timestamp"))
                    ?: return tracker.interrupt()
                tracker.accept(block, at, row.optLong("connection_epoch"))
            }
        }
    }

    companion object {
        private val breaks = setOf("connection_lost","ecu_no_data","reconnect_attempt","ecu_recovery_attempt")
        private val commands = LegacyKwpCommand.entries.filter { KwpResponses.baseCommand(it) != null }.associateBy { it.wire }
        val types = setOf("session_start","session_end","kwp_poll_start","kwp_poll_end","kwp_probe_start",
            "timeline_marker","dtc_result",LOCAL_DISCOVERY_RESULT,"reading","kwp_reading","cold_start_pid",
            "start_pid_discovery","kwp_block","incomplete_record")
    }
}
