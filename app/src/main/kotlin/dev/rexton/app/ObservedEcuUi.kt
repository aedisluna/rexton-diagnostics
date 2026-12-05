package dev.rexton.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily
import dev.rexton.core.KwpObservedSnapshot

@Composable
internal fun ObservedEcuDetails(snapshot: KwpObservedSnapshot) {
    TechnicalDetails("observed-ecu-records", "Полученные поля ECU") {
        Text(if (snapshot.profileMatched) "Строки 21 40 совпали с образцом D27DT" else "Сырые данные · профиль требует сверки",
            style = MaterialTheme.typography.bodySmall)
        for (sample in snapshot.samples.values.sortedBy { it.identifier }) {
            val layout = snapshot.layout(sample)
            val text = when {
                layout == null -> listOf(sample.rawHex.chunked(2).joinToString(" "))
                layout.injectorSlots.isNotEmpty() -> listOf("Заголовок ${layout.prefixHex}") +
                    layout.injectorSlots.mapIndexed { i, code -> "Позиция ${i + 1}: $code" }
                else -> (listOf(layout.prefixHex) + layout.ascii + layout.tailHex).filter(String::isNotEmpty)
            }
            Text(sample.command + if (layout?.injectorSlots?.isNotEmpty() == true) " · кандидаты C2I" else "",
                style = MaterialTheme.typography.titleSmall)
            Text(text.joinToString("\n"),
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }
        if (snapshot.configurationPrefixMatches == true) {
            Text("Первые 6 байт 21 30 совпали с 21 A8", style = MaterialTheme.typography.bodySmall)
        }
    }
}
