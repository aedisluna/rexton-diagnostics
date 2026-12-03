package dev.rexton.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class StartPidTest {
    private fun kwp(vararg payload: Int): String {
        val frame=listOf(0x80+payload.size,0xF1,0x10)+payload.toList()
        return (frame+(frame.sum() and 255)).joinToString(""){"%02X".format(it)}
    }

    private fun reply(request: StartPidRequest,body: String): ElmReply =
        ElmReply(request,body,ElmText.status(body),1,1)

    private fun interpret(pid: Int,raw: String): StartPidResult {
        val request=StartPidRequest(pid)
        return StartPidDiscovery.interpret(request,reply(request,raw),5,"10")
    }

    @Test fun zeroAndFractionalRpmAreValid() {
        val zero=interpret(0x0C,kwp(0x41,0x0C,0,0))
        assertEquals(PidEvidence.SUPPORTED,zero.evidence)
        assertEquals(0.0,zero.value!!,0.0)
        val rpm=interpret(0x0C,kwp(0x41,0x0C,2,0x81))
        assertEquals(160.25,rpm.value!!,0.0)
        assertEquals(listOf(0x41,0x0C,2,0x81),rpm.message!!.payload)
    }

    @Test fun noDataAndDifferentNegativeResponsesStayDistinct() {
        assertEquals(PidEvidence.NO_DATA,interpret(0x23,"NO DATA").evidence)
        assertEquals(PidEvidence.UNSUPPORTED,interpret(0x23,kwp(0x7F,1,0x12)).evidence)
        assertEquals(PidEvidence.NEGATIVE_RESPONSE,interpret(0x23,kwp(0x7F,1,0x22)).evidence)
        assertEquals(PidEvidence.SESSION_INCOMPATIBLE,interpret(0x23,kwp(0x7F,1,0x7F)).evidence)
        assertEquals(PidEvidence.INVALID_RESPONSE,interpret(0x23,kwp(0x7F,0x21,0x12)).evidence)
    }

    @Test fun mode01ServiceRejectionStopsDiscoveryAndLeavesOemReadable() = runTest {
        val engine = ElmEngine(ElmSimulator(backgroundScope, ElmSimulator.Scenario.LEGACY_KWP), backgroundScope)
        try {
            val reader = LegacyKwpProbe(engine::execute)
            assertTrue(reader.run().complete)
            val requested = mutableListOf<String>()
            val observed = mutableListOf<StartPidResult>()
            val results = StartPidDiscovery.run("10", { 5 }, { request ->
                requested += request.wire
                reply(request, kwp(0x7F, 0x01, 0x11))
            }, observed = observed::add)

            assertEquals(listOf("0100"), requested)
            assertEquals(PidEvidence.SESSION_INCOMPATIBLE, observed.first().evidence)
            assertEquals(listOf(0x7F, 0x01, 0x11), observed.first().message!!.payload)
            assertTrue(results.all { it.evidence == PidEvidence.SESSION_INCOMPATIBLE && it.reply == null })
            assertTrue(KwpPollRecovery.recognized(reader.readCycle(KwpPollingMode.FAST)))
        } finally {
            engine.close()
        }
    }

    @Test fun shortWrongAndCorruptFramesCannotSupplyValues() {
        val good=kwp(0x41,0x23,4,0)
        for(raw in listOf(good.dropLast(2),good.dropLast(2)+"00",kwp(0x41,0x23,4),kwp(0x41,0x59,4,0),
            good+"\r"+kwp(0x41,0x23,0,0))) {
            val result=interpret(0x23,raw)
            assertEquals(raw,PidEvidence.INVALID_RESPONSE,result.evidence)
            assertNull(result.value)
        }
    }

    @Test fun missingBitmapStillPermitsOnlyFourDirectReads() = runTest {
        val sent=mutableListOf<String>()
        val rows=StartPidDiscovery.run("10",{5},{r ->
            sent+=r.wire
            reply(r,if(r.pid==0x0C)kwp(0x41,0x0C,0,0)else"NO DATA")
        })
        assertEquals(listOf("0100","010C","0123","0159","0142"),sent)
        assertEquals(PidEvidence.SUPPORTED,rows.first{it.pid==0x0C}.evidence)
        assertEquals(PidEvidence.UNKNOWN,rows.first{it.pid==0x05}.evidence)
    }

    @Test fun partialMapDoesNotProveUnsupportedHigherPids() = runTest {
        val observed=mutableListOf<StartPidResult>()
        val rows=StartPidDiscovery.run("10",{5},{r ->
            reply(r,when(r.pid) {
                0 -> kwp(0x41,0,8,0,0,1)
                0x20 -> kwp(0x41,0x20,0)
                5 -> kwp(0x41,5,40)
                else -> "NO DATA"
            })
        },observed=observed::add)
        assertEquals(PidEvidence.INVALID_RESPONSE,observed.first{it.pid==0x20}.evidence)
        assertFalse(observed.any{it.pid==0x40})
        assertEquals(PidEvidence.SUPPORTED,rows.first{it.pid==5}.evidence)
        assertEquals(PidEvidence.UNSUPPORTED,rows.first{it.pid==0x0F}.evidence)
        assertEquals(PidEvidence.UNKNOWN,rows.first{it.pid==0x49}.evidence)
        assertEquals(PidEvidence.NO_DATA,rows.first{it.pid==0x23}.evidence)
    }

    @Test fun absenceOfPromptStopsDiscoveryAndPreventsAnotherWrite() = runTest {
        val wire=mutableListOf<WireEvent>()
        val engine=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.TIMEOUT),backgroundScope,
            record=wire::add,timeoutOverrideMs=25,resyncMs=25)
        val observed=mutableListOf<StartPidResult>()
        try {
            StartPidDiscovery.run("10",{5},engine::execute,observed=observed::add)
            assertEquals(PidEvidence.TIMEOUT,observed.first().evidence)
            assertTrue(observed.first().transportOutOfSync)
            assertNull(observed.first().reply?.timing?.receivedAt)
            assertTrue(observed.drop(1).all{it.evidence==PidEvidence.UNKNOWN})
            assertTrue(runCatching{engine.execute(LegacyKwpCommand.BLOCK_B0)}.isFailure)
            assertEquals(1,wire.count{it.direction=="TX"})
        } finally {engine.close()}
    }

    @Test fun latePromptIsLoggedAsTimeoutAndKeepsElmInSync() = runTest {
        val bytes=Channel<ByteArray>(Channel.UNLIMITED)
        val transport=object:ElmTransport {
            override val incoming=bytes.receiveAsFlow()
            override val name="Late prompt fixture"
            override suspend fun write(command: ByteArray) {
                val late=command.toString(Charsets.US_ASCII).trim()=="010C"
                backgroundScope.launch {
                    if(late)delay(40)
                    bytes.send((if(late)kwp(0x41,0x0C,0,0)+"\r>"else"OK\r>").toByteArray())
                }
            }
            override fun close() { bytes.close() }
        }
        val engine=ElmEngine(transport,backgroundScope,timeoutOverrideMs=25,resyncMs=50)
        try {
            val request=StartPidRequest(0x0C)
            val timedOut=engine.execute(request)
            assertEquals(ReplyStatus.TIMEOUT,timedOut.status)
            assertNotNull(timedOut.timing?.durationMs)
            assertFalse(StartPidDiscovery.interpret(request,timedOut,5,"10").transportOutOfSync)
            assertEquals("OK",engine.execute(Command.IDENTITY).body)
        } finally {engine.close()}
    }

    @Test fun coldSimulatorReadsOptionalPidsAndReturnsToOemWithoutReset() = runTest {
        val wire=mutableListOf<WireEvent>()
        val engine=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.COLD_START),backgroundScope,wire::add)
        val reader=LegacyKwpProbe(engine::execute)
        try {
            assertTrue(reader.run().complete)
            val rows=StartPidDiscovery.run("10",{5},engine::execute)
            val zero=rows.first{it.pid==0x23}
            assertEquals(0.0,zero.value!!,0.0)
            assertEquals(PidEvidence.NO_DATA,rows.first{it.pid==0x59}.evidence)
            val cycle=reader.readCycle(KwpPollingMode.FAST)
            assertTrue(KwpPollRecovery.recognized(cycle))
            val readings=LegacyKwpDecoder.decode(cycle.blocks.last().reply,"fixture")
            assertEquals(250.0,readings.first{it.metric.id=="rail_pressure"}.value!!,0.0)
            assertTrue(readings.none{it.metric.id.startsWith("fuelRailPressure")})
            val timing=zero.reply!!.timing!!
            assertEquals(timing.sentAt,wire.single{it.commandId==zero.reply.commandId && it.direction=="TX"}.timestamp)
            assertEquals(timing.receivedAt,wire.last{it.commandId==zero.reply.commandId && it.direction=="RX"}.timestamp)
            val commands=wire.filter{it.direction=="TX"}.map{it.bytes.toString(Charsets.US_ASCII).trim()}
            assertEquals(listOf("21B01","21B11"),commands.takeLast(2))
            assertEquals(1,commands.count{it=="ATFI"})
        } finally {engine.close()}
    }
}
