package dev.rexton.app

import dev.rexton.core.*
import dev.rexton.transport.*
import kotlinx.coroutines.flow.StateFlow

interface DiagnosticsActions {
    val ui: StateFlow<DiagnosticState>
    val discovery: DeviceDiscovery
    fun addMarker(kind: String,detail: String)
    fun setAutoReconnect(enabled: Boolean)
    fun setAutoPauseOnEngineStop(enabled: Boolean)
    fun setDtcWatchMode(mode: DtcWatchMode)
    fun simulateConnectionLoss()
    fun scan()
    fun refreshBonded()
    fun saveVehicleProfile(model:String,part:String,hardware:String,software:String)
    fun setManualVariant(variant: String)
    fun setManualEcu(ecu: String?)
    fun description(code: String, ecu: String?): ManualDefinition?
    fun simulate(scenario: ElmSimulator.Scenario)
    fun replay(kind: String)
    fun connectBle(address: String)
    fun useChannel(channel: GattChannel)
    fun connectSpp(address: String)
    fun probe()
    fun inventory()
    fun stopInventory()
    fun onAppForeground()
    fun onAppBackground()
    fun acknowledgeBackgroundPermissions(connectionId: Long)
    fun setBackgroundRecording(enabled: Boolean)
    fun discoverStartPids()
    fun startColdStart(compareMode01: Boolean, recordB2: Boolean = false)
    fun legacyProbe()
    fun exploreEcu(plan: KwpExplorerPlan)
    fun startPassiveDiagnostics(scenario: PassiveScenario)
    fun stopPassiveDiagnostics()
    fun stopLocalDiscovery()
    fun setKwpPollingMode(mode: KwpPollingMode)
    fun setKwpPollingBlock(block: KwpPollingBlock, enabled: Boolean)
    fun stopLegacy()
    fun restoreStandard()
    fun scanDtc()
    fun clearKwpDtc(confirmed: Boolean, includePowertrain: Boolean = false)
    fun togglePolling()
    fun pausePolling()
    fun toggleRecording()
    suspend fun loadHistory(id:String,end:Long?,focus:Long?=null,whole:Boolean=false,viewport:HistoryViewport?=null):SessionHistory
    fun refreshSessions()
    fun export(ids: List<String>,json: Boolean,destination: android.net.Uri,compressed: Boolean = false)
    fun exportResult(error: String?)
    fun disconnect()
}
