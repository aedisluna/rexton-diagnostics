package dev.rexton.core

/** Research values: source semantics do not establish byte applicability or physical calibration. */
data class KwpFieldCandidate(val id:String,val title:String,val request:String,val byteOffset:Int,val raw:List<Int>,
    val value:Double?,val unit:String?,val formula:String?,val sourceLine:Int?,val status:String,
    val bigEndian:Int?=null,val littleEndian:Int?=null,val roleCandidate:String="UNASSIGNED",
    val interpretationNote:String?=null,val supportingSources:List<String> = emptyList(),
    val byteOffsets:List<Int> = raw.indices.map{byteOffset+it}) {
    val sourceUrl:String? get()=sourceLine?.let{KwpFieldInspector.tableSource(it)}
    val sources:List<String> get()=(listOfNotNull(sourceUrl)+supportingSources).distinct()
}
object KwpFieldInspector {
    const val ID="d27dt-b0-b1-research-v2"
    const val TRAINING="https://ppt-online.org/362214"
    const val SCANDOC="https://scandoc.online/last/0/70/9/1?lng=en"
    fun tableSource(line:Int)="https://github.com/youngqqcn/SsangYongTool/blob/77ab25a82af3f062914d07a7c2dc72e5b83c2dc5/txt/DS_Info.txt#L$line"
    fun inspect(block:KwpBlock):List<KwpFieldCandidate> {
        val request=KwpResponses.baseCommand(block.reply.command) ?: return emptyList()
        if(block.status!="RAW_RECEIVED")return emptyList()
        val verified=KwpResponses.parse(block.reply)
        if(verified.status!="RAW_RECEIVED")return emptyList()
        val data=verified.messages.firstOrNull()?.payload?.drop(2) ?: return emptyList()
        if(data.size!=if(request==LegacyKwpCommand.BLOCK_B0)28 else 45)return emptyList()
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
        if(request==LegacyKwpCommand.BLOCK_B0)return listOf(pedal(4),pedal(5),pedal(6),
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
        return fields+balance+(0..4).map { n ->
            val i=35+n*2;val bytes=data.subList(i,i+2)
            KwpFieldCandidate("b1_word_${n+1}","Слово ${n+1} хвоста B1 · "+if(n<4)"кандидат MDP"else"назначение не установлено",request.wire,i,bytes,null,null,null,
                if(n<4)979+n else null,"RAW_ONLY_BYTE_ORDER_UNCONFIRMED",bytes[0]*256+bytes[1],bytes[1]*256+bytes[0],
                roleCandidate=if(n<4)"MDP_COUNT_CANDIDATE_POSITION_NOT_CYLINDER"else"UNASSIGNED_TAIL_WORD",
                interpretationNote="Номер слова — позиция в B1, а не номер цилиндра. В ScanDoc список MDP идёт 1–2–4–5–3, но смещения не опубликованы; открытая таблица связывает первые четыре позиции с 1–2–3–4. Ни один порядок не подтверждён для этой машины. Оба порядка байтов сохранены; порог готовности обучения не установлен.",
                supportingSources=listOf(SCANDOC))
        }
    }
}
