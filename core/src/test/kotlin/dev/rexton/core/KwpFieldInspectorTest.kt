package dev.rexton.core

import org.junit.Assert.*
import org.junit.Test
class KwpFieldInspectorTest {
    private fun block(data:List<Int>,command:LegacyKwpCommand=LegacyKwpCommand.BLOCK_B1):KwpBlock {
        val bytes=listOf(0x80 or (data.size+2),0xF1,0x10,0x61,if(command==LegacyKwpCommand.BLOCK_B1)0xB1 else 0xB0)+data
        val raw=(bytes+listOf(bytes.sum() and 255)).joinToString(""){"%02X".format(it)}
        return KwpResponses.parse(ElmReply(command,raw,ReplyStatus.OK,1,1))
    }
    @Test fun tailKeepsBothByteOrdersAndDoesNotInventAQuantityOrFifthMdpMapping() {
        val d=MutableList(45){0};d[35]=1;d[36]=2
        val fields=KwpFieldInspector.inspect(block(d));val word=fields.single{it.id=="b1_word_1"}
        assertEquals(258,word.bigEndian);assertEquals(513,word.littleEndian);assertNull(word.value);assertNull(word.unit)
        val fifth=fields.single{it.id=="b1_word_5"};assertNull(fifth.sourceLine);assertFalse(fifth.title.contains("MDP"))
        assertTrue(fields.none{it.id.contains("correction")})
    }
    @Test fun pressureAndDutyStaySeparateHypothesesWithoutActualTargetAssignments() {
        val d=MutableList(45){100};val fields=KwpFieldInspector.inspect(block(d))
        val p=fields.single{it.id=="pressure_b1_7"};assertEquals(1.0,p.value!!,0.0);assertEquals("бар",p.unit)
        val duty=fields.single{it.id=="boost_duty_b1_11"};assertEquals(39.176,duty.value!!,.00001);assertEquals("%",duty.unit)
        assertTrue(fields.all{it.status!="CONFIRMED"});assertTrue(fields.none{it.id.startsWith("actual_")||it.id.startsWith("target_")})
    }
    @Test fun noNumbersFromUnrecognizedOrInvalidFramesAndFfStaysUnverified() {
        assertTrue(KwpFieldInspector.inspect(block(List(44){100})).isEmpty())
        val valid=block(List(45){255});assertTrue(KwpFieldInspector.inspect(valid).filter{it.raw.size==1 && it.roleCandidate!="PEDAL_SIGNAL_CANDIDATE"}.all{it.value==null && it.status=="UNVERIFIED_RAW_FF"})
        assertTrue(KwpFieldInspector.inspect(valid.copy(status="INVALID_FRAME")).isEmpty())
    }
}
