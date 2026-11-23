package dev.rexton.core

import org.junit.Assert.*
import org.junit.Test
class EcuProfileComparisonTest {
    private fun block(command:LegacyKwpCommand,size:Int):KwpBlock {
        val data=MutableList(size){0};if(size>19){data[18]=136;data[19]=255}
        val payload=listOf(0x61,if(command==LegacyKwpCommand.BLOCK_B0)0xB0 else 0xB1)+data
        val bytes=listOf(0x80 or payload.size,0xF1,0x10)+payload
        val raw=(bytes+(bytes.sum() and 255)).joinToString(""){"%02X".format(it)}
        return KwpResponses.parse(ElmReply(command,raw,ReplyStatus.OK,1,1))
    }
    @Test fun matchingShortLayoutDoesNotNameHardware() {
        val result=EcuProfileComparison.inspect(listOf(block(LegacyKwpCommand.BLOCK_B0,28),block(LegacyKwpCommand.BLOCK_B1,45)))
        assertEquals(true,result.layouts[0].fits);assertEquals(false,result.layouts[1].fits)
        assertEquals("900052",result.layouts[0].sourceId);assertEquals(13.6,result.voltage18!!,0.0);assertNull(result.voltage19)
    }
    @Test fun absentRepliesCannotPassLayoutComparison() {
        assertTrue(EcuProfileComparison.inspect(emptyList()).layouts.all{it.fits==null})
    }
    @Test fun corruptFrameCannotBeCountedAsACompatibleLayout() {
        val valid=block(LegacyKwpCommand.BLOCK_B0,28)
        val invalid=valid.copy(reply=valid.reply.copy(body=valid.reply.body.dropLast(2)+"FF"))
        val result=EcuProfileComparison.inspect(listOf(invalid,block(LegacyKwpCommand.BLOCK_B1,45)))
        assertNull(result.b0Bytes);assertTrue(result.layouts.all{it.fits==null})
    }
}
