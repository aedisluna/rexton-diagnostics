package dev.rexton.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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

@Composable internal fun SessionHistoryDialog(id:String,m:DiagnosticsViewModel,onDismiss:()->Unit) {
    var end by rememberSaveable(id){mutableStateOf<Long?>(null)}
    var reload by remember(id){mutableIntStateOf(0)}
    var history by remember(id){mutableStateOf<SessionHistory?>(null)}
    var error by remember(id){mutableStateOf<String?>(null)}
    var loading by remember(id){mutableStateOf(true)}
    LaunchedEffect(id,end,reload) {
        loading=true;error=null
        try { history=m.loadHistory(id,end) }
        catch(e:CancellationException){throw e}
        catch(e:Exception){history=null;error=e.message ?: "Не удалось прочитать запись"}
        finally{loading=false}
    }
    Dialog(onDismissRequest=onDismiss,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    IconButton(onClick=onDismiss){Icon(painterResource(R.drawable.ic_back),"Закрыть графики")}
                    Text("Графики",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                    TextButton(onClick={reload++},enabled=!loading){Text("Обновить")}
                }
                if(loading)LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
                history?.let { h ->
                    Text(when(h.dataSource){"synthetic"->"Симулятор · не автомобиль";"recording"->"Воспроизведение · прошлые данные";"vehicle"->"Запись автомобиля · предварительно";else->"Источник данных не установлен"},style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.tertiary)
                    Text("${displayTime(Instant.ofEpochMilli(h.start).toString())} — ${displayTime(Instant.ofEpochMilli(h.end).toString())}")
                    ActionGroup {
                        TextButton(onClick={end=h.start},enabled=!loading && h.start>h.first){Text("Раньше")}
                        TextButton(onClick={end=minOf(h.last,h.end+SessionHistory.WINDOW_MS)},enabled=!loading && h.end<h.last){Text("Позже")}
                        if(h.end<h.last)TextButton(onClick={end=null;reload++},enabled=!loading){Text("К концу")}
                    }
                    if(h.limited)Text("Окно превышает лимит точек или событий; показана часть данных. Полный raw сохранён.",color=MaterialTheme.colorScheme.tertiary)
                    LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        if(h.series.isEmpty())item{Text("В этом окне нет показателей K-line")}
                        items(h.series,key={it.id}) { series -> HistoryPlot(series,h) }
                        item{TechnicalDetails("history-guide","Как читать графики") {
                            Text("Значения предварительные. У каждого ряда своя шкала. Пропуски более 1 с не соединяются и не заполняются нулями. Вертикальные линии — события журнала.",style=MaterialTheme.typography.bodySmall)
                        }}
                        item{Text("События окна",style=MaterialTheme.typography.titleMedium)}
                        items(h.events){e->Text("${displayTime(Instant.ofEpochMilli(e.time).toString())} · ${e.title}",style=MaterialTheme.typography.bodySmall)}
                    }
                }
            }
        }
    }
}
@Composable private fun HistoryPlot(series:HistorySeries,h:SessionHistory) {
    val values=series.points.mapNotNull{it.value}
    val low=values.minOrNull();val high=values.maxOrNull()
    val color=MaterialTheme.colorScheme.primary;val eventColor=MaterialTheme.colorScheme.tertiary.copy(alpha=.4f)
    Column(Modifier.fillMaxWidth().padding(vertical=8.dp)) {
        Text(series.title,style=MaterialTheme.typography.titleSmall)
        Text(if(low==null || high==null)"Нет подтверждённых значений"else String.format(Locale.ROOT,"%.2f … %.2f %s",low,high,series.unit),style=MaterialTheme.typography.bodySmall)
        Canvas(Modifier.fillMaxWidth().height(100.dp)) {
            if(low!=null && high!=null) {
                fun x(t:Long)=((t-h.start).toDouble()/maxOf(1L,h.end-h.start)*size.width).toFloat()
                fun y(v:Double)=if(high==low)size.height/2 else (size.height-(v-low)/(high-low)*size.height).toFloat()
                h.events.forEach{drawLine(eventColor,Offset(x(it.time),0f),Offset(x(it.time),size.height),1.dp.toPx())}
                series.points.forEachIndexed { i,p ->
                    val previous=series.points.getOrNull(i-1)?.let{SessionHistory.connected(it,p)}==true
                    val next=series.points.getOrNull(i+1)?.let{SessionHistory.connected(p,it)}==true
                    if(!previous && !next)p.value?.let{drawCircle(color,2.dp.toPx(),Offset(x(p.time),y(it)))}
                }
                series.points.zipWithNext().forEach{(a,b)->if(SessionHistory.connected(a,b))drawLine(color,Offset(x(a.time),y(a.value!!)),Offset(x(b.time),y(b.value!!)),1.5.dp.toPx())}
            }
        }
        HorizontalDivider(Modifier.padding(top=8.dp))
    }
}
