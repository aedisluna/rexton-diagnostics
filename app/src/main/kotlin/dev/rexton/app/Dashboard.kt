package dev.rexton.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.rexton.core.*
import java.util.Locale

@Composable internal fun Dashboard(s: DiagnosticState,m: DiagnosticsViewModel,onConnection:()->Unit) {
    if(s.legacyProfile){KwpDashboard(s,m,onConnection);return}
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val reading=s.readings.firstOrNull{"${it.ecu}-${it.pid}"==selected}
    reading?.let { r -> ReadingDialog(r.title,if(r.status.startsWith("Устарело"))null else r.value,r.unit,r.status,r.ecu,r.updated,{selected=null}) {
        Text("PID %02X".format(r.pid),fontFamily=FontFamily.Monospace)
    } }
    LazyVerticalGrid(columns=dashboardColumns(),modifier=Modifier.fillMaxSize(),contentPadding=PaddingValues(12.dp),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        item(span={GridItemSpan(maxLineSpan)}) { Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text("Параметры двигателя",style=MaterialTheme.typography.titleMedium)
            ActionGroup {
                Button(onClick={m.probe()},enabled=s.connected&&!s.busy){Text("Тест ECU")}
                OutlinedButton(onClick={m.togglePolling()},enabled=s.connected&&!s.busy&&s.support.isNotEmpty()){Text(if(s.polling)"Пауза"else"Начать опрос")}
            }
            TimelineControls(s,m)
            if(!s.connected)TextButton(onClick=onConnection){Text("Открыть соединение")}
            if(s.readings.isEmpty())Text("Показаний пока нет. Выполните тест ECU.",style=MaterialTheme.typography.bodyMedium)
        } }
        items(s.readings,key={"${it.ecu}-${it.pid}"}) { r -> MetricTile(r.title,if(r.status.startsWith("Устарело"))null else r.value,r.unit,if(r.status.startsWith("Устарело"))"Устарело"else if(r.value==null)"Нет данных"else null){selected="${r.ecu}-${r.pid}"} }
    }
}

@Composable private fun dashboardColumns()=GridCells.Adaptive(if(LocalDensity.current.fontScale>1.2f)220.dp else 160.dp)

@Composable private fun MetricTile(title: String,value: Double?,unit: String,notice: String?,onDetails:()->Unit) {
    Card(onClick=onDetails,modifier=Modifier.fillMaxWidth().heightIn(min=88.dp)) {
        Column(Modifier.padding(10.dp),verticalArrangement=Arrangement.spacedBy(2.dp)) {
            Text(title,Modifier.heightIn(min=20.dp),style=MaterialTheme.typography.labelLarge,maxLines=2,overflow=TextOverflow.Ellipsis)
            ValueAndUnit(value,unit)
            notice?.let{Text(it,style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.tertiary)}
        }
    }
}

private fun shortTitle(id: String, fallback: String)=when(id) {
    "rpm"->"Обороты";"coolant"->"Темп. ОЖ";"intake_air"->"Темп. впуска";"fuel"->"Темп. топлива";"calculated_torque"->"Момент ECU · расч.";else->fallback
}
private fun kwpValueStatus(status: String)=when(status) {
    "CANDIDATE_VALUE"->"Предварительно";"UNRECOGNIZED_LAYOUT"->"Другая разметка блока";"UNVERIFIED_RAW_FF"->"Raw FF: значение не подтверждено"
    "AWAITING_DATA"->"Ожидание ответа";"STALE_OR_INTERRUPTED"->"Устарело";"NO_DATA"->"Нет данных";"VEHICLE_UNREACHABLE"->"Нет связи с ECU";"NEGATIVE_RESPONSE"->"Отказ ECU";else->"Нет данных: $status"
}

@Composable private fun KwpDashboard(s: DiagnosticState,m: DiagnosticsViewModel,onConnection:()->Unit) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    s.kwpReadings.firstOrNull{it.metric.id==selected}?.let { r -> ReadingDialog(r.metric.title,kwpTileValue(r,s.connected,s.dataSource=="recording"),r.metric.unit,kwpValueStatus(r.status),r.ecu,r.updated,{selected=null}) {
        Text("${r.metric.request.wire} · ${r.metric.formula}",fontFamily=FontFamily.Monospace)
        if(r.metric.id=="rail_pressure")Text(LegacyKwpDecoder.RAIL_NOTE)
        r.rawByte?.let{Text("Raw %02X · смещение %d".format(it,r.metric.byteIndex),fontFamily=FontFamily.Monospace)}
        r.rawHex?.let{Text("Кадр: $it",style=MaterialTheme.typography.bodySmall,fontFamily=FontFamily.Monospace)}
        Text("Источники и формула сохраняются в CSV/JSON.",style=MaterialTheme.typography.bodySmall)
    } }
    LazyVerticalGrid(columns=dashboardColumns(),modifier=Modifier.fillMaxSize(),contentPadding=PaddingValues(12.dp),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        item(span={GridItemSpan(maxLineSpan)}) { Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Показания · предварительно",style=MaterialTheme.typography.titleSmall)
                    Text(if(s.dataSource=="recording")"Запись поездки"else if(s.polling)"Опрос идёт"+(if(s.recording!=null)" · запись включена"else"")else"Опрос на паузе",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if(s.dataSource!="recording")FilledTonalButton(onClick={m.togglePolling()},enabled=s.connected&&(!s.busy || s.ecuRecovering)){Text(if(s.polling)"Пауза"else"Начать")}
            }
            val timestamp=s.kwpReadings.maxOfOrNull{it.updated}
            Text(if(s.polling)s.kwpCycleMs?.let{String.format(Locale.US,"%.2f Гц · %.0f мс",1000.0/it,it)} ?: "Ожидание цикла…"else timestamp?.let{"Последний снимок · ${displayTime(it)}"} ?: "Ожидание данных",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
            if(!s.connected && s.dataSource!="recording")TextButton(onClick=onConnection){Text("Открыть соединение")}
            if(s.dataSource!="recording")ColdStartControls(s,m)
        } }
        items(s.kwpReadings,key={it.metric.id}) { r -> MetricTile(shortTitle(r.metric.id,r.metric.title),kwpTileValue(r,s.connected,s.dataSource=="recording"),r.metric.unit,if(r.status=="CANDIDATE_VALUE" && (s.connected || s.dataSource=="recording"))null else if(!s.connected && s.dataSource!="recording")"Нет связи"else kwpValueStatus(r.status)){selected=r.metric.id} }
        item(span={GridItemSpan(maxLineSpan)}) { TimelineControls(s,m) }
        if(s.dataSource!="recording")item(span={GridItemSpan(maxLineSpan)}) {
            TechnicalDetails("start-pids","Стандартные параметры Mode 01") { StartPidControls(s,m) }
        }
        item(span={GridItemSpan(maxLineSpan)}) { KwpFieldsPanel(s) }
        item(span={GridItemSpan(maxLineSpan)}) { EcuComparisonPanel(s) }
        item(span={GridItemSpan(maxLineSpan)}) { TechnicalDetails("dashboard-settings","Настройки опроса") {
            OutlinedButton(onClick={m.legacyProbe()},enabled=s.connected&&!s.busy&&!s.polling&&s.dataSource!="recording"){Text("Снять один снимок")}
            if(s.dataSource!="recording")ActionGroup { KwpPollingMode.entries.forEach { mode ->
                FilterChip(selected=s.kwpPollingMode==mode,onClick={m.setKwpPollingMode(mode)},enabled=!s.busy&&!s.polling,label={Text(when(mode){KwpPollingMode.FAST->"Быстро";KwpPollingMode.COMPATIBLE->"Совместимый";KwpPollingMode.SLOW->"Пауза 1 с"})})
            } }
            Text("Формулы предварительные, точная модель ECU не установлена. Сверьте показания с приборами автомобиля. Момент ECU расчётный. Наддув, педаль, EGR и передача пока не расшифрованы; raw B0/B1 сохранён.",style=MaterialTheme.typography.bodySmall)
        } }
    }
}

@Composable private fun ReadingDialog(title: String,value: Double?,unit: String,status: String,ecu: String?,updated: String,onDismiss:()->Unit,details: @Composable ()->Unit) {
    AlertDialog(onDismissRequest=onDismiss,title={Text(title)},text={SelectionContainer { Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        ValueAndUnit(value,unit);Text(status);Text("ECU ${ecu ?: "не установлен"} · ${displayTime(updated)}");Text(updated,style=MaterialTheme.typography.bodySmall);details()
    } }},confirmButton={TextButton(onClick=onDismiss){Text("Закрыть")}})
}

@Composable internal fun DtcWatchSettings(s:DiagnosticState,m:DiagnosticsViewModel) {
    ActionGroup { DtcWatch.intervals.forEach { seconds ->
        FilterChip(selected=s.dtcWatchSeconds==seconds,onClick={m.setDtcWatchSeconds(seconds)},label={Text(if(seconds==0)"Выкл."else"$seconds с")})
    } }
    Text(s.dtcWatchStatus,style=MaterialTheme.typography.bodySmall)
    Text("Чтение между циклами показателей. Метка означает время обнаружения, не возникновения ошибки. Стирание выполняется вручную.",style=MaterialTheme.typography.bodySmall)
}
