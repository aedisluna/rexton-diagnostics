package dev.rexton.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rexton.core.*
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.UUID

private val dateFormat = DateTimeFormatter.ofPattern("dd.MM.uuuu").withResolverStyle(ResolverStyle.STRICT)
private val timeFormat = DateTimeFormatter.ofPattern("HH:mm").withResolverStyle(ResolverStyle.STRICT)
private const val noData = "Нет данных"
private fun Long.km(approx: Boolean = false) =
    (if (approx) "≈ " else "") + String.format(Locale.forLanguageTag("ru"), "%,d км", this)
private fun OilEntry.mileage() = km?.km(approximateKm) ?: noData
private fun OilEntry.whenText(): String {
    val local = local()
    return local.format(dateFormat) + if (dateOnly) " (≈ начало дня)" else " в " + local.format(timeFormat)
}

internal fun engineTime(ns: Long): String {
    val seconds = ns / SECOND_NS
    return when {
        ns < SECOND_NS -> "< 1 с"
        seconds < 3600 -> "${seconds / 60} мин ${seconds % 60} с"
        else -> "${seconds / 3600} ч ${seconds / 60 % 60} мин"
    }
}

private fun OilPeriod.duration() = if (first == null) noData else
    (if (change?.dateOnly == true) "≈ " else "") + engineTime(nanos)

@Composable
private fun oilReport(state: OilState): OilReport {
    val context = LocalContext.current
    var now by remember { mutableStateOf(Instant.now()) }
    LifecycleResumeEffect(context) {
        now = Instant.now()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { now = Instant.now() }
        }
        val filter = IntentFilter(Intent.ACTION_DATE_CHANGED).apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_TIME_TICK)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        onPauseOrDispose { context.unregisterReceiver(receiver) }
    }
    return remember(state.book, state.spans, now) { state.book.report(state.spans, now) }
}

@Composable
internal fun OilRow(model: DiagnosticsViewModel, open: () -> Unit) {
    val state by model.oil.state.collectAsStateWithLifecycle()
    val report = oilReport(state)
    val current = report.current
    val text = when {
        !state.bookReadable && state.error != null -> "Ошибка журнала"
        state.busy && current.first == null -> "Обработка записей…"
        current.first == null -> noData
        current.change == null -> "с начала записей ${current.duration()}"
        else -> "учтено ${current.duration()}"
    }
    Column(Modifier.padding(horizontal = 16.dp)) {
        ActionRow("Масло · $text", open, detail = if (report.reasons.isEmpty()) null else "Пора заменить масло и фильтр")
    }
}

@Composable
internal fun OilScreen(model: DiagnosticsViewModel, onImport: () -> Unit) {
    val repo = model.oil
    val state by repo.state.collectAsStateWithLifecycle()
    val book = state.book
    val report = oilReport(state)
    val current = report.current
    val change = current.change
    var form by rememberSaveable { mutableStateOf<String?>(null) }
    var editId by rememberSaveable { mutableStateOf<String?>(null) }
    fun open(kind: String, id: String? = null) { editId = id; form = kind }
    if (form != null && state.bookReadable) {
        OilForm(repo, book, state.spans, form!!, book.entries.find { it.id == editId }) { form = null }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (state.busy) item {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("Обработка журналов…", style = MaterialTheme.typography.bodySmall)
        }
        state.error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
        if (!state.bookReadable) return@LazyColumn
        item {
            Text(if (change == null) "Учтено с начала записей" else "Учтено после замены",
                style = MaterialTheme.typography.titleMedium)
            Text(current.duration(), style = MaterialTheme.typography.displaySmall, color = MaterialTheme.colorScheme.primary)
            current.first?.let {
                val zone = change?.zone?.let(ZoneId::of) ?: ZoneId.systemDefault()
                Text("По записям OBD с ${instantAt(it).atZone(zone).format(dateFormat)}")
            }
            Text("Поездки без подключения и паузы связи не учтены.", style = MaterialTheme.typography.bodySmall)
            if (change == null) Text("Без даты замены нельзя отнести это время к текущему маслу.",
                style = MaterialTheme.typography.bodySmall)
        }
        if (report.reasons.isNotEmpty()) item {
            Text("Пора заменить масло и фильтр", color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.titleLarge)
            Text("Причина: " + report.reasons.joinToString())
        }
        item {
            if (change != null) {
                Text("Последняя замена", style = MaterialTheme.typography.titleMedium)
                ActionRow(change.whenText(), { open("change", change.id) }, detail = "Пробег при замене: ${change.mileage()}")
                if (change.note.isNotBlank()) Text(change.note)
                Text("После замены: " + (report.travelledKm?.km(report.approximateTravel) ?: noData))
            }
            val odo = book.odometer?.takeIf { change == null || it.at >= change.at }
            ActionRow("Текущий пробег", { open("odo") },
                detail = if (odo == null) "Указать пробег" else "${odo.mileage()} на ${odo.whenText()}")
            Button(onClick = { open("change") }) {
                Text(if (change == null) "Указать последнюю замену" else "Заменил масло")
            }
        }
        item {
            Text("Следующая замена масла и фильтра", style = MaterialTheme.typography.titleMedium)
            val remaining = report.remainingKm
            Text(when {
                remaining == null -> "По пробегу: $noData"
                remaining < 0 -> "Пробег превышен на ${(-remaining).km(report.approximateRemaining)}"
                else -> "Осталось ${remaining.km(report.approximateRemaining)}"
            })
            Text("По дате: " + (report.dueDate?.format(dateFormat) ?: noData))
            book.policy.limitNs?.let {
                val left = report.remainingNs
                val value = if (left == null) noData else if (left <= 0) "0 мин" else engineTime(left)
                Text("Осталось по моточасам: " + (if (left != null && change?.dateOnly == true) "≈ " else "") + value)
            }
            ActionRow("Плановая отметка", { open("target") },
                detail = report.targetKm?.km(report.approximateTarget) ?: "Задать пробег для замены")
            ActionRow("Интервалы замены", { open("policy") },
                detail = "${book.policy.km.km()} или ${book.policy.months} мес." +
                    (book.policy.limitNs?.let { " или ${engineTime(it)}" } ?: " Без лимита часов"))
        }
        item {
            TechnicalDetails("oil-journals", "Записи OBD и пересчёт") {
                Text("Импортируйте журналы только этого автомобиля. Повторно открытые интервалы не суммируются.")
                TextButton(onClick = onImport, enabled = !state.busy) { Text("Импортировать журнал или ZIP") }
                TextButton(onClick = repo::rescan, enabled = !state.busy) { Text("Пересчитать местные записи") }
            }
            state.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            state.warnings.forEach { Text(it, color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall) }
        }
        if (book.entries.isNotEmpty()) {
            item { Text("История", style = MaterialTheme.typography.titleMedium) }
            items(book.entries.asReversed(), key = { it.id }) { entry ->
                val period = report.periods.find { it.change?.id == entry.id }
                val label = if (entry.change) "Замена масла" else "Одометр"
                val detail = listOfNotNull(entry.mileage(), period?.duration(),
                    entry.note.takeIf(String::isNotBlank)).joinToString("\n")
                ActionRow("$label ${entry.whenText()}", { open(if (entry.change) "change" else "odo", entry.id) }, detail = detail)
            }
            if (change != null && report.periods.first().first != null) item {
                Text("До первой замены в журнале: ${report.periods.first().duration()}")
            }
        }
    }
}

private fun parseKm(text: String): Long? {
    if (text.isBlank()) return null
    return text.filterNot(Char::isWhitespace).toLongOrNull() ?: error("Введите целое число километров.")
}

internal fun oilMoment(date: String, time: String, dateOnly: Boolean, zone: ZoneId): Long {
    val day = runCatching { LocalDate.parse(date.trim(), dateFormat) }.getOrNull()
        ?: error("Укажите дату в формате ДД.ММ.ГГГГ.")
    val local = if (dateOnly) day.atStartOfDay(zone) else {
        val clock = runCatching { LocalTime.parse(time.trim(), timeFormat) }.getOrNull() ?: error("Укажите время в формате ЧЧ:ММ.")
        val value = day.atTime(clock)
        require(zone.rules.getValidOffsets(value).isNotEmpty()) { "Такого местного времени нет. Проверьте перевод часов." }
        value.atZone(zone)
    }
    return runCatching { local.toInstant().epochNanos() }.getOrNull() ?: error("Проверьте год.")
}

@Composable
private fun OilForm(repo: OilRepository, book: OilBook, spans: List<EngineSpan>,
                    kind: String, entry: OilEntry?, close: () -> Unit) {
    val change = kind == "change"
    val zone = rememberSaveable { entry?.zone ?: ZoneId.systemDefault().id }
    val initial = remember { entry?.local() ?: ZonedDateTime.now(ZoneId.of(zone)) }
    val id = rememberSaveable { entry?.id ?: UUID.randomUUID().toString() }
    var date by rememberSaveable { mutableStateOf(initial.format(dateFormat)) }
    var time by rememberSaveable { mutableStateOf(initial.format(timeFormat)) }
    var dateOnly by rememberSaveable { mutableStateOf(entry?.dateOnly ?: false) }
    var km by rememberSaveable { mutableStateOf(entry?.km?.toString().orEmpty()) }
    var approximate by rememberSaveable { mutableStateOf(entry?.approximateKm ?: false) }
    var note by rememberSaveable { mutableStateOf(entry?.note.orEmpty()) }
    var target by rememberSaveable { mutableStateOf((if (book.lastChange == null) book.initialTarget else book.lastChange?.targetKm)?.toString().orEmpty()) }
    var distance by rememberSaveable { mutableStateOf(book.policy.km.toString()) }
    var months by rememberSaveable { mutableStateOf(book.policy.months.toString()) }
    var hours by rememberSaveable { mutableStateOf(book.policy.limitNs?.let {
        BigDecimal.valueOf(it).divide(BigDecimal.valueOf(HOUR_NS)).stripTrailingZeros().toPlainString()
    }.orEmpty()) }
    var custom by rememberSaveable { mutableStateOf(distance to months !in listOf("5000" to "6", "10000" to "12")) }
    var proposal by remember { mutableStateOf<OilBook?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    BackHandler { if (!saving) close() }
    fun submit(next: OilBook) {
        if (saving) return
        saving = true
        scope.launch {
            val failure = repo.save(next)
            if (failure == null) close() else {
                saving = false
                proposal = null
                errorText = failure
            }
        }
    }
    fun prepare() {
        try {
            val now = Instant.now()
            val next = when (kind) {
                "policy" -> {
                    val limit = if (hours.isBlank()) null else runCatching {
                        val number = BigDecimal(hours.trim().replace(',', '.'))
                        require(number.scale() in 0..6)
                        number.multiply(BigDecimal.valueOf(HOUR_NS)).longValueExact()
                    }.getOrNull() ?: error("Введите часы числом, например 180 или 12,5.")
                    book.copy(policy = OilPolicy(parseKm(distance) ?: 0L, months.toIntOrNull() ?: 0, limit))
                }
                "target" -> book.target(parseKm(target))
                else -> {
                    val at = oilMoment(date, time, dateOnly, ZoneId.of(zone))
                    val mileage = parseKm(km)
                    book.put(OilEntry(id, at, zone, change, mileage, mileage != null && approximate,
                        dateOnly, note.trim(), entry?.targetKm), now)
                }
            }.validated(now)
            if (change) { deleting = false; proposal = next } else submit(next)
        } catch (e: Exception) { errorText = e.message ?: "Проверьте введённые данные" }
    }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (kind) {
            "policy" -> {
                Text("Интервалы замены", style = MaterialTheme.typography.titleLarge)
                ChoiceOption("Тяжёлые условия (5 000 км или 6 мес.)", !custom && distance == "5000") {
                    custom = false; distance = "5000"; months = "6"
                }
                ChoiceOption("Обычные (10 000 км или 12 мес.)", !custom && distance == "10000") {
                    custom = false; distance = "10000"; months = "12"
                }
                ChoiceOption("Свой интервал", custom) { custom = true }
                if (custom) {
                    OilField("Пробег, км", distance, KeyboardType.Number) { distance = it }
                    OilField("Месяцы", months, KeyboardType.Number) { months = it }
                }
                OilField("Лимит моточасов", hours, KeyboardType.Decimal) { hours = it }
                Text("Лимит часов задаёте вы. Оставьте поле пустым, чтобы отключить его. Срок наступит по первому из условий.")
            }
            "target" -> {
                OilField("Плановая отметка, км", target, KeyboardType.Number) { target = it }
                Text("Действует до следующей замены вместо расчётного пробега. Очистите поле для возврата к расчёту.")
            }
            else -> {
                Text(if (change) "Замена масла и фильтра" else "Показание одометра", style = MaterialTheme.typography.titleLarge)
                OilField("Дата (ДД.ММ.ГГГГ)", date) { date = it }
                if (!dateOnly) OilField("Время (ЧЧ:ММ)", time) { time = it }
                ToggleSetting("Известна только дата", dateOnly) { dateOnly = it }
                Text(if (dateOnly) "Приблизительно на начало дня ($zone)" else "Местное время ($zone)",
                    style = MaterialTheme.typography.bodySmall)
                OilField(if (change) "Пробег, км (если известен)" else "Пробег, км", km, KeyboardType.Number) { km = it }
                ToggleSetting("Примерный пробег", approximate) { approximate = it }
                if (change) OilField("Заметка", note) { note = it }
            }
        }
        errorText?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        ActionGroup {
            Button(onClick = { prepare() }, enabled = !saving) { Text(if (change) "Проверить замену" else "Сохранить") }
            TextButton(onClick = close, enabled = !saving) { Text("Отмена") }
        }
        if (entry != null) TextButton(onClick = { deleting = true; proposal = book.remove(id) }, enabled = !saving) {
            Text("Удалить ошибочную запись", color = MaterialTheme.colorScheme.error)
        }
    }
    proposal?.let { next ->
        val report = next.report(spans, Instant.now())
        val item = if (deleting) entry else next.entries.find { it.id == id }
        AlertDialog(onDismissRequest = { if (!saving) proposal = null },
            title = { Text(if (deleting) "Удалить запись?" else "Сохранить замену?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item?.let { Text(it.whenText() + "\n" + it.mileage()) }
                    if (deleting) Text("Периоды будут пересчитаны. Записи OBD сохранятся.")
                    else {
                        val before = report.periods.firstOrNull { it.until == item?.at }
                        before?.let {
                            val label = it.change?.whenText()?.let { start -> "Период с $start" } ?: "До первой замены"
                            Text("В истории останется\n$label — ${it.duration()}")
                        }
                        if (entry == null && next.lastChange?.id == id &&
                            (book.lastChange?.targetKm ?: book.initialTarget) != null) {
                            Text("Разовая отметка пробега не переносится.")
                        }
                    }
                    Text(if (next.lastChange == null) "Дата последней замены не задана."
                        else "После последней замены: ${report.current.duration()}")
                }
            },
            confirmButton = { TextButton(onClick = { submit(next) }, enabled = !saving) { Text(if (deleting) "Удалить" else "Подтвердить") } },
            dismissButton = { TextButton(onClick = { proposal = null }, enabled = !saving) { Text("Отмена") } })
    }
}

@Composable
private fun OilField(label: String, text: String, keyboard: KeyboardType = KeyboardType.Text, set: (String) -> Unit) {
    OutlinedTextField(text, { set(it.take(200)) }, Modifier.fillMaxWidth(), label = { Text(label) },
        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = keyboard))
}
