package dev.rexton.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.rexton.core.*
import java.util.Locale
import org.json.JSONObject

@Composable internal fun TimelineControls(s:DiagnosticState,m:DiagnosticsViewModel) {
    var editing by rememberSaveable{mutableStateOf(false)}
    var note by rememberSaveable{mutableStateOf("")}
    var loss by rememberSaveable{mutableStateOf(false)}
    var history by rememberSaveable{mutableStateOf(false)}
    var experimentSession by rememberSaveable { mutableStateOf<String?>(null) }
    val canAddMarker = s.recording != null && s.dataSource != "recording"
    var selected by rememberSaveable{mutableStateOf<String?>(null)}
    var graphSession by rememberSaveable{mutableStateOf<String?>(null)}
    var graphFocus by rememberSaveable{mutableStateOf<Long?>(null)}
    var graphEvent by rememberSaveable{mutableStateOf<String?>(null)}
    ActionGroup {
        OutlinedButton(onClick={editing=true},enabled=canAddMarker){Text("Метка события")}
        TextButton(onClick = { experimentSession = s.recording }, enabled = canAddMarker) { Text("Эксперимент") }
        TextButton(onClick={history=true},enabled=s.markers.isNotEmpty()){Text("События (${s.markers.size})")}
    }
    if (canAddMarker && experimentSession == s.recording) AlertDialog(
        onDismissRequest = { experimentSession = null },
        title = { Text("Метки эксперимента") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                experimentMarkerGroups.forEach { (group, markers) ->
                    Text(group, style = MaterialTheme.typography.titleSmall)
                    ActionGroup {
                        markers.forEach { (kind, title) ->
                            OutlinedButton(onClick = {
                                m.addMarker(kind, title)
                                experimentSession = null
                            }) { Text(title) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { experimentSession = null }) { Text("Закрыть") } }
    )
    if(editing)AlertDialog(onDismissRequest={editing=false},title={Text("Метка события")},text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text("Сохраним время и последние показания с их временем чтения. Команды в ECU не отправляются.")
        FilterChip(selected=loss,onClick={loss=!loss},label={Text("Потеря тяги")})
        OutlinedTextField(value=note,onValueChange={note=it.take(200)},label={Text("Комментарий")},supportingText={Text("${note.length}/200")})
    }},confirmButton={TextButton(onClick={m.addMarker(if(loss)"power_loss"else"user",note.ifBlank{if(loss)"Потеря тяги"else"Метка пользователя"});editing=false;note="";loss=false}){Text("Сохранить метку")}},dismissButton={TextButton(onClick={editing=false}){Text("Отмена")}})
    if(history)AlertDialog(onDismissRequest={history=false},title={Text("События текущей сессии")},text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text("Последние 50 меток. Полная история сохранена в журнале; список DTC в метке означает последнее известное чтение.",style=MaterialTheme.typography.bodySmall)
        s.markers.asReversed().forEach { marker -> TextButton(onClick={selected=marker.id}){Text("${displayTime(marker.timestamp)} · ${marker.title}\n${marker.detail}")} }
    }},confirmButton={TextButton(onClick={history=false}){Text("Закрыть")}})
    s.markers.firstOrNull{it.id==selected}?.let { marker ->
        val data=remember(marker.snapshot){JSONObject(marker.snapshot)}
        val before=s.markers.firstOrNull{it.id==data.optString("related_marker_id")}
        AlertDialog(onDismissRequest={selected=null},title={Text(marker.title)},text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(displayTime(marker.timestamp));Text(marker.detail)
            val dtcs=data.getJSONArray("known_dtcs")
            Text(if(data.optString("dtc_snapshot_status")=="NO_VALID_READ")"Подтверждённого чтения DTC нет"else if(dtcs.length()==0)"Последнее чтение DTC: кодов нет"else"Последние известные DTC: "+(0 until dtcs.length()).joinToString{dtcs.getJSONObject(it).getString("code")})
            if(before!=null)Text("Связанная метка: ${displayTime(before.timestamp)}",style=MaterialTheme.typography.bodySmall)
            TextButton(onClick={
                graphSession=data.optString("session_id");graphFocus=historyTime(marker.timestamp);graphEvent=HistoryEvent.from(data)?.key
                selected=null;history=false
            },enabled=data.optString("session_id").let{it.isNotBlank() && it!="null"}){Text("Сравнить до/после")}
            TechnicalDetails("marker-snapshot-${marker.id}","Показатели в момент метки") {
                val values=data.getJSONArray("telemetry")
                for(i in 0 until values.length()) {
                    val row=values.getJSONObject(i);val id=row.optString("metric_id",row.optString("title"))
                    val title=LegacyKwpDecoder.metrics.firstOrNull{it.id==id}?.title ?: id
                    val value=if(row.isNull("value"))"Нет данных"else row.get("value").toString()+" "+row.optString("unit")
                    Text("$title: $value",style=MaterialTheme.typography.bodyMedium)
                    Text("Время отсчёта: ${row.optString("timestamp")}",style=MaterialTheme.typography.bodySmall)
                }
            }
            TechnicalDetails("marker-${marker.id}","Raw, поля и источники"){Text(marker.snapshot,fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodySmall)}
        }},confirmButton={TextButton(onClick={selected=null}){Text("Закрыть")}})
    }
    graphSession?.let{id->SessionHistoryDialog(id,m,graphFocus,graphEvent){graphSession=null;graphFocus=null;graphEvent=null}}
}

@Composable internal fun KwpFieldsPanel(s:DiagnosticState) {
    TechnicalDetails("kwp-raw-bytes", "Сырые байты K-line") {
        val blocks = remember(s.kwpBlocks) {
            s.kwpBlocks.filter { it.status == "RAW_RECEIVED" }.mapNotNull { block ->
                KwpResponses.baseCommand(block.reply.command)?.wire?.let { wire ->
                    block.messages.firstOrNull()?.payload?.drop(2)?.let { wire to it }
                }
            }
        }
        if (blocks.isEmpty()) Text("Нет проверенных ответов K-line.")
        blocks.forEach { (wire, bytes) ->
            Text("$wire · ${bytes.size} байт после SID/ID")
            bytes.chunked(8).forEachIndexed { index, row ->
                val hex = row.joinToString(" ") { "%02X".format(it) }
                Text("%02d  %s".format(index * 8, hex), fontFamily = FontFamily.Monospace)
            }
        }
    }
    TechnicalDetails("kwp-field-inspector","Рампа, наддув и впрыск · разбор полей") {
        Text("Предварительная расшифровка по источникам; привязка и физическая точность на машине ещё не подтверждены. Расчётные порции не являются независимым замером впрыска. Номера слов MDP не означают номера цилиндров.",style=MaterialTheme.typography.bodySmall)
        val fields=remember(s.kwpBlocks,s.connected,s.dataSource){if(s.connected || s.dataSource=="recording")s.kwpBlocks.flatMap{KwpFieldInspector.inspect(it)}.sortedWith(compareBy({it.request},{it.byteOffset}))else emptyList()}
        if(fields.isEmpty())Text("Нет текущих проверенных блоков B0/B1. Прежние raw остаются в журнале.")
        fields.forEach { field ->
            HorizontalDivider(Modifier.padding(vertical=6.dp))
            Text(field.title,style=MaterialTheme.typography.labelLarge)
            Text("${field.request} · data[${field.byteOffsets.joinToString(",")}] · raw ${field.raw.joinToString(" "){"%02X".format(it)}}",fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodySmall)
            if(field.bigEndian!=null)Text("BE ${field.bigEndian} / LE ${field.littleEndian}; порядок не установлен",style=MaterialTheme.typography.bodySmall)
            else Text(field.label ?: field.value?.let { "${displayValue(it)} ${field.unit.orEmpty()}" }
                ?: "Значение не определено", style=MaterialTheme.typography.bodyMedium)
            field.formula?.let{Text(it,fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodySmall)}
            TechnicalDetails("kwp-definition-${field.id}","Назначение и источники") {
                Text(field.confidence.name, style = MaterialTheme.typography.bodySmall)
                field.interpretationNote?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
                field.sourceLine?.let{Text("SsangYongTool · DS_Info, строка $it",style=MaterialTheme.typography.bodySmall)}
                field.sources.forEach{Text(it,style=MaterialTheme.typography.bodySmall)}
            }
        }
    }
}

@Composable internal fun EcuComparisonPanel(s:DiagnosticState) {
    TechnicalDetails("ecu-profile-comparison","Сравнение разметок ECU") {
        val evidence=remember(s.kwpBlocks){EcuProfileComparison.inspect(s.kwpBlocks)}
        Text("Приоритетная гипотеза для этого автомобиля — D27DT C2I Euro III. Семейство и версия ЭБУ не определены. Адрес 10 и размеры 28/45 подтверждают разметку ответов, а выбор конкретного блока требует HW/SW или маркировки.")
        Text("Последние проверенные ответы: B0 ${evidence.b0Bytes ?: "—"} байт, B1 ${evidence.b1Bytes ?: "—"} байт")
        evidence.layouts.forEach { fit ->
            Text("Таблица ${fit.sourceId}: минимум ${fit.minimumB0}/${fit.minimumB1} байт · "+when(fit.fits){true->"поля помещаются";false->"не все поля помещаются";null->"не хватает ответов"})
        }
        Text("900052/900053 — внутренние номера таблиц SsangYongTool. Их соответствие DCM3.1/3.2 не установлено; совпадение длины не подтверждает ECU.",style=MaterialTheme.typography.bodySmall)
        Text("B0[18] / 10: ${evidence.voltage18 ?: "—"}; B0[19] / 10: ${evidence.voltage19 ?: "—"}. Сравнение гипотез напряжения, не два измеренных напряжения.")
        Text("В патенте WO2022037150A1 описан признак по двум соседним байтам, но текст и пример расходятся в нумерации. Для выбора модели он не применяется.",style=MaterialTheme.typography.bodySmall)
    }
}
