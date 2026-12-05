package dev.rexton.app

import dev.rexton.core.KwpLocalExchange
import org.json.JSONArray
import org.json.JSONObject

internal const val LOCAL_DISCOVERY_RESULT = "kwp_local_discovery_result"

internal fun JSONObject.isUnmappedLocalResponse(): Boolean {
    if (optString("type") != LOCAL_DISCOVERY_RESULT || optString("scan_role") != "DISCOVERY" ||
        optString("status") != "SUPPORTED") return false
    val identifier = optString("local_identifier").toIntOrNull(16) ?: return false
    return identifier in 0x00..0xFF && identifier !in 0xB0..0xB2
}

internal fun JSONObject.localDiscoveryExchange(exchange: KwpLocalExchange, livenessCheck: Boolean): JSONObject {
    val reply = exchange.reply
    val frames = exchange.frames
    val payloads = frames.map { frame -> frame.payload.joinToString("") { "%02X".format(it) } }
    return put("command", exchange.request.wire)
        .put("command_id", reply.commandId)
        .put("local_identifier", "%02X".format(exchange.request.identifier))
        .put("scan_role", if (livenessCheck) "LIVENESS" else "DISCOVERY")
        .put("status", exchange.status.name)
        .put("adapter_status", reply.status.name)
        .put("ecu", frames.map { it.ecu }.distinct().singleOrNull() ?: JSONObject.NULL)
        .put("raw_layer", "obd_frame")
        .put("raw_text", reply.body)
        .put("raw_hex", frames.joinToString("\n") { it.rawHex })
        .put("obd_payload_hex", payloads.joinToString(" | "))
        .put("response_length_bytes", frames.singleOrNull()?.payload?.size ?: JSONObject.NULL)
        .put("latency_ms", exchange.latencyMs)
        .put("negative_response_code", exchange.negativeCodes.lastOrNull() ?: JSONObject.NULL)
        .put("negative_response_codes", JSONArray(exchange.negativeCodes))
        .put("frames", JSONArray(frames.mapIndexed { index, frame ->
            JSONObject().put("ecu", frame.ecu ?: JSONObject.NULL)
                .put("raw_hex", frame.rawHex)
                .put("obd_payload_hex", payloads[index])
                .put("response_length_bytes", frame.payload.size)
                .put("payload_boundary_known", frame.payloadBoundaryKnown)
        }))
        .put("detail", exchange.issues.joinToString("; "))
        .exchangeTime(reply.timing)
}
