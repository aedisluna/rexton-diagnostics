package dev.rexton.core

import org.junit.Assert.*
import org.junit.Test
class KwpFieldInspectorTest {
    private fun block(data:List<Int>,command:LegacyKwpCommand=LegacyKwpCommand.BLOCK_B1):KwpBlock {
        val bytes=listOf(0x80 or (data.size+2),0xF1,0x10,0x61,if(command==LegacyKwpCommand.BLOCK_B1)0xB1 else 0xB0)+data
        val raw=(bytes+listOf(bytes.sum() and 255)).joinToString(""){"%02X".format(it)}
        return KwpResponses.parse(ElmReply(command,raw,ReplyStatus.OK,1,1))
    }
    @Test fun decodesMdpByPositionAndKeepsTrimUnitsUnspecified() {
        val data = MutableList(45) { 0 }.apply {
            this[35] = 1
            this[36] = 2
            this[43] = 0xFE
            this[44] = 0xFF
            this[21] = 100
            this[32] = 200
        }
        val fields = KwpFieldInspector.inspect(block(data))
        val first = fields.single { it.id == "b1_word_1" }
        assertEquals(258, first.bigEndian)
        assertEquals(513, first.littleEndian)
        assertEquals(258.0, first.value!!, 0.0)
        val fifth = fields.single { it.id == "b1_word_5" }
        assertEquals(0xFEFF.toDouble(), fifth.value!!, 0.0)
        assertEquals(listOf(43, 44), fifth.byteOffsets)
        val firstTrim = fields.single { it.id == "offset_trim_b1_1" }
        val lastTrim = fields.single { it.id == "trim_b1_5" }
        assertEquals(100.0 * 999.9 / 255.0, firstTrim.value!!, 0.00001)
        assertEquals(200.0 * 999.9 / 255.0, lastTrim.value!!, 0.00001)
        assertNull(lastTrim.unit)
    }
    @Test fun separatesRelatedPressureFromBoostMapAndUsesScanDocDutyScale() {
        val data = MutableList(45) { 100 }.apply { this[8] = 150 }
        val fields = KwpFieldInspector.inspect(block(data))
        val related = fields.single { it.id == "pressure_b1_7" }
        assertEquals(1.0, related.value!!, 0.0)
        assertEquals(MeasurementConfidence.HYPOTHESIS, related.confidence)
        val map = fields.single { it.id == "boost_map_b1_8" }
        assertEquals(1.65, map.value!!, 0.00001)
        assertEquals(MeasurementConfidence.STATIC_SOURCE_SUPPORTED, map.confidence)
        val duty = fields.single { it.id == "boost_duty_b1_11" }
        assertEquals(39.2, duty.value!!, 0.00001)
        assertEquals("%", duty.unit)
    }
    @Test fun noNumbersFromUnrecognizedOrInvalidFramesAndFfStaysUnverified() {
        assertTrue(KwpFieldInspector.inspect(block(List(44){100})).isEmpty())
        val valid=block(List(45){255});assertTrue(KwpFieldInspector.inspect(valid).filter{it.raw.size==1 && it.roleCandidate!="PEDAL_SIGNAL_CANDIDATE"}.all{it.value==null && it.status=="UNVERIFIED_RAW_FF"})
        assertTrue(KwpFieldInspector.inspect(valid.copy(status="INVALID_FRAME")).isEmpty())
    }
}
