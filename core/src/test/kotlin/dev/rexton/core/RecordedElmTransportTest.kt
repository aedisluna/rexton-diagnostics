package dev.rexton.core

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecordedElmTransportTest {
    private fun fixture(command: String = "ATZ", fragments: String = "100000:454C4D0D3E") =
        ElmRecording.parse("# rexton-replay-v1\n# kind=standard\n$command\tOK\t454C4D\t$fragments\n")

    @Test fun rejectsUnexpectedCommandsAndEndOfTranscriptWithoutFallback() = runTest {
        val transport = RecordedElmTransport(backgroundScope, fixture())
        val engine = ElmEngine(transport, backgroundScope)
        try {
            engine.execute(Command.IDENTITY)
            fail("A different command must fail")
        } catch (expected: IOException) { assertTrue(expected.message!!.contains("ATZ")) }
        assertFalse(transport.exhausted)
        engine.close()

        val second = RecordedElmTransport(backgroundScope, fixture())
        val secondEngine = ElmEngine(second, backgroundScope)
        secondEngine.execute(Command.RESET)
        second.requireExhausted()
        try { secondEngine.execute(Command.RESET); fail("No generated replies at EOF") }
        catch (expected: IOException) { assertTrue(expected.message!!.contains("закончил")) }
        finally { secondEngine.close() }
    }

    @Test fun closingCancelsDelayedNotifications() = runTest {
        val transport = RecordedElmTransport(backgroundScope, fixture())
        var received = false
        backgroundScope.launch { transport.incoming.collect { received = true } }
        transport.write("ATZ\r".toByteArray())
        transport.close()
        delay(200)
        assertFalse(received)
    }

    @Test fun malformedTimingsHexAndCommandsAreRejected() {
        for ((command, chunks) in listOf("04" to "0:3E", "ATZ" to "-1:3E", "ATZ" to "0:3",
            "ATZ" to "10:0D|9:3E", "ATZ" to "60000001:3E")) {
            assertThrows(IllegalArgumentException::class.java) { fixture(command, chunks) }
        }
    }
}
