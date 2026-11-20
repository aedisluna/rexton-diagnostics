package dev.rexton.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ElmIdleTrafficTest {
    @Test fun idleTrafficCannotBlockRawRecordingAndNextCommand()=runTest {
        val incoming=Channel<ByteArray>(Channel.UNLIMITED)
        val wire=mutableListOf<WireEvent>()
        val transport=object:ElmTransport {
            override val name="idle stress test"
            override val incoming=incoming.receiveAsFlow()
            override suspend fun write(bytes:ByteArray){incoming.send("ELM327 LIVE>".toByteArray())}
            override fun close(){incoming.close()}
        }
        val engine=ElmEngine(transport,backgroundScope,record={wire+=it})
        repeat(1000){incoming.send("NO DATA>".toByteArray())}
        runCurrent()
        assertEquals("Every idle RX packet must remain in the raw log",1000,wire.count{it.direction=="RX"})
        assertTrue(wire.all{it.commandId==null})
        assertEquals("ELM327 LIVE",engine.execute(Command.IDENTITY).body)
        engine.close()
    }
    @Test fun idlePartialReplyIsNotAssignedToNewCommand()=runTest {
        val input=Channel<ByteArray>(Channel.UNLIMITED)
        val t=object:ElmTransport {
            override val name="partial idle"
            override val incoming=input.receiveAsFlow()
            override suspend fun write(bytes:ByteArray){input.send(" PARTIAL>ELM327 CURRENT>".toByteArray())}
            override fun close(){input.close()}
        }
        val engine=ElmEngine(t,backgroundScope)
        input.send("OLD".toByteArray());runCurrent()
        assertEquals("ELM327 CURRENT",engine.execute(Command.IDENTITY).body)
        engine.close()
    }
    @Test fun idleBlankPrefixDoesNotDiscardNewReply()=runTest {
        val input=Channel<ByteArray>(Channel.UNLIMITED)
        val t=object:ElmTransport {
            override val name="blank prefix"
            override val incoming=input.receiveAsFlow()
            override suspend fun write(bytes:ByteArray){input.send("OK>".toByteArray())}
            override fun close(){input.close()}
        }
        val engine=ElmEngine(t,backgroundScope)
        input.send("\r\n".toByteArray());runCurrent()
        assertEquals("OK",engine.execute(Command.ECHO_OFF).body)
        engine.close()
    }
    @Test fun activeFloodFailsExplicitlyInsteadOfBlockingReader()=runTest {
        val input=Channel<ByteArray>(Channel.UNLIMITED);val wire=mutableListOf<WireEvent>();val failures=mutableListOf<String>();var closed=false
        val bytes="OK>".repeat(100).toByteArray()
        val t=object:ElmTransport {
            override val name="active flood"
            override val incoming=input.receiveAsFlow()
            override suspend fun write(bytes:ByteArray){input.send(this@ElmIdleTrafficTest.floodBytes())}
            override fun close(){closed=true;input.close()}
        }
        val engine=ElmEngine(t,backgroundScope,record={wire+=it},onFailure={failures+=it})
        try{engine.execute(Command.IDENTITY);fail("Flood must not become a valid reply")}catch(_:java.io.IOException){}
        assertTrue(closed);assertEquals(1,failures.size)
        assertArrayEquals(bytes,wire.single{it.direction=="RX"}.bytes)
        engine.close()
    }
    private fun floodBytes()="OK>".repeat(100).toByteArray()
    @Test fun idleTransportLossIsReportedWithoutAnotherQuery()=runTest {
        val input=Channel<ByteArray>(Channel.UNLIMITED);val failures=mutableListOf<String>();var writes=0
        val t=object:ElmTransport {
            override val name="lost idle"
            override val incoming=input.receiveAsFlow()
            override suspend fun write(bytes:ByteArray){writes++}
            override fun close(){input.close()}
        }
        val engine=ElmEngine(t,backgroundScope,onFailure={failures+=it})
        input.close(java.io.IOException("link gone"));runCurrent()
        assertEquals(listOf("link gone"),failures)
        try{engine.execute(Command.IDENTITY);fail("Reconnect required")}catch(_:IllegalStateException){}
        assertEquals(0,writes);engine.close()
    }

}
