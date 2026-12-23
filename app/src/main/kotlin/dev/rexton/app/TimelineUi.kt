package dev.rexton.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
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
    var note by rememberSaveable(s.recording){mutableStateOf("")}
    var loss by rememberSaveable(s.recording){mutableStateOf(false)}
    var history by rememberSaveable{mutableStateOf(false)}
    var experimentSession by rememberSaveable(s.recording) { mutableStateOf<String?>(null) }
    val canAddMarker = s.recording != null && s.dataSource != "recording"
    var selected by rememberSaveable{mutableStateOf<String?>(null)}
    var graphSession by rememberSaveable{mutableStateOf<String?>(null)}
    var graphFocus by rememberSaveable{mutableStateOf<Long?>(null)}
    var graphEvent by rememberSaveable{mutableStateOf<String?>(null)}
    ActionGroup {
        if (canAddMarker) OutlinedButton(onClick={experimentSession=s.recording}){Text("Метка события")}
        if (s.markers.isNotEmpty()) TextButton(onClick={history=true}){Text("События (${s.markers.size})")}
    }
    if (canAddMarker && experimentSession == s.recording) AlertDialog(
        onDismissRequest = { experimentSession = null },
        title = { Text("Метка события") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected=loss,onClick={loss=!loss},label={Text("Потеря тяги")})
            OutlinedTextField(value=note,onValueChange={note=it.take(200)},label={Text("Комментарий")},supportingText={Text("${note.length}/200")})
            Text("Быстрые метки сохраняются сразу",style=MaterialTheme.typography.labelLarge)
            val extra = coldStartMarkers.filterKeys { it !in experimentMarkerTitles }
            val groups = if (s.coldStart && extra.isNotEmpty())
                listOf("Пуск" to extra) + experimentMarkerGroups else experimentMarkerGroups
            groups.forEach { (group, markers) ->
                Text(group, style = MaterialTheme.typography.titleSmall)
                ActionGroup {
                    markers.forEach { (kind, title) ->
                        TextButton(onClick = {
                            m.addMarker(kind, title)
                            experimentSession = null
                        }) { Text(title) }
                    }
                }
            }
    }},confirmButton={TextButton(onClick={m.addMarker(if(loss)"power_loss"else"user",note.ifBlank{if(loss)"Потеря тяги"else"Метка пользователя"});experimentSession=null;note="";loss=false}){Text("Сохранить метку")}},dismissButton={TextButton(onClick={experimentSession=null}){Text("Отмена")}})
    val currentMarker = s.markers.firstOrNull { it.id == selected }
    if (history && currentMarker == null) AlertDialog(onDismissRequest={history=false},title={Text("События текущей сессии")},text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text("Последние 50 меток. DTC указаны на момент последнего чтения.", style = MaterialTheme.typography.bodySmall)
        s.markers.asReversed().forEach { marker ->
            ActionRow(marker.title, { selected = marker.id }, detail = listOf(displayTime(marker.timestamp), marker.detail.takeUnless { it == marker.title }.orEmpty())
                .filter(String::isNotBlank).distinct().joinToString("\n"))
        }
    }},confirmButton={TextButton(onClick={history=false}){Text("Закрыть")}})
    currentMarker?.let { marker ->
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
        }},confirmButton={TextButton(onClick={selected=null}){Text("К событиям")}})
    }
    graphSession?.let{id->SessionHistoryDialog(id,m,graphFocus,graphEvent){graphSession=null;graphFocus=null;graphEvent=null}}
}

@Composable internal fun KwpRawPanel(s: DiagnosticState) {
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
            Text("$wire (${bytes.size} байт после SID/ID)")
            bytes.chunked(8).forEachIndexed { index, row ->
                val hex = row.joinToString(" ") { "%02X".format(it) }
                Text("%02d  %s".format(index * 8, hex), fontFamily = FontFamily.Monospace)
            }
        }
    }
}

internal fun LazyGridScope.kwpFieldItems(
    fields: List<KwpFieldCandidate>, b2EmptyMessage: String, expanded: Boolean,
    onToggle: () -> Unit, onSelect: (String) -> Unit
) {
    item(key = "kwp-field-inspector", span = { GridItemSpan(maxLineSpan) }) {
        TechnicalDetailsHeader("Расшифровки K-line", expanded, onToggle, Modifier.fillMaxWidth())
    }
    if (!expanded) return

    item(key = "kwp-field-note", span = { GridItemSpan(maxLineSpan) }) {
        Text(
            "Значения предварительные.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    val byRequest = fields.groupBy { it.request }
    byRequest.toSortedMap().forEach { (request, group) ->
        item(key = "kwp-group-$request", span = { GridItemSpan(maxLineSpan) }) {
            val suffix = if (request == LegacyKwpCommand.BLOCK_B2.wire) " (напряжение и состояния)" else ""
            Text(request + suffix, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmall)
        }
        items(group, key = { "kwp-field-${it.id}" }) { field ->
            DiagnosticTile(field.title, { onSelect(field.id) }, Modifier.fillMaxWidth()) {
                KwpFieldValue(field)
                Text(fieldPosition(field), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (LegacyKwpCommand.BLOCK_B2.wire !in byRequest) {
        item(key = "kwp-b2-empty", span = { GridItemSpan(maxLineSpan) }) {
            Text("21B2\n$b2EmptyMessage", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable private fun KwpFieldValue(field: KwpFieldCandidate) {
    val label = field.displayLabel()
    when {
        label != null -> Text(label, style = MaterialTheme.typography.titleMedium)
        field.value != null -> ValueAndUnit(field.value, field.unit.orEmpty())
        else -> Text(
            field.raw.joinToString(" ") { "0x%02X".format(it) },
            style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace
        )
    }
}

private fun fieldPosition(field: KwpFieldCandidate) =
    "${field.request.takeLast(2)}[${field.byteOffsets.joinToString(", ")}]"

@Composable internal fun KwpFieldDialog(field: KwpFieldCandidate, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(field.title) },
        text = {
            SelectionContainer {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    KwpFieldValue(field)
                    Text("${fieldPosition(field)}  ${field.raw.joinToString(" ") { "%02X".format(it) }}", fontFamily = FontFamily.Monospace)
                    if (field.bigEndian != null) Text("BE ${field.bigEndian} / LE ${field.littleEndian}")
                    field.formula?.let { Text(it, fontFamily = FontFamily.Monospace) }
                    Text(field.confidence.labelRu(), style = MaterialTheme.typography.labelMedium)
                    field.interpretationNote?.let { Text(it) }
                    field.sourceLine?.let { Text("SsangYongTool DS_Info, строка $it", style = MaterialTheme.typography.bodySmall) }
                    field.sources.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } }
    )
}

internal fun MeasurementConfidence.labelRu() = when (this) {
    MeasurementConfidence.VERIFIED -> "Проверено"
    MeasurementConfidence.HIGH_CONFIDENCE -> "Высокая уверенность"
    MeasurementConfidence.CANDIDATE_VALUE -> "Предварительное значение"
    MeasurementConfidence.UNKNOWN -> "Не установлено"
    MeasurementConfidence.HYPOTHESIS -> "Гипотеза"
    MeasurementConfidence.EMPIRICALLY_SUPPORTED -> "Согласуется с записями"
    MeasurementConfidence.STATIC_SOURCE_SUPPORTED -> "По справочнику"
    MeasurementConfidence.VEHICLE_VALIDATED -> "Проверено на автомобиле"
}
