package dev.rexton.core

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class KwpSessionAccessTest {
    private fun frame(vararg payload: Int,ecu: Int=0x10): String {
        val bytes=listOf(0x80 or payload.size,0xF1,ecu)+payload.toList()
        return (bytes+listOf(bytes.sum() and 255)).joinToString(""){"%02X".format(it)}
    }
    private fun reply(body: String,status: ReplyStatus=ReplyStatus.OK)=ElmReply(LegacyKwpCommand.TESTER_PRESENT,body,status,1,1)
    @Test fun liveReadClearAndNextCycleUseOneInitialization()=runTest {
        val wire=mutableListOf<WireEvent>()
        val engine=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.LEGACY_KWP_MOVING),backgroundScope,record={wire+=it})
        try {
            assertTrue(LegacyKwpProbe(query={engine.execute(it)}).run().complete)
            val access=KwpSessionAccess({engine.execute(it)},{error("A live session must not be reset")})
            assertTrue(access.ensure{true})
            assertTrue(KwpDtcService{engine.execute(it)}.read().codes.isNotEmpty())
            assertTrue(access.ensure{true})
            val result=KwpDtcService{engine.execute(it)}.clear(true,{true},{assertTrue(it.valid)})
            assertEquals(KwpClearStatus.VERIFIED_EMPTY,result.status)
            assertTrue(LegacyKwpProbe(query={engine.execute(it)}).readCycle(KwpPollingMode.FAST).complete)
            val tx=wire.filter{it.direction=="TX"}.map{it.bytes.toString(Charsets.US_ASCII).trim()}
            assertEquals(1,tx.count{it=="ATFI"});assertEquals(1,tx.count{it=="ATZ"});assertEquals(1,tx.count{it=="14FF00"})
            assertTrue(tx.indexOf("21B01")>tx.indexOf("14FF00"))
        } finally {engine.close()}
    }
    @Test fun explicitClearRejectionKeepsTheSessionReadable()=runTest {
        val engine=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.LEGACY_KWP),backgroundScope)
        try {
            assertTrue(LegacyKwpProbe(query={engine.execute(it)}).run().complete)
            assertTrue(KwpSessionAccess({engine.execute(it)},{error("unexpected init")}).ensure{true})
            assertEquals(KwpClearStatus.REJECTED,KwpDtcService{engine.execute(it)}.clear(true,{true},{}).status)
            assertTrue(LegacyKwpProbe(query={engine.execute(it)}).readCycle().complete)
        } finally {engine.close()}
    }
    @Test fun invalidHealthRepliesAllowOnlyOneExplicitRecovery()=runTest {
        val responses=listOf(reply("NO DATA",ReplyStatus.NO_DATA),reply(frame(0x7E,ecu=0x11)),reply(frame(0x7E).dropLast(2)+"01"),reply(frame(0x7F,0x3E,0x12)),reply("7E"))
        for(response in responses) {
            var queries=0;var initializations=0
            val access=KwpSessionAccess({assertEquals(LegacyKwpCommand.TESTER_PRESENT,it);queries++;response},{initializations++;true})
            assertTrue(access.ensure{true});assertEquals(1,queries);assertEquals(1,initializations)
        }
    }
    @Test fun unsuccessfulRecoveryDoesNotLoop()=runTest {
        var initializations=0
        assertFalse(KwpSessionAccess({reply("NO DATA",ReplyStatus.NO_DATA)},{initializations++;false}).ensure{true})
        assertEquals(1,initializations)
    }
    @Test fun timeoutDoesNotAttemptResetOnUnsynchronisedTransport()=runTest {
        var initializations=0
        val access=KwpSessionAccess({throw IOException("prompt lost")},{initializations++;true})
        try{access.ensure{true};fail("Must propagate transport failure")}catch(_:IOException){}
        assertEquals(0,initializations)
    }
    @Test fun cancellationDoesNotAttemptRecovery()=runTest {
        var initializations=0
        try{KwpSessionAccess({throw CancellationException("cancelled")},{initializations++;true}).ensure{true};fail("Must propagate cancellation")}catch(_:CancellationException){}
        assertEquals(0,initializations)
    }
    @Test fun disconnectedOwnerBeforeHealthSendsNothing()=runTest {
        assertFalse(KwpSessionAccess({error("query forbidden")},{error("init forbidden")}).ensure{false})
    }
    @Test fun replacedOwnerAfterHealthDoesNotInitializeOrContinue()=runTest {
        var current=true
        val access=KwpSessionAccess({current=false;reply(frame(0x7E))},{error("init forbidden")})
        assertFalse(access.ensure{current})
    }
    @Test fun replacedOwnerDuringRecoveryRemainsUnavailable()=runTest {
        var current=true
        val access=KwpSessionAccess({reply("NO DATA",ReplyStatus.NO_DATA)},{current=false;true})
        assertFalse(access.ensure{current})
    }
}
