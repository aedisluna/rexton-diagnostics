package dev.rexton.app

import dev.rexton.core.LegacyKwpDecoder
import dev.rexton.core.StartOutcome
import dev.rexton.core.StartSample
import dev.rexton.core.StartStamp
import java.util.Locale
import kotlin.math.round
import org.json.JSONArray
import org.json.JSONObject

internal fun StartReport.toJson(): JSONObject = JSONObject()
    .put("schema_version", 1)
    .put("analysis_version", StartReport.ANALYSIS_VERSION)
    .put("session_id", sessionId)
    .put("app_version", appVersion ?: JSONObject.NULL)
    .put("data_source", dataSource)
    .put("decoder_id", LegacyKwpDecoder.ID)
    .put("valid_rpm_sample_count", rpmSampleCount)
    .put("glow_coverage", glowCoverage?.name ?: JSONObject.NULL)
    .put("attempts", JSONArray(attempts.map { it.toJson() }))

private fun StartReportEntry.toJson(): JSONObject {
    val start = observed.lastZero.stamp
    val transition = observed.transition.stamp
    val bounds = durationBounds?.let { (inner, outer) ->
        JSONObject().put("first_to_last_cranking_sample_seconds", inner.toMillisPrecision())
            .put("last_zero_to_outcome_transition_seconds", outer.toMillisPrecision())
    }
    val drop = baselineVoltage?.let { baseline -> minimumVoltage?.let { baseline - it.value } }
    return JSONObject()
        .put("attempt_id", attemptId)
        .put("connection_epoch", start.epoch ?: JSONObject.NULL)
        .put("outcome", observed.outcome.name)
        .put("outcome_reason", observed.reason.name)
        .put("rpm_event_coverage", if (crankCoverage.count < 2 || observed.outcome == StartOutcome.INDETERMINATE) "PARTIAL" else "OBSERVED")
        .put("last_zero_rpm_before", observed.lastZero.toJson())
        .put("first_positive_rpm", observed.firstPositive.toJson())
        .put("first_running_rpm", observed.firstRunning?.toJson() ?: JSONObject.NULL)
        .put("last_observed_at", observed.lastObserved.stamp.timestamp.toString())
        .put("outcome_observed_at", observed.lastObserved.stamp.timestamp.toString()
            .takeUnless { observed.outcome == StartOutcome.INDETERMINATE } ?: JSONObject.NULL)
        .put("temperature_before", JSONObject().apply {
            temperatures.forEach { (key, value) -> put(key, value?.toJson() ?: JSONObject.NULL) }
        })
        .put("cranking_rpm", JSONObject()
            .put("minimum_observed", observed.cranking.minOfOrNull { it.value } ?: JSONObject.NULL)
            .put("median_observed", crankingMedian ?: JSONObject.NULL)
            .put("maximum_observed", crankingMax ?: JSONObject.NULL)
            .put("duration_bounds", bounds ?: JSONObject.NULL)
            .put("quality", crankCoverage.toJson()))
        .put("voltage", JSONObject()
            .put("source", "OEM_KWP_B0_18")
            .put("baseline_median_observed", baselineVoltage ?: JSONObject.NULL)
            .put("minimum_observed", minimumVoltage?.toJson() ?: JSONObject.NULL)
            .put("baseline_minus_minimum_observed", drop?.toMillisPrecision() ?: JSONObject.NULL)
            .put("baseline_quality", baselineCoverage.toJson())
            .put("attempt_quality", voltageCoverage.toJson()))
        .put("dtc", JSONObject()
            .put("before", dtcBefore?.toJson(start) ?: JSONObject.NULL)
            .put("after", dtcAfter?.toJson(transition) ?: JSONObject.NULL))
        .put("quality_flags", JSONArray(qualityFlags))
}

private fun StartSample.toJson() = JSONObject()
    .put("timestamp", stamp.timestamp.toString())
    .put("connection_epoch", stamp.epoch ?: JSONObject.NULL)
    .put("command_id", commandId ?: JSONObject.NULL)
    .put("value", value)

private fun StartCoverage.toJson() = JSONObject()
    .put("sample_count", count)
    .put("median_interval_seconds", medianInterval?.toMillisPrecision() ?: JSONObject.NULL)
    .put("max_interval_seconds", maxInterval?.toMillisPrecision() ?: JSONObject.NULL)
    .put("gap_count", gaps)
    .put("interval_clock", clock ?: JSONObject.NULL)

private fun StartDtcRead.toJson(reference: StartStamp) = JSONObject()
    .put("timestamp", stamp.timestamp.toString())
    .put("command_id", commandId ?: JSONObject.NULL)
    .put("age_seconds", kotlin.math.abs(stamp.secondsUntil(reference)).toMillisPrecision())
    .put("codes", JSONArray(codes.map {
        JSONObject().put("code", it.code)
            .put("status_hex", it.statusByte?.let { byte -> String.format(Locale.ROOT, "%02X", byte) } ?: JSONObject.NULL)
    }))

private fun Double.toMillisPrecision() = round(this * 1000) / 1000
