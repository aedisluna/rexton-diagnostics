package dev.rexton.core
// Offline fixture. Excluded from the APK distributed to the vehicle owner.

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

class ElmSimulator(private val scope: CoroutineScope, private val scenario: Scenario = Scenario.NORMAL) : ElmTransport {
    enum class Scenario { NORMAL, NO_DATA, TIMEOUT, STOPPED_ONCE, KLINE, INVENTORY, VGATE_UNREACHABLE, LEGACY_KWP, LEGACY_KWP_STOPPED, LEGACY_KWP_MOVING, LEGACY_KWP_NO_DATA_ONCE, LEGACY_KWP_OFFLINE, COLD_START }
    private val channel = Channel<ByteArray>(Channel.UNLIMITED)
    override val incoming = channel.receiveAsFlow()
    override val name = "СИМУЛЯТОР · ${scenario.name}"
    private var requests = 0
    private var legacyProtocol=false
    private var legacyHeader=false
    private var legacyInitialized=false
    private var legacySession=false
    private var legacySamples=0
    private var dtcCleared=false
    private var faultInjected=false
    private var ecuOffline=false
    private val jobs = mutableListOf<Job>()
    override suspend fun write(bytes: ByteArray) {
        val command = bytes.toString(Charsets.US_ASCII).trim()
        if (scenario == Scenario.TIMEOUT) return
        val body = when {
            scenario == Scenario.STOPPED_ONCE && requests++ == 0 -> "STOPPED"
            command == "ATZ" -> { legacyProtocol=false;legacyHeader=false;legacyInitialized=false;legacySession=false;legacySamples=0;"ELM327 SIMULATOR 1.0" }
            command == "ATI" -> "ELM327 SIMULATOR 1.0"
            command == "AT@1" -> "Rexton Diagnostics Simulator"
            scenario in listOf(Scenario.COLD_START,Scenario.VGATE_UNREACHABLE,Scenario.LEGACY_KWP,Scenario.LEGACY_KWP_STOPPED,Scenario.LEGACY_KWP_MOVING,Scenario.LEGACY_KWP_NO_DATA_ONCE,Scenario.LEGACY_KWP_OFFLINE) -> legacyReply(command)
            command == "ATDP" -> if (scenario == Scenario.KLINE) "ISO 14230-4 KWP (FAST INIT)" else "ISO 15765-4 (CAN 11/500)"
            command == "ATDPN" -> if (scenario == Scenario.KLINE) "A5" else "A6"
            command.startsWith("AT") -> "OK"
            scenario == Scenario.NO_DATA -> "NO DATA"
            scenario == Scenario.INVENTORY -> inventoryReply(command)
            scenario == Scenario.KLINE -> {
                val p = when (command) { "0100" -> "410008380001"; "0120" -> "412000000001"; "0140" -> "414000000000"; "010C" -> "410C0C80"; "010D" -> "410D00"; "0105" -> "41055A"; "010B" -> "410B64"; "03" -> "43010200000000"; "07" -> "47000000000000"; "0A" -> return channel.send("NO DATA\r>".toByteArray()); else -> "" }
                val prefix = "%02X".format(0x80 or (p.length/2)) + "F110" + p
                prefix + "%02X".format(prefix.chunked(2).sumOf { it.toInt(16) } and 255)
            }
            else -> when (command) {
                "0100" -> "SEARCHING...\r7E806410008380001\r7E906410000100000"
                "0120" -> "7E806412000000001"
                "0140" -> "7E806414000000000"
                "010C" -> "7E804410C0C80\r7E904410C0C80"
                "010D" -> "7E803410D00"
                "0105" -> "7E80341055A"
                "010B" -> "7E803410B64"
                "03" -> "7E80443010102"
                "07" -> "7E8024700"
                "0A" -> "NO DATA"
                else -> "?"
            }
        }
        jobs += scope.launch {
            val reply = (body + "\r>").toByteArray()
            for (part in reply.toList().chunked(7)) { delay(8); channel.send(part.toByteArray()) }
        }
    }

    private fun legacyReply(command: String): String {
        fun kwp(payload: List<Int>): String {
            val bytes=listOf(0x80 or payload.size,0xF1,0x10)+payload
            return (bytes+listOf(bytes.sum() and 255)).joinToString(""){"%02X".format(it)}
        }
        if(scenario in listOf(Scenario.LEGACY_KWP_NO_DATA_ONCE,Scenario.LEGACY_KWP_OFFLINE) && !faultInjected && legacySamples>=10 && command in listOf("21B0","21B01")) {
            faultInjected=true
            if(scenario==Scenario.LEGACY_KWP_OFFLINE){ecuOffline=true;legacySession=false}
            return "NO DATA"
        }
        if(ecuOffline && command in listOf("3E","1081","21B0","21B01","21B1","21B11","21B2","1802FF00"))return "NO DATA"
        if(ecuOffline && command=="ATFI")return "BUS INIT: ERROR"
        if(scenario==Scenario.COLD_START && legacySession) {
            fun measurement(pid: Int, vararg data: Int)=kwp(listOf(0x41,pid)+data.toList())
            fun word(pid: Int, value: Int)=measurement(pid,value shr 8,value and 255)
            when(command) {
                "0100" -> return measurement(0,0x08,0x10,0,1)
                "0120" -> return measurement(0x20,0x20,0,0,1)
                "0140" -> return measurement(0x40,0x40,0,0,0)
                "0105" -> return measurement(5,34)
                "010C" -> return word(0x0C,if(legacySamples<=5)0 else if(legacySamples<=12)650+legacySamples%3 else 3041+legacySamples%5)
                "0123" -> return word(0x23,if(legacySamples<=5)0 else 3100+legacySamples%7)
                "0142" -> return word(0x42,if(legacySamples in 6..11)9600 else 12500)
                "0159" -> return "NO DATA"
            }
        }
        return when(command) {
            "ATSP0" -> {legacyProtocol=false;legacyInitialized=false;legacySession=false;"OK"}
            "ATSP5" -> {legacyProtocol=true;"OK"}
            "ATSH8110F1" -> {legacyHeader=true;"OK"}
            "ATDP" -> if(legacyProtocol)"ISO 14230-4 KWP (FAST INIT)"else"AUTO"
            "ATDPN" -> if(legacyProtocol)"5"else"A0"
            "ATFI" -> {legacyInitialized=scenario in listOf(Scenario.COLD_START,Scenario.LEGACY_KWP,Scenario.LEGACY_KWP_STOPPED,Scenario.LEGACY_KWP_MOVING,Scenario.LEGACY_KWP_NO_DATA_ONCE,Scenario.LEGACY_KWP_OFFLINE) && legacyProtocol && legacyHeader;if(legacyInitialized)"BUS INIT: OK"else"BUS INIT: ERROR"}
            "1081" -> if(legacyInitialized){legacySession=true;kwp(listOf(0x50,0x81))}else"BUS INIT: ERROR"
            "3E" -> if(legacySession)kwp(listOf(0x7E))else"BUS INIT: ERROR"
            "1802FF00" -> if(legacySession) { if(dtcCleared)kwp(listOf(0x58,0)) else kwp(listOf(0x58,2,0x01,0x02,0x60,0x01,0x33,0x60)) } else "BUS INIT: ERROR"
            "14FF00" -> if(legacySession && scenario in listOf(Scenario.LEGACY_KWP_STOPPED,Scenario.LEGACY_KWP_MOVING,Scenario.LEGACY_KWP_NO_DATA_ONCE,Scenario.LEGACY_KWP_OFFLINE)) { dtcCleared=true;List(3){kwp(listOf(0x7F,0x14,0x78))}.plus(kwp(listOf(0x54,0xFF,0))).joinToString("\r") } else kwp(listOf(0x7F,0x14,0x22))
            "140000" -> if (legacySession && dtcCleared) {
                kwp(listOf(0x7F, 0x14, 0x78)) + "\r" + kwp(listOf(0x54, 0x00, 0x00))
            } else kwp(listOf(0x7F, 0x14, 0x22))
            "21B0", "21B01" -> if(legacySession){
                val data=MutableList(28){0};data[1]=65;data[12]=70+(legacySamples%10);data[14]=60;data[18]=136;data[21]=if(scenario==Scenario.LEGACY_KWP_MOVING)40 else 0
                if(scenario==Scenario.COLD_START) {
                    data[12]=44
                    data[18]=if(legacySamples in 5..10)96 else 125
                }
                kwp(listOf(0x61,0xB0)+data)
            }else"BUS INIT: ERROR"
            "21B1", "21B11" -> if(legacySession){
                val data=MutableList(45){0};data[3]=if(scenario==Scenario.LEGACY_KWP_STOPPED)0 else 25+(legacySamples%3);data[9]=25+(legacySamples%5);data[4]=90+(legacySamples%3)
                if(scenario==Scenario.COLD_START) {
                    data[3]=when(legacySamples){in 0..4->0;in 5..10->5;11->6;else->24}
                    data[9]=if(data[3]==0)25 else 33
                }
                legacySamples++
                kwp(listOf(0x61,0xB1)+data)
            }else"BUS INIT: ERROR"
            "21B2" -> if (legacySession) kwp(listOf(0x61, 0xB2) + List(26) { (it + legacySamples) % 2 }) else "BUS INIT: ERROR"
            "2140" -> if (legacySession) kwp(listOf(0x61, 0x40) +
                "71361222727028061709FDSW000000000".map(Char::code) + listOf(0, 0, 0)) else "NO DATA"
            "1A80" -> if (legacySession) kwp(listOf(0x5A, 0x80) +
                "TESTREXTN00000001HCC74A02".map(Char::code) + listOf(0x26, 0x12, 0x06)) else "NO DATA"
            "21DF" -> if (legacySession) kwp(listOf(0x61, 0xDF) + List(47) { it }) else "NO DATA"
            "1A81", "1A90", "1A91", "1A9A" -> if (legacySession) kwp(listOf(0x7F, 0x1A, 0x31)) else "NO DATA"
            "21B3" -> if (legacySession) kwp(listOf(0x61, 0xB3, 0x12, 0x34)) else "NO DATA"
            "21B4" -> "NO DATA"
            else -> when {
                command.startsWith("AT") -> "OK"
                legacySession && command.length == 4 && command.startsWith("21") &&
                    command.drop(2).toIntOrNull(16) != null -> kwp(listOf(0x7F, 0x21, 0x31))
                else -> "SEARCHING...\rUNABLE TO CONNECT"
            }
        }
    }
    private fun inventoryReply(command: String): String {
        val engine = mapOf(0 to setOf(5,11,12,13,31,32),32 to setOf(47,64),64 to setOf(66,96),96 to setOf(97,128),128 to setOf(129,160),160 to setOf(161,192),192 to setOf(193,224),224 to setOf(225,255))
        val other = mapOf(0 to setOf(12,31,32),32 to setOf(33))
        fun can(ecu: String, payload: List<Int>): String {
            fun hex(bytes: List<Int>) = bytes.joinToString("") { "%02X".format(it) }
            if(payload.size<=7)return ecu+"%02X".format(payload.size)+hex(payload)
            val frames=mutableListOf(ecu+hex(listOf(0x10 or (payload.size shr 8),payload.size and 255)+payload.take(6)))
            payload.drop(6).chunked(7).forEachIndexed { i, chunk -> frames+=ecu+hex(listOf(0x20 or ((i+1) and 15))+chunk) }
            return frames.joinToString("\r")
        }
        if(!command.matches(Regex("01[0-9A-F]{2}")))return "?"
        val pid=command.drop(2).toInt(16)
        if(PidBitmap.isBitmap(pid)) {
            fun bitmap(base: Int,pids: Set<Int>): List<Int> {
                var bits=0L;pids.forEach { bits=bits or (1L shl (32-(it-base))) }
                return listOf(0x41,base)+(3 downTo 0).map { ((bits shr (it*8)) and 255).toInt() }
            }
            val replies=mutableListOf<String>()
            engine[pid]?.let{replies+=can("7E8",bitmap(pid,it))}
            other[pid]?.let{replies+=can("7E9",bitmap(pid,it))}
            return replies.joinToString("\r").ifEmpty{"NO DATA"}
        }
        return when(pid) {
            5 -> can("7E8",listOf(0x41,5,90))
            11 -> can("7E8",listOf(0x41,11,100))
            12 -> can("7E8",listOf(0x41,12,12,128))+"\r"+can("7E9",listOf(0x41,12,16,0))
            13 -> can("7E8",listOf(0x41,13,0))
            31 -> can("7E8",listOf(0x41,31,1,44))+"\r"+can("7E9",listOf(0x7F,1,0x12))
            33 -> "NO DATA"
            47 -> can("7E8",listOf(0x41,47,128))
            66 -> can("7E8",listOf(0x41,66,0x36,0xB0))+"\r"+can("7E9",listOf(0x41,66,0x33,0xCC))
            97 -> can("7E8",listOf(0x41,97))
            129 -> can("7E8",listOf(0x41,129)+(0..17))
            161 -> can("7E8",listOf(0x7F,1,0x12))
            193 -> can("7E8",listOf(0x41,193,1,2))
            225 -> can("7E8",listOf(0x41,225,254))
            255 -> can("7E8",listOf(0x41,255,127))
            else -> "NO DATA"
        }
    }
    override fun close() { jobs.forEach { it.cancel() }; channel.close() }
}
