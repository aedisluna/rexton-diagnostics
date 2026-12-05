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
    const val B2_ID = "d27dt-b2-900044-candidate-v1"
    const val TRAINING="https://ppt-online.org/362214"
    const val SCANDOC="https://scandoc.online/last/0/70/9/1?lng=en"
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

    // SsangYongTool Rexton 2.7 C2I (900044), with candidate offset CtrlByte - 6.
    private val b2Fields = listOf(
        B2Field(1, "Выключатель сцепления", 816),
        B2Field(2, "Выключатель стоп-сигнала", 817),
        B2Field(3, "Контрольный выключатель тормоза", 818),
        B2Field(4, "Выключатель тормоза", 819),
        B2Field(5, "Кондиционер · сигнал B2[5]", 820),
        B2Field(6, "Кондиционер · сигнал B2[6]", 821),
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
        B2Field(22, "Статус B2[22] · назначение открыто", 834),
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
                5, 6 -> "В 900044 B2[5] — выключатель, B2[6] — сигнал давления. HobDrive указывает обратный порядок. В новом архиве оба байта нулевые."
                13, 23 -> "В новом архиве все значения нулевые, в том числе в ближайшем кадре к одной прокрутке. Нужна запись холодного запуска и независимый сигнал."
                14, 15 -> "В архиве предполагаемые реле PTC переключались по отдельности и вместе. Значение 01 встречалось при ОЖ 51–65 °C."
                22 -> "В новом архиве 2532/2541 совпадений с ближайшим B0[22]. Названия в профилях расходятся с подписью Scan-100."
                24 -> "Четыре подъёма в одной записи, возвраты к нулю после очистки DTC. Требуется независимая запись лампы."
                else -> "Название по профилю Rexton 2.7 C2I. Полярность состояния на машине не проверена."
            }
            val empiricallySupported = field.offset in setOf(2, 3, 4, 14, 15)
            KwpFieldCandidate(
                id = "b2_state_${field.offset}", title = field.title, request = request,
                byteOffset = field.offset, raw = listOf(raw), value = null, unit = null, formula = null,
                sourceLine = field.sourceLine, status = "RAW_BYTE_ONLY", roleCandidate = "SWITCH_OR_OUTPUT_CANDIDATE",
                interpretationNote = evidence, supportingSources = listOf(B2_EVIDENCE, KwpObservedProfile.EVIDENCE),
                confidence = when {
                    field.offset == 24 -> MeasurementConfidence.HIGH_CONFIDENCE
                    empiricallySupported -> MeasurementConfidence.EMPIRICALLY_SUPPORTED
                    else -> MeasurementConfidence.HYPOTHESIS
                }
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
        val research = KwpResearchProfile.fields(request, data)
        if(request==LegacyKwpCommand.BLOCK_B0)return research + listOf(pedal(4),pedal(5),pedal(6),
            scalar("pressure_b0_3","Давление во впуске B0[3] · кандидат",3,.01,"бар","data[3] / 100",927,
                "ABSOLUTE_PRESSURE_SENSOR_CANDIDATE","Учебная таблица SsangYong, слайд 55: давление во впуске абсолютное. Связь с этим байтом и калибровка на машине ещё не подтверждены; атмосферное давление не вычитается."),
            scalar("barometer_b0_10","Барометр B0[10] · по таблице",10,.01,"бар","data[10] / 100",935,
                "ATMOSPHERIC_PRESSURE_CANDIDATE","Кандидат атмосферного давления по определению источника. Независимый замер на машине отсутствует."))
        val fields=listOf(pedal(1),
            scalar("pressure_b1_7","Расчётное давление B1[7] · кандидат",7,.01,"бар","data[7] / 100",929,
                "CALCULATED_ABSOLUTE_PRESSURE_CANDIDATE","SsangYong, слайд 55: давление с пометкой MAP описано как расчётное абсолютное. Это ещё не доказывает, что данный байт является заданием наддува; отдельным датчиком его не считаем."),
            scalar("boost_duty_b1_11","Клапан наддува B1[11] · по таблице",11,.39176,"%","data[11] * 0.39176",930,
                "TURBO_VALVE_DUTY_CANDIDATE","Кандидат скважности управления, а не давления и не положения клапана. Вид турбокомпрессора по этому полю не определяется."),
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
        return research+fields+balance+(0..4).map { n ->
            val i=35+n*2;val bytes=data.subList(i,i+2)
            KwpFieldCandidate("b1_word_${n+1}","Слово ${n+1} хвоста B1 · "+if(n<4)"кандидат MDP"else"назначение не установлено",request.wire,i,bytes,null,null,null,
                if(n<4)979+n else null,"RAW_ONLY_BYTE_ORDER_UNCONFIRMED",bytes[0]*256+bytes[1],bytes[1]*256+bytes[0],
                roleCandidate=if(n<4)"MDP_COUNT_CANDIDATE_POSITION_NOT_CYLINDER"else"UNASSIGNED_TAIL_WORD",
                interpretationNote="Номер слова — позиция в B1, а не номер цилиндра. Порядок ScanDoc и профиля Rexton 900044: 1–2–4–5–3. HobDrive указывает 1–2–3–4–5. На машине привязка требует сверки. Оба порядка байтов сохранены; порог готовности обучения не установлен.",
                supportingSources=listOf(SCANDOC))
        }
    }
}
