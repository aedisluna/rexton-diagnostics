package dev.rexton.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class KwpLocalDiscoveryTest {
    private fun frame(vararg payload: Int, ecu: Int = 0x10): String {
        val content = listOf(0x80 or payload.size, 0xF1, ecu) + payload.toList()
        return (content + (content.sum() and 255)).joinToString("") { "%02X".format(it) }
    }

    private fun reply(command: KwpLocalRead, body: String, status: ReplyStatus = ReplyStatus.OK) =
        ElmReply(command, body, status, attempt = 1, commandId = 12)

    @Test fun validatesTargetChecksumAndIdentifierAndKeepsNrc() {
        val request = KwpLocalRead(0xB3)
        fun read(body: String) = KwpLocalDiscovery.interpret(request, reply(request, body), 1.0)

        assertEquals(KwpLocalStatus.SUPPORTED, read(frame(0x61, 0xB3)).status)
        assertEquals(KwpLocalStatus.UNVERIFIED_RESPONSE, read(frame(0x61, 0xB4)).status)
        assertEquals(KwpLocalStatus.UNVERIFIED_RESPONSE, read(frame(0x61, 0xB3, ecu = 0x11)).status)
        assertEquals(KwpLocalStatus.UNVERIFIED_RESPONSE, read(frame(0x61, 0xB3).dropLast(2) + "00").status)
        assertEquals(KwpLocalStatus.UNVERIFIED_RESPONSE, read(frame(0x7F, 0x18, 0x31)).status)
        val negative = read(frame(0x7F, 0x21, 0x78) + "\r" + frame(0x7F, 0x21, 0x31))
        assertEquals(KwpLocalStatus.NEGATIVE_RESPONSE, negative.status)
        assertEquals(listOf(0x78, 0x31), negative.negativeCodes)
        assertEquals(2, negative.frames.size)
        val supported = read(frame(0x7F, 0x21, 0x78) + "\r" + frame(0x61, 0xB3, 0x00))
        assertEquals(KwpLocalStatus.SUPPORTED, supported.status)
        assertEquals(listOf(0x78), supported.negativeCodes)
    }

    @Test fun fullPassStartsWithPriorityThenChecksEachIdentifierExactlyOnce() = runTest {
        val commands = mutableListOf<KwpLocalRead>()
        val saved = mutableListOf<Int>()
        val result = KwpLocalDiscovery.scan(KwpLocalRange.FULL, { true }, query = { request ->
            assertEquals(commands.map { it.identifier }, saved)
            commands += request
            reply(request, frame(0x7F, 0x21, 0x31))
        }, save = { sample, liveness ->
            assertFalse(liveness)
            assertEquals(listOf(0x31), sample.negativeCodes)
            saved += sample.request.identifier
        })

        assertEquals(KwpLocalEnd.COMPLETED, result)
        assertEquals((0xB3..0xBF).toList(), saved.take(13))
        assertEquals((0..255).toList(), saved.sorted())
        assertTrue(commands.all { it.wire.matches(Regex("21[0-9A-F]{2}")) && !it.retryable })
    }

    @Test fun silentIdentifierContinuesOnlyWhileKnownBlockResponds() = runTest {
        for (alive in listOf(false, true)) {
            val saved = mutableListOf<Pair<Int, Boolean>>()
            val end = KwpLocalDiscovery.scan(KwpLocalRange.PRIORITY, { true }, query = { request ->
                when {
                    request.identifier == 0xB4 || request.identifier == 0xB0 && !alive ->
                        reply(request, "NO DATA", ReplyStatus.NO_DATA)
                    else -> reply(request, frame(0x61, request.identifier, 0x10))
                }
            }, save = { sample, check -> saved += sample.request.identifier to check })
            assertEquals(if (alive) KwpLocalEnd.COMPLETED else KwpLocalEnd.ECU_UNREACHABLE, end)
            assertEquals(listOf(0xB3 to false, 0xB4 to false, 0xB0 to true), saved.take(3))
            assertEquals(if (alive) 14 else 3, saved.size)
        }
    }

    @Test fun missingAdapterPromptStopsWithoutAnotherCommandAndPendingNrcSurvives() = runTest {
        for (pending in listOf(false, true)) {
            val responses = Channel<ByteArray>(Channel.UNLIMITED)
            val sent = mutableListOf<String>()
            val transport = object : ElmTransport {
                override val incoming = responses.receiveAsFlow()
                override val name = "test"

                override suspend fun write(bytes: ByteArray) {
                    sent += bytes.decodeToString()
                    val data = frame(0x7F, 0x21, 0x78)
                    responses.send((data + if (pending) "\r>" else "").encodeToByteArray())
                }

                override fun close() { responses.close() }
            }
            val wire = mutableListOf<WireEvent>()
            val engine = ElmEngine(transport, backgroundScope, record = { wire += it }, timeoutOverrideMs = 100)
            val saved = mutableListOf<KwpLocalExchange>()

            try {
                val end = KwpLocalDiscovery.scan(KwpLocalRange.PRIORITY, { true }, { engine.execute(it) },
                    { sample, _ -> saved += sample })
                assertEquals(KwpLocalEnd.ADAPTER_TIMEOUT, end)
                assertEquals(listOf("21B3\r"), sent)
                val attempt = saved.single()
                assertEquals(KwpLocalStatus.ADAPTER_TIMEOUT, attempt.status)
                assertEquals(if (pending) listOf(0x78) else emptyList<Int>(), attempt.negativeCodes)
                assertEquals(listOf("TX", "RX"), wire.map { it.direction })
                assertTrue(wire.all { it.commandId == attempt.reply.commandId })
                assertTrue(runCatching { engine.execute(KwpLocalRead(0xB4)) }.isFailure)
            } finally { engine.close() }
        }
    }

    @Test fun stopPreventsTheNextIdentifierOrLivenessCheck() = runTest {
        val sent = mutableListOf<KwpLocalRead>()
        val end = KwpLocalDiscovery.scan(KwpLocalRange.PRIORITY, { sent.isEmpty() }, query = { request ->
            sent += request
            reply(request, "NO DATA", ReplyStatus.NO_DATA)
        }, save = { _, _ -> })

        assertEquals(KwpLocalEnd.STOPPED, end)
        assertEquals(listOf(KwpLocalRead(0xB3)), sent)
    }
}
