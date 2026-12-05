package dev.rexton.app

import dev.rexton.core.PassiveSample
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONObject.passiveSample(sample: PassiveSample): JSONObject =
    put("command", sample.request).put("command_id", sample.commandId)
        .put("status", sample.status).put("raw_layer", "obd_frame")
        .put("raw_hex", sample.rawFrames.joinToString("\n") { it.rawHex })
        .put("obd_payload_hex", sample.rawFrames.joinToString(" | ") { frame ->
            frame.payload.joinToString("") { "%02X".format(it) }
        })
        .put("passive_values", JSONArray(sample.values.map { value ->
            JSONObject().put("metric_id", value.id).put("byte_offset", value.offset)
                .put("raw_value", JSONArray(value.raw)).put("value", value.value ?: JSONObject.NULL)
                .put("unit", value.unit ?: JSONObject.NULL).put("confidence", value.confidence.name)
                .put("formula", value.formula ?: JSONObject.NULL)
        }))
        .put("passive_derived", JSONObject(sample.derived)).exchangeTime(sample.timing)
