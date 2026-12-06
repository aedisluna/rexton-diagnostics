package dev.rexton.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily
import dev.rexton.core.KwpObservedSnapshot
import dev.rexton.core.KwpVinStatus

@Composable
internal fun ObservedEcuDetails(snapshot: KwpObservedSnapshot) {
    TechnicalDetails("observed-ecu-records", "Полученные поля ECU") {
        Text(if (snapshot.profileMatched) "Строки 21 40 совпали с образцом D27DT" else "Сырые данные · профиль требует сверки",
            style = MaterialTheme.typography.bodySmall)
        for (sample in snapshot.records) {
            val layout = snapshot.layout(sample)
            val identification = layout?.scanDocIdentity
            val vin = layout?.vin
            val vinLine = when (vin?.status) {
                KwpVinStatus.VALID_FORMAT -> "VIN: ${vin.value}"
                KwpVinStatus.EMPTY -> "VIN: поле заполнено нулями"
                KwpVinStatus.INVALID_FORMAT -> "VIN: неверный формат · ${vin.rawHex}"
                null -> null
            }
            val text = when {
                identification != null -> buildList {
                    vinLine?.let(::add)
                    add("ПО: ${identification.softwareNumber}/${identification.softwareVersion}")
                    if (identification.rawProgrammingDate.isNotEmpty()) {
                        add("Дата программирования · HEX: ${identification.rawProgrammingDate}")
                    }
                    if (identification.matchesHcc74) add("Совпал селектор HCC74 модуля SSSD010")
                }
                vinLine != null -> listOf(vinLine)
                layout == null -> listOf(sample.rawHex.chunked(2).joinToString(" "))
                layout.injectorSlots.isNotEmpty() -> buildList {
                    val date = layout.c2iProgrammingDate?.toString() ?: "дата не распознана"
                    add("Дата C2I · $date (BCD ${layout.c2iProgrammingDateRaw})")
                    layout.injectorSlots.forEachIndexed { index, code ->
                        val label = if (index == 0) "1 · цилиндр 1" else "${index + 1} · позиция"
                        add("$label  $code")
                    }
                    add("Байты 3–6 после 61 DF · ${layout.c2iUnknownHeader}")
                }
                else -> (listOf(layout.prefixHex) + layout.ascii + layout.tailHex).filter(String::isNotEmpty)
            }
            Text(sample.command + when {
                identification != null -> " · разметка ScanDoc"
                layout?.injectorSlots?.isNotEmpty() == true -> " · позиции C2I"
                else -> ""
            },
                style = MaterialTheme.typography.titleSmall)
            Text(text.joinToString("\n"),
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }
        if (snapshot.configurationPrefixMatches == true) {
            Text("Первые 6 байт 21 30 совпали с 21 A8", style = MaterialTheme.typography.bodySmall)
        }
    }
}
