package dev.rexton.core

import java.math.BigInteger
import java.time.*

const val SECOND_NS = 1_000_000_000L
const val HOUR_NS = 3600 * SECOND_NS
const val OIL_CALCULATION_VERSION = 1

fun Instant.epochNanos(): Long = Math.addExact(Math.multiplyExact(epochSecond, SECOND_NS), nano.toLong())
fun instantAt(ns: Long): Instant = Instant.ofEpochSecond(0, ns)

/** UTC positions locate the interval. Its measured length need not equal the wall-clock difference. */
data class EngineSpan(val start: Long, val end: Long, val nanos: Long) {
    private fun offset(at: Long): Long = when {
        at <= start -> 0
        at >= end -> nanos
        nanos == end - start -> at - start
        else -> (BigInteger.valueOf(at - start) * BigInteger.valueOf(nanos) /
            BigInteger.valueOf(end - start)).longValueExact()
    }

    fun clip(from: Long, until: Long): EngineSpan? {
        val a = maxOf(start, from)
        val b = minOf(end, until)
        if (a >= b) return null
        val n = offset(b) - offset(a)
        return if (n > 0) EngineSpan(a, b, n) else null
    }
}

/** A single car's UTC coverage. Intersecting copies only contribute their uncovered tail. */
fun unionEngineSpans(spans: List<EngineSpan>): List<EngineSpan> {
    val sorted = spans.sortedWith(compareBy<EngineSpan> { it.start }.thenByDescending { it.end })
    val result = ArrayList<EngineSpan>()
    for (span in sorted) {
        span.clip(result.lastOrNull()?.end ?: Long.MIN_VALUE, Long.MAX_VALUE)?.let(result::add)
    }
    return result
}

data class OilEntry(
    val id: String, val at: Long, val zone: String, val change: Boolean,
    val km: Long? = null, val approximateKm: Boolean = false, val dateOnly: Boolean = false,
    val note: String = "", val targetKm: Long? = null
) {
    fun local(): ZonedDateTime = instantAt(at).atZone(ZoneId.of(zone))
}

data class OilPolicy(val km: Long = 5000, val months: Int = 6, val limitNs: Long? = null) {
    fun validate() {
        require(km in 1..999999999 && months in 1..1200) { "Укажите положительный пробег и срок от 1 до 1200 месяцев." }
        require(limitNs == null || limitNs > 0) { "Укажите положительный лимит часов или оставьте поле пустым." }
    }
}

data class OilBook(
    val entries: List<OilEntry> = emptyList(), val policy: OilPolicy = OilPolicy(),
    val initialTarget: Long? = null
) {
    val lastChange get() = entries.lastOrNull { it.change }
    val odometer get() = entries.lastOrNull { !it.change && it.km != null }

    fun validated(now: Instant): OilBook {
        policy.validate()
        require(initialTarget == null || initialTarget in 1..999999999) { "Укажите отметку от 1 до 999 999 999 км." }
        val sorted = entries.sortedBy { it.at }
        require(sorted.distinctBy { it.id }.size == entries.size) { "Запись уже существует." }
        require(sorted.filter { it.change }.distinctBy { it.at }.size == sorted.count { it.change }) {
            "На это время уже записана замена масла."
        }
        for (entry in sorted) {
            require(entry.at <= now.epochNanos()) { "Дата и время не могут быть в будущем." }
            require(entry.change || entry.km != null) { "Укажите пробег." }
            require(entry.km == null || entry.km in 0..999999999) { "Пробег должен быть от 0 до 999 999 999 км." }
            require(entry.targetKm == null || entry.targetKm in ((entry.km ?: 0L) + 1)..999999999L) {
                "Плановая отметка должна быть больше пробега при замене и не более 999 999 999 км."
            }
        }
        sorted.filter { it.km != null }.zipWithNext { a, b ->
            require(a.km!! <= b.km!! && (a.at != b.at || a.km == b.km)) {
                "Проверьте даты и пробег. ${a.local().toLocalDate()} — ${a.km} км, ${b.local().toLocalDate()} — ${b.km} км."
            }
        }
        return copy(entries = sorted)
    }

    fun put(entry: OilEntry, now: Instant): OilBook =
        copy(entries = entries.filterNot { it.id == entry.id } + entry).validated(now)

    fun remove(id: String) = copy(entries = entries.filterNot { it.id == id })

    fun target(km: Long?): OilBook {
        val current = lastChange ?: return copy(initialTarget = km)
        return copy(entries = entries.map { if (it.id == current.id) it.copy(targetKm = km) else it })
    }
}

data class OilPeriod(val change: OilEntry?, val until: Long?, val first: Long?, val nanos: Long)

data class OilReport(
    val periods: List<OilPeriod>, val remainingKm: Long?, val travelledKm: Long?,
    val targetKm: Long?, val dueDate: LocalDate?, val remainingNs: Long?,
    val reasons: List<String>, val approximateTarget: Boolean, val approximateRemaining: Boolean,
    val approximateTravel: Boolean
) {
    val current get() = periods.last()
}

/** Input spans have already been unioned. The first bucket always precedes the first known change. */
fun OilBook.report(spans: List<EngineSpan>, now: Instant): OilReport {
    val starts = listOf(null) + entries.filter { it.change }
    var cursor = 0
    val periods = starts.mapIndexed { i, change ->
        val until = starts.getOrNull(i + 1)?.at
        val end = until ?: Long.MAX_VALUE
        var first: Long? = null
        var nanos = 0L
        while (cursor < spans.size && spans[cursor].start < end) {
            val span = spans[cursor]
            span.clip(change?.at ?: Long.MIN_VALUE, end)?.let {
                if (first == null) first = it.start
                nanos += it.nanos
            }
            if (span.end > end) break
            cursor++
        }
        OilPeriod(change, until, first, nanos)
    }
    val change = lastChange
    val odo = odometer?.takeIf { change == null || it.at >= change.at }
    val distance = change?.km?.let { start -> odo?.km?.minus(start) }
    val target = if (change == null) initialTarget else change.targetKm ?: change.km?.plus(policy.km)
    val remaining = target?.let { mark -> odo?.km?.let { mark - it } }
    val date = change?.local()?.toLocalDate()?.plusMonths(policy.months.toLong())
    val left = policy.limitNs?.takeIf { change != null && periods.last().first != null }?.minus(periods.last().nanos)
    val reasons = buildList {
        if (remaining != null && remaining <= 0) add("пробег")
        if (date != null && !now.atZone(change.local().zone).toLocalDate().isBefore(date)) add("дата")
        if (left != null && left <= 0) add("моточасы")
    }
    val estimated = change?.approximateKm == true && change.targetKm == null
    return OilReport(periods, remaining, distance, target, date, left, reasons,
        estimated, estimated || odo?.approximateKm == true, change?.approximateKm == true || odo?.approximateKm == true)
}
