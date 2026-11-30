package dev.rexton.app

import dev.rexton.core.*
import org.json.JSONObject

internal fun JSONObject.exchangeTime(timing: ExchangeTime?): JSONObject = if(timing==null)this else
    put("request_sent_at",timing.sentAt).put("request_sent_monotonic_ns",timing.sentNanos)
        .put("response_received_at",timing.receivedAt ?: JSONObject.NULL)
        .put("response_received_monotonic_ns",timing.receivedNanos ?: JSONObject.NULL)
        .put("request_duration_ms",timing.durationMs ?: JSONObject.NULL)

internal fun JSONObject.mode01(result: StartPidResult): JSONObject {
    val definition=StartPid.byId[result.pid]
    val reply=result.reply
    val message=result.message
    return put("command","01%02X".format(result.pid)).put("command_id",reply?.commandId ?: JSONObject.NULL)
        .put("pid","%02X".format(result.pid)).put("ecu",message?.ecu ?: JSONObject.NULL)
        .put("advertised",result.advertised ?: JSONObject.NULL).put("status",result.evidence.name)
        .put("confidence",if(result.value!=null)MeasurementConfidence.HIGH_CONFIDENCE.name else MeasurementConfidence.UNKNOWN.name)
        .put("measurement_source","STANDARD_OBD_MODE_01").put("decoder_id","sae-mode01-start-v1")
        .put("pressure_role",when(definition) {
            StartPid.RAIL_GAUGE -> "MEASURED_GAUGE_STANDARD"
            StartPid.RAIL_ABSOLUTE -> "MEASURED_ABSOLUTE_STANDARD"
            else -> JSONObject.NULL
        })
        .put("metric_id",definition?.metricId ?: JSONObject.NULL)
        .put("value",result.value ?: JSONObject.NULL).put("unit",definition?.unit ?: JSONObject.NULL)
        .put("formula",definition?.formula ?: JSONObject.NULL)
        .put("byte_offset",if(definition!=null)0 else JSONObject.NULL).put("byte_offset_origin","data_after_41xx_zero_based")
        .put("raw_layer","obd_frame").put("raw_hex",message?.rawHex ?: JSONObject.NULL)
        .put("obd_payload_hex",message?.payload?.joinToString(""){"%02X".format(it)} ?: JSONObject.NULL)
        .put("raw_text",reply?.body ?: JSONObject.NULL).exchangeTime(reply?.timing)
}

internal val coldStartMarkers = linkedMapOf(
    "booster_connected" to "Бустер подключён",
    "booster_disconnected" to "Бустер отключён",
    "battery_charged" to "АКБ полностью заряжен",
    "start_attempt" to "Попытка запуска",
    "electrical_load" to "Включены потребители"
)

internal fun ColdStartPhase.title(): String = when(this) {
    ColdStartPhase.ENGINE_STOPPED -> "Двигатель неподвижен"
    ColdStartPhase.CRANKING_STARTED -> "Начало прокрутки"
    ColdStartPhase.SUSTAINED_CRANKING -> "Прокрутка"
    ColdStartPhase.POSSIBLE_FIRST_FIRING -> "Возможные первые вспышки"
    ColdStartPhase.RUNNING -> "Переход на самостоятельную работу"
    ColdStartPhase.IDLE_STABILIZING -> "Стабилизация холостого хода"
    ColdStartPhase.AFTER_START -> "Послепусковой период"
}
