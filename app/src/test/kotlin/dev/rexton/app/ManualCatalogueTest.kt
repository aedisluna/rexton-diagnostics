package dev.rexton.app
import dev.rexton.core.ManualDefinition
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONArray
import java.io.File
class ManualCatalogueTest {
 @Test fun manualGlowCylinderOrderIsNotGenericObdOrder(){
  val a=JSONArray(File("src/main/assets/dtc-manual.json").readText(Charsets.UTF_8))
  for((code,cylinder) in listOf("P0671" to 3,"P0672" to 4,"P0673" to 5,"P0674" to 1,"P0675" to 2)){
   val o=(0 until a.length()).map{a.getJSONObject(it)}.single{it.getString("code")==code}
   assertTrue(o.getString("description").contains("№$cylinder"));assertTrue(o.getString("sourceUrl").endsWith("#page=253"))
  }
 }
 @Test fun vgtDescriptionKeepsManualVariantRestriction(){
  val a=JSONArray(File("src/main/assets/dtc-manual.json").readText(Charsets.UTF_8))
  val o=(0 until a.length()).map{a.getJSONObject(it)}.single{it.getString("code")=="P1235"}
  assertEquals("D27DTP_EU4",o.getString("ecuProfile"));assertTrue(o.getString("sourceUrl").endsWith("#page=260"))
 }
 @Test fun allDescriptionsHaveManualPageAndScope(){
  val a=JSONArray(File("src/main/assets/dtc-manual.json").readText(Charsets.UTF_8));assertEquals(63,a.length())
  val keys=mutableSetOf<String>()
  for(i in 0 until a.length()){
   val o=a.getJSONObject(i);val d=ManualDefinition(o.getString("code"),o.getString("description"),o.getString("manual"),o.getString("edition"),o.getString("page"),o.getString("ecuProfile"),o.getString("sourceUrl"))
   assertTrue(keys.add(d.code+":"+d.ecuProfile));assertTrue(d.sourceUrl.contains("Enging_SM.pdf#page="));assertFalse(d.manual.contains("scanner",ignoreCase=true))
   if(d.code in listOf("P0405","P0406","P0407","P0408"))assertEquals("D27DTP_EU4",d.ecuProfile)
  }
 }
}
