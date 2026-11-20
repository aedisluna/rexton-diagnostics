package dev.rexton.app

import dev.rexton.core.*
import dev.rexton.transport.*
import kotlinx.coroutines.flow.StateFlow
import java.io.OutputStream

interface DiagnosticsActions {
    val ui: StateFlow<DiagnosticState>
    val discovery: DeviceDiscovery
    fun scan()
    fun refreshBonded()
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
    fun legacyProbe()
    fun setKwpPollingMode(mode: KwpPollingMode)
    fun stopLegacy()
    fun restoreStandard()
    fun scanDtc()
    fun clearKwpDtc(confirmed: Boolean)
    fun togglePolling()
    fun pausePolling()
    fun toggleRecording()
    fun refreshSessions()
    suspend fun export(id: String,json: Boolean,output: OutputStream)
    fun exportResult(error: String?)
    fun disconnect()
}
