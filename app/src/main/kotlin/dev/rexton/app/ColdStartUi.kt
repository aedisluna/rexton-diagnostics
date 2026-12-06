package dev.rexton.app

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import dev.rexton.core.*
import java.util.Locale
import kotlinx.coroutines.delay

@Composable
internal fun ColdStartControls(s: DiagnosticState,m: DiagnosticsActions) {
    var compare by rememberSaveable(s.connectionId) { mutableStateOf(false) }
    var captureB2 by rememberSaveable(s.connectionId) { mutableStateOf(false) }
    val active=s.coldStart && s.polling
    if(!s.polling && s.connected && !s.busy && !s.reconnecting) {
        Button(onClick={m.startColdStart(compare, captureB2)}) {
            Text("Записать холодный запуск")
        }
        FilterChip(captureB2, { captureB2 = !captureB2 }, { Text("Записывать кандидаты накала и PTC · B2") })
        if (captureB2) Text("B2 читается после каждой пары B0/B1 и удлиняет цикл. Первые секунды накала могут пройти до первого ответа.",
            style = MaterialTheme.typography.bodySmall)
        if(s.mode01Comparable) {
            ActionGroup {
                FilterChip(compare,{compare=!compare},{Text("Сравнивать с Mode 01")})
            }
            if(compare)Text("Дополнительные чтения увеличивают интервал OEM-опроса.",style=MaterialTheme.typography.bodySmall)
        }
    }
    if(!s.coldStart)return
    Text(if(active)"Запись запуска"else"Последняя запись запуска",style=MaterialTheme.typography.titleSmall)
    s.coldPhase?.let{Text(it.title()+" · оценка по оборотам",style=MaterialTheme.typography.bodyMedium)}
    s.coldGlowCoverage?.let { Text(it.title(), style = MaterialTheme.typography.bodySmall) }
    var now by remember { mutableLongStateOf(System.nanoTime()) }
    LaunchedEffect(active) {
        while(true) {
            now=System.nanoTime()
            delay(1000)
        }
    }
    fun rate(id: String) = s.coldRates[id]?.let{String.format(Locale.US," · %.2f Гц",it)}.orEmpty()
    s.kwpReadings.filter{it.metric.id in listOf("rpm","voltage","coolant","fuel","intake_air")}.forEach { reading ->
        val value=reading.value?.let{"%s %s".format(formatValue(it),reading.metric.unit)} ?: "нет данных"
        val age=reading.timing?.receivedNanos?.let{ageText(now,it)}
        Text("${reading.metric.title} · $value${rate(reading.metric.id)}${age.orEmpty()}",style=MaterialTheme.typography.bodySmall)
    }
    val research = remember(s.kwpBlocks) {
        s.kwpBlocks.flatMap(KwpFieldInspector::inspect).filter { it.id in KwpResearchProfile.chartFields }
    }
    research.forEach { field ->
        val value = field.label ?: field.value?.let { "${formatValue(it)} ${field.unit.orEmpty()}" } ?: "нет данных"
        Text("${field.title} · $value", style = MaterialTheme.typography.bodySmall)
    }
    s.coldMode01.forEach { (pid,result) ->
        val age=result.reply?.timing?.receivedNanos?.let{ageText(now,it)}.orEmpty()
        val value=result.value?.let{"${formatValue(it)} ${pid.unit}"} ?: pidEvidenceText(result.evidence)
        Text("${pid.title} · $value${rate(pid.metricId)}$age",style=MaterialTheme.typography.bodySmall)
    }
    s.rpmMinStep?.let {
        Text("Шаг между наблюдавшимися значениями Mode 01: ${formatValue(it)} об/мин. "+
            if(s.rpmNonMultipleOf32)"Есть значения, не кратные 32."else"Пока все значения кратны 32.",
            style=MaterialTheme.typography.bodySmall)
    }
    if(s.coldMode01.none{(pid,result)->result.value!=null && (pid==StartPid.RAIL_GAUGE || pid==StartPid.RAIL_ABSOLUTE)}) {
        Text("Фактическое и заданное давление ECU ещё не подтверждены.",style=MaterialTheme.typography.bodySmall)
    } else {
        Text("Заданное давление ECU ещё не подтверждено.",style=MaterialTheme.typography.bodySmall)
    }
    if(active) {
        TechnicalDetails("cold-start-markers","Отметить событие") {
            ActionGroup {
                coldStartMarkers.forEach { (kind,title) ->
                    OutlinedButton(onClick={m.addMarker(kind,title)}){Text(title)}
                }
            }
        }
    }
}

internal fun ColdGlowCoverage.title(): String = when (this) {
    ColdGlowCoverage.NOT_REQUESTED -> "Накал · запись B2 выключена"
    ColdGlowCoverage.NO_VALID_B2 -> "Накал · нет проверенных отсчётов B2"
    ColdGlowCoverage.PARTIAL_FROM_FIRST_B2 -> "Накал · частичная запись с первого ответа B2. Начало могло быть раньше."
}

internal fun formatValue(value: Double) = String.format(Locale.US,"%.3f",value).trimEnd('0').trimEnd('.')
private fun ageText(now: Long, received: Long) =
    " · "+((now-received).coerceAtLeast(0L)/1_000_000_000L)+" с назад"

@Composable
internal fun StartPidControls(s: DiagnosticState,m: DiagnosticsActions) {
    OutlinedButton(onClick={m.discoverStartPids()},enabled=s.connected && !s.busy && !s.polling) {
        Text(if(s.startPids.isEmpty())"Проверить Mode 01"else"Проверить заново")
    }
    if(s.polling)Text("Для проверки приостановите опрос.",style=MaterialTheme.typography.bodySmall)
    s.mode01Status?.let{Text(it,style=MaterialTheme.typography.bodyMedium)}
    s.startPids.forEach { result ->
        val pid=StartPid.byId[result.pid]
        val label=pid?.title ?: "Карта поддержки"
        val value=result.value?.let{" · ${formatValue(it)} ${pid?.unit.orEmpty()}"}.orEmpty()
        val status=when {
            result.reply==null && result.advertised==false -> "PID не заявлен в карте"
            result.evidence==PidEvidence.SUPPORTED && result.advertised==false -> "Получен ответ на PID вне карты"
            else -> pidEvidenceText(result.evidence)
        }
        Text("01%02X · %s · %s%s".format(result.pid,label,status,value),
            style=MaterialTheme.typography.bodySmall)
    }
}

private fun pidEvidenceText(evidence: PidEvidence): String = when(evidence) {
    PidEvidence.SUPPORTED -> "Получен ответ"
    PidEvidence.UNSUPPORTED -> "PID не поддержан"
    PidEvidence.UNKNOWN -> "Поддержка неизвестна"
    PidEvidence.TIMEOUT -> "Тайм-аут"
    PidEvidence.NO_DATA -> "Нет данных"
    PidEvidence.NEGATIVE_RESPONSE -> "Отрицательный ответ"
    PidEvidence.INVALID_RESPONSE -> "Ответ не прошёл проверку"
    PidEvidence.SESSION_INCOMPATIBLE -> "Недоступно в этом сеансе"
}
