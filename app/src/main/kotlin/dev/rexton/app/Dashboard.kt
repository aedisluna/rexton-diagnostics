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
import androidx.compose.ui.unit.dp
import dev.rexton.core.*

@Composable internal fun Dashboard(s: DiagnosticState,m: DiagnosticsViewModel,onConnection:()->Unit) {
    if (!s.connected && !s.reconnecting) {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Показания двигателя", style = MaterialTheme.typography.titleLarge)
            Text("Подключите адаптер во вкладке «Связь». Записанные поездки доступны в «Сессиях».")
            Button(onClick = onConnection) { Text("Открыть соединение") }
        }
        return
    }
    if(s.legacyProfile){KwpDashboard(s,m,onConnection);return}
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val reading=s.readings.firstOrNull{"${it.ecu}-${it.pid}"==selected}
    reading?.let { r -> ReadingDialog(r.title,if(r.status.startsWith("Устарело"))null else r.value,r.unit,r.status,r.ecu,r.updated,{selected=null}) {
        Text("PID %02X".format(r.pid),fontFamily=FontFamily.Monospace)
    } }
    LazyVerticalGrid(columns=dashboardColumns(),modifier=Modifier.fillMaxSize(),contentPadding=PaddingValues(12.dp),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        item(span={GridItemSpan(maxLineSpan)}) { Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text("Параметры двигателя",style=MaterialTheme.typography.titleMedium)
            if (s.support.isEmpty()) {
                Text("Для K-line снимите показания во вкладке «Связь». Там же доступна проверка OBD.")
                TextButton(onClick=onConnection){Text("Открыть соединение")}
            } else {
                OutlinedButton(onClick={m.togglePolling()},enabled=s.connected&&!s.busy){Text(if(s.polling)"Пауза"else"Начать опрос")}
                TimelineControls(s,m)
            }
        } }
        items(s.readings,key={"${it.ecu}-${it.pid}"}) { r -> MetricTile(r.title,if(r.status.startsWith("Устарело"))null else r.value,r.unit,if(r.status.startsWith("Устарело"))"Устарело"else if(r.value==null)"Нет данных"else null){selected="${r.ecu}-${r.pid}"} }
    }
}

@Composable private fun dashboardColumns()=GridCells.Adaptive(if(LocalDensity.current.fontScale>1.2f)220.dp else 160.dp)

@Composable private fun MetricTile(title: String,value: Double?,unit: String,notice: String?,onDetails:()->Unit) {
    DiagnosticTile(title, onDetails, Modifier.fillMaxWidth()) {
        ValueAndUnit(value,unit)
        notice?.let{Text(it,style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.tertiary)}
    }
}

private fun shortTitle(id: String, fallback: String)=when(id) {
    "rpm"->"Обороты";"coolant"->"Темп. ОЖ";"intake_air"->"Темп. впуска";"fuel"->"Темп. топлива"
    "rail_pressure"->"Рампа · задание";"calculated_torque"->"Момент ECU";else->fallback
}
private fun kwpValueStatus(status: String)=when(status) {
    "CANDIDATE_VALUE"->"Предварительно";"UNRECOGNIZED_LAYOUT"->"Другая разметка блока";"UNVERIFIED_RAW_FF"->"Raw FF: значение не подтверждено"
    "AWAITING_DATA"->"Ожидание ответа";"STALE_OR_INTERRUPTED"->"Устарело";"NO_DATA"->"Нет данных";"VEHICLE_UNREACHABLE"->"Нет связи с ECU";"NEGATIVE_RESPONSE"->"Отказ ECU";else->"Нет данных: $status"
}

@Composable private fun KwpDashboard(s: DiagnosticState,m: DiagnosticsViewModel,onConnection:()->Unit) {
    val playback = s.dataSource == "recording"
    val liveReadings = s.connected && !s.reconnecting && !s.ecuRecovering
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var fieldsExpanded by rememberSaveable { mutableStateOf(false) }
    var selectedFieldId by rememberSaveable { mutableStateOf<String?>(null) }
    val showFields = fieldsExpanded && (liveReadings || playback)
    val measuredRail = remember(s.kwpBlocks, liveReadings) {
        if (liveReadings) s.kwpBlocks.firstOrNull { KwpResponses.baseCommand(it.reply.command) == LegacyKwpCommand.BLOCK_B0 }
            ?.let { KwpFieldInspector.inspect(it).firstOrNull { f -> f.id == KwpResearchProfile.RELATED_RAIL } }
        else null
    }
    val fields = remember(s.kwpBlocks, showFields) {
        if (showFields) s.kwpBlocks.flatMap(KwpFieldInspector::inspect)
            .filterNot { it.id.startsWith("pedal_b") || it.id == KwpResearchProfile.RELATED_RAIL || it.id == KwpResearchProfile.TARGET_RAIL }
            .sortedBy { it.byteOffset } else emptyList()
    }
    val b2Status = s.kwpBlocks.firstOrNull { it.reply.command == LegacyKwpCommand.BLOCK_B2 }?.status
    val b2EmptyMessage = when {
        !playback && !s.coldStart && KwpPollingBlock.B2 !in s.kwpPollingBlocks -> "B2 отключён в настройках опроса."
        !showFields || b2Status == null -> "Пока нет текущего ответа."
        b2Status == "RAW_RECEIVED" -> "В ответе нет байтов по предполагаемым смещениям."
        b2Status == "NEGATIVE_RESPONSE" -> "ЭБУ отклонил запрос."
        b2Status == "UNVERIFIED_RESPONSE" -> "Ответ не прошёл проверку."
        else -> kwpValueStatus(b2Status)
    }
    (measuredRail?.takeIf { it.id == selectedFieldId } ?: fields.firstOrNull { it.id == selectedFieldId })?.let { field ->
        KwpFieldDialog(field) { selectedFieldId = null }
    }
    s.kwpReadings.firstOrNull{it.metric.id==selected}?.let { reading ->
        val status = if (liveReadings || playback) kwpValueStatus(reading.status) else kwpDashboardSummary(s).status
        val timestamp = reading.updated.takeIf {
            (liveReadings || playback) && reading.status != "AWAITING_DATA" && reading.status != "STALE_OR_INTERRUPTED"
        }
        ReadingDialog(reading.metric.title,kwpTileValue(reading,liveReadings,playback),reading.metric.unit,status,reading.ecu,timestamp,{selected=null}) {
            Text("${reading.metric.request.wire} · ${reading.metric.formula}",fontFamily=FontFamily.Monospace)
            if(reading.metric.id=="rail_pressure")Text(LegacyKwpDecoder.RAIL_NOTE)
            if (reading.metric.id == "speed") Text("Скорость относится ко времени ответа B0. После остановки двигателя в журнале встречается сохраняющееся значение.")
            reading.rawByte?.let{Text("Raw %02X · смещение %d".format(it,reading.metric.byteIndex),fontFamily=FontFamily.Monospace)}
            reading.rawHex?.let{Text("Кадр: $it",style=MaterialTheme.typography.bodySmall,fontFamily=FontFamily.Monospace)}
            Text("Формула и исходный кадр сохраняются в CSV и JSON.",style=MaterialTheme.typography.bodySmall)
        }
    }
    LazyVerticalGrid(columns=dashboardColumns(),modifier=Modifier.fillMaxSize(),contentPadding=PaddingValues(12.dp),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        item(span={GridItemSpan(maxLineSpan)}) { Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
            val summary = kwpDashboardSummary(s)
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Показания · предварительно",style=MaterialTheme.typography.titleSmall)
                    Text(summary.status,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if(!playback && s.connected && !s.reconnecting)FilledTonalButton(onClick={m.togglePolling()},enabled=!s.busy || s.ecuRecovering){Text(if(s.polling)"Пауза"else"Начать")}
            }
            summary.detail?.let{Text(it,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)}
            if(!s.connected && !playback)TextButton(onClick=onConnection){Text("Открыть соединение")}
            if(!playback)ColdStartControls(s,m)
        } }
        items(s.kwpReadings,key={it.metric.id}) { r ->
            val notice = when {
                !liveReadings && !playback -> null
                r.status != "CANDIDATE_VALUE" -> kwpValueStatus(r.status)
                r.metric.id == "rail_pressure" -> "Не подтверждено"
                r.metric.id == "calculated_torque" -> "Расчётное"
                else -> null
            }
            MetricTile(shortTitle(r.metric.id,r.metric.title),kwpTileValue(r,liveReadings,playback),r.metric.unit,notice){selected=r.metric.id}
        }
        measuredRail?.let { rail ->
            item(key = "measured-rail") {
                MetricTile("Рампа · датчик", rail.value, "бар", "Предварительно") { selectedFieldId = rail.id }
            }
        }
        item(span={GridItemSpan(maxLineSpan)}) { TimelineControls(s,m) }
        if (!playback) item(key = "passive-monitor", span = { GridItemSpan(maxLineSpan) }) {
            PassiveDiagnosticsControls(s, m)
        }
        kwpFieldItems(fields, b2EmptyMessage, fieldsExpanded, { fieldsExpanded = !fieldsExpanded }) {
            selectedFieldId = it
        }
        if (showFields) item(key = "kwp-raw-bytes", span = { GridItemSpan(maxLineSpan) }) { KwpRawPanel(s) }
        item(span={GridItemSpan(maxLineSpan)}) { TechnicalDetails("dashboard-settings","Настройки опроса") {
            Text("Скорость и блоки опроса сохраняются между запусками.", style = MaterialTheme.typography.bodySmall)
            if (!playback) {
                ActionGroup {
                    listOf(KwpPollingMode.FAST, KwpPollingMode.COMPATIBLE).forEach { mode ->
                        FilterChip(selected = s.kwpPollingMode == mode, onClick = { m.setKwpPollingMode(mode) },
                            enabled = !s.busy && !s.polling,
                            label = { Text(if (mode == KwpPollingMode.FAST) "Быстро" else "Совместимый") })
                    }
                }
                if (s.kwpPollingMode == KwpPollingMode.SLOW) Text("Включена пауза 1 с между циклами")
                TechnicalDetails("slow-cycle", "Интервал между циклами") {
                    OutlinedButton(onClick = { m.setKwpPollingMode(KwpPollingMode.SLOW) }, enabled = !s.busy && !s.polling) {
                        Text("Совместимый с паузой 1 с")
                    }
                }
                Text("Блоки периодического опроса", style = MaterialTheme.typography.titleSmall)
                ActionGroup {
                    KwpPollingBlock.entries.forEach { block ->
                        val enabled = block in s.kwpPollingBlocks
                        FilterChip(
                            selected = enabled,
                            onClick = { m.setKwpPollingBlock(block, !enabled) },
                            enabled = !s.busy && !s.polling && (!enabled || s.kwpPollingBlocks.size > 1),
                            label = { Text(block.name) }
                        )
                    }
                }
                Text("Блоки можно менять на паузе. Показания оборотов и автопауза требуют B1, чтение ошибок по лампе требует B2.",
                    style = MaterialTheme.typography.bodySmall)
            }
            Text("Формулы предварительные. Момент рассчитывает ЭБУ. Расшифровки педали, наддува и других полей доступны выше.",style=MaterialTheme.typography.bodySmall)
        } }
    }
}

@Composable private fun ReadingDialog(title: String,value: Double?,unit: String,status: String,ecu: String?,updated: String?,onDismiss:()->Unit,details: @Composable ()->Unit) {
    AlertDialog(onDismissRequest=onDismiss,title={Text(title)},text={SelectionContainer { Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        ValueAndUnit(value,unit)
        Text(status)
        val source = ecu?.let { "ECU $it" } ?: "Адрес ECU неизвестен"
        Text(source + (updated?.let { " · ${displayTime(it)}" } ?: ""))
        updated?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
        details()
    } }},confirmButton={TextButton(onClick=onDismiss){Text("Закрыть")}})
}

internal fun DtcWatchMode.title(): String = when (this) {
    DtcWatchMode.OFF -> "Выкл."
    DtcWatchMode.CHECK_ENGINE -> "По лампе Check Engine"
    else -> "$seconds с"
}

@Composable internal fun DtcWatchSettings(s:DiagnosticState,m:DiagnosticsViewModel) {
    ActionGroup { DtcWatchMode.entries.forEach { mode ->
        FilterChip(selected=s.dtcWatchMode==mode, onClick={m.setDtcWatchMode(mode)}, label={Text(mode.title())})
    } }
    val status = when {
        s.dtcWatchMode == DtcWatchMode.OFF -> "Авточтение отключено."
        s.dtcWatchMode == DtcWatchMode.CHECK_ENGINE && KwpPollingBlock.B2 !in s.kwpPollingBlocks ->
            "Для чтения по лампе включите B2 в настройках опроса."
        else -> s.dtcWatchStatus
    }
    Text(status, style = MaterialTheme.typography.bodySmall)
    Text("Режим по лампе читает DTC один раз при переходе B2[24] из 0 в 1, подтверждённом двумя кадрами.",
        style=MaterialTheme.typography.bodySmall)
}
