package dev.rexton.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[DiagnosticsViewModel::class.java] }
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); enableEdgeToEdge(); setContent { RextonApp(model) } }
    override fun onStart() { super.onStart();model.onAppForeground() }
    override fun onStop() { if(!isChangingConfigurations) model.onAppBackground(); super.onStop() }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun RextonApp(model: DiagnosticsViewModel) {
    val state by model.ui.collectAsStateWithLifecycle()
    val devices by model.discovery.devices.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableIntStateOf(0) }
    var exportId by rememberSaveable { mutableStateOf<String?>(null) }
    var blackScreen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.connected,state.recording) { if(!state.connected || state.recording==null)blackScreen=false }
    val context=LocalContext.current
    val compactHeader=windowHeightDp()<480.dp || LocalDensity.current.fontScale>1.2f
    val scope=rememberCoroutineScope()
    fun export(uri: android.net.Uri?, json: Boolean) {
        val id=exportId ?: return
        if(uri!=null) scope.launch(Dispatchers.IO) {
            try { val stream=context.contentResolver.openOutputStream(uri) ?: error("Не удалось открыть файл"); model.export(id,json,stream); model.exportResult(null) }
            catch(e:Exception){model.exportResult("Экспорт не сохранён: ${e.message}")}
        }
    }
    val jsonExport=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){ export(it,true) }
    val csvExport=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")){ export(it,false) }
    val permissions=rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted -> if(granted.values.all { it }) model.scan() else model.exportResult("Разрешения Bluetooth не предоставлены. Симулятор остаётся доступен") }
    val enableBluetooth=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){model.refreshBonded()}
    val backgroundPermissions=rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { model.setBackgroundRecording(true) }
    fun enableBackground() {
        val needed=mutableListOf<String>()
        if(Build.VERSION.SDK_INT>=31 && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED)needed+=Manifest.permission.BLUETOOTH_CONNECT
        if(Build.VERSION.SDK_INT>=33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)needed+=Manifest.permission.POST_NOTIFICATIONS
        if(needed.isEmpty())model.setBackgroundRecording(true)else backgroundPermissions.launch(needed.toTypedArray())
    }
    DiagnosticTheme {
        if(blackScreen && state.connected && state.recording!=null)BlackRecordingScreen{blackScreen=false}
        else Scaffold(topBar={
            Column {
                TopAppBar(title={Text("Rexton Diagnostics",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold,maxLines=1,overflow=TextOverflow.Ellipsis)},actions={Text(BuildConfig.VERSION_NAME,modifier=Modifier.padding(horizontal=16.dp),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)})
                if(!compactHeader)Text("Rexton 2008 · 2.7 D · АКПП",Modifier.padding(horizontal=16.dp,vertical=4.dp),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                if(state.simulator) Surface(color=MaterialTheme.colorScheme.tertiaryContainer,contentColor=MaterialTheme.colorScheme.onTertiaryContainer) { Text(if(state.dataSource=="recording")"Запись поездки · прошлые данные"else"Симулятор · не автомобиль",modifier=Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=8.dp),style=MaterialTheme.typography.labelMedium,fontWeight=FontWeight.Bold) }
                PrimaryScrollableTabRow(selectedTabIndex=page,edgePadding=8.dp) {
                    listOf("Соединение","Панель","DTC","PID","Журнал","Сессии").forEachIndexed { i,title -> Tab(selected=page==i,onClick={page=i;if(i==5)model.refreshSessions()},text={Text(title)}) }
                }
            }
        }) { insets ->
            Column(Modifier.fillMaxSize().padding(insets)) {
                StatusPanel(state.status,state.error,state.busy)
                Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.TopCenter) {
                Box(Modifier.widthIn(max=720.dp).fillMaxSize()) {
                when(page) {
                    0 -> ConnectionScreen(state,devices,model,onPermissions={permissions.launch(if(Build.VERSION.SDK_INT>=31) arrayOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION))},onEnable={runCatching{enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))}.onFailure{model.exportResult("Предоставьте разрешение Bluetooth перед включением: ${it.message}")}},onSettings={runCatching{context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))}.onFailure{model.exportResult("Настройки Bluetooth недоступны: ${it.message}")}})
                    1 -> Dashboard(state,model){page=0}
                    2 -> DtcScreen(state,model){page=0}
                    3 -> PidScreen(state,model){page=0}
                    4 -> LogScreen(state)
                    5 -> SessionScreen(state,model,onBackground={if(state.backgroundRequested)model.setBackgroundRecording(false)else enableBackground()},onBlack={blackScreen=true}) { id,json -> exportId=id; if(json)jsonExport.launch("rexton-$id.json") else csvExport.launch("rexton-$id.csv") }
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
@Composable private fun ConnectionScreen(s:DiagnosticState,devices:List<AdapterDevice>,m:DiagnosticsViewModel,onPermissions:()->Unit,onEnable:()->Unit,onSettings:()->Unit){
    var scenario by rememberSaveable { mutableStateOf(ElmSimulator.Scenario.NORMAL) }
    val canConnect=!s.busy && !s.connected
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=16.dp)){
        Heading("Соединение с автомобилем", if(s.legacyProfile) "Профиль: D20DT/D27DT · K-line, предварительная расшифровка" else "Профиль: стандартный OBD-II / EOBD")
        if(s.connected || s.busy || s.channels.isNotEmpty()) OutlinedButton(onClick={m.disconnect()}){Text("Отключить / отменить")}
        if(s.identity.isNotBlank()) {Text(s.identity,fontFamily=FontFamily.Monospace,color=MaterialTheme.colorScheme.primary);Hint("Протокол: ${s.protocol}")}
        if(s.connected || s.dataSource=="recording" && s.kwpBlocks.isNotEmpty()) {
            Hint((if(s.dataSource=="recording")"Записанный обмен · ECU: "else"ELM: отвечает · ECU: ")+s.ecuStatus)
            if(!s.legacyProfile) Button(onClick={m.probe()},enabled=s.connected&&!s.busy){Text("Стандартный тест ECU")}
            Heading("Двигатель · K-line", "Отдельный пробник D20DT/D27DT. Читает блоки 21B0 и 21B1; предварительные показания доступны на вкладке «Панель». Вариант ECU и формулы требуют сверки.")
            Button(onClick={m.legacyProbe()},enabled=s.connected&&!s.busy){Text("Проверить K-line D20DT/D27DT")}
            if(s.legacyRunning) OutlinedButton(onClick={m.stopLegacy()}){Text("Остановить после ответа")}
            if(s.legacyProfile) OutlinedButton(onClick={m.restoreStandard()},enabled=s.connected&&!s.busy){Text("Вернуть стандартный OBD")}
            s.kwpBlocks.forEach { block ->
                OutlinedCard(Modifier.fillMaxWidth().padding(vertical=4.dp)) { Column(Modifier.padding(12.dp)) {
                    Text("${block.reply.command.wire} · ${block.status}",fontWeight=FontWeight.Bold)
                    Hint("Исходный блок сохранён; предварительные показания — на вкладке «Панель»")
                    block.messages.forEach { msg ->
                        Text("ECU ${msg.ecu ?: "не установлен"}"+(if(block.status=="RAW_RECEIVED")" · ${msg.payload.size-2} байт данных"else""),fontSize=12.sp)
                        Text(msg.payload.joinToString(" "){"%02X".format(it)},fontFamily=FontFamily.Monospace,fontSize=11.sp)
                    }
                    if(block.messages.isEmpty())Text(block.reply.body,fontFamily=FontFamily.Monospace,fontSize=11.sp)
                    if(block.issues.isNotEmpty())Hint(block.issues.joinToString("; "))
                } }
            }
        }
        if(s.channels.isNotEmpty()){
            Heading("RX / TX канал","UUID получены от устройства. Выберите подходящее сочетание; автоматического перебора с записью нет.")
            s.channels.forEach { ch -> OutlinedCard(Modifier.fillMaxWidth().padding(vertical=4.dp)){Column(Modifier.padding(12.dp)){Text(ch.label,fontSize=11.sp,fontFamily=FontFamily.Monospace);Button(onClick={m.useChannel(ch)},enabled=!s.busy){Text("Выбрать и проверить ELM")}}} }
        }
        Heading("Bluetooth LE", "Для поиска нужны разрешения «Устройства поблизости». На Android 8–11 — разрешение геолокации и включённая служба геолокации.")
        ActionGroup {Button(onClick=onPermissions,enabled=canConnect){Text("Разрешить и найти")};OutlinedButton(onClick=onEnable,enabled=canConnect){Text("Включить BT")}}
        devices.forEach { DeviceCard(it,canConnect,m,true) }
        Heading("Classic SPP", "Отдельный транспорт для сопряжённых устройств. Наличие сервиса проверяется через SDP.")
        ActionGroup {OutlinedButton(onClick=onSettings){Text("Настройки BT")};TextButton(onClick={m.refreshBonded()},enabled=canConnect){Text("Обновить")}}
        s.bonded.forEach{DeviceCard(it,canConnect,m,false)}
        Heading("Без автомобиля", "Симулятор не использует Bluetooth и не передаёт команды в ECU.")
        Hint("Записи вашего Rexton: проверка запускается автоматически. Результат и журнал появятся на обычных экранах. Для повтора снова нажмите кнопку.")
        OutlinedButton(onClick={m.replay("kwp")},enabled=canConnect){Text("Запись Rexton: K-line")}
        OutlinedButton(onClick={m.replay("standard")},enabled=canConnect){Text("Запись Rexton: отказ OBD")}
        OutlinedButton(onClick={m.replay("kwp_poll")},enabled=canConnect){Text("Запись Rexton: периодический опрос")}
        Column(Modifier.selectableGroup()) {
            ElmSimulator.Scenario.entries.forEach { item -> ChoiceOption(label=when(item){ElmSimulator.Scenario.LEGACY_KWP_MOVING->"K-line: ненулевые обороты и скорость, очистка DTC";ElmSimulator.Scenario.LEGACY_KWP_STOPPED->"K-line: двигатель выключен, чтение и очистка DTC";ElmSimulator.Scenario.LEGACY_KWP->"K-line: стандартный OBD недоступен, фирменные блоки отвечают";ElmSimulator.Scenario.VGATE_UNREACHABLE->"Как в ZIP: ELM отвечает, связи с ECU нет";ElmSimulator.Scenario.INVENTORY->"Инвентаризация: расширенные карты, raw PID и ошибки";ElmSimulator.Scenario.NORMAL->"CAN: два ECU и пример DTC";ElmSimulator.Scenario.KLINE->"K-line / KWP";ElmSimulator.Scenario.NO_DATA->"NO DATA";ElmSimulator.Scenario.TIMEOUT->"Таймаут без prompt";ElmSimulator.Scenario.STOPPED_ONCE->"STOPPED и повтор"},selected=scenario==item,enabled=canConnect,onClick={scenario=item}) }
        }
        Button(onClick={m.simulate(scenario)},enabled=canConnect){Text("Запустить симулятор")}
        Spacer(Modifier.height(32.dp))
    }
}
@Composable private fun Dashboard(s:DiagnosticState,m:DiagnosticsViewModel,onConnection:()->Unit){
    if(s.legacyProfile){KwpDashboard(s,m,onConnection);return}
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
        item{Heading("Параметры двигателя","Значения публикуются только после ответа поддерживающего ECU.");ActionGroup {Button(onClick={m.probe()},enabled=s.connected&&!s.busy&&!s.legacyProfile){Text("Тест ECU")};OutlinedButton(onClick={m.togglePolling()},enabled=s.connected&&!s.busy&&!s.legacyProfile&&s.support.isNotEmpty()){Text(if(s.polling)"Пауза"else"Начать опрос")}}}
        if(!s.connected)item{TextButton(onClick=onConnection){Text("Открыть соединение")}}
        if(s.readings.isEmpty())item{Hint(if(s.legacyProfile)"K-line-блоки показаны на экране «Соединение». Стандартные приборы для этого профиля отключены."else"Показаний пока нет. Выполните стандартный тест ECU.")}
        items(s.readings,key={"${it.ecu}-${it.pid}"}){r->
            Card(Modifier.fillMaxWidth()){Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){Text(r.title,style=MaterialTheme.typography.titleSmall);ValueAndUnit(if(r.status.startsWith("Устарело"))null else r.value,r.unit);Text("${r.status} · ECU ${r.ecu ?: "не установлен"}",style=MaterialTheme.typography.bodySmall);Text("Время статуса: ${displayTime(r.updated)}",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}}
        }
        item{Hint("Давление во впуске абсолютное. Показания АКПП и температура ATF в этот MVP не включены. Для опроса при выключенном экране включите фоновую запись на «Сессиях».")}
    }
}
private fun kwpValueStatus(status:String):String = when(status) {
    "CANDIDATE_VALUE"->"Предварительно"
    "UNRECOGNIZED_LAYOUT"->"Другая разметка блока: числовые данные скрыты"
    "UNVERIFIED_RAW_FF"->"Raw FF: валидность поля не установлена"
    "AWAITING_DATA"->"Ожидание полного ответа"
    "STALE_OR_INTERRUPTED"->"Актуального показания нет: опрос прерван"
    "NO_DATA"->"ECU не вернул данные"
    "VEHICLE_UNREACHABLE"->"ELM не смог связаться с ECU"
    "NEGATIVE_RESPONSE"->"Отрицательный ответ ECU"
    else->"Показание не установлено: $status"
}
@Composable private fun KwpDashboard(s:DiagnosticState,m:DiagnosticsViewModel,onConnection:()->Unit) {
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        item {
            Heading("K-line · двигатель","Восемь предварительных показателей B0/B1. Модель ECU неизвестна.")
            Surface(color=MaterialTheme.colorScheme.secondaryContainer) {
                Text("Предварительные формулы. Сверьте показания с приборами на машине; совпадение двух статических источников не является калибровкой.",Modifier.fillMaxWidth().padding(12.dp),fontSize=13.sp)
            }
            ActionGroup {
                Button(onClick={m.togglePolling()},enabled=s.connected&&!s.busy){Text(if(s.polling)"Пауза после ответа"else"Начать опрос")}
                OutlinedButton(onClick={m.legacyProbe()},enabled=s.connected&&!s.busy&&!s.polling){Text("Снимок B0/B1")}
            }
            if(s.dataSource!="recording") {
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    KwpPollingMode.entries.forEach { mode ->
                        FilterChip(selected=s.kwpPollingMode==mode,onClick={m.setKwpPollingMode(mode)},enabled=!s.busy&&!s.polling,
                            label={Text(when(mode){KwpPollingMode.FAST->"Быстро";KwpPollingMode.COMPATIBLE->"Совместимый";KwpPollingMode.SLOW->"Пауза 1 с"})})
                    }
                }
                Hint(when(s.kwpPollingMode){KwpPollingMode.FAST->"Без дополнительной паузы; ELM возвращает один полный ответ. При ошибке попробуйте совместимый режим.";KwpPollingMode.COMPATIBLE->"Без дополнительной паузы, с обычным ожиданием ответов адаптером.";KwpPollingMode.SLOW->"Дополнительная пауза 1 с между полными циклами, как в 0.4.0."})
                s.kwpCycleMs?.let { ms -> Text((if(s.polling)"Последний полный цикл"else"Последний цикл до паузы")+String.format(Locale.US,": %.2f с · %.2f Гц",ms/1000.0,1000.0/ms),fontSize=12.sp,color=MaterialTheme.colorScheme.tertiary) }
            }
            Hint(if(s.dataSource=="recording")"Данные сохранённой поездки. Время на карточках — время воспроизведения."else if(s.polling)"Идёт опрос B0/B1; сырые ответы записываются в сессию."else"Показан последний снимок с временем чтения. Запуск опроса заново выполняет K-line-инициализацию.")
        }
        if(!s.connected)item{TextButton(onClick=onConnection){Text("Открыть соединение")}}
        if(s.kwpReadings.isEmpty())item{Hint("Нажмите «Снимок B0/B1» или «Начать опрос» после подключения ELM.")}
        items(s.kwpReadings,key={it.metric.id}) { reading ->
            Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(18.dp)) {
                Text(reading.metric.title,style=MaterialTheme.typography.titleSmall)
                ValueAndUnit(reading.value,reading.metric.unit)
                Text(kwpValueStatus(reading.status),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.tertiary)
                Text((if(reading.rawHex!=null)"Ответ: "else"Время статуса: ")+displayTime(reading.updated),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                TechnicalDetails("metric-${reading.metric.id}","Байт и формула") {
                    Text("${reading.metric.request.wire} · ECU ${reading.ecu ?: "не установлен"} · ${reading.metric.formula}"+(reading.rawByte?.let{" · raw %02X".format(it)} ?: ""),style=MaterialTheme.typography.bodySmall,fontFamily=FontFamily.Monospace)
                    Text(reading.updated,style=MaterialTheme.typography.bodySmall)
                }
            } }
        }
        item { Hint("Источники формул, raw-байт и смещение сохраняются в CSV/JSON. Давление наддува, педаль, EGR и передача не расшифрованы. Расчётный момент не является измерением на валу. Полные B0/B1 доступны на экране «Соединение».") }
    }
}
@Composable private fun DtcScreen(s:DiagnosticState,m:DiagnosticsViewModel,onConnection:()->Unit){
    var confirmClear by remember(s.connected,s.transport,s.recording,s.kwpDtcRead?.reply?.commandId){mutableStateOf(false)}
    if(confirmClear && s.connected && s.legacyProfile && !s.busy && s.kwpDtcRead?.valid==true) {
        AlertDialog(onDismissRequest={confirmClear=false},title={Text("Стереть DTC двигателя?")},text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("Будут удалены диагностические данные двигателя. Список до операции и результат проверки сохранятся в сессии. Стоп-кадры не сохраняются. Причину неисправности стирание не устраняет.")
                Text("Перед отправкой сохраним список DTC. Команда отправляется один раз; результат проверим повторным чтением. ECU может отклонить запрос.",style=MaterialTheme.typography.bodySmall)
            }
        },confirmButton={TextButton(colors=ButtonDefaults.textButtonColors(contentColor=MaterialTheme.colorScheme.error),onClick={confirmClear=false;m.clearKwpDtc(confirmed=true)}){Text("Стереть")}},dismissButton={TextButton(onClick={confirmClear=false}){Text("Отмена")}})
    }
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item {
            Heading("Коды неисправностей",if(s.legacyProfile)"Список ошибок ECU двигателя по K-line."else"Стандартные режимы чтения 03 / 07 / 0A.")
            ActionGroup {
                Button(onClick={m.scanDtc()},enabled=s.connected&&!s.busy&&s.dataSource!="recording"){Text("Прочитать DTC")}
                if(s.legacyProfile)OutlinedButton(onClick={confirmClear=true},colors=ButtonDefaults.outlinedButtonColors(contentColor=MaterialTheme.colorScheme.error),enabled=s.connected&&!s.busy&&s.dataSource!="recording"&&s.kwpDtcRead?.valid==true&&s.dtcs.isNotEmpty()){Text("Стереть DTC двигателя…")}
            }
            if(!s.connected)TextButton(onClick=onConnection){Text("Открыть соединение")}
            else if(!s.legacyProfile)TextButton(onClick={m.legacyProbe()},enabled=!s.busy&&s.dataSource!="recording"){Text("Проверить K-line двигателя")}
            if(s.legacyProfile)Hint("Стирание — по отдельному подтверждению. Обороты и скорость не блокируют отправку; результат зависит от ответа ECU.")
            s.dtcClearStatus?.let{Text(it,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.tertiary)}
        }
        items(s.dtcStatus.entries.toList(),key={it.key}){(category,status)->
            val parts=category.split(" / ",limit=2)
            Text("${dtcCategoryText(parts[0])} · ECU ${parts.getOrElse(1){"не установлен"}.removePrefix("ECU ")}: $status",style=MaterialTheme.typography.bodySmall)
        }
        if(s.dtcs.isEmpty())item{Hint(if(s.dtcStatus.isEmpty())"DTC ещё не прочитаны. Подключитесь к адаптеру и запустите чтение."else if(s.legacyProfile)dtcEmptyText(s.kwpDtcRead?.valid==true)else"Кодов для показа нет. Результат каждого запроса указан выше; NO DATA и ошибка связи не подтверждают отсутствие неисправностей.")}
        items(s.dtcs,key={"${it.category}-${it.ecu}-${it.code}"}){dtc->
            val definition=m.description(dtc.code,dtc.ecu)
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text(dtc.code,style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold,fontFamily=FontFamily.Monospace,color=MaterialTheme.colorScheme.tertiary)
                    Text("${dtcCategoryText(dtc.category)} · ECU ${dtc.ecu ?: "не установлен"}",style=MaterialTheme.typography.bodySmall)
                    Text(definition?.description ?: if(s.manualVariant=="UNKNOWN" || s.manualEcu==null)"Для описания выберите применимое руководство и ECU ниже."else"Описание для выбранного руководства пока не добавлено.",style=MaterialTheme.typography.bodyLarge)
                    dtc.statusByte?.let{Text("Статус кода от ECU пока не расшифрован.",style=MaterialTheme.typography.bodySmall)}
                    TechnicalDetails("dtc-${dtc.ecu}-${dtc.code}","Источник и статус") {
                        dtc.statusByte?.let{Text("OEM-статус: 0x%02X".format(it),style=MaterialTheme.typography.bodySmall,fontFamily=FontFamily.Monospace)}
                        definition?.let{Text("${it.manual} · ${it.edition}\nСтраница ${it.page}\n${it.sourceUrl}",style=MaterialTheme.typography.bodySmall)}
                    }
                }
            }
        }
        item {
            TechnicalDetails("manual-setup","Описания из мануала") {
                Text("Выбор относится только к описаниям DTC. Модель ECU автомобиля пока не подтверждена.",style=MaterialTheme.typography.bodyMedium)
                Column(Modifier.selectableGroup()) {
                    listOf("UNKNOWN" to "Не установлен — только коды","D27DT_EU4" to "D27DT · Euro 4","D27DTP_EU4" to "D27DTP · Euro 4").forEach{(id,title)->ChoiceOption(title,s.manualVariant==id){m.setManualVariant(id)}}
                }
                Text("ECU двигателя для описаний",style=MaterialTheme.typography.titleSmall)
                val ecus=(s.support.mapNotNull{it.ecu}+s.dtcs.mapNotNull{it.ecu}+(if(s.legacyProfile)s.kwpBlocks.filter{it.status=="RAW_RECEIVED"}.flatMap{b->b.messages.mapNotNull{it.ecu}}else emptyList())+listOfNotNull(s.kwpDtcRead?.takeIf{it.valid}?.let{"10"})).distinct()
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected=s.manualEcu==null,onClick={m.setManualEcu(null)},label={Text("Не выбран")})
                    ecus.forEach{ecu->FilterChip(selected=s.manualEcu==ecu,onClick={m.setManualEcu(ecu)},label={Text(ecu)})}
                }
            }
            Hint("Описание кода не устанавливает причину неисправности. Расшифровки — только из заводского мануала.")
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
@Composable private fun SessionScreen(s:DiagnosticState,m:DiagnosticsViewModel,onBackground:()->Unit,onBlack:()->Unit,onExport:(String,Boolean)->Unit){
    val recordingLocked=s.busy || s.inventoryRunning || s.legacyRunning || (s.legacyProfile&&s.polling)
    val exportAllowed=!s.busy && !s.inventoryRunning && !s.legacyRunning
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item {
            Heading("Диагностические сессии","Запись начинается при подключении. Файлы хранятся на устройстве; экспорт — через системный выбор файла.")
            Text(if(s.recording!=null)"Идёт запись"else"Запись остановлена",style=MaterialTheme.typography.titleSmall,color=if(s.recording!=null)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary)
            ActionGroup {
                OutlinedButton(onClick={m.toggleRecording()},enabled=(s.recording!=null||s.connected)&&!recordingLocked){Text(if(s.recording!=null)"Завершить запись"else"Начать запись")}
                TextButton(onClick={m.refreshSessions()}){Text("Обновить")}
            }
            if(recordingLocked)Hint("Во время операции запись обязательна. Дождитесь ответа или поставьте опрос на паузу.")
            if(!exportAllowed)Hint("Экспорт станет доступен после завершения операции.")
            if(s.sessions.isEmpty())Hint("Сохранённых сессий пока нет. Подключитесь к адаптеру или запустите симулятор.")
            HorizontalDivider(Modifier.padding(top=16.dp,bottom=8.dp))
            Text("Фон и экран",style=MaterialTheme.typography.titleMedium)
            Text(when {s.backgroundActive->"Фоновая служба работает. Управление — в уведомлении.";s.backgroundRequested->"Запускается фоновая служба…";else->"Без фоновой службы опрос при сворачивании приостанавливается"},style=MaterialTheme.typography.bodyMedium)
            ActionGroup {
                OutlinedButton(onClick=onBackground,enabled=s.backgroundRequested || (s.connected&&s.recording!=null&&s.dataSource!="recording")){Text(if(s.backgroundRequested)"Выключить фон"else"Включить фоновую запись")}
                Button(onClick=onBlack,enabled=s.connected&&s.recording!=null){Text("Чёрный экран")}
            }
            s.backgroundError?.let{Text(it,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.error)}
            Hint("Чёрный экран остаётся включённым без автоблокировки. Выход — двойным касанием или кнопкой «Назад». Кнопка питания работает как обычно.")

        }
        items(s.sessions,key={it.id}) {session->
            OutlinedCard(Modifier.fillMaxWidth()) {Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                Text(session.id,style=MaterialTheme.typography.bodySmall,fontFamily=FontFamily.Monospace)
                Text("${session.bytes/1024} КБ"+(if(s.recording==session.id)" · текущая запись"else""),style=MaterialTheme.typography.bodySmall)
                ActionGroup { Button(onClick={onExport(session.id,true)},enabled=exportAllowed){Text("JSON")};OutlinedButton(onClick={onExport(session.id,false)},enabled=exportAllowed){Text("CSV")} }
            }}
        }
    }
}
