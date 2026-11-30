package dev.rexton.app

import dev.rexton.core.*
import org.json.JSONObject

object KwpReadingExport {
    fun event(base: JSONObject, reading: KwpReading, commandId: Long?, request: ElmRequest? = null): JSONObject = base
        .put("timestamp",reading.updated).put("command",reading.metric.request.wire)
        .put("elm_command",request?.wire ?: JSONObject.NULL).put("command_id",commandId ?: JSONObject.NULL).put("metric_id",reading.metric.id)
        .put("decoder_id",LegacyKwpDecoder.ID).put("validation",LegacyKwpDecoder.VALIDATION)
        .put("measurement_source","OEM_KWP").put("confidence",
            if(reading.value!=null)MeasurementConfidence.CANDIDATE_VALUE.name else MeasurementConfidence.UNKNOWN.name)
        .put("pressure_role",if(reading.metric.id=="rail_pressure")"UNVERIFIED_TARGET_CANDIDATE" else JSONObject.NULL)
        .put("status",reading.status).put("ecu",reading.ecu ?: JSONObject.NULL)
        .put("value",reading.value ?: JSONObject.NULL).put("unit",reading.metric.unit)
        .put("raw_value",reading.rawByte ?: JSONObject.NULL).put("byte_offset",reading.metric.byteIndex)
        .put("byte_offset_origin","data_after_61xx_zero_based").put("formula",reading.metric.formula)
        .put("raw_layer","obd_frame")
        .put("raw_hex",reading.rawHex ?: JSONObject.NULL).put("obd_payload_hex",reading.payloadHex ?: JSONObject.NULL).exchangeTime(reading.timing)
}
