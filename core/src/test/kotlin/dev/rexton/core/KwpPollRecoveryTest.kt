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
