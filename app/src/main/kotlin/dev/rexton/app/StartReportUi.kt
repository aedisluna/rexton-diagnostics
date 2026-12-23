package dev.rexton.app

import androidx.core.net.toUri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.rexton.core.StartOutcome
import dev.rexton.core.StartOutcomeReason
import java.util.Locale
import kotlinx.coroutines.CancellationException

@Composable
internal fun StartReportDialog(id: String, model: DiagnosticsViewModel, isCurrent: Boolean, onDismiss: () -> Unit) {
    var report by remember(id) { mutableStateOf<StartReport?>(null) }
    var loadError by remember(id) { mutableStateOf<String?>(null) }
    var exportUri by rememberSaveable(id) { mutableStateOf<String?>(null) }
    var exportError by remember(id) { mutableStateOf<String?>(null) }
    var exportSaved by rememberSaveable(id) { mutableStateOf(false) }
    var focus by rememberSaveable(id) { mutableStateOf<Long?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        if (it != null) {
            exportError = null
            exportSaved = false
            exportUri = it.toString()
        }
    }
    LaunchedEffect(id) {
        try {
            report = model.loadStartReport(id)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            loadError = error.message ?: "Не удалось прочитать сессию"
        }
    }
    LaunchedEffect(report, exportUri) {
        val result = report ?: return@LaunchedEffect
        val destination = exportUri ?: return@LaunchedEffect
        try {
            model.saveStartReport(result, destination.toUri())
            exportSaved = true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            exportError = error.message ?: "Не удалось сохранить отчёт"
        }
        exportUri = null
    }
    val graphTime = focus
    if (graphTime != null) {
        SessionHistoryDialog(id, model, graphTime, focusLabel = "Первый отсчёт с ненулевыми оборотами") { focus = null }
        return
    }

    val saving = exportUri != null
    Dialog(onDismissRequest = { if (!saving) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss, enabled = !saving) {
                        Icon(painterResource(R.drawable.ic_back), "Закрыть отчёт о запуске")
                    }
                    Text("Попытки запуска", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                }
                loadError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if ((report == null && loadError == null) || saving) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(if (saving) "Сохраняем отчёт…" else "Читаем журнал…", style = MaterialTheme.typography.bodySmall)
                }
                report?.let { result ->
                    val source = when (result.dataSource) {
                        "vehicle" -> "Автомобиль"
                        "synthetic" -> "Симулятор"
                        "recording" -> "Воспроизведение"
                        else -> "Источник неизвестен"
                    }
                    val snapshot = if (isCurrent) ", снимок записи" else ""
                    Text("${sessionLabel(id)}\n$source$snapshot", style = MaterialTheme.typography.bodyMedium)
                    result.glowCoverage?.let { Text(it.title(), style = MaterialTheme.typography.bodySmall) }
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (result.attempts.isEmpty()) item {
                            Text(if (result.rpmSampleCount == 0) "В записи нет подходящих OEM-отсчётов RPM."
                                else "В записи нет наблюдавшихся попыток запуска.")
                        }
                        itemsIndexed(result.attempts, key = { _, attempt -> attempt.attemptId }) { index, attempt ->
                            StartAttemptRow(index + 1, attempt) {
                                focus = attempt.observed.firstPositive.stamp.timestamp.toEpochMilli()
                            }
                            HorizontalDivider(Modifier.padding(top = 12.dp))
                        }
                    }
                    exportError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (exportSaved) Text("Отчёт сохранён", style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { launcher.launch("rexton-starts-$id.json") }, enabled = !saving) {
                        Text("Сохранить отчёт JSON")
                    }
                }
            }
        }
    }
}

@Composable
private fun StartAttemptRow(number: Int, attempt: StartReportEntry, openGraph: () -> Unit) {
    val start = attempt.observed
    val time = displayTime(start.firstPositive.stamp.timestamp.toString())
    val outcome = when (start.outcome) {
        StartOutcome.SUCCESS -> "Успешный запуск"
        StartOutcome.FAILED -> "Неудачная попытка"
        StartOutcome.INDETERMINATE -> "Исход неопределён"
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("$number. $outcome в $time", style = MaterialTheme.typography.titleMedium)
        val coolant = displayValue(attempt.temperatures["coolant"]?.value)
        val fuel = displayValue(attempt.temperatures["fuel"]?.value)
        val intake = displayValue(attempt.temperatures["intake_air"]?.value)
        Text("До запуска\nОЖ $coolant °C, топливо $fuel °C, впуск $intake °C")
        val min = displayValue(attempt.minimumVoltage?.value)
        val baseline = displayValue(attempt.baselineVoltage)
        val drop = attempt.baselineVoltage?.let { before -> attempt.minimumVoltage?.let { before - it.value } }
        Text("Напряжение OEM\nДо запуска $baseline В, минимум $min В, разница ${displayValue(drop)} В")
        Text("Прокрутка\nМедиана ${displayValue(attempt.crankingMedian)} об/мин, максимум ${displayValue(attempt.crankingMax)} об/мин")
        attempt.durationBounds?.let { (inner, outer) ->
            Text("Интервал по отсчётам ${seconds(inner)}–${seconds(outer)} с")
        }
        Text("Отсчётов прокрутки ${attempt.crankCoverage.count}, напряжения ${attempt.voltageCoverage.count}",
            style = MaterialTheme.typography.bodySmall)
        val maxInterval = attempt.crankCoverage.maxInterval
        if (maxInterval != null) {
            Text("Наибольший интервал RPM ${seconds(maxInterval)} с", style = MaterialTheme.typography.bodySmall)
        }
        val gaps = attempt.crankCoverage.gaps + attempt.voltageCoverage.gaps
        if (gaps > 0) Text("Пропущено отсчётов: $gaps", style = MaterialTheme.typography.bodySmall)
        if (attempt.qualityFlags.isNotEmpty()) {
            val reason = when (start.reason) {
                StartOutcomeReason.COMMUNICATION_GAP -> "Связь или ряд RPM прерваны"
                StartOutcomeReason.POLLING_ENDED -> "Опрос закончился до подтверждения"
                StartOutcomeReason.END_OF_LOG -> "Запись закончилась до подтверждения"
                StartOutcomeReason.INSUFFICIENT_START_EVIDENCE -> "Переход не подтверждён"
                else -> "Неполное покрытие отсчётами"
            }
            Text(reason, color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
        }
        Text("DTC до запуска: ${startDtcText(attempt.dtcBefore)}", style = MaterialTheme.typography.bodySmall)
        Text("DTC после запуска: ${startDtcText(attempt.dtcAfter)}", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = openGraph) { Text("Открыть график") }
    }
}

private fun seconds(value: Double) = String.format(Locale.getDefault(), "%.2f", value)

private fun startDtcText(read: StartDtcRead?): String = if (read == null) "нет проверенного чтения"
else "${displayTime(read.stamp.timestamp.toString())}  " + read.codes.joinToString { it.code }.ifEmpty { "список пуст" }
