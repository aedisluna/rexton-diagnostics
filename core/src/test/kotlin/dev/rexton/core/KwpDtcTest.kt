package dev.rexton.core

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KwpDtcTest {
    private fun frame(vararg payload: Int, ecu: Int = 0x10): String {
        val bytes=listOf(0x80 or payload.size,0xF1,ecu)+payload.toList()
        return (bytes+(bytes.sum() and 255)).joinToString(""){"%02X".format(it)}
    }
    private fun reply(command: ElmRequest, body: String, status: ReplyStatus = ReplyStatus.OK)=ElmReply(command,body,status,1,1)
    private val codes get()=frame(0x58,2,0x01,0x02,0x60,0x01,0x33,0x20)
    private val empty get()=frame(0x58,0)
    private val ack get()=frame(0x54,0xFF,0)
    private val pending get()=frame(0x7F,0x14,0x78)
    @Test fun readsCountedTriplesWithoutInventingStatusMeaning() {
        val r=KwpDtcParser.read(reply(KwpDtcCommand.READ,codes))
        assertTrue(r.detail,r.valid);assertEquals(listOf("P0102","P0133"),r.codes.map{it.code})
        assertEquals(listOf(0x60,0x20),r.codes.map{it.statusByte});assertTrue(r.codes.all{it.ecu=="10"&&it.category=="kwp-by-status"})
    }
    @Test fun acceptsOnlyExplicitEmptyList(){assertTrue(KwpDtcParser.read(reply(KwpDtcCommand.READ,empty)).valid);assertTrue(KwpDtcParser.read(reply(KwpDtcCommand.READ,empty)).codes.isEmpty())}
    @Test fun noDataDoesNotBecomeEmptyList(){val r=KwpDtcParser.read(reply(KwpDtcCommand.READ,"NO DATA",ReplyStatus.NO_DATA));assertFalse(r.valid);assertEquals("NO_DATA",r.status)}
    @Test fun rejectsTruncationCountMismatchAndZeroRecord(){for(b in listOf(codes.dropLast(2),frame(0x58,2,1,2,0x60),frame(0x58,1,0,0,0x60),frame(0x58),frame(0x58,0,0))){assertFalse(b,KwpDtcParser.read(reply(KwpDtcCommand.READ,b)).valid)}}
    @Test fun rejectsChecksumWrongEcuHeaderlessAndWrongService(){for(b in listOf(codes.dropLast(2)+"00",frame(0x58,0,ecu=0x11),"5800",frame(0x59,0))){assertFalse(b,KwpDtcParser.read(reply(KwpDtcCommand.READ,b)).valid)}}
    @Test fun negativeAndPendingAreNotEmpty(){for(n in listOf(0x11,0x12,0x78)){assertFalse(KwpDtcParser.read(reply(KwpDtcCommand.READ,frame(0x7F,0x18,n))).valid)}}
    @Test fun mergesMultilineAndDeduplicatesIdenticalFrames(){val body=frame(0x58,1,1,2,0x60)+"\n"+frame(0x58,1,1,0x33,0x20)+"\n"+frame(0x58,1,1,2,0x60);val r=KwpDtcParser.read(reply(KwpDtcCommand.READ,body));assertTrue(r.valid);assertEquals(2,r.codes.size)}
    @Test fun rejectsConflictingStatusAndMixedRejection(){for(body in listOf(codes+"\n"+frame(0x58,1,1,2,0x20),codes+"\n"+frame(0x7F,0x18,0x12))){assertFalse(KwpDtcParser.read(reply(KwpDtcCommand.READ,body)).valid)}}
    @Test fun supportsPendingBeforeFinalRead(){val r=KwpDtcParser.read(reply(KwpDtcCommand.READ,frame(0x7F,0x18,0x78)+"\n"+codes));assertTrue(r.valid)}
    @Test fun clearRequiresExactEchoAndFinalPositive(){assertTrue(KwpDtcParser.clear(reply(KwpDtcCommand.CLEAR,List(3){pending}.plus(ack).joinToString("\n"))).acknowledged);for(body in listOf(pending,frame(0x54),frame(0x54,0xFF,0xFF),ack.dropLast(2)+"00")){assertFalse(KwpDtcParser.clear(reply(KwpDtcCommand.CLEAR,body)).acknowledged)}}
    @Test fun clearAcknowledgementsMustEchoTheExactGroup() {
        val powertrain = KwpDtcCommand.CLEAR_POWERTRAIN
        val powertrainAck = "83F110540000D8"
        assertTrue(KwpDtcParser.clear(reply(powertrain, "$pending\n$powertrainAck")).acknowledged)
        assertFalse(KwpDtcParser.clear(reply(powertrain, ack)).acknowledged)
        assertFalse(KwpDtcParser.clear(reply(KwpDtcCommand.CLEAR, powertrainAck)).acknowledged)
    }

    @Test fun clearRejectsNegativeAndKeepsMixedOutcomeUnknown(){val negative=frame(0x7F,0x14,0x22);assertTrue(KwpDtcParser.clear(reply(KwpDtcCommand.CLEAR,negative)).rejected);val mixed=KwpDtcParser.clear(reply(KwpDtcCommand.CLEAR,negative+"\n"+ack));assertFalse(mixed.acknowledged);assertFalse(mixed.rejected)}
    @Test fun rejectsEmptyCombinedWithNonemptyList(){assertFalse(KwpDtcParser.read(reply(KwpDtcCommand.READ,empty+"\n"+codes)).valid)}
    @Test fun acceptsExtendedLengthKwpDtcFrame(){
        val records=(1..21).flatMap{listOf(1,it,0x60)};val payload=listOf(0x58,21)+records
        val bytes=listOf(0x80,0xF1,0x10,payload.size)+payload
        val raw=(bytes+(bytes.sum() and 255)).joinToString(""){"%02X".format(it)}
        val r=KwpDtcParser.read(reply(KwpDtcCommand.READ,raw));assertTrue(r.detail,r.valid);assertEquals(21,r.codes.size)
    }
    @Test fun standardAllowlistStillCannotSendClear(){assertFalse(Command.entries.any{it.wire in listOf("04","14FF00")});assertFalse(KwpDtcCommand.CLEAR.retryable)}
    @Test fun missingConfirmationPreventsAllQueries()=runTest {
        val service=KwpDtcService{error("must not query")}
        assertEquals(KwpClearStatus.NOT_ALLOWED,service.clear(false,{true},{error("must not save")}).status)
    }
    @Test fun expiredConnectionPreventsAllQueries()=runTest {
        val service=KwpDtcService{error("must not query")}
        assertEquals(KwpClearStatus.NOT_ALLOWED,service.clear(true,{false},{error("must not save")}).status)
    }
    @Test fun failedPreReadAndEmptyListNeverClear()=runTest {
        for(body in listOf(frame(0x7F,0x18,0x12),empty)) {
            val sent=mutableListOf<ElmRequest>();val s=KwpDtcService{sent+=it;reply(it,body)}
            val r=s.clear(true,{true},{error("no snapshot expected")});assertTrue(r.status in listOf(KwpClearStatus.PRE_READ_FAILED,KwpClearStatus.NO_CODES));assertEquals(listOf(KwpDtcCommand.READ),sent)
        }
    }
    @Test fun savesBeforeSingleClearAndVerifiesReadback()=runTest {
        val sent=mutableListOf<ElmRequest>();var saved=false;var reads=0
        val s=KwpDtcService{sent+=it;when(it){KwpDtcCommand.READ->reply(it,if(reads++==0)codes else empty);KwpDtcCommand.CLEAR->{assertTrue(saved);reply(it,pending+"\n"+ack)};else->error("unexpected")}}
        val r=s.clear(true,{true},{assertEquals(2,it.codes.size);saved=true})
        assertEquals(KwpClearStatus.VERIFIED_EMPTY,r.status);assertEquals(listOf(KwpDtcCommand.READ,KwpDtcCommand.CLEAR,KwpDtcCommand.READ),sent)
    }
    @Test fun selectedPowertrainClearRunsOnceAfterVerifiedPrimaryClear() = runTest {
        val engine = ElmEngine(ElmSimulator(backgroundScope, ElmSimulator.Scenario.LEGACY_KWP_STOPPED), backgroundScope)
        try {
            assertTrue(LegacyKwpProbe(query = { engine.execute(it) }).run().complete)
            val sent = mutableListOf<ElmRequest>()
            val exchanges = mutableListOf<KwpClearExchange>()
            val service = KwpDtcService {
                sent += it
                engine.execute(it)
            }
            val result = service.clear(true, { true }, { assertTrue(it.valid) }, includePowertrain = true,
                onClearExchange = { exchanges += it })
            assertEquals(KwpClearStatus.VERIFIED_EMPTY, result.status)
            assertEquals(listOf("1802FF00", "14FF00", "140000", "1802FF00"), sent.map { it.wire })
            assertEquals(listOf("ACKNOWLEDGED", "ACKNOWLEDGED"), exchanges.map { it.status })
            assertEquals(listOf("14FF00", "140000"), exchanges.map { it.command.wire })
        } finally {
            engine.close()
        }
    }

    @Test fun powertrainRejectionAllowsReadbackButUnknownOutcomeStopsTheSequence() = runTest {
        val negative = frame(0x7F, 0x14, 0x22)
        for ((response, expected) in listOf(
            negative to KwpClearStatus.VERIFIED_EMPTY,
            pending to KwpClearStatus.OUTCOME_UNKNOWN,
            ack to KwpClearStatus.OUTCOME_UNKNOWN
        )) {
            val sent = mutableListOf<ElmRequest>()
            var read = 0
            val exchanges = mutableListOf<KwpClearExchange>()
            val service = KwpDtcService { command ->
                sent += command
                reply(command, when (command) {
                    KwpDtcCommand.READ -> if (read++ == 0) codes else empty
                    KwpDtcCommand.CLEAR -> ack
                    KwpDtcCommand.CLEAR_POWERTRAIN -> response
                    else -> error("Unexpected command $command")
                })
            }
            val result = service.clear(true, { true }, {}, includePowertrain = true,
                onClearExchange = { exchanges += it })
            assertEquals(expected, result.status)
            assertEquals("ACKNOWLEDGED", exchanges.first().status)
            assertEquals(if (response == negative) "REJECTED" else "OUTCOME_UNKNOWN", exchanges.last().status)
            val clearSequence = listOf("1802FF00", "14FF00", "140000")
            assertEquals(if (response == negative) clearSequence + "1802FF00" else clearSequence, sent.map { it.wire })
        }
    }

    @Test fun rejectedPrimaryNeverUnlocksPowertrainClear() = runTest {
        val sent = mutableListOf<ElmRequest>()
        val service = KwpDtcService {
            sent += it
            reply(it, if (it == KwpDtcCommand.READ) codes else frame(0x7F, 0x14, 0x22))
        }
        val result = service.clear(true, { true }, {}, includePowertrain = true)
        assertEquals(KwpClearStatus.REJECTED, result.status)
        assertEquals(listOf("1802FF00", "14FF00"), sent.map { it.wire })
    }

    @Test fun cancelledSessionAfterPrimaryAckPreventsPowertrainAndReadback() = runTest {
        val sent = mutableListOf<ElmRequest>()
        var current = true
        val service = KwpDtcService {
            sent += it
            reply(it, if (it == KwpDtcCommand.READ) codes else ack)
        }
        val result = service.clear(true, { current }, {}, includePowertrain = true,
            onClearExchange = { current = false })
        assertEquals(KwpClearStatus.READBACK_UNCONFIRMED, result.status)
        assertEquals(listOf("1802FF00", "14FF00"), sent.map { it.wire })
    }

    @Test fun snapshotWriteFailurePreventsClear()=runTest {
        val sent=mutableListOf<ElmRequest>();val s=KwpDtcService{sent+=it;reply(it,codes)}
        try{s.clear(true,{true},{throw IOException("disk full")});fail("must propagate")}catch(_:IOException){}
        assertEquals(listOf(KwpDtcCommand.READ),sent)
    }
    @Test fun changedConnectionAfterSnapshotPreventsClear()=runTest {
        val sent=mutableListOf<ElmRequest>();var current=true;val s=KwpDtcService{sent+=it;reply(it,codes)}
        assertEquals(KwpClearStatus.NOT_ALLOWED,s.clear(true,{current},{current=false}).status);assertEquals(listOf(KwpDtcCommand.READ),sent)
    }
    @Test fun acknowledgementDoesNotEraseRemainingCodesInUiModel()=runTest {
        val s=KwpDtcService{reply(it,if(it==KwpDtcCommand.CLEAR)ack else codes)}
        val r=s.clear(true,{true},{})
        assertEquals(KwpClearStatus.ACKNOWLEDGED_CODES_PRESENT,r.status);assertEquals(2,r.after!!.codes.size)
    }
    @Test fun lostClearReplyIsUnknownAndNeverRepeated()=runTest {
        val sent=mutableListOf<ElmRequest>();val s=KwpDtcService{sent+=it;if(it==KwpDtcCommand.CLEAR)throw IOException("timeout");reply(it,codes)}
        assertEquals(KwpClearStatus.OUTCOME_UNKNOWN,s.clear(true,{true},{}).status);assertEquals(listOf(KwpDtcCommand.READ,KwpDtcCommand.CLEAR),sent)
    }
    @Test fun readbackFailureIsNotReportedAsEmpty()=runTest {
        var reads=0;val s=KwpDtcService{if(it==KwpDtcCommand.READ && reads++>0)throw IOException("lost");reply(it,if(it==KwpDtcCommand.CLEAR)ack else codes)}
        assertEquals(KwpClearStatus.READBACK_UNCONFIRMED,s.clear(true,{true},{}).status)
    }
    @Test fun clearStoppedIsNotRetriedByEngine() = runTest {
        for (command in listOf(KwpDtcCommand.CLEAR, KwpDtcCommand.CLEAR_POWERTRAIN)) {
            val ch = Channel<ByteArray>(Channel.UNLIMITED)
            var writes = 0
            val transport = object : ElmTransport {
                override val name = "test"
                override val incoming = ch.receiveAsFlow()
                override suspend fun write(bytes: ByteArray) {
                    writes++
                    ch.send("STOPPED>".toByteArray())
                }
                override fun close() { ch.close() }
            }
            val engine = ElmEngine(transport, backgroundScope, retryCount = 4)
            assertEquals(ReplyStatus.STOPPED, engine.execute(command).status)
            assertEquals(1, writes)
            engine.close()
        }
    }
    @Test fun pendingAcrossPromptsWaitsWithoutResending()=runTest {
        val ch=Channel<ByteArray>(Channel.UNLIMITED);var writes=0;val ids=mutableListOf<Long?>()
        val t=object:ElmTransport{override val name="test";override val incoming=ch.receiveAsFlow();override suspend fun write(bytes:ByteArray){writes++;backgroundScope.launch{ch.send((pending+">" ).toByteArray());delay(20);ch.send((pending+">" ).toByteArray());delay(20);ch.send((ack+">" ).toByteArray())}};override fun close(){ch.close()}}
        val e=ElmEngine(t,backgroundScope,record={ids+=it.commandId},timeoutOverrideMs=100)
        val r=e.execute(KwpDtcCommand.CLEAR);assertTrue(KwpDtcParser.clear(r).acknowledged);assertEquals(1,writes);assertTrue(ids.all{it==r.commandId});e.close()
    }
    @Test fun timeoutAfterPendingPoisonsWithoutRetry()=runTest {
        val ch=Channel<ByteArray>(Channel.UNLIMITED);var writes=0
        val t=object:ElmTransport{override val name="test";override val incoming=ch.receiveAsFlow();override suspend fun write(bytes:ByteArray){writes++;ch.send((pending+">" ).toByteArray())};override fun close(){ch.close()}}
        val e=ElmEngine(t,backgroundScope,retryCount=4,timeoutOverrideMs=50,resyncMs=10)
        try{e.execute(KwpDtcCommand.CLEAR);fail("must time out")}catch(_:IOException){}
        assertEquals(1,writes);try{e.execute(KwpDtcCommand.READ);fail("must reconnect")}catch(_:IllegalStateException){};e.close()
    }
    @Test fun cancellationWhilePendingNeverResends()=runTest {
        val ch=Channel<ByteArray>(Channel.UNLIMITED);var writes=0
        val t=object:ElmTransport{override val name="test";override val incoming=ch.receiveAsFlow();override suspend fun write(bytes:ByteArray){writes++;ch.send((pending+">" ).toByteArray())};override fun close(){ch.close()}}
        val e=ElmEngine(t,backgroundScope);val job=launch{e.execute(KwpDtcCommand.CLEAR)};runCurrent();job.cancelAndJoin();assertEquals(1,writes)
        try{e.execute(KwpDtcCommand.READ);fail("must reconnect")}catch(_:IllegalStateException){};e.close()
    }
    @Test fun stoppedEngineSimulatorExercisesFullWorkflow()=runTest {
        val e=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.LEGACY_KWP_STOPPED),backgroundScope)
        assertTrue(LegacyKwpProbe(query={e.execute(it)}).run().complete)
        val result=KwpDtcService{e.execute(it)}.clear(true,{true},{assertEquals(2,it.codes.size)})
        assertEquals(KwpClearStatus.VERIFIED_EMPTY,result.status);e.close()
    }
    @Test fun movingSimulatorClearsWithNonzeroRpmAndSpeedAndOnlyOneTransmission()=runTest {
        val wire=mutableListOf<WireEvent>()
        val engine=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.LEGACY_KWP_MOVING),backgroundScope,record={wire+=it})
        val probe=LegacyKwpProbe(query={engine.execute(it)}).run()
        assertTrue(probe.complete)
        val readings=probe.blocks.flatMap{LegacyKwpDecoder.decode(it.reply,"t")}
        assertTrue(readings.single{it.metric.id=="rpm"}.value!!>0)
        assertEquals(40.0,readings.single{it.metric.id=="speed"}.value!!,0.0)
        val result=KwpDtcService{engine.execute(it)}.clear(true,{true},{assertEquals(2,it.codes.size)})
        assertEquals(KwpClearStatus.VERIFIED_EMPTY,result.status)
        assertEquals(1,wire.count{it.direction=="TX" && it.bytes.toString(Charsets.US_ASCII).trim()=="14FF00"})
        engine.close()
    }
    @Test fun runningSimulatorCanRejectClearWithoutTheAppHidingItsReply()=runTest {
        val engine=ElmEngine(ElmSimulator(backgroundScope,ElmSimulator.Scenario.LEGACY_KWP),backgroundScope)
        assertTrue(LegacyKwpProbe(query={engine.execute(it)}).run().complete)
        val result=KwpDtcService{engine.execute(it)}.clear(true,{true},{})
        assertEquals(KwpClearStatus.REJECTED,result.status)
        assertEquals(2,result.before!!.codes.size)
        engine.close()
    }

}
