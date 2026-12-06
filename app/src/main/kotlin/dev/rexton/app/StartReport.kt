package dev.rexton.app

import dev.rexton.core.ColdGlowCoverage
import dev.rexton.core.Dtc
import dev.rexton.core.ElmReply
import dev.rexton.core.KwpDtcCommand
import dev.rexton.core.KwpDtcParser
import dev.rexton.core.LegacyKwpDecoder
import dev.rexton.core.ObservedStart
import dev.rexton.core.ReplyStatus
import dev.rexton.core.StartAttemptDetector
import dev.rexton.core.StartOutcome
import dev.rexton.core.StartOutcomeReason
import dev.rexton.core.StartSample
import dev.rexton.core.StartStamp
import java.time.Instant
import org.json.JSONObject

internal data class StartReport(
    val sessionId: String,
    val appVersion: String?,
    val dataSource: String,
    val rpmSampleCount: Int,
    val attempts: List<StartReportEntry>,
    val glowCoverage: ColdGlowCoverage?
) {
    companion object {
        const val ANALYSIS_VERSION = "1"
        internal val eventTypes = setOf("session_start", "kwp_poll_end", "incomplete_record", "timeline_marker", "kwp_reading",
            "dtc_result", "cold_start_begin", "kwp_cold_b2_sample")

        fun read(id: String, source: ((JSONObject) -> Unit) -> Unit): StartReport {
            var appVersion: String? = null
            var dataSource = "unknown"
            var rpmCount = 0
            var glowCoverage: ColdGlowCoverage? = null
            val detected = mutableListOf<ObservedStart>()
            val detector = StartAttemptDetector(detected::add)
            val samples = mutableMapOf<String, MutableList<StartSample>>()
            val reads = mutableListOf<StartDtcRead>()
            val contextMetrics = setOf("voltage", "coolant", "fuel", "intake_air")
            source { row ->
                when (row.optString("type")) {
                    "session_start" -> {
                        appVersion = row.opt("app_version") as? String
                        dataSource = row.optString("data_source", "unknown")
                    }
                    "cold_start_begin" -> {
                        if (glowCoverage != ColdGlowCoverage.PARTIAL_FROM_FIRST_B2 && row.has("b2_research")) {
                            glowCoverage = if (row.optBoolean("b2_research")) ColdGlowCoverage.NO_VALID_B2
                                else ColdGlowCoverage.NOT_REQUESTED
                        }
                    }
                    "kwp_cold_b2_sample" -> glowCoverage = ColdGlowCoverage.PARTIAL_FROM_FIRST_B2
                    "kwp_poll_end" -> detector.interrupt(StartOutcomeReason.POLLING_ENDED)
                    "incomplete_record" -> detector.interrupt()
                    "timeline_marker" -> if (row.optString("marker_kind") in interruptionMarkers) detector.interrupt()
                    "kwp_reading" -> {
                        when (val metric = row.optString("metric_id")) {
                            "rpm" -> {
                                val sample = row.oemSample(nonNegative = true)
                                if (sample == null) detector.interrupt() else {
                                    rpmCount++
                                    detector.record(sample)
                                }
                            }
                            in contextMetrics -> row.oemSample(nonNegative = metric == "voltage")?.let {
                                samples.getOrPut(metric, ::mutableListOf).add(it)
                            }
                        }
                    }
                    "dtc_result" -> row.verifiedDtcRead()?.let(reads::add)
                }
            }
            detector.finish()
            val attempts = detected.mapIndexed { index, start ->
                val baseline = start.lastZero.stamp
                val end = start.transition.stamp
                val next = detected.getOrNull(index + 1)?.lastZero?.stamp
                val voltage = samples["voltage"].orEmpty()
                val beforeVoltage = voltage.inWindow(baseline, -2.0, 0.0)
                val attemptVoltage = voltage.inWindow(baseline, 0.0, baseline.secondsUntil(end))
                    .filter { baseline.secondsUntil(it.stamp) > 0 }
                val temperature = contextMetrics.filterNot { it == "voltage" }.associateWith { metric ->
                    samples[metric].orEmpty().inWindow(baseline, -15.0, 0.0).lastOrNull()
                }
                val before = reads.lastOrNull { it.stamp.epoch == baseline.epoch && it.stamp.secondsUntil(baseline) >= 0 }
                val after = if (start.outcome == StartOutcome.INDETERMINATE) null else reads.firstOrNull {
                    it.stamp.epoch == end.epoch && end.secondsUntil(it.stamp) in 0.0..60.0 &&
                        (next == null || next.epoch != it.stamp.epoch || it.stamp.secondsUntil(next) > 0)
                }
                StartReportEntry(
                    "$id:${index + 1}", start, temperature, beforeVoltage.map { it.value }.median(),
                    attemptVoltage.minByOrNull { it.value }, StartCoverage.of(beforeVoltage),
                    StartCoverage.of(attemptVoltage), StartCoverage.of(start.cranking), before, after
                )
            }
            return StartReport(id, appVersion, dataSource, rpmCount, attempts, glowCoverage)
        }

        private val interruptionMarkers = setOf("connection_lost", "ecu_no_data", "reconnect_attempt")
    }
}

internal data class StartReportEntry(
    val attemptId: String,
    val observed: ObservedStart,
    val temperatures: Map<String, StartSample?>,
    val baselineVoltage: Double?,
    val minimumVoltage: StartSample?,
    val baselineCoverage: StartCoverage,
    val voltageCoverage: StartCoverage,
    val crankCoverage: StartCoverage,
    val dtcBefore: StartDtcRead?,
    val dtcAfter: StartDtcRead?
) {
    val crankingMedian = observed.cranking.map { it.value }.median()
    val crankingMax = observed.cranking.maxOfOrNull { it.value }
    val durationBounds = observed.cranking.takeIf {
        it.isNotEmpty() && observed.outcome != StartOutcome.INDETERMINATE
    }?.let {
        it.first().stamp.secondsUntil(it.last().stamp) to
            observed.lastZero.stamp.secondsUntil(observed.transition.stamp)
    }
    val qualityFlags = buildList {
        if (baselineCoverage.count == 0) add("NO_PRE_START_VOLTAGE_BASELINE")
        if (voltageCoverage.count < 2) add("LOW_VOLTAGE_SAMPLE_COUNT")
        if (crankCoverage.count < 2) add("LOW_CRANKING_SAMPLE_COUNT")
        if (observed.outcome == StartOutcome.INDETERMINATE) add(observed.reason.name)
    }
}

internal data class StartCoverage(
    val count: Int,
    val medianInterval: Double?,
    val maxInterval: Double?,
    val gaps: Int,
    val clock: String?
) {
    companion object {
        fun of(samples: List<StartSample>): StartCoverage {
            val pairs = samples.zipWithNext()
            val intervals = pairs.map { (a, b) -> a.stamp.secondsUntil(b.stamp) }
            val positive = intervals.filter { it > 0 }
            val clocks = pairs.map { (a, b) ->
                if (a.stamp.sharesMonotonicClock(b.stamp)) "monotonic" else "wall_clock"
            }.toSet()
            return StartCoverage(samples.size, positive.median(), positive.maxOrNull(),
                intervals.count { it <= 0 || it > StartAttemptDetector.MAX_GAP_SECONDS },
                if (clocks.size > 1) "mixed" else clocks.firstOrNull())
        }
    }
}

internal data class StartDtcRead(val stamp: StartStamp, val commandId: Long?, val codes: List<Dtc>)

private fun List<StartSample>.inWindow(reference: StartStamp, lower: Double, upper: Double): List<StartSample> =
    filter { it.stamp.epoch == reference.epoch && reference.secondsUntil(it.stamp) in lower..upper }

private fun List<Double>.median(): Double? {
    if (isEmpty()) return null
    val values = sorted()
    return (values[(size - 1) / 2] + values[size / 2]) / 2.0
}

private fun JSONObject.startStamp(): StartStamp? {
    val raw = (opt("response_received_at") as? String)?.takeIf(String::isNotEmpty) ?: opt("timestamp") as? String
    val at = raw?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
    return StartStamp(at, integer("connection_epoch"), integer("response_received_monotonic_ns"))
}

private fun JSONObject.integer(key: String): Long? = when (val value = opt(key)) {
    is Long -> value
    is Int -> value.toLong()
    else -> null
}

private fun JSONObject.oemSample(nonNegative: Boolean): StartSample? {
    if (optString("decoder_id") != LegacyKwpDecoder.ID || optString("status") != "CANDIDATE_VALUE" ||
        (has("measurement_source") && opt("measurement_source") != "OEM_KWP")) return null
    val value = (opt("value") as? Number)?.toDouble()?.takeIf { it.isFinite() && (!nonNegative || it >= 0) } ?: return null
    return StartSample(startStamp() ?: return null, value, integer("command_id"))
}

private fun JSONObject.verifiedDtcRead(): StartDtcRead? {
    if (optString("status") != "LIST_RECEIVED" || optString("command") != KwpDtcCommand.READ.wire) return null
    val stamp = startStamp() ?: return null
    val raw = opt("raw_hex") as? String ?: return null
    val command = integer("command_id")
    val read = KwpDtcParser.read(ElmReply(KwpDtcCommand.READ, raw, ReplyStatus.OK, 1, command ?: 0))
    val distinctLists = read.frames.map { it.payload }.filterNot { it == listOf(0x7F, 0x18, 0x78) }.distinct()
    if (!read.valid || distinctLists.size != 1) return null
    return StartDtcRead(stamp, command, read.codes.sortedWith(compareBy(Dtc::code, Dtc::statusByte)))
}
