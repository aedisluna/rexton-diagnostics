@file:Suppress("MissingPermission")
package dev.rexton.transport

import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class AdapterDevice(val address: String, val title: String, val rssi: Int? = null, val bonded: Boolean = false)
class DeviceDiscovery(context: Context, private val scope: CoroutineScope, private val diagnostic: (String) -> Unit) {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val found = MutableStateFlow<List<AdapterDevice>>(emptyList())
    val devices = found.asStateFlow()
    private var scanning = false
    private var stopJob: Job? = null
    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val item = AdapterDevice(device.address, result.scanRecord?.deviceName ?: device.name ?: "Без имени", result.rssi, device.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED)
            found.update { old -> (old.filterNot { it.address == item.address } + item).sortedByDescending { it.rssi } }
        }
        override fun onScanFailed(errorCode: Int) { scanning = false; diagnostic("BLE scan failed: $errorCode") }
    }
    fun bonded(): List<AdapterDevice> = manager?.adapter?.bondedDevices.orEmpty().map { AdapterDevice(it.address, it.name ?: "Без имени", bonded = true) }
    fun scan() {
        stop(); found.value = emptyList()
        val adapter = manager?.adapter ?: error("Bluetooth не поддерживается")
        check(adapter.isEnabled) { "Включите Bluetooth" }
        val scanner = adapter.bluetoothLeScanner ?: error("BLE scanner недоступен")
        scanning = true
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        diagnostic("BLE: поиск устройств, 12 секунд; UUID-фильтр не применяется")
        stopJob = scope.launch { delay(12000); stop() }
    }
    fun stop() { stopJob?.cancel(); if (scanning) { runCatching { manager?.adapter?.bluetoothLeScanner?.stopScan(callback) }; scanning = false } }
}
