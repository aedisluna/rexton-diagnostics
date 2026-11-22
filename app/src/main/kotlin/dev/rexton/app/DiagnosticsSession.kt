package dev.rexton.app

import android.app.Application
import dev.rexton.core.*
import dev.rexton.transport.*
import java.time.Instant
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.*

class DiagnosticsSession(private val application: Application) : DiagnosticsActions {
    private val sessionScope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val state = MutableStateFlow(DiagnosticState())
    override val ui = state.asStateFlow()
    override val discovery = DeviceDiscovery(application, sessionScope, ::diagnostic)
    private val store = SessionStore(File(application.filesDir,"sessions"))
    private val exportLock=Any()
    private var engine: ElmEngine? = null
    private var transport: ElmTransport? = null
    private var action: Job? = null
    private var poll: Job? = null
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
    init { refreshSessions() }
    private fun event(type: String): JSONObject = JSONObject().put("type",type).put("timestamp",Instant.now()).put("data_source",state.value.dataSource).put("protocol",state.value.protocol).put("transport",state.value.transport).put("profile",if(state.value.legacyProfile)"legacy-kwp-raw"else"standard-obd")
    private fun diagnostic(message: String) {
        val line = Instant.now().toString().substringAfter('T').removeSuffix("Z").take(12) + "  " + message
        state.update { it.copy(logs=(it.logs+line).takeLast(300)) }
        runCatching { store.append(event("diagnostic").put("detail",message)) }.onFailure { state.update { s -> s.copy(error="Не удалось сохранить журнал: ${it.message}") } }
    }
    private fun wire(e: WireEvent, owner: Long) {
        if(owner != generation) return
        val text=e.bytes.toString(Charsets.ISO_8859_1)
        store.append(event("wire").put("timestamp",e.timestamp).put("monotonic_nanos",e.monotonicNanos).put("command_id",e.commandId ?: JSONObject.NULL).put("direction",e.direction).put("raw_layer",if(state.value.dataSource=="vehicle")"bluetooth_bytes"else"elm_test_bytes").put("raw_hex",e.bytes.hex()).put("raw_text",text),owner)
        val label=e.timestamp.substringAfter('T').removeSuffix("Z").take(12)+" ${e.direction} #${e.commandId ?: "-"} "+text.replace("\r","\\r").replace("\n","\\n")
        state.update { it.copy(logs=(it.logs+label).takeLast(300)) }
    }
    override fun scan() { try { state.update { it.copy(error=null,bonded=discovery.bonded()) }; discovery.scan() } catch (e:Exception) { fail(e) } }
    override fun refreshBonded() { try { state.update { it.copy(bonded=discovery.bonded()) } } catch(e:Exception) { fail(e) } }
    override fun setManualVariant(variant: String) { state.update { it.copy(manualVariant=variant) } }
    override fun setManualEcu(ecu: String?) { state.update { it.copy(manualEcu=ecu) } }
    override fun description(code: String, ecu: String?): ManualDefinition? {
        val variant=state.value.manualVariant
        if (variant=="UNKNOWN" || ecu==null || ecu!=state.value.manualEcu) return null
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
            state.value=DiagnosticState(exporting=previous.exporting,exportStatus=previous.exportStatus,exportError=previous.exportError,connectionId=token,appVisible=appInForeground,status="Подключение…",busy=true,transport=name,simulator=simulated,dataSource=dataSource,logs=oldLogs,manualVariant=variant,recording=store.active,sessions=store.list())
        }
        return token
    }
    private fun lost(token: Long, reason: String) {
        if(token!=generation) return
        poll?.cancel()
        state.update { it.copy(connected=false,polling=false,busy=false,ecuStatus="Соединение с ECU потеряно",error=reason,status=reason,readings=it.readings.map { r -> r.copy(status="Устарело: соединение потеряно") }) }
        if(state.value.legacyProfile)invalidateKwp(reason,token)
        diagnostic(reason)
    }
    override fun simulate(scenario: ElmSimulator.Scenario) {
        val token=fresh("СИМУЛЯТОР ${scenario.name}",true) ?: return
        action=sessionScope.launch(Dispatchers.IO) {
            try { transport=ElmSimulator(sessionScope+Dispatchers.IO,scenario); initialize(token,useKwp=scenario in listOf(ElmSimulator.Scenario.LEGACY_KWP,ElmSimulator.Scenario.LEGACY_KWP_STOPPED,ElmSimulator.Scenario.LEGACY_KWP_MOVING)) } catch(e:CancellationException){throw e} catch(e:Exception){ if(token==generation) { transport?.close();fail(e) } }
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
                    state.update { it.copy(connected=false,busy=false,legacyRunning=false,recording=null,sessions=store.list()) }
                }
            }
        }
    }
    override fun connectBle(address: String) {
        val token=fresh("BLE $address",false) ?: return; discovery.stop()
        action=sessionScope.launch(Dispatchers.IO) {
            try {
                val ble=BleTransport(application,address,::diagnostic,{lost(token,it)}); transport=ble
                val channels=ble.discover()
                if(channels.isEmpty()) throw IOException("Не найден сервис с RX notify/indicate и TX write. Откройте журнал GATT или проверьте Classic SPP")
                state.update { it.copy(channels=channels,busy=false,status="Выберите RX/TX канал. Команды ещё не отправлялись") }
            } catch(e:CancellationException){throw e} catch(e:Exception){if(token==generation){transport?.close();fail(e)}}
        }
    }
    override fun useChannel(channel: GattChannel) {
        if(state.value.busy) return
        val token=generation
        state.update { it.copy(busy=true,error=null,status="Включение уведомлений…") }
        action=sessionScope.launch(Dispatchers.IO) {
            try { (transport as BleTransport).activate(channel); initialize(token) }
            catch(e:CancellationException){throw e} catch(e:Exception){if(token==generation){transport?.close();fail(e)}}
        }
    }
    override fun connectSpp(address: String) {
        val token=fresh("Classic SPP $address",false) ?: return;discovery.stop()
        action=sessionScope.launch(Dispatchers.IO) {
            try { val spp=ClassicTransport(application,address,::diagnostic,{lost(token,it)}); transport=spp; spp.connect(); initialize(token) }
            catch(e:CancellationException){throw e} catch(e:Exception){if(token==generation){transport?.close();fail(e)}}
        }
    }
    private suspend fun initialize(token: Long, useKwp: Boolean = true) {
        val e=ElmEngine(transport ?: error("Нет транспорта"),sessionScope+Dispatchers.IO,{wire(it,token)},
            onUnsolicited={count->if(token==generation)diagnostic("Внеочередные ответы ELM: $count. Raw сохранён; проверьте, не подключена ли другая диагностика")},
            onFailure={reason->lost(token,reason)})
        engine=e
        try {
            configureStandard(token,keepBusy=true)
            withContext(Dispatchers.Main.immediate) {
                if(token==generation) {
                    setBackgroundRecording(true)
                    state.update{it.copy(backgroundPermissionsPending=true)}
                }
            }
            if(useKwp && token==generation) {
                val result=runLegacyProbe(newSession=false)
                beginKwpPolling(result,token)
            }
        } finally { if(token==generation)state.update{it.copy(busy=false)} }
    }
    private suspend fun configureStandard(token: Long, keepBusy: Boolean = false) {
        state.update { it.copy(legacyProfile=false,kwpDtcRead=null,dtcClearStatus=null,kwpBlocks=emptyList(),kwpReadings=emptyList(),ecuStatus="Ответ ECU не проверен",protocol="Не определён",protocolNumber=null,inventorySamples=emptyList(),inventoryPhase="",inventoryCompleted=0,inventoryTotal=0,inventoryPid=null,support=emptyList(),readings=emptyList(),dtcs=emptyList(),dtcStatus=emptyMap(),manualEcu=null) }
        for(c in listOf(Command.RESET,Command.ECHO_OFF,Command.LINEFEED_OFF,Command.SPACES_OFF,Command.HEADERS_ON,Command.AUTO_PROTOCOL)) {
            val r=query(c)
            check(r.status==ReplyStatus.OK && (c==Command.RESET && r.body.isNotBlank() || r.body=="OK")) { "Инициализация ${c.wire}: ${r.body}" }
        }
        val identity=query(Command.IDENTITY)
        query(Command.DESCRIPTION); updateProtocol()
        if(token==generation) state.update { it.copy(connected=true,busy=keepBusy,channels=emptyList(),identity=identity.body,status="ELM отвечает. Запустите безопасный тест ECU",error=null) }
    }
    private suspend fun query(command: ElmRequest, expectedOwner: Long? = null, boundEngine: ElmEngine? = null): ElmReply {
        val selectedEngine=boundEngine ?: engine ?: error("Нет соединения ELM")
        val owner=expectedOwner ?: generation
        if(owner!=generation)throw CancellationException("Соединение заменено")
        if(command==KwpDtcCommand.CLEAR && (!appInForeground || legacyStop.get()))throw CancellationException("Подтверждение очистки отменено")
        if(!readingAllowed())throw CancellationException("Опрос приостановлен: фоновая служба выключена")
        state.update{it.copy(commandInFlight=true)}
        try {
            val reply=selectedEngine.execute(command)
            if(owner!=generation) throw CancellationException("Предыдущее соединение завершено")
            store.append(event("reply").put("command",command.wire).put("command_id",reply.commandId).put("status",reply.status.name).put("raw_text",reply.body).put("attempt",reply.attempt),owner)
            return reply
        } finally { if(owner==generation)state.update{it.copy(commandInFlight=false)} }
    }
    private suspend fun updateProtocol() {
        val name=query(Command.PROTOCOL);val number=query(Command.PROTOCOL_NUMBER)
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
    override fun stopInventory() { if(state.value.inventoryRunning){inventoryStop.set(true);state.update{it.copy(status="Остановка после текущего ответа ELM…")}} }
    override fun onAppForeground() { appInForeground=true;state.update{it.copy(appVisible=true)};diagnostic("Экран приложения открыт") }
    override fun onAppBackground() {
        appInForeground=false;state.update{it.copy(appVisible=false)};discovery.stop()
        if(!readingAllowed())pauseForBackground()
        diagnostic(if(readingAllowed())"Экран приложения скрыт; фоновая запись продолжается"else"Экран приложения скрыт; опрос приостановлен")
    }
    private fun readingAllowed()=RecordingPolicy.canRead(appInForeground,state.value.backgroundRequested)
    private fun pauseForBackground() { legacyStop.set(true);pausePolling();stopInventory();stopLegacy() }
    override fun acknowledgeBackgroundPermissions(connectionId: Long) {
        state.update{if(it.connectionId==connectionId)it.copy(backgroundPermissionsPending=false)else it}
    }
    override fun setBackgroundRecording(enabled: Boolean) {
        if(!enabled) {
            backgroundEpoch++
            state.update{it.copy(backgroundRequested=false,backgroundActive=false,backgroundError=null)}
            RecordingService.stop(application)
            if(!appInForeground)pauseForBackground()
            return
        }
        if(state.value.backgroundRequested)return
        if(!appInForeground || !state.value.connected || store.active==null || state.value.dataSource=="recording") {
            state.update{it.copy(backgroundError="Включите фоновую запись на открытом экране после подключения и начала записи")};return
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
        state.update{it.copy(backgroundRequested=false,backgroundActive=false)}
        diagnostic("Фоновая служба записи остановлена")
        if(!appInForeground)pauseForBackground()
    }
    internal fun onUiOwnerCleared() { if(!state.value.backgroundRequested)disconnect() }

    override fun legacyProbe() = perform("Чтение K-line B0/B1…") { runLegacyProbe() }
    private suspend fun runLegacyProbe(newSession: Boolean = true,owner: Long = generation): KwpProbeReport {
        if(owner!=generation)return KwpProbeReport(false,"Соединение заменено",emptyList())
        if(!readingAllowed()){state.update{it.copy(status="Опрос не начат: фоновая служба выключена")};return KwpProbeReport(false,"Опрос не начат: фоновая служба выключена",emptyList())}
        legacyStop.set(false)
        val previousManualEcu=state.value.manualEcu.takeIf{state.value.legacyProfile && it=="10"}
        if(newSession || store.active==null)store.start(state.value.transport,owner,state.value.dataSource)
        state.update { it.copy(legacyProfile=true,legacyRunning=true,kwpDtcRead=null,dtcClearStatus=null,kwpCycleMs=null,kwpBlocks=emptyList(),kwpReadings=LegacyKwpDecoder.unavailable(Instant.now().toString(),"AWAITING_DATA"),inventorySamples=emptyList(),inventoryPhase="",inventoryCompleted=0,inventoryTotal=0,inventoryPid=null,ecuStatus="Ответ K-line ECU ещё не получен",protocol="KWP fast init: выбран профиль, ECU не подтверждён",protocolNumber=5,support=emptyList(),readings=emptyList(),dtcs=emptyList(),dtcStatus=emptyMap(),manualEcu=previousManualEcu,recording=store.active,sessions=store.list()) }
        store.append(event("kwp_probe_start").put("validation",LegacyKwpDecoder.VALIDATION).put("ecu_target","10").put("read_requests",JSONArray(listOf("21B0","21B1"))).put("decoder_id",LegacyKwpDecoder.ID).put("decoded_values","candidate"),owner)
        try {
            val result=LegacyKwpProbe(query={query(it,owner)},onBlock={acceptKwpBlock(it,owner)}).run { legacyStop.get() || !readingAllowed() || owner!=generation }
            if(owner==generation && readingAllowed() && !legacyStop.get())updateProtocol()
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
    private fun acceptKwpBlock(block: KwpBlock, owner: Long) {
        if(owner!=generation)return
        val values=LegacyKwpDecoder.decode(block.reply,Instant.now().toString())
        state.update { it.copy(kwpBlocks=it.kwpBlocks.filterNot{b->KwpResponses.baseCommand(b.reply.command)==KwpResponses.baseCommand(block.reply.command)}+block,
            kwpReadings=(it.kwpReadings.filterNot{v->v.metric.request==KwpResponses.baseCommand(block.reply.command)}+values).sortedBy{v->LegacyKwpDecoder.metrics.indexOf(v.metric)}) }
        val frames=JSONArray(block.messages.map{m->JSONObject().put("raw_hex",m.rawHex).put("obd_payload_hex",m.payload.joinToString(""){"%02X".format(it)}).put("payload_boundary_known",m.payloadBoundaryKnown)})
        store.append(event("kwp_block").put("command",block.reply.command.wire).put("command_id",block.reply.commandId).put("status",block.status).put("ecu",if(block.messages.map{it.ecu}.distinct()==listOf("10"))"10"else JSONObject.NULL).put("raw_layer","obd_frame").put("raw_text",block.reply.body).put("raw_hex",block.messages.joinToString("\n"){it.rawHex}).put("obd_payload_hex",block.messages.joinToString(" | "){m->m.payload.joinToString(""){"%02X".format(it)}}).put("frames",frames).put("value",JSONObject.NULL).put("unit",JSONObject.NULL).put("detail",block.issues.joinToString("; ")),owner)
        values.forEach { store.append(KwpReadingExport.event(event("kwp_reading"),it,block.reply.commandId,block.reply.command),owner) }
    }
    private fun invalidateKwp(reason: String, owner: Long) {
        if(owner!=generation || !state.value.legacyProfile || state.value.kwpReadings.all{it.status=="STALE_OR_INTERRUPTED"})return
        val values=LegacyKwpDecoder.unavailable(Instant.now().toString(),"STALE_OR_INTERRUPTED")
        state.update{it.copy(kwpReadings=values,kwpCycleMs=null)}
        values.forEach{store.append(KwpReadingExport.event(event("kwp_reading").put("detail",reason),it,null),owner)}
    }
    override fun setKwpPollingMode(mode: KwpPollingMode) {
        if(!state.value.busy && !state.value.polling)state.update{it.copy(kwpPollingMode=mode)}
    }
    private fun startKwpPolling() = perform("Подготовка K-line-опроса…") {
        val owner=generation
        val result=runLegacyProbe()
        beginKwpPolling(result,owner)
    }
    private fun beginKwpPolling(result: KwpProbeReport,owner: Long): Boolean {
        if(owner!=generation || !state.value.connected || poll?.isActive==true || !result.complete || !readingAllowed() || legacyStop.get() || state.value.kwpReadings.any{it.status=="UNRECOGNIZED_LAYOUT"})return false
        val mode=state.value.kwpPollingMode
        if(mode.singleResponse && !result.singleResponseEligible) {
            state.update{it.copy(error="Ускорение ELM требует одного полного ответа на блок. Выберите совместимый режим",status="Быстрый опрос не начат")}
            return false
        }
        state.update{it.copy(polling=true,kwpCycleMs=null,status="K-line: предварительные показания, режим ${mode.name}")}
        store.append(event("kwp_poll_start").put("decoder_id",LegacyKwpDecoder.ID).put("cycle_delay_ms",mode.cycleDelayMs).put("polling_mode",mode.name).put("single_response_hint",mode.singleResponse),owner)
        poll=sessionScope.launch(Dispatchers.IO) {
            var reason="Пауза после ответа"
            var previousCycleNanos=System.nanoTime()
            try {
                val reader=LegacyKwpProbe(query={query(it)},onBlock={acceptKwpBlock(it,owner)})
                while(isActive && readingAllowed() && !legacyStop.get() && state.value.polling && owner==generation) {
                    val cycle=reader.readCycle(mode){!readingAllowed() || legacyStop.get() || !state.value.polling || owner!=generation}
                    if(!readingAllowed() || legacyStop.get() || !state.value.polling || owner!=generation)break
                    if(!cycle.complete || state.value.kwpReadings.any{it.status=="UNRECOGNIZED_LAYOUT"}) {
                        val last=cycle.blocks.lastOrNull()
                        reason=if(cycle.complete)"Опрос остановлен: разметка B0/B1 изменилась. Сырые данные сохранены"else"Опрос остановлен: ${last?.reply?.command?.wire ?: "B0/B1"}: ${last?.status ?: "INCOMPLETE"}. ${last?.reply?.body?.take(160).orEmpty()}. Сырые данные сохранены"
                        invalidateKwp(reason,owner)
                        state.update{it.copy(status=reason,error=reason)}
                        break
                    }
                    val now=System.nanoTime()
                    val elapsedMs=(now-previousCycleNanos)/1_000_000.0
                    previousCycleNanos=now
                    state.update{it.copy(kwpCycleMs=elapsedMs)}
                    store.append(event("kwp_poll_cycle").put("status","COMPLETE").put("cycle_ms",elapsedMs).put("cycle_hz",1000.0/elapsedMs).put("cycle_delay_ms",mode.cycleDelayMs).put("polling_mode",mode.name).put("single_response_hint",mode.singleResponse).put("command_ids",JSONArray(cycle.blocks.map{it.reply.commandId})),owner)
                }
            } catch(e:CancellationException){throw e}
            catch(e:Exception){reason=e.message ?: "Ошибка K-line-опроса";if(owner==generation){invalidateKwp(reason,owner);lost(owner,reason);engine?.close()}}
            finally { if(owner==generation){state.update{it.copy(polling=false)};store.append(event("kwp_poll_end").put("detail",reason),owner)} }
        }
        return true
    }
    override fun stopLegacy() { if(state.value.legacyRunning){legacyStop.set(true);state.update{it.copy(status="Остановка K-line после текущего ответа…")}} }
    override fun restoreStandard() = perform("Возврат стандартного OBD-профиля…") {
        store.start(state.value.transport,generation,state.value.dataSource)
        state.update { it.copy(recording=store.active,sessions=store.list()) }
        configureStandard(generation)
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
            runLegacyProbe(newSession=false,owner=owner).complete
        }).ensure { owner==generation && appInForeground && state.value.connected && !legacyStop.get() }
    }
    override fun scanDtc() {
        if(state.value.legacyProfile)perform("Чтение ошибок двигателя K-line…",resumePolling=true) {
            val owner=generation
            state.update{it.copy(dtcClearStatus=null)}
            if(!ensureDtcSession(owner))return@perform
            val bound=engine ?: return@perform
            val read=KwpDtcService{query(it,owner,bound)}.read()
            acceptKwpDtc(read,owner)
            state.update{it.copy(status=if(read.valid)"Список K-line получен. Кодов: ${read.codes.size}"else read.detail)}
        } else standardAction("Чтение DTC…") { scanDtcInternal();state.update{it.copy(status="Чтение DTC завершено")} }
    }
    private fun acceptKwpDtc(read: KwpDtcRead, owner: Long) {
        if(owner!=generation)return
        val status=if(read.valid)"Список подтверждён. Кодов: ${read.codes.size}. OEM-статусы без интерпретации"else "${read.status}: ${read.detail}"
        state.update{it.copy(kwpDtcRead=read,dtcs=read.codes,dtcStatus=mapOf("KWP / ECU 10" to status))}
        store.append(event("dtc_result").put("command",KwpDtcCommand.READ.wire).put("command_id",read.reply.commandId).put("category","kwp-by-status").put("ecu",if(read.valid)"10"else JSONObject.NULL).put("status",read.status).put("count",if(read.valid)read.codes.size else JSONObject.NULL).put("raw_layer","obd_frame").put("raw_hex",read.frames.joinToString("\n"){it.rawHex}).put("raw_text",read.reply.body).put("detail",read.detail),owner)
        for(dtc in read.codes) {
            val definition=description(dtc.code,dtc.ecu)
            store.append(event("dtc").put("code",dtc.code).put("category",dtc.category).put("ecu",dtc.ecu).put("dtc_status_byte",dtc.statusByte).put("command",KwpDtcCommand.READ.wire).put("command_id",read.reply.commandId).put("raw_layer","obd_frame").put("raw_hex",read.frames.joinToString("\n"){it.rawHex}).put("description",definition?.description ?: JSONObject.NULL).put("manual",definition?.manual ?: JSONObject.NULL).put("manual_page",definition?.page ?: JSONObject.NULL).put("source_url",definition?.sourceUrl ?: JSONObject.NULL),owner)
        }
    }
    override fun clearKwpDtc(confirmed: Boolean) {
        if(!confirmed || !state.value.legacyProfile || state.value.dataSource=="recording" || state.value.kwpDtcRead?.valid!=true || state.value.dtcs.isEmpty())return
        perform("Подготовка стирания DTC двигателя…",resumePolling=true) {
            val owner=generation
            if(!ensureDtcSession(owner))return@perform
            val bound=engine ?: return@perform
            var sent=false
            val result=try {
                KwpDtcService{query(it,owner,bound)}.clear(confirmed,{owner==generation && appInForeground && !legacyStop.get() && state.value.connected && state.value.legacyProfile},{before->
                    check(store.active!=null){"Не удалось сохранить список перед стиранием"}
                    acceptKwpDtc(before,owner)
                    store.append(event("dtc_clear_start").put("command",KwpDtcCommand.CLEAR.wire).put("ecu","10").put("pre_clear_codes",JSONArray(before.codes.map{it.code})).put("detail","Пользователь подтвердил стирание DTC; обороты и скорость не ограничивают отправку; повтор команды запрещён"),owner)
                    sent=true
                })
            } catch(e:CancellationException) {
                if(sent)runCatching{store.append(event("dtc_clear_result").put("status","OUTCOME_UNKNOWN").put("detail","Операция прервана; повторной отправки нет"),owner)}
                throw e
            }
            result.before?.let{if(state.value.kwpDtcRead?.reply?.commandId!=it.reply.commandId)acceptKwpDtc(it,owner)}
            result.after?.let{acceptKwpDtc(it,owner)}
            store.append(event("dtc_clear_result").put("command",KwpDtcCommand.CLEAR.wire).put("command_id",result.acknowledgement?.commandId ?: JSONObject.NULL).put("status",result.status.name).put("ecu","10").put("pre_clear_codes",JSONArray(result.before?.codes.orEmpty().map{it.code})).put("post_clear_codes",result.after?.takeIf{it.valid}?.let{JSONArray(it.codes.map{d->d.code})} ?: JSONObject.NULL).put("raw_text",result.acknowledgement?.body ?: JSONObject.NULL).put("detail",result.detail),owner)
            if(owner==generation) {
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
            catch(e:Exception){ if(token==generation){lost(token,e.message ?: "Ошибка обмена");engine?.close();fail(e)} }
            finally {
                val operationJob=coroutineContext[Job]
                // Serialize resumption with explicit UI/notification pause actions.
                withContext(NonCancellable+Dispatchers.Main.immediate) {
                    if(token==generation) {
                        state.update{it.copy(busy=false)}
                        var resumed=false
                        if(finished && operationJob?.isActive==true && resume && intent==pollingIntentVersion && state.value.connected && state.value.legacyProfile && readingAllowed() && !legacyStop.get()) {
                            val detail=state.value.status
                            try {
                                resumed=beginKwpPolling(KwpProbeReport(true,"Продолжение после DTC",state.value.kwpBlocks),token)
                                if(resumed)state.update{if(it.polling && it.error==null)it.copy(status="$detail · опрос продолжен")else it}
                            } catch(e:Exception) {
                                lost(token,"Не удалось продолжить опрос: ${e.message}");engine?.close();fail(e)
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
        if(state.value.legacyProfile){startKwpPolling();return}
        if(!state.value.connected || state.value.busy || state.value.support.isEmpty()) return
        state.update { it.copy(polling=true,error=null,status="Опрос только поддерживаемых PID") }
        val token=generation
        if(poll?.isActive==true) return
        poll=sessionScope.launch(Dispatchers.IO) {
            try { while(isActive && state.value.polling && readingAllowed()){refreshReadings { state.value.polling && readingAllowed() && token==generation };delay(1000)} }
            catch(e:CancellationException){throw e} catch(e:Exception){lost(token,e.message ?: "Ошибка опроса");engine?.close()}
            finally{ if(token==generation) state.update { it.copy(polling=false) } }
        }
    }
    private fun pausePollingForOperation() { state.update { if(it.polling)it.copy(polling=false,status="Опрос приостановлен: показан последний снимок с временем чтения")else it } }
    override fun pausePolling() { pollingIntentVersion++;pausePollingForOperation() }
    override fun toggleRecording() {
        if(state.value.busy || state.value.inventoryRunning || state.value.legacyRunning || (state.value.legacyProfile && state.value.polling)){diagnostic("Сначала остановите проход: его raw-журнал должен сохраняться");return}
        try { if(store.active!=null) store.finish() else if(state.value.connected) store.start(state.value.transport,generation,state.value.dataSource) } catch(e:Exception){fail(e)}
        state.update { it.copy(recording=store.active,sessions=store.list()) }
        if(store.active==null)setBackgroundRecording(false)
    }
    override fun refreshSessions(){state.update { it.copy(sessions=store.list()) }}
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
            }
        }
    }
    override fun exportResult(error: String?){state.update { it.copy(error=error,status=error ?: "Экспорт сохранён") }}
    override fun disconnect() {
        setBackgroundRecording(false)
        inventoryStop.set(true);legacyStop.set(true);++generation;action?.cancel();poll?.cancel();action=null;poll=null
        invalidateKwp("Отключено",generation)
        engine?.close();engine=null;transport?.close();transport=null
        runCatching { store.finish() }.onFailure { diagnostic("Ошибка завершения записи: ${it.message}") }
        state.update { it.copy(backgroundPermissionsPending=false,connected=false,busy=false,commandInFlight=false,polling=false,inventoryRunning=false,legacyRunning=false,ecuStatus="Отключено",channels=emptyList(),recording=null,status="Отключено",readings=it.readings.map { r->r.copy(status="Устарело: отключено") },sessions=store.list()) }
    }
    internal fun close(){discovery.stop();disconnect();sessionScope.cancel()}
}
