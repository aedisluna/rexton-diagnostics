package dev.rexton.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private val NightColors=darkColorScheme(
    primary=Color(0xFF84E4B7),onPrimary=Color(0xFF003824),primaryContainer=Color(0xFF005238),onPrimaryContainer=Color(0xFFA4F0CF),
    secondary=Color(0xFFB8CCC1),onSecondary=Color(0xFF23352B),secondaryContainer=Color(0xFF384B41),onSecondaryContainer=Color(0xFFD4E8DA),
    tertiary=Color(0xFFFFCB78),onTertiary=Color(0xFF452B00),tertiaryContainer=Color(0xFF5F4100),onTertiaryContainer=Color(0xFFFFDEAA),
    background=Color(0xFF0D171D),onBackground=Color(0xFFE4ECEF),surface=Color(0xFF15232C),onSurface=Color(0xFFE4ECEF),
    surfaceVariant=Color(0xFF22333D),onSurfaceVariant=Color(0xFFBEC9CF),outline=Color(0xFF88949B),
    surfaceContainerLowest=Color(0xFF081217),surfaceContainerLow=Color(0xFF111D25),surfaceContainer=Color(0xFF192831),surfaceContainerHigh=Color(0xFF21313B),surfaceContainerHighest=Color(0xFF2B3D47))
private val DayColors=lightColorScheme(
    primary=Color(0xFF006A46),onPrimary=Color.White,primaryContainer=Color(0xFF88F8C1),onPrimaryContainer=Color(0xFF002113),
    secondary=Color(0xFF506257),onSecondary=Color.White,secondaryContainer=Color(0xFFD4E8DA),onSecondaryContainer=Color(0xFF0D2016),
    tertiary=Color(0xFF825500),onTertiary=Color.White,tertiaryContainer=Color(0xFFFFDEAA),onTertiaryContainer=Color(0xFF291800),
    background=Color(0xFFF7FBF7),onBackground=Color(0xFF17211D),surface=Color(0xFFF7FBF7),onSurface=Color(0xFF17211D),
    surfaceVariant=Color(0xFFDDE5DE),onSurfaceVariant=Color(0xFF404943),outline=Color(0xFF707971),
    surfaceContainerLowest=Color.White,surfaceContainerLow=Color(0xFFF0F5F0),surfaceContainer=Color(0xFFEAEFE9),surfaceContainerHigh=Color(0xFFE4E9E3),surfaceContainerHighest=Color(0xFFDEE4DD))
@Composable internal fun windowHeightDp(): Dp {
    val density=LocalDensity.current
    val height=LocalWindowInfo.current.containerSize.height
    return with(density){height.toDp()}
}
@Composable internal fun DiagnosticTheme(content: @Composable ()->Unit) {
    MaterialTheme(colorScheme=if(isSystemInDarkTheme())NightColors else DayColors,content=content)
}
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ActionGroup(content: @Composable FlowRowScope.()->Unit) {
    FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp),content=content)
}
@Composable
internal fun DetailScreen(
    title: String, onClose: () -> Unit, actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit
) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(painterResource(R.drawable.ic_back), "Назад") }
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    actions()
                }
                content()
            }
        }
    }
}

@Composable
internal fun ActionRow(title: String, onClick: () -> Unit, enabled: Boolean = true, detail: String? = null) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall,
                color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        if (enabled) Icon(painterResource(R.drawable.ic_back), null, Modifier.rotate(180f),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ConnectButton(onConnection: () -> Unit) {
    Button(onClick = onConnection) { Text("Перейти к подключению") }
}

@Composable internal fun ChoiceOption(label: String, selected: Boolean, enabled: Boolean = true, onClick: ()->Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min=48.dp).selectable(selected=selected,enabled=enabled,role=Role.RadioButton,onClick=onClick).padding(vertical=4.dp),verticalAlignment=Alignment.CenterVertically) {
        RadioButton(selected=selected,onClick=null,enabled=enabled)
        Spacer(Modifier.width(12.dp))
        Text(label,Modifier.weight(1f).padding(vertical=8.dp),style=MaterialTheme.typography.bodyLarge,color=if(enabled)MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha=.38f))
    }
}
@Composable internal fun ToggleSetting(label:String,checked:Boolean,onChange:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min=48.dp).toggleable(value=checked,role=Role.Switch,onValueChange=onChange).padding(vertical=4.dp),verticalAlignment=Alignment.CenterVertically) {
        Text(label,Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.width(8.dp))
        Switch(checked=checked,onCheckedChange=null)
    }
}
@Composable internal fun TechnicalDetails(id: String, title: String = "Технические данные", content: @Composable ()->Unit) {
    var expanded by rememberSaveable(id){mutableStateOf(false)}
    Column {
        TechnicalDetailsHeader(title, expanded, { expanded = !expanded }, Modifier.fillMaxWidth())
        if(expanded)SelectionContainer{Column(Modifier.fillMaxWidth().padding(bottom=8.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){content()}}
    }
}

@Composable internal fun TechnicalDetailsHeader(
    title: String, expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier
) {
    TextButton(
        onClick = onToggle,
        modifier = modifier.heightIn(min = 48.dp).semantics {
            stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто"
        },
        contentPadding = PaddingValues(vertical = 8.dp)
    ) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        Icon(painterResource(R.drawable.ic_expand), null, Modifier.rotate(if (expanded) 180f else 0f))
    }
}

@Composable internal fun DiagnosticTile(
    title: String, onDetails: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit
) {
    Card(
        onClick = onDetails,
        modifier = modifier.heightIn(min = 88.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, Modifier.heightIn(min = 20.dp), style = MaterialTheme.typography.labelLarge)
            content()
        }
    }
}

@Composable internal fun StatusPanel(status: String, error: String?, busy: Boolean) {
    var expanded by remember(status,error){mutableStateOf(false)}
    val message=error?.let(::diagnosticErrorText) ?: status
    val windowHeight=windowHeightDp()
    val compact=windowHeight<480.dp || LocalDensity.current.fontScale>1.2f
    var overflows by remember(message){mutableStateOf(false)}
    val panelHeight=(windowHeight*.3f).coerceAtLeast(96.dp)
    Surface(color=if(error==null)MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.errorContainer,contentColor=if(error==null)MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onErrorContainer) {
        Column(Modifier.fillMaxWidth().heightIn(max=panelHeight).verticalScroll(rememberScrollState()).padding(horizontal=16.dp,vertical=10.dp)) {
            Text(message,style=MaterialTheme.typography.bodyMedium,maxLines=if(expanded)Int.MAX_VALUE else if(compact)2 else 3,overflow=TextOverflow.Ellipsis,onTextLayout={if(!expanded)overflows=it.hasVisualOverflow},modifier=Modifier.then(if(error!=null)Modifier.semantics{liveRegion=LiveRegionMode.Polite}else Modifier))
            if(overflows || expanded)TextButton(onClick={expanded=!expanded},contentPadding=PaddingValues(0.dp)){Text(if(expanded)"Свернуть сообщение"else"Развернуть сообщение")}
            if(error!=null && error!=message)TechnicalDetails("error-$error","Техническая причина"){Text(error,style=MaterialTheme.typography.bodySmall,fontFamily=FontFamily.Monospace)}
            if(busy)LinearProgressIndicator(Modifier.fillMaxWidth().padding(top=8.dp))
        }
    }
}
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ValueAndUnit(value: Double?, unit: String) {
    val color = if (value?.isFinite() == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalArrangement=Arrangement.spacedBy(0.dp),itemVerticalAlignment=Alignment.Bottom) {
        Text(displayValue(value),style=MaterialTheme.typography.headlineMedium,color=color,fontWeight=FontWeight.Medium)
        Text(unit,Modifier.padding(bottom=4.dp),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
