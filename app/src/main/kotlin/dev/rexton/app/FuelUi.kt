package dev.rexton.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.rexton.core.FuelTotals
import kotlinx.coroutines.delay
import java.util.Locale

internal fun fuelNumber(value: Double?, decimals: Int = 1): String =
    if (value == null) "—" else String.format(Locale.forLanguageTag("ru"), "%.${decimals}f", value)

private fun duration(ms: Long): String =
    String.format(Locale.ROOT, "%d:%02d:%02d", ms / 3600000, ms / 60000 % 60, ms / 1000 % 60)

@Composable
internal fun FuelScreen(
    state: DiagnosticState, summaries: Map<String, SessionSummary>, onOpenLog: () -> Unit
) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var all by rememberSaveable { mutableStateOf(false) }
    val trips = state.sessions.mapNotNull { session ->
        summaries[session.id]?.takeIf { it.source == "vehicle" && it.fuel.runningMs > 0 }
            ?.let { session.id to it.fuel }
    }
    val live = state.recording
    val current = selected ?: live ?: trips.firstOrNull()?.first
    val summary = summaries[current]
    val liveRate = !all && current == live && live != null && state.polling && state.connected && !state.ecuRecovering
    var fresh by remember(liveRate, summary?.rateAtMs) { mutableStateOf(false) }
    LaunchedEffect(liveRate, summary?.rateAtMs) {
        val at = summary?.rateAtMs ?: return@LaunchedEffect
        val age = System.nanoTime() / 1_000_000L - at
        if (liveRate && age in 0..2999) {
            fresh = true
            delay(3000 - age)
            fresh = false
        }
    }
    FuelContent(
        trips, if (all) trips.fold(FuelTotals()) { sum, pair -> sum + pair.second } else summary?.fuel ?: FuelTotals(),
        if (fresh) summary?.rate else null, live, current, all,
        pending = state.sessions.count { it.id !in summaries },
        failed = summaries.values.count { it.unreadable },
        select = { selected = it; all = false }, showAll = { all = true }, onOpenLog = onOpenLog
    )
}

@Composable
internal fun FuelContent(
    trips: List<Pair<String, FuelTotals>>, totals: FuelTotals, rate: Double?,
    live: String?, current: String?, all: Boolean, pending: Int, failed: Int,
    select: (String?) -> Unit, showAll: () -> Unit, onOpenLog: () -> Unit, modifier: Modifier = Modifier
) {
    val list = rememberLazyListState()
    LaunchedEffect(all, current) { list.scrollToItem(0) }
    LazyColumn(modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Топливо", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            ActionGroup {
                FilterChip(!all && (current == live || live == null && current == trips.firstOrNull()?.first),
                    { select(null) }, { Text(if (live == null) "Последняя" else "Текущая") })
                FilterChip(all, showAll, { Text("Все поездки · ${trips.size}") })
            }
            if (!all && current != null) Text(sessionLabel(current), style = MaterialTheme.typography.labelLarge)
            if (pending > 0) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
                Text("Обработка записей · осталось $pending", style = MaterialTheme.typography.bodySmall)
            }
            if (failed > 0) Text("Не удалось прочитать записей · $failed", color = MaterialTheme.colorScheme.error)
        }
        if (totals.runningMs > 0) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Израсходовано · оценка", style = MaterialTheme.typography.labelLarge)
                        Text("${fuelNumber(totals.litres, 3)} л", style = MaterialTheme.typography.displaySmall)
                        Text("${fuelNumber(totals.per100)} л/100 км", style = MaterialTheme.typography.headlineSmall)
                        if (totals.per100 == null) Text("Средний расход появится после 100 м со скоростью из B0.")
                    }
                }
            }
            item {
                if (!all && current == live) FuelRow("Сейчас", "${fuelNumber(rate, 2)} л/ч")
                FuelRow("В среднем за час", "${fuelNumber(totals.hourly, 2)} л/ч")
                FuelRow("Двигатель работал", duration(totals.runningMs))
                if (totals.pairedMs > 0) {
                    FuelRow("Пробег по скорости ЭБУ", "${fuelNumber(totals.km, 2)} км")
                    FuelRow("Средняя скорость", "${fuelNumber(totals.averageSpeed)} км/ч")
                    FuelRow("На месте", duration(totals.stationaryMs))
                    FuelRow("Потрачено на месте", "${fuelNumber(totals.stationaryLitres, 3)} л")
                }
                if (totals.pairedMs < totals.runningMs) {
                    Text("Со скоростью записано ${duration(totals.pairedMs)}. Для л/100 км учтено ${fuelNumber(totals.pairedLitres, 3)} л за это время.",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        } else item {
            Text("Для расчёта нужны последовательные ответы B1 при работающем двигателе. Включите B0 и B1 в настройках опроса на панели.")
        }
        item {
            TechnicalDetails("fuel-method", "Как считается расход") {
                Text("Оценка по подаче B1[2] и оборотам для пяти цилиндров D27DT. Принята плотность дизтоплива 0,834 кг/л. Требуется сверка по заправкам.")
                Text("Учитываются только записанные интервалы работы двигателя. Паузы и разрывы более 3 с пропускаются. На месте топливо входит в средний расход. Для л/100 км нужны парные значения скорости B0 и подачи B1.")
            }
            TextButton(onClick = onOpenLog) { Text("Открыть архив поездки") }
        }
        if (trips.isNotEmpty()) item { Text("Поездки", style = MaterialTheme.typography.titleMedium) }
        items(trips, key = { it.first }) { (id, trip) ->
            OutlinedCard(onClick = { select(id) }, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text(sessionLabel(id) + if (live == id) " · текущая" else "",
                        color = if (!all && current == id) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    Text("${fuelNumber(trip.litres, 3)} л · ${fuelNumber(trip.per100)} л/100 км",
                        style = MaterialTheme.typography.titleMedium)
                    Text(duration(trip.runningMs) + if (trip.pairedMs > 0) " · ${fuelNumber(trip.km, 2)} км" else " · нет скорости")
                }
            }
        }
    }
}

@Composable
private fun FuelRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontWeight = FontWeight.Medium)
    }
}
