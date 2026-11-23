package dev.rexton.app

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun diagnosticErrorText(raw: String): String = when {
    raw.contains("неизвестен",true) && (raw.contains("стирани",true) || raw.contains("14FF00",true)) ->
        "Результат стирания неизвестен. Подключитесь заново и прочитайте DTC. Повторная отправка очистки не выполняется."
    raw.contains("BUS INIT",true) && raw.contains("ERROR",true) ->
        "Не удалось установить связь с ECU. Проверьте зажигание и подключение адаптера, затем повторите проверку K-line."
    raw.contains("GATT status",true) ->
        "Bluetooth-соединение потеряно. Подключите адаптер заново; причина разрыва пока не установлена."
    raw.contains("таймаут",true) ->
        "Полный ответ не получен вовремя. Подключитесь заново перед следующей проверкой."
    else -> raw
}
internal fun displayValue(value: Double?, locale: Locale = Locale.getDefault()): String =
    if(value==null || !value.isFinite())"—" else if(value%1.0==0.0)value.toLong().toString()else String.format(locale,"%.1f",value)
internal fun displayTime(value: String, zone: ZoneId = ZoneId.systemDefault()): String =
    runCatching{DateTimeFormatter.ofPattern("HH:mm:ss").withZone(zone).format(Instant.parse(value))}.getOrDefault(value)
internal fun dtcEmptyText(verified: Boolean): String = if(verified)
    "В полученном ответе ECU кодов неисправностей нет." else
    "Подтверждённый список ещё не получен. NO DATA и ошибка связи не означают отсутствия неисправностей."
internal fun dtcCategoryText(category: String): String = when(category) {
    "confirmed"->"Сохранённые";"pending"->"Ожидающие";"permanent"->"Постоянные";"kwp-by-status","KWP"->"Список K-line";else->category
}

internal fun kwpStatusNeedsAttention(s:DiagnosticState):Boolean = s.connected && s.legacyProfile &&
    !s.busy && !s.polling && !s.legacyRunning && !s.reconnecting && s.kwpReadings.any {
        it.status in setOf("UNRECOGNIZED_LAYOUT","STALE_OR_INTERRUPTED","NO_DATA","VEHICLE_UNREACHABLE","UNVERIFIED_RESPONSE","NEGATIVE_RESPONSE")
    }

internal fun sessionLabel(id:String,zone:ZoneId=ZoneId.systemDefault()):String = runCatching {
    val stamp=id.substringBefore('_')
    val instant=Instant.parse(stamp.take(11)+stamp.substring(11,19).replace('-',':')+stamp.drop(19))
    DateTimeFormatter.ofPattern("d MMM · HH:mm:ss",Locale.forLanguageTag("ru")).withZone(zone).format(instant)
}.getOrDefault(id)
