package dev.rexton.core
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RobustnessTest {
 @Test fun latePromptIsConsumedBeforeRetry()=runTest {
  val channel=Channel<ByteArray>(Channel.UNLIMITED);var writes=0
  val t=object:ElmTransport{override val name="fixture";override val incoming=channel.receiveAsFlow();override suspend fun write(bytes:ByteArray){writes++;backgroundScope.launch{delay(if(writes==1)60 else 1);channel.send("OK\r>".toByteArray())}};override fun close(){channel.close()}}
  val e=ElmEngine(t,backgroundScope,timeoutOverrideMs=50,resyncMs=50)
  assertEquals(2,e.execute(Command.ECHO_OFF).attempt);assertEquals(2,writes);e.close()
 }
 @Test fun cancellationRequiresReconnect()=runTest {
  val t=ElmSimulator(backgroundScope,ElmSimulator.Scenario.TIMEOUT);val e=ElmEngine(t,backgroundScope,timeoutOverrideMs=1000,resyncMs=50)
  val job=launch{e.execute(Command.RPM)};runCurrent();job.cancelAndJoin()
  try{e.execute(Command.SPEED);fail("must not send after cancellation")}catch(_:IllegalStateException){}
  e.close()
 }
 @Test fun concurrentRequestsAreSerialized()=runTest {
  val sent=mutableListOf<String>();val ch=Channel<ByteArray>(Channel.UNLIMITED)
  val t=object:ElmTransport{override val name="fixture";override val incoming=ch.receiveAsFlow();override suspend fun write(bytes:ByteArray){sent+=bytes.toString(Charsets.US_ASCII);backgroundScope.launch{delay(20);ch.send("OK>".toByteArray())}};override fun close(){ch.close()}}
  val e=ElmEngine(t,backgroundScope);val a=async{e.execute(Command.ECHO_OFF)};val b=async{e.execute(Command.HEADERS_ON)};runCurrent();assertEquals(1,sent.size);a.await();b.await();assertEquals(listOf("ATE0\r","ATH1\r"),sent);e.close()
 }
 @Test fun can29AndMalformedFrames(){
  val good=ObdParser.parse("18DAF11004410C0C80",7);assertEquals("18DAF110",good.messages.single().ecu)
  assertTrue(ObdParser.parse("7E804410C0C",6).messages.isEmpty())
  assertTrue(ObdParser.parse("0: 43 01 02",6).issues.isNotEmpty())
  assertFalse(DtcParser.decode(ObdMessage(null,listOf(0x43),""),false,"stored").valid)
 }
 @Test fun headerlessNeverInventsEcu(){assertNull(ObdParser.parse("410C0C80",null).messages.single().ecu)}
 @Test fun boundedFrameFailsBeforeUnboundedAllocation(){assertThrows(java.io.IOException::class.java){PromptFramer(3).feed("1234".toByteArray())}}
 @Test fun simulatorScenariosKeepNoDataDistinct()=runTest {
  for(s in listOf(ElmSimulator.Scenario.NORMAL,ElmSimulator.Scenario.KLINE,ElmSimulator.Scenario.NO_DATA)){
   val e=ElmEngine(ElmSimulator(backgroundScope,s),backgroundScope)
   val reply=e.execute(Command.SUPPORTED_00)
   if(s==ElmSimulator.Scenario.NO_DATA)assertEquals(ReplyStatus.NO_DATA,reply.status)
   else {val n=if(s==ElmSimulator.Scenario.KLINE)5 else 6;val parsed=ObdParser.parse(reply.body,n);assertTrue(parsed.issues.toString(),parsed.issues.isEmpty());assertTrue(parsed.messages.any{PidBitmap.decode(it.payload,0)?.containsAll(listOf(5,11,12,13))==true})}
   e.close()
  }
 }
}
