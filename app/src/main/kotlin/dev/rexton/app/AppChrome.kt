package dev.rexton.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private data class MainDestination(val page:Int,val label:String,val icon:Int)
private val destinations=listOf(
    MainDestination(1,"Панель",R.drawable.ic_dashboard),
    MainDestination(2,"Ошибки",R.drawable.ic_errors),
    MainDestination(5,"Сессии",R.drawable.ic_sessions),
    MainDestination(0,"Связь",R.drawable.ic_connection)
)

@Composable internal fun MainNavigation(page:Int,rail:Boolean,onSelect:(Int)->Unit) {
    val selected=if(page in listOf(3,4,6))0 else page
    if(rail)NavigationRail(Modifier.fillMaxHeight().verticalScroll(rememberScrollState())) {
        destinations.forEach { d -> NavigationRailItem(selected=selected==d.page,onClick={onSelect(d.page)},
            icon={Icon(painterResource(d.icon),contentDescription=null)},label={Text(d.label)}) }
    } else NavigationBar {
        val labelFontSize=MaterialTheme.typography.labelMedium.fontSize
        val labelSize=remember(labelFontSize){TextAutoSize.StepBased(minFontSize=9.sp,maxFontSize=labelFontSize)}
        destinations.forEach { d -> NavigationBarItem(selected=selected==d.page,onClick={onSelect(d.page)},
            icon={Icon(painterResource(d.icon),contentDescription=null)},
            label={Text(d.label,maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis,autoSize=labelSize)}) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun AppHeader(s:DiagnosticState,page:Int,onSelect:(Int)->Unit,onBlack:()->Unit) {
    var menu by remember{mutableStateOf(false)}
    var about by remember{mutableStateOf(false)}
    TopAppBar(title={Text(when(page){3->"Стандартные PID";4->"Журнал обмена";6->"Автомобиль и ECU";else->"Rexton Diagnostics"},
        style=MaterialTheme.typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)},
        navigationIcon={if(page in listOf(3,4,6))IconButton(onClick={onSelect(0)}){Icon(painterResource(R.drawable.ic_back),"Назад к соединению")}},
        actions={
            IconButton(onClick=onBlack,enabled=s.connected&&s.recording!=null){Icon(painterResource(R.drawable.ic_black_screen),"Чёрный экран")}
            Box {
                IconButton(onClick={menu=true}){Icon(painterResource(R.drawable.ic_more),"Ещё")}
                DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
                    DropdownMenuItem(text={Text("Автомобиль и ECU")},onClick={menu=false;onSelect(6)})
                    DropdownMenuItem(text={Text("Журнал обмена")},onClick={menu=false;onSelect(4)})
                    DropdownMenuItem(text={Text("Стандартные PID")},onClick={menu=false;onSelect(3)})
                    DropdownMenuItem(text={Text("О приложении")},onClick={menu=false;about=true})
                }
            }
        })
    if(about)AlertDialog(onDismissRequest={about=false},title={Text("Rexton Diagnostics")},text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text("Версия ${BuildConfig.VERSION_NAME}")
        Text("Rexton 2008 · D27DT · АКПП")
        Text("Показания предварительные. Точная модель ECU и физическая точность формул ещё не подтверждены.")
        Text("Чёрный экран: двойное касание или «Назад» для выхода. Кнопка питания работает как обычно.")
    }},confirmButton={TextButton(onClick={about=false}){Text("Закрыть")}})
}

@Composable internal fun DataSourceNotice(s:DiagnosticState) {
    if(s.simulator)Text(if(s.dataSource=="recording")"Запись поездки · прошлые данные"else"Симулятор · не автомобиль",
        Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=4.dp),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.tertiary)
}
