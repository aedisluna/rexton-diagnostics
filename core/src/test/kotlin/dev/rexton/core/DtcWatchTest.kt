package dev.rexton.core

import org.junit.Assert.*
import org.junit.Test
class DtcWatchTest {
    private fun read(vararg codes:String,valid:Boolean=true)=KwpDtcRead(ElmReply(KwpDtcCommand.READ,"",if(valid)ReplyStatus.OK else ReplyStatus.NO_DATA,1,1),if(valid)"LIST_RECEIVED"else"NO_DATA",codes.map{Dtc(it,"10","kwp-by-status",0x60)},emptyList(),"")
    @Test fun baselineAndChangedListRetainDetectionBounds() {
        var now=0L;val watch=DtcWatch{now}
        assertTrue(watch.due(15));assertFalse(watch.due(0))
        assertTrue(watch.observe(read("P1148"),"t0")!!.baseline)
        now=14_999_999_999;assertFalse(watch.due(15));now++;assertTrue(watch.due(15))
        assertNull(watch.observe(read("P1148"),"t1"))
        val change=watch.observe(read("P1148","P1172"),"t2")!!
        assertFalse(change.baseline);assertEquals("t1",change.previousTimestamp);assertEquals("t2",change.timestamp)
        assertEquals(listOf("P1148"),change.before!!.map{it.code})
    }
    @Test fun missingReplyBacksOffAndNeverBecomesAnEmptyList() {
        var now=0L;val watch=DtcWatch{now};watch.observe(read("P1148"),"t0")
        assertNull(watch.observe(read(valid=false),"failure"))
        now=15_000_000_000;assertFalse(watch.due(15));now=30_000_000_000;assertTrue(watch.due(15))
        assertNull(watch.observe(read("P1148"),"t1"))
        val empty=watch.observe(read(),"t2")!!;assertEquals("P1148",empty.before!!.single().code);assertTrue(empty.after.isEmpty())
    }
    @Test fun manualClearReadbackBecomesBaselineForReturningFault() {
        val watch=DtcWatch{0};watch.observe(read("P1148"),"before");watch.observe(read(),"clear-readback")
        val change=watch.observe(read("P1148"),"returned")!!
        assertEquals("clear-readback",change.previousTimestamp);assertTrue(change.before!!.isEmpty());assertEquals("P1148",change.after.single().code)
    }
    @Test fun orderingDoesNotCreateChangesButRawStatusDoes() {
        val watch=DtcWatch{0};watch.observe(read("P1148","P1172"),"first")
        assertNull(watch.observe(read("P1172","P1148"),"reordered"))
        val same = read("P1148", "P1172")
        val change = watch.observe(same.copy(codes = same.codes.map { it.copy(statusByte = 0x20) }), "status-change")!!
        assertFalse(change.compositionChanged)
        assertEquals(listOf("P1172", "P1148"), change.before!!.map { it.code })
        assertEquals(setOf("P1148", "P1172"), change.statusChanges.map { it.code }.toSet())
        assertTrue(change.statusChanges.all { it.before == setOf(0x60) && it.after == setOf(0x20) })
    }
    @Test fun newConnectionResetsScheduleAndList() {
        val watch=DtcWatch{0};watch.observe(read(),"old");assertFalse(watch.due(15));watch.reset();assertTrue(watch.due(15));assertTrue(watch.observe(read(),"new")!!.baseline)
    }
}
