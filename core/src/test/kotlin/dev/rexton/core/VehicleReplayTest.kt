package dev.rexton.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Every imported fixture is discovered automatically; no manually maintained test list. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class VehicleReplayTest(private val fixture: String) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun recordings(): List<Array<String>> =
            VehicleReplayTest::class.java.getResourceAsStream("/replays/index.tsv")!!
                .bufferedReader().use { it.readLines() }.filter { it.isNotBlank() }
                .map { arrayOf(it.substringBefore('\t')) }
    }
    private fun recording() = ElmRecording.parse(javaClass.getResourceAsStream("/replays/$fixture")!!.bufferedReader().use { it.readText() })

    @Test fun originalRepliesPassThroughRealEngineWithOriginalTiming() = runTest {
        val data = recording()
        val transport = RecordedElmTransport(backgroundScope, data)
        val engine = ElmEngine(transport, backgroundScope)
        try {
            for (exchange in data.exchanges) {
                val reply = engine.execute(exchange.request)
                assertEquals(exchange.request.wire, exchange.status, reply.status)
                assertEquals(exchange.request.wire, exchange.body, reply.body)
                assertEquals(1, reply.attempt)
            }
            transport.requireExhausted()
        } finally { engine.close() }
    }

    @Test fun currentProbeAndInventoryConsumeRecordedSequenceEvenWithByteFragments() = runTest {
        val data = recording()
        val transport = RecordedElmTransport(backgroundScope, data, splitBytes = 1)
        val engine = ElmEngine(transport, backgroundScope)
        suspend fun query(request: ElmRequest): ElmReply {
            val reply = engine.execute(request)
            return reply
        }
        try {
            when (data.kind) {
                "kwp" -> {
                    val report = LegacyKwpProbe({ query(it) }).run()
                    assertTrue(report.detail, report.ecuResponded)
                    assertEquals(listOf("RAW_RECEIVED", "RAW_RECEIVED"), report.blocks.map { it.status })
                    assertEquals(listOf(28, 45), report.blocks.map { it.messages.single().payload.size - 2 })
                    assertTrue(report.blocks.all { it.messages.single().ecu == "10" && it.issues.isEmpty() })
                    assertTrue(query(Command.PROTOCOL).body.contains("KWP"))
                    assertEquals(5, ElmText.protocolNumber(query(Command.PROTOCOL_NUMBER).body))
                    val mode=if(data.exchanges.any{it.request==LegacyKwpCommand.BLOCK_B0_ONE_REPLY})KwpPollingMode.FAST else KwpPollingMode.SLOW
                    while(!transport.exhausted) {
                        val cycle=LegacyKwpProbe({query(it)}).readCycle(mode)
                        assertTrue(cycle.detail,cycle.complete)
                        val readings=cycle.blocks.flatMap{LegacyKwpDecoder.decode(it.reply,"replay")}
                        assertEquals(8,readings.size)
                        assertTrue(readings.all{it.value!=null && it.status=="CANDIDATE_VALUE"})
                    }
                }
                "inventory" -> {
                    val report = PidInventoryScanner(query = { request ->
                        val reply = query(request)
                        if (request.wire == "0100") {
                            query(Command.PROTOCOL)
                            assertNull(ElmText.protocolNumber(query(Command.PROTOCOL_NUMBER).body))
                        }
                        reply
                    }, protocol = { null }).scan()
                    assertEquals(InventoryStop.NO_BITMAP, report.stop)
                    assertTrue(report.samples.isEmpty())
                    assertFalse(report.supportDiscoveryComplete)
                }
                else -> {
                    for (exchange in data.exchanges) {
                        val reply = query(exchange.request)
                        assertEquals(exchange.status, reply.status)
                        if (exchange.request.wire == "0100" && exchange.status == ReplyStatus.VEHICLE_UNREACHABLE) {
                            assertEquals(ReplyStatus.VEHICLE_UNREACHABLE, reply.status)
                            assertTrue(ObdParser.parse(reply.body, null).messages.isEmpty())
                        }
                    }
                }
            }
            transport.requireExhausted()
        } finally { engine.close() }
    }
}
