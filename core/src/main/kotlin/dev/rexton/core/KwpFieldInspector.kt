package dev.rexton.core

/** Research values: source semantics do not establish byte applicability or physical calibration. */
data class KwpFieldCandidate(val id:String,val title:String,val request:String,val byteOffset:Int,val raw:List<Int>,
    val value:Double?,val unit:String?,val formula:String?,val sourceLine:Int?,val status:String,
    val bigEndian:Int?=null,val littleEndian:Int?=null,val roleCandidate:String="UNASSIGNED",
    val interpretationNote:String?=null,val supportingSources:List<String> = emptyList(),
    val byteOffsets:List<Int> = raw.indices.map{byteOffset+it},
    val confidence: MeasurementConfidence = MeasurementConfidence.HYPOTHESIS,
    val label: String? = null) {
    val decoderId: String get() = if (request == LegacyKwpCommand.BLOCK_B2.wire) KwpFieldInspector.B2_ID else KwpFieldInspector.ID
    val sourceUrl:String? get()=sourceLine?.let{KwpFieldInspector.tableSource(it)}
    val sources:List<String> get()=(listOfNotNull(sourceUrl)+supportingSources).distinct()
}
object KwpFieldInspector {
    const val ID=KwpResearchProfile.ID
    const val B2_ID = "d27dt-b2-scandoc-sssd010-v2"
    const val TRAINING="https://ppt-online.org/362214"
    const val SCANDOC="https://scandoc.online/last/0/70/9/1?lng=en"
    const val SCANDOC_MAP = "https://scandoc.online/2610210643/base/ssangyong.dat.gz"
    internal const val BOOST_MAP_OFFSET = 8
    internal const val BOOST_MAP_SCALE = 0.011
    internal const val DUTY_SCALE = 0.392

    fun tableSource(line:Int)="https://github.com/youngqqcn/SsangYongTool/blob/77ab25a82af3f062914d07a7c2dc72e5b83c2dc5/txt/DS_Info.txt#L$line"
    fun inspect(block:KwpBlock):List<KwpFieldCandidate> =
        if (block.status == "RAW_RECEIVED") inspectResponse(block.reply) else emptyList()

    fun inspectResponse(reply: ElmReply): List<KwpFieldCandidate> {
        val request = KwpResponses.baseCommand(reply.command) ?: return emptyList()
        val verified = KwpResponses.parse(reply)
        if (verified.status != "RAW_RECEIVED") return emptyList()
        val data = verified.messages.firstOrNull()?.payload?.drop(2) ?: return emptyList()
        if (request == LegacyKwpCommand.BLOCK_B2) return inspectB2(data)
        val expectedLength = when (request) {
            LegacyKwpCommand.BLOCK_B0 -> KwpResearchProfile.fingerprint.b0DataBytes
            LegacyKwpCommand.BLOCK_B1 -> KwpResearchProfile.fingerprint.b1DataBytes
            else -> return emptyList()
        }
        if(data.size!=expectedLength)return emptyList()
        return inspectData(request, data)
    }

    private data class B2Field(val offset: Int, val title: String, val sourceLine: Int)

    // ScanDoc SSSD010 titles and masks. Source lines are kept for comparison with 900044.
    private val b2Fields = listOf(
        B2Field(1, "Выключатель сцепления", 816),
        B2Field(2, "Выключатель стоп-сигнала", 817),
        B2Field(3, "Контрольный выключатель тормоза", 818),
        B2Field(4, "Выключатель тормоза", 819),
        B2Field(5, "Вход давления кондиционера", 820),
        B2Field(6, "Выключатель кондиционера", 821),
        B2Field(11, "Управление кондиционером", 824),
        B2Field(12, "Главное реле питания", 825),
        B2Field(13, "Управление свечами накала", 826),
        B2Field(14, "Реле PTC № 1", 827),
        B2Field(15, "Реле PTC № 2", 828),
        B2Field(16, "Выключение круиз-контроля", 829),
        B2Field(17, "Контрольный сигнал круиз-контроля", 830),
        B2Field(18, "Увеличение скорости круиз-контроля", 831),
        B2Field(19, "Уменьшение скорости круиз-контроля", 832),
        B2Field(20, "Возобновление круиз-контроля", 833),
        B2Field(22, "Выключатель вентилятора салона", 834),
        B2Field(23, "Индикатор свечей накала", 835),
        B2Field(24, "Индикатор Check Engine", 836),
        B2Field(25, "Индикатор воды в топливном фильтре", 837)
    )

    private const val B2_OBSERVED_LENGTH = 26
    private const val B2_EVIDENCE = "docs/research/D27DT_C2I_KWP_EVIDENCE_2026_12_05.md"

    private fun inspectB2(data: List<Int>): List<KwpFieldCandidate> {
        val request = LegacyKwpCommand.BLOCK_B2.wire
        if (data.size != B2_OBSERVED_LENGTH) {
            return data.mapIndexed { index, raw ->
                KwpFieldCandidate("b2_raw_$index", "Байт B2[$index]", request, index, listOf(raw),
                    null, null, null, null, "UNRECOGNIZED_LAYOUT",
                    interpretationNote = "Длина ответа: ${data.size} байт. Именованные поля сверены на кадрах из 26 байт.")
            }
        }
        val voltage = data[0]
        val voltageField = KwpFieldCandidate(
            "b2_voltage", "Напряжение ECU · кандидат B2", request, 0, listOf(voltage),
            voltage.takeUnless { it == 0xFF }?.div(10.0), "В", "B2[0] / 10", null,
            if (voltage == 0xFF) "UNVERIFIED_RAW_FF" else "CANDIDATE_VALUE",
            interpretationNote = "Разница с B0 не превышала 0,1 В в 3200 из 3204 близких пар.",
            supportingSources = listOf(B2_EVIDENCE), confidence = MeasurementConfidence.EMPIRICALLY_SUPPORTED
        )
        val candidates = b2Fields.map { field ->
            val raw = data[field.offset]
            val evidence = when (field.offset) {
                2, 3, 4 -> "B2[2]=B2[4] во всех 2541 кадрах нового архива, B2[3] отличался в 44. Назначение каждой позиции требует сверки с педалью."
                5, 6 -> "ScanDoc: B2[5] — вход давления, B2[6] — выключатель. В 900044 порядок обратный. В архиве обе позиции нулевые."
                13, 23 -> "В архиве 06.12.2026 B2[13] держался в 1 примерно 22 с после успешного холодного запуска, B2[23] оставался в 0. Начало накала могло быть до установления связи."
                14, 15 -> "В архиве предполагаемые реле PTC переключались по отдельности и вместе. Значение 01 встречалось при ОЖ 51–65 °C."
                22 -> "В ScanDoc позиция подписана как выключатель вентилятора. В архиве часто совпадает с B0[22]; физический сигнал ещё нужно различить."
                24 -> "Четыре подъёма в одной записи, возвраты к нулю после очистки DTC. Требуется независимая запись лампы."
                else -> "Название и маска по ScanDoc SSSD010. Полярность на машине требует проверки."
            }
            val bit = raw.takeUnless { it == 0xFF }?.and(1)
            KwpFieldCandidate(
                id = "b2_state_${field.offset}", title = field.title, request = request,
                byteOffset = field.offset, raw = listOf(raw), value = bit?.toDouble(), unit = null,
                formula = "B2[${field.offset}] & 0x01", sourceLine = field.sourceLine,
                status = if (bit == null) "UNVERIFIED_RAW_FF" else "CANDIDATE_VALUE",
                roleCandidate = "SWITCH_OR_OUTPUT_CANDIDATE", interpretationNote = evidence,
                supportingSources = listOf(SCANDOC_MAP, B2_EVIDENCE, KwpObservedProfile.EVIDENCE),
                confidence = when (field.offset) {
                    14, 15 -> MeasurementConfidence.EMPIRICALLY_SUPPORTED
                    24 -> MeasurementConfidence.HIGH_CONFIDENCE
                    else -> MeasurementConfidence.STATIC_SOURCE_SUPPORTED
                },
                label = bit?.let { "Бит 0: $it" }
            )
        }.associateBy(KwpFieldCandidate::byteOffset)
        return data.mapIndexed { index, raw ->
            if (index == 0) voltageField else candidates[index] ?: KwpFieldCandidate(
                "b2_raw_$index", "Байт B2[$index]", request, index, listOf(raw),
                null, null, null, null, "UNASSIGNED_RAW_BYTE",
                supportingSources = listOf(KwpObservedProfile.EVIDENCE)
            )
        }
    }

    /** Saved raw_hex contains full frames, unlike raw_text which can include adapter messages. */
    fun inspectRecorded(request: LegacyKwpCommand, rawHex: String): List<KwpFieldCandidate> {
        val (id, length) = when (request) {
            LegacyKwpCommand.BLOCK_B0 -> 0xB0 to KwpResearchProfile.fingerprint.b0DataBytes
            LegacyKwpCommand.BLOCK_B1 -> 0xB1 to KwpResearchProfile.fingerprint.b1DataBytes
            LegacyKwpCommand.BLOCK_B2 -> 0xB2 to B2_OBSERVED_LENGTH
            else -> return emptyList()
        }
        var result: List<Int>? = null
        for (line in rawHex.lineSequence().filterNot(String::isBlank)) {
            val hex = if (line.any(Char::isWhitespace)) line.filterNot(Char::isWhitespace) else line
            if (hex.length !in (length + 6) * 2..(length + 7) * 2 || hex.length % 2 != 0) return emptyList()
            val frame = IntArray(hex.length / 2)
            for (i in frame.indices) {
                val hi = hex[i * 2].digitToIntOrNull(16) ?: return emptyList()
                val lo = hex[i * 2 + 1].digitToIntOrNull(16) ?: return emptyList()
                frame[i] = hi * 16 + lo
            }
            if (frame[0] and 0xC0 != 0x80 || frame[1] != 0xF1 || frame[2] != 0x10) return emptyList()
            val compactLength = frame[0] and 0x3F
            val header = if (compactLength == 0) 4 else 3
            val payloadLength = if (header == 3) compactLength else frame[3]
            if (payloadLength != length + 2 || frame.size != header + payloadLength + 1 ||
                frame[header] != 0x61 || frame[header + 1] != id ||
                (frame.sum() - frame.last()) and 255 != frame.last()
            ) return emptyList()
            val data = frame.slice(header + 2 until frame.lastIndex)
            if (result != null && result != data) return emptyList()
            result = data
        }
        return result?.let { if (request == LegacyKwpCommand.BLOCK_B2) inspectB2(it) else inspectData(request, it) }.orEmpty()
    }

    private fun inspectData(request: LegacyKwpCommand, data: List<Int>): List<KwpFieldCandidate> {
        fun scalar(id:String,title:String,index:Int,scale:Double,unit:String,formula:String,line:Int,
            role:String,note:String,sources:List<String> = listOf(TRAINING)):KwpFieldCandidate {
            val raw=data[index]
            return KwpFieldCandidate(id,title,request.wire,index,listOf(raw),if(raw==255)null else raw*scale,unit,formula,line,
                if(raw==255)"UNVERIFIED_RAW_FF"else"HYPOTHESIS_ONLY",roleCandidate=role,interpretationNote=note,supportingSources=sources)
        }
        fun pedal(index: Int): KwpFieldCandidate {
            val blockId=request.wire.takeLast(2)
            val byte=data[index]
            return KwpFieldCandidate("pedal_${blockId.lowercase()}_$index","Педаль? $blockId[$index] · raw",
                request.wire,index,listOf(byte),byte.toDouble(),"байт","data[$index]",null,"RAW_BYTE_ONLY",
                roleCandidate="PEDAL_SIGNAL_CANDIDATE",
                interpretationNote="Положение и принадлежность к отдельному датчику требуют контрольной записи.")
        }
        fun scanDoc(id: String, title: String, offset: Int, scale: Double, unit: String? = null,
            bias: Double = 0.0, mask: Int = 0xFF, width: Int = 1): KwpFieldCandidate {
            val raw = data.subList(offset, offset + width)
            val word = raw.fold(0) { number, byte -> (number shl 8) or byte }
            val value = word.takeUnless { raw.all { byte -> byte == 0xFF } }
                ?.let { (it and mask) * scale + bias }
            val input = when {
                width == 2 -> "u16be(data[$offset–${offset + 1}])"
                mask != 0xFF -> "(data[$offset] & 0x${mask.toString(16)})"
                else -> "data[$offset]"
            }
            val biasTerm = when {
                bias < 0 -> " − ${-bias}"
                bias > 0 -> " + $bias"
                else -> ""
            }
            val formula = "$input × $scale$biasTerm"
            return KwpFieldCandidate(id, title, request.wire, offset, raw, value, unit, formula, null,
                if (value == null) "UNVERIFIED_RAW_FF" else "CANDIDATE_VALUE",
                interpretationNote = "Разметка ScanDoc SSSD010. Нужна независимая сверка на автомобиле.",
                supportingSources = listOf(SCANDOC_MAP), confidence = MeasurementConfidence.STATIC_SOURCE_SUPPORTED)
        }

        val research = KwpResearchProfile.fields(request, data)
        if (request == LegacyKwpCommand.BLOCK_B0) {
            val boostBytes = listOf(data[3], data[10])
            val gauge = if (0xFF in boostBytes) null else (data[3] - data[10]) / 100.0
            return research + listOf(pedal(4), pedal(5), pedal(6),
            KwpFieldCandidate("pressure_b0_2", "B0[2] · связанный канал наддува", request.wire, 2, listOf(data[2]),
                null, null, null, null, "RAW_BYTE_ONLY", roleCandidate = "UNRESOLVED_BOOST_RELATED",
                interpretationNote = "На отдельных переходах заметно выше B0[3]. Формула давления для этого поля не установлена.",
                supportingSources = listOf(KwpResearchProfile.FIELD_DEC06)),
            KwpFieldCandidate("boost_gauge_b0", "Наддув над атмосферой · расчёт", request.wire, 3, boostBytes,
                gauge, "бар изб.", "(B0[3] - B0[10]) / 100", null,
                if (gauge == null) "UNVERIFIED_RAW_FF" else "RELATIONSHIP_ONLY", byteOffsets = listOf(3, 10),
                roleCandidate = "GAUGE_PRESSURE_FROM_TWO_CANDIDATES",
                interpretationNote = "Разность двух каналов одного кадра. Формулы ScanDoc, независимой калибровки нет.",
                supportingSources = listOf(SCANDOC_MAP, KwpResearchProfile.FIELD_DEC06),
                confidence = MeasurementConfidence.STATIC_SOURCE_SUPPORTED),
            scanDoc("pedal_scandoc_1", "Педаль газа · датчик 1", 4, DUTY_SCALE, "%"),
            scanDoc("pedal_scandoc_2", "Педаль газа · датчик 2", 5, DUTY_SCALE, "%"),
            scanDoc("pedal_scandoc_total", "Положение педали газа", 6, DUTY_SCALE, "%"),
            scanDoc("maf_scandoc", "Масса воздуха", 20, 10.0, "мг/цикл"),
            scanDoc("gear_code_scandoc", "Код передачи B0[23]", 23, 1.0, mask = 0x0F),
            scanDoc("knock_1_scandoc", "Датчик детонации 1", 24, 4.012),
            scanDoc("knock_2_scandoc", "Датчик детонации 2", 25, 4.012),
            scanDoc("odometer_scandoc", "Одометр ECU", 26, 2.0, "км", mask = 0xFFFF, width = 2),
            scalar("pressure_b0_3","Давление во впуске B0[3] · абс.",3,.01,"бар","data[3] / 100",927,
                "ABSOLUTE_PRESSURE_SENSOR_CANDIDATE","ScanDoc SSSD010 использует B0[3]. Учебная таблица SsangYong, слайд 55, описывает абсолютное давление во впуске.", listOf(TRAINING, SCANDOC_MAP)),
            scalar("barometer_b0_10","Барометр B0[10] · по таблице",10,.01,"бар","data[10] / 100",935,
                "ATMOSPHERIC_PRESSURE_CANDIDATE","ScanDoc SSSD010 использует B0[10] для барометра. Независимый замер на машине отсутствует.", listOf(TRAINING, SCANDOC_MAP)))
        }
        val fields=listOf(pedal(1),
            scalar("pressure_b1_7", "Давление B1[7] · связанный канал", 7, .01, "бар", "data[7] / 100", 929,
                "RELATED_ABSOLUTE_PRESSURE_CANDIDATE",
                "В архиве близко к B0[3]. У ScanDoc давление по карте берётся из B1[8].", listOf(SCANDOC_MAP)),
            scanDoc("boost_map_b1_8", "Давление по карте наддува · абс.", BOOST_MAP_OFFSET, BOOST_MAP_SCALE, "бар"),
            scanDoc("boost_duty_b1_11", "Скважность управления VGT", 11, DUTY_SCALE, "%"),
            scanDoc("egr_duty_b1_12", "Управление клапаном EGR", 12, DUTY_SCALE, "%"),
            scanDoc("egr_map_b1_14", "Масса воздуха по карте EGR", 14, 10.0, "мг/цикл"),
            scanDoc("fan_low_b1_15", "Вентилятор · низкая скорость", 15, 1.0, mask = 1),
            scanDoc("fan_high_b1_16", "Вентилятор · высокая скорость", 16, 1.0, mask = 1),
            scanDoc("pilot_advance_b1_17", "Угол пилотного впрыска по карте", 17, 1.412, "°", bias = -180.0),
            scanDoc("main_advance_b1_18", "Угол основного впрыска по карте", 18, 1.412, "°", bias = -180.0),
            scanDoc("inlet_duty_b1_26", "Управление впускным клапаном", 26, DUTY_SCALE, "%"),
            scanDoc("start_enable_b1_34", "Разрешение запуска", 34, 1.0, mask = 1),
            scalar("injection_b1_2","Суммарная порция B1[2] · кандидат",2,.5,"мг/цикл","data[2] / 2",943,
                "TOTAL_FUEL_QUANTITY_CANDIDATE","SsangYong, слайд 56: общая порция на цилиндр состоит из пилотной и основной. Привязка B1[2] предварительная; число ECU не является независимым замером топлива через форсунку."),
            scalar("pilot_b1_19","Пилотная порция B1[19] · по карте",19,.1,"мг/цикл","data[19] / 10",951,
                "CALCULATED_PILOT_FUEL_QUANTITY_CANDIDATE","SsangYong, слайд 57: расчётная пилотная порция связана с сигналом детонации и MDP. Это количество, а не длительность импульса или индивидуальная коррекция форсунки."),
            scalar("injection_b1_20","Основная порция B1[20] · по карте",20,.5,"мг/цикл","data[20] / 2",952,
                "CALCULATED_MAIN_FUEL_QUANTITY_CANDIDATE","SsangYong, слайд 57: основная порция рассчитывается с учётом педали и оборотов. Роль на установленном ECU не подтверждена; падение числа само по себе не доказывает limp mode."))
        val inputs=listOf(2,19,20);val known=inputs.none{data[it]==255}
        val balance=KwpFieldCandidate("fuel_sum_residual_b1","Остаток суммы порций · проверка гипотезы",request.wire,2,inputs.map{data[it]},
            if(known)(5*data[2]-data[19]-5*data[20])/10.0 else null,"мг/цикл","data[2] / 2 - data[19] / 10 - data[20] / 2",null,
            if(known)"RELATIONSHIP_ONLY"else"UNVERIFIED_RAW_FF",roleCandidate="SUM_RESIDUAL_NOT_INJECTOR_CORRECTION",
            interpretationNote="Проверка трёх кандидатов из одного ответа B1. Остаток включает квантование полей; это не коррекция, не допуск ECU и не оценка исправности форсунок.",
            supportingSources=listOf(tableSource(943),tableSource(951),tableSource(952),TRAINING),byteOffsets=inputs)
        val trim = (0..4).flatMap { position ->
            listOf(
                scanDoc("offset_trim_b1_${position + 1}", "Offset trim · позиция ${position + 1}",
                    21 + position, 999.9 / 255.0),
                scanDoc("trim_b1_${position + 1}", "Trim · позиция ${position + 1}",
                    28 + position, 999.9 / 255.0)
            )
        }
        return research + fields + balance + trim + (0..4).map { n ->
            val i=35+n*2;val bytes=data.subList(i,i+2)
            val be = bytes[0] * 256 + bytes[1]
            KwpFieldCandidate("b1_word_${n + 1}", "Счётчик MDP · позиция ${n + 1}", request.wire, i, bytes,
                be.takeUnless { it == 0xFFFF }?.toDouble(), null, "u16be(data[$i–${i + 1}])", null,
                if (be == 0xFFFF) "UNVERIFIED_RAW_FF" else "CANDIDATE_VALUE", be, bytes[1] * 256 + bytes[0],
                roleCandidate = "MDP_COUNT_CANDIDATE_POSITION_NOT_CYLINDER",
                interpretationNote = "ScanDoc читает u16 BE. Порядок цилиндров в текущих данных и таблице коррекций различается, поэтому здесь показана позиция.",
                supportingSources = listOf(SCANDOC, SCANDOC_MAP), confidence = MeasurementConfidence.STATIC_SOURCE_SUPPORTED)
        }
    }
}
