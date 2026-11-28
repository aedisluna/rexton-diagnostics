package dev.rexton.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.util.Locale

@Composable internal fun EventComparisonPanel(history:SessionHistory,event:HistoryEvent) {
    val summary=remember(history,event){EventComparison.from(history,event)}
    fun time(t:Long)=displayTime(Instant.ofEpochMilli(t).toString())
    fun value(point:HistoryPoint?,unit:String)=point?.value?.let{String.format(Locale.ROOT,"%.2f %s",it,unit)} ?: "Нет данных"
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text("До / после события",style=MaterialTheme.typography.titleMedium)
        Text("${event.title} · ${time(event.time)}")
        if(event.detail.isNotBlank() && event.detail!=event.title)Text(event.detail,style=MaterialTheme.typography.bodySmall)
        Text(event.codes?.let{if(it.isEmpty())"Последний подтверждённый список: кодов нет"else"Последний подтверждённый список: "+it.joinToString()} ?: "Подтверждённый список DTC в этой метке отсутствует",style=MaterialTheme.typography.bodySmall)
        if(event.kind.startsWith("dtc_")) {
            val detected=event.detectedAt ?: event.time
            Text(if(event.previousRead!=null && event.previousRead<detected)"Изменение обнаружено между ${time(event.previousRead)} и ${time(detected)}. Точное время возникновения неизвестно."else"Это время чтения или операции; точное время возникновения ошибки неизвестно.",style=MaterialTheme.typography.bodySmall)
        }
        Text("Ближайшие отсчёты вокруг события, расшифровка предварительная. Время записано телефоном. Общая шкала — на графиках ниже.",style=MaterialTheme.typography.bodySmall)
        if(summary.rows.isEmpty())Text("В окне нет подходящих показателей K-line")
        summary.rows.forEach { row ->
            HorizontalDivider()
            Text(row.title,style=MaterialTheme.typography.labelLarge)
            Text("${value(row.before,row.unit)} → ${value(row.after,row.unit)}")
            Text("До: ${row.before?.let{time(it.time)} ?: "нет отсчёта"} · после: ${row.after?.let{time(it.time)} ?: "нет отсчёта"}",style=MaterialTheme.typography.bodySmall)
            Text(row.issue ?: String.format(Locale.ROOT,"Разность отсчётов: %+.2f %s",row.delta,row.unit),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            TechnicalDetails("event-sample-${event.key}-${row.id}","Время и команды") {
                Text("Возраст до события: ${row.before?.let{event.time-it.time} ?: "—"} мс; после: ${row.after?.let{it.time-event.time} ?: "—"} мс",style=MaterialTheme.typography.bodySmall)
                Text("Command ID: ${row.before?.commandId ?: "—"} → ${row.after?.commandId ?: "—"}; эпохи: ${row.before?.epoch ?: "—"} → ${row.after?.epoch ?: "—"}",style=MaterialTheme.typography.bodySmall)
            }
        }
        TechnicalDetails("event-tail-${event.key}","Хвост B1: изменения raw") {
            Text("Позиции слов, не номера цилиндров. Порядок байтов и смысл счётчиков не подтверждены.",style=MaterialTheme.typography.bodySmall)
            Text("До: ${summary.tailBefore?.let{time(it.time)} ?: "нет отсчёта"}; после: ${summary.tailAfter?.let{time(it.time)} ?: "нет отсчёта"}",style=MaterialTheme.typography.bodySmall)
            summary.tailIssue?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
            repeat(5) { n ->
                Text("Слово ${n+1}: BE ${summary.tailBefore?.be?.getOrNull(n) ?: "—"} → ${summary.tailAfter?.be?.getOrNull(n) ?: "—"}; LE ${summary.tailBefore?.le?.getOrNull(n) ?: "—"} → ${summary.tailAfter?.le?.getOrNull(n) ?: "—"}",style=MaterialTheme.typography.bodySmall)
            }
        }
        Text("Сводка показывает изменения отсчётов, а не причину потери тяги. Движение педали, обороты и пропуски нужно учитывать вместе.",style=MaterialTheme.typography.bodySmall)
    }
}
