package dev.rexton.app

import java.time.Instant
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class EventWindowTest {
    private fun reading(t:Long,id:Long=1)=JSONObject().put("type","kwp_reading").put("timestamp",Instant.ofEpochMilli(t)).put("metric_id","rpm").put("status","CANDIDATE_VALUE").put("value",100).put("connection_epoch",1).put("command_id",id)
    private fun marker(t:Long)=JSONObject().put("type","timeline_marker").put("timestamp",Instant.ofEpochMilli(t)).put("marker_kind","dtc_watch_change").put("marker_id","m").put("connection_epoch",1).put("dtc_snapshot_status","LAST_READ_VALID").put("known_dtcs",org.json.JSONArray().put(JSONObject().put("code","P1171")))
    @Test fun focusedWindowKeepsBothSidesAndDoesNotSlideBackWhenAfterDataIsMissing() {
        val rows=listOf(reading(0),reading(50_000),marker(100_000),reading(100_000))
        val h=SessionHistory.read(null,100_000){consume->rows.forEach(consume)}
        assertEquals(85_000,h.start);assertEquals(100_000,h.end);assertEquals(1,h.series.single().points.size)
        assertNull(EventComparison.from(h,h.events.single()).rows.single().after)
    }
    @Test fun legacyObservationMetadataIsMatchedOnlyToSameEpochAndNearbyWatchMarker() {
        val watch=JSONObject().put("type","dtc_watch_result").put("timestamp",Instant.ofEpochMilli(990)).put("detected_at",Instant.ofEpochMilli(990)).put("previous_valid_read_timestamp",Instant.ofEpochMilli(100)).put("changed",true).put("connection_epoch",1)
        val rows=listOf(reading(0),watch,marker(1000),marker(1100).put("connection_epoch",2),marker(3000))
        val events=SessionHistory.read(null){consume->rows.forEach(consume)}.events
        assertEquals(100L,events[0].previousRead);assertEquals(990L,events[0].detectedAt);assertNull(events[1].previousRead);assertNull(events[2].previousRead)
    }
    @Test fun explicitObservationWinsAndUnknownOrMalformedListsDoNotBecomeEmpty() {
        val e=marker(1000).put("previous_valid_read_timestamp",Instant.ofEpochMilli(200)).put("detected_at",Instant.ofEpochMilli(999))
        assertEquals(200L,HistoryEvent.from(e)!!.previousRead);assertEquals(listOf("P1171"),HistoryEvent.from(e)!!.codes)
        assertNull(HistoryEvent.from(e.put("dtc_snapshot_status","NO_VALID_READ"))!!.codes)
        assertNull(HistoryEvent.from(marker(1000).put("known_dtcs",org.json.JSONArray().put(JSONObject().put("code","broken"))))!!.codes)
        assertEquals(emptyList<String>(),HistoryEvent.from(marker(1000).put("known_dtcs",org.json.JSONArray()))!!.codes)
    }
    @Test fun nonmonotonicSeriesIsFlaggedAndOriginalJsonIsNotModified() {
        val rows=listOf(reading(1000),reading(900,2),marker(950));val saved=rows.map{it.toString()}
        val h=SessionHistory.read(null){consume->rows.forEach(consume)}
        assertTrue(h.timeOrderUncertain);assertEquals(saved,rows.map{it.toString()});assertNull(EventComparison.from(h,h.events.single()).rows.single().delta)
    }
    @Test fun focusedGzipHistoryMatchesPlainAndCancellationReleasesExportLease() {
        val store=SessionStore(Files.createTempDirectory("event-window").toFile());val id=store.start("synthetic",1,"synthetic");val now=System.currentTimeMillis();store.append(reading(now));store.append(marker(now+100));store.finish()
        val plain=store.history(id,null,now){};assertEquals(1,store.archiveClosed().compressed);assertEquals(plain,store.history(id,null,now){})
        try{store.history(id,null,now){throw IllegalStateException("cancel")};fail("cancel")}catch(_:IllegalStateException){}
        assertEquals(plain.series,store.history(id,null,now){}.series)
    }
    @Test fun rawClearEventsRetainKnownListsWithoutTurningAnUnknownResultIntoEmpty() {
        val e=JSONObject().put("type","dtc_clear_result").put("timestamp",Instant.ofEpochMilli(1000)).put("status","VERIFIED_EMPTY").put("post_clear_codes",org.json.JSONArray()).put("detail","verified")
        assertEquals(emptyList<String>(),HistoryEvent.from(e)!!.codes);assertEquals("verified",HistoryEvent.from(e)!!.detail)
        assertNull(HistoryEvent.from(e.put("status","OUTCOME_UNKNOWN"))!!.codes)
        assertNull(HistoryEvent.from(e.put("status","ACKNOWLEDGED_CODES_PRESENT"))!!.codes)
        e.put("status","VERIFIED_EMPTY").put("post_clear_codes",org.json.JSONArray().put("P1171"))
        assertNull(HistoryEvent.from(e)!!.codes)
    }

}
