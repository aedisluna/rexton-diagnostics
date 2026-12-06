package dev.rexton.core

enum class EngineStateCandidate {
    STOPPED, CRANKING, RUNNING, STOPPING, UNKNOWN;

    companion object {
        fun from(byte: Int?): EngineStateCandidate = when (byte) {
            0 -> STOPPED
            1 -> CRANKING
            2 -> RUNNING
            3 -> STOPPING
            else -> UNKNOWN
        }
    }
}

/** A frame-shape fingerprint. It cannot identify the installed ECU. */
data class KwpFrameFingerprint(
    val ecuAddress: Int,
    val b0DataBytes: Int,
    val b1DataBytes: Int
)

object KwpResearchProfile {
    const val ID = "d27dt-b0-b1-research-v5"
    const val FIELD_DEC06 = "docs/research/D27DT_FIELD_EVIDENCE_2026_12_06.md"
    const val ACTUAL_RAIL = "rail_pressure_actual_candidate"
    const val RELATED_RAIL = "rail_pressure_related_candidate"
    const val TARGET_RAIL = "rail_pressure_target_candidate"
    const val TARGET_IDLE = "target_idle_rpm_candidate"
    const val ENGINE_STATE = "engine_state_candidate"
    const val SOURCE = "docs/research/KWP_HISTORICAL_REPLAY_2026_12_04.md"
    val fingerprint = KwpFrameFingerprint(0x10, 28, 45)
    val chartFields = setOf(ACTUAL_RAIL, RELATED_RAIL, TARGET_RAIL, TARGET_IDLE, ENGINE_STATE)

    internal fun fields(request: LegacyKwpCommand, data: List<Int>): List<KwpFieldCandidate> {
        fun candidate(id: String, title: String, offset: Int, factor: Int, unit: String, note: String,
            sources: List<String> = listOf(SOURCE)): KwpFieldCandidate {
            val raw = data[offset]
            val state = EngineStateCandidate.from(raw).takeIf { id == ENGINE_STATE }
            val value = raw.takeUnless { it == 255 || state == EngineStateCandidate.UNKNOWN }?.times(factor)?.toDouble()
            return KwpFieldCandidate(
                id, title, request.wire, offset, listOf(raw), value, unit, "data[$offset] × $factor", null,
                when { raw == 255 -> "UNVERIFIED_RAW_FF"; value == null -> "UNKNOWN"; else -> "CANDIDATE_VALUE" },
                roleCandidate = id.uppercase(java.util.Locale.ROOT), interpretationNote = note,
                supportingSources = sources, confidence = MeasurementConfidence.EMPIRICALLY_SUPPORTED, label = state?.name
            )
        }
        return when (request) {
            LegacyKwpCommand.BLOCK_B0 -> listOf(
                candidate(ACTUAL_RAIL, "Рампа B0[7] · связанный канал", 7, 10, "бар",
                    "В свежем архиве совпадал с B0[8]. В исторических кадрах каналы расходятся.",
                    listOf(SOURCE, FIELD_DEC06)),
                candidate(RELATED_RAIL, "Рампа B0[8] · фактическое по ScanDoc", 8, 10, "бар",
                    "Поле датчика по карте SSSD010. Отдельный замер давления отсутствует.",
                    listOf(FIELD_DEC06, KwpFieldInspector.SCANDOC_MAP))
            )
            LegacyKwpCommand.BLOCK_B1 -> listOf(
                candidate(TARGET_RAIL, "Рампа · кандидат заданного давления", 9, 10, "бар",
                    "Давление рампы по карте SSSD010. B0 и B1 приходят разными ответами.",
                    listOf(FIELD_DEC06, KwpFieldInspector.SCANDOC_MAP)),
                candidate(TARGET_IDLE, "Заданный холостой ход · кандидат", 27, 32, "об/мин",
                    "Исследовательская формула проверена на прогретом холостом ходу и при разных температурах."),
                candidate(ENGINE_STATE, "Состояние двигателя · кандидат", 33, 1, "",
                    "0 stopped, 1 cranking, 2 running, 3 stopping. Переходные кадры могут пересекаться по RPM.")
            )
            else -> emptyList()
        }
    }

    /** For a block produced by the live KWP validator. */
    fun state(block: KwpBlock): EngineStateCandidate {
        val payload = block.messages.firstOrNull()?.payload
        if (block.status != "RAW_RECEIVED" || KwpResponses.baseCommand(block.reply.command) != LegacyKwpCommand.BLOCK_B1 ||
            payload?.size != fingerprint.b1DataBytes + 2 || payload[0] != 0x61 || payload[1] != 0xB1
        ) return EngineStateCandidate.UNKNOWN
        return EngineStateCandidate.from(payload[35])
    }
}
