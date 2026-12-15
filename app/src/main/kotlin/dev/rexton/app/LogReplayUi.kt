package dev.rexton.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.rexton.core.*
import kotlinx.coroutines.delay
import java.util.Locale

internal data class LogReplayUiState(
    val loading: Boolean = true,
    val members: List<String> = emptyList(),
    val track: LogReplayTrack? = null,
    val error: String? = null
)

@Composable
internal fun LogReplayDialog(
    state: LogReplayUiState,
    visible: Boolean,
    onMember: (String) -> Unit,
    onChooseOther: () -> Unit,
    onClose: () -> Unit,
    catalog: List<ManualDefinition>, variant: String
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Воспроизведение лога") },
        text = {
            when {
                state.loading -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Читаем журнал…")
                }
                state.track != null -> LogReplayPlayer(state.track, visible, catalog, variant)
                else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (state.members.isNotEmpty()) {
                        Text("Выберите сессию из ZIP")
                        LazyColumn(Modifier.heightIn(max = 300.dp)) {
                            items(state.members, key = { it }) { member ->
                                TextButton(onClick = { onMember(member) }) { Text(member.substringAfterLast('/')) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Закрыть") } },
        dismissButton = {
            if (state.track != null && state.members.size > 1) {
                TextButton(onClick = onChooseOther) { Text("Другая сессия") }
            }
        }
    )
}

@Composable
private fun LogReplayPlayer(track: LogReplayTrack, visible: Boolean, catalog: List<ManualDefinition>, variant: String) {
    var position by rememberSaveable { mutableLongStateOf(0) }
    var selected by rememberSaveable { mutableIntStateOf(0) }
    var playing by rememberSaveable { mutableStateOf(false) }
    var speed by rememberSaveable { mutableIntStateOf(1) }
    val index = selected.takeIf { it in track.points.indices } ?: track.indexAt(position)
    val point = track.points[index]

    fun jump(index: Int) {
        playing = false
        selected = index.coerceIn(track.points.indices)
        position = track.points[selected].positionMs
    }

    LaunchedEffect(visible) { if (!visible) playing = false }
    LaunchedEffect(track, playing, speed, visible) {
        if (!playing || !visible) return@LaunchedEffect
        val from = position
        val initial = android.os.SystemClock.elapsedRealtime()
        while (position < track.durationMs) {
            delay(65)
            position = (from + (android.os.SystemClock.elapsedRealtime() - initial) * speed)
                .coerceAtMost(track.durationMs)
        }
        playing = false
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(track.name, style = MaterialTheme.typography.titleSmall)
        track.fuel.takeIf { it.runningMs > 0 }?.let {
            Text("За запись ≈ ${fuelNumber(it.litres, 3)} л · ${fuelNumber(it.per100)} л/100 км · ${fuelNumber(it.hourly, 2)} л/ч",
                style = MaterialTheme.typography.bodyMedium)
        }
        val source = when (track.captureSource) {
            "vehicle" -> "Архив автомобиля"
            "synthetic" -> "Запись симулятора"
            "recording" -> "Тест воспроизведения"
            else -> "Локальная запись"
        }
        Text("$source · ${replayTime(position)} / ${replayTime(track.durationMs)}",
            style = MaterialTheme.typography.bodySmall)
        if (track.hadClockAdjustments) {
            Text("В записи менялись часы. Порядок событий сохранён.", style = MaterialTheme.typography.bodySmall)
        }

        Slider(
            value = if (track.durationMs == 0L) 0f else (position.toDouble() / track.durationMs).toFloat(),
            onValueChange = { ratio ->
                playing = false
                selected = -1
                position = (ratio.toDouble() * track.durationMs).toLong().coerceIn(0, track.durationMs)
            },
            enabled = track.durationMs > 0L,
            modifier = Modifier.semantics { contentDescription = "Позиция в записи" }
        )
        ActionGroup {
            FilledTonalButton(onClick = {
                if (playing) playing = false else {
                    if (position == track.durationMs) position = 0L
                    selected = -1
                    playing = true
                }
            }, enabled = track.durationMs > 0L) { Text(if (playing) "Пауза" else "Старт") }
            TextButton(onClick = { jump(index - 1) }, enabled = index > 0) { Text("← Шаг") }
            TextButton(onClick = { jump(index + 1) }, enabled = index < track.points.lastIndex) { Text("Шаг →") }
        }
        ActionGroup {
            listOf(1, 4, 16).forEach { rate ->
                FilterChip(selected = speed == rate, onClick = { speed = rate }, label = { Text("$rate×") })
            }
        }

        val nextMil = track.milRises.firstOrNull { it > index }
        if (track.milRises.isNotEmpty()) {
            TextButton(onClick = { nextMil?.let(::jump) }, enabled = nextMil != null) {
                Text("Следующий сигнал B2[24]")
            }
        }

        Column(Modifier.weight(1f, fill = false).heightIn(max = 290.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ReplayLogSnapshot(point, index, track.points.size, catalog, variant)
        }
    }
}

@Composable
internal fun ReplayLogSnapshot(point: LogReplayPoint, index: Int, total: Int, catalog: List<ManualDefinition>, variant: String) {
    val event = point.event
    val current = remember(event) {
        when (event.type) {
            "kwp_block" -> event.block(point.positionMs)?.status
            "dtc_result" -> event.troubleCodes(point.positionMs)?.status
            LOCAL_DISCOVERY_RESULT -> event.discovery(point.positionMs)?.let { reply ->
                (listOf(reply.status.name) + reply.negativeCodes.map { "NRC %02X".format(it) }).joinToString(" · ")
            }
            else -> null
        }
    }
    val readings = remember(point.kwp, point.standard) {
        point.kwp.values.flatMap { row -> row.block(point.positionMs)?.let {
            LegacyKwpDecoder.decode(it.reply, row.timestamp)
        }.orEmpty() }.map { reading -> "${reading.metric.title}: " +
            (reading.value?.let { "${formatValue(it)} ${reading.metric.unit}" } ?: reading.status) } +
            point.standard.values.mapNotNull { it.standard() }.map { reading -> "${reading.title}: " +
                (reading.value?.let { "${formatValue(it)} ${reading.unit}" } ?: reading.status) }
    }
    val b2 = point.kwp[LegacyKwpCommand.BLOCK_B2]
    val b2Fields = remember(b2) { b2?.block(point.positionMs)?.let(KwpFieldInspector::inspect).orEmpty() }
    val dtc = remember(point.dtc) { point.dtc?.troubleCodes(point.positionMs) }
    Text("Событие ${index + 1} из $total · ${displayTime(event.timestamp)}",
        style = MaterialTheme.typography.titleSmall)
    event.epoch?.let { Text("Соединение $it", style = MaterialTheme.typography.labelMedium) }
    Text(listOf(event.command, event.label, responseLabel(current ?: event.recordedStatus)).filter(String::isNotBlank).joinToString(" · "),
        style = MaterialTheme.typography.bodySmall)
    if (current != null && event.recordedStatus.isNotBlank() && current.substringBefore(" ·") != event.recordedStatus) {
        Text("В исходном логе: ${event.recordedStatus}", style = MaterialTheme.typography.bodySmall)
    }
    if (point.milRise) {
        Text("Сигнал ЭБУ B2[24] изменился с 0 на 1", color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.titleSmall)
    }
    if (readings.isNotEmpty()) {
        Text("Последние показания этого соединения", style = MaterialTheme.typography.titleSmall)
        readings.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
    if (dtc != null) {
        val codes = if (dtc.valid) dtc.codes.joinToString(" · ") { code ->
            code.code + (code.statusByte?.let { " [%02X]".format(it) } ?: "")
        }.ifBlank { "нет кодов" } else dtc.status
        Text("Последнее чтение DTC · $codes", style = MaterialTheme.typography.bodySmall)
        if (dtc.valid) dtc.codes.forEach { code ->
            engineReference(catalog, code.code, code.ecu, true, null, variant)?.let {
                Text("${code.code} · ${it.description}", style = MaterialTheme.typography.bodyMedium)
                Text(it.scopeLabel(variant), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (b2Fields.isNotEmpty()) TechnicalDetails("replay-b2", "Поля B2") {
        b2Fields.forEach { field ->
            val raw = field.raw.joinToString(" ") { "%02X".format(it) }
            Text("B2[${field.byteOffset}] · $raw · ${field.title}", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (event.body.isNotBlank()) TechnicalDetails("replay-frame", "Исходный ответ") {
        Text(event.recordedStatus, style = MaterialTheme.typography.labelSmall)
        SelectionContainer { Text(event.body, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
    }
}

internal fun responseLabel(status: String) = when (status) {
    "LIST_RECEIVED" -> "Список ошибок получен"
    "RAW_RECEIVED" -> "Получен кадр"
    "STOPPED" -> "Опрос остановлен"
    "NO_DATA" -> "Нет данных"
    "TIMEOUT" -> "Время ожидания истекло"
    "UNVERIFIED_RESPONSE" -> "Ответ не подтверждён"
    "NEGATIVE_RESPONSE" -> "Отрицательный ответ ЭБУ"
    "SUPPORTED" -> "Поддерживается"
    else -> status
}

private fun replayTime(milliseconds: Long): String {
    val seconds = milliseconds / 1000
    return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
}
