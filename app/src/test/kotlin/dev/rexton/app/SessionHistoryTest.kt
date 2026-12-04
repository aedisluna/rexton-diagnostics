package dev.rexton.app

import dev.rexton.core.EngineStateCandidate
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

    private fun engineBlock(time: Long, state: Int, id: Long, epoch: Long = 1): JSONObject {
        val frame = "AFF11061B17B00000232813E6369193197B2001B0000887E00007F7F7F7F7FD8177F7F7F7F7F030100680068006800680068A1"
            .chunked(2).map { it.toInt(16) }.toMutableList()
        frame[38] = state
        frame[frame.lastIndex] = frame.dropLast(1).sum() and 255
        return JSONObject().put("type","kwp_block").put("command","21B11").put("status","RAW_RECEIVED")
            .put("timestamp", Instant.ofEpochMilli(time + 15).toString())
            .put("response_received_at", Instant.ofEpochMilli(time).toString())
            .put("connection_epoch",epoch).put("command_id",id)
            .put("raw_hex",frame.joinToString("") { "%02X".format(it) })
    }

    @Test fun stateTransitionsFromB1MergeWithRecordedEventsAndSurviveZoom() {
        val recorded = JSONObject().put("type","kwp_engine_state_transition")
            .put("phase","RUNNING").put("connection_epoch",1).put("command_id",4)
            .put("timestamp",Instant.ofEpochMilli(900).toString()).put("detail","сохранено")
        val rows = listOf(engineBlock(0,0,1),engineBlock(350,1,2),engineBlock(650,1,3),
            engineBlock(900,2,4),recorded,engineBlock(1250,3,5),engineBlock(1600,0,6))
        val overview = SessionHistory.read(null,whole=true) { consume -> rows.forEach(consume) }
        val events = overview.events
        assertEquals(listOf(EngineStateCandidate.CRANKING, EngineStateCandidate.RUNNING,
            EngineStateCandidate.STOPPING, EngineStateCandidate.STOPPED),events.map { it.engineState })
        assertEquals(listOf(350L,900L,1250L,1600L),events.map { it.time })
        assertEquals("сохранено",events[1].detail)
        val zoomed = SessionHistory.read(null,viewport=HistoryViewport(1_100,1_600)) { consume -> rows.forEach(consume) }
        assertEquals(events.drop(2),zoomed.events)
    }

    @Test fun stateMarkersDoNotInferChangesAcrossInvalidFramesOrPollStop() {
        val pollEnd = JSONObject().put("type","kwp_poll_end").put("timestamp",Instant.ofEpochMilli(1600).toString())
        val rows = listOf(engineBlock(0,0,1),engineBlock(350,1,2),
            engineBlock(650,2,3).put("raw_hex","AFF11061B100"),
            engineBlock(900,2,4),engineBlock(1250,3,5,epoch=2),pollEnd,engineBlock(1800,0,6,epoch=2),
            engineBlock(5000,1,7,epoch=2), engineBlock(5400,255,8,epoch=2),
            engineBlock(5800,2,9,epoch=2))
        val history = SessionHistory.read(null,whole=true) { consume -> rows.forEach(consume) }
        assertEquals(listOf(EngineStateCandidate.CRANKING),history.events.map { it.engineState })
    }

    @Test fun overviewKeepsTheWholeRideExtremaAndEventsWithinABoundedSeries() {
        val history = SessionHistory.read(null, whole = true) { consume ->
            repeat(10_000) { i -> consume(reading(i * 500L, if (i == 9_750) 3200.0 else 768.0)) }
            consume(JSONObject().put("type", "timeline_marker").put("marker_kind", "user")
                .put("timestamp", Instant.ofEpochMilli(4_875_000L).toString()))
        }
        assertEquals(0L, history.start)
        assertEquals(4_999_500L, history.end)
        assertTrue(history.aggregated)
        assertFalse(history.limited)
        val points = history.series.single().points
        assertTrue(points.size < SessionHistory.POINT_LIMIT)
        assertEquals(3200.0, points.maxOf { it.value!! }, 0.0)
        assertEquals(4_875_000L, history.events.single().time)
        val crop = history.cropOverview(HistoryViewport(4_800_000L, 4_900_000L))
        assertEquals(3_200.0, crop.series.single().points.maxOf { it.value!! }, 0.0)
        assertEquals(history.events, crop.events)
        assertEquals(history.first, crop.first)
        assertEquals(history.last, crop.last)
        val wideStep = points.zipWithNext().first { (a,b) -> b.time - a.time > 1000 }
        assertTrue(SessionHistory.connected(wideStep.first, wideStep.second))
    }

    @Test fun zoomDoesNotConnectAcrossAnMissingResponse() {
        val series = HistoryBuckets(0, 1000)
        series.add(HistoryPoint(0, 100.0, 1))
        series.add(HistoryPoint(400, null, 1))
        series.add(HistoryPoint(800, 200.0, 1))
        val points = series.points()
        assertFalse(SessionHistory.connected(points.first(), points.last()))
        val all = HistoryViewport(0, 600_000)
        val view = all.zoom(0.5, all)
        assertEquals(HistoryViewport(150_000, 450_000), view)
        assertEquals(HistoryViewport(300_000, 600_000), view.move(400_000, all))
        val selected = SessionHistory.read(null, viewport = view) { consume ->
            listOf(reading(0, 0.0), reading(200_000, 800.0), reading(600_000, 0.0)).forEach(consume)
        }
        assertEquals(800.0, selected.series.single().points.single().value!!, 0.0)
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
