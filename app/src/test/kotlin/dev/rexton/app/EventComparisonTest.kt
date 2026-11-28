package dev.rexton.app

import org.junit.Assert.*
import org.junit.Test
class EventComparisonTest {
    private val event=HistoryEvent(1000,"event",1,"dtc_watch_change","marker",500,1000,listOf("P1171"))
    private fun history(points:List<HistoryPoint>,limited:Boolean=false,uncertain:Boolean=false)=SessionHistory("synthetic",0,4000,0,4000,listOf(HistorySeries("rpm","RPM","rpm",points)),listOf(event),limited,timeOrderUncertain=uncertain)
    private fun pair(points:List<HistoryPoint>)=EventComparison.from(history(points),event).rows.single()
    @Test fun comparisonKeepsRealZeroAndSignedDeltaAndDoesNotReuseAnExactTimeSample() {
        val zero=pair(listOf(HistoryPoint(1000,0.0,1,1),HistoryPoint(1100,0.0,1,2)))
        assertEquals(0.0,zero.delta!!,0.0);assertEquals(1000,zero.before!!.time);assertEquals(1100,zero.after!!.time)
        assertEquals(-5.0,pair(listOf(HistoryPoint(900,10.0,1,1),HistoryPoint(1100,5.0,1,2))).delta!!,0.0)
    }
    @Test fun nearestMissingSampleIsNotSkippedToFindAConvenientValidValue() {
        val row=pair(listOf(HistoryPoint(800,12.0,1,1),HistoryPoint(900,null,1,2),HistoryPoint(1100,5.0,1,3)))
        assertNull(row.delta);assertNull(row.before!!.value);assertTrue(row.issue!!.contains("не содержит числа"))
    }
    @Test fun gapsReconnectsUnknownEpochsAndStaleObservationsCannotProduceDeltas() {
        val cases=listOf(listOf(HistoryPoint(0,10.0,1,1),HistoryPoint(1500,5.0,1,2)),listOf(HistoryPoint(900,10.0,1,1),HistoryPoint(1100,5.0,2,2)),listOf(HistoryPoint(900,10.0,0,1),HistoryPoint(1100,5.0,0,2)),listOf(HistoryPoint(-2000,10.0,1,1),HistoryPoint(1100,5.0,1,2)))
        cases.forEach{val row=pair(it);assertNull(row.delta);assertNotNull(row.issue);assertNotNull(row.before!!.value);assertNotNull(row.after!!.value)}
    }
    @Test fun reusedUnknownAndNonfiniteSamplesAreNotReportedAsIndependentChanges() {
        for(points in listOf(listOf(HistoryPoint(900,1.0,1,1),HistoryPoint(1100,2.0,1,1)),listOf(HistoryPoint(900,1.0,1),HistoryPoint(1100,2.0,1,2)),listOf(HistoryPoint(900,Double.NaN,1,1),HistoryPoint(1100,2.0,1,2))))assertNull(pair(points).delta)
    }
    @Test fun missingSidesAndIncompleteOrReorderedWindowsStayExplicit() {
        assertNull(pair(listOf(HistoryPoint(1100,5.0,1,2))).before)
        assertNull(pair(listOf(HistoryPoint(900,5.0,1,1))).after)
        val points=listOf(HistoryPoint(900,5.0,1,1),HistoryPoint(1100,6.0,1,2))
        assertNull(EventComparison.from(history(points,true),event).rows.single().delta)
        assertNull(EventComparison.from(history(points,uncertain=true),event).rows.single().delta)
    }
    @Test fun rawTailRetainsBothOrdersWithoutCylinderAssignment() {
        val a=HistoryTailPoint(900,1,listOf(1,2,3,4,5),listOf(256,512,768,1024,1280),1)
        val b=HistoryTailPoint(1100,1,listOf(1,2,3,5,5),listOf(256,512,768,1280,1280),2)
        val result=EventComparison.from(history(emptyList()).copy(tail=listOf(a,b)),event)
        assertNull(result.tailIssue);assertEquals(5,result.tailAfter!!.be!![3]);assertEquals(1280,result.tailAfter!!.le!![3]);assertTrue(result.rows.none{it.id.startsWith("b1_word")});assertNull(result.rows.single().delta)
    }
}
