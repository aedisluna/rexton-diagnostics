package dev.rexton.core

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Test
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
class InventoryTest {
    private fun bitmap(ecu:String?,base:Int,pids:Set<Int>):ObdMessage {
        var bits=0L;pids.forEach{bits=bits or (1L shl (32-(it-base)))}
        return ObdMessage(ecu,listOf(0x41,base)+(3 downTo 0).map{((bits shr (it*8)) and 255).toInt()},"")
    }
    @Test fun plannerRequiresPerEcuContinuationAndAdvertisedPid(){
        val p=PidInventoryPlan();assertThrows(IllegalArgumentException::class.java){p.bitmapRequest(32)}
        assertTrue(p.observe(bitmap("7E8",0,setOf(12,32)),0))
        assertTrue(p.observe(bitmap("7E9",0,setOf(13)),0))
        assertEquals("0120",p.bitmapRequest(32).wire)
        assertFalse(p.observe(bitmap("7E9",32,setOf(47)),32))
        assertTrue(p.observe(bitmap("7E8",32,setOf(47)),32))
        assertEquals(listOf(12,13,47),p.advertisedPids());assertEquals(setOf("7E8"),p.advertisedEcus(47))
        assertEquals("012F",p.pidRequest(47).wire)
        assertThrows(IllegalArgumentException::class.java){p.pidRequest(33)}
        assertThrows(IllegalArgumentException::class.java){p.pidRequest(32)}
        assertThrows(IllegalArgumentException::class.java){p.pidRequest(256)}
        assertTrue(p.discoveryComplete())
    }
    @Test fun completeAllRangesAndNeverWrapBeyondFf(){
        val p=PidInventoryPlan()
        for(base in 0..224 step 32){assertEquals("01%02X".format(base),p.bitmapRequest(base).wire);assertTrue(p.observe(bitmap("10",base,if(base<224)setOf(base+1,base+32)else setOf(225,255)),base))}
        assertEquals("01FF",p.pidRequest(255).wire);assertFalse(p.nextBitmapAfter(224));assertTrue(p.discoveryComplete())
        val invalidPlan=PidInventoryPlan()
        for(base in 0 until 224 step 32)assertTrue(invalidPlan.observe(bitmap("10",base,setOf(base+32)),base))
        val invalid=bitmap("10",224,setOf(256));assertEquals(emptySet<Int>(),PidBitmap.decode(invalid.payload,224))
        assertTrue(invalidPlan.observe(invalid,224));assertFalse(invalidPlan.discoveryComplete())
        assertThrows(IllegalArgumentException::class.java){p.bitmapRequest(256)}
    }
    @Test fun missingContinuationIsExplicitlyIncomplete(){val p=PidInventoryPlan();p.observe(bitmap("10",0,setOf(32)),0);assertFalse(p.discoveryComplete())}
    @Test fun cannotLearnBitmapWithUncertainPayload(){val p=PidInventoryPlan();assertFalse(p.observe(bitmap("10",0,setOf(12)).copy(payloadBoundaryKnown=false),0));assertTrue(p.ranges.isEmpty())}
    @Test fun extendedSimulatorReadsOnceAndPreservesEveryEcuResult()=runTest {
        val sent=mutableListOf<String>();val e=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.INVENTORY),backgroundScope)
        val scanner=PidInventoryScanner(query={sent+=it.wire;e.execute(it)},protocol={6},pauseMs=0)
        val r=scanner.scan()
        assertEquals(InventoryStop.COMPLETE,r.stop);assertTrue(r.supportDiscoveryComplete)
        assertEquals(14,r.attemptedPids);assertEquals(14,r.advertisedPids)
        assertEquals((0..224 step 32).map{"01%02X".format(it)},sent.take(8))
        assertEquals(sent.size,sent.toSet().size);assertTrue(sent.all{it.matches(Regex("01[0-9A-F]{2}"))})
        assertFalse("0101" in sent);assertFalse("21B0" in sent)
        fun row(ecu:String,pid:Int)=r.samples.single{it.ecu==ecu&&it.pid==pid}
        assertEquals(800.0,row("7E8",12).value!!,0.0);assertEquals(1024.0,row("7E9",12).value!!,0.0)
        assertEquals(InventoryStatus.RAW_UNDECODED,row("7E8",47).status);assertNull(row("7E8",47).value)
        assertEquals(InventoryStatus.NO_DATA,row("7E9",33).status)
        assertEquals(InventoryStatus.NEGATIVE_RESPONSE,row("7E9",31).status)
        assertEquals(InventoryStatus.NOT_ADVERTISED_RESPONSE,row("7E9",66).status);assertFalse(row("7E9",66).advertised)
        assertEquals(InventoryStatus.EMPTY_DATA,row("7E8",97).status)
        assertEquals(20,row("7E8",129).messages.single().payload.size)
        assertEquals(listOf(0x41,255,127),row("7E8",255).messages.single().payload)
        e.close()
    }
    @Test fun noDataNeverTriggersBlindReadout()=runTest {
        val sent=mutableListOf<String>();val e=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.NO_DATA),backgroundScope)
        val r=PidInventoryScanner(query={sent+=it.wire;e.execute(it)},protocol={6},pauseMs=0).scan()
        assertEquals(listOf("0100"),sent);assertEquals(InventoryStop.NO_BITMAP,r.stop);assertTrue(r.samples.isEmpty());e.close()
    }
    @Test fun stopWaitsForCurrentReplyAndPreservesPartialInventory()=runTest {
        var stop=false;val sent=mutableListOf<String>();val e=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.INVENTORY),backgroundScope)
        val r=PidInventoryScanner(query={sent+=it.wire;e.execute(it)},protocol={6},event={if(it is InventoryEvent.Sample)stop=true},pauseMs=0).scan{stop}
        assertEquals(InventoryStop.USER_STOP,r.stop);assertEquals(1,r.attemptedPids);assertTrue(r.samples.isNotEmpty());assertEquals("0105",sent.last())
        assertEquals(ReplyStatus.OK,e.execute(Command.IDENTITY).status);e.close()
    }
    @Test fun budgetStopsWithoutLosingAlreadyCollectedMaps()=runTest {
        var clock=0L;val e=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.INVENTORY),backgroundScope)
        val r=PidInventoryScanner(query={val reply=e.execute(it);clock+=1000000;reply},protocol={6},pauseMs=0,budgetMs=1,nanoTime={clock}).scan()
        assertEquals(InventoryStop.TIME_BUDGET,r.stop);assertEquals(2,r.ranges.size);assertEquals(0,r.attemptedPids);e.close()
    }
    @Test fun unknownIso9141DoesNotGuessOneByteLength(){
        val without="486B10412F8000";val result=ObdParser.parse(without,3)
        assertEquals(1,result.messages.size);assertFalse(result.messages.single().payloadBoundaryKnown)
        val text="486B10412F8000";val checksum=text.chunked(2).sumOf{it.toInt(16)} and 255
        val verified=ObdParser.parse(text+"%02X".format(checksum),3)
        assertTrue(verified.messages.single().payloadBoundaryKnown);assertEquals(listOf(0x41,47,128,0),verified.messages.single().payload)
    }
    @Test fun defaultProbeRemainsNarrow(){assertThrows(IllegalStateException::class.java){Command.fromWire("012F")};assertThrows(IllegalStateException::class.java){Command.fromWire("04")}}

    @Test fun conflictingMapsCannotAuthorizeNewRequests(){
        val plan=PidInventoryPlan();assertTrue(plan.observe(bitmap("7E8",0,setOf(12)),0))
        assertFalse(plan.observe(bitmap("7E8",0,setOf(13)),0));assertFalse(plan.observe(bitmap("7E8",0,setOf(13)),0))
        assertTrue(plan.advertisedPids().isEmpty());assertFalse(plan.discoveryComplete())
        assertThrows(IllegalArgumentException::class.java){plan.pidRequest(13)}
    }
    @Test fun shortAndMissingRepliesRemainSeparateByEcu()=runTest {
        var id=0L
        val result=PidInventoryScanner(query={cmd->ElmReply(cmd,if(cmd.wire=="0100")"7E806410000100000\r7E906410000100000"else"7E803410C0C",ReplyStatus.OK,1,++id)},protocol={6},pauseMs=0).scan()
        assertEquals(1,result.attemptedPids)
        val short=result.samples.single{it.ecu=="7E8"};assertEquals(InventoryStatus.SHORT_DATA,short.status);assertNull(short.value);assertEquals("об/мин",short.unit)
        val missing=result.samples.single{it.ecu=="7E9"};assertEquals(InventoryStatus.NO_RESPONSE,missing.status);assertNull(missing.value)
    }
    @Test fun conflictingValuesKeepBothPacketsWithoutChoosingOne()=runTest {
        var id=0L
        val result=PidInventoryScanner(query={cmd->ElmReply(cmd,if(cmd.wire=="0100")"7E806410000000002"else"7E804411F0100\r7E804411F0200",ReplyStatus.OK,1,++id)},protocol={6},pauseMs=0).scan()
        val row=result.samples.single();assertEquals(InventoryStatus.AMBIGUOUS,row.status);assertEquals(2,row.messages.size);assertNull(row.value)
    }
    @Test fun aMissingMapDoesNotPermitJumpingAhead()=runTest {
        var id=0L;val sent=mutableListOf<String>()
        val r=PidInventoryScanner(query={cmd->sent+=cmd.wire;ElmReply(cmd,when(cmd.wire){"0100"->"7E806410000000001\r7E906410000000001";"0120"->"7E806412000020000";else->"NO DATA"},if(cmd.wire=="012F")ReplyStatus.NO_DATA else ReplyStatus.OK,1,++id)},protocol={6},pauseMs=0).scan()
        assertFalse(r.supportDiscoveryComplete);assertEquals(listOf("0100","0120","012F"),sent);assertEquals(InventoryStop.COMPLETE,r.stop)
    }
    @Test fun uncertainDtcPayloadCannotProduceCodes(){
        assertFalse(DtcParser.decode(ObdMessage("10",listOf(0x43,1,0x33),"raw",false),false,"confirmed").valid)
    }

    @Test fun slowEcuDoesNotLeaveAnUnreachableTailByDefault()=runTest {
        var clock=0L;var id=0L
        val r=PidInventoryScanner(query={cmd->clock+=600000000000L;ElmReply(cmd,if(cmd.wire=="0100")"7E806410000000002"else"7E804411F0100",ReplyStatus.OK,1,++id)},protocol={6},pauseMs=0,nanoTime={clock}).scan()
        assertEquals(InventoryStop.COMPLETE,r.stop);assertEquals(1,r.attemptedPids);assertEquals(InventoryStatus.RAW_UNDECODED,r.samples.single().status)
    }
}
