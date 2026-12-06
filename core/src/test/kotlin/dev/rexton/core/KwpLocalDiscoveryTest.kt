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

    private fun reply(command: KwpExplorerRead, body: String, status: ReplyStatus = ReplyStatus.OK) =
        ElmReply(command, body, status, attempt = 1, commandId = 12)

    private fun sample(command: KwpExplorerRead, speed: Int = 0, b0Length: Int = 28, engine: Int = 2): ElmReply {
        val data = when (command) {
            KwpLocalRead(0xB0) -> List(b0Length) { if (it == 21) speed else 0 }
            KwpLocalRead(0xB1) -> List(45) { if (it == 33) engine else 0 }
            else -> emptyList()
        }
        return reply(command, frame(*(listOf(command.service + 0x40, command.identifier) + data).toIntArray()))
    }

    @Test fun validatesTargetChecksumAndIdentifierAndKeepsNrcForEachService() {
        for (request in listOf(KwpLocalRead(0xB3), KwpIdentificationRead(KwpIdentificationOption.PROFILE_DATA_TABLE))) {
            fun read(body: String) = KwpLocalDiscovery.interpret(request, reply(request, body), 1.0)
            val service = request.service

            val same = frame(service + 0x40, request.identifier, 0)
            assertEquals(KwpLocalStatus.SUPPORTED, read(same).status)
            assertEquals(listOf(0), read("$same\r$same").data)
            assertEquals(KwpLocalStatus.UNVERIFIED_RESPONSE, read(same.dropLast(4)).status)
            val headerless = read("%02X%02X".format(service + 0x40, request.identifier))
            assertEquals(KwpLocalStatus.UNVERIFIED_RESPONSE, headerless.status)
            assertTrue(headerless.payloadOnly)
            assertNull(headerless.data)
            assertEquals(KwpLocalStatus.UNVERIFIED_RESPONSE,
                read(same + "\r" + frame(service + 0x40, request.identifier, 1)).status)
            assertEquals(KwpLocalStatus.UNVERIFIED_RESPONSE, read(frame(service + 0x40, request.identifier + 1)).status)
            assertEquals(KwpLocalStatus.UNVERIFIED_RESPONSE, read(frame(service + 0x40, request.identifier, ecu = 0x11)).status)
            assertEquals(KwpLocalStatus.UNVERIFIED_RESPONSE, read(frame(service + 0x40, request.identifier).dropLast(2) + "00").status)
            assertEquals(KwpLocalStatus.UNVERIFIED_RESPONSE, read(frame(0x7F, 0x18, 0x31)).status)
            val negative = read(frame(0x7F, service, 0x78) + "\r" + frame(0x7F, service, 0x31))
            assertEquals(KwpLocalStatus.NEGATIVE_RESPONSE, negative.status)
            assertEquals(listOf(0x78, 0x31), negative.negativeCodes)
            assertEquals(2, negative.frames.size)
        }
    }

    @Test fun fullPassStartsWithPriorityAndTracksContextForEachIdentifier() = runTest {
        val commands = mutableListOf<KwpExplorerRead>()
        val saved = mutableListOf<KwpExplorerRead>()
        val discoveryIds = mutableListOf<Int>()
        val plan = KwpExplorerPlan.range(KwpLocalRange.FULL)
        val result = KwpLocalDiscovery.scan(plan, { true }, query = { request ->
            assertEquals(commands, saved)
            commands += request
            if (request.identifier in 0xB0..0xB1) sample(request) else reply(request, frame(0x7F, 0x21, 0x31))
        }, save = { sample, role, observation ->
            saved += sample.request
            if (role == KwpExplorerRole.DISCOVERY) {
                discoveryIds += sample.request.identifier
                assertEquals(0, observation.speed)
                assertEquals(EngineStateCandidate.RUNNING, observation.engineState)
                assertNotNull(observation.speedCommandId)
                assertNotNull(observation.engineCommandId)
            }
        })

        assertEquals(KwpLocalEnd.COMPLETED, result)
        assertEquals(listOf("21B0", "21B1", "21B3"), commands.take(3).map { it.wire })
        assertEquals((0xB3..0xBF).toList(), discoveryIds.take(13))
        assertEquals((0..255).toList(), discoveryIds.sorted())
        assertTrue(commands.all { it.wire.matches(Regex("21[0-9A-F]{2}")) && !it.retryable })
    }

    @Test fun readPlansSendEachRequestedCommandOnce() = runTest {
        val requests = listOf(
            KwpExplorerPlan.identification() to listOf("1A80", "1A81", "1A90", "1A91", "1A9A"),
            KwpExplorerPlan.single(0xDF) to listOf("21DF"),
            KwpExplorerPlan.observedProfile() to listOf("2140", "2100", "2101", "2102", "1A80", "21DF", "2130", "21A8", "2150"),
            KwpExplorerPlan.knownReads() to listOf(
                "2140", "2100", "2101", "2102", "1A80", "21DF", "2130", "21A8", "2150",
                "21B0", "21B1", "21B2", "1A81", "1A90"
            )
        )
        for ((plan, expected) in requests) {
            val actual = mutableListOf<String>()
            val end = KwpLocalDiscovery.scan(plan, { true }, { sample(it) }) { exchange, role, _ ->
                if (role in listOf(KwpExplorerRole.IDENTIFICATION, KwpExplorerRole.DISCOVERY)) {
                    assertEquals(KwpLocalStatus.SUPPORTED, exchange.status)
                    actual += exchange.request.wire
                }
            }
            assertEquals(KwpLocalEnd.COMPLETED, end)
            assertEquals(expected, actual)
        }
    }

    @Test fun movingAndUnrecognizedSpeedStopBeforeExperimentalCommands() = runTest {
        for ((speed, length, expected) in listOf(
            Triple(1, 28, KwpLocalEnd.VEHICLE_MOVING), Triple(0, 27, KwpLocalEnd.SPEED_UNVERIFIED),
            Triple(255, 28, KwpLocalEnd.SPEED_UNVERIFIED)
        )) {
            val saved = mutableListOf<String>()
            val end = KwpLocalDiscovery.scan(KwpExplorerPlan.single(0xB3), { true },
                { sample(it, speed, length) }) { exchange, _, _ -> saved += exchange.request.wire }
            assertEquals(expected, end)
            assertEquals(listOf("21B0"), saved)
        }
    }

    @Test fun suddenSilenceOrMovementDetectedByLivenessEndsPass() = runTest {
        for ((check, expected) in listOf(
            0 to KwpLocalEnd.COMPLETED, 1 to KwpLocalEnd.VEHICLE_MOVING, -1 to KwpLocalEnd.ECU_UNREACHABLE
        )) {
            var b0Reads = 0
            val results = mutableListOf<Pair<String, KwpExplorerRole>>()
            val end = KwpLocalDiscovery.scan(KwpExplorerPlan.range(KwpLocalRange.PRIORITY), { true }, query = { request ->
                when {
                    request == KwpLocalRead(0xB4) -> reply(request, "NO DATA", ReplyStatus.NO_DATA)
                    request == KwpLocalRead(0xB0) && b0Reads++ > 0 ->
                        if (check < 0) reply(request, "NO DATA", ReplyStatus.NO_DATA) else sample(request, check)
                    else -> sample(request)
                }
            }, save = { exchange, role, _ -> results += exchange.request.wire to role })
            assertEquals(expected, end)
            assertEquals("21B0" to KwpExplorerRole.LIVENESS, results[4])
            assertEquals(if (check == 0) 17 else 5, results.size)
        }
    }

    @Test fun stopsWhenParkedEngineStartsBetweenChecksOrItsStateIsUnknown() = runTest {
        for ((newState, expected) in listOf(
            2 to KwpLocalEnd.ENGINE_STATE_CHANGED, 255 to KwpLocalEnd.ENGINE_STATE_UNVERIFIED
        )) {
            var checks = 0
            var clock = 0L
            val commands = mutableListOf<String>()
            val result = KwpLocalDiscovery.scan(KwpExplorerPlan.range(KwpLocalRange.PRIORITY), { true }, query = {
                commands += it.wire
                if (it.wire == "21B3") clock += 2_000_000_000L
                sample(it, engine = if (checks == 1) 0 else newState)
            }, nowNanos = { clock }) { _, role, _ ->
                if (role == KwpExplorerRole.PARKED_CHECK) checks++
            }
            assertEquals(expected, result)
            assertEquals(listOf("21B0", "21B1", "21B3", "21B0", "21B1"), commands)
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
                    val request = bytes.decodeToString().trim()
                    sent += request
                    val response = when (request) {
                        "21B0", "21B1" -> sample(KwpLocalRead(request.takeLast(2).toInt(16))).body + "\r>"
                        "21B3" -> frame(0x7F, 0x21, 0x78) + if (pending) "\r>" else ""
                        else -> error("Unexpected TX $request")
                    }
                    responses.send(response.encodeToByteArray())
                }

                override fun close() { responses.close() }
            }
            val wire = mutableListOf<WireEvent>()
            val engine = ElmEngine(transport, backgroundScope, record = { wire += it }, timeoutOverrideMs = 100)
            val saved = mutableListOf<KwpLocalExchange>()

            try {
                val end = KwpLocalDiscovery.scan(KwpExplorerPlan.range(KwpLocalRange.PRIORITY), { true },
                    { engine.execute(it) }) { exchange, role, _ ->
                    if (role == KwpExplorerRole.DISCOVERY) saved += exchange
                }
                assertEquals(KwpLocalEnd.ADAPTER_TIMEOUT, end)
                assertEquals(listOf("21B0", "21B1", "21B3"), sent)
                val attempt = saved.single()
                assertEquals(KwpLocalStatus.ADAPTER_TIMEOUT, attempt.status)
                assertEquals(if (pending) listOf(0x78) else emptyList<Int>(), attempt.negativeCodes)
                assertEquals(listOf("TX", "RX"), wire.filter { it.commandId == attempt.reply.commandId }.map { it.direction })
                assertTrue(runCatching { engine.execute(KwpLocalRead(0xB4)) }.isFailure)
            } finally { engine.close() }
        }
    }
}
