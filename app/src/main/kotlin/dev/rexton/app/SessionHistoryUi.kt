package dev.rexton.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.rexton.core.EngineStateCandidate
import dev.rexton.core.KwpResearchProfile
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CancellationException

private val primaryGraphs = setOf("rpm", "voltage", KwpResearchProfile.ACTUAL_RAIL, KwpResearchProfile.TARGET_RAIL)

@Composable
internal fun SessionHistoryDialog(id: String, m: DiagnosticsViewModel, initialFocus: Long? = null,
    initialEventKey: String? = null, focusLabel: String? = null, onDismiss: () -> Unit) {
    var rangeStart by rememberSaveable(id) { mutableStateOf<Long?>(null) }
    var rangeEnd by rememberSaveable(id) { mutableStateOf<Long?>(null) }
    var focus by rememberSaveable(id) { mutableStateOf(initialFocus) }
    var selectedKey by rememberSaveable(id) { mutableStateOf(initialEventKey) }
    var selectedSeries by rememberSaveable(id) { mutableStateOf<List<String>?>(null) }
    var reload by remember(id) { mutableIntStateOf(0) }
    var history by remember(id) { mutableStateOf<SessionHistory?>(null) }
    var overview by remember(id) { mutableStateOf<SessionHistory?>(null) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    var loading by remember(id) { mutableStateOf(true) }
    val requested = rangeStart?.let { start -> rangeEnd?.let { HistoryViewport(start, it) } }

    fun moveTo(view: HistoryViewport?) {
        rangeStart = view?.start
        rangeEnd = view?.end
        focus = null
    }

    LaunchedEffect(id, requested, focus, reload) {
        loading = true
        error = null
        try {
            val whole = requested == null && focus == null
            val cached = overview
            history = when {
                whole && cached != null -> cached
                focus == null && requested != null && requested.span > SessionHistory.WINDOW_MS && cached?.aggregated == true ->
                    cached.cropOverview(requested)
                else -> m.loadHistory(id, null, focus, whole = whole, viewport = requested).also {
                    if (whole) overview = it
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            history = null
            error = e.message ?: "Не удалось прочитать запись"
        } finally {
            loading = false
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(painterResource(R.drawable.ic_back), "Закрыть графики") }
                    Text("Графики", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = { overview = null; reload++ }, enabled = !loading) { Text("Обновить") }
                }
                if (loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Читаем журнал…", style = MaterialTheme.typography.bodySmall)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                history?.let { h ->
                    val all = HistoryViewport(h.first, h.last)
                    val view = HistoryViewport(h.start, h.end)
                    val seriesOptions = if (h.series.any { it.id == KwpResearchProfile.TARGET_RAIL })
                        h.series.filter { it.id != "rail_pressure" } else h.series
                    val available = seriesOptions.map { it.id }
                    val defaults = available.filter { it in primaryGraphs }.ifEmpty { available.take(3) }
                    val active = selectedSeries ?: defaults
                    val visibleEvents = remember(h.events) { h.events.filter { it.kind != "dtc_watch_start" } }
                    val isOverview = view == all
                    val source = when (h.dataSource) {
                        "vehicle" -> "Автомобиль"
                        "synthetic" -> "Симулятор"
                        "recording" -> "Воспроизведение"
                        else -> "Источник неизвестен"
                    }
                    Text("$source · ${if (isOverview) "Вся запись" else "Участок записи"}",
                        style = MaterialTheme.typography.labelMedium)
                    Text("${chartTime(h.start)} — ${chartTime(h.end)}")
                    if (h.aggregated) Text("Обзор сохраняет минимумы и максимумы каждого интервала.",
                        style = MaterialTheme.typography.bodySmall)
                    if (h.limited) Text("В окне достигнут лимит точек или событий.", color = MaterialTheme.colorScheme.tertiary)
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        item {
                            HistoryNavigation(all, view, loading, onChange = ::moveTo)
                        }
                        if (available.isNotEmpty()) item {
                            TechnicalDetails("history-series-$id", "Выбрать графики (${active.count { it in available }})") {
                                ActionGroup {
                                    TextButton(onClick = { selectedSeries = null }) { Text("Основные") }
                                    TextButton(onClick = { selectedSeries = ArrayList(available) }) { Text("Все") }
                                }
                                ActionGroup {
                                    seriesOptions.forEach { series ->
                                        FilterChip(selected = series.id in active, onClick = {
                                            selectedSeries = ArrayList(if (series.id in active) active - series.id else active + series.id)
                                        }, label = { Text(series.title) })
                                    }
                                }
                            }
                        }
                        if (visibleEvents.any { it.engineState != null }) item {
                            EngineStateLegend()
                        }
                        item {
                            TechnicalDetails("history-events-$id", "События (${visibleEvents.size})") {
                                var shown by remember(h.start, h.end) { mutableIntStateOf(32) }
                                if (visibleEvents.isEmpty()) Text("В этом окне нет событий", style = MaterialTheme.typography.bodySmall)
                                visibleEvents.take(shown).forEach { event ->
                                    TextButton(onClick = {
                                        focus = event.time
                                        selectedKey = event.key
                                    }, enabled = !loading) {
                                        val mark = event.engineState?.let { "${it.markerSymbol()} " }.orEmpty()
                                        Text("${chartTime(event.time)} · $mark${event.title}",
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                                if (shown < visibleEvents.size) TextButton(onClick = { shown += 32 }) { Text("Ещё события") }
                            }
                        }
                        val selected = visibleEvents.firstOrNull { it.key == selectedKey }
                        if (!loading && focus != null && !h.aggregated && selected != null) item { EventComparisonPanel(h, selected) }
                        val attemptFocus = focus?.takeIf { selectedKey == null && focusLabel != null }
                        if (attemptFocus != null) item { Text("${chartTime(attemptFocus)} · $focusLabel") }
                        val displayed = seriesOptions.filter { it.id in active }
                        if (displayed.isEmpty()) item {
                            Text(if (h.series.isEmpty()) "В этом окне нет показателей K-line" else "Выбери параметры для графика.")
                        }
                        items(displayed, key = { it.id }) { series ->
                            HistoryPlot(series, h, visibleEvents, selectedKey, attemptFocus,
                                isolate = if (displayed.size > 1) { { selectedSeries = arrayListOf(series.id) } } else null)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryNavigation(all: HistoryViewport, view: HistoryViewport, loading: Boolean,
    onChange: (HistoryViewport?) -> Unit) {
    if (all.span <= 0) return
    ActionGroup {
        OutlinedButton(onClick = { onChange(view.zoom(0.5, all)) }, enabled = !loading && view.span > minOf(2_000, all.span)) {
            Text("Приблизить")
        }
        TextButton(onClick = { onChange(view.zoom(2.0, all)) }, enabled = !loading && view != all) { Text("Отдалить") }
        TextButton(onClick = { onChange(null) }, enabled = !loading && view != all) { Text("Вся запись") }
    }
    if (view == all) return
    ActionGroup {
        TextButton(onClick = { onChange(view.move(-view.span / 2, all)) }, enabled = !loading && view.start > all.start) { Text("Раньше") }
        TextButton(onClick = { onChange(view.move(view.span / 2, all)) }, enabled = !loading && view.end < all.end) { Text("Позже") }
    }
    val travel = all.span - view.span
    var position by remember(all, view) { mutableFloatStateOf(((view.start - all.start).toDouble() / travel).toFloat()) }
    Slider(value = position, onValueChange = { position = it }, enabled = !loading,
        onValueChangeFinished = { onChange(view.move(all.start + (position * travel).toLong() - view.start, all)) })
}

private fun chartTime(at: Long): String = displayTime(Instant.ofEpochMilli(at).toString())

@Composable
private fun EngineStateLegend() {
    val colors = MaterialTheme.colorScheme
    Column {
        Text("Состояния двигателя · кандидат B1[33]", style = MaterialTheme.typography.labelMedium)
        ActionGroup {
            EngineStateCandidate.entries.filter { it != EngineStateCandidate.UNKNOWN }.forEach { state ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(state.markerSymbol(), color = colors.engineStateColor(state))
                    Text(state.name, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

private fun EngineStateCandidate.markerSymbol(): String = when (this) {
    EngineStateCandidate.STOPPED -> "■"
    EngineStateCandidate.CRANKING -> "▲"
    EngineStateCandidate.RUNNING -> "●"
    EngineStateCandidate.STOPPING -> "◆"
    EngineStateCandidate.UNKNOWN -> ""
}

private fun ColorScheme.engineStateColor(state: EngineStateCandidate): Color = when (state) {
    EngineStateCandidate.STOPPED -> outline
    EngineStateCandidate.CRANKING -> error
    EngineStateCandidate.RUNNING -> primary
    EngineStateCandidate.STOPPING -> tertiary
    EngineStateCandidate.UNKNOWN -> outline
}

private fun DrawScope.drawEngineMarker(state: EngineStateCandidate, color: Color, x: Float) {
    val radius = 4.dp.toPx()
    val center = Offset(x.coerceIn(radius, maxOf(radius, size.width - radius)), radius)
    when (state) {
        EngineStateCandidate.STOPPED -> drawRect(color, Offset(center.x - radius, 0f), Size(radius * 2, radius * 2))
        EngineStateCandidate.RUNNING -> drawCircle(color, radius, center)
        EngineStateCandidate.CRANKING, EngineStateCandidate.STOPPING -> drawPath(Path().apply {
            moveTo(center.x, 0f)
            if (state == EngineStateCandidate.STOPPING) {
                lineTo(center.x + radius, radius)
                lineTo(center.x, radius * 2)
                lineTo(center.x - radius, radius)
            } else {
                lineTo(center.x + radius, radius * 2)
                lineTo(center.x - radius, radius * 2)
            }
            close()
        }, color)
        EngineStateCandidate.UNKNOWN -> Unit
    }
}

@Composable
private fun HistoryPlot(series:HistorySeries,h:SessionHistory,events:List<HistoryEvent>,
    selectedKey:String?,focus:Long?,isolate:(()->Unit)?) {
    val values=series.points.mapNotNull{it.value}
    val low=values.minOrNull();val high=values.maxOrNull()
    val color=MaterialTheme.colorScheme.primary
    val colors=MaterialTheme.colorScheme
    val eventColor=colors.tertiary.copy(alpha=.7f)
    Column(Modifier.fillMaxWidth().padding(vertical=8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(series.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (isolate != null) TextButton(onClick = isolate) { Text("Только этот") }
        }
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
                events.forEach { event ->
                    val selected = event.key == selectedKey
                    val marker = event.engineState?.let(colors::engineStateColor) ?: eventColor
                    val at = x(event.time)
                    drawLine(marker.copy(alpha = if (selected) 0.95f else 0.65f), Offset(at, 0f),
                        Offset(at, size.height), (if (selected) 2.dp else 1.dp).toPx())
                }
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
                events.forEach { event ->
                    event.engineState?.let { drawEngineMarker(it, colors.engineStateColor(it), x(event.time)) }
                }
            }
        }
        HorizontalDivider(Modifier.padding(top=8.dp))
    }
}
