package dev.rexton.core

import org.junit.Test
import org.junit.Assert.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ProtocolTest {
    @Test fun fragmentedPromptsAndCoalescedResponses() {
        val f=PromptFramer(); assertEquals(emptyList<String>(),f.feed("41 0".toByteArray()))
        assertEquals(listOf("41 0C\r", "OK"),f.feed("C\r>OK>part".toByteArray()))
        assertEquals(listOf("partial"),f.feed("ial>".toByteArray()))
    }
    @Test fun echoAndStatuses() {
        assertEquals("OK",ElmText.clean("ATE0\r\rOK\r",Command.ECHO_OFF))
        assertEquals(ReplyStatus.NO_DATA,ElmText.status("SEARCHING...\rNO DATA"))
        assertEquals(ReplyStatus.STOPPED,ElmText.status("STOPPED"))
        assertEquals(ReplyStatus.VEHICLE_UNREACHABLE,ElmText.status("BUS INIT: ERROR"))
        assertEquals(ReplyStatus.ADAPTER_ERROR,ElmText.status("?"))
        assertEquals(6,ElmText.protocolNumber("A6")); assertNull(ElmText.protocolNumber("0"))
    }
    @Test fun allowlistRejectsWritesAndSessionControl() {
        for (cmd in listOf("04","14FFFFFF","1081","3E","ATSH8110F1","21B0","22F190")) {
            assertThrows(IllegalStateException::class.java) { Command.fromWire(cmd) }
        }
    }
    @Test fun bitmapBoundariesAndContinuation() {
        val bitmap=PidBitmap.decode(listOf(0x41,0,0x80,0,0,1),0)!!
        assertEquals(setOf(1,32),bitmap)
        assertEquals(setOf(33,64),PidBitmap.decode(listOf(0x41,32,0x80,0,0,1),32))
        assertEquals(emptySet<Int>(),PidBitmap.decode(listOf(0x41,64,0,0,0,0),64))
        assertNull(PidBitmap.decode(listOf(0x41,0,0),0))
    }
    @Test fun multiEcuAndSearching() {
        val p=ObdParser.parse("SEARCHING...\r7E8 04 41 0C 0C 80\r7E9 04 41 0C 10 00",6)
        assertEquals(listOf("7E8","7E9"),p.messages.map { it.ecu }); assertTrue(p.issues.toString(),p.issues.isEmpty())
        assertEquals(800.0,StandardPids.dashboard[0].decode(p.messages[0].payload.drop(2))!!,0.0)
        assertNull(StandardPids.dashboard[0].decode(listOf(0)))
    }
    @Test fun isoTpAndSequenceErrors() {
        val good=ObdParser.parse("7E8100A430401330200\r7E82103000400000000",6)
        assertTrue(good.issues.toString(),good.issues.isEmpty()); assertEquals(10,good.messages.single().payload.size)
        assertEquals(listOf("P0133","P0200","P0300","P0400"),DtcParser.decode(good.messages.single(),true,"confirmed").codes.map { it.code })
        assertTrue(ObdParser.parse("7E8100A430401330200\r7E82203000400000000",6).messages.isEmpty())
        assertTrue(ObdParser.parse("7E8100A430401330200",6).issues.isNotEmpty())
    }
    @Test fun kwpHeaderChecksumAndTruncation() {
        val header="84F110410C0C80"; val sum=header.chunked(2).sumOf { it.toInt(16) } and 255
        val p=ObdParser.parse(header+"%02X".format(sum),5)
        assertEquals("10",p.messages.single().ecu); assertEquals(listOf(0x41,12,12,128),p.messages.single().payload)
        assertTrue(ObdParser.parse(header+"00",5).issues.any { "checksum" in it })
        assertTrue(ObdParser.parse("84F110410C",5).messages.isEmpty())
    }
    @Test fun dtcFamiliesAndEmptyAndMalformed() {
        val d=DtcParser.decode(ObdMessage("10",listOf(0x43,0x01,0x33,0xC1,0x23,0x81,0x00,0x41,0x00),""),false,"pending")
        assertEquals(listOf("P0133","U0123","B0100","C0100"),d.codes.map { it.code })
        assertTrue(DtcParser.decode(ObdMessage(null,listOf(0x43,0),""),true,"stored").valid)
        assertFalse(DtcParser.decode(ObdMessage(null,listOf(0x43,2,1,0x33),""),true,"stored").valid)
        assertFalse(DtcParser.decode(ObdMessage(null,listOf(0x7F,3,0x11),""),true,"stored").valid)
    }
    @Test fun timeoutPoisonsAndNeverSendsNextCommand() = runTest {
        val t=ElmSimulator(backgroundScope,ElmSimulator.Scenario.TIMEOUT)
        val e=ElmEngine(t,backgroundScope,timeoutOverrideMs=50,resyncMs=20)
        try { e.execute(Command.RPM); fail("Expected timeout") } catch (_:java.io.IOException) { }
        try { e.execute(Command.SPEED); fail("Must require reconnect") } catch (_:IllegalStateException) { }
        e.close()
    }
    @Test fun stoppedRetryAndRawJournal() = runTest {
        val events=mutableListOf<WireEvent>()
        val e=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.STOPPED_ONCE),backgroundScope,{events+=it})
        val reply=e.execute(Command.IDENTITY)
        assertEquals(2,reply.attempt); assertEquals(ReplyStatus.OK,reply.status)
        assertTrue(events.any { it.direction=="TX" }); assertTrue(events.any { it.direction=="RX" }); e.close()
    }
    @Test fun simulatorFullFrames() = runTest {
        val e=ElmEngine(ElmSimulator(backgroundScope),backgroundScope)
        assertTrue(e.execute(Command.RESET).body.contains("SIMULATOR"))
        assertEquals(2,ObdParser.parse(e.execute(Command.SUPPORTED_00).body,6).messages.size)
        e.close()
    }
    @Test fun manualDescriptionRequiresCitation() {
        assertThrows(IllegalArgumentException::class.java) { ManualDefinition("P0133","description","manual","edition","","D27DT","url") }
    }
}
