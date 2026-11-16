package dev.rexton.core

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionReplayTest {
    @Test fun recordedVgateReachesAdapterButCannotReachVehicle() = runTest {
        val rows = javaClass.getResourceAsStream("/replays/vgate-standard-no-ecu.tsv")!!.bufferedReader().use { it.readLines() }.filterNot { it.startsWith("#") || it.isBlank() }
        val wire = Channel<ByteArray>(Channel.UNLIMITED)
        var cursor = 0
        val transport = object : ElmTransport {
            override val name = "RECORDED VGATE; NOT A VEHICLE"
            override val incoming = wire.receiveAsFlow()
            override suspend fun write(bytes: ByteArray) {
                val cells = rows[cursor++].split('\t')
                assertEquals(cells[0] + "\r", bytes.toString(Charsets.US_ASCII))
                backgroundScope.launch {
                    var previous = 0L
                    for (part in cells[1].split('|')) {
                        val (time, hex) = part.split(':')
                        val at = time.toLong(); delay(at - previous); previous = at
                        wire.send(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
                    }
                }
            }
            override fun close() { wire.close() }
        }
        val engine = ElmEngine(transport, backgroundScope)
        for (row in rows.dropLast(1)) {
            assertEquals(ReplyStatus.OK, engine.execute(Command.fromWire(row.substringBefore('\t'))).status)
        }
        val reply = engine.execute(Command.SUPPORTED_00)
        assertEquals("SEARCHING...\nUNABLE TO CONNECT", reply.body)
        assertEquals("VEHICLE_UNREACHABLE", reply.status.name)
        assertNull(ElmText.protocolNumber("A0"))
        assertEquals(rows.size, cursor)
        engine.close()
    }
}
