package dev.rexton.core

import kotlinx.coroutines.CancellationException

/** Fixed ECU 10 commands observed in the supplied vehicle trace, not a profile-script interpreter. */
enum class KwpDtcCommand(override val wire: String, override val timeoutMs: Long,
    override val retryable: Boolean, override val responsePendingService: Int) : ElmRequest {
    READ("1802FF00",7000,true,0x18),
    CLEAR("14FF00",15000,false,0x14)
}

data class KwpDtcRead(val reply: ElmReply, val status: String, val codes: List<Dtc>,
    val frames: List<ObdMessage>, val detail: String) {
    val valid: Boolean get() = status == "LIST_RECEIVED"
}
data class KwpClearAck(val acknowledged: Boolean, val rejected: Boolean, val detail: String)
enum class KwpClearStatus { NOT_ALLOWED, PRE_READ_FAILED, NO_CODES, REJECTED, OUTCOME_UNKNOWN,
    VERIFIED_EMPTY, ACKNOWLEDGED_CODES_PRESENT, READBACK_UNCONFIRMED }
data class KwpClearResult(val status: KwpClearStatus, val before: KwpDtcRead? = null,
    val acknowledgement: ElmReply? = null, val after: KwpDtcRead? = null, val detail: String)
data class KwpClearConditions(val stationaryConfirmed: Boolean, val engineStoppedConfirmed: Boolean,
    val rpm: Double?, val speed: Double?) {
    val allowed: Boolean get() = stationaryConfirmed && engineStoppedConfirmed && rpm == 0.0 && speed == 0.0
}

object KwpDtcParser {
    private fun verified(m: ObdMessage): Boolean = KwpResponses.fromTarget(m) && (m.rawHex.take(2).toInt(16) and 0xC0)==0x80
    fun pendingOnly(body: String, service: Int): Boolean {
        val p=ObdParser.parse(body,5)
        return p.issues.isEmpty() && p.messages.isNotEmpty() && p.messages.all {
            verified(it) && it.payload == listOf(0x7F,service,0x78)
        }
    }
    fun read(reply: ElmReply): KwpDtcRead {
        fun fail(status: String, text: String, frames: List<ObdMessage> = emptyList()) = KwpDtcRead(reply,status,emptyList(),frames,text)
        if(reply.command != KwpDtcCommand.READ)return fail("UNEXPECTED_COMMAND","Не тот запрос DTC")
        if(reply.status != ReplyStatus.OK)return fail(reply.status.name,"Список DTC не получен: ${reply.status}")
        val p=ObdParser.parse(reply.body,5)
        if(p.issues.isNotEmpty() || p.messages.isEmpty() || p.messages.any{!verified(it)})
            return fail("UNVERIFIED_RESPONSE","Неполный кадр, адрес или checksum DTC не подтверждены",p.messages)
        val terminal=p.messages.filterNot{it.payload==listOf(0x7F,0x18,0x78)}
        if(terminal.isEmpty())return fail("PENDING_WITHOUT_FINAL","ECU ещё выполняет запрос; окончательного списка нет",p.messages)
        val negative=terminal.filter{it.payload.firstOrNull()==0x7F}
        if(negative.isNotEmpty())return fail("NEGATIVE_RESPONSE","Отрицательный ответ: "+negative.joinToString("; "){it.payload.joinToString(""){b->"%02X".format(b)}},p.messages)
        if(terminal.any{it.payload==listOf(0x58,0)} && terminal.any{it.payload!=listOf(0x58,0)})return fail("CONFLICTING_LIST","Одновременно получены пустой и непустой списки",p.messages)
        val codes=mutableListOf<Dtc>()
        for(message in terminal.distinctBy{it.rawHex}) {
            val d=message.payload
            if(d.size<2 || d[0]!=0x58 || d.size!=2+d[1]*3)return fail("UNRECOGNIZED_LAYOUT","Неверное количество или длина записей DTC",p.messages)
            for(record in d.drop(2).chunked(3)) {
                val (a,b,status)=record
                if(a==0 && b==0)return fail("UNRECOGNIZED_LAYOUT","Нулевой код внутри объявленного списка DTC",p.messages)
                val code="${"PCBU"[a shr 6]}${(a shr 4) and 3}${"%X%02X".format(a and 15,b)}"
                codes+=Dtc(code,"10","kwp-by-status",status)
            }
        }
        if(codes.groupBy{it.code}.any{(_,v)->v.map{it.statusByte}.distinct().size>1})
            return fail("CONFLICTING_STATUS","Один код получен с разными статусами; список не подтверждён",p.messages)
        return KwpDtcRead(reply,"LIST_RECEIVED",codes.distinct(),p.messages,"Получен список ECU 10; биты OEM-статуса пока не интерпретируются")
    }
    fun clear(reply: ElmReply): KwpClearAck {
        if(reply.command!=KwpDtcCommand.CLEAR || reply.status!=ReplyStatus.OK)return KwpClearAck(false,false,"Результат стирания не подтверждён")
        val p=ObdParser.parse(reply.body,5)
        if(p.issues.isNotEmpty() || p.messages.isEmpty() || p.messages.any{!verified(it)})return KwpClearAck(false,false,"Кадр подтверждения не проверен")
        val terminal=p.messages.filterNot{it.payload==listOf(0x7F,0x14,0x78)}
        if(terminal.isEmpty())return KwpClearAck(false,false,"Только ожидание 7F1478; подтверждения стирания нет")
        if(terminal.all{it.payload==listOf(0x54,0xFF,0x00)})return KwpClearAck(true,false,"ECU подтвердил 14FF00; требуется повторное чтение")
        if(terminal.all{it.payload.size==3 && it.payload.take(2)==listOf(0x7F,0x14)})return KwpClearAck(false,true,"ECU отклонил стирание: "+terminal.joinToString("; "){it.payload.joinToString(""){b->"%02X".format(b)}})
        return KwpClearAck(false,false,"Неоднозначный ответ стирания")
    }
}

class KwpDtcService(private val query: suspend (ElmRequest)->ElmReply) {
    suspend fun read(): KwpDtcRead = KwpDtcParser.read(query(KwpDtcCommand.READ))
    suspend fun clear(conditions: KwpClearConditions, stillCurrent: ()->Boolean,
        saveBefore: (KwpDtcRead)->Unit): KwpClearResult {
        if(!conditions.allowed || !stillCurrent())return KwpClearResult(KwpClearStatus.NOT_ALLOWED,detail="Нужны подтверждения остановки, свежие RPM=0 и скорость=0")
        val before=read()
        if(!before.valid)return KwpClearResult(KwpClearStatus.PRE_READ_FAILED,before,detail="Сначала нужен подтверждённый список DTC")
        if(before.codes.isEmpty())return KwpClearResult(KwpClearStatus.NO_CODES,before,detail="В полученном списке нет кодов; команда очистки не отправлена")
        saveBefore(before) // Persistence failure prevents transmission of CLEAR.
        if(!stillCurrent())return KwpClearResult(KwpClearStatus.NOT_ALLOWED,before,detail="Сеанс или подтверждение уже недействительны")
        val reply=try { query(KwpDtcCommand.CLEAR) }
        catch(e:CancellationException){throw e}
        catch(e:Exception){return KwpClearResult(KwpClearStatus.OUTCOME_UNKNOWN,before,detail="Результат стирания неизвестен: ${e.message}. Автоматического повтора нет")}
        val ack=KwpDtcParser.clear(reply)
        if(!ack.acknowledged)return KwpClearResult(if(ack.rejected)KwpClearStatus.REJECTED else KwpClearStatus.OUTCOME_UNKNOWN,before,reply,detail=ack.detail)
        if(!stillCurrent())return KwpClearResult(KwpClearStatus.READBACK_UNCONFIRMED,before,reply,detail="ECU подтвердил команду; сеанс прерван до повторного чтения")
        val after=try { read() } catch(e:CancellationException){throw e} catch(e:Exception){return KwpClearResult(KwpClearStatus.READBACK_UNCONFIRMED,before,reply,detail="Команда подтверждена, повторное чтение не удалось: ${e.message}")}
        val status=when { !after.valid->KwpClearStatus.READBACK_UNCONFIRMED;after.codes.isEmpty()->KwpClearStatus.VERIFIED_EMPTY;else->KwpClearStatus.ACKNOWLEDGED_CODES_PRESENT }
        val detail=when(status) { KwpClearStatus.VERIFIED_EMPTY->"После подтверждённой команды получен пустой список DTC";KwpClearStatus.ACKNOWLEDGED_CODES_PRESENT->"Команда подтверждена; повторное чтение вернуло ${after.codes.size} кодов";else->"Команда подтверждена; результат повторного чтения не подтверждён" }
        return KwpClearResult(status,before,reply,after,detail)
    }
}
