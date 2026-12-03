package dev.rexton.app

import java.nio.file.Files
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class SessionHistoryTest {
    private fun reading(time:Long,value:Double?,epoch:Long=1)=JSONObject().put("type","kwp_reading").put("timestamp",Instant.ofEpochMilli(time)).put("metric_id","rpm").put("status",if(value==null)"NO_DATA"else"CANDIDATE_VALUE").put("value",value ?: JSONObject.NULL).put("connection_epoch",epoch)
    @Test fun windowNavigationKeepsRealTimeAndMissingValues() {
        val input=listOf(reading(0,800.0),reading(400_000,1600.0),reading(400_400,null),reading(400_800,0.0))
        val last=SessionHistory.read(null){consume->input.forEach(consume)}
        assertEquals(100_800,last.start);assertEquals(400_800,last.end)
        assertEquals(listOf(1600.0,null,0.0),last.series.single().points.map{it.value})
        val previous=SessionHistory.read(last.start){consume->input.forEach(consume)}
        assertEquals(0,previous.start);assertEquals(800.0,previous.series.single().points.single().value!!,0.0)
    }
    @Test fun initialWindowFindsTelemetryWhenTheRecordingClosesLater() {
        val lastPoint = 720_000L
        val closedAt = lastPoint + 44 * 60_000
        val input = listOf(
            reading(lastPoint - 600, 832.0), reading(lastPoint, 0.0),
            reading(lastPoint + 600, null),
            JSONObject().put("type", "session_end").put("timestamp", Instant.ofEpochMilli(closedAt))
        )
        fun load(end: Long? = null, focus: Long? = null) =
            SessionHistory.read(end, focus) { consume -> input.forEach(consume) }

        val initial = load()
        assertEquals(lastPoint, initial.end)
        assertEquals(closedAt, initial.last)
        assertEquals(listOf(832.0, 0.0), initial.series.single().points.map { it.value })
        assertEquals(closedAt, load(closedAt).end)
        assertTrue(load(closedAt).series.isEmpty())
        assertEquals(closedAt - 15_000, load(focus = closedAt).start)
    }

    @Test fun gapsMissingPointsAndConnectionEpochsBreakLines() {
        val a=HistoryPoint(0,1.0,1)
        assertTrue(SessionHistory.connected(a,HistoryPoint(1000,2.0,1)))
        assertFalse(SessionHistory.connected(a,HistoryPoint(1001,2.0,1)))
        assertFalse(SessionHistory.connected(a,HistoryPoint(500,null,1)))
        assertFalse(SessionHistory.connected(a,HistoryPoint(500,2.0,2)))
    }
    @Test fun dataAndEventsHaveExplicitMemoryLimits() {
        val history=SessionHistory.read(null){consume->
            repeat(SessionHistory.POINT_LIMIT+200){consume(reading(it.toLong(),1.0))}
            repeat(SessionHistory.EVENT_LIMIT+100){consume(JSONObject().put("type","dtc_clear_result").put("timestamp",Instant.ofEpochMilli(it.toLong())).put("status","ACK"))}
        }
        assertEquals(SessionHistory.POINT_LIMIT,history.series.single().points.size)
        assertEquals(SessionHistory.EVENT_LIMIT,history.events.size);assertTrue(history.limited)
    }
    @Test fun gzipAndPlainHistoryAreIdenticalAndActiveFileIsNotArchived() {
        val dir=Files.createTempDirectory("rexton-history").toFile();val store=SessionStore(dir)
        val id=store.start("test",1,"synthetic");val base=System.currentTimeMillis();store.append(reading(base+100,800.0));store.append(reading(base+200,null))
        assertEquals(0,store.archiveClosed().compressed)
        val before=store.history(id,null){}
        store.finish();assertEquals(1,store.archiveClosed().compressed)
        assertTrue(store.list().single().compressed)
        assertEquals(before.series,store.history(id,null){}.series)
    }
    @Test fun cancellationReleasesSnapshotAndRetainsOriginalRecording() {
        val dir=Files.createTempDirectory("rexton-history-cancel").toFile();val store=SessionStore(dir)
        val id=store.start("test",1,"synthetic");store.append(reading(System.currentTimeMillis(),800.0));store.finish()
        try{store.history(id,null){throw IllegalStateException("cancel")};fail("must escape")}catch(_:IllegalStateException){}
        assertEquals(1,store.archiveClosed().compressed);assertEquals(800.0,store.history(id,null){}.series.single().points.single().value!!,0.0)
    }
}
