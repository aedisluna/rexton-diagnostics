package dev.rexton.core
// Offline fixture. Excluded from the APK distributed to the vehicle owner.

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

enum class ActiveTestState {
    IDLE, PRECHECK, STARTING, ACTIVE, STOPPING, VERIFYING, COMPLETE, FAILED, UNKNOWN_STATE
}

internal data class ActiveTestIdentity(val ecuFamily: String, val softwareVersion: String, val session: String)

internal data class ActiveTestSnapshot(
    val identity: ActiveTestIdentity,
    val measuredAtMs: Long,
    val speedKmh: Int?,
    val engineRunning: Boolean?,
    val voltage: Double?,
    val connectionEpoch: Long,
    val connected: Boolean,
    val abortSignals: Set<String> = emptySet()
)

internal data class ActivePreconditions(
    val maxSampleAgeMs: Long,
    val engineRunning: Boolean?,
    val minVoltage: Double,
    val maxVoltage: Double
) {
    fun evaluate(snapshot: ActiveTestSnapshot, identity: ActiveTestIdentity, nowMs: Long): String? = when {
        !snapshot.connected -> "LINK_LOST"
        snapshot.identity != identity -> "ECU_OR_SESSION_MISMATCH"
        nowMs - snapshot.measuredAtMs !in 0..maxSampleAgeMs -> "STALE_PRECONDITIONS"
        snapshot.speedKmh != 0 -> "VEHICLE_NOT_CONFIRMED_STATIONARY"
        engineRunning != null && snapshot.engineRunning != engineRunning -> "ENGINE_CONDITION"
        snapshot.voltage == null || snapshot.voltage !in minVoltage..maxVoltage -> "VOLTAGE_CONDITION"
        else -> null
    }
}

/** Opaque identifiers are resolved only by an explicitly bound test port. */
internal data class ActiveTestStep(val request: String, val expectedResponse: String)
internal data class ActiveTestKeepalive(val step: ActiveTestStep, val intervalMs: Long)

internal data class ActiveTestDefinition(
    val id: String,
    val identity: ActiveTestIdentity,
    val sourceEvidence: String,
    val preconditions: ActivePreconditions,
    val start: ActiveTestStep,
    val stop: ActiveTestStep,
    val result: ActiveTestStep?,
    val telemetry: List<ActiveTestStep>,
    val maxDurationMs: Long,
    val keepalive: ActiveTestKeepalive?,
    val abortConditions: Set<String>,
    val verificationProcedure: String,
    val responseTimeoutMs: Long,
    val sampleIntervalMs: Long
) {
    init {
        require(id.isNotBlank() && sourceEvidence.isNotBlank() && verificationProcedure.isNotBlank())
        require(identity.ecuFamily.isNotBlank() && identity.softwareVersion.isNotBlank() && identity.session.isNotBlank())
        require(maxDurationMs > 0 && responseTimeoutMs > 0 && sampleIntervalMs > 0)
        require(keepalive == null || keepalive.intervalMs > 0)
        require((telemetry + listOfNotNull(start, stop, result, keepalive?.step)).all {
            it.request.isNotBlank() && it.expectedResponse.isNotBlank()
        })
        require(abortConditions.containsAll(requiredAborts))
    }

    companion object {
        val requiredAborts = setOf("LINK_LOST", "SESSION_CHANGED", "PRECONDITIONS_CHANGED", "USER_STOP", "DEADLINE")
    }
}

internal sealed interface ActiveTestReply {
    data class Response(val token: String) : ActiveTestReply
    data class Negative(val code: Int) : ActiveTestReply
    data object AdapterTimeout : ActiveTestReply
    data object KLineNoResponse : ActiveTestReply
    data object LinkLost : ActiveTestReply
}

internal interface ActiveTestPort {
    fun snapshot(): ActiveTestSnapshot
    suspend fun send(request: String)
    suspend fun receive(): ActiveTestReply
}

internal class ActiveTestConsent internal constructor(
    val testId: String,
    val identity: ActiveTestIdentity,
    val connectionEpoch: Long,
    val grantedMs: Long,
    private val issuer: Any
) {
    fun issuedBy(authority: Any): Boolean = issuer === authority
    private val used = java.util.concurrent.atomic.AtomicBoolean(false)
    fun consume(): Boolean = used.compareAndSet(false, true)
}

internal data class ActiveTestOutcome(val state: ActiveTestState, val reason: String? = null)

/**
 * Session owner holds the shared bus lease for the complete run. The shipping catalogue is empty
 * and has no BLE/K-line port. The bench provides both a catalogue and an exclusive test port.
 */
internal class ActiveTestEngine(
    private val bus: Mutex,
    private val definitions: Map<String, ActiveTestDefinition> = emptyMap(),
    private val enabled: Boolean = false,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onState: (ActiveTestOutcome) -> Unit = {}
) {
    private val authority = Any()
    private val stateFlow = MutableStateFlow(ActiveTestOutcome(ActiveTestState.IDLE))
    val state = stateFlow.asStateFlow()
    @Volatile private var stopRequested = false
    private enum class Result { ACCEPTED, REJECTED, TIMEOUT, KLINE_NO_RESPONSE, LINK_LOST, UNEXPECTED }

    private fun ActiveTestDefinition.check(snapshot: ActiveTestSnapshot): String? =
        preconditions.evaluate(snapshot, identity, nowMs()) ?: snapshot.abortSignals.sorted().firstOrNull { it in abortConditions }

    fun consent(id: String, confirmed: Boolean, snapshot: ActiveTestSnapshot): ActiveTestConsent? {
        val definition = definitions[id] ?: return null
        if (!enabled || !confirmed || state.value.state == ActiveTestState.UNKNOWN_STATE ||
            definition.check(snapshot) != null) return null
        return ActiveTestConsent(id, snapshot.identity, snapshot.connectionEpoch, nowMs(), authority)
    }

    fun requestStop() { stopRequested = true }

    suspend fun run(id: String, consent: ActiveTestConsent?, port: ActiveTestPort): ActiveTestOutcome {
        val definition = definitions[id]
        if (!enabled || definition == null) return ActiveTestOutcome(ActiveTestState.FAILED, "UNCONFIRMED_DEFINITION")
        if (!bus.tryLock()) return ActiveTestOutcome(ActiveTestState.FAILED, "BUS_OCCUPIED")
        var mayBeActive = false
        try {
            if (state.value.state == ActiveTestState.UNKNOWN_STATE) return state.value
            stopRequested = false
            transition(ActiveTestState.PRECHECK)
            val snapshot = port.snapshot()
            if (consent == null || consent.testId != id || consent.identity != snapshot.identity ||
                consent.connectionEpoch != snapshot.connectionEpoch || !consent.issuedBy(authority) ||
                nowMs() - consent.grantedMs !in 0..definition.preconditions.maxSampleAgeMs || !consent.consume()
            ) return transition(ActiveTestState.FAILED, "CONSENT_REQUIRED")
            definition.check(snapshot)?.let {
                return transition(ActiveTestState.FAILED, it)
            }

            fun canAddressOriginalController(current: ActiveTestSnapshot) =
                current.connected && current.connectionEpoch == snapshot.connectionEpoch && current.identity == definition.identity

            if (stopRequested) return transition(ActiveTestState.FAILED, "USER_STOP_BEFORE_START")
            transition(ActiveTestState.STARTING)
            if (!canAddressOriginalController(port.snapshot())) {
                return transition(ActiveTestState.FAILED, "LINK_OR_SESSION_CHANGED")
            }
            mayBeActive = true
            val deadline = nowMs() + definition.maxDurationMs
            val start = exchange(port, definition.start, minOf(definition.responseTimeoutMs, definition.maxDurationMs))
            if (start == Result.REJECTED) return transition(ActiveTestState.FAILED, "START_REJECTED")
            if (start != Result.ACCEPTED) return transition(ActiveTestState.UNKNOWN_STATE, "START_${start.name}")

            transition(ActiveTestState.ACTIVE)
            var nextSamples = nowMs()
            var nextKeepalive = definition.keepalive?.let { nowMs() + it.intervalMs } ?: Long.MAX_VALUE
            val reason: String
            activeLoop@ while (true) {
                val current = port.snapshot()
                if (!canAddressOriginalController(current)) return transition(ActiveTestState.UNKNOWN_STATE, "LINK_OR_SESSION_CHANGED")
                val condition = definition.check(current)
                val now = nowMs()
                if (stopRequested || now >= deadline || condition != null) {
                    reason = if (stopRequested) "USER_STOP" else condition ?: "DEADLINE"
                    break
                }
                if (now >= nextKeepalive) {
                    val keepalive = checkNotNull(definition.keepalive)
                    val result = exchange(port, keepalive.step, minOf(definition.responseTimeoutMs, deadline - now))
                    if (result in listOf(Result.REJECTED, Result.UNEXPECTED)) {
                        reason = "KEEPALIVE_${result.name}"
                        break
                    }
                    if (result != Result.ACCEPTED) return transition(ActiveTestState.UNKNOWN_STATE, "KEEPALIVE_${result.name}")
                    nextKeepalive = nowMs() + keepalive.intervalMs
                }
                if (nowMs() >= nextSamples && nowMs() < deadline) {
                    for (step in definition.telemetry) {
                        val remaining = deadline - nowMs()
                        if (remaining <= 0 || stopRequested) break
                        val latest = port.snapshot()
                        if (!canAddressOriginalController(latest)) return transition(ActiveTestState.UNKNOWN_STATE, "LINK_OR_SESSION_CHANGED")
                        val changed = definition.check(latest)
                        if (changed != null) {
                            reason = changed
                            break@activeLoop
                        }
                        val result = exchange(port, step, minOf(definition.responseTimeoutMs, remaining))
                        if (result in listOf(Result.REJECTED, Result.UNEXPECTED)) {
                            reason = "TELEMETRY_${result.name}"
                            break@activeLoop
                        }
                        if (result != Result.ACCEPTED) return transition(ActiveTestState.UNKNOWN_STATE, "TELEMETRY_${result.name}")
                    }
                    nextSamples = nowMs() + definition.sampleIntervalMs
                }
                val next = minOf(nextKeepalive, nextSamples, deadline, nowMs() + definition.sampleIntervalMs)
                if (next > nowMs() && !stopRequested) delay(next - nowMs())
            }

            transition(ActiveTestState.STOPPING, reason)
            if (!canAddressOriginalController(port.snapshot())) {
                return transition(ActiveTestState.UNKNOWN_STATE, "LINK_OR_SESSION_CHANGED")
            }
            val stop = exchange(port, definition.stop, definition.responseTimeoutMs)
            if (stop != Result.ACCEPTED) return transition(ActiveTestState.UNKNOWN_STATE, "STOP_${stop.name}")
            transition(ActiveTestState.VERIFYING)
            if (!canAddressOriginalController(port.snapshot())) {
                return transition(ActiveTestState.UNKNOWN_STATE, "LINK_OR_SESSION_CHANGED")
            }
            val result = definition.result?.let { exchange(port, it, definition.responseTimeoutMs) }
            if (result != null && result != Result.ACCEPTED) {
                return transition(ActiveTestState.UNKNOWN_STATE, "VERIFY_${result.name}")
            }
            if (!canAddressOriginalController(port.snapshot())) {
                return transition(ActiveTestState.UNKNOWN_STATE, "LINK_OR_SESSION_CHANGED")
            }
            mayBeActive = false
            return transition(ActiveTestState.COMPLETE, reason)
        } catch (e: CancellationException) {
            if (mayBeActive) transition(ActiveTestState.UNKNOWN_STATE, "OPERATION_CANCELLED")
            else transition(ActiveTestState.FAILED, "OPERATION_CANCELLED")
            throw e
        } catch (_: Exception) {
            return transition(if (mayBeActive) ActiveTestState.UNKNOWN_STATE else ActiveTestState.FAILED, "PORT_FAILURE")
        } finally {
            bus.unlock()
        }
    }

    private suspend fun exchange(port: ActiveTestPort, step: ActiveTestStep, timeoutMs: Long): Result {
        return withTimeoutOrNull(timeoutMs) {
            port.send(step.request)
            var reply = port.receive()
            while (reply is ActiveTestReply.Negative && reply.code == 0x78) reply = port.receive()
            when (reply) {
                is ActiveTestReply.Response -> if (reply.token == step.expectedResponse) Result.ACCEPTED else Result.UNEXPECTED
                is ActiveTestReply.Negative -> Result.REJECTED
                ActiveTestReply.AdapterTimeout -> Result.TIMEOUT
                ActiveTestReply.KLineNoResponse -> Result.KLINE_NO_RESPONSE
                ActiveTestReply.LinkLost -> Result.LINK_LOST
            }
        } ?: Result.TIMEOUT
    }

    private fun transition(state: ActiveTestState, reason: String? = null): ActiveTestOutcome =
        ActiveTestOutcome(state, reason).also { stateFlow.value = it; onState(it) }
}

/** Intentionally empty until an exact software version has independent start/stop evidence. */
object ActiveTestAvailability {
    val verifiedVehicleDefinitions: Set<String> = emptySet()
}
