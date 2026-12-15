package dev.rexton.app

import dev.rexton.core.*
import org.json.*
import java.util.UUID

data class TimelineMarker(val id:String,val kind:String,val title:String,val timestamp:String,val detail:String,val snapshot:String)
object TimelineEvents {
    fun fieldJson(f:KwpFieldCandidate)=JSONObject().put("metric_id",f.id).put("title",f.title).put("command",f.request)
        .put("decoder_id",f.decoderId).put("role_candidate",f.roleCandidate).put("role_confirmed",false)
        .put("confidence",f.confidence.name).put("candidate_label",f.label ?: JSONObject.NULL)
        .put("definition_source",f.supportingSources.firstOrNull() ?: JSONObject.NULL)
        .put("interpretation_note",f.interpretationNote ?: JSONObject.NULL)
        .put("byte_offsets",JSONArray(f.byteOffsets)).put("byte_offset",f.byteOffset).put("byte_offset_origin","data_after_61xx_zero_based").put("raw_bytes",JSONArray(f.raw))
        .put("value",f.value ?: JSONObject.NULL).put("unit",f.unit ?: JSONObject.NULL).put("formula",f.formula ?: JSONObject.NULL)
        .put("status",f.status).put("source_url",f.sourceUrl ?: JSONObject.NULL).put("raw_big_endian",f.bigEndian ?: JSONObject.NULL).put("raw_little_endian",f.littleEndian ?: JSONObject.NULL)
    fun create(base:JSONObject,s:DiagnosticState,kind:String,detail:String,related:String?=null):JSONObject {
        val telemetry=JSONArray()
        s.kwpReadings.forEach{telemetry.put(KwpReadingExport.event(JSONObject(),it,s.kwpBlocks.takeIf{s.connected || s.dataSource=="recording"}?.firstOrNull{b->KwpResponses.baseCommand(b.reply.command)==it.metric.request}?.reply?.commandId))}
        s.readings.forEach{telemetry.put(JSONObject().put("pid",it.pid).put("title",it.title).put("ecu",it.ecu ?: JSONObject.NULL).put("value",if(it.status.startsWith("Устарело"))JSONObject.NULL else it.value ?: JSONObject.NULL).put("unit",it.unit).put("status",it.status).put("timestamp",it.updated))}
        return base.put("marker_id",UUID.randomUUID().toString()).put("marker_kind",kind).put("detail",detail.take(200)).put("related_marker_id",related ?: JSONObject.NULL)
            .put("telemetry",telemetry).put("candidate_fields",JSONArray(if(s.connected || s.dataSource=="recording")s.kwpBlocks.flatMap{block->
                val request = KwpResponses.baseCommand(block.reply.command)
                val sample=s.kwpReadings.firstOrNull{it.metric.request==request && it.rawHex==block.messages.firstOrNull()?.rawHex}
                val capturedAt = if (request == LegacyKwpCommand.BLOCK_B2) block.reply.timing?.receivedAt else sample?.updated
                KwpFieldInspector.inspect(block).map{fieldJson(it).put("timestamp",capturedAt ?: JSONObject.NULL).put("command_id",block.reply.commandId).put("connection_epoch",if(capturedAt!=null)s.connectionId else JSONObject.NULL)}
            }else emptyList<JSONObject>()))
            .put("known_dtcs",JSONArray(s.dtcs.map{JSONObject().put("code",it.code).put("ecu",it.ecu ?: JSONObject.NULL).put("status_byte",it.statusByte ?: JSONObject.NULL)}))
            .put("dtc_snapshot_status",when { s.kwpDtcRead?.valid==true -> "LAST_READ_VALID";s.dtcs.isNotEmpty()->"LAST_KNOWN_UNCONFIRMED";else->"NO_VALID_READ" }).put("related_command_ids",JSONArray(if(s.connected || s.dataSource=="recording")s.kwpBlocks.map{it.reply.commandId}else emptyList<Long>()))
    }
    fun title(kind:String):String=when(kind){"mil_rise"->"Сигнал Check Engine · B2[24]";"user"->"Метка пользователя";"power_loss"->"Потеря тяги · метка";"dtc_read_start"->"Чтение DTC начато";"dtc_read_result"->"Результат чтения DTC";"dtc_clear_start"->"Перед стиранием DTC";"dtc_clear_result"->"Результат стирания DTC";"dtc_followup"->"Первый снимок после DTC";"dtc_watch_start"->"Фоновое чтение DTC";"dtc_watch_baseline"->"Начальный список DTC";"dtc_watch_change"->"Изменился список DTC";"dtc_watch_status_change"->"Изменились OEM-статусы DTC";"dtc_watch_unconfirmed"->"DTC не подтверждены";"ecu_no_data"->"ECU не выдал данные";"ecu_recovery_attempt"->"Восстановление K-line";"ecu_recovery_success"->"K-line восстановлен";"connection_lost"->"Связь потеряна";"reconnect_attempt"->"Восстановление связи";"reconnect_success"->"Связь восстановлена";else->coldStartMarkers[kind] ?: experimentMarkerTitles[kind] ?: kind}
    fun marker(event:JSONObject):TimelineMarker {
        val kind=event.getString("marker_kind")
        val title=title(kind)
        return TimelineMarker(event.getString("marker_id"),kind,title,event.getString("timestamp"),event.optString("detail"),event.toString(2))
    }
}
