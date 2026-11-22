package dev.rexton.core

/** Research values only: names, engineering roles and installed ECU applicability remain unverified. */
data class KwpFieldCandidate(val id:String,val title:String,val request:String,val byteOffset:Int,val raw:List<Int>,
    val value:Double?,val unit:String?,val formula:String?,val sourceLine:Int?,val status:String,
    val bigEndian:Int?=null,val littleEndian:Int?=null) {
    val sourceUrl:String? get()=sourceLine?.let{"https://github.com/youngqqcn/SsangYongTool/blob/77ab25a82af3f062914d07a7c2dc72e5b83c2dc5/txt/DS_Info.txt#L$it"}
}
object KwpFieldInspector {
    fun inspect(block:KwpBlock):List<KwpFieldCandidate> {
        val request=KwpResponses.baseCommand(block.reply.command) ?: return emptyList()
        if(block.status!="RAW_RECEIVED" || request !in listOf(LegacyKwpCommand.BLOCK_B0,LegacyKwpCommand.BLOCK_B1))return emptyList()
        val data=block.messages.firstOrNull()?.payload?.drop(2) ?: return emptyList()
        if(data.size!=if(request==LegacyKwpCommand.BLOCK_B0)28 else 45)return emptyList()
        fun scalar(id:String,title:String,index:Int,scale:Double,unit:String,formula:String,line:Int):KwpFieldCandidate {
            val raw=data[index]
            return KwpFieldCandidate(id,title,request.wire,index,listOf(raw),if(raw==255)null else raw*scale,unit,formula,line,if(raw==255)"UNVERIFIED_RAW_FF"else"HYPOTHESIS_ONLY")
        }
        if(request==LegacyKwpCommand.BLOCK_B0)return listOf(
            scalar("pressure_b0_3","Давление B0[3] · по таблице",3,.01,"бар","data[3] / 100",927),
            scalar("barometer_b0_10","Барометр B0[10] · по таблице",10,.01,"бар","data[10] / 100",935))
        val fields=listOf(
            scalar("pressure_b1_7","Давление B1[7] · по таблице",7,.01,"бар","data[7] / 100",929),
            scalar("boost_duty_b1_11","Клапан наддува B1[11] · по таблице",11,.39176,"%","data[11] * 0.39176",930),
            scalar("injection_b1_2","Подача B1[2] · роль не установлена",2,.5,"мг/цикл","data[2] / 2",943),
            scalar("pilot_b1_19","Пилотная порция B1[19] · по таблице",19,.1,"мг/цикл","data[19] / 10",951),
            scalar("injection_b1_20","Основная порция B1[20] · по таблице",20,.5,"мг/цикл","data[20] / 2",952))
        return fields+(0..4).map { n ->
            val i=35+n*2;val bytes=data.subList(i,i+2)
            KwpFieldCandidate("b1_word_${n+1}",if(n<4)"MDP ${n+1} · назначение по таблице"else"Слово 5 · назначение не установлено",request.wire,i,bytes,null,null,null,if(n<4)979+n else null,"RAW_ONLY_BYTE_ORDER_UNCONFIRMED",bytes[0]*256+bytes[1],bytes[1]*256+bytes[0])
        }
    }
}
