package dev.rexton.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable internal fun SessionHistoryDialog(id:String,m:DiagnosticsViewModel,initialFocus:Long?=null,initialEventKey:String?=null,focusLabel:String?=null,onDismiss:()->Unit) {
    var end by rememberSaveable(id){mutableStateOf<Long?>(null)}
    var focus by rememberSaveable(id){mutableStateOf(initialFocus)}
    var selectedKey by rememberSaveable(id){mutableStateOf(initialEventKey)}
    var requestNumber by remember(id){mutableIntStateOf(0)}
    val listState=rememberLazyListState()
    val scope=rememberCoroutineScope()
    var reload by remember(id){mutableIntStateOf(0)}
    var history by remember(id){mutableStateOf<SessionHistory?>(null)}
    var error by remember(id){mutableStateOf<String?>(null)}
    var loading by remember(id){mutableStateOf(true)}
    LaunchedEffect(id,end,focus,reload) {
        val request=++requestNumber
        loading=true;error=null
        try { val result=m.loadHistory(id,end,focus);if(request==requestNumber)history=result }
        catch(e:CancellationException){throw e}
        catch(e:Exception){if(request==requestNumber){history=null;error=e.message ?: "Не удалось прочитать запись"}}
        finally{if(request==requestNumber)loading=false}
    }
    Dialog(onDismissRequest=onDismiss,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    IconButton(onClick=onDismiss){Icon(painterResource(R.drawable.ic_back),"Закрыть графики")}
                    Text("Графики",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                    TextButton(onClick={reload++},enabled=!loading){Text("Обновить")}
                }
                if (loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Читаем журнал…", style = MaterialTheme.typography.bodySmall)
                }
                error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
                history?.let { h ->
                    Text(when(h.dataSource){"synthetic"->"Симулятор · не автомобиль";"recording"->"Воспроизведение · прошлые данные";"vehicle"->"Запись автомобиля · предварительно";else->"Источник данных не установлен"},style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.tertiary)
                    Text("${displayTime(Instant.ofEpochMilli(h.start).toString())} — ${displayTime(Instant.ofEpochMilli(h.end).toString())}")
                    if(focus!=null || h.start>h.first || h.end<h.last)ActionGroup {
                        if(focus!=null) {
                            TextButton(onClick={end=h.end;focus=null;selectedKey=null},enabled=!loading){Text("Окно 5 минут")}
                        } else {
                            if(h.start>h.first)TextButton(onClick={end=h.start},enabled=!loading){Text("Раньше")}
                            if (h.end < h.last) {
                                TextButton(onClick={end=minOf(h.last,h.end+SessionHistory.WINDOW_MS)},enabled=!loading){Text("Позже")}
                            }
                            if (h.end != h.defaultEnd) {
                                TextButton(onClick={end=null;reload++},enabled=!loading){Text("К последним данным")}
                            }
                        }
                    }
                    if(h.limited)Text("Окно превышает лимит точек или событий; показана часть данных. Полный raw сохранён.",color=MaterialTheme.colorScheme.tertiary)
                    LazyColumn(Modifier.weight(1f),state=listState,verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        item { TechnicalDetails("history-events-$id","События окна (${h.events.count{it.kind!="dtc_watch_start"}})") {
                            val events=h.events.filter{it.kind!="dtc_watch_start"}
                            if(events.isEmpty())Text("В этом окне нет меток",style=MaterialTheme.typography.bodySmall)
                            events.forEach { e -> TextButton(onClick={focus=e.time;selectedKey=e.key;scope.launch{listState.scrollToItem(0)}},enabled=!loading){Text("${displayTime(Instant.ofEpochMilli(e.time).toString())} · ${e.title}",style=MaterialTheme.typography.bodySmall)} }
                        }}
                        val selected=h.events.firstOrNull{it.key==selectedKey}
                        if(focus!=null && selected!=null)item{EventComparisonPanel(h,selected)}
                        val attemptFocus = focus?.takeIf { selectedKey == null && focusLabel != null }
                        if (attemptFocus != null) item {
                            Text("${displayTime(Instant.ofEpochMilli(attemptFocus).toString())} · $focusLabel")
                        } else if (focus != null && selected == null) item {
                            Text("Метка в снимке окна не найдена; обновите запись")
                        }
                        if(h.series.isEmpty())item{Text("В этом окне нет показателей K-line")}
                        if(h.series.isNotEmpty())item {
                            Text("Показания предварительные. У графиков разные шкалы. Вертикальные линии отмечают события, разрывы показывают пропуски.",
                                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        items(h.series,key={it.id}) { series -> HistoryPlot(series,h,selectedKey,attemptFocus) }
                    }
                }
            }
        }
    }
}
@Composable private fun HistoryPlot(series:HistorySeries,h:SessionHistory,selectedKey:String?,focus:Long?) {
    val values=series.points.mapNotNull{it.value}
    val low=values.minOrNull();val high=values.maxOrNull()
    val color=MaterialTheme.colorScheme.primary
    val eventColor=MaterialTheme.colorScheme.tertiary.copy(alpha=.7f)
    Column(Modifier.fillMaxWidth().padding(vertical=8.dp)) {
        Text(series.title,style=MaterialTheme.typography.titleSmall)
        val range = when {
            low==null || high==null -> "Нет показаний"
            low==high -> String.format(Locale.getDefault(),"%.2f %s",low,series.unit)
            else -> String.format(Locale.getDefault(),"%.2f … %.2f %s",low,high,series.unit)
        }
        Text(range,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        if(low!=null && high!=null) {
            Canvas(Modifier.fillMaxWidth().padding(top=6.dp).height(100.dp)) {
                fun x(t:Long)=((t-h.start).toDouble()/maxOf(1L,h.end-h.start)*size.width).toFloat()
                fun y(v:Double)=if(high==low)size.height/2 else (size.height-(v-low)/(high-low)*size.height).toFloat()
                h.events.filter{it.kind!="dtc_watch_start"}.forEach{drawLine(if(it.key==selectedKey)eventColor.copy(alpha=.9f)else eventColor,Offset(x(it.time),0f),Offset(x(it.time),size.height),if(it.key==selectedKey)2.dp.toPx()else 1.dp.toPx())}
                focus?.takeIf { it in h.start..h.end }?.let {
                    drawLine(eventColor, Offset(x(it), 0f), Offset(x(it), size.height), 2.dp.toPx())
                }
                series.points.forEachIndexed { index, point ->
                    val value = point.value ?: return@forEachIndexed
                    val start = series.points.getOrNull(index-1)?.takeIf{SessionHistory.connected(it,point)}
                    val location = Offset(x(point.time),y(value))
                    if(start!=null) {
                        drawLine(color,Offset(x(start.time),y(start.value!!)),location,1.5.dp.toPx())
                    } else if(series.points.getOrNull(index+1)?.let{SessionHistory.connected(point,it)}!=true) {
                        drawCircle(color,2.dp.toPx(),location)
                    }
                }
            }
        }
        HorizontalDivider(Modifier.padding(top=8.dp))
    }
}
