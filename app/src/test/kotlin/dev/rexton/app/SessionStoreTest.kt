package dev.rexton.app
import org.junit.Test
import org.junit.Assert.*
import org.json.*
import java.nio.file.Files
import java.io.ByteArrayOutputStream

class SessionStoreTest {
 @Test fun preservesRawNullAndQuotesInBothFormats(){
  val dir=Files.createTempDirectory("rexton-session").toFile();val store=SessionStore(dir)
  val id=store.start("simulator");store.append(JSONObject().put("type","reading").put("raw_hex","0D3E").put("raw_text","x,\"quoted\"\r\n>").put("value",JSONObject.NULL).put("unit","°C"));store.finish()
  val json=ByteArrayOutputStream();store.export(id,true,json)
  val events=JSONObject(json.toString("UTF-8")).getJSONArray("events")
  assertEquals(3,events.length());assertTrue(events.getJSONObject(1).isNull("value"));assertEquals("0D3E",events.getJSONObject(1).getString("raw_hex"))
  val csv=ByteArrayOutputStream();store.export(id,false,csv);assertTrue(csv.toString("UTF-8").contains("x,\"\"quoted\"\""));assertTrue(csv.toString("UTF-8").contains("°C"))
 }
 @Test fun incompleteTailIsPreservedAsDiagnosticRecord(){
  val dir=Files.createTempDirectory("rexton-session").toFile();val store=SessionStore(dir);val id=store.start("sim");store.finish();java.io.File(dir,"$id.jsonl").appendText("{incomplete")
  val out=ByteArrayOutputStream();store.export(id,true,out)
  val events=JSONObject(out.toString("UTF-8")).getJSONArray("events");assertEquals("incomplete_record",events.getJSONObject(2).getString("type"))
 }
 @Test fun csvEscapesFormulaAndExportCannotEscapeDirectory(){
  val store = SessionStore(Files.createTempDirectory("rexton-session").toFile())
  val id = store.start("sim")
  store.append(JSONObject().put("type", "reading").put("detail", "=HYPERLINK(x)").put("value", -12))
  store.finish()

  val csv = ByteArrayOutputStream()
  store.export(id, false, csv)
  val text = csv.toString("UTF-8")
  assertTrue(text.contains("\"'=HYPERLINK(x)\""))
  assertTrue(text.contains("\"-12\""))
  assertThrows(IllegalArgumentException::class.java) {
   store.export("../outside", true, ByteArrayOutputStream())
  }
 }

 @Test fun oldConnectionCannotWriteIntoNewSession(){
  val dir=Files.createTempDirectory("rexton-owner").toFile();val store=SessionStore(dir)
  store.start("old",1);val id=store.start("new",2)
  store.append(JSONObject().put("type","stale_connection"),1);store.append(JSONObject().put("type","current_connection"),2);store.finish()
  val out=ByteArrayOutputStream();store.export(id,true,out);val text=out.toString("UTF-8")
  assertFalse(text.contains("stale_connection"));assertTrue(text.contains("current_connection"))
 }
 @Test fun exportSnapshotDoesNotBlockLiveRecording(){
  val dir=Files.createTempDirectory("rexton-snapshot").toFile();val store=SessionStore(dir);val id=store.start("sim")
  repeat(100){store.append(JSONObject().put("type","initial").put("raw_text","a".repeat(200)))}
  val started=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
  val executor=java.util.concurrent.Executors.newFixedThreadPool(2)
  val out=object:ByteArrayOutputStream(){override fun write(b:ByteArray,off:Int,len:Int){started.countDown();check(release.await(5,java.util.concurrent.TimeUnit.SECONDS));super.write(b,off,len)}}
  try{
   val exporting=executor.submit{store.export(id,true,out)}
   assertTrue(started.await(3,java.util.concurrent.TimeUnit.SECONDS))
   executor.submit{store.append(JSONObject().put("type","after_snapshot"))}.get(2,java.util.concurrent.TimeUnit.SECONDS)
   release.countDown();exporting.get(5,java.util.concurrent.TimeUnit.SECONDS)
   val parsed=JSONObject(out.toString("UTF-8"));assertEquals(101,parsed.getJSONArray("events").length());assertFalse(out.toString("UTF-8").contains("after_snapshot"))
  }finally{release.countDown();executor.shutdownNow();store.finish()}
 }

 @Test fun inventoryExportPreservesRawFramesAndUnknownValues(){
  val store=SessionStore(Files.createTempDirectory("rexton-inventory").toFile());val id=store.start("sim")
  val frame=JSONObject().put("raw_hex","7E803412F80").put("obd_payload_hex","412F80").put("payload_boundary_known",true)
  store.append(JSONObject().put("type","pid_inventory").put("pid","2F").put("ecu","7E8").put("advertised",true).put("status","RAW_UNDECODED").put("value",JSONObject.NULL).put("unit",JSONObject.NULL).put("frames",org.json.JSONArray().put(frame)));store.finish()
  val out=ByteArrayOutputStream();store.export(id,true,out);val event=JSONObject(out.toString("UTF-8")).getJSONArray("events").getJSONObject(1)
  assertTrue(event.isNull("value"));assertTrue(event.isNull("unit"));assertEquals("412F80",event.getJSONArray("frames").getJSONObject(0).getString("obd_payload_hex"))
  val csv=ByteArrayOutputStream();store.export(id,false,csv);assertTrue(csv.toString("UTF-8").contains("RAW_UNDECODED"));assertTrue(csv.toString("UTF-8").contains("412F80"))
 }

 @Test fun replayProvenanceSurvivesJsonAndCsvExport(){
  val store=SessionStore(Files.createTempDirectory("rexton-replay").toFile())
  val id=store.start("Запись Rexton",7,"recording");store.finish()
  val json=ByteArrayOutputStream();store.export(id,true,json)
  val start=JSONObject(json.toString("UTF-8")).getJSONArray("events").getJSONObject(0)
  assertEquals("recording",start.getString("data_source"))
  val csv=ByteArrayOutputStream();store.export(id,false,csv)
  assertTrue(csv.toString("UTF-8").contains("data_source"))
  assertTrue(csv.toString("UTF-8").contains("\"recording\""))
 }
 @Test fun sessionExportIdentifiesAppVersionForPollingComparisons(){
  val store=SessionStore(Files.createTempDirectory("rexton-version").toFile());val id=store.start("test");store.finish()
  val json=ByteArrayOutputStream();store.export(id,true,json)
  val start=JSONObject(json.toString("UTF-8")).getJSONArray("events").getJSONObject(0)
  assertFalse(start.getString("app_version").isBlank());assertTrue(start.getInt("app_version_code")>0)
  val csv=ByteArrayOutputStream();store.export(id,false,csv)
  assertTrue(csv.toString("UTF-8").contains("app_version,app_version_code"))
 }

 @Test fun kwpClearAuditPreservesStatusAndBeforeAfterLists(){
  val store=SessionStore(Files.createTempDirectory("rexton-clear").toFile());val id=store.start("test",9,"synthetic")
  store.append(JSONObject().put("type","dtc").put("code","P0102").put("dtc_status_byte",96),9)
  store.append(JSONObject().put("type","dtc_clear_result").put("status","READBACK_UNCONFIRMED").put("pre_clear_codes",org.json.JSONArray(listOf("P0102"))).put("post_clear_codes",JSONObject.NULL),9);store.finish()
  val out=ByteArrayOutputStream();store.export(id,true,out);val events=JSONObject(out.toString("UTF-8")).getJSONArray("events")
  assertEquals(96,events.getJSONObject(1).getInt("dtc_status_byte"));assertTrue(events.getJSONObject(2).isNull("post_clear_codes"));assertEquals("P0102",events.getJSONObject(2).getJSONArray("pre_clear_codes").getString(0))
  val csv=ByteArrayOutputStream();store.export(id,false,csv);val text=csv.toString("UTF-8")
  assertTrue(text.contains("dtc_status_byte,pre_clear_codes,post_clear_codes"));assertTrue(text.contains("READBACK_UNCONFIRMED"));assertTrue(text.contains("P0102"))
 }

 @Test fun activeSessionCanBeRecoveredWithoutFinishOrTheOriginalStore(){
  val dir=Files.createTempDirectory("rexton-live-recovery").toFile();val live=SessionStore(dir);val id=live.start("test",17,"synthetic")
  try {
   live.append(JSONObject().put("type","wire").put("raw_hex","4F4B3E"),17)
   val recovered=SessionStore(dir);assertNull(recovered.active)
   val out=ByteArrayOutputStream();recovered.export(id,true,out)
   val events=JSONObject(out.toString("UTF-8")).getJSONArray("events")
   assertEquals(2,events.length());assertEquals("4F4B3E",events.getJSONObject(1).getString("raw_hex"))
  } finally {live.finish()}
 }

}
