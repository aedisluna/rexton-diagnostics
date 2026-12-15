package dev.rexton.core

import org.junit.Assert.*
import org.junit.Test

class PassiveDiagnosticsTest {
    private fun block(id: Int, at: Long, values: Map<Int, Int> = emptyMap(), size: Int? = null): KwpBlock {
        val n = size ?: mapOf(0xB0 to 28, 0xB1 to 45, 0xB2 to 26).getValue(id)
        val data = List(n) { values[it] ?: 0 }
        val bytes = listOf(0x80 or (n + 2), 0xF1, 0x10, 0x61, id) + data
        val raw = (bytes + (bytes.sum() and 255)).joinToString("") { "%02X".format(it) }
        val request = LegacyKwpCommand.entries.single { it.wire == "21%02X".format(id) }
        val timing = ExchangeTime("request", at, "response", at)
        return KwpResponses.parse(ElmReply(request, raw, ReplyStatus.OK, 1, at, timing))
    }

    @Test fun allTelemetryScenariosProduceRawSamplesForTheirBlocks() {
        for (scenario in PassiveScenario.entries) {
            val monitor = PassiveMonitor(scenario)
            val samples = listOf(0xB0, 0xB1, 0xB2).mapNotNull { id ->
                monitor.observe(block(id, 1L))
            }
            if (scenario == PassiveScenario.DTC_RECORDER) assertTrue(samples.isEmpty())
            else {
                assertTrue(scenario.name, samples.isNotEmpty())
                assertTrue(samples.all { it.rawFrames.isNotEmpty() && it.values.all { m -> m.raw.isNotEmpty() } })
            }
        }
        val differentLength = PassiveMonitor(PassiveScenario.PTC_LOAD).observe(block(0xB2, 1, size = 25))!!
        assertEquals("UNRECOGNIZED_LAYOUT", differentLength.status)
        assertTrue(differentLength.values.isEmpty())
        assertTrue(differentLength.rawFrames.isNotEmpty())
    }

    @Test fun pressureUsesAdjacentBlocksAndDecayStartsAtObservedStop() {
        val tracking = PassiveMonitor(PassiveScenario.RAIL_TRACKING)
        tracking.observe(block(0xB0, 1_000_000_000, mapOf(8 to 33)))
        val pair = tracking.observe(block(0xB1, 1_020_000_000, mapOf(9 to 30)))!!
        assertEquals(30, pair.derived["actual_minus_target_bar_candidate"])
        assertEquals(20.0, pair.derived["b0_b1_delta_ms"])
        assertTrue(tracking.observe(block(0xB1, 5_000_000_000, mapOf(9 to 30)))!!.derived.isEmpty())

        val decay = PassiveMonitor(PassiveScenario.RAIL_DECAY)
        assertTrue(decay.observe(block(0xB0, 1_000_000_000, mapOf(8 to 20)))!!.derived.isEmpty())
        decay.observe(block(0xB1, 1_010_000_000, mapOf(33 to 2)))
        decay.observe(block(0xB1, 2_000_000_000, mapOf(33 to 0)))
        val sample = decay.observe(block(0xB0, 3_000_000_000, mapOf(8 to 9)))!!
        assertEquals(1.0, sample.derived["seconds_after_observed_stop"])
        assertEquals(90, sample.derived["retained_pressure_bar_candidate"])
        decay.observe(block(0xB1, 4_000_000_000, mapOf(33 to 1)))
        assertTrue(decay.observe(block(0xB0, 5_000_000_000, mapOf(8 to 9)))!!.derived.isEmpty())
    }

    @Test fun relayAndBrakeMonitoringRetainRawStateAndDistinguishEvidence() {
        val ptc = PassiveMonitor(PassiveScenario.PTC_LOAD)
        ptc.observe(block(0xB2, 1, mapOf(14 to 1)))
        ptc.observe(block(0xB0, 10_000_000, mapOf(18 to 134)))
        val switched = ptc.observe(block(0xB2, 30_000_000, mapOf(15 to 1)))!!
        assertEquals(true, switched.derived["status_changed"])
        assertEquals(13.4, switched.derived["nearby_b0_voltage_v"])
        val relay = switched.values.single { it.id == "ptc_2" }
        assertEquals(MeasurementConfidence.HIGH_CONFIDENCE, relay.confidence)
        assertEquals(listOf(1), relay.raw)
        assertNull(relay.value)
        val brake = PassiveMonitor(PassiveScenario.BRAKE_SWITCH)
        val last = brake.observe(block(0xB2, 30_000_000, mapOf(2 to 1, 3 to 0, 4 to 1)))!!
        assertEquals(true, last.derived["brake_switch_pair_agrees"])
        assertEquals(false, last.derived["brake_safety_matches_pair"])
        assertTrue(brake.observe(block(0xB2, 40_000_000, mapOf(4 to 255)))!!.derived.isEmpty())
    }

    @Test fun mdpReportsObservedConditionsWithoutAssigningCylinderOrEndian() {
        val mdp = PassiveMonitor(PassiveScenario.MDP_LEARNING)
        for (i in 0..6) mdp.observe(block(0xB0, i * 1_000_000_000L,
            mapOf(1 to 70, 3 to 110, 12 to 127, 18 to 138, 21 to 70)))
        val sample = mdp.observe(block(0xB1, 6_000_000_001, mapOf(3 to 80, 39 to 0, 40 to 107)))!!
        assertEquals(true, sample.derived["mdp_conditions_candidate"])
        val word = sample.values.single { it.id == "mdp_slot_3" }
        assertEquals(listOf(0, 107), word.raw)
        assertNull(word.value)
        assertEquals(MeasurementConfidence.HYPOTHESIS, word.confidence)
    }
}
