package dev.rexton.app

import dev.rexton.core.*
import org.json.JSONArray
import org.json.JSONObject

internal const val LOCAL_DISCOVERY_RESULT = "kwp_local_discovery_result"

private val knownLocalIds = KwpExplorerPlan.knownReads().requests.filterIsInstance<KwpLocalRead>()
    .map { it.identifier }.toSet()

internal fun JSONObject.isUnmappedLocalResponse(): Boolean {
    if (optString("type") != LOCAL_DISCOVERY_RESULT || optString("scan_role") != "DISCOVERY" ||
        optString("status") != "SUPPORTED") return false
    val identifier = optString("local_identifier").toIntOrNull(16) ?: return false
    return identifier in 0x00..0xFF && identifier !in knownLocalIds
}

internal fun JSONObject.explorerRequest(request: KwpExplorerRead): JSONObject =
    put("command", request.wire).put("diagnostic_service", "%02X".format(request.service))
        .put(if (request is KwpLocalRead) "local_identifier" else "identification_option", "%02X".format(request.identifier))

internal fun JSONObject.explorerObservation(observation: KwpExplorerObservation): JSONObject =
    put("diagnostic_session", "KWP_1081_SELECTED")
        .put("vehicle_speed_kmh", observation.speed ?: JSONObject.NULL)
        .put("speed_observed_at", observation.speedAt ?: JSONObject.NULL)
        .put("speed_command_id", observation.speedCommandId ?: JSONObject.NULL)
        .put("engine_state", observation.engineState.name)
        .put("engine_state_observed_at", observation.engineAt ?: JSONObject.NULL)
        .put("engine_state_command_id", observation.engineCommandId ?: JSONObject.NULL)

internal fun JSONObject.localDiscoveryExchange(
    exchange: KwpLocalExchange, role: KwpExplorerRole, observation: KwpExplorerObservation
): JSONObject {
    val reply = exchange.reply
    val frames = exchange.frames
    val payloads = frames.map { frame -> frame.payload.joinToString("") { "%02X".format(it) } }
    fun headerHex(frame: ObdMessage): String {
        val format = frame.rawHex.take(2).toInt(16)
        return frame.rawHex.take(if (format and 0x3F == 0) 8 else 6)
    }
    fun dataLength(frame: ObdMessage): Int? =
        frame.payload.size.minus(2).takeIf { frame.payload.size >= 2 &&
            frame.payload.first() in listOf(0x61, 0x5A) }
    return explorerRequest(exchange.request)
        .explorerObservation(observation)
        .put("command_id", reply.commandId)
        .put("scan_role", role.name)
        .put("scan_request_kind", if (role.isRequested) "REQUESTED" else "SERVICE_CHECK")
        .put("status", exchange.status.name)
        .put("adapter_status", reply.status.name)
        .put("ecu", frames.map { it.ecu }.distinct().singleOrNull() ?: JSONObject.NULL)
        .put("response_verification", when {
            exchange.status in setOf(KwpLocalStatus.SUPPORTED, KwpLocalStatus.NEGATIVE_RESPONSE) -> "PHYSICAL_HEADER_LENGTH_CHECKSUM"
            exchange.payloadOnly -> "PAYLOAD_ONLY_UNVERIFIED"
            else -> "UNVERIFIED"
        })
        .put("raw_layer", if (exchange.payloadOnly) "adapter_payload_candidate" else "obd_frame")
        .put("raw_text", reply.body)
        .put("raw_hex", frames.joinToString("\n") { it.rawHex })
        .put("obd_payload_hex", payloads.joinToString(" | "))
        .put("response_length_bytes", frames.singleOrNull()?.payload?.size ?: JSONObject.NULL)
        .put("response_header_hex", frames.singleOrNull()?.let(::headerHex) ?: JSONObject.NULL)
        .put("response_data_length_bytes", frames.singleOrNull()?.let(::dataLength) ?: JSONObject.NULL)
        .put("latency_ms", exchange.latencyMs)
        .put("negative_response_code", exchange.negativeCodes.lastOrNull() ?: JSONObject.NULL)
        .put("negative_response_codes", JSONArray(exchange.negativeCodes))
        .put("frames", JSONArray(frames.mapIndexed { index, frame ->
            JSONObject().put("ecu", frame.ecu ?: JSONObject.NULL)
                .put("raw_hex", frame.rawHex)
                .put("obd_payload_hex", payloads[index])
                .put("response_length_bytes", frame.payload.size)
                .put("response_header_hex", headerHex(frame))
                .put("response_data_length_bytes", dataLength(frame) ?: JSONObject.NULL)
                .put("payload_boundary_known", frame.payloadBoundaryKnown)
        }))
        .put("detail", exchange.issues.joinToString("; "))
        .exchangeTime(reply.timing)
}

internal fun JSONObject.observedEcu(snapshot: KwpObservedSnapshot, fallbackStatus: String = "NOT_IDENTIFIED"): JSONObject =
    put("ecu_identification_status", snapshot.identificationStatus ?: fallbackStatus)
        .put("ecu_variant_confirmed", false)
        .put("matching_profile_signature", if (snapshot.profileMatched) KwpObservedProfile.ID else JSONObject.NULL)
        .put("evidence", KwpObservedProfile.EVIDENCE)
        .put("b30_a8_prefix_matches", snapshot.configurationPrefixMatches ?: JSONObject.NULL)
        .put("samples", JSONArray(snapshot.records.map { sample ->
            val layout = snapshot.layout(sample)
            JSONObject().put("command", sample.command).put("command_id", sample.commandId)
                .put("received_at", sample.receivedAt ?: JSONObject.NULL).put("data_hex", sample.rawHex)
                .put("response_verification", "PHYSICAL_HEADER_LENGTH_CHECKSUM")
                .apply {
                    layout?.vin?.let { vin ->
                        put("vin_raw_hex", vin.rawHex)
                        put("vin_status", vin.status.name)
                        put("vin_valid", vin.status == KwpVinStatus.VALID_FORMAT)
                        put("vin", vin.value ?: JSONObject.NULL)
                    }
                }
                .put("layout", layout?.let {
                    JSONObject().put("prefix_hex", it.prefixHex).put("ascii_segments", JSONArray(it.ascii))
                        .put("raw_tail_hex", it.tailHex).put("c2i_position_candidates", JSONArray(it.injectorSlots))
                        .apply {
                            if (it.injectorSlots.isNotEmpty()) {
                                put("c2i_programming_date", it.c2iProgrammingDate?.toString() ?: JSONObject.NULL)
                                put("c2i_programming_date_raw_hex", it.c2iProgrammingDateRaw)
                                put("c2i_date_encoding", "BCD_YY_MM_DD")
                                put("c2i_unknown_header_hex", it.c2iUnknownHeader)
                                put("c2i_confirmed_cylinder_positions", JSONObject().put("1", 1))
                            }
                            it.scanDocIdentity?.let { identity ->
                                put("scandoc_identification", JSONObject().put("vin", it.vin?.value ?: JSONObject.NULL)
                                    .put("software_number", identity.softwareNumber)
                                    .put("software_version", identity.softwareVersion)
                                    .put("programming_date_raw_hex", identity.rawProgrammingDate)
                                    .put("hcc74_selector_matches", identity.matchesHcc74))
                            }
                        }
                        .put("confidence", when {
                            it.scanDocIdentity != null -> "STATIC_SOURCE_SUPPORTED"
                            it.injectorSlots.isNotEmpty() -> "EXPERIMENTAL_LAYOUT"
                            it.vin != null -> "VIN_FORMAT_ONLY"
                            else -> "OBSERVED_ASCII"
                        })
                } ?: JSONObject.NULL)
        }))
