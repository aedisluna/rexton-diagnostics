package dev.rexton.core

/**
 * D27DT estimate. Only consecutive running samples contribute. The litres used
 * for L/100 km and the distance always cover exactly the same intervals.
 */
data class FuelTotals(
    val litres: Double = 0.0,
    val runningMs: Long = 0,
    val pairedLitres: Double = 0.0,
    val pairedMs: Long = 0,
    val km: Double = 0.0,
    val stationaryLitres: Double = 0.0,
    val stationaryMs: Long = 0
) {
    val per100: Double? get() = if (km >= 0.1) pairedLitres * 100 / km else null
    val hourly: Double? get() = if (runningMs > 0) litres * HOUR_MS / runningMs else null
    val averageSpeed: Double? get() = if (pairedMs > 0) km * HOUR_MS / pairedMs else null
    operator fun plus(other: FuelTotals) = FuelTotals(
        litres + other.litres, runningMs + other.runningMs, pairedLitres + other.pairedLitres,
        pairedMs + other.pairedMs, km + other.km, stationaryLitres + other.stationaryLitres,
        stationaryMs + other.stationaryMs
    )
}

private const val HOUR_MS = 3_600_000.0

class FuelTracker {
    private data class Point(val timeMs: Long, val rate: Double, val speed: Int?)
    private var speedSample: Pair<Long, Int>? = null
    private var previous: Point? = null
    private var epoch: Long? = null
    private var lastTime: Long? = null
    var totals = FuelTotals()
        private set
    val lastRate: Double? get() = previous?.rate
    val lastRateAt: Long? get() = previous?.timeMs

    fun interrupt() {
        speedSample = null
        previous = null
        lastTime = null
    }

    /** Input is the output of KwpResponses.parse, including its validation status. */
    fun accept(block: KwpBlock, timeMs: Long, connectionEpoch: Long) {
        val command = KwpResponses.baseCommand(block.reply.command)
        if (command != LegacyKwpCommand.BLOCK_B0 && command != LegacyKwpCommand.BLOCK_B1) return
        if (epoch != connectionEpoch || lastTime?.let { timeMs <= it } == true) interrupt()
        epoch = connectionEpoch
        lastTime = timeMs
        val payload = block.messages.firstOrNull()?.takeIf {
            block.status == "RAW_RECEIVED" && it.ecu == "10"
        }?.payload
        if (command == LegacyKwpCommand.BLOCK_B0) {
            speedSample = payload?.takeIf { it.size == 30 }?.get(2 + 21)
                ?.takeUnless { it == 255 }?.let { timeMs to it }
            return
        }
        val speed = speedSample?.takeIf { timeMs - it.first in 0..1500 }?.second
        speedSample = null // never reuse a stale B0 for a later B1
        if (payload == null || payload.size != 47 || payload[2 + 2] == 255 ||
            payload[2 + 3] !in 1..254 || KwpResearchProfile.state(block) != EngineStateCandidate.RUNNING) {
            interrupt()
            return
        }
        val mgPerCylinder = payload[2 + 2] / 2.0
        val rpm = payload[2 + 3] * 32
        // Four-stroke engine, five cylinders. Assumed fuel density 0.834 kg/L.
        val rate = mgPerCylinder * rpm * 5 * 30 / 834_000.0
        val before = previous
        previous = Point(timeMs, rate, speed)
        if (before == null) return
        val dt = timeMs - before.timeMs
        if (dt !in 1..3000) return
        val litres = (rate + before.rate) * 0.5 * dt / HOUR_MS
        val paired = speed != null && before.speed != null
        val stopped = speed == 0 && before.speed == 0
        totals += FuelTotals(
            litres, dt, if (paired) litres else 0.0, if (paired) dt else 0,
            if (speed != null && before.speed != null) (speed + before.speed) * 0.5 * dt / HOUR_MS else 0.0,
            if (stopped) litres else 0.0, if (stopped) dt else 0
        )
    }
}
