package dev.rexton.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private data class MainDestination(val page:Int,val label:String,val icon:Int)
private val destinations=listOf(
    MainDestination(1,"Панель",R.drawable.ic_dashboard),
    MainDestination(2,"Ошибки",R.drawable.ic_errors),
    MainDestination(7,"Топливо",R.drawable.ic_fuel),
    MainDestination(5,"Сессии",R.drawable.ic_sessions),
    MainDestination(0,"Связь",R.drawable.ic_connection)
)

@Composable internal fun MainNavigation(page:Int,rail:Boolean,onSelect:(Int)->Unit) {
    val selected=page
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
@Composable internal fun AppHeader(s:DiagnosticState,page:Int,returnPage:Int,onSelect:(Int)->Unit,onBlack:()->Unit) {
    var menu by remember{mutableStateOf(false)}
    var about by remember{mutableStateOf(false)}
    val title = when (page) {
        0 -> "Подключение"
        1 -> "Показания двигателя"
        2 -> "Ошибки двигателя"
        3 -> "Совместимость OBD"
        4 -> "Журнал обмена"
        5 -> "Сессии"
        6 -> "Автомобиль и ЭБУ"
        7 -> "Топливо"
        8 -> "Моторное масло"
        else -> "Rexton Diagnostics"
    }
    TopAppBar(title = {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    },
        navigationIcon={if(page in listOf(3,4,6,8))IconButton(onClick={onSelect(returnPage)}){Icon(painterResource(R.drawable.ic_back),"Назад")}},
        actions={
            if (s.connected && s.recording != null) IconButton(onClick=onBlack){Icon(painterResource(R.drawable.ic_black_screen),"Чёрный экран")}
            Box {
                IconButton(onClick={menu=true}){Icon(painterResource(R.drawable.ic_more),"Ещё")}
                DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
                    if (page != 8) DropdownMenuItem(text={Text("Моторное масло")},onClick={menu=false;onSelect(8)})
                    DropdownMenuItem(text={Text("Автомобиль и ЭБУ")},onClick={menu=false;onSelect(6)})
                    DropdownMenuItem(text={Text("Журнал обмена")},onClick={menu=false;onSelect(4)})
                    DropdownMenuItem(text={Text("О приложении")},onClick={menu=false;about=true})
                }
            }
        })
    if(about)AlertDialog(onDismissRequest={about=false},title={Text("Rexton Diagnostics")},text={Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text("Версия ${BuildConfig.VERSION_NAME}")
        Text("Rexton 2008 с двигателем D27DT и АКПП")
        Text("Показания предварительные. Модель ЭБУ и точность расчётов пока не подтверждены.")
        Text("Чёрный экран: двойное касание или «Назад» для выхода. Кнопка питания работает как обычно.")
    }},confirmButton={TextButton(onClick={about=false}){Text("Закрыть")}})
}
