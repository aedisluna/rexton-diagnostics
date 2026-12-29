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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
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
    var returnPage by rememberSaveable { mutableIntStateOf(0) }
    var includeUnknown by rememberSaveable { mutableStateOf(false) }
    var compactJson by rememberSaveable { mutableStateOf(false) }
    var exportIds by rememberSaveable(stateSaver=sessionIdsSaver) { mutableStateOf(emptyList<String>()) }
    var selectedSessions by rememberSaveable(stateSaver=sessionIdsSaver) { mutableStateOf(emptyList<String>()) }
    var zipJson by rememberSaveable { mutableStateOf(true) }
    var blackScreen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.connected,state.recording) { if(!state.connected || state.recording==null)blackScreen=false }
    val context=LocalContext.current
    fun export(uri: android.net.Uri?, json: Boolean,compressed: Boolean = false) {
        if(uri!=null && exportIds.isNotEmpty())model.export(exportIds,json,uri,compressed,includeUnknown,compactJson)
    }
    val jsonExport=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){ export(it,true) }
    val csvExport=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")){ export(it,false) }
    val zipExport=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")){ export(it,zipJson,true) }
    val oilImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importOil(uri)
    }
    val replayImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.openLogFile(uri)
    }
    val permissions=rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted -> if(granted.values.all { it }) model.scan() else model.exportResult("Разрешения Bluetooth не предоставлены") }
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
    fun selectPage(value:Int) {
        if (page !in listOf(3,4,6,8)) returnPage = page
        page = value
        if (value == 5 || value == 7) model.refreshSessions()
    }
    BackHandler(enabled=page in listOf(3,4,6,8)){selectPage(returnPage)}
    val mainPage = if (page in listOf(3,4,6,8)) returnPage else page
    DiagnosticTheme {
        logReplay?.let { player ->
            LogReplayDialog(player, state.appVisible, model::chooseLogMember, model::showLogMembers, model::closeLogReplay, model.catalog, state.manualVariant)
        }
        if(blackScreen && state.connected && state.recording!=null)BlackRecordingScreen(state){blackScreen=false}
        else BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide=maxWidth>=600.dp
            Scaffold(topBar={AppHeader(state,page,returnPage,::selectPage){blackScreen=true}},
                bottomBar={if(!wide)MainNavigation(mainPage,false,::selectPage)},
                snackbarHost={SnackbarHost(snackbars)}) { insets ->
                Row(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)) {
                    if(wide)MainNavigation(mainPage,true,::selectPage)
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        val needsAttention=kwpStatusNeedsAttention(state)
                        if(state.error!=null || state.busy || needsAttention)StatusPanel(state.status,state.error ?: state.status.takeIf{needsAttention},state.busy)
                        Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.TopCenter) {
                            Box(Modifier.widthIn(max=720.dp).fillMaxSize()) {
                                val snapshots = if (page == 5 || page == 7) {
                                    val summaries by model.summaries.collectAsStateWithLifecycle()
                                    val ids = state.sessions.map { it.id }
                                    LaunchedEffect(ids, state.recording) { model.indexSessions(ids) }
                                    summaries
                                } else emptyMap()
                                when(page) {
                                    0 -> ConnectionScreen(state,devices,model,
                                        onPermissions={permissions.launch(arrayOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT))},
                                        onConnectLast=::reconnectLastAdapter,
                                        onEnable={runCatching{enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))}.onFailure{model.exportResult("Предоставьте разрешение Bluetooth перед включением: ${it.message}")}},
                                        onSettings={runCatching{context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))}.onFailure{model.exportResult("Настройки Bluetooth недоступны: ${it.message}")}},
                                        onBackground={enabled -> if (enabled) enableBackground() else model.setBackgroundRecording(false)},
                                        onRetryBackground=::enableBackground,onCompatibility={selectPage(3)})
                                    1 -> Column(Modifier.fillMaxSize()) {
                                        OilRow(model) { selectPage(8) }
                                        Box(Modifier.weight(1f)) { Dashboard(state,model){selectPage(0)} }
                                    }
                                    8 -> OilScreen(model) { oilImport.launch(arrayOf("*/*")) }
                                    2 -> DtcScreen(state,model,{selectPage(6)}){selectPage(0)}
                                    3 -> PidScreen(state,model){selectPage(0)}
                                    4 -> LogScreen(state)
                                    6 -> VehicleProfileScreen(state,model)
                                    7 -> FuelScreen(state,snapshots){replayImport.launch(arrayOf("*/*"))}
                                    5 -> SessionScreen(state,model,snapshots,selectedSessions,onSelectionChange={selectedSessions=it.toList()},
                                        onOpenLog={replayImport.launch(arrayOf("*/*"))}) { ids,json,compressed,unknown,compact ->
                                        compactJson=compact
                                        includeUnknown=unknown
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
@Composable private fun Heading(title: String) {
    Text(title, Modifier.padding(top = 12.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}
@Composable private fun Hint(text:String){Text(text,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.padding(vertical=8.dp))}
@Composable
private fun DeviceRow(device: AdapterDevice, enabled: Boolean, model: DiagnosticsViewModel, ble: Boolean) {
    val action = if (ble) "Найти каналы у ${device.title}" else "Подключить ${device.title} по SPP"
    val signal = device.rssi?.let { " ($it dBm)" }.orEmpty()
    ActionRow(action, onClick = {
        if (ble) model.connectBle(device.address) else model.connectSpp(device.address)
    }, enabled = enabled, detail = device.address + signal)
}
@Composable private fun ConnectionScreen(s:DiagnosticState,devices:List<AdapterDevice>,m:DiagnosticsViewModel,onPermissions:()->Unit,onConnectLast:()->Unit,onEnable:()->Unit,onSettings:()->Unit,onBackground:(Boolean)->Unit,onRetryBackground:()->Unit,onCompatibility:()->Unit){
    val canConnect=!s.busy && !s.connected
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        val connectionSummary = when {
            s.reconnecting -> "Восстановление Bluetooth…"
            s.connected -> if(s.legacyProfile) "K-line\n${s.ecuStatus}" else "Адаптер отвечает"
            s.channels.isNotEmpty() || s.busy -> null
            else -> "После подключения начнётся запись. Опрос включится после проверки K-line."
        }
        connectionSummary?.let { Hint(it) }
        if(s.connected || s.reconnecting || s.busy || s.channels.isNotEmpty())OutlinedButton(onClick={m.disconnect()}){
            Text(if(s.connected && !s.reconnecting) "Отключить" else "Отменить подключение")
        }
        s.channels.forEach { channel ->
            ActionRow("Проверить канал", { m.useChannel(channel) }, enabled = !s.busy, detail = channel.label)
        }
        if (!s.connected && !s.reconnecting && s.channels.isEmpty()) {
            val transport = s.lastAdapterTransport
            if (transport != null) {
                Button(onClick = onConnectLast, enabled = canConnect) {
                    Text("Подключить последний адаптер ($transport)")
                }
            }
            ActionGroup {
                if (transport == null) {
                    Button(onClick = onPermissions, enabled = canConnect) { Text("Найти адаптер") }
                } else {
                    TextButton(onClick = onPermissions, enabled = canConnect) { Text("Найти другой адаптер") }
                }
                TextButton(onClick = onEnable, enabled = canConnect) { Text("Включить Bluetooth") }
            }
            devices.forEach { DeviceRow(it, canConnect, m, true) }
            TechnicalDetails("classic-spp", "Сопряжённые устройства (Classic SPP)") {
                ActionGroup {
                    TextButton(onClick = onSettings) { Text("Настройки Bluetooth") }
                    TextButton(onClick = { m.refreshBonded() }, enabled = canConnect) { Text("Обновить список") }
                }
                s.bonded.forEach { DeviceRow(it, canConnect, m, false) }
            }
        }
        TechnicalDetails("connection-settings","Подключение и запись") {
            if (s.lastAdapterTransport != null) Text("При запуске приложение ищет последний адаптер.", style = MaterialTheme.typography.bodySmall)
            Text("Для поиска нужен доступ к устройствам поблизости.", style = MaterialTheme.typography.bodySmall)
            ToggleSetting("Восстановить связь при обрыве",s.autoReconnect){m.setAutoReconnect(it)}
            ToggleSetting("Пауза через 3 мин после остановки двигателя", s.autoPauseOnEngineStop, m::setAutoPauseOnEngineStop)
            ToggleSetting("Фоновая запись", s.backgroundEnabled, onBackground)
            val backgroundStatus = when {
                s.backgroundActive -> "Запись идёт в фоне"
                s.backgroundRequested -> "Запускается фоновая запись…"
                s.backgroundEnabled && s.backgroundError == null -> "Фоновая запись начнётся вместе с сессией."
                else -> "При сворачивании приложения опрос приостановится."
            }
            Text(backgroundStatus, style = MaterialTheme.typography.bodySmall)
            if (s.backgroundEnabled && s.backgroundError != null && s.connected && s.recording != null) {
                OutlinedButton(onClick = onRetryBackground) { Text("Повторить запуск фона") }
            }
        }
        s.backgroundError?.let{Text(it,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)}
        if(s.connected || s.kwpBlocks.isNotEmpty())TechnicalDetails("connection-diagnostics","Диагностика соединения") {
            Text(s.identity);Text("Протокол: ${s.protocol}");Text(s.status)
            ActionGroup {
                OutlinedButton(onClick={m.legacyProbe()},enabled=s.connected&&!s.busy&&!s.polling){Text("Снять показания K-line")}
                if(s.legacyRunning)TextButton(onClick={m.stopLegacy()}){Text("Остановить после ответа")}

            }
            s.kwpBlocks.forEach { block ->
                Text("${block.reply.command.wire}  ${responseLabel(block.status)}",style=MaterialTheme.typography.labelLarge)
                if (block.issues.isNotEmpty()) Text(block.issues.joinToString(", "),style=MaterialTheme.typography.bodySmall)
            }
        }
        if (s.legacyProfile || s.localDiscovery != null) {
            TechnicalDetails("local-discovery", "ECU Explorer") {
                LocalDiscoveryControls(s, m)
            }
        }
        ActionRow("Совместимость OBD", onCompatibility)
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
        Text("Сначала получите ответ ЭБУ через «Снять показания K-line».", style = MaterialTheme.typography.bodySmall)
    }
    OutlinedButton(onClick = { actions.exploreEcu(KwpExplorerPlan.knownReads()) }, enabled = enabled) {
        Text("Прочитать всё найденное")
    }
    TechnicalDetails("discovery-advanced", "Другие запросы к ЭБУ") {
        TextButton(onClick = { actions.exploreEcu(KwpExplorerPlan.range(KwpLocalRange.FULL)) }, enabled = enabled) {
            Text("Проверить 00–FF")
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
                Text("Идентификация ЭБУ (1A)")
            }
        }
    }
    OutlinedButton(onClick = { actions.exploreEcu(KwpExplorerPlan.observedProfile()) }, enabled = enabled) {
        Text("Паспорт ЭБУ")
    }
    state.observedEcu?.takeIf { state.hasLocalDiscoverySession && it.connectionEpoch == state.connectionId }
        ?.let { ObservedEcuDetails(it) }
    if (progress != null) {
        val status = when (progress.end) {
            KwpLocalEnd.RUNNING -> if (progress.stopRequested) "Остановка после текущего ответа" else "Поиск идёт"
            KwpLocalEnd.COMPLETED -> "Поиск завершён"
            KwpLocalEnd.STOPPED -> "Поиск остановлен"
            KwpLocalEnd.ECU_UNREACHABLE -> "Поиск остановлен: ЭБУ не подтвердил связь"
            KwpLocalEnd.ADAPTER_TIMEOUT -> "Поиск остановлен: таймаут ELM"
            KwpLocalEnd.ADAPTER_ERROR -> "Поиск остановлен: ошибка ELM"
            KwpLocalEnd.CONNECTION_LOST -> "Поиск остановлен: связь прервана"
            KwpLocalEnd.VEHICLE_MOVING -> "Поиск остановлен: автомобиль движется"
            KwpLocalEnd.SPEED_UNVERIFIED -> "Поиск остановлен: скорость не подтверждена"
            KwpLocalEnd.ENGINE_STATE_UNVERIFIED -> "Поиск остановлен: состояние двигателя не подтверждено"
            KwpLocalEnd.ENGINE_STATE_CHANGED -> "Поиск остановлен: состояние двигателя изменилось"
        }
        Text("${progress.plan.label}\n$status", style = MaterialTheme.typography.titleSmall)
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
        Text("Проверено ${progress.attempted} из ${progress.plan.requests.size}, найдено ${progress.supported.size}",
            style = MaterialTheme.typography.bodyMedium)
        Text("Служебных проверок B0/B1: ${progress.serviceChecks}", style = MaterialTheme.typography.bodySmall)
        Text("Отрицательные ответы: ${progress.negatives}\nNO DATA: ${progress.noData}",
            style = MaterialTheme.typography.bodySmall)
        if (progress.supported.isNotEmpty()) {
            Text(progress.supported.joinToString(),
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable private fun DtcScreen(s:DiagnosticState,m:DiagnosticsViewModel,onProfile:()->Unit,onConnection:()->Unit){
    var browse by rememberSaveable { mutableStateOf(false) }
    if (browse) ReferenceBrowser(m.catalog, s.manualVariant) { browse = false }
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
            if (!s.connected) {
                if (s.dtcStatus.isEmpty() && s.dtcs.isEmpty()) Hint("Для чтения ошибок нужен адаптер.")
                ConnectButton(onConnection)
            }
            if (s.connected) ActionGroup {
                Button(onClick = { m.scanDtc() }, enabled = !s.busy && !recordingStart) {
                    Text(if (s.dtcStatus.isEmpty()) "Прочитать DTC" else "Обновить DTC")
                }
                if(!s.reconnecting && s.legacyProfile && s.dtcs.isNotEmpty()) {
                    OutlinedButton(onClick={confirmClear=true},colors=ButtonDefaults.outlinedButtonColors(contentColor=MaterialTheme.colorScheme.error),
                        enabled=!s.busy && !recordingStart && s.kwpDtcRead?.valid==true){Text("Стереть…")}
                }
            }
            if(recordingStart)Hint("Чтение DTC доступно после паузы записи запуска.")
            if (s.connected && !s.legacyProfile)TextButton(onClick={m.legacyProbe()},enabled=!s.busy){Text("Проверить K-line двигателя")}
            if(s.legacyProfile && s.kwpDtcRead?.valid==true)Text(s.dtcWatchStatus,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            if(s.legacyProfile && s.kwpDtcRead?.valid!=true && (s.dtcs.isNotEmpty() || s.kwpDtcRead!=null))Text("Текущее чтение не подтверждено. Ниже — последний известный список.",color=MaterialTheme.colorScheme.tertiary,style=MaterialTheme.typography.bodyMedium)
            s.dtcClearStatus?.let{Text("Последнее стирание: $it",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}
        }
        if(s.dtcs.isEmpty() && (s.connected || s.dtcStatus.isNotEmpty()))item{Hint(if(s.dtcStatus.isEmpty())"Ошибки ещё не прочитаны."else if(s.legacyProfile)dtcEmptyText(s.kwpDtcRead?.valid==true)else"Кодов для показа нет. Проверьте результаты чтения ниже.")}
        item {
            ActionRow("Справочник DTC", { browse = true })
            val chooseAddress = !s.legacyProfile && s.dtcs.isNotEmpty() && s.manualEcu == null
            ActionRow("Автомобиль и ЭБУ", onProfile,
                detail = if (chooseAddress) "Выберите адрес двигателя для расшифровки OBD." else null)
        }
        items(s.dtcs,key={"${it.category}-${it.ecu}-${it.code}"}){dtc->
            val definition=m.description(dtc.code,dtc.ecu)
            Column(Modifier.fillMaxWidth().padding(vertical=4.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                Text(dtc.code,style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold,fontFamily=FontFamily.Monospace)
                definition?.let { ManualEntry(it,s.manualVariant) }
                if (definition != null && dtc.code in glowCodes) Text("В руководствах различается нумерация свечей. Сверьте обе редакции ниже.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.tertiary)
                if (definition == null && s.legacyProfile && dtc.ecu == "10")
                    Text("Код не найден в справочниках двигателя",style=MaterialTheme.typography.bodySmall)
                Text("${dtcCategoryText(dtc.category)} (ЭБУ ${dtc.ecu ?: "не установлен"})",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                TechnicalDetails("dtc-${dtc.ecu}-${dtc.code}","Источник и статус") {
                    dtc.statusByte?.let{Text("OEM-статус: 0x%02X (не расшифрован)".format(it),fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodySmall)}
                    definition?.let { primary ->
                        ManualLink(primary)
                        references(m.catalog,dtc.code,s.manualVariant).filter { it != primary }.forEach {
                            ManualEntry(it,s.manualVariant)
                            ManualLink(it)
                        }
                    }
                }
                HorizontalDivider()
            }
        }
        if(s.legacyProfile)item {
            TechnicalDetails("dtc-watch-settings","Авточтение (${s.dtcWatchMode.title()})"){DtcWatchSettings(s,m)}
        }
        if (s.dtcStatus.isNotEmpty()) item {
            TechnicalDetails("dtc-results","Результаты запросов") {
                s.dtcStatus.forEach{(category,status)->Text("${dtcCategoryText(category.substringBefore(" / "))} (${category.substringAfter(" / ","ЭБУ неизвестен")})\n$status",style=MaterialTheme.typography.bodySmall)}
            }
        }
    }
}
private fun inventoryStatusText(status:InventoryStatus):String=when(status){
    InventoryStatus.DECODED->"Получено и декодировано"
    InventoryStatus.RAW_UNDECODED->"Байты получены; формула не задана"
    InventoryStatus.NOT_ADVERTISED_RESPONSE->"Ответ на PID вне карты поддержки ЭБУ"
    InventoryStatus.UNVERIFIED_BOUNDARY->"Границы payload не подтверждены"
    InventoryStatus.AMBIGUOUS->"Противоречивые ответы; число не вычислено"
    InventoryStatus.EMPTY_DATA->"Пустая нагрузка ответа"
    InventoryStatus.SHORT_DATA->"Ответ короче известного формата"
    InventoryStatus.NO_DATA->"NO DATA; значения нет"
    InventoryStatus.NEGATIVE_RESPONSE->"Отрицательный ответ ЭБУ"
    InventoryStatus.NO_RESPONSE->"Нет ответа этого ЭБУ"
    InventoryStatus.VEHICLE_UNREACHABLE->"ELM не смог связаться с ЭБУ"
    InventoryStatus.ADAPTER_ERROR->"Ошибка адаптера"
    InventoryStatus.STOPPED->"Опрос остановлен"
}
@Composable private fun PidScreen(s:DiagnosticState,m:DiagnosticsViewModel,onConnection:()->Unit){
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
        item{
            when {
                !s.connected -> {
                    Hint("Для проверки стандартных PID нужен адаптер.")
                    ConnectButton(onConnection)
                }
                s.legacyProfile -> OutlinedButton(onClick={m.restoreStandard()},enabled=!s.busy&&!s.polling){Text("Переключиться с K-line на OBD")}
                else -> {
                    Button(onClick={m.probe()},enabled=!s.busy&&!s.polling){Text("Проверить стандартный OBD")}
                    OutlinedButton(onClick={m.inventory()},enabled=!s.busy&&!s.polling){Text("Считать объявленные PID")}
                    Hint("Инвентаризация Mode 01 создаёт отдельную запись. Между запросами 200 мс.")
                }
            }
            if(s.inventoryRunning){
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical=10.dp))
                Text("${s.inventoryPhase}  01${s.inventoryPid?.let{"%02X".format(it)} ?: "—"}",fontSize=13.sp)
                if(s.inventoryPhase=="Чтение PID")Text("Запрошено ${s.inventoryCompleted}/${s.inventoryTotal}",fontSize=12.sp)
                OutlinedButton(onClick={m.stopInventory()}){Text("Остановить после ответа")}
            }else if(s.inventoryPhase.isNotEmpty())Hint(s.inventoryPhase)
        }
        if(s.connected)item { TechnicalDetails("start-pids-standalone","Проверка параметров запуска") { StartPidControls(s,m) } }
        if(s.inventorySamples.isNotEmpty())item{Heading("Результаты проверки")}
        items(s.inventorySamples,key={"inventory-${it.ecu}-${it.pid}"}){sample->
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                Text("PID %02X".format(sample.pid) + " (ЭБУ ${sample.ecu ?: "не установлен"})",
                    style = MaterialTheme.typography.titleSmall)
                Text(StandardPids.dashboard.find { it.pid == sample.pid }?.title ?: "Параметр без расшифровки")
                Text(inventoryStatusText(sample.status), style = MaterialTheme.typography.bodySmall)
                sample.value?.let { Text("$it ${sample.unit.orEmpty()}", style = MaterialTheme.typography.headlineSmall) }
                if (sample.issues.isNotEmpty()) Hint(sample.issues.joinToString("; "))
                TechnicalDetails("pid-${sample.commandId}", "Запрос №${sample.commandId}") {
                    Text(if (sample.advertised) "ЭБУ объявил поддержку PID" else "ЭБУ не объявил поддержку PID")
                    sample.messages.forEach { msg ->
                        Text(msg.payload.joinToString(" ") { "%02X".format(it) },
                            style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
        if (s.support.isNotEmpty()) item { Heading("Поддержка PID в Mode 01") }
        s.support.groupBy{it.ecu}.forEach{(ecu,ranges)->
            item{Text("ЭБУ ${ecu ?: "не установлен"}",color=MaterialTheme.colorScheme.primary,fontWeight=FontWeight.Bold,modifier=Modifier.padding(top=12.dp))}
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
        item {
            if (s.logs.isEmpty()) Hint("Здесь появятся запросы и ответы после подключения адаптера.")
            else {
                Hint("Здесь видно до 300 событий. Полный обмен хранится в сессии.")
                TextButton(onClick = { clipboard.setText(AnnotatedString(s.logs.joinToString("\n"))) }) {
                    Text("Копировать видимый журнал")
                }
            }
        }
        items(s.logs.asReversed()){Text(it,fontFamily=FontFamily.Monospace,fontSize=11.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)}
    }
}
private fun sessionSize(bytes: Long): String=when {
    bytes>=1_000_000_000L->String.format(java.util.Locale.ROOT,"%.2f ГБ",bytes/1_000_000_000.0)
    bytes>=1_000_000L->String.format(java.util.Locale.ROOT,"%.1f МБ",bytes/1_000_000.0)
    else->"${bytes/1000} КБ"
}
@Composable private fun SessionScreen(s:DiagnosticState,m:DiagnosticsViewModel,summaries:Map<String,SessionSummary>,selection:List<String>,onSelectionChange:(List<String>)->Unit,onOpenLog:()->Unit,onExport:(List<String>,Boolean,Boolean,Boolean,Boolean)->Unit){
    var compact by rememberSaveable { mutableStateOf(false) }
    var includeUnknown by rememberSaveable { mutableStateOf(false) }
    var showAux by rememberSaveable { mutableStateOf(false) }
    val indexing = s.sessions.any { it.id !in summaries }
    val shown=s.sessions.filter { showAux || it.id == s.recording || summaries[it.id]?.trip == true }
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
    val selected=shown.filter{it.id in selection}.map{it.id}
    val selectionActive=selecting || selected.isNotEmpty()
    if(pendingExport.isNotEmpty())AlertDialog(onDismissRequest={pendingExport=emptyList()},title={Text(if(pendingExport.size==1)"Экспорт сессии"else"Экспорт ${pendingExport.size} сессий")},
        text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            ChoiceOption("Полный JSON",json && !compact){json=true;compact=false}
            ChoiceOption("JSON без повторов кадров",json && compact){json=true;compact=true}
            if (json && compact) Text("Байты и время запроса хранятся один раз в блоке KWP. Все показания сохраняются.",style=MaterialTheme.typography.bodySmall)
            ChoiceOption("Таблица CSV",!json){json=false}
            if(pendingExport.size==1)ToggleSetting("Сжать в ZIP",zipped){zipped=it}
            else Text("Все выбранные сессии будут в одном ZIP.")
            if(zipped || pendingExport.size>1)ToggleSetting("Приложить неизвестные ответы KWP",includeUnknown){includeUnknown=it}
            Text("Журнал содержит исходный обмен и может включать идентификаторы автомобиля.",style=MaterialTheme.typography.bodySmall)
            TechnicalDetails("export-file-names","Имена файлов"){pendingExport.forEach{Text(it,style=MaterialTheme.typography.bodySmall,fontFamily=FontFamily.Monospace)}}
        }},confirmButton={TextButton(onClick={val ids=pendingExport.toList();pendingExport=emptyList();onExport(ids,json,zipped || ids.size>1,includeUnknown,json && compact)},enabled=exportAllowed){Text("Сохранить файл")}},dismissButton={TextButton(onClick={pendingExport=emptyList()}){Text("Отмена")}})
    Column(Modifier.fillMaxSize()) {
        if(s.exporting || s.exportError!=null)Column(Modifier.fillMaxWidth().padding(16.dp)) {
            if(s.exporting){Text(s.exportStatus ?: "Создание экспорта…");LinearProgressIndicator(Modifier.fillMaxWidth())}
            s.exportError?.let{Text(it,color=MaterialTheme.colorScheme.error)}
        }
        if(selectionActive)Column(Modifier.padding(horizontal=16.dp,vertical=8.dp)) {
            ActionGroup {
                Button(onClick={pendingExport=selected.toList()},enabled=selected.isNotEmpty() && exportAllowed){Text("Экспорт (${selected.size})")}
                TextButton(onClick={onSelectionChange(shown.map{it.id})},enabled=!s.exporting){Text("Выбрать все")}
                TextButton(onClick={onSelectionChange(emptyList());selecting=false},enabled=!s.exporting){Text("Отмена")}
            }
        }
        LazyColumn(Modifier.weight(1f),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            item {
                if (!selectionActive) {
                    ActionGroup {
                        Button(onClick = onOpenLog) { Text("Открыть журнал") }
                        if (shown.isNotEmpty()) TextButton(onClick = { selecting = true }) { Text("Выбрать") }
                    }
                    if (showAux || s.sessions.any { it.id != s.recording && summaries[it.id]?.trip == false }) {
                        ToggleSetting("Служебные и тестовые записи", showAux) { showAux = it }
                    }
                }
                if (indexing) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
                else if (shown.isEmpty()) Hint(if (s.sessions.isEmpty()) "Откройте JSON или ZIP с поездкой." else "Поездок пока нет.")
                if(s.recording!=null && !selectionActive) {
                    OutlinedButton(onClick={m.toggleRecording()},enabled=!recordingLocked){Text("Завершить запись")}
                    if(s.legacyProfile && s.polling)Text("Чтобы завершить запись, сначала поставьте опрос на паузу.",
                        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if(s.storageError!=null)Text(s.storageError,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                if(s.archiving)LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            items(shown,key={it.id}){session->
                val info=summaries[session.id]
                Column(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    val checked = session.id in selected
                    val playable = info?.replay == true && s.recording != session.id
                    val rowAction = when {
                        selectionActive -> Modifier.toggleable(checked, enabled = !s.exporting, role = Role.Checkbox) { include ->
                            onSelectionChange(if (include) selected + session.id else selected - session.id)
                        }
                        playable -> Modifier.clickable(role = Role.Button, onClickLabel = "Воспроизвести") {
                            m.openLogReplay(session.id)
                        }
                        else -> Modifier
                    }
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(rowAction),
                        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (selectionActive) Checkbox(checked, onCheckedChange = null, enabled = !s.exporting)
                        else if (playable) Icon(painterResource(R.drawable.ic_play), "Воспроизвести",
                            tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            Text(sessionLabel(session.id), style = MaterialTheme.typography.titleMedium)
                            val label = when {
                                s.recording == session.id -> "Идёт запись"
                                info == null -> "Обработка…"
                                else -> info.label
                            }
                            Text(label, style = MaterialTheme.typography.bodySmall,
                                color = if (info?.unreadable == true) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(sessionSize(session.bytes) + if (session.compressed) " (сжато)" else "",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if(!selectionActive)ActionGroup {
                        if (info?.rpm == true && (s.recording != session.id || !s.polling && !recordingLocked)) {
                            TextButton(onClick = { startReportId = session.id }) { Text("Запуски") }
                        }
                        if(info?.plots==true)TextButton(onClick={historyId=session.id}){Text("Графики")}
                        TextButton(onClick={pendingExport=listOf(session.id)},enabled=exportAllowed){Text("Экспорт")}
                    }
                }
            }
            if (!selectionActive) item {
                TechnicalDetails("session-storage","Хранение и запись") {
                    Text("Закрытые записи сжимаются автоматически без потери данных.",style=MaterialTheme.typography.bodySmall)
                    s.storageStatus?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
                    ActionGroup {
                        if(s.recording==null && s.connected)OutlinedButton(onClick={m.toggleRecording()},enabled=!recordingLocked){Text("Начать запись")}
                        TextButton(onClick={m.refreshSessions()}){Text("Обновить список")}
                    }
                }
            }
        }
    }
}
