package dev.rexton.core

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

class ElmSimulator(private val scope: CoroutineScope, private val scenario: Scenario = Scenario.NORMAL) : ElmTransport {
    enum class Scenario { NORMAL, NO_DATA, TIMEOUT, STOPPED_ONCE, KLINE }
    private val channel = Channel<ByteArray>(Channel.UNLIMITED)
    override val incoming = channel.receiveAsFlow()
    override val name = "СИМУЛЯТОР · ${scenario.name}"
    private var requests = 0
    private val jobs = mutableListOf<Job>()
    override suspend fun write(bytes: ByteArray) {
        val command = bytes.toString(Charsets.US_ASCII).trim()
        if (scenario == Scenario.TIMEOUT) return
        val body = when {
            scenario == Scenario.STOPPED_ONCE && requests++ == 0 -> "STOPPED"
            command == "ATZ" || command == "ATI" -> "ELM327 SIMULATOR 1.0"
            command == "AT@1" -> "Rexton Diagnostics Simulator"
            command == "ATDP" -> if (scenario == Scenario.KLINE) "ISO 14230-4 KWP (FAST INIT)" else "ISO 15765-4 (CAN 11/500)"
            command == "ATDPN" -> if (scenario == Scenario.KLINE) "A5" else "A6"
            command.startsWith("AT") -> "OK"
            scenario == Scenario.NO_DATA -> "NO DATA"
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
    override fun close() { jobs.forEach { it.cancel() }; channel.close() }
}
