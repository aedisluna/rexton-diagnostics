package dev.rexton.app

import java.io.BufferedWriter
import org.json.JSONArray
import org.json.JSONObject

internal object SessionExport {
    private val columns = listOf(
        "timestamp", "monotonic_nanos", "session_id", "type", "data_source", "command_id",
        "command", "direction", "status", "raw_layer", "raw_hex", "obd_payload_hex",
        "frames", "raw_text", "pid", "advertised", "value", "unit",
        "protocol", "profile", "ecu", "category", "code", "description",
        "manual", "manual_page", "source_url", "attempted_pids", "advertised_pids", "support_discovery_complete",
        "sample_rows", "detail", "metric_id", "decoder_id", "validation", "raw_value",
        "byte_offset", "byte_offset_origin", "formula", "elm_command", "cycle_ms", "cycle_hz",
        "cycle_delay_ms", "polling_mode", "single_response_hint", "command_ids", "app_version", "app_version_code",
        "dtc_status_byte", "pre_clear_codes", "post_clear_codes", "count", "connection_epoch", "marker_id",
        "marker_kind", "related_marker_id", "telemetry", "candidate_fields", "known_dtcs", "dtc_snapshot_status",
        "related_command_ids", "previous_valid_read_timestamp", "detected_at", "changed", "baseline", "engine_code",
        "engine_source", "ecu_identification_status", "ecu_variant_confirmed", "vehicle_profile", "measurement_source", "confidence",
        "kwp_research_map_id",
        "pressure_role", "request_sent_at", "request_sent_monotonic_ns", "response_received_at", "response_received_monotonic_ns", "request_duration_ms",
        "sample_hz", "phase", "phase_confidence", "comparison_status", "oem_command_id", "oem_raw_hex",
        "oem_rpm", "observation_delta_ms", "rpm_min_step", "rpm_non_multiple_of_32", "bitmap_supported_pids", "mode01_comparison",
        "scan_id", "scan_range", "scan_role", "scan_total", "scan_attempted", "local_identifier",
        "adapter_status", "response_length_bytes", "latency_ms", "negative_response_code", "negative_response_codes",
        "diagnostic_service", "identification_option", "diagnostic_session", "response_header_hex", "response_data_length_bytes",
        "vehicle_speed_kmh", "speed_observed_at", "speed_command_id", "engine_state", "engine_state_observed_at", "engine_state_command_id",
        "passive_run_id", "passive_scenario", "passive_values", "passive_derived",
        "scan_request_kind", "scan_service_checks", "matching_profile_signature", "samples",
        "b2_research", "glow_coverage", "status_changes", "context_id", "trigger", "trigger_monotonic_ns",
        "trigger_received_at", "mil_source", "mil_coverage", "dtc_response", "connection_state", "pre_ms", "post_ms",
        "requested_before_ms", "requested_after_ms", "post_with_valid_frame_at_10s", "reason_code", "stopped_for_ms",
    )

    fun write(writer: BufferedWriter, json: Boolean, readEvents: ((JSONObject) -> Unit) -> Unit) {
        if (json) {
            writer.write("{\"schema_version\":1,\"events\":[\n")
        } else {
            writer.write("\uFEFF")
            writer.write(columns.joinToString(","))
            writer.newLine()
        }

        var first = true
        readEvents { event ->
            removeSourceRefs(event)
            if (json) {
                if (!first) writer.write(",\n")
                writer.write(event.toString())
                first = false
            } else {
                writer.write(columns.joinToString(",") { csv(event.opt(it)) })
                writer.newLine()
            }
        }

        if (json) writer.write("\n]}\n")
    }

    // Export works on freshly parsed events, including nested metadata in old sessions.
    private fun removeSourceRefs(value: Any?) {
        when (value) {
            is JSONObject -> {
                value.remove("source_refs")
                value.keys().forEach { removeSourceRefs(value.opt(it)) }
            }
            is JSONArray -> repeat(value.length()) { removeSourceRefs(value.opt(it)) }
        }
    }

    private fun csv(value: Any?): String {
        if (value == null || value == JSONObject.NULL) return ""
        var text = value.toString()
        if (value !is Number && text.trimStart().firstOrNull() in listOf('=', '+', '-', '@')) {
            text = "'" + text
        }
        return "\"" + text.replace("\"", "\"\"") + "\""
    }
}
