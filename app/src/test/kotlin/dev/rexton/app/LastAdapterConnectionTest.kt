package dev.rexton.app

import dev.rexton.transport.GattChannel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LastAdapterConnectionTest {
    private val address = "02:00:00:00:00:01"
    private val channel = GattChannel(
        "4eeda6a7-e338-481e-8265-67f42be5d668",
        "4eeda6a7-e338-481e-8265-67f42be5d669",
        "4eeda6a7-e338-481e-8265-67f42be5d66a",
        writeWithoutResponse = true
    )

    @Test fun storesBleChannelAndModeAcrossLaunches() {
        val known = RecoveryTarget.Ble(address, channel, kwp = false)
        val restored = LastAdapterConnection.decode(LastAdapterConnection.encode(known))
        assertEquals(known, restored)
        val ble = restored as RecoveryTarget.Ble
        val other = channel.copy(rx = channel.tx)
        assertSame(channel, ble.channelFrom(listOf(other, channel)))
        assertNull(ble.channelFrom(listOf(other)))
        assertNull(ble.channelFrom(listOf(channel.copy(writeWithoutResponse = false))))
    }

    @Test fun keepsClassicSeparateFromBleAndKeepsChosenMode() {
        for (kwp in listOf(true, false)) {
            val spp = RecoveryTarget.Spp(address, kwp)
            val snapshot = LastAdapterConnection.encode(spp)
            assertFalse(JSONObject(snapshot).has("service"))
            assertEquals(spp, LastAdapterConnection.decode(snapshot))
        }
    }

    @Test fun invalidSettingsCannotTurnIntoAnotherConnection() {
        val good = LastAdapterConnection.encode(RecoveryTarget.Ble(address, channel))
        for (bad in listOf(null, "old_setting", "{}",
            JSONObject(good).put("address", "bad address").toString(),
            JSONObject(good).put("transport", "synthetic").toString(),
            JSONObject(good).put("tx", "1-1-1-1-1").toString(),
            JSONObject(good).apply { remove("rx") }.toString()
        )) assertNull(LastAdapterConnection.decode(bad))
    }
}
