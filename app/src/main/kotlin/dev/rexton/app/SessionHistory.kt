package dev.rexton.app

import dev.rexton.core.*
import java.time.Instant
import org.json.JSONObject

data class HistoryPoint(val time:Long,val value:Double?,val epoch:Long)
data class HistorySeries(val id:String,val title:String,val unit:String,val points:List<HistoryPoint>)
data class HistoryEvent(val time:Long,val title:String)
data class SessionHistory(val dataSource:String,val first:Long,val last:Long,val start:Long,val end:Long,
    val series:List<HistorySeries>,val events:List<HistoryEvent>,val limited:Boolean) {
    companion object {
        const val WINDOW_MS=300_000L
        const val POINT_LIMIT=5000
        const val EVENT_LIMIT=300
        fun read(requestedEnd:Long?,source:((JSONObject)->Unit)->Unit):SessionHistory {
            fun time(e:JSONObject)=runCatching{Instant.parse(e.optString("timestamp")).toEpochMilli()}.getOrNull()
            var first=Long.MAX_VALUE;var last=Long.MIN_VALUE;var dataSource="unknown"
            source{e->if(e.optString("type")=="session_start")dataSource=e.optString("data_source","unknown");time(e)?.let{first=minOf(first,it);last=maxOf(last,it)}}
            require(first!=Long.MAX_VALUE){"В сессии нет записей с временем"}
            val end=(requestedEnd ?: last).coerceIn(first,last);val start=maxOf(first,end-WINDOW_MS)
            val values=linkedMapOf<String,MutableList<HistoryPoint>>()
            val labels=mutableMapOf<String,Pair<String,String>>()
            val candidateCommands=mutableMapOf<String,LegacyKwpCommand>()
            val events=mutableListOf<HistoryEvent>();var limited=false
            fun add(id:String,title:String,unit:String,t:Long,value:Double?,epoch:Long) {
                val points=values.getOrPut(id){mutableListOf()};labels[id]=title to unit
                if(points.size>=POINT_LIMIT){limited=true;return}
                points+=HistoryPoint(t,value?.takeIf{it.isFinite()},epoch)
            }
            source { e ->
                val t=time(e)
                if(t!=null && t in start..end) {
                    val epoch=e.optLong("connection_epoch",0)
                    when(e.optString("type")) {
                        "kwp_reading" -> {
                            val id=e.optString("metric_id");val metric=LegacyKwpDecoder.metrics.firstOrNull{it.id==id}
                            if(metric!=null)add(id,metric.title,metric.unit,t,if(e.optString("status")=="CANDIDATE_VALUE" && !e.isNull("value"))e.optDouble("value")else null,epoch)
                        }
                        "kwp_block" -> {
                            val command=when(e.optString("command")){"21B0","21B01"->LegacyKwpCommand.BLOCK_B0;"21B1","21B11"->LegacyKwpCommand.BLOCK_B1;else->null}
                            if(command!=null) {
                                val reply=ElmReply(command,e.optString("raw_text",e.optString("raw_hex")),if(e.optString("status")=="RAW_RECEIVED")ReplyStatus.OK else ReplyStatus.NO_DATA,1,0)
                                val block=KwpResponses.parse(reply)
                                val fields=KwpFieldInspector.inspect(block).filter{it.formula!=null}
                                if(fields.isEmpty())candidateCommands.filterValues{it==command}.keys.toList().forEach{id->add(id,labels.getValue(id).first,labels.getValue(id).second,t,null,epoch)}
                                fields.forEach{f->candidateCommands[f.id]=command;add(f.id,f.title,f.unit.orEmpty(),t,f.value,epoch)}
                                if(command==LegacyKwpCommand.BLOCK_B0 && block.status=="RAW_RECEIVED") {
                                    val data=block.messages.firstOrNull()?.payload?.drop(2)
                                    if(data?.size==28){candidateCommands["pedal_b0_4"]=command;add("pedal_b0_4","Педаль? B0[4] · raw","байт",t,data[4].takeIf{it!=255}?.toDouble(),epoch)}
                                }
                            }
                        }
                        "timeline_marker","dtc_clear_start","dtc_clear_result" -> {
                            if(events.size<EVENT_LIMIT)events+=HistoryEvent(t,if(e.optString("type")=="timeline_marker")TimelineEvents.marker(e).title else if(e.optString("type")=="dtc_clear_start")"Отправка CLEAR"else"CLEAR: "+e.optString("status"))else limited=true
                        }
                    }
                }
            }
            val order=listOf("rpm","speed","rail_pressure","injection_b1_2","injection_b1_20","pilot_b1_19","fuel_sum_residual_b1","pedal_b0_4","pressure_b0_3","pressure_b1_7","voltage")
            return SessionHistory(dataSource,first,last,start,end,values.map{(id,points)->HistorySeries(id,labels.getValue(id).first,labels.getValue(id).second,points.sortedBy{it.time})}.sortedBy{order.indexOf(it.id).takeIf{n->n>=0} ?: order.size},events.sortedBy{it.time},limited)
        }
        /** No interpolation across missing data, reconnections, or more than a second without a sample. */
        fun connected(a:HistoryPoint,b:HistoryPoint)=a.value!=null && b.value!=null && a.epoch==b.epoch && b.time-a.time in 0..1000
    }
}
