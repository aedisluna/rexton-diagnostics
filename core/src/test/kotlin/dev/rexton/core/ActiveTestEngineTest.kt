package dev.rexton.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ActiveTestEngineTest {
    private val identity = ActiveTestIdentity("Virtual ECU fixture", "test-only", "bench")
    private val definition = ActiveTestDefinition(
        "bench", identity, "Synthetic fixture",
        ActivePreconditions(100, false, 10.0, 16.0),
        ActiveTestStep("fixture-start", "started"), ActiveTestStep("fixture-stop", "stopped"),
        ActiveTestStep("fixture-result", "verified"), listOf(ActiveTestStep("fixture-telemetry", "sample")),
        50, ActiveTestKeepalive(ActiveTestStep("fixture-keepalive", "alive"), 15),
        ActiveTestDefinition.requiredAborts, "Virtual positive acknowledgement", 25, 10
    )

    private class VirtualPort(var observation: ActiveTestSnapshot) : ActiveTestPort {
        val history = mutableListOf<String>()
        val answers = mutableMapOf<String, List<ActiveTestReply>>()
        var afterSend: (String) -> Unit = {}
        var responses = ArrayDeque<ActiveTestReply>()
        override fun snapshot() = observation
        override suspend fun send(request: String) {
            history += request
            responses = ArrayDeque(answers.getValue(request))
            afterSend(request)
        }
        override suspend fun receive(): ActiveTestReply = responses.removeFirstOrNull() ?: awaitCancellation()
    }

    private fun port(): VirtualPort = VirtualPort(ActiveTestSnapshot(identity, 0, 0, false, 13.5, 1, true)).apply {
        answers.putAll(mapOf(
            "fixture-start" to listOf(ActiveTestReply.Response("started")),
            "fixture-stop" to listOf(ActiveTestReply.Response("stopped")),
            "fixture-result" to listOf(ActiveTestReply.Response("verified")),
            "fixture-telemetry" to listOf(ActiveTestReply.Response("sample")),
            "fixture-keepalive" to listOf(ActiveTestReply.Response("alive"))
        ))
    }

    private fun TestScope.engine(bus: Mutex = Mutex(), onState: (ActiveTestOutcome) -> Unit = {}) =
        ActiveTestEngine(bus, mapOf(definition.id to definition), true, { testScheduler.currentTime }, onState)

    @Test fun requiresEnabledCatalogueVerifiedIdentityFreshInputsAndConsent() = runTest {
        val port = port()
        val disabled = ActiveTestEngine(Mutex())
        assertNull(disabled.consent("bench", true, port.snapshot()))
        assertEquals("UNCONFIRMED_DEFINITION", disabled.run("bench", null, port).reason)
        val engine = engine()
        assertNull(engine.consent("unknown", true, port.snapshot()))
        assertNull(engine.consent("bench", false, port.snapshot()))
        assertEquals("CONSENT_REQUIRED", engine.run("bench", null, port).reason)
        val consent = engine.consent("bench", true, port.snapshot())
        port.observation = port.observation.copy(measuredAtMs = -500)
        assertEquals("STALE_PRECONDITIONS", engine.run("bench", consent, port).reason)
        assertTrue(port.history.isEmpty())
    }

    @Test fun pendingAwaitsFinalOnceAndHoldsTheBusThroughVerification() = runTest {
        val bus = Mutex()
        val transitions = mutableListOf<ActiveTestState>()
        val engine = engine(bus) {
            assertFalse("Polling must wait through ${it.state}", bus.tryLock())
            transitions += it.state
        }
        val port = port()
        port.answers["fixture-start"] = listOf(ActiveTestReply.Negative(0x78), ActiveTestReply.Negative(0x78),
            ActiveTestReply.Response("started"))
        val consent = engine.consent("bench", true, port.snapshot())
        val outcome = engine.run("bench", consent, port)
        assertEquals(ActiveTestState.COMPLETE, outcome.state)
        assertEquals(listOf(ActiveTestState.PRECHECK, ActiveTestState.STARTING, ActiveTestState.ACTIVE,
            ActiveTestState.STOPPING, ActiveTestState.VERIFYING, ActiveTestState.COMPLETE), transitions)
        assertEquals(1, port.history.count { it == "fixture-start" })
        assertTrue("fixture-keepalive" in port.history)
        assertEquals(listOf("fixture-stop", "fixture-result"), port.history.takeLast(2))
        assertTrue(bus.tryLock())
        bus.unlock()
        assertEquals("CONSENT_REQUIRED", engine.run("bench", consent, port).reason)
    }

    @Test fun startRejectionAndBusContentionSendNoFurtherRequests() = runTest {
        val bus = Mutex(locked = true)
        val engine = engine(bus)
        val port = port()
        val consent = engine.consent("bench", true, port.snapshot())
        assertEquals("BUS_OCCUPIED", engine.run("bench", consent, port).reason)
        assertTrue(port.history.isEmpty())
        bus.unlock()
        port.answers["fixture-start"] = listOf(ActiveTestReply.Negative(0x22))
        assertEquals("START_REJECTED", engine.run("bench", consent, port).reason)
        assertEquals(listOf("fixture-start"), port.history)
    }

    @Test fun explicitStopAndConditionsChangeUseOnlyTheVerifiedStop() = runTest {
        for (manual in listOf(false, true)) {
            val engine = engine()
            val port = port().apply {
                observation = observation.copy(measuredAtMs = testScheduler.currentTime)
                afterSend = { if (it == "fixture-telemetry") {
                    if (manual) engine.requestStop() else observation = observation.copy(speedKmh = 4)
                } }
            }
            val outcome = engine.run("bench", engine.consent("bench", true, port.snapshot()), port)
            assertEquals(ActiveTestState.COMPLETE, outcome.state)
            assertEquals(if (manual) "USER_STOP" else "VEHICLE_NOT_CONFIRMED_STATIONARY", outcome.reason)
            assertEquals(listOf("fixture-start", "fixture-telemetry", "fixture-stop", "fixture-result"), port.history)
        }
    }

    @Test fun lostBleKLineTimeoutAndRejectedStopLatchTheUnknownState() = runTest {
        for ((request, replies, expected) in listOf(
            Triple("fixture-start", listOf(ActiveTestReply.Negative(0x78)), "START_TIMEOUT"),
            Triple("fixture-telemetry", listOf(ActiveTestReply.LinkLost), "TELEMETRY_LINK_LOST"),
            Triple("fixture-telemetry", listOf(ActiveTestReply.KLineNoResponse), "TELEMETRY_KLINE_NO_RESPONSE"),
            Triple("fixture-stop", listOf(ActiveTestReply.Negative(0x22)), "STOP_REJECTED")
        )) {
            val engine = engine()
            val port = port().apply {
                observation = observation.copy(measuredAtMs = testScheduler.currentTime)
                answers[request] = replies
            }
            val initial = engine.consent("bench", true, port.snapshot())
            assertEquals(ActiveTestOutcome(ActiveTestState.UNKNOWN_STATE, expected),
                engine.run("bench", initial, port))
            val commands = port.history.toList()
            port.observation = port.observation.copy(connectionEpoch = 2, measuredAtMs = testScheduler.currentTime)
            assertNull(engine.consent("bench", true, port.snapshot()))
            assertEquals(ActiveTestState.UNKNOWN_STATE, engine.run("bench", initial, port).state)
            assertEquals(commands, port.history)
            assertEquals(1, commands.count { it == "fixture-start" })
        }
    }

    @Test fun connectionChangeBeforeVerificationDoesNotQueryReplacementController() = runTest {
        val port = port()
        val engine = engine {
            if (it.state == ActiveTestState.VERIFYING) {
                port.observation = port.observation.copy(connectionEpoch = 2)
            }
        }
        val outcome = engine.run("bench", engine.consent("bench", true, port.snapshot()), port)
        assertEquals(ActiveTestOutcome(ActiveTestState.UNKNOWN_STATE, "LINK_OR_SESSION_CHANGED"), outcome)
        assertEquals("fixture-stop", port.history.last())
        assertFalse("fixture-result" in port.history)
    }

    @Test fun virtualElmIntegrationKeepsThePendingReadOnTheOriginalCommand() = runTest {
        fun frame(payload: List<Int>): String {
            val bytes = listOf(0x80 + payload.size, 0xF1, 0x10) + payload
            return (bytes + (bytes.sum() and 255)).joinToString("") { "%02X".format(it) }
        }
        val rx = Channel<ByteArray>(Channel.UNLIMITED)
        val tx = mutableListOf<String>()
        val transport = object : ElmTransport {
            override val incoming = rx.receiveAsFlow()
            override val name = "Virtual ECU (read-only fixture)"
            override fun close() { rx.close() }
            override suspend fun write(bytes: ByteArray) {
                val command = bytes.decodeToString().trim()
                tx += command
                val id = command.takeLast(2).toInt(16)
                if (id == 0xB3) rx.send((frame(listOf(0x7F, 0x21, 0x78)) + "\r>").encodeToByteArray())
                rx.send((frame(listOf(0x61, id, 1)) + "\r>").encodeToByteArray())
            }
        }
        val queue = ElmEngine(transport, backgroundScope, timeoutOverrideMs = 100)
        val engine = engine()
        val bench = port()
        var accepted: ActiveTestReply? = null
        val steps = listOf(definition.start, definition.stop, checkNotNull(definition.result),
            definition.telemetry.single(), checkNotNull(definition.keepalive).step)
        val port = object : ActiveTestPort {
            override fun snapshot() = bench.snapshot()
            override suspend fun send(request: String) {
                val index = steps.indexOfFirst { it.request == request }
                require(index >= 0)
                val read = KwpLocalRead(0xB3 + index)
                val result = KwpLocalDiscovery.interpret(read, queue.execute(read), 10.0)
                if (index == 0) assertEquals(listOf(0x78), result.negativeCodes)
                accepted = if (result.status == KwpLocalStatus.SUPPORTED)
                    ActiveTestReply.Response(steps[index].expectedResponse) else ActiveTestReply.AdapterTimeout
            }
            override suspend fun receive() = checkNotNull(accepted)
        }
        try {
            val result = engine.run("bench", engine.consent("bench", true, port.snapshot()), port)
            assertEquals(ActiveTestState.COMPLETE, result.state)
            assertEquals(1, tx.count { it == "21B3" })
            assertEquals(listOf("21B4", "21B5"), tx.takeLast(2))
        } finally { queue.close() }
    }
}
