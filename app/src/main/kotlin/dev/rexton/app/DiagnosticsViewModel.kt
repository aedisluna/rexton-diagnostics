package dev.rexton.app

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    val serviceChecks: Int = 0,
    val supported: List<String> = emptyList(),
    val negatives: Int = 0,
    val noData: Int = 0
) {
    val running: Boolean get() = end == KwpLocalEnd.RUNNING
}

internal val DiagnosticState.hasLocalDiscoverySession: Boolean get() =
    connected && legacyProfile && protocolNumber == 5 && dataSource != "recording" &&
        kwpBlocks.any { block ->
            block.status == "RAW_RECEIVED" && KwpPollingBlock.entries.any {
                it.command == KwpResponses.baseCommand(block.reply.command)
            }
        }

internal val DiagnosticState.kwpCycleBlocks: Set<KwpPollingBlock> get() =
    if (coldStart) KwpPollingBlock.standardCycle else KwpPollingBlock.cycle(kwpPollingBlocks)

data class DiagnosticState(
    val vehicleProfile:VehicleProfile=VehicleProfile(),val profileSaving:Boolean=false,val profileStatus:String?=null,val profileError:String?=null,
    val ecuRecovering: Boolean = false,val dtcWatchMode: DtcWatchMode = DtcWatchMode.EVERY_15,val dtcWatchStatus: String = "Ожидает опроса K-line",
    val reconnecting: Boolean = false,val reconnectAttempt: Int = 0,val autoReconnect: Boolean = true,
    val lastAdapterTransport: String? = null,
    val autoPauseOnEngineStop: Boolean = false,val engineStopAutoPaused: Boolean = false,
    val archiving: Boolean = false,val storageStatus: String? = null,val storageError: String? = null,
    val markers: List<TimelineMarker> = emptyList(),
    val connectionId: Long = 0L, val backgroundPermissionsPending: Boolean = false,
    val status: String = "Выберите адаптер", val connected: Boolean = false, val busy: Boolean = false,
    val kwpReadings: List<KwpReading> = emptyList(),
    val startPids: List<StartPidResult> = emptyList(),
    val mode01Status: String? = null,
    val mode01Comparable: Boolean = false,
    val coldStart: Boolean = false,
    val coldRates: Map<String,Double> = emptyMap(),
    val coldMode01: Map<StartPid,StartPidResult> = emptyMap(),
    val coldPhase: ColdStartPhase? = null,
    val coldGlowCoverage: ColdGlowCoverage? = null,
    val rpmMinStep: Double? = null,
    val rpmNonMultipleOf32: Boolean = false,
    val kwpPollingMode: KwpPollingMode = KwpPollingMode.FAST, val kwpPollingBlocks: Set<KwpPollingBlock> = KwpPollingBlock.all, val kwpCycleMs: Double? = null,
    val ecuStatus: String = "Ответ ECU не проверен", val legacyProfile: Boolean = false, val legacyRunning: Boolean = false, val kwpBlocks: List<KwpBlock> = emptyList(),
    val transport: String = "", val dataSource: String = "vehicle", val identity: String = "", val protocol: String = "Не определён", val protocolNumber: Int? = null,
    val channels: List<GattChannel> = emptyList(), val bonded: List<AdapterDevice> = emptyList(), val logs: List<String> = emptyList(),
    val readings: List<Reading> = emptyList(), val support: List<Support> = emptyList(), val dtcs: List<Dtc> = emptyList(),
    val kwpDtcRead: KwpDtcRead? = null, val dtcClearStatus: String? = null,
    val dtcStatus: Map<String,String> = emptyMap(), val polling: Boolean = false, val recording: String? = null,
    val backgroundEnabled: Boolean = true, val backgroundRequested: Boolean = false, val backgroundActive: Boolean = false, val backgroundError: String? = null, val appVisible: Boolean = false, val commandInFlight: Boolean = false,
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
    private var offeredStartupConnection = false
    internal val oil get() = session.oil
    internal fun importOil(uri: Uri) {
        val app = getApplication<Application>()
        oil.importArchive(app.cacheDir) {
            app.contentResolver.openInputStream(uri) ?: error("Не удалось открыть журнал")
        }
    }

    internal val summaries get() = session.summaries
    internal suspend fun indexSessions(ids: List<String>) = session.indexSessions(ids)
    internal val catalog get() = session.manualEntries

    override fun onAppForeground() {
        session.onAppForeground()
        if (!offeredStartupConnection) {
            offeredStartupConnection = true
            session.connectLastAdapter(automatic = true)
        }
    }

    internal fun missingLastAdapterPermissions() = session.missingLastAdapterPermissions()

    internal fun reconnectLastAdapter() = session.connectLastAdapter(automatic = false)

    internal suspend fun loadStartReport(id: String) = session.loadStartReport(id)
    internal suspend fun saveStartReport(report: StartReport, destination: android.net.Uri) =
        session.saveStartReport(report, destination)

    private val logReplayState = MutableStateFlow<LogReplayUiState?>(null)
    internal val logReplay = logReplayState.asStateFlow()
    private var replayAction: Job? = null
    private var replayFile: File? = null

    internal fun openLogReplay(id: String) {
        closeLogReplay()
        loadReplay { LogReplayUiState(loading = false, track = session.loadLogReplay(id)) }
    }

    internal fun openLogFile(uri: Uri) {
        closeLogReplay()
        loadReplay {
            val app = getApplication<Application>()
            val temporary = File.createTempFile("rexton-playback-", ".tmp", app.cacheDir)
            try {
                val catalog = withContext(Dispatchers.IO) {
                    val context = currentCoroutineContext()
                    val resolver = app.contentResolver
                    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }?.take(160) ?: "Журнал Rexton"
                    val input = resolver.openInputStream(uri) ?: error("Не удалось открыть журнал")
                    LogReplayInput.copy(input, temporary) { context.ensureActive() }
                    val members = LogReplayInput.members(temporary)
                    val track = if (members.size <= 1) LogReplayInput.load(temporary, name, members.singleOrNull()) {
                        context.ensureActive()
                    } else null
                    LogReplayUiState(false, members, track)
                }
                if (catalog.members.size > 1) replayFile = temporary
                catalog
            } finally {
                if (replayFile != temporary) temporary.delete()
            }
        }
    }

    internal fun chooseLogMember(member: String) {
        val file = replayFile ?: return
        val members = logReplayState.value?.members.orEmpty()
        if (member !in members || logReplayState.value?.loading != false) return
        loadReplay(members) {
            withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                val track = LogReplayInput.load(file, member, member) { context.ensureActive() }
                LogReplayUiState(false, members, track)
            }
        }
    }

    internal fun showLogMembers() {
        val current = logReplayState.value ?: return
        logReplayState.value = current.copy(track = null, error = null)
    }

    private fun loadReplay(members: List<String> = emptyList(), load: suspend () -> LogReplayUiState) {
        replayAction?.cancel()
        logReplayState.value = LogReplayUiState(members = members)
        replayAction = viewModelScope.launch {
            try {
                val result = load()
                ensureActive()
                logReplayState.value = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logReplayState.value = LogReplayUiState(false, members,
                    error = "Не удалось воспроизвести журнал. ${e.message.orEmpty().take(240)}")
            }
        }
    }

    internal fun closeLogReplay() {
        replayAction?.cancel()
        replayAction = null
        replayFile?.delete()
        replayFile = null
        logReplayState.value = null
    }

    override fun onCleared() {
        closeLogReplay()
        session.onUiOwnerCleared()
        super.onCleared()
    }
}
