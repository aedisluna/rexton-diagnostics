package dev.rexton.app
import dev.rexton.core.ManualDefinition
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONArray
import java.io.File
class ManualCatalogueTest {
 @Test fun allDescriptionsHaveManualPageAndScope(){
  val a=JSONArray(File("src/main/assets/dtc-manual.json").readText(Charsets.UTF_8));assertEquals(48,a.length())
  val keys=mutableSetOf<String>()
  for(i in 0 until a.length()){
   val o=a.getJSONObject(i);val d=ManualDefinition(o.getString("code"),o.getString("description"),o.getString("manual"),o.getString("edition"),o.getString("page"),o.getString("ecuProfile"),o.getString("sourceUrl"))
   assertTrue(keys.add(d.code+":"+d.ecuProfile));assertTrue(d.sourceUrl.contains("Enging_SM.pdf#page="));assertFalse(d.manual.contains("scanner",ignoreCase=true))
   if(d.code in listOf("P0405","P0406","P0407","P0408"))assertEquals("D27DTP_EU4",d.ecuProfile)
  }
 }
}
