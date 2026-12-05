package dev.rexton.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import dev.rexton.core.*
import dev.rexton.transport.*

data class Reading(val ecu: String?, val pid: Int, val title: String, val value: Double?, val unit: String, val status: String, val updated: String)
data class Support(val ecu: String?, val base: Int, val supported: Set<Int>)
data class LocalDiscoveryProgress(
    val id: String,
    val plan: KwpExplorerPlan,
    val end: KwpLocalEnd = KwpLocalEnd.RUNNING,
    val stopRequested: Boolean = false,
    val currentRequest: KwpExplorerRead? = null,
    val observation: KwpExplorerObservation = KwpExplorerObservation(),
    val requestStartedNanos: Long? = null,
    val attempted: Int = 0,
    val supported: List<String> = emptyList(),
    val negatives: Int = 0,
    val noData: Int = 0
) {
    val running: Boolean get() = end == KwpLocalEnd.RUNNING
}

internal val DiagnosticState.hasLocalDiscoverySession: Boolean get() =
    connected && legacyProfile && protocolNumber == 5 && dataSource != "recording" &&
        kwpBlocks.any { KwpResponses.baseCommand(it.reply.command) == LegacyKwpCommand.BLOCK_B0 && it.status == "RAW_RECEIVED" }

data class DiagnosticState(
    val vehicleProfile:VehicleProfile=VehicleProfile(),val profileSaving:Boolean=false,val profileStatus:String?=null,val profileError:String?=null,
    val ecuRecovering: Boolean = false,val dtcWatchMode: DtcWatchMode = DtcWatchMode.EVERY_15,val dtcWatchStatus: String = "Ожидает опроса K-line",
    val reconnecting: Boolean = false,val reconnectAttempt: Int = 0,val autoReconnect: Boolean = true,
    val autoPauseOnEngineStop: Boolean = false,val engineStopAutoPaused: Boolean = false,
    val archiving: Boolean = false,val storageStatus: String? = null,val storageError: String? = null,
    val markers: List<TimelineMarker> = emptyList(),
    val connectionId: Long = 0L, val backgroundPermissionsPending: Boolean = false,
    val status: String = "Выберите адаптер или симулятор", val connected: Boolean = false, val busy: Boolean = false,
    val kwpReadings: List<KwpReading> = emptyList(),
    val startPids: List<StartPidResult> = emptyList(),
    val mode01Status: String? = null,
    val mode01Comparable: Boolean = false,
    val coldStart: Boolean = false,
    val coldRates: Map<String,Double> = emptyMap(),
    val coldMode01: Map<StartPid,StartPidResult> = emptyMap(),
    val coldPhase: ColdStartPhase? = null,
    val rpmMinStep: Double? = null,
    val rpmNonMultipleOf32: Boolean = false,
    val kwpPollingMode: KwpPollingMode = KwpPollingMode.FAST, val kwpCycleMs: Double? = null,
    val ecuStatus: String = "Ответ ECU не проверен", val legacyProfile: Boolean = false, val legacyRunning: Boolean = false, val kwpBlocks: List<KwpBlock> = emptyList(),
    val transport: String = "", val simulator: Boolean = false, val dataSource: String = "vehicle", val identity: String = "", val protocol: String = "Не определён", val protocolNumber: Int? = null,
    val channels: List<GattChannel> = emptyList(), val bonded: List<AdapterDevice> = emptyList(), val logs: List<String> = emptyList(),
    val readings: List<Reading> = emptyList(), val support: List<Support> = emptyList(), val dtcs: List<Dtc> = emptyList(),
    val kwpDtcRead: KwpDtcRead? = null, val dtcClearStatus: String? = null,
    val dtcStatus: Map<String,String> = emptyMap(), val polling: Boolean = false, val recording: String? = null,
    val backgroundRequested: Boolean = false, val backgroundActive: Boolean = false, val backgroundError: String? = null, val appVisible: Boolean = false, val commandInFlight: Boolean = false,
    val exporting: Boolean = false, val exportStatus: String? = null, val exportError: String? = null,
    val sessions: List<SavedSession> = emptyList(), val error: String? = null, val manualVariant: String = "UNKNOWN", val manualEcu: String? = null,
    val localDiscovery: LocalDiscoveryProgress? = null,
    val passiveDiagnostics: PassiveUiState? = null,
    val observedEcu: KwpObservedSnapshot? = null,
    val inventoryRunning: Boolean = false, val inventoryPhase: String = "", val inventoryCompleted: Int = 0,
    val inventoryTotal: Int = 0, val inventoryPid: Int? = null, val inventorySamples: List<InventorySample> = emptyList()
)
class DiagnosticsViewModel(application: Application) : AndroidViewModel(application),
    DiagnosticsActions by (application as RextonApplication).diagnostics {
    private val session get() = getApplication<RextonApplication>().diagnostics

    internal suspend fun loadStartReport(id: String) = session.loadStartReport(id)
    internal suspend fun saveStartReport(report: StartReport, destination: android.net.Uri) =
        session.saveStartReport(report, destination)

    override fun onCleared() {
        session.onUiOwnerCleared()
        super.onCleared()
    }
}
