package dev.rexton.app

import dev.rexton.core.*
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OilHoursTest {
    @get:Rule val temp = TemporaryFolder()
    private val origin = Instant.parse("2026-12-07T00:00:00Z")
    private val now = origin.plusSeconds(3600)
    private fun row(type: String) = JSONObject().put("type", type).put("session_id", "car")
        .put("connection_epoch", 2).put("data_source", "vehicle")
    private fun rpm(t: Long, cmd: Long = t + 1, value: Int = 800) = row("kwp_reading")
        .put("command", "21B1").put("metric_id", "rpm").put("status", "CANDIDATE_VALUE")
        .put("value", value).put("response_received_monotonic_ns", t)
        .put("response_received_at", origin.plusNanos(t).toString()).put("command_id", cmd)
    private fun phase(cmd: Long, state: String = "RUNNING") = row("kwp_engine_state_transition")
        .put("command_id", cmd).put("phase", state)
    private fun begin() = listOf(row("session_start"), row("kwp_poll_start"))
    private fun capture(rows: List<JSONObject>): OilObservations {
        val counter = OilAccumulator()
        rows.forEach(counter::accept)
        counter.endPoll()
        return counter.snapshot("car")
    }
    private fun sum(vararg rows: JSONObject) = capture(begin() + rows).spans.sumOf { it.nanos }

    @Test fun twoPrivateSessionsInOriginalOrderWithLateTransitions() {
        val file = System.getenv("REXTON_HOURS_CASES")?.let(::File)
        assumeTrue(file?.isFile == true)
        val fixture = JSONObject(file!!.readText())
        val all = mutableListOf<EngineSpan>()
        val expected = listOf(162950928948L, 598455820605L, 612868672735L, 239879356159L).iterator()
        val sessions = fixture.getJSONArray("sessions")
        assertEquals(2, sessions.length())
        repeat(sessions.length()) { i ->
            val session = sessions.getJSONObject(i)
            val start = Instant.parse(session.getString("label") + "T00:00:00Z")
            val polls = session.getJSONArray("polls")
            val journal = temp.newFile()
            val rows = mutableListOf<JSONObject>()
            val counter = OilAccumulator(fixture.getLong("max_gap_ns"))
            fun record(event: JSONObject) {
                rows += event
                counter.accept(event)
            }
            record(row("session_start").put("data_source", session.getString("data_source")))
            var total = 0L
            repeat(polls.length()) { p ->
                val poll = polls.getJSONObject(p)
                record(row("kwp_poll_start"))
                val samples = poll.getJSONArray("samples")
                repeat(samples.length()) { k ->
                    val sample = samples.getJSONArray(k)
                    val id = sample.getLong(0)
                    val t = sample.getLong(1)
                    record(rpm(t, id, sample.getInt(2)).put("response_received_at", start.plusNanos(t).toString()))
                    if (!sample.isNull(3)) record(phase(id, sample.getString(3)))
                }
                record(row(poll.getString("end_event")))
                val result = counter.snapshot("car")
                if (i == 0) {
                    val first = (0 until samples.length()).map { samples.getJSONArray(it) }
                        .first { start.epochNanos() + it.getLong(1) == result.spans.first().start }
                    assertEquals(99, first.getInt(0))
                }
                val part = result.spans.sumOf { it.nanos } - total
                assertEquals(expected.next(), part)
                assertEquals(poll.getLong("expected_running_ns"), part)
                total += part
            }
            assertEquals(session.getLong("expected_running_ns"), total)
            journal.bufferedWriter().use { out -> rows.forEach { out.appendLine(it.toString()) } }
            all += counter.snapshot("car").spans
            repeat(2) {
                val imported = LogReplayInput.oil(journal, null) {}
                assertEquals(total, imported.spans.sumOf { it.nanos })
                all += imported.spans
            }
        }
        assertFalse(expected.hasNext())
        assertEquals(1614154778447L, unionEngineSpans(all).sumOf { it.nanos })
    }

    @Test fun boundariesDuplicatesAndGaps() {
        val s = SECOND_NS
        assertEquals(5*s, sum(rpm(0), phase(1), rpm(s), rpm(s), rpm(4*s), rpm(8*s), rpm(9*s)))
        assertEquals(0L, sum(rpm(0), phase(1), rpm(3*s+1)))
        assertEquals(0L, sum(rpm(0), phase(1), rpm(s, value=0), rpm(2*s)))
        assertEquals(0L, sum(rpm(0), phase(1), rpm(s).put("status","STALE_OR_INTERRUPTED"), rpm(2*s)))
        assertEquals(0L, sum(rpm(0), phase(1), rpm(s, value=8160), rpm(2*s)))
        assertEquals(0L, sum(rpm(0), phase(1), rpm(s).put("obd_payload_hex","61B1"+"00".repeat(45))))
        assertEquals(0L, sum(rpm(0), phase(1), rpm(s).put("measurement_source","snapshot")))
        assertEquals(0L, sum(rpm(0), phase(1), row("kwp_poll_start"), rpm(s), phase(s+1)))
        assertEquals(0L, sum(rpm(0), phase(1), row("timeline_marker").put("marker_kind","connection_lost"), rpm(s)))
        assertEquals(0L, sum(rpm(0), phase(1), rpm(s).put("connection_epoch",3)))
        assertEquals(0L, sum(rpm(0), phase(1), rpm(s).put("session_id","other")))
        assertEquals(0L, sum(rpm(0), phase(1), rpm(s).put("engine_code","other")))
        assertEquals(0L, sum(rpm(0), phase(1), rpm(s), phase(s+1,"STOPPING")))
        assertEquals(s, sum(phase(1), rpm(0), rpm(s).put("metric_id","speed"), rpm(s)))
        for (p in listOf("CRANKING","UNKNOWN","STOPPED")) assertEquals(0L, sum(rpm(0),phase(1,p),rpm(s)))
        assertEquals(0L, sum(rpm(0),phase(1)))
        assertEquals(0L, sum(rpm(0),rpm(s)))
        for (src in listOf("synthetic","demo","recording")) {
            assertTrue(capture((begin() + listOf(rpm(0),phase(1),rpm(s))).map { it.put("data_source",src) }).spans.isEmpty())
        }
    }

    @Test fun clockCorrectionsUtcFallbackAndMissingDate() {
        val first = listOf(rpm(0),phase(1))
        val utc = listOf(rpm(0),phase(1),rpm(SECOND_NS)).onEach { it.remove("response_received_monotonic_ns") }
        val old = capture(begin()+utc)
        assertEquals(SECOND_NS,old.spans.single().nanos)
        assertTrue(old.warnings.any { "UTC" in it })
        val jump = capture(begin()+first+rpm(SECOND_NS).put("response_received_at",now.toString()))
        assertEquals(SECOND_NS,jump.spans.single().nanos)
        assertTrue(jump.warnings.isNotEmpty())
        val shifted = capture(begin()+first+listOf(rpm(SECOND_NS).put("response_received_at",now.toString()),
            rpm(2*SECOND_NS).put("response_received_at",now.plusSeconds(1).toString())))
        assertEquals(origin.plusSeconds(2).epochNanos(),shifted.spans.single().end)
        assertEquals(0L,sum(rpm(0),phase(1),rpm(SECOND_NS).put("response_received_monotonic_ns","invalid")))
        val reversed = capture(begin()+listOf(rpm(2),phase(3),rpm(1),rpm(4)))
        assertEquals(3L,reversed.spans.single().nanos)
        assertTrue(reversed.warnings.isNotEmpty())
        val missing = capture(begin()+first+rpm(2).also { it.remove("response_received_at") })
        assertTrue(missing.spans.isEmpty() && missing.warnings.isNotEmpty())
    }

    private fun change(ns: Long, km: Long? = null, id: String = "a") =
        OilEntry(id,origin.epochNanos()+ns,"Europe/Moscow",true,km)

    @Test fun splitEditCancelAndOverlappingCopies() {
        val s = SECOND_NS
        val start = origin.epochNanos()
        val spans = unionEngineSpans(listOf(EngineSpan(start,start+s,s),EngineSpan(start+s/2,start+2*s,3*s/2)))
        val book = OilBook().put(change(3*s/2),now)
        assertEquals(listOf(3*s/2,s/2),book.report(spans,now).periods.map { it.nanos })
        assertEquals(s,book.put(change(s),now).report(spans,now).current.nanos)
        assertEquals(2*s,book.remove("a").report(spans,now).current.nanos)
        val many = book.put(change(s, id="prior"),now).report(spans,now)
        assertEquals(listOf(s,s/2,s/2), many.periods.map { it.nanos })
        assertEquals(7L,book.report(listOf(EngineSpan(start,start+2*s,7)),now).periods.sumOf { it.nanos })
        assertEquals(1,book.put(change(3*s/2),now).entries.size)
        assertThrows(IllegalArgumentException::class.java) { book.put(change(3*s/2,id="b"),now) }
    }

    @Test fun targetsOrderedOdometerApproximationAndNoDate() {
        val noOdometer = OilBook().put(change(0,149000),now).report(emptyList(),now)
        assertNull(noOdometer.remainingKm)
        assertNull(noOdometer.travelledKm)
        val reading = change(1,154000,"odo").copy(change=false)
        val first = OilBook().put(reading,now).put(change(0,149000),now)
        val due = first.report(emptyList(),now)
        assertEquals(0L,due.remainingKm)
        assertEquals(listOf("пробег"),due.reasons)
        val corrected = first.put(change(0,150000).copy(approximateKm=true),now)
        val result = corrected.report(emptyList(),now)
        assertEquals(1000L,result.remainingKm)
        assertTrue(result.approximateRemaining && result.approximateTravel)
        assertEquals(4000L,result.travelledKm)
        val explicit = corrected.target(156000)
        assertEquals(2000L,explicit.report(emptyList(),now).remainingKm)
        assertNull(explicit.put(change(2,id="new"),now).report(emptyList(),now).targetKm)
        val noChange = OilBook().put(reading,now).target(155000).report(emptyList(),now)
        assertNull(noChange.dueDate)
        assertNull(noChange.travelledKm)
        assertEquals(1000L,noChange.remainingKm)
        for (bad in listOf(change(0,-1), change(0,160000), change(3601*SECOND_NS))) {
            assertThrows(IllegalArgumentException::class.java) { first.put(bad,now) }
        }
    }

    @Test fun calendarUsesOriginalLocalDateAndExactLimits() {
        val zone = ZoneId.of("Asia/Tokyo")
        val at = LocalDate.of(2023,8,31).atStartOfDay(zone).toInstant().epochNanos()
        val entry = OilEntry("c",at,zone.id,true,149000,dateOnly=true)
        val book = OilBook(policy=OilPolicy(limitNs=10)).put(entry,now)
            .put(entry.copy(id="o",at=at+1,change=false,km=154000),now)
        val deadline = Instant.parse("2024-02-28T15:00:00Z")
        val report = book.report(listOf(EngineSpan(at,at+10,10)),deadline)
        assertEquals(LocalDate.of(2024,2,29),report.dueDate)
        assertEquals(3,report.reasons.size)
        assertEquals(listOf("пробег"),book.report(listOf(EngineSpan(at,at+9,9)),deadline.minusNanos(1)).reasons)
        assertNull(book.report(emptyList(),now).remainingNs)
    }

    @Test fun streamingFullAndCompactArchivesAndOldDetector() {
        val store = SessionStore(temp.newFolder())
        val id = store.start("test",2)
        store.append(row("kwp_poll_start"))
        val payload = "61B1" + "00".repeat(3) + "19" + "00".repeat(29) + "02" + "00".repeat(11)
        for (i in 0L..2L) {
            val reading = rpm(i*SECOND_NS).put("raw_hex","01").put("obd_payload_hex",payload)
            store.append(JSONObject(reading.toString()).put("type","kwp_block").put("status","RAW_RECEIVED").put("command","21B11"))
            store.append(reading)
        }
        store.finish()
        assertEquals(2*SECOND_NS,store.oilHistory(id) {}.spans.single().nanos)
        for (compact in listOf(false,true)) {
            val file=temp.newFile()
            file.outputStream().use { store.exportZip(listOf(id),true,it,compactJson=compact) }
            val member=LogReplayInput.members(file).single()
            assertEquals(2*SECOND_NS,LogReplayInput.oil(file,member) {}.spans.single().nanos)
        }
        val broken=temp.newFile().apply { writeText("{\"events\":[") }
        assertThrows(Exception::class.java) { LogReplayInput.oil(broken,null) {} }
    }

    @Test fun localDateAndTimeValidation() {
        val zone = ZoneId.of("Europe/Moscow")
        val time = oilMoment("07.12.2026","03:00",false,zone)
        assertEquals(origin.epochNanos(),time)
        assertEquals(time,oilMoment("07.12.2026","",true,ZoneId.of("UTC")))
        assertThrows(IllegalStateException::class.java) { oilMoment("","12:00",false,zone) }
        assertThrows(IllegalStateException::class.java) { oilMoment("31.02.2026","",true,zone) }
        assertThrows(IllegalArgumentException::class.java) {
            oilMoment("29.03.2026","02:15",false,ZoneId.of("Europe/Berlin"))
        }
    }

    @Test fun oldVehicleZipIsReadableForOilAndReplay() {
        val file = System.getenv("REXTON_REPLAY_FIXTURE")?.let(::File)
        assumeTrue(file?.isFile == true)
        val results = LogReplayInput.members(file!!).map { LogReplayInput.oil(file,it) {} }
        assertEquals(4,results.size)
        assertTrue(results.count { it.spans.isNotEmpty() } >= 2)
    }

    @Test fun migrationLiveCheckpointRestartAndRotation() = runBlocking {
        val dir=temp.newFolder()
        val sessions=temp.newFolder()
        val store=SessionStore(sessions)
        var scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val repo=OilRepository(dir,store,scope,50)
        withTimeout(5000) { repo.state.first { !it.busy } }
        val id=store.start("test",2)
        store.append(row("kwp_poll_start"))
        store.append(rpm(0))
        store.append(phase(1))
        // The foreground recording service keeps the same store when the activity stops collecting.
        assertTrue(RecordingPolicy.canRead(appVisible=false,backgroundRequested=true))
        store.append(rpm(SECOND_NS))
        repo.completed(id,2,SECOND_NS+1,EngineStateCandidate.RUNNING)
        val file=File(dir,OilFiles(dir).key(id)+".json")
        withTimeout(5000) { while(!file.exists()) delay(10) }
        assertEquals(SECOND_NS,repo.state.value.spans.single().nanos)
        assertNull(repo.save(OilBook().put(change(1),now)))
        scope.cancel()
        store.append(rpm(2*SECOND_NS))
        store.finish()
        store.archiveClosed()
        scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val restarted=OilRepository(dir,SessionStore(sessions),scope)
        val state=withTimeout(5000) { restarted.state.first { !it.busy } }
        assertEquals(2*SECOND_NS,state.spans.single().nanos)
        assertEquals(1,state.book.entries.size)
        val zip=temp.newFile()
        store.exportZip(id,true,zip.outputStream())
        repeat(2) {
            val started = CompletableDeferred<Unit>()
            restarted.importArchive(dir) { started.complete(Unit); zip.inputStream() }
            withTimeout(5000) {
                started.await()
                restarted.state.first { !it.busy && it.message?.startsWith("Прочитано") == true }
            }
        }
        restarted.importArchive(dir) { "{".byteInputStream() }
        withTimeout(5000) { restarted.state.first { !it.busy && it.message?.contains("Не удалось")==true } }
        assertEquals(2*SECOND_NS,restarted.state.value.spans.sumOf { it.nanos })
        scope.cancel()
        val rotatedScope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val rotated=OilRepository(dir,SessionStore(temp.newFolder()),rotatedScope)
        assertEquals(2*SECOND_NS,withTimeout(5000) { rotated.state.first { !it.busy } }.spans.sumOf { it.nanos })
        rotatedScope.cancel()
    }
}
