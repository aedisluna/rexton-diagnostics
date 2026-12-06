package dev.rexton.core

enum class PassiveScenario(val title: String, val description: String) {
    COLD_START("Холодный пуск", "Фазы запуска, обороты, напряжение, температура и давление рампы."),
    GLOW_PLUG("Свечи накала", "Сигналы команды и лампы накала вместе с напряжением. Ток свечей неизвестен."),
    PTC_LOAD("Нагрузка догревателя PTC", "Сопоставление переключений двух реле с напряжением и температурой."),
    RAIL_TRACKING("Слежение давления рампы", "Кандидаты фактического и заданного давления в соседних отсчётах."),
    RAIL_DECAY("Спад давления рампы", "Отсчёты давления и время после наблюдаемой остановки двигателя."),
    VGT_RESPONSE("Отклик наддува VGT", "Кандидаты давления, наддува по карте и скважности управления."),
    CHARGING("Система зарядки", "Диапазон напряжения ECU и обороты. Внешнее измерение требуется для диагноза."),
    MDP_LEARNING("Наблюдение MDP", "Пять сырых слов хвоста B1 и совпадение с условиями обучения."),
    BRAKE_SWITCH("Сигналы тормоза", "Согласованность трёх сырых сигналов. Отличие само по себе не является неисправностью."),
    AC_REQUEST("Запрос кондиционера", "Изменения трёх сырых сигналов. Порядок входов B2[5–6] открыт."),
    DTC_RECORDER("События DTC", "Списки и статусы из уже выполняемых чтений DTC.")
}

private enum class Block(val request: LegacyKwpCommand, val confirmedLength: Int) {
    B0(LegacyKwpCommand.BLOCK_B0, 28), B1(LegacyKwpCommand.BLOCK_B1, 45), B2(LegacyKwpCommand.BLOCK_B2, 26)
}

data class PassiveValue(
    val id: String,
    val offset: Int,
    val raw: List<Int>,
    val value: Double?,
    val unit: String?,
    val confidence: MeasurementConfidence,
    val formula: String?
)

data class PassiveSample(
    val request: String,
    val commandId: Long,
    val rawFrames: List<ObdMessage>,
    val timing: ExchangeTime?,
    val status: String,
    val values: List<PassiveValue> = emptyList(),
    val derived: Map<String, Any> = emptyMap()
)

/** Owned by one recording. Consumes existing validated exchanges and never sends requests. */
class PassiveMonitor(val scenario: PassiveScenario) {
    private var lastB0: Pair<Long, List<Int>>? = null
    private var engineState = EngineStateCandidate.UNKNOWN
    private var stoppedAt: Long? = null
    private var above50Since: Long? = null
    private var previousSpeedSample: Long? = null
    private var voltageMin: Double? = null
    private var voltageMax: Double? = null
    private var lastMdp: List<Int>? = null
    private var previousSignals: List<Int>? = null
    private val tracker = ColdStartTracker()

    fun observe(block: KwpBlock): PassiveSample? {
        if (scenario == PassiveScenario.DTC_RECORDER) return null
        val base = KwpResponses.baseCommand(block.reply.command)
        val type = Block.entries.firstOrNull { it.request == base } ?: return null
        val specs = fields.getValue(scenario).filter { it.block == type }
        if (specs.isEmpty()) return null
        val reply = block.reply
        val seed = PassiveSample(reply.command.wire, reply.commandId, block.messages, reply.timing, block.status)
        if (block.status != "RAW_RECEIVED") {
            invalidate(type)
            return seed
        }
        val payload = block.messages.firstOrNull()?.payload?.drop(2) ?: return seed.copy(status = "UNVERIFIED_RESPONSE")
        if (payload.size != type.confirmedLength) {
            invalidate(type)
            return seed.copy(status = "UNRECOGNIZED_LAYOUT")
        }
        return seed.copy(values = specs.map { it.read(payload) },
            derived = derive(type, payload, reply.timing?.receivedNanos))
    }

    private fun invalidate(block: Block) {
        when (block) {
            Block.B0 -> {
                lastB0 = null
                above50Since = null
                previousSpeedSample = null
            }
            Block.B1 -> {
                stoppedAt = null
                engineState = EngineStateCandidate.UNKNOWN
                lastMdp = null
            }
            Block.B2 -> previousSignals = null
        }
    }

    private fun derive(block: Block, data: List<Int>, stamp: Long?): Map<String, Any> = buildMap {
        if (block == Block.B0 && stamp != null) {
            lastB0 = stamp to data
            if (scenario == PassiveScenario.MDP_LEARNING) {
                if (previousSpeedSample?.let { stamp - it in 1..2_000_000_000L } != true || data[21] !in 51..254) {
                    above50Since = null
                }
                if (data[21] in 51..254 && above50Since == null) above50Since = stamp
                previousSpeedSample = stamp
            }
        }
        val earlier = lastB0
        val nearbyB0 = earlier?.takeIf { stamp != null && stamp - it.first in 0..2_000_000_000L }?.second
        if (block == Block.B1) {
            val state = EngineStateCandidate.from(data[33])
            if (engineState in listOf(EngineStateCandidate.RUNNING, EngineStateCandidate.STOPPING) &&
                state == EngineStateCandidate.STOPPED) stoppedAt = stamp
            if (state in listOf(EngineStateCandidate.CRANKING, EngineStateCandidate.RUNNING, EngineStateCandidate.UNKNOWN)) {
                stoppedAt = null
            }
            engineState = state
            if (scenario in listOf(PassiveScenario.COLD_START, PassiveScenario.RAIL_DECAY)) {
                put("engine_state_candidate", state.name)
            }
        }
        when (scenario) {
            PassiveScenario.COLD_START -> if (block == Block.B1 && stamp != null && data[3] != 255) {
                put("start_phase_heuristic", tracker.phase(data[3] * 32.0, stamp).name)
            }
            PassiveScenario.RAIL_TRACKING -> if (block == Block.B1 && nearbyB0 != null && data[9] != 255 && nearbyB0[7] != 255) {
                put("actual_minus_target_bar_candidate", (nearbyB0[7] - data[9]) * 10)
                put("b0_b1_delta_ms", (checkNotNull(stamp) - checkNotNull(earlier).first) / 1e6)
            }
            PassiveScenario.RAIL_DECAY -> if (block == Block.B0 && stamp != null && data[7] != 255) {
                stoppedAt?.takeIf { stamp >= it && engineState == EngineStateCandidate.STOPPED }?.let {
                    put("seconds_after_observed_stop", (stamp - it) / 1e9)
                    put("retained_pressure_bar_candidate", data[7] * 10)
                }
            }
            PassiveScenario.VGT_RESPONSE -> if (block == Block.B1 && nearbyB0 != null && nearbyB0[3] != 255) {
                if (data[7] != 255) put("boost_difference_bar_candidate", (nearbyB0[3] - data[7]) / 100.0)
                val mapRaw = data[KwpFieldInspector.BOOST_MAP_OFFSET]
                if (mapRaw != 255) {
                    put("boost_sensor_minus_map_bar_candidate",
                        nearbyB0[3] / 100.0 - mapRaw * KwpFieldInspector.BOOST_MAP_SCALE)
                }
                put("b0_b1_delta_ms", (checkNotNull(stamp) - checkNotNull(earlier).first) / 1e6)
            }
            PassiveScenario.GLOW_PLUG, PassiveScenario.PTC_LOAD, PassiveScenario.CHARGING ->
                if (block in listOf(Block.B0, Block.B2)) {
                    val raw = data[if (block == Block.B0) 18 else 0]
                    if (raw != 255 && block == Block.B0) {
                        val value = raw / 10.0
                        voltageMin = minOf(voltageMin ?: value, value)
                        voltageMax = maxOf(voltageMax ?: value, value)
                        put("b0_voltage_min_v", checkNotNull(voltageMin))
                        put("b0_voltage_max_v", checkNotNull(voltageMax))
                    }
                    val offsets = when (scenario) {
                        PassiveScenario.GLOW_PLUG -> listOf(13, 23)
                        PassiveScenario.PTC_LOAD -> listOf(14, 15)
                        else -> emptyList()
                    }
                    if (block == Block.B2 && offsets.isNotEmpty()) {
                        val values = offsets.map { data[it] }
                        if (previousSignals != null && values != previousSignals) {
                            put("status_changed", true)
                            nearbyB0?.get(18)?.takeIf { it != 255 }?.let { put("nearby_b0_voltage_v", it / 10.0) }
                        }
                        previousSignals = values
                    }
                }
            PassiveScenario.MDP_LEARNING -> if (block == Block.B1) {
                val words = data.subList(35, 45)
                if (lastMdp != null) put("mdp_words_changed", words != lastMdp)
                lastMdp = words.toList()
                if (nearbyB0 != null && stamp != null && data[3] != 255 &&
                    listOf(1, 3, 12, 18, 21).all { nearbyB0[it] != 255 }) {
                    put("mdp_conditions_candidate", (above50Since?.let { stamp - it > 5_000_000_000L } == true) &&
                        nearbyB0[12] - 50 > 75 && data[3] * 32 > 2500 && nearbyB0[3] > 70 &&
                        nearbyB0[18] in 100..160 && nearbyB0[1] - 50 in 1..79)
                }
            }
            PassiveScenario.BRAKE_SWITCH -> if (block == Block.B2 && (2..4).all { data[it] in 0..1 }) {
                put("brake_switch_pair_agrees", data[2] == data[4])
                put("brake_safety_matches_pair", data[3] == data[2] && data[3] == data[4])
            }
            PassiveScenario.AC_REQUEST -> if (block == Block.B2) {
                val values = listOf(data[5], data[6], data[11])
                if (previousSignals != null) put("ac_status_changed", values != previousSignals)
                previousSignals = values
            }
            PassiveScenario.DTC_RECORDER -> Unit
        }
    }

    private data class Spec(
        val id: String, val block: Block, val offset: Int, val width: Int = 1,
        val scale: Double? = null, val bias: Int = 0, val unit: String? = null,
        val confidence: MeasurementConfidence = MeasurementConfidence.HYPOTHESIS
    ) {
        fun read(data: List<Int>): PassiveValue {
            val raw = data.subList(offset, offset + width).toList()
            val value = scale?.takeIf { width == 1 && raw.single() != 255 }?.let { raw.single() * it + bias }
            val formula = scale?.let { coefficient ->
                "raw[${offset}] × $coefficient" + when {
                    bias < 0 -> " − ${-bias}"
                    bias > 0 -> " + $bias"
                    else -> ""
                }
            }
            return PassiveValue(id, offset, raw, value, unit, confidence, formula)
        }
    }

    companion object {
        private val empirical = MeasurementConfidence.EMPIRICALLY_SUPPORTED
        private val high = MeasurementConfidence.HIGH_CONFIDENCE
        private val voltage = Spec("voltage_b0", Block.B0, 18, scale = .1, unit = "V", confidence = empirical)
        private val voltageB2 = Spec("voltage_b2", Block.B2, 0, scale = .1, unit = "V", confidence = empirical)
        private val rpm = Spec("rpm", Block.B1, 3, scale = 32.0, unit = "rpm", confidence = empirical)
        private val coolant = Spec("coolant", Block.B0, 12, scale = 1.0, bias = -50, unit = "°C", confidence = empirical)
        private val fuel = Spec("fuel_temperature", Block.B0, 1, scale = 1.0, bias = -50, unit = "°C", confidence = empirical)
        private val speed = Spec("speed", Block.B0, 21, scale = 1.0, unit = "km/h", confidence = empirical)
        private val actual = Spec("rail_b0_candidate", Block.B0, 7, scale = 10.0, unit = "bar", confidence = empirical)
        private val related = Spec("rail_related_b0", Block.B0, 8, scale = 10.0, unit = "bar", confidence = empirical)
        private val target = Spec("rail_target_candidate", Block.B1, 9, scale = 10.0, unit = "bar", confidence = empirical)
        private val engine = Spec("engine_state_candidate", Block.B1, 33, confidence = empirical)
        private val boost = Spec("boost_candidate", Block.B0, 3, scale = .01, unit = "bar")
        private val fields = mapOf(
            PassiveScenario.COLD_START to listOf(rpm, engine, voltage, coolant, fuel, actual, target),
            PassiveScenario.GLOW_PLUG to listOf(voltage, voltageB2, rpm, coolant, Spec("glow_command", Block.B2, 13), Spec("glow_lamp", Block.B2, 23)),
            PassiveScenario.PTC_LOAD to listOf(voltage, voltageB2, rpm, coolant, Spec("ptc_1", Block.B2, 14, confidence = high), Spec("ptc_2", Block.B2, 15, confidence = high)),
            PassiveScenario.RAIL_TRACKING to listOf(actual, related, target, rpm),
            PassiveScenario.RAIL_DECAY to listOf(actual, related, rpm, engine),
            PassiveScenario.VGT_RESPONSE to listOf(boost, rpm, Spec("vgt_duty_candidate", Block.B1, 11, scale = KwpFieldInspector.DUTY_SCALE, unit = "%",
                confidence = MeasurementConfidence.STATIC_SOURCE_SUPPORTED),
                Spec("boost_related_b1_7", Block.B1, 7, scale = .01, unit = "bar"),
                Spec("boost_map_candidate", Block.B1, KwpFieldInspector.BOOST_MAP_OFFSET,
                    scale = KwpFieldInspector.BOOST_MAP_SCALE, unit = "bar",
                    confidence = MeasurementConfidence.STATIC_SOURCE_SUPPORTED)),
            PassiveScenario.CHARGING to listOf(voltage, voltageB2, rpm),
            PassiveScenario.MDP_LEARNING to (listOf(coolant, voltage, rpm, fuel, speed, boost) + (0..4).map { Spec("mdp_slot_${it + 1}", Block.B1, 35 + 2 * it, 2) }),
            PassiveScenario.BRAKE_SWITCH to listOf(speed, Spec("brake_light_candidate", Block.B2, 2), Spec("brake_safety_candidate", Block.B2, 3), Spec("brake_candidate", Block.B2, 4)),
            PassiveScenario.AC_REQUEST to listOf(voltage, rpm, Spec("ac_b2_5", Block.B2, 5), Spec("ac_b2_6", Block.B2, 6), Spec("ac_control_candidate", Block.B2, 11)),
            PassiveScenario.DTC_RECORDER to emptyList()
        )
    }
}
