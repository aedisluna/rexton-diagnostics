package dev.rexton.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.rexton.core.VehicleProfile

@Composable internal fun VehicleProfileScreen(s:DiagnosticState,m:DiagnosticsViewModel) {
    val p=s.vehicleProfile
    var model by rememberSaveable{mutableStateOf(p.ecuModel)}
    var part by rememberSaveable{mutableStateOf(p.partNumber)}
    var hw by rememberSaveable{mutableStateOf(p.hardware)}
    var sw by rememberSaveable{mutableStateOf(p.software)}
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text("Rexton 2008 с АКПП",style=MaterialTheme.typography.titleMedium)
        Text("По данным владельца, двигатель D27DT. Экологический класс не подтверждён.",style=MaterialTheme.typography.bodyMedium)
        val matched = s.observedEcu?.let { it.connectionEpoch == s.connectionId && it.profileMatched } == true
        Text(when {
            s.connected && s.legacyProfile && matched -> "Совпала сигнатура ЭБУ D27DT в текущем соединении"
            p.hasEcuDetails -> "Сведения ЭБУ внесены вручную"
            else -> "Модель ЭБУ ещё не установлена"
        }, style = MaterialTheme.typography.titleSmall)
        s.observedEcu?.takeIf { s.connected && it.connectionEpoch == s.connectionId }?.let { ObservedEcuDetails(it) }
        HorizontalDivider()
        Text("Справочник ошибок двигателя", style = MaterialTheme.typography.titleMedium)
        Text("Если код есть в обеих редакциях, сначала показываем выбранную.", style = MaterialTheme.typography.bodySmall)
        ChoiceOption("Rexton 2.7 XDi (2004)", s.manualVariant == "UNKNOWN") { m.setManualVariant("UNKNOWN") }
        ChoiceOption("D27DT Euro 4 (2006)", s.manualVariant == "D27DT_EU4") { m.setManualVariant("D27DT_EU4") }
        val ecus = (s.support.mapNotNull { it.ecu } + s.dtcs.mapNotNull { it.ecu }).distinct()
        if (!s.legacyProfile && ecus.isNotEmpty()) {
            Text("Адрес двигателя OBD на время соединения")
            ActionGroup {
                FilterChip(s.manualEcu == null, { m.setManualEcu(null) }, { Text("Не выбран") })
                ecus.forEach { ecu -> FilterChip(s.manualEcu == ecu, { m.setManualEcu(ecu) }, { Text(ecu) }) }
            }
        } else if (s.legacyProfile) Text("Для K-line используется адрес 10.", style = MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        Text("Данные с маркировки ЭБУ сохраняются как введённые вручную. Команды и формулы останутся прежними.",style=MaterialTheme.typography.bodySmall)
        OutlinedTextField(value=model,onValueChange={model=it.take(120)},label={Text("Модель ЭБУ")},placeholder={Text("Не установлена")},singleLine=true,modifier=Modifier.fillMaxWidth())
        OutlinedTextField(value=part,onValueChange={part=it.take(120)},label={Text("Номер детали ЭБУ")},singleLine=true,modifier=Modifier.fillMaxWidth())
        OutlinedTextField(value=hw,onValueChange={hw=it.take(120)},label={Text("Аппаратная версия (HW)")},singleLine=true,modifier=Modifier.fillMaxWidth())
        OutlinedTextField(value=sw,onValueChange={sw=it.take(120)},label={Text("Версия ПО (SW)")},singleLine=true,modifier=Modifier.fillMaxWidth())
        Button(onClick={m.saveVehicleProfile(model,part,hw,sw)},enabled=!s.profileSaving){Text(if(s.profileSaving)"Сохранение…"else"Сохранить профиль")}
        s.profileStatus?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
        s.profileError?.let{Text(it,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)}
        Text("Профиль попадёт в новые сессии. Изменения во время записи сохранятся отдельным событием.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
