package dev.rexton.app

internal object RecordingPolicy {
    // A visible user action requests the service; start failure or service destruction revokes it.
    fun canRead(appVisible: Boolean, backgroundRequested: Boolean)=appVisible || backgroundRequested
    fun needsWakeLock(s: DiagnosticState)=s.backgroundActive && s.backgroundRequested && !s.appVisible &&
        (s.connected || s.reconnecting) && s.recording!=null && (s.reconnecting || s.polling || s.busy || s.inventoryRunning || s.legacyRunning || s.commandInFlight)
    fun notificationText(s: DiagnosticState): String = when {
        s.reconnecting -> "Восстановление связи: ${s.reconnectAttempt}/3; запись сохранена"
        !s.connected -> "Связь потеряна. Откройте приложение для подключения"
        s.busy || s.inventoryRunning || s.legacyRunning -> "Диагностическая операция; raw записывается"
        s.polling -> "Идёт опрос и запись сырых ответов"
        s.error!=null -> "Опрос остановлен. Откройте приложение для проверки"
        s.engineStopAutoPaused -> "Автопауза после остановки двигателя"
        s.recording!=null -> "Опрос на паузе; запись сырых ответов включена"
        else -> "Запись выключена"
    }
}
