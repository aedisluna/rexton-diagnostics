package dev.rexton.core

import org.junit.Assert.*
import org.junit.Test

class FuelTrackerTest {
    private val tracker = FuelTracker()
    private fun block(id: Int, data: List<Int>): KwpBlock {
        val bytes = listOf(0x80 + data.size + 2, 0xF1, 0x10, 0x61, id) + data
        val raw = (bytes + (bytes.sum() and 255)).joinToString("") { "%02X".format(it) }
        val command = if (id == 0xB0) LegacyKwpCommand.BLOCK_B0 else LegacyKwpCommand.BLOCK_B1
        return KwpResponses.parse(ElmReply(command, raw, ReplyStatus.OK, 1, 1))
    }

    private fun sample(at: Long, speed: Int? = 60, mgRaw: Int = 20, rpmByte: Int = 25,
                       state: Int = 2, epoch: Long = 1, lag: Long = 100) {
        if (speed != null) tracker.accept(block(0xB0, List(28) { if (it == 21) speed else 0 }), at - lag, epoch)
        val fields = mapOf(2 to mgRaw, 3 to rpmByte, 33 to state)
        tracker.accept(block(0xB1, List(45) { fields[it] ?: 0 }), at, epoch)
    }

    @Test fun integratesSpeedAndFiveCylinderFourStrokeInjection() {
        for (i in 0..12) sample(i * 1000L)
        val expected = 1.2 / 0.834 // 10 mg, 800 rpm
        val trip = tracker.totals
        assertEquals(12000L, trip.runningMs)
        assertEquals(0.2, trip.km, 1e-8)
        assertEquals(expected, trip.hourly!!, 1e-8)
        assertEquals(expected / 300, trip.litres, 1e-8)
        assertEquals(expected / 0.6, trip.per100!!, 1e-8)
        assertEquals(60.0, trip.averageSpeed!!, 1e-8)
    }

    @Test fun noDistanceDoesNotMeanZeroConsumption() {
        sample(0, 0)
        sample(1000, 0, mgRaw = 40)
        sample(2000, null)
        sample(4000, 60, lag = 1600)
        val trip = tracker.totals
        assertNull(trip.per100)
        assertEquals(1000L, trip.stationaryMs)
        assertEquals(4000L, trip.runningMs)
        assertEquals(1000L, trip.pairedMs)
        assertEquals(1.8 / 0.834 / 3600, trip.stationaryLitres, 1e-9)
        assertEquals(trip.stationaryLitres, trip.pairedLitres, 0.0)
    }

    @Test fun interruptionsUnknownBytesAndCrankingDoNotBridgeSamples() {
        sample(0)
        sample(1000, state = 1)
        sample(2000)
        sample(3000, mgRaw = 255)
        sample(4000)
        sample(5000, rpmByte = 0)
        sample(6000)
        sample(10000)
        sample(11000, epoch = 2)
        tracker.interrupt()
        sample(12000, epoch = 2)
        sample(1000, epoch = 2)
        tracker.accept(block(0xB1, listOf(1,2)), 1500, 2)
        assertNull(tracker.lastRate)
        assertEquals(FuelTotals(), tracker.totals)
        sample(2000, 255, epoch = 2)
        sample(3000, 255, epoch = 2)
        assertEquals(1000L, tracker.totals.runningMs)
        assertEquals(0L, tracker.totals.pairedMs)
    }

    @Test fun distanceWeightedAverageExcludesUnpairedFuelAndIncludesStops() {
        val a = FuelTotals(2.0, 2000, 1.0, 1000, 10.0)
        val b = FuelTotals(3.0, 3000, 3.0, 3000, 90.0)
        val stopped = FuelTotals(0.5, 1000, 0.5, 1000, 0.0, 0.5, 1000)
        assertEquals(4.5, (a + b + stopped).per100!!, 0.0)
        assertEquals(5.5, (a + b + stopped).litres, 0.0)
        assertNull(a.copy(km=0.099).per100)
    }
}
