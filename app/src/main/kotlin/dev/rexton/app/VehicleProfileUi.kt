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
        Text("Rexton 2008 · D27DT · АКПП",style=MaterialTheme.typography.titleMedium)
        Text("Двигатель D27DT указан владельцем. Экологическое исполнение пока не подтверждено.",style=MaterialTheme.typography.bodyMedium)
        val matched = s.observedEcu?.let { it.connectionEpoch == s.connectionId && it.profileMatched } == true
        Text(when {
            s.connected && s.legacyProfile && matched -> "Совпала сигнатура ECU D27DT в текущем соединении"
            p.hasEcuDetails -> "Сведения ECU внесены вручную"
            else -> "Модель ECU ещё не установлена"
        }, style = MaterialTheme.typography.titleSmall)
        s.observedEcu?.takeIf { s.connected && it.connectionEpoch == s.connectionId }?.let { ObservedEcuDetails(it) }
        HorizontalDivider()
        Text("Справочник ошибок двигателя", style = MaterialTheme.typography.titleMedium)
        Text("При совпадении кода первой показывается выбранная редакция. Выбор сохраняется и не меняет связь с ЭБУ.", style = MaterialTheme.typography.bodySmall)
        ChoiceOption("Rexton 2.7 XDi · 2004", s.manualVariant == "UNKNOWN") { m.setManualVariant("UNKNOWN") }
        ChoiceOption("D27DT Euro 4 · 2006", s.manualVariant == "D27DT_EU4") { m.setManualVariant("D27DT_EU4") }
        val ecus = (s.support.mapNotNull { it.ecu } + s.dtcs.mapNotNull { it.ecu }).distinct()
        if (!s.legacyProfile && ecus.isNotEmpty()) {
            Text("Адрес двигателя OBD на время соединения")
            ActionGroup {
                FilterChip(s.manualEcu == null, { m.setManualEcu(null) }, { Text("Не выбран") })
                ecus.forEach { ecu -> FilterChip(s.manualEcu == ecu, { m.setManualEcu(ecu) }, { Text(ecu) }) }
            }
        } else Text("Для K-line описания подставляются автоматически для адреса 10.", style = MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        Text("Номера с маркировки или из другой диагностики можно сохранить здесь. Они будут помечены как введённые владельцем. Выбор модели не меняет команды и формулы.",style=MaterialTheme.typography.bodySmall)
        OutlinedTextField(value=model,onValueChange={model=it.take(120)},label={Text("Модель ECU")},placeholder={Text("Не установлена")},singleLine=true,modifier=Modifier.fillMaxWidth())
        OutlinedTextField(value=part,onValueChange={part=it.take(120)},label={Text("Номер детали ECU")},singleLine=true,modifier=Modifier.fillMaxWidth())
        OutlinedTextField(value=hw,onValueChange={hw=it.take(120)},label={Text("HW · аппаратная версия")},singleLine=true,modifier=Modifier.fillMaxWidth())
        OutlinedTextField(value=sw,onValueChange={sw=it.take(120)},label={Text("SW · версия ПО")},singleLine=true,modifier=Modifier.fillMaxWidth())
        Button(onClick={m.saveVehicleProfile(model,part,hw,sw)},enabled=!s.profileSaving){Text(if(s.profileSaving)"Сохранение…"else"Сохранить в приложении")}
        s.profileStatus?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
        s.profileError?.let{Text(it,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)}
        Text("Профиль сохраняется между запусками. Новые сессии получают его снимок; изменение во время записи добавляет отдельное событие. Прежние журналы остаются без изменений.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
