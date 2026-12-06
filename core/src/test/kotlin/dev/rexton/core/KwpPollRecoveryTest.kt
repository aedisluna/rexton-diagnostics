package dev.rexton.core

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class KwpPollRecoveryTest {
    @Test fun warmSessionRestoresBothBlocksWithoutResetOrClear()=runTest {
        val wire=mutableListOf<WireEvent>()
        val engine=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.LEGACY_KWP_NO_DATA_ONCE),backgroundScope,record={wire+=it})
        try {
            val probe=LegacyKwpProbe({engine.execute(it)})
            assertTrue(probe.run().complete)
            var missing=probe.readCycle(KwpPollingMode.FAST)
            repeat(15){if(missing.complete)missing=probe.readCycle(KwpPollingMode.FAST)}
            assertTrue(KwpPollRecovery.eligible(missing))
            val attempts=mutableListOf<Int>()
            val recovered=KwpPollRecovery(listOf(1,3,8)).run({engine.execute(it)},KwpPollingMode.FAST,{true},{attempts+=it},{})
            assertTrue(recovered?.complete==true);assertEquals(listOf(1),attempts)
            assertTrue(probe.readCycle(KwpPollingMode.FAST).complete)
            val tx=wire.filter{it.direction=="TX"}.map{it.bytes.toString(Charsets.US_ASCII).trim()}
            assertEquals(1,tx.count{it=="ATZ"});assertEquals(1,tx.count{it=="ATFI"});assertFalse(tx.contains("14FF00"))
        } finally {engine.close()}
    }
    @Test fun poweredOffEcuStopsAfterThreeAttempts()=runTest {
        val wire=mutableListOf<WireEvent>()
        val engine=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.LEGACY_KWP_OFFLINE),backgroundScope,record={wire+=it})
        try {
            val probe=LegacyKwpProbe({engine.execute(it)})
            assertTrue(probe.run().complete)
            var missing=probe.readCycle()
            repeat(15){if(missing.complete)missing=probe.readCycle()}
            assertTrue(KwpPollRecovery.eligible(missing))
            val attempts=mutableListOf<Int>()
            assertNull(KwpPollRecovery(listOf(1,3,8)).run({engine.execute(it)},KwpPollingMode.FAST,{true},{attempts+=it},{}))
            assertEquals(listOf(1,2,3),attempts)
            assertFalse(wire.any{it.direction=="TX" && it.bytes.toString(Charsets.US_ASCII).trim()=="14FF00"})
        } finally {engine.close()}
    }
    @Test fun fieldLogExhaustsKwpRecoveryBeforeTheSeparateBleDisconnect() = runTest {
        // Field archive 2026-12-02, 18:50:39–18:54:15 Moscow time.
        val init = listOf(
            "ATZ" to "ELM327 v2.3",
            "ATE0" to "OK",
            "ATL0" to "OK",
            "ATH1" to "OK",
            "ATS0" to "OK",
            "ATSP5" to "OK",
            "ATAL" to "OK",
            "ATSH8110F1" to "OK",
            "ATST32" to "OK",
            "ATSW00" to "OK",
            "ATIB10" to "OK",
            "ATFI" to "BUS INIT: ERROR"
        )
        val exchanges = ArrayDeque(listOf("21B11" to "NO DATA", "3E" to "NO DATA") + init + init + init)
        suspend fun query(request: ElmRequest): ElmReply {
            val (command, response) = exchanges.removeFirst()
            assertEquals(command, request.wire)
            return ElmReply(request, response, ElmText.status(response), 1, 1)
        }

        val noData = KwpResponses.parse(query(LegacyKwpCommand.BLOCK_B1_ONE_REPLY))
        assertTrue(KwpPollRecovery.eligible(KwpProbeReport(false, noData.status, listOf(noData))))
        val attempts = mutableListOf<Int>()
        val report = KwpPollRecovery().run(::query, KwpPollingMode.FAST, { true }, attempts::add, {})
        assertNull(report)
        assertEquals(listOf(1, 2, 3), attempts)
        assertTrue(exchanges.isEmpty())

        // The later Android disconnect is an input here; this does not emulate GATT.
        val gattFailures = ArrayDeque(listOf(133, 147, 147))
        val failedAttempts = mutableListOf<Int>()
        val connected = ConnectionRecovery().run(
            allowed = { true },
            attempt = { throw IOException("GATT status=${gattFailures.removeFirst()}") },
            failed = { attempt, _ -> failedAttempts += attempt }
        )
        assertFalse(connected)
        assertEquals(listOf(1, 2, 3), failedAttempts)
        assertTrue(gattFailures.isEmpty())
    }

    @Test fun fieldShutdownDiffersFromNoDataWhileRunning() {
        val records = javaClass.getResourceAsStream("/kwp/shutdown-field-dec06.tsv")!!.bufferedReader().use {
            it.readLines().map { row -> row.split('\t') }
        }
        val blocks = records.take(3).mapIndexed { i, row ->
            val command = LegacyKwpCommand.entries.single { it.wire == row[1] }
            KwpResponses.parse(ElmReply(command, row[3], ElmText.status(row[3]), 1, i.toLong()))
        }
        assertEquals(EngineStateCandidate.RUNNING, KwpResearchProfile.state(blocks[0]))
        assertEquals(EngineStateCandidate.STOPPED, KwpResearchProfile.state(blocks[1]))
        val report = KwpProbeReport(false, "NO DATA", listOf(blocks[2]))
        assertTrue(KwpPollRecovery.eligible(report))
        assertTrue(KwpPollRecovery.possibleKeyOff(report, records[2][0].toLong() * 1_000_000))
        assertFalse(KwpPollRecovery.possibleKeyOff(report, null))
        assertFalse(KwpPollRecovery.possibleKeyOff(report, 2_000_000_000L))
        assertEquals(ReplyStatus.VEHICLE_UNREACHABLE, ElmText.status(records[3][3]))
    }

    @Test fun pauseDuringBackoffSendsNothing()=runTest {
        var allowed=true
        backgroundScope.launch { kotlinx.coroutines.delay(1);allowed=false }
        assertNull(KwpPollRecovery(listOf(10)).run({error("query forbidden")},KwpPollingMode.FAST,{allowed},{error("attempt forbidden")},{}))
    }
    @Test fun timeoutNeverSendsAnInitializationOnUnsynchronisedElm()=runTest {
        val sent=mutableListOf<ElmRequest>()
        try {
            KwpPollRecovery(listOf(1,3,8)).run({sent+=it;throw IOException("prompt lost")},KwpPollingMode.FAST,{true},{},{})
            fail("Transport failure must escape")
        } catch(_:IOException){}
        assertEquals(listOf(LegacyKwpCommand.TESTER_PRESENT),sent)
    }
    @Test fun coroutineCancellationIsNotRetried()=runTest {
        var calls=0
        try {KwpPollRecovery(listOf(1,3,8)).run({calls++;throw CancellationException()},KwpPollingMode.FAST,{true},{},{});fail("cancelled")}
        catch(_:CancellationException){}
        assertEquals(1,calls)
    }
    @Test fun failedWarmReadFallsBackToKnownInit()=runTest {
        val engine=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.LEGACY_KWP),backgroundScope)
        try {
            assertTrue(LegacyKwpProbe({engine.execute(it)}).run().complete)
            var blocked=true
            val attempts=mutableListOf<Int>()
            val result=KwpPollRecovery(listOf(1,3,8)).run({request->
                if(request==Command.RESET)blocked=false
                if(blocked && request==LegacyKwpCommand.BLOCK_B0_ONE_REPLY)ElmReply(request,"NO DATA",ReplyStatus.NO_DATA,100,1)else engine.execute(request)
            },KwpPollingMode.FAST,{true},{attempts+=it},{})
            assertTrue(result?.complete==true);assertEquals(listOf(1,2),attempts)
        } finally{engine.close()}
    }
    @Test fun changedLayoutStopsWithoutTryingAnotherProfile()=runTest {
        val engine=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.LEGACY_KWP),backgroundScope)
        try {
            assertTrue(LegacyKwpProbe({engine.execute(it)}).run().complete)
            val attempts=mutableListOf<Int>();var resets=0
            val result=KwpPollRecovery(listOf(1,3,8)).run({request->
                if(request==Command.RESET)resets++
                if(request==LegacyKwpCommand.BLOCK_B0_ONE_REPLY) {
                    val bytes=listOf(0x9F,0xF1,0x10,0x61,0xB0)+List(29){0}
                    ElmReply(request,(bytes+(bytes.sum() and 255)).joinToString(""){"%02X".format(it)},ReplyStatus.OK,1,1)
                } else engine.execute(request)
            },KwpPollingMode.FAST,{true},{attempts+=it},{})
            assertNull(result);assertEquals(listOf(1),attempts);assertEquals(0,resets)
        } finally{engine.close()}
    }

}
