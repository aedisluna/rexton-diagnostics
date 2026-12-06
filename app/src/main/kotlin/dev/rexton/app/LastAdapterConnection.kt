package dev.rexton.app

import dev.rexton.core.ElmSimulator
import dev.rexton.transport.GattChannel
import org.json.JSONObject
import java.util.UUID

internal sealed interface RecoveryTarget {
    val kwp: Boolean

    sealed interface Bluetooth : RecoveryTarget {
        val address: String
        val transportName: String
    }

    data class Ble(override val address: String, val channel: GattChannel, override val kwp: Boolean = true) : Bluetooth {
        override val transportName = "BLE"

        fun channelFrom(discovered: List<GattChannel>): GattChannel? = discovered.firstOrNull { it == channel }
    }

    data class Spp(override val address: String, override val kwp: Boolean = true) : Bluetooth {
        override val transportName = "Classic SPP"
    }

    data class Sim(val scenario: ElmSimulator.Scenario, override val kwp: Boolean) : RecoveryTarget
}

internal object LastAdapterConnection {
    const val PREFERENCE = "last_adapter_connection_v1"
    private val addressPattern = Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")

    fun encode(adapter: RecoveryTarget.Bluetooth): String = JSONObject()
        .put("transport", when (adapter) {
            is RecoveryTarget.Ble -> "ble"
            is RecoveryTarget.Spp -> "spp"
        })
        .put("address", adapter.address)
        .put("kwp", adapter.kwp)
        .apply {
            if (adapter is RecoveryTarget.Ble) {
                put("service", adapter.channel.service)
                put("rx", adapter.channel.rx)
                put("tx", adapter.channel.tx)
                put("write_without_response", adapter.channel.writeWithoutResponse)
            }
        }.toString()

    fun decode(encoded: String?): RecoveryTarget.Bluetooth? {
        if (encoded == null) return null
        return runCatching {
            val row = JSONObject(encoded)
            val address = row.getString("address").uppercase()
            require(addressPattern.matches(address))
            val kwp = row.getBoolean("kwp")
            when (row.getString("transport")) {
                "ble" -> RecoveryTarget.Ble(address, GattChannel(
                    row.uuid("service"), row.uuid("rx"), row.uuid("tx"), row.getBoolean("write_without_response")
                ), kwp)
                "spp" -> RecoveryTarget.Spp(address, kwp)
                else -> null
            }
        }.getOrNull()
    }

    private fun JSONObject.uuid(key: String): String {
        val raw = getString(key)
        val canonical = UUID.fromString(raw).toString()
        require(canonical.equals(raw, ignoreCase = true))
        return canonical
    }
}
