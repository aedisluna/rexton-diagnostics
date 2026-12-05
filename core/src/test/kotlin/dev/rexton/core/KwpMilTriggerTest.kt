package dev.rexton.core

import org.junit.Assert.*
import org.junit.Test

class KwpMilTriggerTest {
    private fun block(raw: Int, second: Long, id: Long = second, length: Int = 26): KwpBlock {
        val payload = listOf(0x61, 0xB2) + List(length) { if (it == 24) raw else 0 }
        val wire = listOf(0x80 + payload.size, 0xF1, 0x10) + payload
        val frame = (wire + (wire.sum() and 255)).joinToString("") { "%02X".format(it) }
        val time = second * 1_000_000_000
        return KwpResponses.parse(ElmReply(LegacyKwpCommand.BLOCK_B2, frame, ReplyStatus.OK, 1, id,
            ExchangeTime("test start", time - 1, "test end", time)))
    }

    @Test fun onlyConfirmedRisesTriggerAndEachNeedsConfirmedLowToRearm() {
        val trigger = KwpMilTrigger()
        val actual = listOf(1,1,0,0,1,0,1,1,1,0,1,1,0,0,1,1)
            .mapIndexedNotNull { i, v -> trigger.observe(block(v, i.toLong()))?.confirmedByCommandId }
        assertEquals(listOf(7L, 15L), actual)
    }

    @Test fun gapWrongLengthAndReconnectCannotTriggerFromAlreadyLitLamp() {
        val trigger = KwpMilTrigger()
        for (invalid in listOf(block(1, 9), block(1, 2, length = 25), block(255, 2))) {
            trigger.reset()
            assertNull(trigger.observe(block(0, 0)))
            assertNull(trigger.observe(block(0, 1)))
            assertNull(trigger.observe(invalid))
            assertNull(trigger.observe(block(1, 10)))
            assertNull(trigger.observe(block(1, 11)))
        }
        trigger.reset()
        assertNull(trigger.observe(block(1, 12)))
        assertNull(trigger.observe(block(1, 13)))
    }

    @Test fun duplicateCommandCannotConfirmTransitionAndReadsCanCoalesce() {
        val trigger = KwpMilTrigger()
        trigger.observe(block(0, 0))
        trigger.observe(block(0, 1))
        assertNull(trigger.observe(block(1, 2)))
        assertNull(trigger.observe(block(1, 3, id = 2)))
        val edge = trigger.observe(block(1, 4))!!
        assertEquals(2_000_000_000L, edge.firstHighAtNanos)
        val watch = DtcWatch { 3_000_000_000L }
        assertTrue(watch.dueForMil(edge.firstHighAtNanos))
        val reply = ElmReply(KwpDtcCommand.READ, "", ReplyStatus.OK, 1, 120)
        watch.observe(KwpDtcRead(reply, "LIST_RECEIVED", emptyList(), emptyList(), ""), "parsed")
        assertFalse(watch.dueForMil(edge.firstHighAtNanos))
    }
}
