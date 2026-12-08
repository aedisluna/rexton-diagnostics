package dev.rexton.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rexton.core.*
import dev.rexton.transport.*

class MainActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[DiagnosticsViewModel::class.java] }
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); enableEdgeToEdge(); setContent { RextonApp(model) } }
    override fun onStart() { super.onStart();model.onAppForeground() }
    override fun onStop() { if(!isChangingConfigurations) model.onAppBackground(); super.onStop() }
}
private val sessionIdsSaver=listSaver<List<String>,String>(save={it},restore={it.toList()})
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun RextonApp(model: DiagnosticsViewModel) {
    val state by model.ui.collectAsStateWithLifecycle()
    val devices by model.discovery.devices.collectAsStateWithLifecycle()
    val logReplay by model.logReplay.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableIntStateOf(0) }
    var exportIds by rememberSaveable(stateSaver=sessionIdsSaver) { mutableStateOf(emptyList<String>()) }
    var selectedSessions by rememberSaveable(stateSaver=sessionIdsSaver) { mutableStateOf(emptyList<String>()) }
    var zipJson by rememberSaveable { mutableStateOf(true) }
    var blackScreen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.connected,state.recording) { if(!state.connected || state.recording==null)blackScreen=false }
    val context=LocalContext.current
    fun export(uri: android.net.Uri?, json: Boolean,compressed: Boolean = false) {
        if(uri!=null && exportIds.isNotEmpty())model.export(exportIds,json,uri,compressed)
    }
    val jsonExport=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){ export(it,true) }
    val csvExport=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")){ export(it,false) }
    val zipExport=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")){ export(it,zipJson,true) }
    val replayImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.openLogFile(uri)
    }
    val permissions=rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted -> if(granted.values.all { it }) model.scan() else model.exportResult("Разрешения Bluetooth не предоставлены. Симулятор остаётся доступен") }
    val lastAdapterPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        model.reconnectLastAdapter()
    }
    fun reconnectLastAdapter() {
        val needed = model.missingLastAdapterPermissions()
        if (needed.isEmpty()) model.reconnectLastAdapter() else lastAdapterPermissions.launch(needed)
    }
    val enableBluetooth=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){model.refreshBonded()}
    var backgroundPermissionOwner by rememberSaveable { mutableStateOf<Long?>(null) }
    val backgroundPermissions=rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val current = model.ui.value
        if (backgroundPermissionOwner == current.connectionId && current.connected && current.backgroundEnabled) {
            model.setBackgroundRecording(true)
        }
        backgroundPermissionOwner=null
    }
    fun enableBackground() {
        model.setBackgroundRecording(true)
        if (!model.ui.value.connected) return
        val needed=mutableListOf<String>()
        if(context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED)needed+=Manifest.permission.BLUETOOTH_CONNECT
        if(context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)needed+=Manifest.permission.POST_NOTIFICATIONS
        if (needed.isNotEmpty()) {
            backgroundPermissionOwner = state.connectionId
            backgroundPermissions.launch(needed.toTypedArray())
        }
    }
    LaunchedEffect(state.connectionId,state.connected,state.backgroundPermissionsPending,state.appVisible) {
        if(state.connected && state.backgroundPermissionsPending && state.appVisible) {
            model.acknowledgeBackgroundPermissions(state.connectionId)
            enableBackground()
        }
    }
    val snackbars=remember{SnackbarHostState()}
    var shownExportNotice by rememberSaveable{mutableStateOf<String?>(null)}
    LaunchedEffect(state.exporting,state.exportStatus,state.exportError) {
        if(state.exporting)shownExportNotice=null
        else if(state.exportStatus!=null && state.exportError==null && state.exportStatus!=shownExportNotice) {
            shownExportNotice=state.exportStatus
            snackbars.showSnackbar(state.exportStatus!!)
        }
    }
    fun selectPage(value:Int){page=value;if(value==5)model.refreshSessions()}
    BackHandler(enabled=page in listOf(3,4,6)){selectPage(0)}
    DiagnosticTheme {
        logReplay?.let { player ->
            LogReplayDialog(player, state.appVisible, model::chooseLogMember, model::showLogMembers, model::closeLogReplay)
        }
        if(blackScreen && state.connected && state.recording!=null)BlackRecordingScreen(state){blackScreen=false}
        else BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide=maxWidth>=600.dp
            Scaffold(topBar={AppHeader(state,page,::selectPage){blackScreen=true}},
                bottomBar={if(!wide)MainNavigation(page,false,::selectPage)},
                snackbarHost={SnackbarHost(snackbars)}) { insets ->
                Row(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)) {
                    if(wide)MainNavigation(page,true,::selectPage)
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        DataSourceNotice(state)
                        val needsAttention=kwpStatusNeedsAttention(state)
                        if(state.error!=null || state.busy || needsAttention)StatusPanel(state.status,state.error ?: state.status.takeIf{needsAttention},state.busy)
                        Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.TopCenter) {
                            Box(Modifier.widthIn(max=720.dp).fillMaxSize()) {
                                when(page) {
                                    0 -> ConnectionScreen(state,devices,model,
                                        onPermissions={permissions.launch(arrayOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT))},
                                        onConnectLast=::reconnectLastAdapter,
                                        onEnable={runCatching{enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))}.onFailure{model.exportResult("Предоставьте разрешение Bluetooth перед включением: ${it.message}")}},
                                        onSettings={runCatching{context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))}.onFailure{model.exportResult("Настройки Bluetooth недоступны: ${it.message}")}},
                                        onBackground={enabled -> if (enabled) enableBackground() else model.setBackgroundRecording(false)},
                                        onRetryBackground=::enableBackground)
                                    1 -> Dashboard(state,model){selectPage(0)}
                                    2 -> DtcScreen(state,model){selectPage(0)}
                                    3 -> PidScreen(state,model){selectPage(0)}
                                    4 -> LogScreen(state)
                                    6 -> VehicleProfileScreen(state,model)
                                    5 -> SessionScreen(state,model,selectedSessions,onSelectionChange={selectedSessions=it.toList()},
                                        onOpenLog={replayImport.launch(arrayOf("*/*"))}) { ids,json,compressed ->
                                        exportIds=ids.toList()
                                        if(compressed) {
                                            zipJson=json
                                            val name=if(ids.size==1)"rexton-${ids.single()}"else"rexton-sessions-${java.time.Instant.now().toString().replace(':','-')}"
                                            zipExport.launch("$name${if(json)""else"-csv"}.zip")
                                        } else if(json)jsonExport.launch("rexton-${ids.single()}.json")else csvExport.launch("rexton-${ids.single()}.csv")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
@Composable private fun Heading(title:String,sub:String?=null){Column(Modifier.padding(top=18.dp,bottom=10.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){Text(title,style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold,modifier=Modifier.semantics{heading()});sub?.let{Text(it,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)}}}
@Composable private fun Hint(text:String){Text(text,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.padding(vertical=8.dp))}
@Composable private fun DeviceCard(device:AdapterDevice,enabled:Boolean,model:DiagnosticsViewModel,ble:Boolean){
    OutlinedCard(Modifier.fillMaxWidth().padding(vertical=4.dp)) {Column(Modifier.padding(12.dp)){Text(device.title,fontWeight=FontWeight.Bold);Text("${device.address} · ${device.rssi?.let{"$it dBm"} ?: "сопряжён"}",fontFamily=FontFamily.Monospace,fontSize=11.sp);OutlinedButton(onClick={if(ble)model.connectBle(device.address)else model.connectSpp(device.address)},enabled=enabled){Text(if(ble)"Обнаружить GATT" else "Подключить Classic SPP")}}}
}
@Composable private fun ConnectionScreen(s:DiagnosticState,devices:List<AdapterDevice>,m:DiagnosticsViewModel,onPermissions:()->Unit,onConnectLast:()->Unit,onEnable:()->Unit,onSettings:()->Unit,onBackground:(Boolean)->Unit,onRetryBackground:()->Unit){
    var scenario by rememberSaveable { mutableStateOf(ElmSimulator.Scenario.LEGACY_KWP) }
    val canConnect=!s.busy && !s.connected
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        val connectionSummary = when {
            s.reconnecting -> "Восстановление Bluetooth…"
            s.connected -> if(s.legacyProfile) "K-line · ${s.ecuStatus}" else "Адаптер отвечает"
            s.channels.isNotEmpty() || s.busy -> null
            else -> "Опрос и запись начнутся после подключения адаптера."
        }
        Heading("Соединение",connectionSummary)
        if(s.connected || s.reconnecting || s.busy || s.channels.isNotEmpty())OutlinedButton(onClick={m.disconnect()}){
            Text(if(s.connected && !s.reconnecting) "Отключить" else "Отменить подключение")
        }
        if(s.channels.isNotEmpty()) {
            Text("Выберите канал обмена",style=MaterialTheme.typography.titleMedium)
            s.channels.forEach{ch->OutlinedCard(Modifier.fillMaxWidth()){Column(Modifier.padding(12.dp)) {
                Text(ch.label,style=MaterialTheme.typography.bodySmall,fontFamily=FontFamily.Monospace)
                Button(onClick={m.useChannel(ch)},enabled=!s.busy){Text("Проверить канал")}
            }}}
        }
        if(!s.connected && !s.reconnecting) {
            if (s.lastAdapterTransport != null && s.channels.isEmpty()) {
                Button(onClick = onConnectLast, enabled = canConnect) {
                    Text("Подключить последний адаптер · ${s.lastAdapterTransport}")
                }
            }
            ActionGroup {
                Button(onClick=onPermissions,enabled=canConnect){Text("Найти адаптер")}
                TextButton(onClick=onEnable,enabled=canConnect){Text("Включить Bluetooth")}
            }
            devices.forEach{DeviceCard(it,canConnect,m,true)}
            TechnicalDetails("bluetooth-help","Разрешения Bluetooth") {
                Text("Для поиска адаптера требуется разрешение «Устройства поблизости».")
            }
            TechnicalDetails("classic-spp","Classic SPP") {
                Text("Отдельный транспорт для сопряжённых устройств. Сервис проверяется через SDP.",style=MaterialTheme.typography.bodySmall)
                ActionGroup {OutlinedButton(onClick=onSettings){Text("Настройки Bluetooth")};TextButton(onClick={m.refreshBonded()},enabled=canConnect){Text("Обновить список")}}
                s.bonded.forEach{DeviceCard(it,canConnect,m,false)}
            }
        }
        TechnicalDetails("connection-settings","Настройки соединения и фона") {
            ToggleSetting("Автовосстановление",s.autoReconnect){m.setAutoReconnect(it)}
            ToggleSetting("Пауза через 3 мин после остановки двигателя", s.autoPauseOnEngineStop, m::setAutoPauseOnEngineStop)
            ToggleSetting("Фоновая запись", s.backgroundEnabled, onBackground)
            Text(when {
                s.backgroundActive -> "Фоновая запись включена"
                s.backgroundRequested -> "Фоновая служба запускается…"
                s.backgroundEnabled && s.backgroundError != null -> "Фоновая служба не запущена"
                s.backgroundEnabled -> "Фоновая служба запускается при записи сеанса"
                else -> "Фоновая запись выключена"
            })
            if (s.backgroundEnabled && s.backgroundError != null && s.connected && s.recording != null) {
                OutlinedButton(onClick = onRetryBackground) { Text("Повторить запуск фона") }
            }
            Text("Без фоновой службы опрос при сворачивании приостанавливается.",style=MaterialTheme.typography.bodySmall)
        }
        s.backgroundError?.let{Text(it,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)}
        if(s.connected || s.kwpBlocks.isNotEmpty())TechnicalDetails("connection-diagnostics","Диагностика соединения") {
            Text(s.identity);Text("Протокол: ${s.protocol}");Text(s.status)
            if(!s.legacyProfile)Button(onClick={m.probe()},enabled=s.connected&&!s.busy){Text("Стандартный тест ECU")}
            ActionGroup {
                OutlinedButton(onClick={m.legacyProbe()},enabled=s.connected&&!s.busy&&!s.polling){Text("Проверить K-line")}
                if(s.legacyRunning)TextButton(onClick={m.stopLegacy()}){Text("Остановить после ответа")}
                if(s.legacyProfile)TextButton(onClick={m.restoreStandard()},enabled=s.connected&&!s.busy&&!s.polling){Text("Стандартный OBD")}
                if(s.simulator && s.dataSource=="synthetic" && s.connected)TextButton(onClick={m.simulateConnectionLoss()}){Text("Имитировать разрыв связи")}
            }
            s.kwpBlocks.forEach{block->
                Text("${block.reply.command.wire} · ${block.status}",style=MaterialTheme.typography.labelLarge)
                Text(block.reply.body,fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodySmall)
                if(block.issues.isNotEmpty())Text(block.issues.joinToString("; "),style=MaterialTheme.typography.bodySmall)
            }
        }
        if (s.legacyProfile || s.localDiscovery != null) {
            TechnicalDetails("local-discovery", "ECU Explorer") {
                LocalDiscoveryControls(s, m)
            }
            TechnicalDetails("active-tests", "Активные тесты") {
                Text("Подтверждённых определений для этого ЭБУ: ${ActiveTestAvailability.verifiedVehicleDefinitions.size}.",
                    style = MaterialTheme.typography.bodySmall)
                ScanDocProcedureReference()
            }
        }
        TechnicalDetails("simulation","Без автомобиля") {
            Text("Симулятор не передаёт команды в автомобиль. Записи воспроизводят прошлый обмен.",style=MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick={m.replay("kwp")},enabled=canConnect){Text("Запись Rexton: K-line")}
        OutlinedButton(onClick={m.replay("standard")},enabled=canConnect){Text("Запись Rexton: отказ OBD")}
        OutlinedButton(onClick={m.replay("kwp_poll")},enabled=canConnect){Text("Запись Rexton: периодический опрос")}
        Column(Modifier.selectableGroup()) {
            ElmSimulator.Scenario.entries.forEach { item -> ChoiceOption(label=when(item){ElmSimulator.Scenario.COLD_START->"K-line: холодный запуск и ответы Mode 01";ElmSimulator.Scenario.LEGACY_KWP_NO_DATA_ONCE->"K-line: один NO DATA, восстановление опроса";ElmSimulator.Scenario.LEGACY_KWP_OFFLINE->"K-line: ECU перестаёт отвечать, три попытки";ElmSimulator.Scenario.LEGACY_KWP_MOVING->"K-line: ненулевые обороты и скорость, очистка DTC";ElmSimulator.Scenario.LEGACY_KWP_STOPPED->"K-line: двигатель выключен, чтение и очистка DTC";ElmSimulator.Scenario.LEGACY_KWP->"K-line: стандартный OBD недоступен, фирменные блоки отвечают";ElmSimulator.Scenario.VGATE_UNREACHABLE->"Как в ZIP: ELM отвечает, связи с ECU нет";ElmSimulator.Scenario.INVENTORY->"Инвентаризация: расширенные карты, raw PID и ошибки";ElmSimulator.Scenario.NORMAL->"CAN: два ECU и пример DTC";ElmSimulator.Scenario.KLINE->"K-line / KWP";ElmSimulator.Scenario.NO_DATA->"NO DATA";ElmSimulator.Scenario.TIMEOUT->"Таймаут без prompt";ElmSimulator.Scenario.STOPPED_ONCE->"STOPPED и повтор"},selected=scenario==item,enabled=canConnect,onClick={scenario=item}) }
        }
        Button(onClick={m.simulate(scenario)},enabled=canConnect){Text("Запустить симулятор")}

        }
        Spacer(Modifier.height(16.dp))
    }
}
@Composable
private fun LocalDiscoveryControls(state: DiagnosticState, actions: DiagnosticsActions) {
    val progress = state.localDiscovery
    val enabled = state.hasLocalDiscoverySession && !state.busy
    var identifier by rememberSaveable { mutableStateOf("") }
    Text("Исследовательское чтение на неподвижном автомобиле. Опрос панели можно возобновить вручную.",
        style = MaterialTheme.typography.bodySmall)
    if (!state.hasLocalDiscoverySession && progress == null) {
        Text("Сначала получите ответ ECU через «Проверить K-line».", style = MaterialTheme.typography.bodySmall)
    }
    OutlinedButton(onClick = { actions.exploreEcu(KwpExplorerPlan.knownReads()) }, enabled = enabled) {
        Text("Прочитать всё найденное")
    }
    ActionGroup {
        OutlinedButton(onClick = { actions.exploreEcu(KwpExplorerPlan.range(KwpLocalRange.PRIORITY)) }, enabled = enabled) {
            Text("Проверить B3–BF")
        }
        TextButton(onClick = { actions.exploreEcu(KwpExplorerPlan.range(KwpLocalRange.FULL)) }, enabled = enabled) {
            Text("Проверить 00–FF")
        }
    }
    OutlinedTextField(
        value = identifier,
        onValueChange = { input ->
            val uppercase = input.uppercase(java.util.Locale.ROOT)
            if (uppercase.matches(Regex("[0-9A-F]{0,2}"))) identifier = uppercase
        },
        label = { Text("Локальный ID, 00–FF") },
        singleLine = true,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth()
    )
    ActionGroup {
        OutlinedButton(onClick = {
            identifier.toIntOrNull(16)?.let { actions.exploreEcu(KwpExplorerPlan.single(it)) }
        }, enabled = enabled && identifier.length == 2) { Text("Прочитать 21 $identifier".trim()) }
        TextButton(onClick = { actions.exploreEcu(KwpExplorerPlan.identification()) }, enabled = enabled) {
            Text("ECU Identification · 1A")
        }
    }
    OutlinedButton(onClick = { actions.exploreEcu(KwpExplorerPlan.observedProfile()) }, enabled = enabled) {
        Text("Прочитать паспорт ECU · 21 40 и 1A 80")
    }
    state.observedEcu?.takeIf { state.hasLocalDiscoverySession && it.connectionEpoch == state.connectionId }
        ?.let { ObservedEcuDetails(it) }
    if (progress != null) {
        val status = when (progress.end) {
            KwpLocalEnd.RUNNING -> if (progress.stopRequested) "Остановка после текущего ответа" else "Поиск идёт"
            KwpLocalEnd.COMPLETED -> "Поиск завершён"
            KwpLocalEnd.STOPPED -> "Поиск остановлен"
            KwpLocalEnd.ECU_UNREACHABLE -> "Поиск остановлен: ECU не подтвердил связь"
            KwpLocalEnd.ADAPTER_TIMEOUT -> "Поиск остановлен: таймаут ELM"
            KwpLocalEnd.ADAPTER_ERROR -> "Поиск остановлен: ошибка ELM"
            KwpLocalEnd.CONNECTION_LOST -> "Поиск остановлен: связь прервана"
            KwpLocalEnd.VEHICLE_MOVING -> "Поиск остановлен: автомобиль движется"
            KwpLocalEnd.SPEED_UNVERIFIED -> "Поиск остановлен: скорость не подтверждена"
            KwpLocalEnd.ENGINE_STATE_UNVERIFIED -> "Поиск остановлен: состояние двигателя не подтверждено"
            KwpLocalEnd.ENGINE_STATE_CHANGED -> "Поиск остановлен: состояние двигателя изменилось"
        }
        Text("${progress.plan.label} · $status", style = MaterialTheme.typography.titleSmall)
        if (progress.running) {
            LinearProgressIndicator(
                progress = { progress.attempted.toFloat() / progress.plan.requests.size },
                modifier = Modifier.fillMaxWidth()
            )
            progress.currentRequest?.let {
                Text("Текущий запрос: ${it.wire}", style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = actions::stopLocalDiscovery, enabled = !progress.stopRequested) {
                Text("Остановить поиск")
            }
        }
        Text("Проверено ${progress.attempted} из ${progress.plan.requests.size} · найдено ${progress.supported.size}",
            style = MaterialTheme.typography.bodyMedium)
        Text("Служебных проверок B0/B1: ${progress.serviceChecks}", style = MaterialTheme.typography.bodySmall)
        Text("Отрицательные ответы: ${progress.negatives} · NO DATA: ${progress.noData}",
            style = MaterialTheme.typography.bodySmall)
        if (progress.supported.isNotEmpty()) {
            Text(progress.supported.joinToString(" · "),
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable private fun DtcScreen(s:DiagnosticState,m:DiagnosticsViewModel,onConnection:()->Unit){
    val recordingStart=s.coldStart && s.polling
    var confirmClear by remember(s.connected,s.transport,s.recording,s.dtcs,s.kwpDtcRead?.valid,recordingStart){mutableStateOf(false)}
    if (confirmClear && s.connected && s.legacyProfile && !s.busy && s.kwpDtcRead?.valid == true) {
        var includePowertrain by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Стереть ошибки двигателя?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Приложение сохранит список ошибок до стирания и перечитает его после. Стоп-кадры не сохраняются. Стирание не устраняет причину неисправности.")
                    ToggleSetting("Дополнительная очистка Powertrain", includePowertrain) { includePowertrain = it }
                    if (includePowertrain) {
                        Text("После подтверждения 14 FF 00 отправляется 14 00 00. Влияние на ограничение тяги пока не проверено.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        confirmClear = false
                        m.clearKwpDtc(confirmed = true, includePowertrain = includePowertrain)
                    }) { Text("Стереть") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Отмена") } }
        )
    }
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item {
            Heading("Ошибки двигателя")
            ActionGroup {
                Button(onClick={m.scanDtc()},enabled=s.connected&&!s.busy&&!recordingStart&&s.dataSource!="recording"){Text("Обновить DTC")}
                if(s.connected && !s.reconnecting && s.legacyProfile && s.dtcs.isNotEmpty() && s.dataSource!="recording") {
                    OutlinedButton(onClick={confirmClear=true},colors=ButtonDefaults.outlinedButtonColors(contentColor=MaterialTheme.colorScheme.error),
                        enabled=!s.busy && !recordingStart && s.kwpDtcRead?.valid==true){Text("Стереть…")}
                }
            }
            if(recordingStart)Hint("Чтение DTC доступно после паузы записи запуска.")
            if(!s.connected)TextButton(onClick=onConnection){Text("Открыть соединение")}
            else if(!s.legacyProfile)TextButton(onClick={m.legacyProbe()},enabled=!s.busy&&s.dataSource!="recording"){Text("Проверить K-line двигателя")}
            if(s.legacyProfile && s.kwpDtcRead?.valid==true)Text(s.dtcWatchStatus,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            if(s.legacyProfile && s.kwpDtcRead?.valid==false)Text("Текущее чтение не подтверждено. Ниже — последний известный список.",color=MaterialTheme.colorScheme.tertiary,style=MaterialTheme.typography.bodyMedium)
            s.dtcClearStatus?.let{Text("Последнее стирание: $it",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}
        }
        if(s.dtcs.isEmpty())item{Hint(if(s.dtcStatus.isEmpty())"Ошибки ещё не прочитаны."else if(s.legacyProfile)dtcEmptyText(s.kwpDtcRead?.valid==true)else"Кодов для показа нет. Проверьте результаты чтения ниже.")}
        items(s.dtcs,key={"${it.category}-${it.ecu}-${it.code}"}){dtc->
            val definition=m.description(dtc.code,dtc.ecu)
            Column(Modifier.fillMaxWidth().padding(vertical=4.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                Text(dtc.code,style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold,fontFamily=FontFamily.Monospace)
                Text(definition?.description ?: "Описание из мануала не выбрано",style=MaterialTheme.typography.bodyMedium)
                Text("${dtcCategoryText(dtc.category)} · ECU ${dtc.ecu ?: "не установлен"}",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                TechnicalDetails("dtc-${dtc.ecu}-${dtc.code}","Источник и статус") {
                    dtc.statusByte?.let{Text("OEM-статус: 0x%02X · не расшифрован".format(it),fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodySmall)}
                    definition?.let{Text("${it.manual} · ${it.edition}\nСтраница ${it.page}\n${it.sourceUrl}",style=MaterialTheme.typography.bodySmall)}
                }
                HorizontalDivider()
            }
        }
        if(s.legacyProfile && s.dataSource!="recording")item {
            TechnicalDetails("dtc-watch-settings","Авточтение · ${s.dtcWatchMode.title()}"){DtcWatchSettings(s,m)}
        }
        item {
            TechnicalDetails("dtc-results","Результаты запросов") {
                s.dtcStatus.forEach{(category,status)->Text("${dtcCategoryText(category.substringBefore(" / "))} · ${category.substringAfter(" / ","ECU неизвестен")}: $status",style=MaterialTheme.typography.bodySmall)}
            }
            TechnicalDetails("manual-setup","Описания из мануала") {
                Text("Выбор относится только к описаниям DTC. Модель ECU автомобиля пока не подтверждена.",style=MaterialTheme.typography.bodyMedium)
                Column(Modifier.selectableGroup()) {
                    listOf("UNKNOWN" to "Экология не подтверждена — только коды","D27DT_EU4" to "D27DT · Euro 4").forEach{(id,title)->ChoiceOption(title,s.manualVariant==id){m.setManualVariant(id)}}
                }
                Text("ECU двигателя для описаний",style=MaterialTheme.typography.titleSmall)
                val ecus=(s.support.mapNotNull{it.ecu}+s.dtcs.mapNotNull{it.ecu}+(if(s.legacyProfile)s.kwpBlocks.filter{it.status=="RAW_RECEIVED"}.flatMap{b->b.messages.mapNotNull{it.ecu}}else emptyList())+listOfNotNull(s.kwpDtcRead?.takeIf{it.valid}?.let{"10"})).distinct()
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected=s.manualEcu==null,onClick={m.setManualEcu(null)},label={Text("Не выбран")})
                    ecus.forEach{ecu->FilterChip(selected=s.manualEcu==ecu,onClick={m.setManualEcu(ecu)},label={Text(ecu)})}
                }
            }

        }
    }
}
private fun inventoryStatusText(status:InventoryStatus):String=when(status){
    InventoryStatus.DECODED->"Получено и декодировано"
    InventoryStatus.RAW_UNDECODED->"Байты получены; формула не задана"
    InventoryStatus.NOT_ADVERTISED_RESPONSE->"Ответ вне bitmap этого ECU"
    InventoryStatus.UNVERIFIED_BOUNDARY->"Границы payload не подтверждены"
    InventoryStatus.AMBIGUOUS->"Противоречивые ответы; число не вычислено"
    InventoryStatus.EMPTY_DATA->"Пустая нагрузка ответа"
    InventoryStatus.SHORT_DATA->"Ответ короче известного формата"
    InventoryStatus.NO_DATA->"NO DATA; значения нет"
    InventoryStatus.NEGATIVE_RESPONSE->"Отрицательный ответ ECU"
    InventoryStatus.NO_RESPONSE->"Нет ответа этого ECU"
    InventoryStatus.VEHICLE_UNREACHABLE->"ELM не смог связаться с ECU"
    InventoryStatus.ADAPTER_ERROR->"Ошибка адаптера"
    InventoryStatus.STOPPED->"STOPPED"
}
@Composable private fun PidScreen(s:DiagnosticState,m:DiagnosticsViewModel,onConnection:()->Unit){
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
        item{
            Heading("Инвентаризация PID", "Однократное чтение всех объявленных стандартных PID. Каждый ответ сохраняется по ECU, даже без формулы.")
            Hint("Проход создаёт отдельную записываемую сессию. Только Mode 01; фирменного перебора нет. Список конечный: до 8 карт и 248 PID. Между запросами 200 мс. Завершите или остановите проход, затем экспортируйте JSON.")
            Button(onClick={m.inventory()},enabled=s.connected&&!s.busy&&!s.legacyProfile){Text("Считать объявленные PID")}
            if(!s.connected || s.legacyProfile){Hint(if(s.legacyProfile)"В профиле K-line стандартная инвентаризация отключена. Показания B0/B1 доступны на панели."else"Для чтения PID сначала подключитесь к адаптеру.");TextButton(onClick=onConnection){Text("Открыть соединение")}}
            if(s.inventoryRunning){
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical=10.dp))
                Text("${s.inventoryPhase} · 01${s.inventoryPid?.let{"%02X".format(it)} ?: "—"}",fontSize=13.sp)
                if(s.inventoryPhase=="Чтение PID")Text("Запрошено ${s.inventoryCompleted}/${s.inventoryTotal}",fontSize=12.sp)
                OutlinedButton(onClick={m.stopInventory()}){Text("Остановить после ответа")}
            }else if(s.inventoryPhase.isNotEmpty())Hint(s.inventoryPhase)
            if(!s.connected)Hint("Сначала подключите ELM или запустите симулятор.")
        }
        if(s.dataSource!="recording")item { TechnicalDetails("start-pids-standalone","Проверка параметров запуска") { StartPidControls(s,m) } }
        if(s.inventorySamples.isNotEmpty())item{Heading("Результаты прохода", "Строк: ${s.inventorySamples.size}. Нет ответа и неизвестный формат не означают нулевое значение.")}
        items(s.inventorySamples,key={"inventory-${it.ecu}-${it.pid}"}){sample->
            OutlinedCard(Modifier.fillMaxWidth()){
                Column(Modifier.padding(12.dp)){
                    Text("PID %02X".format(sample.pid)+" · ECU ${sample.ecu ?: "не установлен"}",fontFamily=FontFamily.Monospace,fontWeight=FontWeight.Bold,color=if(sample.value!=null)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary)
                    Text(StandardPids.dashboard.find{it.pid==sample.pid}?.title ?: "Стандартный параметр без расшифровки",fontSize=13.sp)
                    Text(inventoryStatusText(sample.status),fontSize=12.sp)
                    sample.value?.let{Text("$it ${sample.unit.orEmpty()}",fontSize=24.sp,color=MaterialTheme.colorScheme.primary)}
                    sample.messages.forEach{msg->Text("Ответ: "+msg.payload.joinToString(" "){"%02X".format(it)},fontSize=11.sp,fontFamily=FontFamily.Monospace)}
                    if(sample.issues.isNotEmpty())Hint(sample.issues.joinToString("; "))
                    Text("Запрос #${sample.commandId} · объявлен ECU: ${if(sample.advertised)"да"else"нет"}",fontSize=10.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item{Heading("Карты поддержки", "Bitmap отдельно по ECU. Список относится к Mode 01 и не перечисляет фирменные PID.")}
        if(s.support.isEmpty())item{Hint("Поддержка не установлена. Выполните тест ECU или инвентаризацию.")}
        s.support.groupBy{it.ecu}.forEach{(ecu,ranges)->
            item{Text("ECU ${ecu ?: "не установлен"}",color=MaterialTheme.colorScheme.primary,fontWeight=FontWeight.Bold,modifier=Modifier.padding(top=12.dp))}
            val pids=ranges.flatMap{it.supported}.distinct().sorted()
            if(pids.isEmpty())item{Hint("В полученной карте ни один PID не объявлен")}
            items(pids,key={"bitmap-$ecu-$it"}){pid->val def=StandardPids.dashboard.find{it.pid==pid};Text("%02X".format(pid)+"   "+(def?.title ?: if(PidBitmap.isBitmap(pid))"Следующая карта поддержки"else"Стандартный PID; формула не добавлена"),fontSize=13.sp)}
        }
    }
}
@Suppress("DEPRECATION")
@Composable private fun LogScreen(s:DiagnosticState){
    val clipboard=LocalClipboardManager.current
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
        item{Heading("Журнал обмена", "Последние 300 событий. Полный TX/RX и hex сохраняются в записываемой сессии.");OutlinedButton(onClick={clipboard.setText(AnnotatedString(s.logs.joinToString("\n")))}){Text("Копировать видимый журнал")}}
        items(s.logs.asReversed()){Text(it,fontFamily=FontFamily.Monospace,fontSize=11.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)}
    }
}
private fun sessionSize(bytes: Long): String=when {
    bytes>=1_000_000_000L->String.format(java.util.Locale.ROOT,"%.2f ГБ",bytes/1_000_000_000.0)
    bytes>=1_000_000L->String.format(java.util.Locale.ROOT,"%.1f МБ",bytes/1_000_000.0)
    else->"${bytes/1000} КБ"
}
@Composable private fun SessionScreen(s:DiagnosticState,m:DiagnosticsViewModel,selection:List<String>,onSelectionChange:(List<String>)->Unit,onOpenLog:()->Unit,onExport:(List<String>,Boolean,Boolean)->Unit){
    var historyId by rememberSaveable{mutableStateOf<String?>(null)}
    var startReportId by rememberSaveable{mutableStateOf<String?>(null)}
    var selecting by rememberSaveable{mutableStateOf(false)}
    var pendingExport by rememberSaveable(stateSaver=sessionIdsSaver){mutableStateOf(emptyList<String>())}
    var json by rememberSaveable{mutableStateOf(true)}
    var zipped by rememberSaveable{mutableStateOf(true)}
    historyId?.let{SessionHistoryDialog(it,m){historyId=null}}
    startReportId?.let { StartReportDialog(it, m, isCurrent = s.recording == it) { startReportId = null } }
    val recordingLocked=s.busy || s.inventoryRunning || s.legacyRunning || (s.legacyProfile&&s.polling)
    val exportAllowed=!s.exporting && !s.busy && !s.inventoryRunning && !s.legacyRunning
    val selected=s.sessions.filter{it.id in selection}.map{it.id}
    val selectionActive=selecting || selected.isNotEmpty()
    if(pendingExport.isNotEmpty())AlertDialog(onDismissRequest={pendingExport=emptyList()},title={Text(if(pendingExport.size==1)"Экспорт сессии"else"Экспорт ${pendingExport.size} сессий")},
        text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            ChoiceOption("JSON · полный журнал",json){json=true}
            ChoiceOption("CSV · таблица",!json){json=false}
            if(pendingExport.size==1)ToggleSetting("Сжать в ZIP",zipped){zipped=it}
            else Text("Все выбранные сессии будут в одном ZIP.")
            Text("Сжатие без потерь. Исходные ответы сохраняются.",style=MaterialTheme.typography.bodySmall)
            TechnicalDetails("export-file-names","Имена файлов"){pendingExport.forEach{Text(it,style=MaterialTheme.typography.bodySmall,fontFamily=FontFamily.Monospace)}}
        }},confirmButton={TextButton(onClick={val ids=pendingExport.toList();pendingExport=emptyList();onExport(ids,json,zipped || ids.size>1)},enabled=exportAllowed){Text("Сохранить")}},dismissButton={TextButton(onClick={pendingExport=emptyList()}){Text("Отмена")}})
    Column(Modifier.fillMaxSize()) {
        if(s.exporting || s.exportError!=null)Column(Modifier.fillMaxWidth().padding(16.dp)) {
            if(s.exporting){Text(s.exportStatus ?: "Создание экспорта…");LinearProgressIndicator(Modifier.fillMaxWidth())}
            s.exportError?.let{Text(it,color=MaterialTheme.colorScheme.error)}
        }
        if(selectionActive)Column(Modifier.padding(horizontal=16.dp,vertical=8.dp)) {
            ActionGroup {
                Button(onClick={pendingExport=selected.toList()},enabled=selected.isNotEmpty() && exportAllowed){Text("Экспорт (${selected.size})")}
                TextButton(onClick={onSelectionChange(s.sessions.map{it.id})},enabled=!s.exporting){Text("Выбрать все")}
                TextButton(onClick={onSelectionChange(emptyList());selecting=false},enabled=!s.exporting){Text("Отмена")}
            }
        }
        LazyColumn(Modifier.weight(1f),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            item {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Сессии",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold)
                        Text(if(s.recording!=null)"Запись включена"else"Сохранено: ${s.sessions.size}",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if(!selectionActive && s.sessions.isNotEmpty())TextButton(onClick={selecting=true}){Text("Выбрать")}
                }
                if (!selectionActive) OutlinedButton(onClick = onOpenLog) { Text("Открыть лог · JSON/ZIP") }
                if(s.recording!=null && !selectionActive) {
                    OutlinedButton(onClick={m.toggleRecording()},enabled=!recordingLocked){Text("Завершить запись")}
                    if(s.legacyProfile && s.polling)Text("Чтобы завершить запись, сначала поставьте опрос на паузу.",
                        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if(s.storageError!=null)Text(s.storageError,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                if(s.archiving)LinearProgressIndicator(Modifier.fillMaxWidth())
                if(s.sessions.isEmpty())Hint("Здесь появятся записи после подключения к адаптеру.")
            }
            items(s.sessions,key={it.id}){session->
                Column(Modifier.fillMaxWidth().padding(vertical=8.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        if(selectionActive)Checkbox(checked=session.id in selected,enabled=!s.exporting,onCheckedChange={checked->onSelectionChange(if(checked)selected+session.id else selected-session.id)},modifier=Modifier.semantics{contentDescription="Выбрать сессию ${session.id}"})
                        Column(Modifier.weight(1f)) {
                            Text(sessionLabel(session.id),style=MaterialTheme.typography.titleSmall)
                            Text(sessionSize(session.bytes)+(if(session.compressed)" · сжато"else"")+(if(s.recording==session.id)" · текущая"else""),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if(!selectionActive)ActionGroup {
                        if (s.recording != session.id || !s.polling && !recordingLocked) {
                            TextButton(onClick = { startReportId = session.id }) { Text("Запуски") }
                        }
                        TextButton(onClick={historyId=session.id}){Text("Графики")}
                        if (s.recording != session.id) {
                            TextButton(onClick = { m.openLogReplay(session.id) }) { Text("Воспроизвести") }
                        }
                        TextButton(onClick={pendingExport=listOf(session.id)},enabled=exportAllowed){Text("Экспорт")}
                    }
                    HorizontalDivider()
                }
            }
            item {
                TechnicalDetails("session-storage","Хранение и запись") {
                    Text("Закрытые записи сжимаются автоматически без потери данных.",style=MaterialTheme.typography.bodySmall)
                    s.storageStatus?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
                    ActionGroup {
                        if(s.recording==null && s.connected)OutlinedButton(onClick={m.toggleRecording()},enabled=!recordingLocked){Text("Начать запись")}
                        TextButton(onClick={m.refreshSessions()}){Text("Обновить список")}
                    }
                    Text("Фоновая служба управляется в разделе «Связь». Чёрный экран — кнопка в шапке.",style=MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
