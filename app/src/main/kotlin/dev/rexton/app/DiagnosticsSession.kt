package dev.rexton.app

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.edit
import dev.rexton.core.*
import dev.rexton.transport.*
import java.time.Instant
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.json.*

private const val DTC_WATCH_MODE = "dtc_watch_mode"
private const val KWP_POLL_BLOCKS = "kwp_poll_blocks"
private const val BACKGROUND_RECORDING = "background_recording"
private const val AUTO_PAUSE_ON_ENGINE_STOP = "auto_pause_on_engine_stop"
private const val ENGINE_STOP_AUTO_PAUSE_TEXT = "Автопауза: двигатель остановлен 3 минуты назад"

class DiagnosticsSession(private val application: Application) : DiagnosticsActions {
    private val sessionScope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val preferences = application.getSharedPreferences("diagnostic-settings", Context.MODE_PRIVATE)
    private var lastAdapter = LastAdapterConnection.decode(
        runCatching { preferences.getString(LastAdapterConnection.PREFERENCE, null) }.getOrNull()
    )
    private val state = MutableStateFlow(DiagnosticState(
        autoPauseOnEngineStop = preferences.getBoolean(AUTO_PAUSE_ON_ENGINE_STOP, false),
        dtcWatchMode = DtcWatchMode.entries.firstOrNull {
            it.name == preferences.getString(DTC_WATCH_MODE, null)
        } ?: DtcWatchMode.EVERY_15,
        kwpPollingBlocks = preferences.getStringSet(KWP_POLL_BLOCKS, null)
            ?.let { names -> KwpPollingBlock.entries.filter { it.name in names }.toSet() }
            ?.takeIf { it.isNotEmpty() } ?: KwpPollingBlock.all,
        backgroundEnabled = preferences.getBoolean(BACKGROUND_RECORDING, true),
        lastAdapterTransport = lastAdapter?.transportName
    ))
    override val ui = state.asStateFlow()
    override val discovery = DeviceDiscovery(application, sessionScope, ::diagnostic)
    private val profileStore=VehicleProfileStore(File(application.filesDir,"vehicle-profile.json"))
    private val store = SessionStore(File(application.filesDir, "sessions"), observedStatus = { owner ->
        val snapshot = state.value
        snapshot.observedEcu?.takeIf { snapshot.connected && snapshot.legacyProfile && it.connectionEpoch == owner }
            ?.identificationStatus
    }) { profileStore.current }
    private val exportLock=Any()
    private var engine: ElmEngine? = null
    private var transport: ElmTransport? = null
    private var action: Job? = null
    private var poll: Job? = null
    private val passiveLock = Any()
    private data class PassiveRun(val id: String, val owner: Long, val recording: String, val monitor: PassiveMonitor)
    @Volatile private var passiveRun: PassiveRun? = null
    private val archiveRequests=Channel<Unit>(Channel.CONFLATED)
    private val dtcWatch=DtcWatch()
    private val dtcContext = DtcTelemetryCapture { row, owner, session ->
        store.append(row.put("timestamp", Instant.now()).put("connection_epoch", owner)
            .put("data_source", state.value.dataSource), owner, session)
    }
    private data class Mode01Key(val ecu: String, val protocol: Int?, val adapter: String,
        val configuration: RecoveryTarget?, val profile: VehicleProfile, val legacy: Boolean)
    private data class CachedMode01(val owner: Long, val results: List<StartPidResult>)
    private val mode01Cache=java.util.concurrent.ConcurrentHashMap<Mode01Key,CachedMode01>()
    private fun mode01Key(s: DiagnosticState, ecu: String = "10") =
        Mode01Key(ecu,s.protocolNumber,s.identity,recoveryTarget,s.vehicleProfile,s.legacyProfile)
    private fun verifiedMode01(s: DiagnosticState): Set<StartPid> = mode01Cache[mode01Key(s)]
        ?.takeIf{it.owner==s.connectionId}?.results.orEmpty().mapNotNull{result ->
            StartPid.byId[result.pid]?.takeIf{result.evidence==PidEvidence.SUPPORTED && result.message?.ecu=="10"}
        }.toSet()
    private var dtcMarkerId: String? = null
    private var clearInFlight=false
    private var unresolvedClear=false
    private data class DtcFollowup(val marker:String,val epoch:Long,val deadline:Long)
    @Volatile private var dtcFollowup:DtcFollowup?=null
    private var recoveryTarget:RecoveryTarget?=null
    private var pendingBleAddress:String?=null
    private var recoveryJob:Job?=null
    private var recoverySequence=0L
    @Volatile private var generation = 0L
    @Volatile private var pollingIntentVersion=0L
    @Volatile private var backgroundEpoch=0L
    internal val backgroundRequestId: Long get()=backgroundEpoch
    private val inventoryStop = java.util.concurrent.atomic.AtomicBoolean(false)
    private val legacyStop = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var appInForeground=false
    val manualEntries: List<ManualDefinition> = runCatching {
        val array=JSONArray(application.assets.open("dtc-manual.json").bufferedReader().use { it.readText() })
        (0 until array.length()).map { i -> val o=array.getJSONObject(i); ManualDefinition(o.getString("code"),o.getString("description"),o.getString("manual"),o.getString("edition"),o.getString("page"),o.getString("ecuProfile"),o.getString("sourceUrl")) }
    }.getOrDefault(emptyList())
    init {
        state.update{it.copy(vehicleProfile=profileStore.current,profileError=profileStore.error)}
        sessionScope.launch(Dispatchers.IO) {
            for(request in archiveRequests) {
                state.update{it.copy(archiving=true,storageError=null)}
                try {
                    val result=store.archiveClosed()
                    state.update{it.copy(sessions=store.list(),storageStatus=if(result.compressed>0)"Сжато журналов: ${result.compressed}; освобождено ${result.bytesSaved/1000} КБ"else it.storageStatus,storageError=result.errors.firstOrNull())}
                } catch(e:Exception){state.update{it.copy(storageError="Журналы сохранены без сжатия: ${e.message}")}}
                finally{state.update{it.copy(archiving=false)}}
            }
        }
        refreshSessions()
    }
    private fun maintainStorage() { archiveRequests.trySend(Unit) }
    private fun marker(kind:String,detail:String,related:String?=null,observationFrom:String?=null,observationTo:String?=null):String? {
        val owner=generation
        val snapshot=state.value
        val session=store.active ?: return null
        if(snapshot.connectionId!=owner)return null
        return try {
            val data=TimelineEvents.create(event("timeline_marker",snapshot),snapshot,kind,detail,related)
            if(observationTo!=null)data.put("previous_valid_read_timestamp",observationFrom ?: JSONObject.NULL).put("detected_at",observationTo)
            store.append(data,owner,session)
            if(owner!=generation || store.active!=session)return null
            state.update{if(it.connectionId==owner && it.recording==session)it.copy(markers=(it.markers+TimelineEvents.marker(data)).takeLast(50))else it}
            data.getString("marker_id")
        } catch(e:Exception) { state.update{if(it.connectionId==owner)it.copy(error="Не удалось сохранить метку: ${e.message}")else it};null }
    }
    override fun addMarker(kind:String,detail:String) {
        if (state.value.dataSource == "recording") return
        if (kind !in listOf("user", "power_loss") && kind !in coldStartMarkers && kind !in experimentMarkerTitles) return
        runCatching{marker(kind,detail)}.onFailure{state.update{s->s.copy(error="Не удалось сохранить метку: ${it.message}")}}
    }
    private fun event(type:String,s:DiagnosticState=state.value):JSONObject = JSONObject().put("type",type).put("timestamp",Instant.now()).put("data_source",s.dataSource).put("connection_epoch",s.connectionId).put("protocol",s.protocol).put("transport",s.transport).put("profile",if(s.legacyProfile)"legacy-kwp-raw"else"standard-obd")
    private fun diagnostic(message: String) {
        val line = Instant.now().toString().substringAfter('T').removeSuffix("Z").take(12) + "  " + message
        state.update { it.copy(logs=(it.logs+line).takeLast(300)) }
        runCatching { store.append(event("diagnostic").put("detail",message)) }.onFailure { state.update { s -> s.copy(error="Не удалось сохранить журнал: ${it.message}") } }
    }
    private fun wire(e: WireEvent, owner: Long) {
        if(owner != generation) return
        val text=e.bytes.toString(Charsets.ISO_8859_1)
        val row = event("wire").put("timestamp",e.timestamp).put("monotonic_nanos",e.monotonicNanos).put("command_id",e.commandId ?: JSONObject.NULL).put("direction",e.direction).put("raw_layer",if(state.value.dataSource=="vehicle")"bluetooth_bytes"else"elm_test_bytes").put("raw_hex",e.bytes.hex()).put("raw_text",text)
        state.value.localDiscovery?.takeIf { it.running }?.let { scan ->
            row.put("scan_id", scan.id)
            scan.currentRequest?.let { row.explorerRequest(it) }
        }
        store.append(row,owner)
        val label=e.timestamp.substringAfter('T').removeSuffix("Z").take(12)+" ${e.direction} #${e.commandId ?: "-"} "+text.replace("\r","\\r").replace("\n","\\n")
        state.update { it.copy(logs=(it.logs+label).takeLast(300)) }
    }
    override fun scan() { try { state.update { it.copy(error=null,bonded=discovery.bonded()) }; discovery.scan() } catch (e:Exception) { fail(e) } }
    override fun refreshBonded() { try { state.update { it.copy(bonded=discovery.bonded()) } } catch(e:Exception) { fail(e) } }
    override fun saveVehicleProfile(model:String,part:String,hardware:String,software:String) {
        if(state.value.profileSaving)return
        val profile=try{VehicleProfile(model,part,hardware,software).normalized()}catch(e:IllegalArgumentException){state.update{it.copy(profileError=e.message,profileStatus=null)};return}
        state.update{it.copy(profileSaving=true,profileError=null,profileStatus=null)}
        sessionScope.launch(Dispatchers.IO) {
            try {
                profileStore.save(profile)
                withContext(Dispatchers.Main.immediate) {
                    state.update{it.copy(vehicleProfile=profile,observedEcu=null,mode01Comparable=false,startPids=emptyList(),mode01Status=null,profileError=null,profileStatus="Сохранено в приложении; идентификация ECU не подтверждена")}
                    val owner=generation;val recording=store.active
                    if(recording!=null)store.append(VehicleProfileJson.sessionEvent(event("vehicle_profile_update"),profile),owner,recording)
                }
            }catch(e:CancellationException){throw e}
            catch(e:Exception){state.update{it.copy(profileError="Не удалось завершить сохранение профиля: ${e.message}",profileStatus=null)}}
            finally{state.update{it.copy(profileSaving=false)}}
        }
    }
    override fun setManualVariant(variant: String) {
        if(!VehicleProfile.allowsManualVariant(variant))return
        state.update { it.copy(manualVariant=variant) }
    }
    override fun setManualEcu(ecu: String?) { state.update { it.copy(manualEcu=ecu) } }
    override fun description(code: String, ecu: String?): ManualDefinition? {
        val variant=state.value.manualVariant
        if (variant=="UNKNOWN" || !VehicleProfile.allowsManualVariant(variant) || ecu==null || ecu!=state.value.manualEcu) return null
        return manualEntries.firstOrNull { it.code==code && it.ecuProfile.split('|').contains(variant) }
    }
    private fun fail(e: Exception) { val text=e.message ?: e.javaClass.simpleName; diagnostic("ОШИБКА: $text"); state.update { it.copy(error=text,busy=false,status=text) } }
    private fun fresh(name: String, simulated: Boolean, dataSource: String = if(simulated)"synthetic"else"vehicle"): Long? {
        disconnect(); val token=++generation
        val oldLogs=state.value.logs
        val variant=state.value.manualVariant
        try { store.start(name,token,dataSource) } catch(e:Exception){fail(e);return null}
        synchronized(exportLock) {
            val previous=state.value
            state.value=DiagnosticState(vehicleProfile=profileStore.current,profileSaving=previous.profileSaving,profileStatus=previous.profileStatus,profileError=previous.profileError,autoReconnect=previous.autoReconnect,autoPauseOnEngineStop=previous.autoPauseOnEngineStop,dtcWatchMode=previous.dtcWatchMode,kwpPollingBlocks=previous.kwpPollingBlocks,backgroundEnabled=previous.backgroundEnabled,archiving=previous.archiving,storageStatus=previous.storageStatus,storageError=previous.storageError,exporting=previous.exporting,exportStatus=previous.exportStatus,exportError=previous.exportError,connectionId=token,appVisible=appInForeground,status="Подключение…",lastAdapterTransport=lastAdapter?.transportName,busy=true,transport=name,simulator=simulated,dataSource=dataSource,logs=oldLogs,manualVariant=variant,recording=store.active,sessions=store.list())
        }
        return token
    }
    private suspend fun recoveryProfile(kwp: Boolean, owner: Long) = withContext(Dispatchers.Main.immediate) {
        if (owner != generation) return@withContext
        recoveryTarget = when (val target = recoveryTarget) {
            is RecoveryTarget.Ble -> target.copy(kwp = kwp).also(::rememberAdapter)
            is RecoveryTarget.Spp -> target.copy(kwp = kwp).also(::rememberAdapter)
            is RecoveryTarget.Sim -> target.copy(kwp = kwp)
            null -> null
        }
    }

    private fun rememberAdapter(target: RecoveryTarget.Bluetooth) {
        if (lastAdapter == target) return
        preferences.edit { putString(LastAdapterConnection.PREFERENCE, LastAdapterConnection.encode(target)) }
        lastAdapter = target
        state.update { it.copy(lastAdapterTransport = target.transportName) }
    }
    private fun lost(token: Long,reason: String) {
        sessionScope.launch(Dispatchers.Main.immediate) {
            if(token!=generation)return@launch
            if(state.value.reconnecting){engine?.close();transport?.close();state.update{it.copy(connected=false,error=reason)};return@launch}
            val previous=state.value
            val target=recoveryTarget
            val resume=previous.polling && previous.legacyProfile && (!previous.busy || previous.ecuRecovering)
            val intent=pollingIntentVersion
            val clearUnknown=clearInFlight || unresolvedClear
            finishLocalDiscovery(KwpLocalEnd.CONNECTION_LOST, reason)
            finishPassiveDiagnostics("CONNECTION_LOST")
            dtcContext.finish("CONNECTION_LOST")
            marker("connection_lost",reason)
            if(clearInFlight)marker("dtc_clear_result","OUTCOME_UNKNOWN: связь прервана; повтор CLEAR не выполняется",dtcMarkerId)
            clearInFlight=false;unresolvedClear=clearUnknown
            val owner=++generation;store.rebindOwner(owner)
            poll?.cancel();action?.cancel();poll=null;action=null;pendingBleAddress=null
            engine?.close();engine=null;transport?.close();transport=null
            state.update { it.copy(connectionId=owner,channels=emptyList(),ecuRecovering=false,mode01Comparable=false,startPids=emptyList(),mode01Status=null,
                coldRates=emptyMap(),coldMode01=emptyMap(),coldPhase=null,rpmMinStep=null,rpmNonMultipleOf32=false,connected=false,polling=false,busy=false,commandInFlight=false,legacyRunning=false,ecuStatus="Соединение с ECU потеряно",error=reason,status=reason,dtcClearStatus=if(clearUnknown)"Результат очистки неизвестен; после подключения прочтите DTC"else it.dtcClearStatus,readings=it.readings.map{r->r.copy(status="Устарело: соединение потеряно")}) }
            if(previous.legacyProfile)invalidateKwp(reason,owner)
            diagnostic(reason)
            if(target==null || !previous.autoReconnect || store.active==null || !readingAllowed())return@launch
            val run=++recoverySequence
            state.update{it.copy(reconnecting=true,busy=true,reconnectAttempt=0)}
            recoveryJob=sessionScope.launch(Dispatchers.IO) {
                var attemptOwner=owner
                var problem=reason
                try {
                    val restored=ConnectionRecovery().run({run==recoverySequence && state.value.autoReconnect && readingAllowed() && store.active!=null},{number->
                        val attemptToken=withContext(Dispatchers.Main.immediate) {
                            if(run!=recoverySequence || !readingAllowed())throw CancellationException("Восстановление отменено")
                            val next=++generation;store.rebindOwner(next);attemptOwner=next
                            state.update{it.copy(connectionId=next,reconnectAttempt=number,busy=true,connected=false,status="Восстановление связи: попытка $number из 3",error=null)}
                            next
                        }
                        marker("reconnect_attempt","Попытка $number из 3; только прежний транспорт и канал")
                        val candidate:ElmTransport=when(target) {
                            is RecoveryTarget.Ble -> BleTransport(application,target.address,{if(attemptToken==generation)diagnostic(it)},{lost(attemptToken,it)})
                            is RecoveryTarget.Spp -> ClassicTransport(application,target.address,{if(attemptToken==generation)diagnostic(it)},{lost(attemptToken,it)})
                            is RecoveryTarget.Sim -> ElmSimulator(sessionScope+Dispatchers.IO,target.scenario)
                        }
                        withContext(Dispatchers.Main.immediate) {
                            if(attemptToken!=generation || run!=recoverySequence){candidate.close();throw CancellationException("Соединение заменено")}
                            transport=candidate
                        }
                        when(candidate) {
                            is BleTransport -> {
                                val channels=candidate.discover()
                                val channel = (target as RecoveryTarget.Ble).channelFrom(channels)
                                    ?: error("Ранее выбранный RX/TX канал отсутствует; выберите канал вручную")
                                candidate.activate(channel)
                            }
                            is ClassicTransport -> candidate.connect()
                        }
                        initialize(attemptToken,target.kwp,enableBackground=false,startPolling={false})
                        check(attemptToken==generation && state.value.connected){"Соединение не подтверждено"}
                    },{_,error->
                        problem=error.message ?: error.javaClass.simpleName
                        if(attemptOwner==generation){engine?.close();engine=null;transport?.close();transport=null;diagnostic("Восстановление: $problem")}
                    })
                    withContext(Dispatchers.Main.immediate) {
                    if(run==recoverySequence) {
                        val ready=restored && state.value.connected && attemptOwner==generation
                        state.update{it.copy(reconnecting=false,busy=false)}
                        if(ready) {
                            startBackgroundIfEnabled()
                            if(resume && intent==pollingIntentVersion && !clearUnknown && target.kwp && readingAllowed())beginKwpPolling(KwpProbeReport(true,"Продолжение после восстановления",state.value.kwpBlocks),attemptOwner)
                            marker("reconnect_success","Связь восстановлена; ${if(state.value.polling)"опрос продолжен"else"опрос остаётся на паузе"}")
                            state.update{it.copy(status=if(clearUnknown)"Связь восстановлена. Результат очистки неизвестен — прочтите DTC"else if(it.polling)"Связь восстановлена; опрос продолжен"else"Связь восстановлена; опрос на паузе",dtcClearStatus=if(clearUnknown)"Результат очистки неизвестен; прочтите DTC"else it.dtcClearStatus,error=null)}
                        } else state.update{it.copy(connected=false,polling=false,error=problem,status="Восстановление завершено без подключения: $problem")}
                    }
                    }
                } catch(e:CancellationException){throw e}
                finally {if(run==recoverySequence)state.update{it.copy(reconnecting=false,busy=false,commandInFlight=false)}}
            }
        }
    }
    private fun cancelRecovery(reason:String) {
        if(!state.value.reconnecting)return
        recoverySequence++;recoveryJob?.cancel();recoveryJob=null
        val owner=++generation;store.rebindOwner(owner);engine?.close();engine=null;transport?.close();transport=null
        state.update{it.copy(connectionId=owner,reconnecting=false,busy=false,connected=false,status=reason,error=null)}
    }
    override fun setAutoReconnect(enabled:Boolean) {
        state.update{it.copy(autoReconnect=enabled)}
        if(!enabled)cancelRecovery("Автовосстановление выключено")
    }
    override fun setAutoPauseOnEngineStop(enabled: Boolean) {
        preferences.edit { putBoolean(AUTO_PAUSE_ON_ENGINE_STOP, enabled) }
        state.update { it.copy(autoPauseOnEngineStop = enabled) }
    }
    override fun setDtcWatchMode(mode: DtcWatchMode) {
        preferences.edit { putString(DTC_WATCH_MODE, mode.name) }
        state.update { it.copy(dtcWatchMode = mode) }
    }
    override fun simulateConnectionLoss() {
        if(state.value.simulator && state.value.dataSource=="synthetic" && state.value.connected)lost(generation,"Синтетический разрыв соединения")
    }
    override fun simulate(scenario: ElmSimulator.Scenario) {
        val token=fresh("СИМУЛЯТОР ${scenario.name}",true) ?: return
        action=sessionScope.launch(Dispatchers.IO) {
            try {
                transport=ElmSimulator(sessionScope+Dispatchers.IO,scenario)
                val kwp=scenario in listOf(ElmSimulator.Scenario.COLD_START,ElmSimulator.Scenario.LEGACY_KWP,ElmSimulator.Scenario.LEGACY_KWP_STOPPED,ElmSimulator.Scenario.LEGACY_KWP_MOVING,ElmSimulator.Scenario.LEGACY_KWP_NO_DATA_ONCE,ElmSimulator.Scenario.LEGACY_KWP_OFFLINE)
                initialize(token,useKwp=kwp,startPolling={scenario!=ElmSimulator.Scenario.COLD_START})
                if(token==generation && state.value.connected)recoveryTarget=RecoveryTarget.Sim(scenario,kwp)
            } catch(e:CancellationException){throw e} catch(e:Exception){ if(token==generation) { transport?.close();fail(e) } }
        }
    }
    override fun replay(kind: String) {
        require(kind in listOf("kwp","kwp_poll","standard"))
        val token=fresh("Запись Rexton · $kind",true,"recording") ?: return
        action=sessionScope.launch(Dispatchers.IO) {
            try {
                val assets=application.assets
                val expectedKind=if(kind=="kwp_poll")"kwp"else kind
                val candidates=assets.open("replays/index.tsv").bufferedReader().use { it.readLines() }
                    .filter{it.isNotBlank()}.map{it.split('\t')}.filter{it[1]==expectedKind}
                val recording=candidates.asSequence().map { row ->
                    ElmRecording.parse(assets.open("replays/${row[0]}").bufferedReader().use{it.readText()})
                }.firstOrNull { data -> expectedKind!="kwp" || (data.exchanges.count{KwpResponses.baseCommand(it.request)==LegacyKwpCommand.BLOCK_B0}>1)==(kind=="kwp_poll") }
                    ?: error("Нет подходящей записи для воспроизведения")
                var replayStopped=false
                val replay=RecordedElmTransport(sessionScope+Dispatchers.IO,recording)
                transport=replay
                engine=ElmEngine(replay,sessionScope+Dispatchers.IO,{wire(it,token)})
                if(recording.kind=="kwp") {
                    state.update { it.copy(connected=true,identity="Запись вашего Rexton; Bluetooth не используется") }
                    val initial=runLegacyProbe()
                    val reader=LegacyKwpProbe(query={query(it)},onBlock={acceptKwpBlock(it,token)})
                    if(initial.complete && !replay.exhausted)state.update{it.copy(legacyRunning=true)}
                    val replayMode=if(recording.exchanges.any{it.request==LegacyKwpCommand.BLOCK_B0_ONE_REPLY})KwpPollingMode.FAST else KwpPollingMode.SLOW
                    var cycles=1
                    while(initial.complete && !replay.exhausted && !legacyStop.get() && appInForeground && token==generation) {
                        // Historical 0.4.0 recordings have a 1s gap; replay it without changing live settings.
                        val cycle=reader.readCycle(replayMode){legacyStop.get() || !appInForeground || token!=generation}
                        if(legacyStop.get() || !appInForeground || token!=generation)break
                        check(cycle.complete){"Запись K-line: неполный цикл. ${cycle.detail}"}
                        cycles++
                        state.update{it.copy(status="Запись K-line: воспроизведено $cycles циклов")}
                    }
                    replayStopped=legacyStop.get() || !appInForeground
                } else {
                    configureStandard(token,keepBusy=true)
                    runProbe()
                }
                if(replayStopped)state.update{it.copy(status="Воспроизведение остановлено после ответа; сохранён частичный результат")}
                else { replay.requireExhausted();state.update { it.copy(status="Запись воспроизведена. "+it.status) } }
            } catch(e:CancellationException){throw e}
            catch(e:Exception){if(token==generation)fail(e)}
            finally {
                if(token==generation) {
                    engine?.close();engine=null;transport=null
                    runCatching { store.finish() }.onFailure { diagnostic("Ошибка завершения записи: "+it.message) }
                    state.update { it.copy(connected=false,busy=false,legacyRunning=false,recording=null,sessions=store.list()) };maintainStorage()
                }
            }
        }
    }
    internal fun missingLastAdapterPermissions(): Array<String> {
        val target = lastAdapter ?: return emptyArray()
        val required = if (target is RecoveryTarget.Spp)
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        else arrayOf(Manifest.permission.BLUETOOTH_CONNECT)
        return required.filter { application.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
    }

    internal fun connectLastAdapter(automatic: Boolean) {
        val target = lastAdapter ?: return
        val current = state.value
        if (!appInForeground || current.connected || current.busy || current.reconnecting || current.channels.isNotEmpty()) return
        val reason = when {
            missingLastAdapterPermissions().isNotEmpty() -> "Для последнего адаптера разрешите доступ к устройствам поблизости"
            application.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled != true ->
                "Включите Bluetooth для подключения к последнему адаптеру"
            else -> null
        }
        if (reason != null) {
            state.update { it.copy(status = reason, error = reason) }
            return
        }
        when (target) {
            is RecoveryTarget.Ble -> connectBle(target.address, target, automatic)
            is RecoveryTarget.Spp -> connectSpp(target, automatic)
        }
    }

    override fun connectBle(address: String) = connectBle(address, null, automatic = false)

    private fun connectBle(address: String, saved: RecoveryTarget.Ble?, automatic: Boolean) {
        val token = fresh("BLE $address", false) ?: return
        pendingBleAddress = address
        discovery.stop()
        if (automatic) startupConnectionStatus()
        launchAdapterAction(token) {
            val ble = BleTransport(application, address, { if (token == generation) diagnostic(it) }, { lost(token, it) })
            bindNewTransport(token, ble)
            val channels = ble.discover()
            if (channels.isEmpty()) throw IOException("Не найден сервис с RX notify/indicate и TX write. Откройте журнал GATT или проверьте Classic SPP")
            val channel = saved?.channelFrom(channels)
            if (saved != null && channel != null) {
                ble.activate(channel)
                initializeAdapter(token, saved.copy(channel = channel), automatic)
            } else withContext(Dispatchers.Main.immediate) {
                if (token == generation) state.update {
                    it.copy(channels = channels, busy = false, status = if (saved == null)
                        "Выберите RX/TX канал. Команды ещё не отправлялись"
                    else "Прежний RX/TX канал изменился. Выберите канал вручную")
                }
            }
        }
    }

    override fun useChannel(channel: GattChannel) {
        val current = state.value
        if (current.busy || channel !in current.channels) return
        val ble = transport as? BleTransport ?: return
        val address = pendingBleAddress ?: return
        val token = generation
        val previous = (lastAdapter as? RecoveryTarget.Ble)?.takeIf { it.address == address }
        val target = RecoveryTarget.Ble(address, channel, kwp = previous?.kwp ?: true)
        state.update { it.copy(busy = true, error = null, status = "Включение уведомлений…") }
        launchAdapterAction(token) {
            ble.activate(channel)
            initializeAdapter(token, target, automatic = false)
        }
    }

    override fun connectSpp(address: String) = connectSpp(RecoveryTarget.Spp(address), automatic = false)

    private fun connectSpp(target: RecoveryTarget.Spp, automatic: Boolean) {
        val token = fresh("Classic SPP ${target.address}", false) ?: return
        discovery.stop()
        if (automatic) startupConnectionStatus()
        launchAdapterAction(token) {
            val spp = ClassicTransport(application, target.address, { if (token == generation) diagnostic(it) }, { lost(token, it) })
            bindNewTransport(token, spp)
            spp.connect()
            initializeAdapter(token, target, automatic)
        }
    }

    private fun startupConnectionStatus() {
        val text = "Автоподключение к последнему адаптеру…"
        state.update { it.copy(status = text) }
        diagnostic(text)
    }

    private fun launchAdapterAction(token: Long, connect: suspend () -> Unit) {
        action = sessionScope.launch(Dispatchers.IO) {
            try {
                connect()
            } catch (e: TimeoutCancellationException) {
                adapterConnectionFailed(token, IOException("Адаптер не ответил вовремя", e))
            } catch (e: CancellationException) {
                if (currentCoroutineContext().isActive) adapterConnectionFailed(token, e)
                throw e
            } catch (e: Exception) {
                adapterConnectionFailed(token, e)
            }
        }
    }

    private suspend fun adapterConnectionFailed(token: Long, error: Exception) {
        withContext(Dispatchers.Main.immediate) {
            if (token != generation) return@withContext
            fail(error)
            val reason = state.value.error
            disconnect()
            state.update { it.copy(status = reason.orEmpty(), error = reason) }
        }
    }

    private suspend fun bindNewTransport(token: Long, candidate: ElmTransport) {
        try {
            withContext(Dispatchers.Main.immediate) {
                if (token != generation) throw CancellationException("Соединение заменено")
                transport = candidate
            }
        } catch (e: CancellationException) {
            candidate.close()
            throw e
        }
    }

    private suspend fun initializeAdapter(token: Long, target: RecoveryTarget.Bluetooth, automatic: Boolean) {
        initialize(token, target.kwp, offerBackgroundPermissions = !automatic)
        withContext(Dispatchers.Main.immediate) {
            if (token == generation && state.value.connected) {
                recoveryTarget = target
                rememberAdapter(target)
            }
        }
    }

    private suspend fun initialize(token: Long, useKwp: Boolean = true, enableBackground: Boolean = true,
        offerBackgroundPermissions: Boolean = true, startPolling: () -> Boolean = { true }) {
        withContext(Dispatchers.Main.immediate) {
            if (token != generation) throw CancellationException("Соединение заменено")
            engine = ElmEngine(transport ?: error("Нет транспорта"), sessionScope + Dispatchers.IO, { wire(it, token) },
                onUnsolicited = { count ->
                    if (token == generation) diagnostic("Внеочередные ответы ELM: $count. Raw сохранён; проверьте, не подключена ли другая диагностика")
                }, onFailure = { reason -> lost(token, reason) })
        }
        try {
            configureStandard(token,keepBusy=true)
            if(enableBackground)withContext(Dispatchers.Main.immediate) {
                if (token == generation && state.value.backgroundEnabled) {
                    startBackgroundIfEnabled()
                    if (offerBackgroundPermissions) state.update { it.copy(backgroundPermissionsPending = true) }
                }
            }
            if(useKwp && token==generation) {
                val result=runLegacyProbe(newSession=false,owner=token,blocks=state.value.kwpCycleBlocks)
                if(startPolling())beginKwpPolling(result,token)
            }
        } finally { if(token==generation)state.update{it.copy(busy=false)} }
    }
    private suspend fun configureStandard(token: Long, keepBusy: Boolean = false) {
        currentCoroutineContext().ensureActive()
        if(token!=generation)throw CancellationException("Соединение заменено")
        state.update { it.copy(legacyProfile=false,engineStopAutoPaused=false,mode01Comparable=false,startPids=emptyList(),mode01Status=null,kwpDtcRead=null,dtcClearStatus=null,kwpBlocks=emptyList(),kwpReadings=emptyList(),ecuStatus="Ответ ECU не проверен",protocol="Не определён",protocolNumber=null,inventorySamples=emptyList(),inventoryPhase="",inventoryCompleted=0,inventoryTotal=0,inventoryPid=null,support=emptyList(),readings=emptyList(),dtcs=emptyList(),dtcStatus=emptyMap(),manualEcu=null) }
        for(c in listOf(Command.RESET,Command.ECHO_OFF,Command.LINEFEED_OFF,Command.SPACES_OFF,Command.HEADERS_ON,Command.AUTO_PROTOCOL)) {
            val r=query(c,token)
            check(r.status==ReplyStatus.OK && (c==Command.RESET && r.body.isNotBlank() || r.body=="OK")) { "Инициализация ${c.wire}: ${r.body}" }
        }
        val identity=query(Command.IDENTITY,token)
        query(Command.DESCRIPTION,token); updateProtocol(token)
        if(token==generation) state.update { it.copy(connected=true,busy=keepBusy,channels=emptyList(),identity=identity.body,status="ELM отвечает. Запустите безопасный тест ECU",error=null) }
    }
    private suspend fun query(command: ElmRequest, expectedOwner: Long? = null, boundEngine: ElmEngine? = null): ElmReply {
        currentCoroutineContext().ensureActive()
        val selectedEngine=boundEngine ?: engine ?: error("Нет соединения ELM")
        val owner=expectedOwner ?: generation
        if(owner!=generation)throw CancellationException("Соединение заменено")
        if (command is KwpDtcCommand && command.isClear && (!appInForeground || legacyStop.get())) {
            throw CancellationException("Подтверждение очистки отменено")
        }
        if(!readingAllowed())throw CancellationException("Опрос приостановлен: фоновая служба выключена")
        state.update{it.copy(commandInFlight=true)}
        try {
            val reply=selectedEngine.execute(command)
            if(owner!=generation) throw CancellationException("Предыдущее соединение завершено")
            store.append(event("reply").put("command",command.wire).put("command_id",reply.commandId).put("status",reply.status.name).put("raw_text",reply.body).put("attempt",reply.attempt).exchangeTime(reply.timing),owner)
            return reply
        } finally { if(owner==generation)state.update{it.copy(commandInFlight=false)} }
    }
    private suspend fun updateProtocol(owner:Long=generation) {
        val name=query(Command.PROTOCOL,owner);val number=query(Command.PROTOCOL_NUMBER,owner)
        if(owner!=generation)return
        state.update { it.copy(protocol=if(name.status==ReplyStatus.OK) name.body else "Не определён",protocolNumber=ElmText.protocolNumber(number.body)) }
        diagnostic("Протокол: ${state.value.protocol}; ATDPN=${number.body}")
    }
    override fun probe() = standardAction("Проверка ECU и поддерживаемых PID…") { runProbe() }
    private suspend fun runProbe() {
        state.update { it.copy(support=emptyList(),readings=emptyList(),dtcs=emptyList(),dtcStatus=emptyMap()) }
        query(Command.IDENTITY);query(Command.DESCRIPTION)
        val first=query(Command.SUPPORTED_00)
        updateProtocol(); applyBitmap(first,0)
        if(state.value.support.any { 0x20 in it.supported }) applyBitmap(query(Command.SUPPORTED_20),0x20)
        if(state.value.support.any { 0x40 in it.supported }) applyBitmap(query(Command.SUPPORTED_40),0x40)
        refreshReadings()
        val has=state.value.support.isNotEmpty()
        if(has) scanDtcInternal()
        val unavailable=first.status==ReplyStatus.VEHICLE_UNREACHABLE
        state.update { it.copy(ecuStatus=if(has) "Получен стандартный ответ ECU" else "Связь с ECU не подтверждена",status=if(has) "Тест завершён. Поддержка установлена отдельно по ECU" else if(unavailable) "ELM отвечает, но ECU не подключён: UNABLE TO CONNECT. Проверьте зажигание; доступен отдельный K-line-пробник" else "ELM отвечает, стандартный OBD probe не дал bitmap. Протокол/доступность ECU не подтверждены") }
    }
    override fun inventory() = standardAction("Инвентаризация стандартных PID…") {
        val owner = generation
        inventoryStop.set(false)
        // A complete raw inventory always receives its own recording, even if recording was paused.
        store.start(state.value.transport, owner, state.value.dataSource)
        state.update { it.copy(inventoryRunning=true,inventorySamples=emptyList(),inventoryPhase="Карты поддержки",inventoryCompleted=0,inventoryTotal=8,inventoryPid=0,support=emptyList(),recording=store.active,sessions=store.list(),readings=it.readings.map{r->r.copy(status="Предыдущее измерение: идёт инвентаризация")}) }
        store.append(event("inventory_start").put("adapter_identity",state.value.identity).put("mode","01").put("range_limit","00-FF").put("request_policy","advertised_only").put("budget_ms",JSONObject.NULL).put("max_bitmap_requests",8).put("max_pid_requests",248),owner)
        try {
            val scanner = PidInventoryScanner(query={ request ->
                val reply=query(request)
                if(request.wire=="0100")updateProtocol()
                reply
            },protocol={state.value.protocolNumber},event={ update ->
                if(owner==generation) when(update) {
                    is InventoryEvent.Progress -> state.update { it.copy(inventoryPhase=update.phase,inventoryCompleted=update.completed,inventoryTotal=update.total,inventoryPid=update.pid) }
                    is InventoryEvent.Bitmap -> {
                        state.update { it.copy(support=update.ranges.map{r->Support(r.ecu,r.base,r.supported)}) }
                        store.append(event("inventory_bitmap").put("command",update.reply.command.wire).put("command_id",update.reply.commandId).put("raw_text",update.reply.body).put("status",update.reply.status.name).put("detail",update.parsed.issues.joinToString("; ")).put("ranges",JSONArray(update.ranges.map{r->JSONObject().put("ecu",r.ecu ?: JSONObject.NULL).put("base",r.base).put("supported",JSONArray(r.supported.sorted()))})),owner)
                    }
                    is InventoryEvent.Sample -> {
                        val sample=update.value
                        state.update { it.copy(inventorySamples=it.inventorySamples+sample) }
                        val frames=JSONArray(sample.messages.map { msg -> JSONObject().put("raw_hex",msg.rawHex).put("obd_payload_hex",msg.payload.joinToString(""){"%02X".format(it)}).put("payload_boundary_known",msg.payloadBoundaryKnown) })
                        store.append(event("pid_inventory").put("command","01%02X".format(sample.pid)).put("command_id",sample.commandId).put("ecu",sample.ecu ?: JSONObject.NULL).put("pid","%02X".format(sample.pid)).put("advertised",sample.advertised).put("status",sample.status.name).put("value",sample.value ?: JSONObject.NULL).put("unit",sample.unit ?: JSONObject.NULL).put("raw_layer","obd_frame").put("raw_hex",sample.messages.takeIf{it.isNotEmpty()}?.joinToString("\n"){it.rawHex} ?: JSONObject.NULL).put("obd_payload_hex",sample.messages.takeIf{it.isNotEmpty()}?.joinToString(" | "){m->m.payload.joinToString(""){"%02X".format(it)}} ?: JSONObject.NULL).put("frames",frames).put("detail",sample.issues.joinToString("; ")),owner)
                    }
                }
            })
            val result=scanner.scan { inventoryStop.get() || owner!=generation }
            if(owner==generation) {
                val text=when(result.stop){InventoryStop.COMPLETE->"Проход завершён";InventoryStop.USER_STOP->"Остановлено пользователем";InventoryStop.TIME_BUDGET->"Достигнут бюджет времени";InventoryStop.NO_BITMAP->"Стандартная поддержка PID не установлена"}
                state.update { it.copy(ecuStatus=if(it.support.isNotEmpty())"Получен стандартный ответ ECU"else"Связь с ECU не подтверждена",status="$text: запрошено ${result.attemptedPids}/${result.advertisedPids} PID; карта поддержки ${if(result.supportDiscoveryComplete)"получена"else"неполная"}",inventoryPhase=text) }
                store.append(event("inventory_end").put("status",result.stop.name).put("attempted_pids",result.attemptedPids).put("advertised_pids",result.advertisedPids).put("support_discovery_complete",result.supportDiscoveryComplete).put("sample_rows",result.samples.size),owner)
            }
        } catch(e:Exception) {
            store.append(event("inventory_interrupted").put("status","INTERRUPTED").put("detail",e.message ?: e.javaClass.simpleName),owner)
            throw e
        } finally {
            if(owner==generation)state.update { it.copy(inventoryRunning=false,sessions=store.list()) }
        }
    }
    override fun discoverStartPids() {
        val initial=state.value
        if(initial.polling || initial.dataSource=="recording")return
        perform("Проверка Mode 01…") {
            val owner=generation
            val bound=engine ?: return@perform
            if(store.active==null) {
                store.start(initial.transport,owner,initial.dataSource)
                state.update{it.copy(recording=store.active,sessions=store.list())}
            }
            state.update{it.copy(startPids=emptyList(),mode01Comparable=false,mode01Status="Проверка Mode 01…")}
            val legacy=initial.legacyProfile
            val target="10".takeIf{legacy}
            fun allowed() = owner==generation && appInForeground && state.value.connected
            if(legacy && !ensureDtcSession(owner)) {
                state.update{it.copy(mode01Status="Сначала восстановите связь с ECU 10")}
                return@perform
            }
            var outOfSync=false
            val results=StartPidDiscovery.run(target,{state.value.protocolNumber},{ request ->
                val reply=query(request,owner,bound)
                if(!legacy && state.value.protocolNumber==null && reply.status!=ReplyStatus.TIMEOUT && allowed())
                    updateProtocol(owner)
                reply
            },::allowed,{ result ->
                if(result.transportOutOfSync)outOfSync=true
                val row=event("start_pid_discovery").mode01(result)
                if(PidBitmap.isBitmap(result.pid))result.message?.let{PidBitmap.decode(it.payload,result.pid)}
                    ?.let{row.put("bitmap_supported_pids",JSONArray(it.sorted()))}
                store.append(row,owner)
                state.update{if(it.connectionId==owner)it.copy(startPids=it.startPids+result)else it}
            })
            if(owner!=generation)return@perform
            if(outOfSync) {
                lost(owner,"Mode 01: тайм-аут без завершения ответа ELM")
                return@perform
            }
            if(!allowed()) {
                state.update{it.copy(mode01Status="Проверка прервана")}
                return@perform
            }
            val restored=if(legacy) {
                val reader=LegacyKwpProbe(query={query(it,owner,bound)},onBlock={acceptKwpBlock(it,owner)})
                KwpPollRecovery.recognized(reader.readCycle{!allowed()}) ||
                    (allowed() && KwpPollRecovery.recognized(runLegacyProbe(newSession=false,owner=owner)))
            } else true
            if(owner!=generation)return@perform
            if(!restored)invalidateKwp("OEM-опрос после проверки Mode 01 недоступен",owner)
            val key=mode01Key(state.value,target ?: results.firstNotNullOfOrNull{it.message?.ecu} ?: "UNKNOWN")
            if(restored) {
                mode01Cache[key]=CachedMode01(owner,results)
                if(mode01Cache.size>12)mode01Cache.remove(mode01Cache.keys.first())
            }
            val comparable=restored && legacy && verifiedMode01(state.value).any{it in coldComparisonPids}
            val confirmed=results.count{it.evidence==PidEvidence.SUPPORTED}
            val summary=when {
                !restored -> "OEM-опрос не ответил после проверки. Переподключите адаптер."
                legacy && confirmed==0 -> "Mode 01 не подтверждён в сеансе ECU 10. OEM-опрос доступен."
                else -> "Прочитано стандартных параметров: $confirmed"
            }
            state.update{it.copy(mode01Comparable=comparable,mode01Status=summary,status=summary)}
        }
    }

    override fun stopInventory() { if(state.value.inventoryRunning){inventoryStop.set(true);state.update{it.copy(status="Остановка после текущего ответа ELM…")}} }
    override fun onAppForeground() {
        appInForeground = true
        state.update { it.copy(appVisible = true) }
        startBackgroundIfEnabled()
        diagnostic("Экран приложения открыт")
    }
    override fun onAppBackground() {
        appInForeground=false;state.update{it.copy(appVisible=false)};discovery.stop()
        if(!readingAllowed())pauseForBackground()
        diagnostic(if(readingAllowed())"Экран приложения скрыт; фоновая запись продолжается"else"Экран приложения скрыт; опрос приостановлен")
    }
    private fun readingAllowed()=RecordingPolicy.canRead(appInForeground,state.value.backgroundRequested)
    private fun pauseForBackground() { legacyStop.set(true);pausePolling();stopInventory();stopLegacy();stopLocalDiscovery();cancelRecovery("Восстановление остановлено: фоновая запись выключена") }
    override fun acknowledgeBackgroundPermissions(connectionId: Long) {
        state.update{if(it.connectionId==connectionId)it.copy(backgroundPermissionsPending=false)else it}
    }
    override fun setBackgroundRecording(enabled: Boolean) {
        preferences.edit { putBoolean(BACKGROUND_RECORDING, enabled) }
        state.update { it.copy(backgroundEnabled = enabled) }
        if (enabled) startBackgroundIfEnabled() else stopBackgroundService()
    }

    private fun stopBackgroundService() {
        if (state.value.backgroundRequested) {
            backgroundEpoch++
            RecordingService.stop(application)
        }
        state.update { it.copy(backgroundRequested = false, backgroundActive = false, backgroundError = null) }
        if (!appInForeground) pauseForBackground()
    }

    private fun startBackgroundIfEnabled() {
        val current = state.value
        if (!current.backgroundEnabled || current.backgroundRequested || !appInForeground ||
            !current.connected || store.active == null || current.dataSource == "recording") return
        if (application.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            state.update { it.copy(backgroundError = "Для фоновой записи разрешите доступ к устройствам поблизости") }
            return
        }
        val epoch=++backgroundEpoch
        state.update{it.copy(backgroundRequested=true,backgroundActive=false,backgroundError=null)}
        try { RecordingService.start(application,epoch) }
        catch(e:Exception) { backgroundServiceFailed(epoch,"Фоновая служба не запущена: ${e.message}") }
    }
    internal fun backgroundServiceStarted(epoch: Long): Boolean {
        if(epoch!=backgroundEpoch || !state.value.backgroundRequested)return false
        state.update{it.copy(backgroundActive=true,backgroundError=null)}
        diagnostic("Фоновая служба записи запущена")
        return true
    }
    internal fun backgroundServiceFailed(epoch: Long,reason: String) {
        if(epoch!=backgroundEpoch)return
        state.update{it.copy(backgroundRequested=false,backgroundActive=false,backgroundError=reason)}
        diagnostic(reason)
        if(!appInForeground)pauseForBackground()
    }
    internal fun backgroundServiceStopped(epoch: Long) {
        if(epoch!=backgroundEpoch)return
        state.update { current ->
            current.copy(backgroundRequested = false, backgroundActive = false,
                backgroundError = current.backgroundError ?: "Фоновая служба записи остановлена")
        }
        diagnostic("Фоновая служба записи остановлена")
        if(!appInForeground)pauseForBackground()
    }
    internal fun onUiOwnerCleared() { if(!state.value.backgroundRequested)disconnect() }

    override fun exploreEcu(plan: KwpExplorerPlan) {
        val before = state.value
        if (!before.hasLocalDiscoverySession || before.busy || !appInForeground) return
        perform("ECU Explorer · ${plan.label}") {
            // Keep scan transitions ordered with disconnect, Bluetooth loss and manual stop.
            withContext(Dispatchers.Main.immediate) {
                val owner = generation
                val bound = engine ?: return@withContext
                val current = state.value
                if (!current.hasLocalDiscoverySession || !appInForeground) return@withContext
                val id = java.util.UUID.randomUUID().toString()
                val recording = store.active ?: store.start(current.transport, owner, current.dataSource)
                val progress = LocalDiscoveryProgress(id, plan)
                store.append(event("kwp_local_discovery_start").localDiscovery(progress), owner, recording)
                state.update { it.copy(recording = recording, localDiscovery = progress) }
                fun allowed(): Boolean {
                    val snapshot = state.value
                    val scan = snapshot.localDiscovery
                    return owner == generation && snapshot.connected && store.active == recording && appInForeground &&
                        scan?.id == id && scan.running && !scan.stopRequested
                }

                val end = KwpLocalDiscovery.scan(plan, ::allowed, query = { request ->
                    val started = System.nanoTime()
                    state.update {
                        it.copy(localDiscovery = it.localDiscovery?.copy(
                            currentRequest = request, requestStartedNanos = started
                        ))
                    }
                    withContext(Dispatchers.IO) { query(request, owner, bound) }
                }, save = { exchange, role, observation ->
                    val scan = state.value.localDiscovery
                    if (owner == generation && scan?.id == id && scan.running) {
                        val row = event(LOCAL_DISCOVERY_RESULT).put("scan_id", id)
                            .localDiscoveryExchange(exchange, role, observation)
                        store.append(row, owner, recording)
                        val requested = role.isRequested
                        val updated = if (!requested) scan.copy(serviceChecks = scan.serviceChecks + 1) else scan.copy(
                            attempted = scan.attempted + 1,
                            supported = if (exchange.status == KwpLocalStatus.SUPPORTED)
                                scan.supported + exchange.request.wire else scan.supported,
                            negatives = scan.negatives + if (exchange.status == KwpLocalStatus.NEGATIVE_RESPONSE) 1 else 0,
                            noData = scan.noData + if (exchange.status == KwpLocalStatus.NO_DATA) 1 else 0
                        )
                        val sample = if (requested) KwpObservedProfile.capture(exchange) else null
                        state.update { snapshot ->
                            val currentProfile = snapshot.observedEcu?.takeIf { it.connectionEpoch == owner }
                            val updatedProfile = if (sample != null) {
                                (currentProfile ?: KwpObservedSnapshot(owner)).withSample(sample)
                            } else currentProfile
                            snapshot.copy(localDiscovery = updated.copy(
                                currentRequest = null, requestStartedNanos = null, observation = observation
                            ), observedEcu = updatedProfile)
                        }
                    }
                })
                if (owner == generation) {
                    finishLocalDiscovery(end)
                    if (end == KwpLocalEnd.ADAPTER_TIMEOUT) lost(owner, "Поиск ECU: ELM не вернул приглашение")
                }
            }
        }
    }

    override fun stopLocalDiscovery() {
        state.update { snapshot ->
            val scan = snapshot.localDiscovery
            if (scan?.running == true) snapshot.copy(localDiscovery = scan.copy(stopRequested = true)) else snapshot
        }
    }

    private fun JSONObject.localDiscovery(scan: LocalDiscoveryProgress): JSONObject =
        put("scan_id", scan.id).put("scan_range", scan.plan.kind)
            .put("scan_total", scan.plan.requests.size).put("scan_attempted", scan.attempted)
            .put("scan_service_checks", scan.serviceChecks)
            .explorerObservation(scan.observation)
            .apply { scan.currentRequest?.let { explorerRequest(it) } }

    private fun finishLocalDiscovery(end: KwpLocalEnd, detail: String? = null) {
        val scan = state.value.localDiscovery?.takeIf { it.running } ?: return
        val error = runCatching {
            val snapshot = state.value
            val observed = snapshot.observedEcu?.takeIf { it.connectionEpoch == generation }
            val identificationStatus = observed?.identificationStatus ?: snapshot.vehicleProfile.ecuStatus
            val row = event("kwp_local_discovery_end").localDiscovery(scan).put("status", end.name)
                .put("detail", detail ?: JSONObject.NULL).put("ecu_identification_status", identificationStatus)
            scan.requestStartedNanos?.let { row.put("latency_ms", (System.nanoTime() - it) / 1_000_000.0) }
            store.append(row, generation)
            if (observed != null) {
                val entry = event("kwp_observed_ecu").put("scan_id", scan.id).observedEcu(observed, snapshot.vehicleProfile.ecuStatus)
                store.append(entry, generation)
            }
        }.exceptionOrNull()
        state.update {
            it.copy(localDiscovery = scan.copy(end = end),
                error = error?.let { e -> "Не удалось сохранить итог поиска: ${e.message}" } ?: it.error)
        }
    }

    override fun startPassiveDiagnostics(scenario: PassiveScenario) {
        synchronized(passiveLock) {
            val current = state.value
            val recording = store.active ?: return
            val owner = generation
            if (passiveRun != null || !current.connected || !current.legacyProfile || !current.polling ||
                current.busy || current.dataSource == "recording") return

            val run = PassiveRun(java.util.UUID.randomUUID().toString(), owner, recording, PassiveMonitor(scenario))
            try {
                store.append(event("passive_diagnostics_start").passiveRun(run), owner, recording)
            } catch (e: Exception) {
                state.update { it.copy(error = "Не удалось начать наблюдение: ${e.message}") }
                return
            }
            passiveRun = run
            state.update { it.copy(passiveDiagnostics = PassiveUiState(scenario, active = true)) }
        }
    }

    override fun stopPassiveDiagnostics() { finishPassiveDiagnostics("USER_STOP") }

    private fun JSONObject.passiveRun(run: PassiveRun): JSONObject =
        put("passive_run_id", run.id).put("passive_scenario", run.monitor.scenario.name)

    private fun finishPassiveDiagnostics(reason: String) {
        synchronized(passiveLock) {
            val run = passiveRun ?: return
            passiveRun = null
            val error = runCatching {
                val row = event("passive_diagnostics_end").passiveRun(run).put("status", reason)
                    .put("count", state.value.passiveDiagnostics?.count ?: 0)
                store.append(row, run.owner, run.recording)
            }.exceptionOrNull()
            state.update { it.copy(passiveDiagnostics = it.passiveDiagnostics?.copy(active = false, lastStatus = reason),
                error = error?.let { e -> "Не удалось сохранить итог наблюдения: ${e.message}" } ?: it.error) }
        }
    }

    private fun observePassive(
        owner: Long, row: (PassiveMonitor) -> JSONObject?
    ) {
        synchronized(passiveLock) {
            val run = passiveRun
            if (run == null || owner != generation || owner != run.owner || store.active != run.recording) return
            try {
                val sample = row(run.monitor) ?: return
                store.append(sample.passiveRun(run), owner, run.recording)
                state.update {
                    it.copy(passiveDiagnostics = it.passiveDiagnostics?.let { status ->
                        status.copy(count = status.count + 1, lastStatus = sample.optString("status"),
                            lastRequest = sample.optString("command"))
                    })
                }
            } catch (e: Exception) {
                passiveRun = null
                state.update { it.copy(passiveDiagnostics = it.passiveDiagnostics?.copy(active = false,
                    lastStatus = "Ошибка записи"), error = "Не удалось сохранить отсчёт: ${e.message}") }
            }
        }
    }

    override fun legacyProbe() = perform("Проверка K-line…") { runLegacyProbe(includeB2 = true) }
    private suspend fun runLegacyProbe(
        newSession: Boolean = true, owner: Long = generation, includeB2: Boolean = false,
        blocks: Set<KwpPollingBlock> = KwpPollingBlock.standardCycle
    ): KwpProbeReport {
        if(owner!=generation)return KwpProbeReport(false,"Соединение заменено",emptyList())
        if(!readingAllowed()){state.update{it.copy(status="Опрос не начат: фоновая служба выключена")};return KwpProbeReport(false,"Опрос не начат: фоновая служба выключена",emptyList())}
        legacyStop.set(false)
        val previousManualEcu=state.value.manualEcu.takeIf{state.value.legacyProfile && it=="10"}
        if(newSession || store.active==null){
            finishPassiveDiagnostics("SESSION_REPLACED")
            store.start(state.value.transport,owner,state.value.dataSource);maintainStorage()
        }
        if (!state.value.backgroundRequested && state.value.backgroundEnabled && appInForeground) {
            withContext(Dispatchers.Main.immediate) { startBackgroundIfEnabled() }
        }
        state.update { it.copy(legacyProfile=true,legacyRunning=true,kwpDtcRead=null,dtcClearStatus=null,kwpCycleMs=null,kwpBlocks=emptyList(),kwpReadings=LegacyKwpDecoder.unavailable(Instant.now().toString(),"AWAITING_DATA").filter { reading -> blocks.any { it.command == reading.metric.request } },inventorySamples=emptyList(),inventoryPhase="",inventoryCompleted=0,inventoryTotal=0,inventoryPid=null,ecuStatus="Ответ K-line ECU ещё не получен",protocol="KWP fast init: выбран профиль, ECU не подтверждён",protocolNumber=5,support=emptyList(),readings=emptyList(),dtcs=emptyList(),dtcStatus=emptyMap(),manualEcu=previousManualEcu,recording=store.active,sessions=store.list()) }
        store.append(event("kwp_probe_start").put("validation",LegacyKwpDecoder.VALIDATION).put("ecu_target","10").put("read_requests",JSONArray(blocks.map { it.command.wire })).put("decoder_id",LegacyKwpDecoder.ID).put("decoded_values","candidate"),owner)
        try {
            val probe=LegacyKwpProbe(query={query(it,owner)},onBlock={acceptKwpBlock(it,owner)})
            fun allowed() = owner==generation && readingAllowed() && !legacyStop.get()
            val result=probe.run(blocks) { !allowed() }
            if (includeB2 && allowed() && state.value.dataSource != "recording" && KwpPollRecovery.recognized(result)) {
                probe.readB2()
            }
            if(owner==generation && readingAllowed() && !legacyStop.get())updateProtocol()
            if(result.complete && owner==generation)recoveryProfile(true, owner)
            if(!result.complete)invalidateKwp("Неполный проход: ${result.detail}",owner)
            if(owner==generation) {
                state.update { it.copy(ecuStatus=if(result.ecuResponded)"Получен K-line ответ ECU 10; вариант блока не установлен"else"K-line ECU не подтверждён",status=if(it.kwpReadings.any{v->v.status=="UNRECOGNIZED_LAYOUT"})"ECU ответил, но разметка блока не совпала: числа этого блока скрыты, raw сохранён"else result.detail) }
                store.append(event("kwp_probe_end").put("status",if(result.ecuResponded)"ECU_RESPONDED"else"UNCONFIRMED").put("ecu",if(result.ecuResponded)"10"else JSONObject.NULL).put("detail",result.detail),owner)
            }
            return result
        } catch(e:Exception) {
            invalidateKwp(e.message ?: "Ошибка обмена",owner)
            store.append(event("kwp_probe_interrupted").put("status","INTERRUPTED").put("detail",e.message ?: e.javaClass.simpleName),owner)
            throw e
        } finally { if(owner==generation)state.update{it.copy(legacyRunning=false,sessions=store.list())} }
    }
    private fun acceptKwpBlock(block: KwpBlock, owner: Long, tracker: ColdStartTracker? = null) {
        if(owner!=generation)return
        val values=LegacyKwpDecoder.decode(block.reply,Instant.now().toString())
        if (state.value.polling) store.active?.let { dtcContext.sample(owner, it, block) }
        state.update { it.copy(kwpBlocks=it.kwpBlocks.filterNot{b->KwpResponses.baseCommand(b.reply.command)==KwpResponses.baseCommand(block.reply.command)}+block,
            kwpReadings=(it.kwpReadings.filterNot{v->v.metric.request==KwpResponses.baseCommand(block.reply.command)}+values).sortedBy{v->LegacyKwpDecoder.metrics.indexOf(v.metric)}) }
        val frames=JSONArray(block.messages.map{m->JSONObject().put("raw_hex",m.rawHex).put("obd_payload_hex",m.payload.joinToString(""){"%02X".format(it)}).put("payload_boundary_known",m.payloadBoundaryKnown)})
        store.append(event("kwp_block").put("command",block.reply.command.wire).put("command_id",block.reply.commandId).put("status",block.status).put("ecu",if(block.messages.map{it.ecu}.distinct()==listOf("10"))"10"else JSONObject.NULL).put("raw_layer","obd_frame").put("raw_text",block.reply.body).put("raw_hex",block.messages.joinToString("\n"){it.rawHex}).put("obd_payload_hex",block.messages.joinToString(" | "){m->m.payload.joinToString(""){"%02X".format(it)}}).put("frames",frames).put("value",JSONObject.NULL).put("unit",JSONObject.NULL).put("detail",block.issues.joinToString("; ")).exchangeTime(block.reply.timing),owner)
        if (passiveRun != null) observePassive(owner) { monitor ->
            monitor.observe(block)?.let { event("passive_diagnostics_sample").passiveSample(it) }
        }
        val rates=values.associate { reading ->
            val rate=tracker?.sampleRate(reading.metric.id,reading.timing?.receivedNanos,reading.value!=null)
            val row=KwpReadingExport.event(event("kwp_reading"),reading,block.reply.commandId,block.reply.command)
            if(tracker!=null)row.put("sample_hz",rate ?: JSONObject.NULL)
            store.append(row,owner)
            reading.metric.id to rate
        }
        if(tracker!=null)state.update { s ->
            s.copy(coldRates=(s.coldRates-rates.keys)+rates.mapNotNull{(id,hz)->hz?.let{id to it}})
        }
    }
    private fun invalidateKwp(reason: String, owner: Long) {
        if(owner!=generation || !state.value.legacyProfile || state.value.kwpReadings.all{it.status=="STALE_OR_INTERRUPTED"})return
        val activeMetrics = state.value.kwpReadings.map { it.metric }.toSet()
        val values = LegacyKwpDecoder.unavailable(Instant.now().toString(), "STALE_OR_INTERRUPTED")
            .filter { it.metric in activeMetrics }
        state.update{it.copy(kwpReadings=values,kwpCycleMs=null,observedEcu=null,coldRates=emptyMap(),coldMode01=emptyMap(),coldPhase=null)}
        values.forEach{store.append(KwpReadingExport.event(event("kwp_reading").put("detail",reason),it,null),owner)}
    }
    override fun setKwpPollingMode(mode: KwpPollingMode) {
        if(!state.value.busy && !state.value.polling)state.update{it.copy(kwpPollingMode=mode)}
    }
    private val coldComparisonPids=setOf(StartPid.RPM,StartPid.RAIL_GAUGE,StartPid.RAIL_ABSOLUTE)
    @Volatile private var compareColdStart=false

    @Volatile private var recordColdB2 = false

    override fun startColdStart(compareMode01: Boolean, recordB2: Boolean) {
        val s=state.value
        if(!s.connected || s.busy || s.polling || !s.legacyProfile || s.dataSource=="recording")return
        compareColdStart=compareMode01 && s.mode01Comparable
        recordColdB2 = recordB2
        state.update{it.copy(coldStart=true,coldRates=emptyMap(),coldMode01=emptyMap(),coldPhase=null,
            coldGlowCoverage=if(recordB2) ColdGlowCoverage.NO_VALID_B2 else ColdGlowCoverage.NOT_REQUESTED,
            rpmMinStep=null,rpmNonMultipleOf32=false)}
        startKwpPolling()
    }

    override fun setKwpPollingBlock(block: KwpPollingBlock, enabled: Boolean) {
        val current = state.value
        if (current.busy || current.polling || poll?.isActive == true) return
        val selected = if (enabled) current.kwpPollingBlocks + block else current.kwpPollingBlocks - block
        if (selected.isEmpty() || selected == current.kwpPollingBlocks) return
        preferences.edit { putStringSet(KWP_POLL_BLOCKS, selected.map { it.name }.toSet()) }
        state.update { it.copy(kwpPollingBlocks = selected) }
    }

    private fun startKwpPolling() = perform("Подготовка K-line-опроса…") {
        val owner=generation
        val result=if(state.value.coldStart)prepareColdStart(owner) else runLegacyProbe(blocks=state.value.kwpCycleBlocks)
        beginKwpPolling(result,owner)
    }

    private suspend fun prepareColdStart(owner: Long): KwpProbeReport {
        val bound=engine ?: return KwpProbeReport(false,"Адаптер отключён",emptyList())
        val s=state.value
        store.start(s.transport,owner,s.dataSource)
        maintainStorage()
        state.update{it.copy(recording=store.active,sessions=store.list(),markers=emptyList())}
        legacyStop.set(false)
        var initialized: KwpProbeReport?=null
        fun allowed() = owner==generation && state.value.connected && readingAllowed() && !legacyStop.get()
        val access=KwpSessionAccess(query={query(it,owner,bound)},reinitialize={
            state.update{it.copy(mode01Comparable=false)}
            runLegacyProbe(newSession=false,owner=owner).also{initialized=it}.complete
        })
        val ready=access.ensure(::allowed)
        initialized?.let{return it}
        if(!ready)return KwpProbeReport(false,"K-line не готов к записи",emptyList())
        val reader=LegacyKwpProbe(query={query(it,owner,bound)},onBlock={acceptKwpBlock(it,owner)})
        val report=reader.readCycle{!allowed()}
        if(KwpPollRecovery.recognized(report) || !allowed())return report
        state.update{it.copy(mode01Comparable=false)}
        return runLegacyProbe(newSession=false,owner=owner)
    }

    private fun beginKwpPolling(result: KwpProbeReport,owner: Long): Boolean {
        val s = state.value
        val cycleBlocks = s.kwpCycleBlocks
        val probe = result.copy(requested = cycleBlocks)
        val cycleCommands = cycleBlocks.map { it.command }.toSet()
        if (owner != generation || !s.connected || poll?.isActive == true || !probe.complete ||
            !readingAllowed() || legacyStop.get() ||
            s.kwpReadings.any { it.metric.request in cycleCommands && it.status == "UNRECOGNIZED_LAYOUT" }) return false
        val cold = s.coldStart
        val captureColdB2 = cold && recordColdB2
        val selected = if (cold) {
            if (captureColdB2) KwpPollingBlock.all else KwpPollingBlock.standardCycle
        } else s.kwpPollingBlocks
        val selectedCommands = selected.map { it.command }.toSet()
        val mode=if(cold) {
            if(probe.singleResponseEligible)KwpPollingMode.FAST else KwpPollingMode.COMPATIBLE
        } else s.kwpPollingMode
        val supported=if(cold && compareColdStart && s.mode01Comparable)verifiedMode01(s) else emptySet()
        if(mode.singleResponse && !probe.singleResponseEligible) {
            state.update{it.copy(error="Ускорение ELM требует одного полного ответа на блок. Выберите совместимый режим",status="Быстрый опрос не начат")}
            return false
        }
        state.update { it.copy(
            polling = true, engineStopAutoPaused = false, kwpCycleMs = null,
            status = if (cold) "Запись запуска двигателя" else "K-line: предварительные показания, режим ${mode.name}",
            kwpBlocks = it.kwpBlocks.filter { block -> KwpResponses.baseCommand(block.reply.command) in selectedCommands },
            kwpReadings = it.kwpReadings.filter { reading -> reading.metric.request in selectedCommands }
        ) }
        if(cold)store.append(event("cold_start_begin").put("mode01_comparison",supported.any{it in coldComparisonPids})
            .put("b2_research", captureColdB2).put("phase_confidence","HEURISTIC")
            .put("glow_coverage", s.coldGlowCoverage?.name),owner)
        store.append(event("kwp_poll_start").put("decoder_id",LegacyKwpDecoder.ID).put("cycle_delay_ms",mode.cycleDelayMs).put("polling_mode",mode.name).put("single_response_hint",mode.singleResponse)
            .put("poll_blocks", JSONArray(KwpPollingBlock.entries.filter { it in selected }.map { it.name }))
            .put("cycle_blocks", JSONArray(KwpPollingBlock.entries.filter { it in cycleBlocks }.map { it.name })),owner)
        poll=sessionScope.launch(Dispatchers.IO) {
            var reason="Пауза после ответа"
            var autoPause: EngineStopAutoPause? = null
            var autoPaused = false
            var previousCycleNanos=System.nanoTime()
            var previousEngineState: EngineStateCandidate? = null
            var runningObserved = false
            var stoppedSince: Long? = null
            var nextB2Nanos: Long? = if (!cold && KwpPollingBlock.B2 in selected &&
                KwpPollingBlock.B2 !in cycleBlocks) System.nanoTime() else null
            var coldB2Available = captureColdB2
            val mil = KwpMilTrigger()
            var lastWatchMode = s.dtcWatchMode
            try {
                var tracker=if(cold)ColdStartTracker() else null
                val resolution=RpmResolution()
                var optional=ColdStartPidSchedule(supported)
                val reader=LegacyKwpProbe(query={query(it,owner)},onBlock={acceptKwpBlock(it,owner,tracker)})
                while(isActive && readingAllowed() && !legacyStop.get() && state.value.polling && owner==generation) {
                    var cycle=reader.readCycle(mode,cycleBlocks){!readingAllowed() || legacyStop.get() || !state.value.polling || owner!=generation}
                    if(!readingAllowed() || legacyStop.get() || !state.value.polling || owner!=generation)break
                    if(!cycle.complete || state.value.kwpReadings.any{it.metric.request in cycleCommands && it.status=="UNRECOGNIZED_LAYOUT"}) {
                        autoPause?.interrupt()
                        mil.reset()
                        previousEngineState = null
                        val last=cycle.blocks.lastOrNull()
                        reason=if(cycle.complete)"Опрос остановлен: разметка блока изменилась. Сырые данные сохранены"else"Опрос остановлен: ${last?.reply?.command?.wire ?: cycleBlocks.joinToString("/")}: ${last?.status ?: "INCOMPLETE"}. ${last?.reply?.body?.take(160).orEmpty()}. Сырые данные сохранены"
                        invalidateKwp(reason,owner)
                        if(cold) {
                            tracker=ColdStartTracker()
                            optional=ColdStartPidSchedule(emptySet())
                            state.update{it.copy(mode01Comparable=false)}
                        }
                        val sinceStop = stoppedSince?.let { System.nanoTime() - it }
                        if (state.value.dataSource != "recording" && KwpPollRecovery.possibleKeyOff(cycle, sinceStop)) {
                            reason = "ECU перестал отвечать после остановки двигателя. Возможно, зажигание выключено"
                            store.append(event("kwp_silence").put("reason_code", "POSSIBLE_KEY_OFF")
                                .put("stopped_for_ms", sinceStop?.div(1_000_000L))
                                .put("command_id", last?.reply?.commandId).put("detail", reason), owner)
                            dtcContext.finish("POSSIBLE_KEY_OFF")
                            state.update { it.copy(ecuStatus = reason, status = reason, error = null) }
                            break
                        }
                        stoppedSince = null
                        runningObserved = false
                        if(KwpPollRecovery.eligible(cycle) && state.value.autoReconnect && state.value.dataSource!="recording") {
                            marker("ecu_no_data",reason)
                            state.update{it.copy(ecuRecovering=true,busy=true,error=null,kwpDtcRead=null,dtcWatchStatus="Пауза: ECU не отвечает")}
                            val recovered=try {
                                KwpPollRecovery().run({query(it,owner)},mode,
                                    {owner==generation && state.value.polling && state.value.autoReconnect && readingAllowed() && !legacyStop.get()},
                                    {attempt->state.update{it.copy(status="Восстановление K-line: попытка $attempt из 3")};marker("ecu_recovery_attempt","Попытка $attempt из 3; прежнее соединение Bluetooth")},
                                    {acceptKwpBlock(it,owner)}, requested = cycleBlocks)
                            } finally { if(owner==generation)state.update{it.copy(ecuRecovering=false,busy=false)} }
                            if(owner!=generation || !state.value.polling || !readingAllowed() || legacyStop.get())break
                            if(recovered!=null) {
                                cycle=recovered
                                marker("ecu_recovery_success","Проверены блоки ${cycleBlocks.joinToString("/")}; запись и опрос продолжаются")
                                state.update{it.copy(error=null,status="K-line восстановлен; опрос продолжен")}
                            } else {
                                reason="K-line не восстановлен после ограниченных попыток. Проверьте зажигание и запустите опрос вручную"
                                invalidateKwp(reason,owner);state.update{it.copy(error=reason,status=reason)};break
                            }
                        } else { state.update{it.copy(status=reason,error=reason)};break }
                    }
                    val now=System.nanoTime()
                    val elapsedMs=(now-previousCycleNanos)/1_000_000.0
                    previousCycleNanos=now
                    state.update{it.copy(kwpCycleMs=elapsedMs)}
                    store.append(event("kwp_poll_cycle").put("status","COMPLETE").put("cycle_ms",elapsedMs).put("cycle_hz",1000.0/elapsedMs).put("cycle_delay_ms",mode.cycleDelayMs).put("polling_mode",mode.name).put("single_response_hint",mode.singleResponse).put("command_ids",JSONArray(cycle.blocks.map{it.reply.commandId})),owner)
                    val b1ForState = cycle.blocks.firstOrNull {
                        KwpResponses.baseCommand(it.reply.command) == LegacyKwpCommand.BLOCK_B1
                    }
                    val engineState = b1ForState?.let(KwpResearchProfile::state) ?: EngineStateCandidate.UNKNOWN
                    if (engineState == EngineStateCandidate.RUNNING) runningObserved = true
                    if (runningObserved && engineState == EngineStateCandidate.STOPPED) {
                        if (stoppedSince == null) stoppedSince = b1ForState?.reply?.timing?.receivedNanos ?: now
                    } else {
                        stoppedSince = null
                    }
                    if (b1ForState != null && engineState != previousEngineState) {
                        previousEngineState = engineState
                        val timing = b1ForState.reply.timing
                        val transition = event("kwp_engine_state_transition")
                            .put("phase", engineState.name)
                            .put("phase_confidence", MeasurementConfidence.EMPIRICALLY_SUPPORTED.name)
                            .put("decoder_id", KwpResearchProfile.ID)
                            .put("command_id", b1ForState.reply.commandId).exchangeTime(timing)
                        timing?.receivedAt?.let { transition.put("timestamp", it) }
                        store.append(transition, owner)
                    }
                    dtcFollowup?.let { followup ->
                        dtcFollowup=null
                        if(followup.epoch==owner && System.nanoTime()<=followup.deadline)marker("dtc_followup","Первый полный цикл телеметрии после DTC",followup.marker)
                    }
                    if(owner!=generation || !state.value.polling || !readingAllowed() || legacyStop.get())break
                    val activeTracker=tracker
                    if(activeTracker!=null) {
                        val b1 = checkNotNull(b1ForState)
                        val rpm=state.value.kwpReadings.firstOrNull{it.metric.id=="rpm"}
                        val rpmValue=rpm?.value
                        val sampledAt=rpm?.timing?.receivedNanos
                        if(rpm!=null && rpmValue!=null && sampledAt!=null) {
                            val phase=activeTracker.phase(rpmValue,sampledAt)
                            if(phase!=state.value.coldPhase) {
                                state.update{it.copy(coldPhase=phase)}
                                store.append(event("cold_start_phase").put("phase",phase.name)
                                    .put("phase_confidence","HEURISTIC").put("command_id",b1.reply.commandId)
                                    .put("timestamp",rpm.updated).put("value",rpmValue).put("unit",rpm.metric.unit)
                                    .exchangeTime(rpm.timing),owner)
                            }
                        } else if(state.value.coldPhase!=null) {
                            tracker=ColdStartTracker()
                            state.update{it.copy(coldPhase=null,coldRates=emptyMap())}
                        }
                        if (coldB2Available) {
                            val b2 = reader.readB2()
                            val data = b2.messages.firstOrNull()?.payload?.drop(2)
                                ?.takeIf { b2.status == "RAW_RECEIVED" && it.size == 26 }
                            coldB2Available = data != null
                            if (data != null && owner == generation) {
                                val coverage = ColdGlowCoverage.PARTIAL_FROM_FIRST_B2
                                state.update { it.copy(coldGlowCoverage = coverage) }
                                store.append(event("kwp_cold_b2_sample").put("command_id", b2.reply.commandId)
                                    .put("b1_command_id", b1.reply.commandId).put("engine_state_candidate", engineState.name)
                                    .put("glow_coverage", coverage.name)
                                    .put("offsets", JSONArray(listOf(13, 14, 15, 23)))
                                    .put("raw_values", JSONArray(listOf(data[13], data[14], data[15], data[23])))
                                    .exchangeTime(b2.reply.timing), owner)
                            }
                        }
                        optional.next()?.let { pid ->
                            delay(20)
                            if(owner!=generation || !state.value.polling || !readingAllowed() || legacyStop.get())return@let
                            val request=StartPidRequest(pid.id)
                            val sample=StartPidDiscovery.interpret(request,query(request,owner),5,"10")
                            val rate=activeTracker.sampleRate(pid.metricId,sample.reply?.timing?.receivedNanos,sample.value!=null)
                            if(sample.evidence!=PidEvidence.SUPPORTED)optional.stopPolling(pid)
                            if(sample.evidence==PidEvidence.SESSION_INCOMPATIBLE) {
                                optional=ColdStartPidSchedule(emptySet())
                                state.update{it.copy(mode01Comparable=false,coldMode01=emptyMap(),
                                    coldRates=it.coldRates-coldComparisonPids.map{p->p.metricId}.toSet(),
                                    mode01Status="Mode 01 недоступен. Продолжается OEM-опрос.")}
                            }
                            acceptColdMode01(pid,sample,rpm,b1,resolution,rate,owner)
                            if(sample.transportOutOfSync)throw IOException("Mode 01: тайм-аут без завершения ответа ELM")
                        }
                    } else if (s.dataSource != "recording") {
                        if (b1ForState != null && state.value.autoPauseOnEngineStop) {
                            val timer = autoPause ?: EngineStopAutoPause().also { autoPause = it }
                            val receivedNanos = b1ForState.reply.timing?.receivedNanos
                            val rpm = state.value.kwpReadings.firstOrNull {
                                it.metric.id == "rpm" && it.status == "CANDIDATE_VALUE" &&
                                    it.timing?.receivedNanos == receivedNanos
                            }
                            if (timer.observe(rpm?.value, receivedNanos) && pauseAfterEngineStop(owner)) {
                                reason = ENGINE_STOP_AUTO_PAUSE_TEXT
                                autoPaused = true
                                break
                            }
                        } else {
                            autoPause = null
                        }
                        if (owner != generation || !state.value.polling || !readingAllowed() || legacyStop.get()) break
                        val watchMode = state.value.dtcWatchMode
                        if (watchMode != lastWatchMode) {
                            mil.reset()
                            lastWatchMode = watchMode
                        }
                        val timedRead = watchMode.seconds?.let(dtcWatch::due) == true
                        if (timedRead) readWatchedDtc(owner)
                        if (owner != generation || !state.value.polling || !readingAllowed() || legacyStop.get()) break

                        val due = nextB2Nanos
                        val b2 = cycle.blocks.firstOrNull { it.reply.command == LegacyKwpCommand.BLOCK_B2 }
                            ?: if (!timedRead && due != null && System.nanoTime() - due >= 0L) {
                                reader.readB2().also { sample ->
                                    nextB2Nanos = if (sample.status == "RAW_RECEIVED") System.nanoTime() + 1_000_000_000L else null
                                }
                            } else null
                        val rise = b2?.let(mil::observe)
                        if (rise != null && owner == generation && readingAllowed() && !legacyStop.get() && state.value.polling) {
                            if (state.value.dtcWatchMode == DtcWatchMode.CHECK_ENGINE && dtcWatch.dueForMil(rise.firstHighAtNanos)) {
                                readWatchedDtc(owner, rise)
                            } else {
                                captureDtcContext(owner, rise, null)
                            }
                        }
                    }
                }
            } catch(e:CancellationException){throw e}
            catch(e:Exception){reason=e.message ?: "Ошибка K-line-опроса";if(owner==generation){invalidateKwp(reason,owner);lost(owner,reason)}}
            finally { if(owner==generation){
                state.update{it.copy(polling=false)}
                if(cold)store.append(event("cold_start_end").put("detail",reason)
                    .put("glow_coverage", state.value.coldGlowCoverage?.name),owner)
                val end = event("kwp_poll_end").put("detail", reason)
                if (autoPaused) end.put("reason_code", "ENGINE_STOP_AUTO_PAUSE")
                store.append(end, owner)
            } }
        }
        return true
    }
    private fun acceptColdMode01(pid: StartPid, sample: StartPidResult, rpm: KwpReading?, b1: KwpBlock,
        resolution: RpmResolution, rate: Double?, owner: Long) {
        if(owner!=generation)return
        val received=sample.reply?.timing?.receivedNanos
        val row=event("cold_start_pid").mode01(sample).put("sample_hz",rate ?: JSONObject.NULL)
        sample.reply?.timing?.receivedAt?.let{row.put("timestamp",it)}
        if(pid==StartPid.RPM) {
            sample.value?.let(resolution::observe)
            val delta=rpm?.timing?.receivedNanos?.let{first->received?.let{(it-first)/1_000_000.0}}
            row.put("oem_command_id",b1.reply.commandId).put("oem_raw_hex",rpm?.rawHex ?: JSONObject.NULL)
                .put("oem_rpm",rpm?.value ?: JSONObject.NULL).put("observation_delta_ms",delta ?: JSONObject.NULL)
                .put("comparison_status",if(delta!=null && rpm.value!=null && sample.value!=null)"SEQUENTIAL"else"INCOMPLETE")
                .put("rpm_min_step",resolution.minStep ?: JSONObject.NULL)
                .put("rpm_non_multiple_of_32",resolution.nonMultipleOf32)
                .put("phase",state.value.coldPhase?.name ?: JSONObject.NULL)
        }
        store.append(row,owner)
        state.update { s ->
            val rates=s.coldRates-pid.metricId
            s.copy(coldMode01=s.coldMode01+(pid to sample),coldRates=if(rate==null)rates else rates+(pid.metricId to rate),
                rpmMinStep=resolution.minStep,rpmNonMultipleOf32=resolution.nonMultipleOf32)
        }
    }

    override fun stopLegacy() { if(state.value.legacyRunning){legacyStop.set(true);state.update{it.copy(status="Остановка K-line после текущего ответа…")}} }
    override fun restoreStandard() = perform("Возврат стандартного OBD-профиля…") {
        finishPassiveDiagnostics("PROFILE_CHANGED")
        store.start(state.value.transport,generation,state.value.dataSource);maintainStorage()
        state.update { it.copy(recording=store.active,sessions=store.list()) }
        state.update{it.copy(coldStart=false,coldRates=emptyMap(),coldMode01=emptyMap(),coldPhase=null)}
        val owner = generation
        configureStandard(owner)
        recoveryProfile(false, owner)
    }
    private fun standardAction(title: String, block: suspend () -> Unit) {
        if(state.value.legacyProfile) return
        perform(title,block=block)
    }
    private fun parse(reply: ElmReply): ParseResult {
        if(reply.status!=ReplyStatus.OK) return ParseResult(emptyList(),listOf(reply.status.name))
        val parsed=ObdParser.parse(reply.body,state.value.protocolNumber)
        parsed.issues.forEach { diagnostic("${reply.command.wire}: $it") }
        return parsed
    }
    private fun applyBitmap(reply: ElmReply, base: Int) {
        val rows=parse(reply).messages.mapNotNull { message -> PidBitmap.decode(message.payload,base)?.let { Support(message.ecu,base,it) } }
        if(rows.isEmpty()) diagnostic("${reply.command.wire}: поддержка PID не установлена (${reply.status})")
        state.update { it.copy(support=it.support.filterNot { s -> s.base==base }+rows) }
        rows.forEach { store.append(event("bitmap").put("command",reply.command.wire).put("command_id",reply.commandId).put("ecu",it.ecu ?: JSONObject.NULL).put("base",it.base).put("supported",JSONArray(it.supported.sorted()))) }
    }
    private suspend fun refreshReadings(keepGoing: () -> Boolean = { true }) {
        for(def in StandardPids.dashboard) {
            if(!keepGoing())return
            val supported=state.value.support.filter { def.pid in it.supported }.map { it.ecu }
            if(supported.isEmpty()) {
                val known=state.value.support.any { it.base==0 }
                setReading(Reading(null,def.pid,def.title,null,def.unit,if(known) "Не поддерживается отвечавшими ECU" else "Поддержка не установлена",Instant.now().toString()),null)
                continue
            }
            val r=query(def.command);val messages=parse(r).messages
            for(ecu in supported) {
                val message=messages.firstOrNull { it.ecu==ecu && it.payload.take(2)==listOf(0x41,def.pid) }
                val value=message?.let { def.decode(it.payload.drop(2)) }
                val negative=messages.any { it.ecu==ecu && it.payload.firstOrNull()==0x7F }
                val status=if(value!=null) "Получено" else if(negative) "Отрицательный ответ ECU" else if(r.status!=ReplyStatus.OK) r.status.name else "Нет полного ответа этого ECU"
                setReading(Reading(ecu,def.pid,def.title,value,def.unit,status,Instant.now().toString()),r,message)
            }
        }
    }
    private fun setReading(reading: Reading, reply: ElmReply?, message: ObdMessage? = null) {
        state.update { it.copy(readings=it.readings.filterNot { r -> r.ecu==reading.ecu && r.pid==reading.pid }+reading) }
        store.append(event("reading").put("timestamp",reading.updated).put("command",reply?.command?.wire ?: "").put("command_id",reply?.commandId ?: JSONObject.NULL).put("ecu",reading.ecu ?: JSONObject.NULL).put("pid","%02X".format(reading.pid)).put("value",reading.value ?: JSONObject.NULL).put("unit",reading.unit).put("status",reading.status).put("raw_layer","obd_frame").put("raw_hex",message?.rawHex ?: JSONObject.NULL).put("obd_payload_hex",message?.payload?.joinToString(""){"%02X".format(it)} ?: JSONObject.NULL).put("raw_text",reply?.body ?: ""))
    }
    private suspend fun ensureDtcSession(owner: Long): Boolean {
        val bound=engine ?: return false
        if(owner!=generation || !appInForeground)return false
        legacyStop.set(false)
        if(store.active==null) {
            store.start(state.value.transport,owner,state.value.dataSource)
            state.update{it.copy(recording=store.active,sessions=store.list())}
        }
        return KwpSessionAccess(query={query(it,owner,bound)},reinitialize={
            diagnostic("Текущий K-line-сеанс не ответил; однократная инициализация перед DTC")
            runLegacyProbe(newSession=false,owner=owner,blocks=state.value.kwpCycleBlocks).complete
        }).ensure { owner==generation && appInForeground && state.value.connected && !legacyStop.get() }
    }
    override fun scanDtc() {
        if(state.value.coldStart && state.value.polling)return
        if(state.value.legacyProfile)perform("Чтение ошибок двигателя K-line…",resumePolling=true) {
            val owner=generation
            state.update{it.copy(dtcClearStatus=null)}
            dtcMarkerId=marker("dtc_read_start","Чтение текущего списка DTC")
            if(!ensureDtcSession(owner))return@perform
            val bound=engine ?: return@perform
            val read=KwpDtcService{query(it,owner,bound)}.read()
            acceptKwpDtc(read,owner)
            marker("dtc_read_result",read.detail,dtcMarkerId)
            state.update{it.copy(status=if(read.valid)"Список K-line получен. Кодов: ${read.codes.size}"else read.detail)}
        } else standardAction("Чтение DTC…") { val mark=marker("dtc_read_start","Чтение стандартных DTC");scanDtcInternal();marker("dtc_read_result","Чтение стандартных DTC завершено",mark);state.update{it.copy(status="Чтение DTC завершено")} }
    }
    private suspend fun readWatchedDtc(owner: Long, rise: KwpMilRise? = null) {
        val detail = if (rise == null) "Плановое чтение между полными циклами B0/B1" else "Check Engine: устойчивый переход B2[24] 0→1"
        val started = marker("dtc_watch_start", detail)
        if (rise != null) captureDtcContext(owner, rise, null)
        val read=KwpDtcService{query(it,owner)}.read()
        if(owner!=generation)return
        val change = acceptKwpDtc(read, owner, watched = true, milCommandId = rise?.confirmedByCommandId)
        if (rise == null && change?.after?.isNotEmpty() == true) captureDtcContext(owner, null, read)
        if(!read.valid)marker("dtc_watch_unconfirmed",read.detail,started)
    }

    private fun captureDtcContext(owner: Long, rise: KwpMilRise?, read: KwpDtcRead?) {
        val session = store.active ?: return
        val now = rise?.firstHighAtNanos ?: read?.reply?.timing?.receivedNanos ?: return
        val entry = event("kwp_dtc_context_start")
            .put("connection_state", if (state.value.connected) "CONNECTED" else "DISCONNECTED")
            .put("mil_source", if (rise != null) "KWP_21B2_DATA_24_STABLE_RISE" else JSONObject.NULL)
            .put("mil_coverage", if (rise != null) "ECU_SIGNAL_OBSERVED" else "NO_EDGE_OBSERVED")
            .put("b2_command_id", rise?.confirmedByCommandId ?: JSONObject.NULL)
        dtcContext.trigger(owner, session, now, if (rise != null) "CHECK_ENGINE" else "DTC_LIST", entry, read)
    }

    private fun acceptKwpDtc(read: KwpDtcRead, owner: Long,watched:Boolean=false,milCommandId:Long?=null): DtcChange? {
        if(owner!=generation)return null
        store.active?.let { dtcContext.dtc(owner, it, read) }
        val status=if(read.valid)"Список подтверждён. Кодов: ${read.codes.size}. OEM-статусы без интерпретации"else "${read.status}: ${read.detail}"
        if(read.valid && !clearInFlight)unresolvedClear=false
        val observedAt=Instant.now().toString()
        val change=dtcWatch.observe(read,observedAt)
        state.update{it.copy(kwpDtcRead=read,dtcs=if(read.valid)read.codes else it.dtcs,dtcStatus=mapOf("KWP / ECU 10" to status),dtcWatchStatus=if(read.valid)"Прочитано ${displayTime(observedAt)} · кодов ${read.codes.size}"else "Чтение не подтверждено; следующий фоновый запрос не раньше 30 с")}
        if(watched) {
            store.append(event("dtc_watch_result").put("trigger", if(milCommandId==null) "INTERVAL" else "CHECK_ENGINE")
                .put("b2_command_id",milCommandId ?: JSONObject.NULL).put("status",read.status).put("command_id",read.reply.commandId).put("previous_valid_read_timestamp",change?.previousTimestamp ?: JSONObject.NULL).put("detected_at",observedAt).put("changed",change?.let { it.baseline || it.compositionChanged } ?: false)
                .put("status_changes", JSONArray(change?.statusChanges.orEmpty().map { delta ->
                    JSONObject().put("ecu", delta.ecu ?: JSONObject.NULL).put("code", delta.code)
                        .put("before", JSONArray(delta.before)).put("after", JSONArray(delta.after))
                })).put("baseline",change?.baseline ?: false).put("pre_clear_codes",change?.before?.let{JSONArray(it.map{d->d.code})} ?: JSONObject.NULL).put("post_clear_codes",if(read.valid)JSONArray(read.codes.map{it.code})else JSONObject.NULL).put("detail","Время обнаружения; точное время возникновения ECU не сообщает"),owner)
            if(change!=null) {
                val kind = when {
                    change.baseline -> "dtc_watch_baseline"
                    change.compositionChanged -> "dtc_watch_change"
                    else -> "dtc_watch_status_change"
                }
                val detail = when (kind) {
                    "dtc_watch_baseline" -> "Первый подтверждённый фоновый список: ${read.codes.joinToString { it.code }.ifBlank { "пусто" }}"
                    "dtc_watch_change" -> "Изменение состава: ${change.before.orEmpty().joinToString { it.code }.ifBlank { "пусто" }} → ${change.after.joinToString { it.code }.ifBlank { "пусто" }}"
                    else -> "Сырые статусы изменились: ${change.statusChanges.joinToString { it.code }}"
                }
                val id=marker(kind, detail, observationFrom=change.previousTimestamp, observationTo=change.timestamp)
                id?.let{dtcFollowup=DtcFollowup(it,owner,System.nanoTime()+30_000_000_000L)}
            }
        }
        store.append(event("dtc_result").put("command",KwpDtcCommand.READ.wire).put("command_id",read.reply.commandId).put("category","kwp-by-status").put("ecu",if(read.valid)"10"else JSONObject.NULL).put("status",read.status).put("count",if(read.valid)read.codes.size else JSONObject.NULL).put("raw_layer","obd_frame").put("raw_hex",read.frames.joinToString("\n"){it.rawHex}).put("raw_text",read.reply.body).put("detail",read.detail),owner)
        if (passiveRun != null) observePassive(owner) { monitor ->
            if (monitor.scenario != PassiveScenario.DTC_RECORDER) null else
                event("passive_diagnostics_sample").put("command", read.reply.command.wire)
                    .put("command_id", read.reply.commandId).put("status", read.status)
                    .put("raw_hex", read.frames.joinToString("\n") { it.rawHex }).put("raw_text", read.reply.body)
                    .put("passive_values", if (read.valid) JSONArray(read.codes.map { dtc ->
                        JSONObject().put("code", dtc.code).put("dtc_status_byte", dtc.statusByte ?: JSONObject.NULL)
                    }) else JSONObject.NULL).exchangeTime(read.reply.timing)
        }
        for(dtc in read.codes) {
            val definition=description(dtc.code,dtc.ecu)
            store.append(event("dtc").put("code",dtc.code).put("category",dtc.category).put("ecu",dtc.ecu).put("dtc_status_byte",dtc.statusByte).put("command",KwpDtcCommand.READ.wire).put("command_id",read.reply.commandId).put("raw_layer","obd_frame").put("raw_hex",read.frames.joinToString("\n"){it.rawHex}).put("description",definition?.description ?: JSONObject.NULL).put("manual",definition?.manual ?: JSONObject.NULL).put("manual_page",definition?.page ?: JSONObject.NULL).put("source_url",definition?.sourceUrl ?: JSONObject.NULL),owner)
        }
        return change
    }
    override fun clearKwpDtc(confirmed: Boolean, includePowertrain: Boolean) {
        if(state.value.coldStart && state.value.polling)return
        if(!confirmed || !state.value.legacyProfile || state.value.dataSource=="recording" || state.value.kwpDtcRead?.valid!=true || state.value.dtcs.isEmpty())return
        perform("Подготовка стирания DTC двигателя…",resumePolling=true) {
            val owner=generation
            if(!ensureDtcSession(owner))return@perform
            val bound=engine ?: return@perform
            var sent=false
            val result=try {
                val commands = if (includePowertrain) listOf(KwpDtcCommand.CLEAR, KwpDtcCommand.CLEAR_POWERTRAIN)
                    else listOf(KwpDtcCommand.CLEAR)
                KwpDtcService { query(it, owner, bound) }.clear(
                    confirmed = confirmed,
                    stillCurrent = {
                        owner == generation && appInForeground && !legacyStop.get() &&
                            state.value.connected && state.value.legacyProfile
                    },
                    saveBefore = { before ->
                        check(store.active != null) { "Не удалось сохранить список перед стиранием" }
                        acceptKwpDtc(before, owner)
                        store.append(event("dtc_clear_start").put("command", KwpDtcCommand.CLEAR.wire)
                            .put("ecu", "10").put("pre_clear_codes", JSONArray(before.codes.map { it.code }))
                            .put("clear_commands", JSONArray(commands.map { it.wire }))
                            .put("detail", "Пользователь подтвердил стирание DTC. Каждая команда отправляется один раз"), owner)
                        clearInFlight = true
                        dtcMarkerId = marker("dtc_clear_start", "Список DTC сохранён. Выбрано ${commands.joinToString { it.wire }}")
                        sent = true
                    },
                    includePowertrain = includePowertrain,
                    onClearExchange = { exchange ->
                        store.append(event("dtc_clear_group_result").put("ecu", "10")
                            .put("command", exchange.command.wire).put("status", exchange.status)
                            .put("command_id", exchange.reply?.commandId ?: JSONObject.NULL)
                            .put("raw_text", exchange.reply?.body ?: JSONObject.NULL)
                            .put("detail", exchange.acknowledgement.detail).exchangeTime(exchange.reply?.timing), owner)
                    }
                )
            } catch(e:CancellationException) {
                if(sent)runCatching{store.append(event("dtc_clear_result").put("status","OUTCOME_UNKNOWN").put("detail","Операция прервана; повторной отправки нет"),owner)}
                throw e
            }
            result.before?.let{if(state.value.kwpDtcRead?.reply?.commandId!=it.reply.commandId)acceptKwpDtc(it,owner)}
            result.after?.let{acceptKwpDtc(it,owner)}
            store.append(event("dtc_clear_result").put("command",KwpDtcCommand.CLEAR.wire).put("command_id",result.acknowledgement?.commandId ?: JSONObject.NULL).put("status",result.status.name).put("ecu","10").put("pre_clear_codes",JSONArray(result.before?.codes.orEmpty().map{it.code})).put("post_clear_codes",result.after?.takeIf{it.valid}?.let{JSONArray(it.codes.map{d->d.code})} ?: JSONObject.NULL).put("raw_text",result.acknowledgement?.body ?: JSONObject.NULL).put("detail",result.detail),owner)
            if(owner==generation) {
                clearInFlight=false
                unresolvedClear=result.status in listOf(KwpClearStatus.OUTCOME_UNKNOWN,KwpClearStatus.READBACK_UNCONFIRMED)
                marker("dtc_clear_result",result.status.name+": "+result.detail,dtcMarkerId)
                val unknown=result.status in listOf(KwpClearStatus.OUTCOME_UNKNOWN,KwpClearStatus.READBACK_UNCONFIRMED)
                state.update{it.copy(dtcClearStatus=result.detail,status=result.detail,kwpDtcRead=if(unknown)null else it.kwpDtcRead,dtcs=if(unknown)result.before?.codes.orEmpty()else it.dtcs,dtcStatus=if(unknown)mapOf("KWP / ECU 10" to "Список ДО операции; текущие DTC не подтверждены")else it.dtcStatus)}
                if(result.status in listOf(KwpClearStatus.OUTCOME_UNKNOWN,KwpClearStatus.READBACK_UNCONFIRMED)){bound.close();lost(owner,"${result.detail}. Подключитесь заново и прочитайте DTC")}
            }
        }
    }
    private suspend fun scanDtcInternal() {
        for((command,category) in listOf(Command.STORED_DTC to "confirmed",Command.PENDING_DTC to "pending",Command.PERMANENT_DTC to "permanent")) {
            val r=query(command)
            val service=when(command){Command.STORED_DTC->0x43;Command.PENDING_DTC->0x47;else->0x4A}
            val parsed=parse(r)
            val positives=parsed.messages.filter { it.payload.firstOrNull()==service }
            val results=positives.map { it to DtcParser.decode(it,state.value.protocolNumber in listOf(6,7,8,9),category) }
            val codes=results.filter { it.second.valid }.flatMap { it.second.codes }.distinct()
            val statuses=mutableMapOf<String,String>()
            for((message,result) in results) statuses["$category / ${message.ecu ?: "ECU неизвестен"}"]=if(result.valid) "Положительный ответ: ${result.codes.size} кодов" else "Не установлено: ${result.error}"
            for(message in parsed.messages.filter{it.payload.firstOrNull()==0x7F}) statuses["$category / ${message.ecu ?: "ECU неизвестен"}"]="Отрицательный ответ: ${message.payload.joinToString(""){"%02X".format(it)}}"
            for(ecu in state.value.support.map{it.ecu}.distinct()) statuses.putIfAbsent("$category / ${ecu ?: "ECU неизвестен"}","Ответ этого ECU не получен; ${r.status}")
            if(statuses.isEmpty())statuses["$category / ECU неизвестен"]="Результат не установлен: ${r.status}; ${parsed.issues.joinToString()}"
            state.update { it.copy(dtcs=it.dtcs.filterNot { d->d.category==category }+codes,dtcStatus=it.dtcStatus.filterKeys{!it.startsWith("$category /")}+statuses) }
            for((source,status) in statuses)store.append(event("dtc_result").put("command",command.wire).put("command_id",r.commandId).put("category",category).put("ecu",source.substringAfter(" / ")).put("status",status).put("raw_text",r.body))
            for(dtc in codes) {
                val definition=description(dtc.code,dtc.ecu)
                store.append(event("dtc").put("code",dtc.code).put("category",category).put("ecu",dtc.ecu ?: JSONObject.NULL).put("command",command.wire).put("command_id",r.commandId).put("description",definition?.description ?: JSONObject.NULL).put("manual",definition?.manual ?: JSONObject.NULL).put("manual_page",definition?.page ?: JSONObject.NULL).put("source_url",definition?.sourceUrl ?: JSONObject.NULL))
            }
        }
    }
    private fun perform(title: String, resumePolling: Boolean = false, block: suspend () -> Unit) {
        if(!state.value.connected || state.value.busy) return
        if(resumePolling){dtcFollowup=null;dtcMarkerId=null}
        val intent=pollingIntentVersion
        val resume=resumePolling && state.value.polling && state.value.legacyProfile
        val previousPoll=poll; pausePollingForOperation();val token=generation;state.update { it.copy(busy=true,error=null,status=title) }
        action=sessionScope.launch(Dispatchers.IO) {
            var finished=false
            try {
                previousPoll?.join()
                if(resumePolling)store.append(event("dtc_operation_start").put("detail",title).put("status",if(resume)"POLLING_PAUSED"else"POLLING_ALREADY_PAUSED"),token)
                block()
                finished=true
            } catch(e:CancellationException){throw e}
            catch(e:Exception){ if(token==generation){lost(token,e.message ?: "Ошибка обмена")} }
            finally {
                val operationJob=coroutineContext[Job]
                // Serialize resumption with explicit UI/notification pause actions.
                withContext(NonCancellable+Dispatchers.Main.immediate) {
                    if(token==generation) {
                        state.update{it.copy(busy=false)}
                        if (finished) startBackgroundIfEnabled()
                        var resumed=false
                        if(finished && operationJob?.isActive==true && resume && intent==pollingIntentVersion && state.value.connected && state.value.legacyProfile && readingAllowed() && !legacyStop.get()) {
                            val detail=state.value.status
                            try {
                                dtcMarkerId?.let{dtcFollowup=DtcFollowup(it,token,System.nanoTime()+30_000_000_000L)}
                                resumed=beginKwpPolling(KwpProbeReport(true,"Продолжение после DTC",state.value.kwpBlocks),token)
                                if(!resumed)dtcFollowup=null
                                if(resumed)state.update{if(it.polling && it.error==null)it.copy(status="$detail · опрос продолжен")else it}
                            } catch(e:Exception) {
                                lost(token,"Не удалось продолжить опрос: ${e.message}")
                            }
                        }
                        if(resumePolling)runCatching{store.append(event("dtc_operation_end").put("detail",title).put("status",if(resumed)"POLLING_RESUMED"else"POLLING_NOT_RESUMED"),token)}
                    }
                }
            }
        }
    }
    override fun togglePolling() {
        if(state.value.polling){pausePolling();return}
        if(state.value.legacyProfile){
            if(state.value.busy || !state.value.connected)return
            compareColdStart=false
            state.update{it.copy(coldStart=false,coldRates=emptyMap(),coldMode01=emptyMap(),coldPhase=null,coldGlowCoverage=null)}
            startKwpPolling()
            return
        }
        if(!state.value.connected || state.value.busy || state.value.support.isEmpty()) return
        state.update { it.copy(polling=true,error=null,status="Опрос только поддерживаемых PID") }
        val token=generation
        if(poll?.isActive==true) return
        poll=sessionScope.launch(Dispatchers.IO) {
            try { while(isActive && state.value.polling && readingAllowed()){refreshReadings { state.value.polling && readingAllowed() && token==generation };delay(1000)} }
            catch(e:CancellationException){throw e} catch(e:Exception){lost(token,e.message ?: "Ошибка опроса")}
            finally{ if(token==generation) state.update { it.copy(polling=false) } }
        }
    }
    private fun pausePollingForOperation() { state.update { if(it.polling)it.copy(polling=false,status="Опрос приостановлен: показан последний снимок с временем чтения")else it } }
    override fun pausePolling() { pollingIntentVersion++;pausePollingForOperation() }

    private suspend fun pauseAfterEngineStop(owner: Long): Boolean = withContext(Dispatchers.Main.immediate) {
        val current = state.value
        if (owner != generation || !current.connected || !current.polling || current.busy ||
            !current.autoPauseOnEngineStop || legacyStop.get() || !readingAllowed()
        ) return@withContext false

        pollingIntentVersion++
        state.update {
            it.copy(polling = false, engineStopAutoPaused = true, status = ENGINE_STOP_AUTO_PAUSE_TEXT,
                dtcWatchStatus = "Авточтение DTC на паузе")
        }
        true
    }
    override fun toggleRecording() {
        if(state.value.busy || state.value.inventoryRunning || state.value.legacyRunning || (state.value.legacyProfile && state.value.polling)){diagnostic("Сначала остановите проход: его raw-журнал должен сохраняться");return}
        if (store.active != null) {
            finishPassiveDiagnostics("RECORDING_ENDED")
            dtcContext.finish("RECORDING_ENDED")
        }
        try { if(store.active!=null) store.finish() else if(state.value.connected) store.start(state.value.transport,generation,state.value.dataSource) } catch(e:Exception){fail(e)}
        state.update { it.copy(recording=store.active,sessions=store.list()) }
        if (store.active == null) stopBackgroundService() else startBackgroundIfEnabled()
        maintainStorage()
    }
    override suspend fun loadHistory(id:String,end:Long?,focus:Long?,whole:Boolean,viewport:HistoryViewport?):SessionHistory =
        withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            store.history(id, end, focus, whole, viewport) { context.ensureActive() }
        }
    internal suspend fun loadLogReplay(id: String): LogReplayTrack = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        store.replay(id) { context.ensureActive() }
    }

    internal suspend fun loadStartReport(id: String): StartReport = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        store.startReport(id) { context.ensureActive() }
    }

    internal suspend fun saveStartReport(report: StartReport, destination: android.net.Uri) = withContext(Dispatchers.IO) {
        val json = report.toJson().toString(2)
        val output = application.contentResolver.openOutputStream(destination, "wt")
            ?: error("Не удалось открыть файл отчёта")
        output.bufferedWriter(Charsets.UTF_8).use { it.write(json); it.newLine() }
    }

    override fun refreshSessions(){state.update { it.copy(sessions=store.list()) };maintainStorage()}
    override fun export(ids: List<String>,json: Boolean,destination: android.net.Uri,compressed: Boolean) {
        val selected=ids.toList()
        synchronized(exportLock) {
            if(state.value.exporting)return
            state.update{it.copy(exporting=true,exportStatus=if(compressed)"Создание ZIP…"else"Сохранение экспорта…",exportError=null)}
        }
        // Owned by the application, so Activity recreation does not cancel a large export.
        sessionScope.launch(Dispatchers.IO) {
            var saved=false
            var problem: String?=null
            try {
                val output=application.contentResolver.openOutputStream(destination) ?: error("Не удалось открыть файл")
                output.use{if(compressed)store.exportZip(selected,json,it)else store.export(selected.single(),json,it)}
                saved=true
            } catch(e:Exception){problem=e.message ?: e.javaClass.simpleName}
            finally {
                synchronized(exportLock) {
                    state.update{it.copy(exporting=false,exportStatus=if(saved)"Экспорт сохранён"else"Экспорт не сохранён",exportError=if(saved)null else problem ?: "Экспорт прерван")}
                }
                maintainStorage()
            }
        }
    }
    override fun exportResult(error: String?){state.update { it.copy(error=error,status=error ?: "Экспорт сохранён") }}
    override fun disconnect() {
        finishLocalDiscovery(KwpLocalEnd.STOPPED, "Адаптер отключён")
        finishPassiveDiagnostics("DISCONNECTED")
        dtcContext.finish("DISCONNECTED")
        dtcWatch.reset()
        recoverySequence++;recoveryJob?.cancel();recoveryJob=null;recoveryTarget=null;pendingBleAddress=null;clearInFlight=false;unresolvedClear=false;dtcFollowup=null
        stopBackgroundService()
        inventoryStop.set(true);legacyStop.set(true);++generation;action?.cancel();poll?.cancel();action=null;poll=null
        invalidateKwp("Отключено",generation)
        engine?.close();engine=null;transport?.close();transport=null
        runCatching { store.finish() }.onFailure { diagnostic("Ошибка завершения записи: ${it.message}") }
        state.update { it.copy(backgroundPermissionsPending=false,reconnecting=false,ecuRecovering=false,reconnectAttempt=0,engineStopAutoPaused=false,coldStart=false,mode01Comparable=false,
            coldRates=emptyMap(),coldMode01=emptyMap(),coldPhase=null,connected=false,busy=false,commandInFlight=false,polling=false,inventoryRunning=false,legacyRunning=false,ecuStatus="Отключено",channels=emptyList(),recording=null,status="Отключено",readings=it.readings.map { r->r.copy(status="Устарело: отключено") },sessions=store.list()) }
        maintainStorage()
    }
    internal fun close(){discovery.stop();disconnect();sessionScope.cancel()}
}
