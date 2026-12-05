package dev.rexton.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.rexton.core.PassiveScenario

data class PassiveUiState(
    val scenario: PassiveScenario,
    val active: Boolean,
    val count: Int = 0,
    val lastStatus: String? = null,
    val lastRequest: String? = null
)

@Composable
internal fun PassiveDiagnosticsControls(state: DiagnosticState, actions: DiagnosticsActions) {
    var showPicker by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf(PassiveScenario.COLD_START) }
    val run = state.passiveDiagnostics
    val enabled = state.connected && state.polling && state.recording != null && !state.busy &&
        state.dataSource != "recording"

    TechnicalDetails("passive-diagnostics", "Пассивные проверки") {
        Text("Используют текущий опрос K-line. Сырые отсчёты и оценки сохраняются в журнале.",
            style = MaterialTheme.typography.bodySmall)
        if (run != null) {
            Text(run.scenario.title, style = MaterialTheme.typography.titleSmall)
            Text("Отсчётов: ${run.count}", style = MaterialTheme.typography.bodySmall)
            run.lastStatus?.let { status ->
                val label = when (status) {
                    "RAW_RECEIVED" -> "Получен кадр"
                    "LIST_RECEIVED" -> "Получен список DTC"
                    "UNRECOGNIZED_LAYOUT" -> "Неизвестный формат ответа"
                    "UNVERIFIED_RESPONSE" -> "Ответ не подтверждён"
                    "NEGATIVE_RESPONSE" -> "ЭБУ отклонил запрос"
                    "PENDING_WITHOUT_FINAL" -> "Окончательного ответа пока нет"
                    "NO_DATA" -> "Адаптер вернул NO DATA"
                    "TIMEOUT" -> "Таймаут адаптера"
                    "USER_STOP" -> "Наблюдение завершено"
                    "CONNECTION_LOST" -> "Связь потеряна"
                    "DISCONNECTED" -> "Адаптер отключён"
                    "PROFILE_CHANGED" -> "Профиль сменился"
                    "SESSION_REPLACED" -> "Начат новый сеанс"
                    "RECORDING_ENDED" -> "Запись завершена"
                    else -> status
                }
                val detail = if (run.active) listOfNotNull(run.lastRequest, label).joinToString(" · ") else label
                Text(detail, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (run?.active == true) {
            TextButton(onClick = actions::stopPassiveDiagnostics) { Text("Завершить наблюдение") }
        } else {
            OutlinedButton(onClick = { showPicker = true }, enabled = enabled) { Text("Выбрать сценарий") }
        }
    }

    if (showPicker && enabled) AlertDialog(
        onDismissRequest = { showPicker = false },
        title = { Text("Пассивное наблюдение") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PassiveScenario.entries.forEach { scenario ->
                    ChoiceOption(scenario.title, selected == scenario) { selected = scenario }
                    if (scenario == selected) Text(scenario.description, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { showPicker = false; actions.startPassiveDiagnostics(selected) }) { Text("Наблюдать") }
        },
        dismissButton = { TextButton(onClick = { showPicker = false }) { Text("Отмена") } }
    )
}
