package dev.rexton.core

import org.junit.Assert.*
import org.junit.Test
class KwpFieldSemanticsTest {
    private fun block(data:List<Int>,command:LegacyKwpCommand=LegacyKwpCommand.BLOCK_B1):KwpBlock {
        val bytes=listOf(0x80 or(data.size+2),0xF1,0x10,0x61,if(command==LegacyKwpCommand.BLOCK_B0)0xB0 else 0xB1)+data
        val raw=(bytes+listOf(bytes.sum() and 255)).joinToString(""){"%02X".format(it)}
        return KwpResponses.parse(ElmReply(command,raw,ReplyStatus.OK,1,1))
    }
    private fun fields(total:Int,pilot:Int,main:Int)=KwpFieldInspector.inspect(block(MutableList(45){0}.apply{this[2]=total;this[19]=pilot;this[20]=main}))
    @Test fun fuelCandidatesKeepTheirDifferentSourceRoles() {
        val rows=fields(79,20,75)
        assertEquals(39.5,rows.single{it.id=="injection_b1_2"}.value!!,0.0)
        assertEquals(2.0,rows.single{it.id=="pilot_b1_19"}.value!!,0.0)
        assertEquals(37.5,rows.single{it.id=="injection_b1_20"}.value!!,0.0)
        assertEquals("TOTAL_FUEL_QUANTITY_CANDIDATE",rows.single{it.id=="injection_b1_2"}.roleCandidate)
        assertEquals("CALCULATED_MAIN_FUEL_QUANTITY_CANDIDATE",rows.single{it.id=="injection_b1_20"}.roleCandidate)
    }
    @Test fun sumResidualUsesAllThreeOffsetsInTheSameFrame() {
        val balance=fields(79,20,75).single{it.id=="fuel_sum_residual_b1"}
        assertEquals(0.0,balance.value!!,0.0);assertEquals(listOf(2,19,20),balance.byteOffsets)
        assertEquals(listOf(79,20,75),balance.raw);assertEquals("RELATIONSHIP_ONLY",balance.status)
        assertNull(balance.sourceLine);assertEquals(4,balance.sources.size)
        assertEquals(.3,fields(15,12,12).single{it.id==balance.id}.value!!,.000001)
    }
    @Test fun legitimateZeroAndNegativeResidualDoNotBecomeMissingOrGetClamped() {
        assertEquals(0.0,fields(0,0,0).single{it.id=="fuel_sum_residual_b1"}.value!!,0.0)
        assertEquals(-1.0,fields(2,20,0).single{it.id=="fuel_sum_residual_b1"}.value!!,0.0)
    }
    @Test fun ffInAnyInputCannotProduceANumericResidual() {
        for(values in listOf(Triple(255,20,75),Triple(79,255,75),Triple(79,20,255))) {
            val row=fields(values.first,values.second,values.third).single{it.id=="fuel_sum_residual_b1"}
            assertNull(row.value);assertEquals("UNVERIFIED_RAW_FF",row.status)
        }
    }
    @Test fun pressureDefinitionsDoNotClaimAConfirmedBoostTarget() {
        val sensor=KwpFieldInspector.inspect(block(List(28){100},LegacyKwpCommand.BLOCK_B0)).single{it.id=="pressure_b0_3"}
        val calculated=fields(0,0,0).single{it.id=="pressure_b1_7"}
        assertEquals("ABSOLUTE_PRESSURE_SENSOR_CANDIDATE",sensor.roleCandidate)
        assertEquals("RELATED_ABSOLUTE_PRESSURE_CANDIDATE",calculated.roleCandidate)
        assertFalse(calculated.roleCandidate.contains("TARGET"));assertEquals("бар",calculated.unit)
        assertTrue(sensor.sources.contains(KwpFieldInspector.TRAINING))
    }
    @Test fun tailNumbersArePositionsAndDoNotAssignTheFifthCylinder() {
        val rows=fields(0,0,0).filter{it.id.startsWith("b1_word_")}
        assertEquals(5, rows.size)
        assertTrue(rows.all { it.value == 0.0 && it.unit == null })
        assertTrue(rows.all { it.title.startsWith("Счётчик MDP · позиция") })
        assertEquals("MDP_COUNT_CANDIDATE_POSITION_NOT_CYLINDER", rows.last().roleCandidate)
        assertTrue(rows.all { KwpFieldInspector.SCANDOC_MAP in it.sources })
    }
    @Test fun gaugeUsesB0SensorAndBarometerFromSameFrame() {
        val data = MutableList(28) { 0 }.apply {
            this[2] = 250
            this[3] = 248
            this[10] = 99
        }
        val rows = KwpFieldInspector.inspect(block(data, LegacyKwpCommand.BLOCK_B0)).associateBy { it.id }
        assertNull(rows.getValue("pressure_b0_2").value)
        val gauge = rows.getValue("boost_gauge_b0")
        assertEquals(listOf(3, 10), gauge.byteOffsets)
        assertEquals(1.49, gauge.value!!, 0.001)
        data[10] = 0xFF
        assertNull(KwpFieldInspector.inspect(block(data, LegacyKwpCommand.BLOCK_B0))
            .single { it.id == "boost_gauge_b0" }.value)
    }

    @Test fun aCopiedValidStatusCannotBypassRawFrameVerification() {
        val valid=block(List(45){0});val damaged=valid.copy(reply=valid.reply.copy(body=valid.reply.body.dropLast(2)+"00"))
        assertEquals("RAW_RECEIVED",damaged.status);assertTrue(KwpFieldInspector.inspect(damaged).isEmpty())
    }
}
