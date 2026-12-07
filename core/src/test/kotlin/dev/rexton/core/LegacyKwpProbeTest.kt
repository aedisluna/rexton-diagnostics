package dev.rexton.core

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LegacyKwpProbeTest {
    private fun frames(): List<Pair<String,String>> = javaClass.getResourceAsStream("/replays/vgate-kwp-frames.tsv")!!.bufferedReader().use { it.readLines() }.filterNot { it.startsWith("#") || it.isBlank() }.map { it.substringBefore('\t') to it.substringAfter('\t') }
    private fun frame(key: String) = frames().first { it.first==key }.second
    private fun reply(c: ElmRequest, text: String) = ElmReply(c,text,ElmText.status(text),1,1)
    private fun answer(c: ElmRequest): String = when(c) {
        Command.RESET -> "ELM327 v2.3"
        LegacyKwpCommand.FAST_INIT -> "BUS INIT: OK"
        LegacyKwpCommand.SESSION -> frame("SESSION")
        LegacyKwpCommand.TESTER_PRESENT -> frame("PRESENT")
        LegacyKwpCommand.BLOCK_B0 -> frame("B0")
        LegacyKwpCommand.BLOCK_B1 -> frame("B1")
        else -> "OK"
    }
    @Test fun suppliedPositiveFramesHaveKnownLengthsAndSource() {
        for ((key,expected) in listOf("B0" to 28,"B1" to 45)) {
            val p=ObdParser.parse(frame(key),5)
            assertTrue(p.issues.toString(),p.issues.isEmpty())
            assertEquals("10",p.messages.single().ecu)
            assertEquals(expected,p.messages.single().payload.drop(2).size)
        }
    }
    @Test fun suppliedTruncatedFramesNeverBecomeValidData() {
        val bad=frames().filter { it.first=="TRUNCATED" };assertEquals(4,bad.size)
        for((_,raw) in bad) { val p=ObdParser.parse(raw,5);assertTrue(p.messages.isEmpty());assertTrue(p.issues.isNotEmpty()) }
    }
    @Test fun explicitProfileUsesObservedSequenceAndReadsTwoBlocks() = runTest {
        val sent=mutableListOf<String>();val seen=mutableListOf<KwpBlock>()
        val result=LegacyKwpProbe(query={c->sent+=c.wire;reply(c,answer(c))},onBlock={seen+=it}).run()
        assertTrue(result.detail,result.ecuResponded)
        assertEquals(listOf("ATZ","ATE0","ATL0","ATH1","ATS0","ATSP5","ATAL","ATSH8110F1","ATST32","ATSW00","ATIB10","ATFI","1081","3E","21B0","21B1"),sent)
        assertEquals(listOf("RAW_RECEIVED","RAW_RECEIVED"),seen.map { it.status })
        assertFalse(sent.any { it in listOf("0100","03","07","0A","04","14","27","2150","21B2") })
    }

    @Test fun optionalB2IsCapturedSeparatelyAndDoesNotDeterminePairReadiness() = runTest {
        val seen = mutableListOf<KwpBlock>()
        val engine = ElmEngine(ElmSimulator(backgroundScope, ElmSimulator.Scenario.LEGACY_KWP), backgroundScope)
        try {
            val probe = LegacyKwpProbe({ engine.execute(it) }, { seen += it })
            val initial = probe.run()
            assertTrue(initial.complete)

            val b2 = probe.readB2()
            assertEquals("21B2", b2.reply.command.wire)
            assertEquals("RAW_RECEIVED", b2.status)
            assertEquals(listOf(0x61, 0xB2), b2.messages.single().payload.take(2))
            assertSame(b2, seen.last())
            assertEquals(26, KwpFieldInspector.inspect(b2).size)

            val noData = KwpResponses.parse(reply(LegacyKwpCommand.BLOCK_B2, "NO DATA"))
            assertEquals("NO_DATA", noData.status)
            for (optional in listOf(b2, noData)) {
                val resumed = initial.copy(blocks = seen.take(2) + optional)
                assertTrue(resumed.complete)
                assertTrue(resumed.singleResponseEligible)
            }
            assertEquals(listOf("21B0", "21B1"), probe.readCycle().blocks.map { it.reply.command.wire })
        } finally {
            engine.close()
        }
    }

    @Test fun selectedBlocksAreTheOnlyReadsDuringInitPollingAndRecovery() = runTest {
        val sent = mutableListOf<ElmRequest>()
        val engine = ElmEngine(ElmSimulator(backgroundScope, ElmSimulator.Scenario.LEGACY_KWP), backgroundScope)
        try {
            val query: suspend (ElmRequest) -> ElmReply = {
                sent += it
                engine.execute(it)
            }
            val probe = LegacyKwpProbe(query)
            val cases = listOf(
                setOf(KwpPollingBlock.B0) to listOf("21B01"),
                setOf(KwpPollingBlock.B1) to listOf("21B11"),
                setOf(KwpPollingBlock.B2) to listOf("21B2"),
                setOf(KwpPollingBlock.B0, KwpPollingBlock.B1) to listOf("21B01", "21B11"),
                setOf(KwpPollingBlock.B0, KwpPollingBlock.B2) to listOf("21B01"),
                setOf(KwpPollingBlock.B1, KwpPollingBlock.B2) to listOf("21B11"),
                KwpPollingBlock.all to listOf("21B01", "21B11")
            )
            for ((selection, expectedFast) in cases) {
                val cycle = KwpPollingBlock.cycle(selection)
                sent.clear()
                val initial = probe.run(cycle)
                assertTrue(initial.detail, initial.complete)
                assertEquals(expectedFast.map { it.take(4) }, sent.filter { it.wire.startsWith("21") }.map { it.wire })

                sent.clear()
                assertTrue(probe.readCycle(KwpPollingMode.FAST, cycle).complete)
                assertEquals(expectedFast, sent.map { it.wire })

                sent.clear()
                val recovered = KwpPollRecovery(listOf(0)).run(
                    query, KwpPollingMode.FAST, { true }, {}, {}, requested = cycle
                )
                assertTrue(recovered?.complete == true)
                assertEquals(listOf("3E") + expectedFast, sent.map { it.wire })
            }
        } finally {
            engine.close()
        }
    }

    @Test fun b2KeepsRawBytesOfUnknownLengthsWithoutApplyingKnownLayout() {
        fun raw(source: Int, id: Int, dataSize: Int): String {
            val bytes = listOf(0x80 + dataSize + 2, 0xF1, source, 0x61, id) + List(dataSize) { it }
            return (bytes + (bytes.sum() and 255)).joinToString("") { "%02X".format(it) }
        }
        val command = LegacyKwpCommand.BLOCK_B2
        for ((size, expectedFields) in listOf(1 to 1, 3 to 3, 26 to 26, 45 to 45)) {
            val block = KwpResponses.parse(reply(command, raw(0x10, 0xB2, size)))
            assertEquals("RAW_RECEIVED", block.status)
            val fields = KwpFieldInspector.inspect(block)
            assertEquals(expectedFields, fields.size)
            assertTrue(fields.all {
                it.request == "21B2" && it.decoderId == KwpFieldInspector.B2_ID &&
                    it.raw == listOf(it.byteOffset)
            })
            if (size == 26) {
                assertEquals((0..25).toList(), fields.map { it.byteOffset })
            } else {
                assertTrue(fields.all { it.value == null && it.status == "UNRECOGNIZED_LAYOUT" })
            }
        }
        assertEquals("NEGATIVE_RESPONSE", KwpResponses.parse(reply(command, "83F1107F213155")).status)
        for (invalid in listOf(raw(0x11, 0xB2, 1), frame("B1"), raw(0x10, 0xB2, 1).dropLast(2) + "00")) {
            assertEquals("UNVERIFIED_RESPONSE", KwpResponses.parse(reply(command, invalid)).status)
        }
    }
    @Test fun busInitFailureStopsBeforeSessionAndReads() = runTest {
        val sent=mutableListOf<String>()
        val result=LegacyKwpProbe({c->sent+=c.wire;reply(c,if(c==LegacyKwpCommand.FAST_INIT) "BUS INIT: ERROR" else answer(c))}).run()
        assertFalse(result.ecuResponded);assertEquals("ATFI",sent.last());assertTrue(result.blocks.isEmpty())
    }
    @Test fun wrongSessionOrUnexpectedSourceNeverUnlocksReads() = runTest {
        for(raw in listOf("82F110508255", "82F111508155", "7F1012", "OK")) {
            val sent=mutableListOf<String>()
            val r=LegacyKwpProbe({c->sent+=c.wire;reply(c,if(c==LegacyKwpCommand.SESSION) raw else answer(c))}).run()
            assertFalse(r.ecuResponded);assertEquals("1081",sent.last())
        }
    }
    @Test fun stoppedProbeDoesNotIssueNextCommand() = runTest {
        val sent=mutableListOf<String>()
        val r=LegacyKwpProbe({c->sent+=c.wire;reply(c,answer(c))}).run { sent.lastOrNull()=="1081" }
        assertEquals("1081",sent.last());assertFalse(r.ecuResponded)
    }
    @Test fun noB0OrConflictingB0DoesNotIssueB1() = runTest {
        val invalid=listOf("NO DATA",frame("B0")+"\r"+frame("B1"),frame("B0").dropLast(4),frame("B0").dropLast(2),frame("B0").dropLast(2)+"00")
        for(raw in invalid) {
            val sent=mutableListOf<String>()
            val r=LegacyKwpProbe({c->sent+=c.wire;reply(c,if(c==LegacyKwpCommand.BLOCK_B0) raw else answer(c))}).run()
            assertFalse(raw,r.ecuResponded);assertEquals("21B0",sent.last());assertEquals(1,r.blocks.size)
        }
    }
    @Test fun recordedKwpResponsesPassThroughRealQueueAndFramer() = runTest {
        val incoming=Channel<ByteArray>(Channel.UNLIMITED)
        val events=mutableListOf<WireEvent>()
        val transport=object:ElmTransport {
            override val name="RECORDED KWP; NOT A VEHICLE"
            override val incoming=incoming.receiveAsFlow()
            override suspend fun write(bytes: ByteArray) {
                val wire=bytes.toString(Charsets.US_ASCII).trim()
                val c=(Command.entries+LegacyKwpCommand.entries).first{it.wire==wire}
                backgroundScope.launch {
                    for(chunk in (answer(c)+"\r>").toByteArray().toList().chunked(7)) { delay(8);incoming.send(chunk.toByteArray()) }
                }
            }
            override fun close(){incoming.close()}
        }
        val engine=ElmEngine(transport,backgroundScope,{events+=it})
        val r=LegacyKwpProbe({engine.execute(it)}).run()
        assertTrue(r.detail,r.ecuResponded)
        assertEquals(listOf(28,45),r.blocks.map{it.messages.single().payload.size-2})
        assertTrue(events.any{it.direction=="RX" && it.bytes.isNotEmpty()})
        engine.close()
    }
    @Test fun simulatorNeedsExplicitProfileAndCanReturnToStandard() = runTest {
        for(scenario in listOf(ElmSimulator.Scenario.LEGACY_KWP,ElmSimulator.Scenario.VGATE_UNREACHABLE)) {
            val e=ElmEngine(ElmSimulator(backgroundScope,scenario),backgroundScope)
            assertEquals(ReplyStatus.VEHICLE_UNREACHABLE,e.execute(Command.SUPPORTED_00).status)
            val r=LegacyKwpProbe({e.execute(it)}).run()
            assertEquals(scenario==ElmSimulator.Scenario.LEGACY_KWP,r.ecuResponded)
            e.execute(Command.RESET);e.execute(Command.AUTO_PROTOCOL)
            assertEquals(ReplyStatus.VEHICLE_UNREACHABLE,e.execute(Command.SUPPORTED_00).status)
            assertNull(ElmText.protocolNumber(e.execute(Command.PROTOCOL_NUMBER).body))
            e.close()
        }
    }
    @Test fun stopAfterB0KeepsPartialResultAndQueueUsable() = runTest {
        val engine=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.LEGACY_KWP),backgroundScope)
        var stop=false
        val result=LegacyKwpProbe({engine.execute(it)},{stop=true}).run { stop }
        assertTrue(result.ecuResponded);assertEquals(1,result.blocks.size)
        assertEquals("21B0",result.blocks.single().reply.command.wire)
        assertEquals(ReplyStatus.OK,engine.execute(Command.RESET).status)
        engine.close()
    }

}
