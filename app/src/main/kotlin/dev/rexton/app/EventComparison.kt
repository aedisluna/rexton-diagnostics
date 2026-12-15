package dev.rexton.app

import dev.rexton.core.KwpResearchProfile

/** Two nearest observations around a marker, never an inference of fault onset or causation. */
data class EventMetricPair(val id:String,val title:String,val unit:String,val before:HistoryPoint?,val after:HistoryPoint?,val delta:Double?,val issue:String?)
data class EventComparison(val event:HistoryEvent,val rows:List<EventMetricPair>,val tailBefore:HistoryTailPoint?,val tailAfter:HistoryTailPoint?,val tailIssue:String?) {
    companion object {
        const val MAX_AGE_MS=2000L
        fun issue(before:HistoryPoint?,after:HistoryPoint?,event:HistoryEvent,limited:Boolean):String?=when {
            limited -> "Окно ограничено; сравнение неполное"
            before==null -> "Нет отсчёта до события"
            after==null -> "Нет отсчёта после события"
            before.value?.isFinite()!=true || after.value?.isFinite()!=true -> "Ближайший ответ не содержит числа"
            event.epoch<=0 || before.epoch<=0 || after.epoch<=0 -> "Эпоха соединения неизвестна"
            before.epoch!=after.epoch || before.epoch!=event.epoch -> "Отсчёты относятся к разным соединениям"
            before.commandId==null || after.commandId==null -> "Идентификатор ответа неизвестен"
            before.commandId==after.commandId -> "Один и тот же ответ команды"
            event.time-before.time>MAX_AGE_MS || after.time-event.time>MAX_AGE_MS -> "Отсчёты дальше 2 с от события"
            !SessionHistory.connected(before,after) -> "Между отсчётами разрыв более 1 с"
            else -> null
        }
        fun from(history:SessionHistory,event:HistoryEvent):EventComparison {
            val rail = if (history.series.any { it.id == KwpResearchProfile.TARGET_RAIL })
                listOf(KwpResearchProfile.RELATED_RAIL, KwpResearchProfile.TARGET_RAIL) else listOf("rail_pressure")
            val order=listOf("rpm","pedal_scandoc_total","injection_b1_2","pilot_b1_19","injection_b1_20","fuel_sum_residual_b1") +
                rail + listOf("pressure_b0_3","boost_map_b1_8","voltage","speed")
            val rows=order.mapNotNull { id -> history.series.firstOrNull{it.id==id}?.let { series ->
                val before=series.points.lastOrNull{it.time<=event.time};val after=series.points.firstOrNull{it.time>event.time}
                val issue=if(history.timeOrderUncertain)"Временные метки идут не по порядку"else issue(before,after,event,history.limited)
                EventMetricPair(id,series.title,series.unit,before,after,if(issue==null)after!!.value!!-before!!.value!!else null,issue)
            }}
            val before=history.tail.lastOrNull{it.time<=event.time};val after=history.tail.firstOrNull{it.time>event.time}
            fun HistoryTailPoint.point()=HistoryPoint(time,if(be!=null && le!=null)1.0 else null,epoch,commandId)
            return EventComparison(event,rows,before,after,if(history.timeOrderUncertain)"Временные метки идут не по порядку"else issue(before?.point(),after?.point(),event,history.limited))
        }
    }
}
