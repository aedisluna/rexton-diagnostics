package dev.rexton.core

import kotlinx.coroutines.delay

// This allowlist is separate from the full advertised-PID inventory.
enum class StartPid(val id: Int, val metricId: String, val title: String, val bytes: Int,
    val unit: String, val formula: String, val scale: Double, val offset: Double = 0.0) {
    RPM(0x0C, "standard_rpm", "Обороты Mode 01", 2, "об/мин", "(256*A+B)/4", .25),
    RAIL_GAUGE(0x23, "fuelRailPressureActual", "Избыточное давление рампы Mode 01", 2, "бар", "(256*A+B)/10", .1),
    RAIL_ABSOLUTE(0x59, "fuelRailPressureActualAbsolute", "Абсолютное давление рампы Mode 01", 2, "бар", "(256*A+B)/10", .1),
    VOLTAGE(0x42, "standard_voltage", "Напряжение ECU Mode 01", 2, "В", "(256*A+B)/1000", .001),
    COOLANT(0x05, "standard_coolant", "Температура ОЖ Mode 01", 1, "°C", "A-40", 1.0, -40.0),
    INTAKE_TEMP(0x0F, "standard_intake_air", "Температура впуска Mode 01", 1, "°C", "A-40", 1.0, -40.0),
    MAP(0x0B, "standard_intake_pressure", "Давление во впуске Mode 01", 1, "кПа", "A", 1.0),
    MAF(0x10, "standard_maf", "Расход воздуха Mode 01", 2, "г/с", "(256*A+B)/100", .01),
    PEDAL_D(0x49, "standard_pedal_d", "Педаль D Mode 01", 1, "%", "A*100/255", 100.0/255),
    PEDAL_E(0x4A, "standard_pedal_e", "Педаль E Mode 01", 1, "%", "A*100/255", 100.0/255);

    fun decode(bytes: List<Int>): Double? = bytes.takeIf { it.size == this.bytes }
        ?.fold(0) { word, byte -> word * 256 + byte }?.let { it * scale + offset }

    companion object { val byId = entries.associateBy { it.id } }
}

class StartPidRequest(val pid: Int, searchingProtocol: Boolean = false) : ElmRequest {
    init { require(pid in listOf(0,0x20,0x40) || pid in StartPid.byId) }
    override val wire = "01%02X".format(pid)
    override val timeoutMs = if(searchingProtocol) 20_000L else 3_500L
    override val responsePendingService = 0x01
}

enum class PidEvidence {
    SUPPORTED, UNSUPPORTED, UNKNOWN, TIMEOUT, NO_DATA, NEGATIVE_RESPONSE, INVALID_RESPONSE, SESSION_INCOMPATIBLE
}

data class StartPidResult(
    val pid: Int, val evidence: PidEvidence, val reply: ElmReply? = null, val message: ObdMessage? = null,
    val value: Double? = null, val advertised: Boolean? = null
) {
    val transportOutOfSync get() = reply?.status == ReplyStatus.TIMEOUT && reply.timing?.receivedNanos == null
}

object StartPidDiscovery {
    fun interpret(request: StartPidRequest, reply: ElmReply, protocol: Int?, ecu: String?): StartPidResult {
        fun result(evidence: PidEvidence, message: ObdMessage? = null, value: Double? = null) =
            StartPidResult(request.pid,evidence,reply,message,value)
        when(reply.status) {
            ReplyStatus.TIMEOUT -> return result(PidEvidence.TIMEOUT)
            ReplyStatus.NO_DATA -> return result(PidEvidence.NO_DATA)
            ReplyStatus.VEHICLE_UNREACHABLE -> return result(PidEvidence.SESSION_INCOMPATIBLE)
            ReplyStatus.OK,ReplyStatus.NEGATIVE_RESPONSE -> Unit
            else -> return result(PidEvidence.INVALID_RESPONSE)
        }
        if(protocol == null) return result(PidEvidence.SESSION_INCOMPATIBLE)
        val parsed=ObdParser.parse(reply.body,protocol)
        val messages=parsed.messages.filter { it.ecu != null && it.payloadBoundaryKnown &&
            (ecu == null || ecu == it.ecu) && (protocol != 5 || ecu != "10" || KwpResponses.fromTarget(it)) }
        val candidates=messages.filter { it.payload.take(2)==listOf(0x41,request.pid) }.distinctBy { it.ecu to it.payload }
        val negative=messages.filter{it.payload.size==3 && it.payload.take(2)==listOf(0x7F,0x01)}.distinctBy { it.ecu to it.payload }
        if(parsed.issues.isNotEmpty() || candidates.size > 1 || (candidates.isNotEmpty() && negative.any{it.payload[2]!=0x78}))
            return result(PidEvidence.INVALID_RESPONSE)
        val message=candidates.singleOrNull()
        if(message==null) {
            val rejection=negative.singleOrNull() ?: return result(PidEvidence.INVALID_RESPONSE)
            val evidence=when(rejection.payload[2]) {
                0x11,0x7E,0x7F -> PidEvidence.SESSION_INCOMPATIBLE
                0x12,0x31 -> PidEvidence.UNSUPPORTED
                else -> PidEvidence.NEGATIVE_RESPONSE
            }
            return result(evidence,rejection)
        }
        if(PidBitmap.isBitmap(request.pid)) {
            return result(if(PidBitmap.decode(message.payload,request.pid)!=null) PidEvidence.SUPPORTED
                else PidEvidence.INVALID_RESPONSE,message)
        }
        val value=StartPid.byId.getValue(request.pid).decode(message.payload.drop(2))
        return result(if(value!=null)PidEvidence.SUPPORTED else PidEvidence.INVALID_RESPONSE,message,value)
    }

    /** At most three bitmap requests and ten known data PIDs. No exhaustive scan or retry. */
    suspend fun run(
        ecu: String?, protocol: () -> Int?, query: suspend (StartPidRequest) -> ElmReply,
        allowed: () -> Boolean = { true }, observed: (StartPidResult) -> Unit = {}
    ): List<StartPidResult> {
        val maps=mutableMapOf<Int,Set<Int>>()
        var target=ecu
        var blocked: PidEvidence?=null
        suspend fun read(pid: Int, advertised: Boolean? = null): StartPidResult {
            if(allowed() && blocked==null)delay(20)
            val result=if(!allowed() || blocked!=null) StartPidResult(pid,blocked ?: PidEvidence.UNKNOWN,advertised=advertised)
            else {
                val request=StartPidRequest(pid,searchingProtocol=protocol()==null && pid==0)
                interpret(request,query(request),protocol(),target).copy(advertised=advertised)
            }
            target=target ?: result.message?.ecu?.takeIf{result.evidence==PidEvidence.SUPPORTED}
            if(result.evidence==PidEvidence.SESSION_INCOMPATIBLE)blocked=PidEvidence.SESSION_INCOMPATIBLE
            if(result.transportOutOfSync)blocked=PidEvidence.UNKNOWN
            observed(result)
            return result
        }
        for(base in listOf(0,0x20,0x40)) {
            if(base!=0 && maps[base-0x20]?.contains(base)!=true)break
            val result=read(base)
            result.message?.let { PidBitmap.decode(it.payload,base) }?.takeIf { result.evidence==PidEvidence.SUPPORTED }
                ?.let { maps[base]=it }
        }
        val direct=setOf(StartPid.RPM,StartPid.RAIL_GAUGE,StartPid.RAIL_ABSOLUTE,StartPid.VOLTAGE)
        return StartPid.entries.map { definition ->
            val advertised=maps[(definition.id-1)/32*32]?.contains(definition.id)
            when {
                blocked!=null || advertised==true || definition in direct -> read(definition.id,advertised)
                else -> StartPidResult(definition.id,if(advertised==false)PidEvidence.UNSUPPORTED else PidEvidence.UNKNOWN,
                    advertised=advertised).also(observed)
            }
        }
    }
}
