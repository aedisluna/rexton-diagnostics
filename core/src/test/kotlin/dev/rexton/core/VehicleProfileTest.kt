package dev.rexton.core

import org.junit.Assert.*
import org.junit.Test
class VehicleProfileTest {
    @Test fun ownerEngineFactDoesNotIdentifyAnEcu() {
        val p=VehicleProfile()
        assertEquals("D27DT",p.engineCode);assertEquals("OWNER_CONFIRMED",p.engineSource)
        assertEquals("",p.ecuModel);assertEquals("NOT_IDENTIFIED",p.ecuStatus)
    }
    @Test fun evenAPlausibleTypedModelRemainsUnverified() {
        val p=VehicleProfile("DCM3.1","owner-part","HW","SW")
        assertEquals("OWNER_ENTERED_UNVERIFIED",p.ecuStatus)
        assertEquals("D27DT",p.engineCode)
    }
    @Test fun fieldNormalizationPreservesTheNumberAndCase() {
        val p=VehicleProfile("  model  ","  A 123/45  "," hw.x "," Sw_01 ").normalized()
        assertEquals("A 123/45",p.partNumber);assertEquals("Sw_01",p.software);assertEquals("model",p.ecuModel)
    }
    @Test fun inputBoundsRejectControlCharactersAndLongFields() {
        for(bad in listOf("x".repeat(121),"HW\n01","HW\t01")) {
            try{VehicleProfile(hardware=bad);fail("Must reject invalid identification text")}catch(_:IllegalArgumentException){}
        }
        VehicleProfile(hardware="x".repeat(120))
    }
    @Test fun dtpManualCannotBeSelectedForTheKnownDtEngine() {
        assertFalse(VehicleProfile.allowsManualVariant("D27DTP_EU4"))
        assertTrue(VehicleProfile.allowsManualVariant("UNKNOWN"));assertTrue(VehicleProfile.allowsManualVariant("D27DT_EU4"))
    }
}
