package dev.rexton.app

import dev.rexton.core.KwpReading
import java.util.Locale

// A compact tile must not resurrect stale/invalid numbers or turn missing data into zero.
internal fun kwpTileValue(reading: KwpReading, connected: Boolean, recordingPlayback: Boolean = false): Double? =
    reading.value.takeIf { (connected || recordingPlayback) && reading.status=="CANDIDATE_VALUE" }

internal data class KwpDashboardSummary(val status: String, val detail: String? = null)

internal fun kwpDashboardSummary(state: DiagnosticState): KwpDashboardSummary = when {
    state.dataSource == "recording" -> KwpDashboardSummary("Запись поездки", lastKwpReading(state.kwpReadings))
    state.reconnecting -> KwpDashboardSummary("Восстановление связи…")
    !state.connected -> KwpDashboardSummary("Нет соединения")
    state.ecuRecovering -> KwpDashboardSummary("Восстановление ответа ECU…")
    state.polling -> KwpDashboardSummary(
        if (state.recording != null) "Опрос идёт · запись включена" else "Опрос идёт",
        state.kwpCycleMs?.takeIf { it.isFinite() && it > 0 }?.let {
            String.format(Locale.getDefault(), "%.2f Гц · %.0f мс", 1000.0 / it, it)
        } ?: "Ожидание цикла…",
    )
    state.busy || state.legacyRunning -> KwpDashboardSummary("Диагностика выполняется")
    kwpStatusNeedsAttention(state) -> KwpDashboardSummary("Опрос остановлен", lastKwpReading(state.kwpReadings))
    state.engineStopAutoPaused -> KwpDashboardSummary("Автопауза после остановки двигателя", lastKwpReading(state.kwpReadings))
    else -> KwpDashboardSummary("Опрос на паузе", lastKwpReading(state.kwpReadings))
}

private fun lastKwpReading(readings: List<KwpReading>): String? = readings.asSequence()
    .filter { it.status == "CANDIDATE_VALUE" && it.value?.isFinite() == true }
    .maxOfOrNull { it.updated }
    ?.let { "Последнее показание · ${displayTime(it)}" }
