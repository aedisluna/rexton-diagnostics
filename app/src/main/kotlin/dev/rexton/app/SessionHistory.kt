package dev.rexton.app

import dev.rexton.core.*
import java.time.Instant
import org.json.JSONObject

data class HistoryPoint(val time:Long,val value:Double?,val epoch:Long,val commandId:Long?=null,val segment:Int?=null)
data class HistorySeries(val id:String,val title:String,val unit:String,val points:List<HistoryPoint>)
internal fun historyTime(value:String?):Long?=runCatching{Instant.parse(value).toEpochMilli()}.getOrNull()
internal fun EngineStateCandidate.displayName() = when (this) {
    EngineStateCandidate.STOPPED -> "Остановлен"
    EngineStateCandidate.CRANKING -> "Прокрутка"
    EngineStateCandidate.RUNNING -> "Работает"
    EngineStateCandidate.STOPPING -> "Останавливается"
    EngineStateCandidate.UNKNOWN -> "Нет данных"
}

internal fun KwpFieldCandidate.displayLabel() = if (id == KwpResearchProfile.ENGINE_STATE)
    EngineStateCandidate.entries.firstOrNull { it.name == label }?.displayName() else label

private const val ENGINE_STATE_EVENT = "kwp_engine_state_transition"
private const val ENGINE_STATE_LOOKBACK_MS = 2_500L
data class HistoryEvent(val time:Long,val title:String,val epoch:Long=0,val kind:String="",val markerId:String?=null,
    val previousRead:Long?=null,val detectedAt:Long?=null,val codes:List<String>?=null,val detail:String="",
    val engineState:EngineStateCandidate?=null,val commandId:Long?=null) {
    val key:String get()= markerId ?: if (engineState != null) "$kind:$epoch:${commandId ?: time}:$engineState" else "$kind:$time"
    companion object {
        internal fun engineState(time:Long,epoch:Long,commandId:Long?,state:EngineStateCandidate,detail:String="") =
            HistoryEvent(time,"Двигатель · ${state.displayName()}",epoch,ENGINE_STATE_EVENT,detail=detail,engineState=state,commandId=commandId)

        fun from(e:JSONObject,observation:JSONObject?=null):HistoryEvent? {
            val t=historyTime(e.optString("timestamp")) ?: return null
            val type=e.optString("type");val rawKind=if(type=="timeline_marker")e.optString("marker_kind")else type
            val kind=if(rawKind=="dtc_watch_start") {
                if (!e.optString("detail").contains("Check Engine",ignoreCase=true) && e.optString("trigger")!="MIL_RISE") return null
                "mil_rise"
            } else rawKind
            if (type == ENGINE_STATE_EVENT) {
                val state = EngineStateCandidate.entries.firstOrNull { it.name == e.optString("phase") }
                    ?.takeUnless { it == EngineStateCandidate.UNKNOWN } ?: return null
                return engineState(t,e.optLong("connection_epoch"),e.optLong("command_id").takeIf { it > 0 },
                    state,e.optString("detail").take(200))
            }
            val fallback=observation?.takeIf{kind in listOf("dtc_watch_change","dtc_watch_baseline") && e.optLong("connection_epoch")>0 && it.optLong("connection_epoch")==e.optLong("connection_epoch") && historyTime(it.optString("detected_at"))?.let{at->t-at in 0..1000}==true}
            val previous=historyTime(e.optString("previous_valid_read_timestamp")) ?: fallback?.let{historyTime(it.optString("previous_valid_read_timestamp"))}
            val detected=historyTime(e.optString("detected_at")) ?: fallback?.let{historyTime(it.optString("detected_at"))}
            val snapshot=type=="timeline_marker" && e.optString("dtc_snapshot_status")=="LAST_READ_VALID"
            val result=type=="dtc_clear_result" && e.optString("status") in listOf("VERIFIED_EMPTY","ACKNOWLEDGED_CODES_PRESENT")
            val array=when {snapshot->e.optJSONArray("known_dtcs");type=="dtc_clear_start"->e.optJSONArray("pre_clear_codes");result->e.optJSONArray("post_clear_codes");else->null}
            val codes=if(array!=null) {
                val rows=(0 until minOf(array.length(),256)).map{if(snapshot)array.optJSONObject(it)?.optString("code").orEmpty()else array.optString(it)}
                rows.takeIf{array.length()<=256 && it.all{code->code.matches(Regex("[PCBU][0-3][0-9A-F]{3}"))} && !(result && e.optString("status")=="VERIFIED_EMPTY" && rows.isNotEmpty()) && !(result && e.optString("status")=="ACKNOWLEDGED_CODES_PRESENT" && rows.isEmpty())}
            }else null
            val title=when(type) {
                "timeline_marker" -> TimelineEvents.title(kind)
                "dtc_clear_start" -> "Начало стирания DTC"
                "cold_start_begin" -> "Начало записи запуска"
                "cold_start_end" -> "Конец записи запуска"
                "cold_start_phase" -> ColdStartPhase.entries.firstOrNull{it.name==e.optString("phase")}?.let{it.title()+" · оценка"} ?: return null
                else -> TimelineEvents.title(kind)
            }
            return HistoryEvent(t,title,e.optLong("connection_epoch"),kind,e.optString("marker_id").takeIf{it.isNotBlank() && it!="null"},previous,detected,codes,e.optString("detail").take(200))
        }
    }
}
data class HistoryTailPoint(val time:Long,val epoch:Long,val be:List<Int>?,val le:List<Int>?,val commandId:Long?)
data class SessionHistory(val dataSource:String,val first:Long,val last:Long,val start:Long,val end:Long,
    val series:List<HistorySeries>,val events:List<HistoryEvent>,val limited:Boolean,val tail:List<HistoryTailPoint> = emptyList(),
    val timeOrderUncertain:Boolean=false,val defaultEnd:Long=last,val aggregated:Boolean=false) {
    internal fun cropOverview(view: HistoryViewport): SessionHistory {
        val span = view.start..view.end
        return copy(start = view.start, end = view.end,
            series = series.map { it.copy(points = it.points.filter { point -> point.time in span }) },
            events = events.filter { it.time in span })
    }

    companion object {
        const val WINDOW_MS=300_000L
        const val POINT_LIMIT=5000
        const val EVENT_LIMIT=300
        private val eventTypes = setOf("timeline_marker","dtc_clear_start","dtc_clear_result","cold_start_begin",
            "cold_start_phase","cold_start_end",ENGINE_STATE_EVENT)
        private val stateInterruptions = setOf("connection_lost","ecu_no_data","reconnect_attempt","ecu_recovery_attempt")
        internal val historyTypes = eventTypes + setOf("session_start","session_end","kwp_reading","kwp_block",
            "cold_start_pid","start_pid_discovery","dtc_watch_result","kwp_poll_end")

        fun read(requestedEnd:Long?,focus:Long?=null,whole:Boolean=false,viewport:HistoryViewport?=null,
            outline:(((JSONObject)->Unit)->Unit)?=null,source:((JSONObject)->Unit)->Unit):SessionHistory {
            fun time(e: JSONObject): Long? = if (e.optString("type") == "kwp_block") {
                historyTime(e.optString("response_received_at")) ?: historyTime(e.optString("timestamp"))
            } else historyTime(e.optString("timestamp"))
            var first = Long.MAX_VALUE
            var last = Long.MIN_VALUE
            var lastPlotTime: Long? = null
            var dataSource = "unknown"
            val boundsSource = outline ?: source
            boundsSource { event ->
                val type = event.optString("type")
                if (type == "session_start") dataSource = event.optString("data_source", "unknown")
                val timestamp = time(event) ?: return@boundsSource
                first = minOf(first, timestamp)
                last = maxOf(last, timestamp)
                if (outline == null && timestamp > (lastPlotTime ?: Long.MIN_VALUE) && hasPlotData(event, type)) {
                    lastPlotTime = timestamp
                }
            }
            require(first!=Long.MAX_VALUE){"В сессии нет записей с временем"}
            val defaultEnd = lastPlotTime?.takeIf { it <= last - WINDOW_MS } ?: last
            val center=focus?.coerceIn(first,last)
            val end = when {
                center != null -> minOf(last, center + 15_000)
                viewport != null -> viewport.end.coerceIn(first, last)
                whole -> last
                else -> (requestedEnd ?: defaultEnd).coerceIn(first, last)
            }
            val start = when {
                center != null -> maxOf(first, center - 15_000)
                viewport != null -> viewport.start.coerceIn(first, end)
                whole -> first
                else -> maxOf(first, end - WINDOW_MS)
            }
            val aggregate = end - start > WINDOW_MS
            val bucketWidth = (end - start) / 1_000 + 1
            val overview = mutableMapOf<String, HistoryBuckets>()
            val values=linkedMapOf<String,MutableList<HistoryPoint>>()
            val labels=mutableMapOf<String,Pair<String,String>>()
            val candidateCommands=mutableMapOf<String,LegacyKwpCommand>()
            val events=mutableListOf<HistoryEvent>();val tail=mutableListOf<HistoryTailPoint>();var observation:JSONObject?=null;var limited=false;var timeOrderUncertain=false
            val stateMarkers = mutableListOf<HistoryEvent>()
            val eventLimit = if (aggregate) 5_000 else EVENT_LIMIT
            val engineStates = HistoryEngineStates()
            val stateStart = maxOf(first, start - ENGINE_STATE_LOOKBACK_MS)
            fun add(id:String,title:String,unit:String,t:Long,value:Double?,epoch:Long,commandId:Long?=null) {
                labels[id] = title to unit
                val point = HistoryPoint(t,value?.takeIf{it.isFinite()},epoch,commandId)
                if (aggregate) {
                    overview.getOrPut(id) { HistoryBuckets(start, bucketWidth) }.add(point)
                } else {
                    val points=values.getOrPut(id){mutableListOf()}
                    if(points.size>=POINT_LIMIT){limited=true;return}
                    if(points.lastOrNull()?.time?.let{it>t}==true)timeOrderUncertain=true
                    points += point
                }
            }
            source { e ->
                val t = time(e) ?: return@source
                val type = e.optString("type")
                if (t in stateStart..end && (type == "kwp_poll_end" ||
                        type == "timeline_marker" && e.optString("marker_kind") in stateInterruptions)) {
                    engineStates.interrupt()
                }
                if (t in start..end || type == "kwp_block" && t in stateStart until start) {
                    val epoch=e.optLong("connection_epoch",0)
                    val commandId=e.optLong("command_id").takeIf{it>0}
                    when(type) {
                        "kwp_reading" -> {
                            val id=e.optString("metric_id");val metric=LegacyKwpDecoder.metrics.firstOrNull{it.id==id}
                            if(metric!=null)add(id,metric.title,metric.unit,t,if(e.optString("status")=="CANDIDATE_VALUE" && !e.isNull("value"))e.optDouble("value")else null,epoch,commandId)
                        }
                        "cold_start_pid","start_pid_discovery" -> {
                            val pid=e.optString("pid").toIntOrNull(16)?.let(StartPid.byId::get)
                            if(pid!=null && commandId!=null) {
                                val value=e.optDouble("value").takeIf{e.optString("status")==PidEvidence.SUPPORTED.name}
                                add(pid.metricId,pid.title,pid.unit,t,value,epoch,commandId)
                            }
                        }
                        "kwp_block" -> {
                            val command=when(e.optString("command")){"21B0","21B01"->LegacyKwpCommand.BLOCK_B0;"21B1","21B11"->LegacyKwpCommand.BLOCK_B1;else->null}
                            if(command!=null && (t >= start || command == LegacyKwpCommand.BLOCK_B1)) {
                                val raw = e.optString("raw_hex")
                                val inspected = when {
                                    e.optString("status") != "RAW_RECEIVED" -> emptyList()
                                    raw.isNotBlank() -> KwpFieldInspector.inspectRecorded(command, raw)
                                    else -> KwpFieldInspector.inspectResponse(
                                        ElmReply(command,e.optString("raw_text"),ReplyStatus.OK,1,commandId ?: 0))
                                }
                                if (command == LegacyKwpCommand.BLOCK_B1) {
                                    val byte = inspected.firstOrNull { it.id == KwpResearchProfile.ENGINE_STATE }?.raw?.singleOrNull()
                                    val change = engineStates.observe(t,epoch,commandId,EngineStateCandidate.from(byte))
                                    if (t >= start && change != null) {
                                        if (stateMarkers.size < eventLimit) stateMarkers += change else limited = true
                                    }
                                }
                                if (t < start) return@source
                                val fields=inspected.filter{it.formula!=null && !it.id.startsWith("pedal_b")}
                                if(!aggregate && command==LegacyKwpCommand.BLOCK_B1) {
                                    val words=inspected.filter{it.bigEndian!=null}
                                    if(tail.lastOrNull()?.time?.let{it>t}==true)timeOrderUncertain=true
                                    if(tail.size<POINT_LIMIT)tail+=HistoryTailPoint(t,epoch,words.takeIf{it.size==5}?.map{it.bigEndian!!},words.takeIf{it.size==5}?.map{it.littleEndian!!},commandId)else limited=true
                                }
                                if(fields.isEmpty())candidateCommands.filterValues{it==command}.keys.toList().forEach{id->add(id,labels.getValue(id).first,labels.getValue(id).second,t,null,epoch,commandId)}
                                fields.forEach{f->candidateCommands[f.id]=command;add(f.id,f.title,f.unit.orEmpty(),t,f.value,epoch,commandId)}
                            }
                        }
                        "dtc_watch_result" -> {if(e.optBoolean("changed"))observation=e}
                        in eventTypes -> {
                            HistoryEvent.from(e,observation)?.let {
                                val previous = events.lastOrNull()
                                if ((it.kind == "dtc_clear_start" || it.kind == "dtc_clear_result") &&
                                    previous != null && previous.kind == it.kind && previous.epoch == it.epoch &&
                                    (previous.markerId == null) != (it.markerId == null) && it.time - previous.time in 0..2000) {
                                    val marker = if (it.markerId != null) it else previous
                                    events[events.lastIndex] = marker.copy(codes = marker.codes ?: previous.codes ?: it.codes)
                                } else if (events.size < eventLimit) events += it else limited = true
                            }
                        }
                    }
                }
            }
            val order=listOf("rpm","standard_rpm","voltage",KwpResearchProfile.RELATED_RAIL,KwpResearchProfile.TARGET_RAIL,
                KwpResearchProfile.TARGET_IDLE,KwpResearchProfile.ENGINE_STATE,"rail_pressure","fuelRailPressureActual",
                "fuelRailPressureActualAbsolute","speed","injection_b1_2","injection_b1_20","pilot_b1_19",
                "fuel_sum_residual_b1","pedal_scandoc_total","pressure_b0_3","boost_map_b1_8")
            val series = labels.map { (id, label) ->
                val points = overview[id]?.points() ?: values[id].orEmpty().sortedBy { it.time }
                HistorySeries(id, label.first, label.second, points)
            }.sortedBy { order.indexOf(it.id).takeIf { n -> n >= 0 } ?: order.size }
            val stateKeys = events.filter { it.engineState != null }.mapTo(mutableSetOf()) { it.key }
            val allEvents = (events + stateMarkers.filter { stateKeys.add(it.key) }).sortedBy { it.time }
            return SessionHistory(dataSource,first,last,start,end,series,allEvents.take(eventLimit),
                limited || allEvents.size > eventLimit,tail.sortedBy{it.time},timeOrderUncertain,defaultEnd,aggregate)
        }

        private fun hasPlotData(event: JSONObject, type: String): Boolean {
            val status = event.optString("status")
            return when (type) {
                "kwp_reading" -> status == "CANDIDATE_VALUE" && event.optDouble("value").isFinite() &&
                    LegacyKwpDecoder.metrics.any { it.id == event.optString("metric_id") }
                "cold_start_pid", "start_pid_discovery" -> status == PidEvidence.SUPPORTED.name &&
                    event.optLong("command_id") > 0 && event.optDouble("value").isFinite() &&
                    event.optString("pid").toIntOrNull(16)?.let(StartPid.byId::get) != null
                "kwp_block" -> status == "RAW_RECEIVED" &&
                    event.optString("command") in listOf("21B0", "21B01", "21B1", "21B11")
                else -> false
            }
        }

        /** No interpolation across missing data, reconnections, or more than a second without a sample. */
        fun connected(a: HistoryPoint, b: HistoryPoint): Boolean = a.value != null && b.value != null &&
            a.epoch == b.epoch && b.time >= a.time &&
            if (a.segment != null || b.segment != null) a.segment != null && a.segment == b.segment
            else b.time - a.time <= 1_000
    }
}

private class HistoryEngineStates {
    private data class Observation(val time: Long, val epoch: Long, val state: EngineStateCandidate)
    private var previous: Observation? = null

    fun interrupt() { previous = null }

    fun observe(time: Long, epoch: Long, commandId: Long?, state: EngineStateCandidate): HistoryEvent? {
        val prior = previous
        previous = if (state == EngineStateCandidate.UNKNOWN) null else Observation(time, epoch, state)
        if (previous == null || prior == null || prior.epoch != epoch ||
            time - prior.time !in 1L..ENGINE_STATE_LOOKBACK_MS || state == prior.state) return null
        return HistoryEvent.engineState(time, epoch, commandId, state)
    }
}
