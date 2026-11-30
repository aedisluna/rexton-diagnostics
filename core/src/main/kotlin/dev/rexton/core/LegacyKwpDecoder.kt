package dev.rexton.core

/** Static-source agreement is not a physical calibration or an ECU identity check. */
data class KwpMetric(val id: String, val title: String, val request: LegacyKwpCommand, val byteIndex: Int,
    val multiplier: Int, val divisor: Int, val offset: Int, val unit: String, val formula: String, val sourceLine: Int) {
    val sources: List<String> get() = listOf(
        "Car Scanner 2.2.42 / profile 601 / source APK SHA256 712672c1ff1e58423ed073f1d5ae7c2bb4f305f249bdfefe67ebe6a9d30fe386",
        "https://github.com/youngqqcn/SsangYongTool/blob/77ab25a82af3f062914d07a7c2dc72e5b83c2dc5/txt/DS_Info.txt#L$sourceLine"
    )
}
data class KwpReading(val metric: KwpMetric, val ecu: String?, val value: Double?, val rawByte: Int?,
    val status: String, val rawHex: String?, val payloadHex: String?, val updated: String, val timing: ExchangeTime? = null)

object LegacyKwpDecoder {
    const val ID="d27dt-b0-28-b1-45-v2"
    const val RAIL_NOTE="Предположительно заданное давление по карте ЭБУ. Назначение поля требует сверки на автомобиле."
    const val VALIDATION="STATIC_SOURCES_AGREE_VEHICLE_CALIBRATION_PENDING"
    val metrics=listOf(
        KwpMetric("rpm","Обороты двигателя",LegacyKwpCommand.BLOCK_B1,3,32,1,0,"об/мин","D * 32",944),
        KwpMetric("speed","Скорость",LegacyKwpCommand.BLOCK_B0,21,1,1,0,"км/ч","data[21]",939),
        KwpMetric("coolant","Температура ОЖ",LegacyKwpCommand.BLOCK_B0,12,1,1,-50,"°C","M - 50",936),
        KwpMetric("intake_air","Температура воздуха на впуске",LegacyKwpCommand.BLOCK_B0,14,1,1,-50,"°C","O - 50",937),
        KwpMetric("fuel","Температура топлива",LegacyKwpCommand.BLOCK_B0,1,1,1,-50,"°C","B - 50",926),
        KwpMetric("voltage","Напряжение ECU",LegacyKwpCommand.BLOCK_B0,18,1,10,0,"В","S / 10",938),
        KwpMetric("rail_pressure","Давление рампы · не подтверждено",LegacyKwpCommand.BLOCK_B1,9,10,1,0,"бар","J * 10",946),
        KwpMetric("calculated_torque","Расчётный момент ECU",LegacyKwpCommand.BLOCK_B1,4,2,1,-100,"Н·м","E * 2 - 100",945)
    )
    fun decode(reply: ElmReply, timestamp: String): List<KwpReading> {
        val selected=metrics.filter{it.request==KwpResponses.baseCommand(reply.command)}
        if(selected.isEmpty())return emptyList()
        val block=KwpResponses.parse(reply)
        val message=block.messages.firstOrNull()
        val payloadHex=message?.payload?.joinToString(""){"%02X".format(it)}
        val data=message?.payload?.drop(2).orEmpty()
        val expected=if(KwpResponses.baseCommand(reply.command)==LegacyKwpCommand.BLOCK_B0)28 else 45
        val status=when {
            block.status!="RAW_RECEIVED" -> block.status
            data.size!=expected -> "UNRECOGNIZED_LAYOUT"
            else -> "CANDIDATE_VALUE"
        }
        return selected.map { metric ->
            val raw=if(status=="CANDIDATE_VALUE")data[metric.byteIndex]else null
            // Conservative policy, not a claim that FF is the OEM's unsupported-value marker.
            val confirmedByte=raw!=null && raw!=255
            KwpReading(metric,message?.ecu,if(confirmedByte)raw.toDouble()*metric.multiplier/metric.divisor+metric.offset else null,
                raw,if(raw==255)"UNVERIFIED_RAW_FF"else status,message?.rawHex,payloadHex,reply.timing?.receivedAt ?: timestamp,reply.timing)
        }
    }
    fun unavailable(timestamp: String, status: String): List<KwpReading> = metrics.map {
        KwpReading(it,null,null,null,status,null,null,timestamp)
    }
}
