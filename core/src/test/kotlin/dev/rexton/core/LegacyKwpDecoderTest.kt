package dev.rexton.core

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import org.junit.Assert.*
import org.junit.Test

class LegacyKwpDecoderTest {
    private fun rows()=javaClass.getResourceAsStream("/replays/vgate-kwp-field.tsv")!!.bufferedReader().use{it.readLines()}.filterNot{it.startsWith("#")||it.isBlank()}.map{it.substringBefore('\t') to it.substringAfter('\t')}
    private fun reply(cmd:String,body:String)=ElmReply(LegacyKwpCommand.entries.single{it.wire==cmd},body,ElmText.status(body),1,10)
    private fun frame(data:List<Int>,id:Int=0xB0,source:Int=0x10,target:Int=0xF1):String {
        val bytes=listOf(0x80 or (data.size+2),target,source,0x61,id)+data
        return (bytes+listOf(bytes.sum() and 255)).joinToString(""){"%02X".format(it)}
    }
    @Test fun fourUserSnapshotsHaveExpectedCandidateCalculations() {
        val expected=listOf(listOf(768.0,0.0,20.0,11.0,16.0,13.6,250.0,86.0),listOf(800.0,0.0,21.0,11.0,16.0,13.4,250.0,88.0),listOf(800.0,0.0,26.0,10.0,14.0,13.6,250.0,76.0),listOf(800.0,0.0,27.0,10.0,13.0,13.6,250.0,76.0))
        rows().chunked(2).forEachIndexed { i,pair ->
            val values=pair.flatMap{(cmd,raw)->LegacyKwpDecoder.decode(reply(cmd,raw),"fixture-time")}.associateBy{it.metric.id}
            LegacyKwpDecoder.metrics.forEachIndexed { j,metric ->
                val v=values.getValue(metric.id)
                assertEquals(expected[i][j],v.value!!,0.000001)
                assertEquals("CANDIDATE_VALUE",v.status);assertEquals("10",v.ecu)
                assertEquals("fixture-time",v.updated);assertNotNull(v.rawHex);assertNotNull(v.rawByte)
                assertEquals(2,v.metric.sources.size)
            }
        }
    }
    @Test fun validZeroAndNegativeTemperatureAreNotMissing() {
        val b0=LegacyKwpDecoder.decode(reply("21B0",frame(List(28){0})),"t").associateBy{it.metric.id}
        assertEquals(0.0,b0.getValue("speed").value!!,0.0)
        assertEquals(-50.0,b0.getValue("coolant").value!!,0.0)
        assertEquals(0.0,LegacyKwpDecoder.decode(reply("21B1",frame(List(45){0},0xB1)),"t").single{it.metric.id=="rpm"}.value!!,0.0)
    }
    @Test fun ffIsLeftUnverifiedWithoutInventingSentinelMeaning() {
        val data=List(28){60}.toMutableList();data[12]=255
        val values=LegacyKwpDecoder.decode(reply("21B0",frame(data)),"t")
        val temp=values.single{it.metric.id=="coolant"}
        assertNull(temp.value);assertEquals(255,temp.rawByte);assertEquals("UNVERIFIED_RAW_FF",temp.status)
        assertNotNull(values.single{it.metric.id=="fuel"}.value)
    }
    @Test fun differentCompleteLayoutDoesNotReuseKnownOffsets() {
        for(size in listOf(27,29,40)) {
            val values=LegacyKwpDecoder.decode(reply("21B0",frame(List(size){80})),"t")
            assertEquals(5,values.size);assertTrue(values.all{it.value==null && it.status=="UNRECOGNIZED_LAYOUT" && it.rawHex!=null})
        }
    }
    @Test fun invalidFramesAndWrongEcuNeverYieldNumbers() {
        val good=rows().first().second
        for(raw in listOf(good.dropLast(2),good.dropLast(2)+"00",frame(List(28){80},source=0x11),frame(List(28){80},target=0xF2),frame(List(28){80},id=0xB1),"61B0"+"00".repeat(28))) {
            val values=LegacyKwpDecoder.decode(reply("21B0",raw),"t")
            assertTrue(raw,values.isNotEmpty() && values.all{it.value==null})
        }
    }
    @Test fun noDataAndNegativeResponseDoNotBecomeZeros() {
        for(raw in listOf("NO DATA","SEARCHING...\rUNABLE TO CONNECT","83F1107F211135","?")) {
            assertTrue(LegacyKwpDecoder.decode(reply("21B0",raw),"t").all{it.value==null && it.status!="CANDIDATE_VALUE"})
        }
    }
    @Test fun conflictingRepliesAreRejectedAndIdenticalDuplicatesAgree() {
        val a=frame(List(28){70});val b=frame(List(28){71})
        assertTrue(LegacyKwpDecoder.decode(reply("21B0",a+"\r"+b),"t").all{it.value==null})
        assertTrue(LegacyKwpDecoder.decode(reply("21B0",a+"\r"+a),"t").all{it.value!=null})
    }
    @Test fun malformedFrameCannotCrashValidation() {
        assertFalse(KwpResponses.fromTarget(ObdMessage("10",listOf(0x61,0xB0),"XXF110NOTHEX")))
    }
    @Test fun pollingCyclesOnlyReadB0B1AndStopBetweenCommands() = runTest {
        val data=rows().take(2).toMap();val sent=mutableListOf<String>()
        val reader=LegacyKwpProbe({c->sent+=c.wire;reply(c.wire,data.getValue(c.wire))})
        assertTrue(reader.readCycle().complete);assertTrue(reader.readCycle().complete)
        assertEquals(listOf("21B0","21B1","21B0","21B1"),sent)
        sent.clear();val partial=reader.readCycle{sent.isNotEmpty()}
        assertTrue(partial.ecuResponded);assertFalse(partial.complete);assertEquals(listOf("21B0"),sent)
    }
    @Test fun stopDuringCommandSpacingSendsNoExtraRequest() = runTest {
        var stopped=false
        val reader=LegacyKwpProbe({error("No request is permitted after stopping during spacing")})
        launch { delay(10);stopped=true }
        val result=reader.readCycle{stopped}
        assertFalse(result.complete);assertTrue(result.blocks.isEmpty())
    }

    @Test fun simulatorRunsRepeatedDecodedCyclesThroughTheRealElmQueue() = runTest {
        val wire=mutableListOf<WireEvent>()
        val engine=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.LEGACY_KWP),backgroundScope,{wire+=it})
        try {
            val reader=LegacyKwpProbe({engine.execute(it)})
            val first=reader.run();assertTrue(first.complete)
            val firstValues=first.blocks.flatMap{LegacyKwpDecoder.decode(it.reply,"first")}.associateBy{it.metric.id}
            assertEquals(800.0,firstValues.getValue("rpm").value!!,0.0)
            assertEquals(20.0,firstValues.getValue("coolant").value!!,0.0)
            assertEquals(13.6,firstValues.getValue("voltage").value!!,0.0)
            assertEquals(250.0,firstValues.getValue("rail_pressure").value!!,0.0)
            assertEquals(80.0,firstValues.getValue("calculated_torque").value!!,0.0)
            val next=reader.readCycle(KwpPollingMode.FAST);assertTrue(next.complete)
            val nextValues=next.blocks.flatMap{LegacyKwpDecoder.decode(it.reply,"next")}.associateBy{it.metric.id}
            assertEquals(832.0,nextValues.getValue("rpm").value!!,0.0)
            assertEquals(21.0,nextValues.getValue("coolant").value!!,0.0)
            assertEquals(0.0,nextValues.getValue("speed").value!!,0.0)
            assertEquals(260.0,nextValues.getValue("rail_pressure").value!!,0.0)
            assertEquals(82.0,nextValues.getValue("calculated_torque").value!!,0.0)
            val tx=wire.filter{it.direction=="TX"}.map{it.bytes.toString(Charsets.US_ASCII).trim()}
            assertEquals(listOf("21B01","21B11"),tx.takeLast(2))
            assertEquals(1,tx.count{it=="ATFI"})
        } finally {engine.close()}
    }

    @Test fun newB1MetricsPreserveZeroNegativeUnknownAndInvalidValues() {
        val data=MutableList(45){0};data[4]=50
        fun values()=LegacyKwpDecoder.decode(reply("21B1",frame(data,0xB1)),"t").associateBy{it.metric.id}
        assertEquals(0.0,values().getValue("rail_pressure").value!!,0.0)
        assertEquals(0.0,values().getValue("calculated_torque").value!!,0.0)
        data[4]=49
        assertEquals(-2.0,values().getValue("calculated_torque").value!!,0.0)
        data[4]=0
        assertEquals(-100.0,values().getValue("calculated_torque").value!!,0.0)
        data[9]=255;data[4]=255
        for(id in listOf("rail_pressure","calculated_torque")) {
            assertNull(values().getValue(id).value)
            assertEquals(255,values().getValue(id).rawByte)
            assertEquals("UNVERIFIED_RAW_FF",values().getValue(id).status)
        }
        for(raw in listOf("NO DATA","83F1107F211135",frame(List(44){80},0xB1),frame(List(45){80},0xB1).dropLast(2))) {
            val readings=LegacyKwpDecoder.decode(reply("21B1",raw),"t")
            assertEquals(3,readings.size);assertTrue(readings.all{it.value==null})
        }
    }

    @Test fun oneResponseHintUsesObservedElmCommandsAndSameValidatedData() = runTest {
        val data=rows().take(2).toMap();val sent=mutableListOf<String>()
        val reader=LegacyKwpProbe({c->sent+=c.wire;reply(c.wire,data.getValue(KwpResponses.baseCommand(c)!!.wire))})
        val result=reader.readCycle(KwpPollingMode.FAST)
        assertTrue(result.complete);assertTrue(result.singleResponseEligible)
        assertEquals(listOf("21B01","21B11"),sent)
        val values=result.blocks.flatMap{LegacyKwpDecoder.decode(it.reply,"t")}.associateBy{it.metric.id}
        assertEquals(8,values.size)
        assertEquals(250.0,values.getValue("rail_pressure").value!!,0.0)
        assertEquals(86.0,values.getValue("calculated_torque").value!!,0.0)
        val duplicate=result.copy(blocks=result.blocks.map{it.copy(messages=it.messages+it.messages)})
        assertTrue(duplicate.complete);assertFalse(duplicate.singleResponseEligible)
    }
    @Test fun slowGapStillHonorsStopBeforeAnyRequest() = runTest {
        var stopped=false
        launch{delay(10);stopped=true}
        val result=LegacyKwpProbe({error("No TX after stop")}).readCycle(KwpPollingMode.SLOW){stopped}
        assertFalse(result.complete);assertTrue(result.blocks.isEmpty())
    }

}
