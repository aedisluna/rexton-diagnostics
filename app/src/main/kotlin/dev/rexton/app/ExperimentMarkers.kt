package dev.rexton.app

internal val experimentMarkerGroups = listOf(
    "Запуск и питание" to linkedMapOf(
        "cold_start_context" to "Холодный запуск",
        "warm_start_context" to "Тёплый запуск",
        "booster_connected" to coldStartMarkers.getValue("booster_connected"),
        "booster_disconnected" to coldStartMarkers.getValue("booster_disconnected"),
        "battery_charged" to coldStartMarkers.getValue("battery_charged"),
        "battery_installed_after_indoor_storage" to "АКБ установлен после хранения в тепле",
        "fuel_primer_used" to "Ручная подкачка отмечена",
        "starting_fluid_used" to "Пусковой аэрозоль отмечен"
    ),
    "Потребители" to linkedMapOf(
        "hvac_on" to "Климат включён",
        "hvac_off" to "Климат выключен",
        "seat_heating_on" to "Подогрев сидений включён",
        "seat_heating_off" to "Подогрев сидений выключен",
        "rear_window_heating_on" to "Обогрев заднего стекла включён",
        "rear_window_heating_off" to "Обогрев заднего стекла выключен",
        "blower_off" to "Вентилятор OFF",
        "blower_max" to "Вентилятор MAX",
        "hvac_lo" to "Климат LO",
        "hvac_hi" to "Климат HI",
        "ac_off" to "Кондиционер выключен",
        "ac_on" to "Кондиционер включён"
    ),
    "Педали и зажигание" to linkedMapOf(
        "ignition_on" to "Зажигание включено",
        "accelerator_sweep" to "Плавный ход педали газа",
        "brake_pressed" to "Тормоз нажат",
        "brake_released" to "Тормоз отпущен"
    ),
    "Раздатка" to linkedMapOf(
        "transfer_4h_requested" to "Запрошен 4H",
        "transfer_4l_requested" to "Запрошен 4L"
    )
)

internal val experimentMarkerTitles = experimentMarkerGroups.flatMap { it.second.entries }
    .associate { it.key to it.value }
