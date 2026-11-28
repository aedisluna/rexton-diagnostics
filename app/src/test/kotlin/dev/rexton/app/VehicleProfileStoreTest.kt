package dev.rexton.app

import dev.rexton.core.VehicleProfile
import java.io.File
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class VehicleProfileStoreTest {
    private fun directory()=Files.createTempDirectory("rexton-profile").toFile()
    @Test fun savedIdentitySurvivesAStoreRecreationWithoutBecomingEcuRead() {
        val file=File(directory(),"profile.json");val first=VehicleProfileStore(file)
        first.save(VehicleProfile(" model ","part","HW1","SW1"))
        val restored=VehicleProfileStore(file)
        assertEquals(VehicleProfile("model","part","HW1","SW1"),restored.current)
        assertNull(restored.error)
        val json=JSONObject(file.readText())
        assertFalse(json.getBoolean("ecu_variant_confirmed"));assertEquals("OWNER_ENTERED_UNVERIFIED",json.getString("ecu_identification_status"))
    }
    @Test fun replacementUsesTheLatestCompleteProfileAndLeavesNoTempFile() {
        val dir=directory();val file=File(dir,"profile.json");val store=VehicleProfileStore(file)
        store.save(VehicleProfile(hardware="old"));store.save(VehicleProfile(hardware="new"))
        assertEquals("new",VehicleProfileStore(file).current.hardware)
        assertEquals(listOf("profile.json"),dir.list()!!.toList())
    }
    @Test fun corruptUnknownSchemaAndOtherEngineFilesArePreserved() {
        val bad=listOf("{broken",VehicleProfileJson.encode(VehicleProfile()).put("schema_version",99).toString(),VehicleProfileJson.encode(VehicleProfile()).put("engine_code","D27DTP").toString())
        for(raw in bad) {
            val file=File(directory(),"profile.json");file.writeText(raw)
            val store=VehicleProfileStore(file)
            assertEquals(VehicleProfile(),store.current);assertNotNull(store.error);assertEquals(raw,file.readText())
        }
    }
    @Test fun missingProfileKeepsKnownDtAndUnknownEcuWithoutCreatingAFile() {
        val file=File(directory(),"missing.json");val store=VehicleProfileStore(file)
        assertFalse(file.exists());assertNull(store.error);assertEquals("D27DT",store.current.engineCode);assertEquals("NOT_IDENTIFIED",store.current.ecuStatus)
    }
    @Test fun editedFlagsCannotPromoteOwnerTextToVerifiedIdentification() {
        val file=File(directory(),"profile.json")
        file.writeText(VehicleProfileJson.encode(VehicleProfile("DCM3.2AP")).put("ecu_variant_confirmed",true).put("ecu_identification_status","ECU_READ_VERIFIED").put("engine_source","ECU_READ").toString())
        val restored=VehicleProfileStore(file)
        val json=VehicleProfileJson.encode(restored.current)
        assertFalse(json.getBoolean("ecu_variant_confirmed"));assertEquals("OWNER_CONFIRMED",json.getString("engine_source"));assertEquals("OWNER_ENTERED_UNVERIFIED",json.getString("ecu_identification_status"))
    }
    @Test fun oversizedProfileAndWrongFieldTypeDoNotBecomeIdentifiers() {
        val file=File(directory(),"profile.json");file.writeText("x".repeat(17000))
        assertNotNull(VehicleProfileStore(file).error)
        file.writeText(VehicleProfileJson.encode(VehicleProfile()).put("ecu_hardware",42).toString())
        assertNotNull(VehicleProfileStore(file).error)
    }
    @Test fun failedFileReplacementDoesNotPublishNewState() {
        val file=File(directory(),"profile.json");file.mkdir();File(file,"keep.txt").writeText("keep")
        val store=VehicleProfileStore(file)
        try{store.save(VehicleProfile(hardware="new"));fail("Directory cannot be replaced")}catch(_:Exception){}
        assertEquals(VehicleProfile(),store.current);assertTrue(File(file,"keep.txt").exists())
        assertFalse(file.parentFile!!.list()!!.any{it.endsWith(".tmp")})
    }
    @Test fun profileUpdateAndNewSessionExportRetainProvenanceWithoutRewritingOlderSession() {
        var profile=VehicleProfile();val store=SessionStore(directory()){profile}
        val old=store.start("test",1,"synthetic")
        val before=ByteArrayOutputStream();store.export(old,true,before)
        profile=VehicleProfile("test model","part","HW","SW")
        store.append(VehicleProfileJson.sessionEvent(JSONObject().put("type","vehicle_profile_update").put("timestamp","t"),profile),1,old)
        val updated=ByteArrayOutputStream();store.export(old,true,updated)
        val events=JSONObject(updated.toString("UTF-8")).getJSONArray("events")
        assertEquals("NOT_IDENTIFIED",events.getJSONObject(0).getString("ecu_identification_status"))
        assertEquals("OWNER_ENTERED_UNVERIFIED",events.getJSONObject(1).getString("ecu_identification_status"))
        val next=store.start("test",2,"synthetic");val new=ByteArrayOutputStream();store.export(next,true,new)
        val start=JSONObject(new.toString("UTF-8")).getJSONArray("events").getJSONObject(0)
        assertEquals("D27DT",start.getString("engine_code"));assertEquals("test model",start.getJSONObject("vehicle_profile").getString("ecu_model"));assertFalse(start.getBoolean("ecu_variant_confirmed"))
        val csv=ByteArrayOutputStream();store.export(next,false,csv)
        assertTrue(csv.toString("UTF-8").contains("vehicle_profile"));assertTrue(csv.toString("UTF-8").contains("OWNER_ENTERED_UNVERIFIED"))
        assertFalse(before.toString("UTF-8").contains("test model"));store.finish()
    }
    @Test fun closedProfileSnapshotSurvivesGzipAndZipAfterProfileChanges() {
        val dir=directory();var profile=VehicleProfile("test ECU","part","HW","SW")
        val store=SessionStore(dir){profile};val id=store.start("test",1,"synthetic");store.finish()
        val original=File(dir,"$id.jsonl").readBytes()
        profile=VehicleProfile("different ECU")
        val archive=store.archiveClosed();assertEquals(1,archive.compressed);assertTrue(archive.errors.isEmpty())
        val packed=File(dir,"$id.jsonl.gz")
        assertArrayEquals(original,java.util.zip.GZIPInputStream(packed.inputStream()).use{it.readBytes()})
        val zip=ByteArrayOutputStream();store.exportZip(id,true,zip)
        java.util.zip.ZipInputStream(zip.toByteArray().inputStream()).use { input ->
            assertEquals("rexton-$id.json",input.nextEntry.name)
            val header=JSONObject(input.readBytes().toString(Charsets.UTF_8)).getJSONArray("events").getJSONObject(0)
            assertEquals("D27DT",header.getString("engine_code"));assertFalse(header.getBoolean("ecu_variant_confirmed"))
            assertEquals("test ECU",header.getJSONObject("vehicle_profile").getString("ecu_model"))
            assertEquals("OWNER_ENTERED_UNVERIFIED",header.getString("ecu_identification_status"));assertNull(input.nextEntry)
        }
    }

}
