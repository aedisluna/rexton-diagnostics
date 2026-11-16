package dev.rexton.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.rexton.core.*
import dev.rexton.transport.*
import java.time.Instant
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.*

data class Reading(val ecu: String?, val pid: Int, val title: String, val value: Double?, val unit: String, val status: String, val updated: String)
data class Support(val ecu: String?, val base: Int, val supported: Set<Int>)
data class DiagnosticState(
    val status: String = "Выберите адаптер или симулятор", val connected: Boolean = false, val busy: Boolean = false,
    val transport: String = "", val simulator: Boolean = false, val identity: String = "", val protocol: String = "Не определён", val protocolNumber: Int? = null,
    val channels: List<GattChannel> = emptyList(), val bonded: List<AdapterDevice> = emptyList(), val logs: List<String> = emptyList(),
    val readings: List<Reading> = emptyList(), val support: List<Support> = emptyList(), val dtcs: List<Dtc> = emptyList(),
    val dtcStatus: Map<String,String> = emptyMap(), val polling: Boolean = false, val recording: String? = null,
    val sessions: List<SavedSession> = emptyList(), val error: String? = null, val manualVariant: String = "UNKNOWN", val manualEcu: String? = null,
    val inventoryRunning: Boolean = false, val inventoryPhase: String = "", val inventoryCompleted: Int = 0,
    val inventoryTotal: Int = 0, val inventoryPid: Int? = null, val inventorySamples: List<InventorySample> = emptyList()
)
class DiagnosticsViewModel(application: Application) : AndroidViewModel(application) {
    private val state = MutableStateFlow(DiagnosticState())
    val ui = state.asStateFlow()
    val discovery = DeviceDiscovery(application, viewModelScope, ::diagnostic)
    private val store = SessionStore(File(application.filesDir,"sessions"))
    private var engine: ElmEngine? = null
    private var transport: ElmTransport? = null
    private var action: Job? = null
    private var poll: Job? = null
    private var generation = 0L
    private val inventoryStop = java.util.concurrent.atomic.AtomicBoolean(false)
    val manualEntries: List<ManualDefinition> = runCatching {
        val array=JSONArray(application.assets.open("dtc-manual.json").bufferedReader().use { it.readText() })
        (0 until array.length()).map { i -> val o=array.getJSONObject(i); ManualDefinition(o.getString("code"),o.getString("description"),o.getString("manual"),o.getString("edition"),o.getString("page"),o.getString("ecuProfile"),o.getString("sourceUrl")) }
    }.getOrDefault(emptyList())
    init { refreshSessions() }
    private fun event(type: String): JSONObject = JSONObject().put("type",type).put("timestamp",Instant.now()).put("protocol",state.value.protocol).put("transport",state.value.transport)
    private fun diagnostic(message: String) {
        val line = Instant.now().toString().substringAfter('T').removeSuffix("Z").take(12) + "  " + message
        state.update { it.copy(logs=(it.logs+line).takeLast(300)) }
        runCatching { store.append(event("diagnostic").put("detail",message)) }.onFailure { state.update { s -> s.copy(error="Не удалось сохранить журнал: ${it.message}") } }
    }
    private fun wire(e: WireEvent, owner: Long) {
        if(owner != generation) return
        val text=e.bytes.toString(Charsets.ISO_8859_1)
        store.append(event("wire").put("timestamp",e.timestamp).put("monotonic_nanos",e.monotonicNanos).put("command_id",e.commandId ?: JSONObject.NULL).put("direction",e.direction).put("raw_layer","bluetooth_bytes").put("raw_hex",e.bytes.hex()).put("raw_text",text),owner)
        val label=e.timestamp.substringAfter('T').removeSuffix("Z").take(12)+" ${e.direction} #${e.commandId ?: "-"} "+text.replace("\r","\\r").replace("\n","\\n")
        state.update { it.copy(logs=(it.logs+label).takeLast(300)) }
    }
    fun scan() { try { state.update { it.copy(error=null,bonded=discovery.bonded()) }; discovery.scan() } catch (e:Exception) { fail(e) } }
    fun refreshBonded() { try { state.update { it.copy(bonded=discovery.bonded()) } } catch(e:Exception) { fail(e) } }
    fun setManualVariant(variant: String) { state.update { it.copy(manualVariant=variant) } }
    fun setManualEcu(ecu: String?) { state.update { it.copy(manualEcu=ecu) } }
    fun description(code: String, ecu: String?): ManualDefinition? {
        val variant=state.value.manualVariant
        if (variant=="UNKNOWN" || ecu==null || ecu!=state.value.manualEcu) return null
        return manualEntries.firstOrNull { it.code==code && it.ecuProfile.split('|').contains(variant) }
    }
    private fun fail(e: Exception) { val text=e.message ?: e.javaClass.simpleName; diagnostic("ОШИБКА: $text"); state.update { it.copy(error=text,busy=false,status=text) } }
    private fun fresh(name: String, simulated: Boolean): Long? {
        disconnect(); val token=++generation
        val oldLogs=state.value.logs
        val variant=state.value.manualVariant
        try { store.start(name,token) } catch(e:Exception){fail(e);return null}
        state.value=DiagnosticState(status="Подключение…",busy=true,transport=name,simulator=simulated,logs=oldLogs,manualVariant=variant,recording=store.active,sessions=store.list())
        return token
    }
    private fun lost(token: Long, reason: String) {
        if(token!=generation) return
        poll?.cancel()
        state.update { it.copy(connected=false,polling=false,busy=false,error=reason,status=reason,readings=it.readings.map { r -> r.copy(status="Устарело: соединение потеряно") }) }
        diagnostic(reason)
    }
    fun simulate(scenario: ElmSimulator.Scenario) {
        val token=fresh("СИМУЛЯТОР ${scenario.name}",true) ?: return
        action=viewModelScope.launch(Dispatchers.IO) {
            try { transport=ElmSimulator(viewModelScope+Dispatchers.IO,scenario); initialize(token) } catch(e:CancellationException){throw e} catch(e:Exception){ if(token==generation) { transport?.close();fail(e) } }
        }
    }
    fun connectBle(address: String) {
        val token=fresh("BLE $address",false) ?: return; discovery.stop()
        action=viewModelScope.launch(Dispatchers.IO) {
            try {
                val ble=BleTransport(getApplication(),address,::diagnostic,{lost(token,it)}); transport=ble
                val channels=ble.discover()
                if(channels.isEmpty()) throw IOException("Не найден сервис с RX notify/indicate и TX write. Откройте журнал GATT или проверьте Classic SPP")
                state.update { it.copy(channels=channels,busy=false,status="Выберите RX/TX канал. Команды ещё не отправлялись") }
            } catch(e:CancellationException){throw e} catch(e:Exception){if(token==generation){transport?.close();fail(e)}}
        }
    }
    fun useChannel(channel: GattChannel) {
        if(state.value.busy) return
        val token=generation
        state.update { it.copy(busy=true,error=null,status="Включение уведомлений…") }
        action=viewModelScope.launch(Dispatchers.IO) {
            try { (transport as BleTransport).activate(channel); initialize(token) }
            catch(e:CancellationException){throw e} catch(e:Exception){if(token==generation){transport?.close();fail(e)}}
        }
    }
    fun connectSpp(address: String) {
        val token=fresh("Classic SPP $address",false) ?: return;discovery.stop()
        action=viewModelScope.launch(Dispatchers.IO) {
            try { val spp=ClassicTransport(getApplication(),address,::diagnostic,{lost(token,it)}); transport=spp; spp.connect(); initialize(token) }
            catch(e:CancellationException){throw e} catch(e:Exception){if(token==generation){transport?.close();fail(e)}}
        }
    }
    private suspend fun initialize(token: Long) {
        val e=ElmEngine(transport ?: error("Нет транспорта"),viewModelScope+Dispatchers.IO,{wire(it,token)});engine=e
        for(c in listOf(Command.RESET,Command.ECHO_OFF,Command.LINEFEED_OFF,Command.SPACES_OFF,Command.HEADERS_ON,Command.AUTO_PROTOCOL)) {
            val r=query(c)
            check(r.status==ReplyStatus.OK && (c==Command.RESET && r.body.isNotBlank() || r.body=="OK")) { "Инициализация ${c.wire}: ${r.body}" }
        }
        val identity=query(Command.IDENTITY)
        query(Command.DESCRIPTION); updateProtocol()
        if(token==generation) state.update { it.copy(connected=true,busy=false,channels=emptyList(),identity=identity.body,status="ELM отвечает. Запустите безопасный тест ECU",error=null) }
    }
    private suspend fun query(command: ElmRequest): ElmReply {
        val owner=generation
        val reply=(engine ?: error("Нет соединения ELM")).execute(command)
        if(owner!=generation) throw CancellationException("Предыдущее соединение завершено")
        store.append(event("reply").put("command",command.wire).put("command_id",reply.commandId).put("status",reply.status.name).put("raw_text",reply.body).put("attempt",reply.attempt),owner)
        return reply
    }
    private suspend fun updateProtocol() {
        val name=query(Command.PROTOCOL);val number=query(Command.PROTOCOL_NUMBER)
        state.update { it.copy(protocol=if(name.status==ReplyStatus.OK) name.body else "Не определён",protocolNumber=ElmText.protocolNumber(number.body)) }
        diagnostic("Протокол: ${state.value.protocol}; ATDPN=${number.body}")
    }
    fun probe() = perform("Проверка ECU и поддерживаемых PID…") {
        state.update { it.copy(support=emptyList(),readings=emptyList(),dtcs=emptyList(),dtcStatus=emptyMap()) }
        query(Command.IDENTITY);query(Command.DESCRIPTION)
        val first=query(Command.SUPPORTED_00)
        updateProtocol(); applyBitmap(first,0)
        if(state.value.support.any { 0x20 in it.supported }) applyBitmap(query(Command.SUPPORTED_20),0x20)
        if(state.value.support.any { 0x40 in it.supported }) applyBitmap(query(Command.SUPPORTED_40),0x40)
        refreshReadings()
        scanDtcInternal()
        val has=state.value.support.isNotEmpty()
        state.update { it.copy(status=if(has) "Тест завершён. Поддержка установлена отдельно по ECU" else "ELM отвечает, стандартный OBD probe не дал bitmap. Протокол/доступность ECU не подтверждены") }
    }
    fun inventory() = perform("Инвентаризация стандартных PID…") {
        val owner = generation
        inventoryStop.set(false)
        // A complete raw inventory always receives its own recording, even if recording was paused.
        store.start(state.value.transport, owner)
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
                state.update { it.copy(status="$text: запрошено ${result.attemptedPids}/${result.advertisedPids} PID; карта поддержки ${if(result.supportDiscoveryComplete)"получена"else"неполная"}",inventoryPhase=text) }
                store.append(event("inventory_end").put("status",result.stop.name).put("attempted_pids",result.attemptedPids).put("advertised_pids",result.advertisedPids).put("support_discovery_complete",result.supportDiscoveryComplete).put("sample_rows",result.samples.size),owner)
            }
        } catch(e:Exception) {
            store.append(event("inventory_interrupted").put("status","INTERRUPTED").put("detail",e.message ?: e.javaClass.simpleName),owner)
            throw e
        } finally {
            if(owner==generation)state.update { it.copy(inventoryRunning=false,sessions=store.list()) }
        }
    }
    fun stopInventory() { if(state.value.inventoryRunning){inventoryStop.set(true);state.update{it.copy(status="Остановка после текущего ответа ELM…")}} }
    fun onAppBackground() { pausePolling(); stopInventory() }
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
    fun scanDtc() = perform("Чтение DTC…") { scanDtcInternal(); state.update { it.copy(status="Чтение DTC завершено") } }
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
    private fun perform(title: String, block: suspend () -> Unit) {
        if(!state.value.connected || state.value.busy) return
        val previousPoll=poll; pausePolling();val token=generation;state.update { it.copy(busy=true,error=null,status=title) }
        action=viewModelScope.launch(Dispatchers.IO) {
            try { previousPoll?.join(); block() } catch(e:CancellationException){throw e} catch(e:Exception){ if(token==generation){lost(token,e.message ?: "Ошибка обмена");engine?.close();fail(e)} }
            finally { if(token==generation) state.update { it.copy(busy=false) } }
        }
    }
    fun togglePolling() {
        if(state.value.polling){pausePolling();return}
        if(!state.value.connected || state.value.busy || state.value.support.isEmpty()) return
        state.update { it.copy(polling=true,error=null,status="Опрос только поддерживаемых PID") }
        val token=generation
        if(poll?.isActive==true) return
        poll=viewModelScope.launch(Dispatchers.IO) {
            try { while(isActive && state.value.polling){refreshReadings { state.value.polling && token==generation };delay(1000)} }
            catch(e:CancellationException){throw e} catch(e:Exception){lost(token,e.message ?: "Ошибка опроса");engine?.close()}
            finally{ if(token==generation) state.update { it.copy(polling=false) } }
        }
    }
    fun pausePolling() { state.update { it.copy(polling=false) } }
    fun toggleRecording() {
        if(state.value.inventoryRunning){diagnostic("Сначала остановите инвентаризацию: её raw-журнал должен сохраняться");return}
        try { if(store.active!=null) store.finish() else if(state.value.connected) store.start(state.value.transport,generation) } catch(e:Exception){fail(e)}
        state.update { it.copy(recording=store.active,sessions=store.list()) }
    }
    fun refreshSessions(){state.update { it.copy(sessions=store.list()) }}
    suspend fun export(id: String,json: Boolean,output: java.io.OutputStream)=withContext(Dispatchers.IO){store.export(id,json,output)}
    fun exportResult(error: String?){state.update { it.copy(error=error,status=error ?: "Экспорт сохранён") }}
    fun disconnect() {
        inventoryStop.set(true);++generation;action?.cancel();poll?.cancel();action=null;poll=null
        engine?.close();engine=null;transport?.close();transport=null
        runCatching { store.finish() }.onFailure { diagnostic("Ошибка завершения записи: ${it.message}") }
        state.update { it.copy(connected=false,busy=false,polling=false,inventoryRunning=false,channels=emptyList(),recording=null,status="Отключено",readings=it.readings.map { r->r.copy(status="Устарело: отключено") },sessions=store.list()) }
    }
    override fun onCleared(){discovery.stop();disconnect();super.onCleared()}
}
