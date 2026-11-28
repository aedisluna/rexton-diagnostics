package dev.rexton.app

import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.res.painterResource
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay

@Composable internal fun BlackRecordingScreen(state:DiagnosticState,onExit: ()->Unit) {
    val activity=LocalActivity.current ?: return
    val exit by rememberUpdatedState(onExit)
    var hint by remember { mutableStateOf(true) }
    var markerStep by remember { mutableIntStateOf(0) }
    val markerOffset=listOf(0 to 0,8 to -8,-8 to 8,8 to 8,-8 to -8)[markerStep]
    val markerColor=Color(0xFF555555)
    val status=when {
        state.dataSource=="recording" -> "Просмотр записи"
        state.polling -> "Опрос идёт"
        state.busy || state.legacyRunning || state.inventoryRunning -> "Обмен с ECU"
        else -> "Опрос на паузе"
    }
    LaunchedEffect(Unit){delay(3000);hint=false}
    LaunchedEffect(Unit){while(true){delay(60_000);markerStep=(markerStep+1)%5}}
    BackHandler { exit() }
    DisposableEffect(activity) {
        val window=activity.window
        val brightness=window.attributes.screenBrightness
        val wasKeptOn=window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON!=0
        val controller=WindowCompat.getInsetsController(window,window.decorView)
        val oldBehavior=controller.systemBarsBehavior
        val lightStatus=controller.isAppearanceLightStatusBars
        val lightNavigation=controller.isAppearanceLightNavigationBars
        val contrast=if(Build.VERSION.SDK_INT>=29)window.isNavigationBarContrastEnforced else true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes=window.attributes.apply{screenBrightness=0f}
        if(Build.VERSION.SDK_INT>=29)window.isNavigationBarContrastEnforced=false
        controller.isAppearanceLightStatusBars=false;controller.isAppearanceLightNavigationBars=false
        controller.systemBarsBehavior=WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            window.attributes=window.attributes.apply{screenBrightness=brightness}
            if(!wasKeptOn)window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if(Build.VERSION.SDK_INT>=29)window.isNavigationBarContrastEnforced=contrast
            controller.systemBarsBehavior=oldBehavior
            controller.isAppearanceLightStatusBars=lightStatus;controller.isAppearanceLightNavigationBars=lightNavigation
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)
        .pointerInput(Unit){detectTapGestures(onDoubleTap={exit()})}
        .semantics(mergeDescendants=true) { contentDescription="Чёрный экран Rexton Diagnostics. $status";onClick(label="Вернуться к диагностике"){exit();true} },
        contentAlignment=Alignment.Center) {
        Column(Modifier.offset(markerOffset.first.dp,markerOffset.second.dp).padding(24.dp).clearAndSetSemantics{},
            horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Icon(painterResource(R.drawable.ic_lock),contentDescription=null,tint=markerColor,modifier=Modifier.size(32.dp))
            Text(status,color=markerColor,style=MaterialTheme.typography.bodySmall,textAlign=TextAlign.Center)
        }
        if(hint)Text("Двойное касание или «Назад» — выйти",Modifier.align(Alignment.BottomCenter).padding(horizontal=24.dp,vertical=48.dp),
            color=Color(0xFFAAAAAA),style=MaterialTheme.typography.bodySmall,textAlign=TextAlign.Center)
    }
}
