package dev.rexton.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily

private data class ScanDocActuator(
    val title: String,
    val id: String,
    val additionalOnStep: Boolean = false
)

private val scanDocActuators = listOf(
    ScanDocActuator("Клапан EGR", "10", additionalOnStep = true),
    ScanDocActuator("Свечи накала", "11"),
    ScanDocActuator("Впускной клапан", "12"),
    ScanDocActuator("Клапан VGT", "13"),
    ScanDocActuator("Вентилятор охлаждения · низкая скорость", "14"),
    ScanDocActuator("Вентилятор охлаждения · высокая скорость", "15"),
    ScanDocActuator("Главное реле питания", "16"),
    ScanDocActuator("Индикатор Check Engine", "17", additionalOnStep = true),
    ScanDocActuator("Индикатор свечей накала", "18"),
    ScanDocActuator("Индикатор иммобилайзера", "19"),
    ScanDocActuator("Реле кондиционера", "1A", additionalOnStep = true),
    ScanDocActuator("Реле PTC № 2", "1B"),
    ScanDocActuator("Реле PTC № 1", "1C"),
    ScanDocActuator("Индикатор воды в топливном фильтре", "1D")
)

@Composable
internal fun ScanDocProcedureReference() {
    val body = MaterialTheme.typography.bodySmall
    val label = MaterialTheme.typography.labelLarge
    Text("Справочник ScanDoc SSSD010 · июль и октябрь 2026", style = label)
    Text("Последовательности извлечены из ScanDoc. Обмен с ЭБУ автомобиля не подтверждён, запуск недоступен.", style = body)
    Text("Вход в каждый из 14 тестов начинается чтением 21 30. ScanDoc использует команду «Выкл.» также при выходе.", style = body)
    scanDocActuators.forEach { actuator ->
        val on = "30 ${actuator.id} 06" + if (actuator.additionalOnStep) " → 30 ${actuator.id} 01" else ""
        Text(actuator.title, style = label)
        Text("Вкл. $on  ·  Выкл. 30 ${actuator.id} 05", style = body, fontFamily = FontFamily.Monospace)
    }
    Text("Форсунки", style = label)
    Text("Вкл. 30 <ID> 06 · Выкл. 30 <ID> 05. При выходе ScanDoc посылает «Выкл.» для всех пяти ID.", style = body)
    Text("ID в порядке строк меню. В июле 1E, 1F, 20, 21, 22. В октябре 1E, 1F, 22, 20, 21. Привязка к цилиндрам автомобиля требует проверки.", style = body)
    Text("Проверка утечки топлива", style = label)
    Text("Старт 31 10 · Чтение результата 33 10. Команда остановки и шкала результата остаются неизвестными.", style = body)
}
