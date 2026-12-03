package dev.rexton.app
import dev.rexton.core.*
import org.json.*
import org.junit.Assert.*
import org.junit.Test
class TimelineEventsTest {
    @Test fun markerRetainsNullAndZeroDistinctlyAndCapturesTheSampleTimestamp() {
        val metric=LegacyKwpDecoder.metrics.first()
        val state=DiagnosticState(connected=true,connectionId=4,kwpReadings=listOf(KwpReading(metric,"10",0.0,0,"CANDIDATE_VALUE","RAW","61B1","sample-time")))
        val mark=TimelineEvents.create(JSONObject().put("timestamp","mark-time").put("connection_epoch",4),state,"power_loss","noticed")
        assertEquals("sample-time",mark.getJSONArray("telemetry").getJSONObject(0).getString("timestamp"))
        assertEquals(0.0,mark.getJSONArray("telemetry").getJSONObject(0).getDouble("value"),0.0)
        val missing=state.copy(kwpReadings=LegacyKwpDecoder.unavailable("lost","STALE_OR_INTERRUPTED"))
        val unavailable=TimelineEvents.create(JSONObject().put("timestamp","t"),missing,"user","")
        assertTrue(unavailable.getJSONArray("telemetry").getJSONObject(0).isNull("value"))
    }
    @Test fun experimentMarkersRetainTheirOwnKindAndTimestamp() {
        val markerTypes = listOf("warm_start_context", "rear_window_heating_on", "transfer_4l_requested")
        for (kind in markerTypes) {
            val title = experimentMarkerTitles.getValue(kind)
            val snapshot = TimelineEvents.create(
                JSONObject().put("timestamp", "2026-12-03T11:00:00Z"),
                DiagnosticState(), kind, title
            )
            val marker = TimelineEvents.marker(snapshot)
            assertEquals(kind, marker.kind)
            assertEquals(title, marker.title)
            assertEquals("2026-12-03T11:00:00Z", marker.timestamp)
        }
    }

    @Test fun resultLinksToStartAndSnapshotDoesNotChangeWithLaterState() {
        val state=DiagnosticState(dtcs=listOf(Dtc("P1148","10","kwp",1)))
        val start=TimelineEvents.create(JSONObject().put("timestamp","t"),state,"dtc_clear_start","before")
        val id=start.getString("marker_id")
        val end=TimelineEvents.create(JSONObject().put("timestamp","t2"),state.copy(dtcs=emptyList()),"dtc_clear_result","empty",id)
        assertEquals(id,end.getString("related_marker_id"));assertEquals(1,start.getJSONArray("known_dtcs").length());assertEquals(0,end.getJSONArray("known_dtcs").length())
        assertEquals("NO_VALID_READ",end.getString("dtc_snapshot_status"));assertNotEquals(id,end.getString("marker_id"))
    }
    @Test fun noCommandsAreInventedForDisconnectedSnapshotsAndCommentsAreBounded() {
        val state=DiagnosticState(connected=false)
        val event=TimelineEvents.create(JSONObject().put("timestamp","t"),state,"user","x".repeat(500))
        assertEquals(0,event.getJSONArray("related_command_ids").length());assertEquals(0,event.getJSONArray("candidate_fields").length());assertEquals(200,event.getString("detail").length)
    }
    @Test fun delayedMarkerCannotLandInAReplacementRecordingWithTheSameConnectionOwner() {
        val dir=java.nio.file.Files.createTempDirectory("rexton-marker-owner").toFile();val store=SessionStore(dir)
        val old=store.start("sim",7,"synthetic");val current=store.start("sim",7,"synthetic")
        store.append(JSONObject().put("type","timeline_marker").put("detail","obsolete-marker"),7,old)
        val output=java.io.ByteArrayOutputStream();store.export(current,true,output)
        assertFalse(output.toString("UTF-8").contains("obsolete-marker"));store.finish()
    }

    @Test fun candidateTimestampComesFromMatchingRawReadingNotMarkerTime() {
        val bytes=listOf(0xAF,0xF1,0x10,0x61,0xB1)+List(45){0}
        val raw=(bytes+listOf(bytes.sum() and 255)).joinToString(""){"%02X".format(it)}
        val reply=ElmReply(LegacyKwpCommand.BLOCK_B1,raw,ReplyStatus.OK,1,42)
        val block=KwpResponses.parse(reply);val readings=LegacyKwpDecoder.decode(reply,"sample-time")
        val state=DiagnosticState(connected=true,connectionId=8,kwpBlocks=listOf(block),kwpReadings=readings)
        val fields=TimelineEvents.create(JSONObject().put("timestamp","marker-time"),state,"user","").getJSONArray("candidate_fields")
        assertTrue(fields.length()>0)
        for(n in 0 until fields.length()){val row=fields.getJSONObject(n);assertEquals("sample-time",row.getString("timestamp"));assertEquals(42,row.getInt("command_id"));assertEquals(8,row.getInt("connection_epoch"))}
        val unknown=TimelineEvents.create(JSONObject(),state.copy(kwpReadings=readings.map{it.copy(rawHex="different")}),"user","").getJSONArray("candidate_fields")
        assertTrue(unknown.getJSONObject(0).isNull("timestamp"));assertTrue(unknown.getJSONObject(0).isNull("connection_epoch"))
    }

}
