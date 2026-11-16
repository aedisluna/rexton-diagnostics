@file:Suppress("MissingPermission")
package dev.rexton.transport

import android.bluetooth.*
import android.content.*
import android.os.Build
import android.os.ParcelUuid
import dev.rexton.core.ElmTransport
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

class ClassicTransport(private val context: Context, address: String, private val diagnostic: (String) -> Unit, private val lost: (String) -> Unit) : ElmTransport {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val device = manager.adapter.getRemoteDevice(address)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val packets = Channel<ByteArray>(512)
    override val incoming = packets.receiveAsFlow()
    override val name = "Classic SPP $address"
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var closed = false
    suspend fun connect() {
        check(device.bondState == BluetoothDevice.BOND_BONDED) { "Сначала выполните сопряжение адаптера в настройках Bluetooth" }
        manager.adapter.cancelDiscovery()
        val spp = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
        val uuids = discoverUuids()
        diagnostic("SDP UUID: ${uuids.joinToString()}")
        check(spp in uuids) { "SDP не объявил Classic Serial Port Profile. Проверьте BLE либо повторите SDP после сопряжения" }
        val s = device.createRfcommSocketToServiceRecord(spp); socket = s
        try {
            withTimeout(15000) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    continuation.invokeOnCancellation { runCatching { s.close() } }
                    scope.launch {
                        try { s.connect(); if (continuation.isActive) continuation.resume(Unit) }
                        catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) }
                    }
                }
            }
            diagnostic("RFCOMM подключён; потоки доступны")
            scope.launch {
                try {
                    val buffer = ByteArray(4096)
                    while (isActive) { val n = s.inputStream.read(buffer); if (n < 0) throw IOException("SPP: конец потока"); packets.send(buffer.copyOf(n)) }
                } catch (e: Exception) { packets.close(e); if (!closed) { lost(e.message ?: "SPP отключён"); close() } }
            }
        } catch (e: Exception) { close(); throw e }
    }
    private suspend fun discoverUuids(): List<UUID> {
        val result = CompletableDeferred<List<UUID>>()
        val receiver = object : BroadcastReceiver() {
            @Suppress("DEPRECATION") override fun onReceive(c: Context, intent: Intent) {
                val found = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                if (found?.address != device.address) return
                val values = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)?.mapNotNull { (it as? ParcelUuid)?.uuid }.orEmpty()
                result.complete(values)
            }
        }
        val filter = IntentFilter(BluetoothDevice.ACTION_UUID)
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED) else context.registerReceiver(receiver, filter)
        return try {
            if (!device.fetchUuidsWithSdp()) device.uuids?.map { it.uuid }.orEmpty()
            else withTimeoutOrNull(10000) { result.await() } ?: device.uuids?.map { it.uuid }.orEmpty()
        } finally { context.unregisterReceiver(receiver) }
    }
    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        check(!closed) { "SPP закрыт" }
        val s = socket ?: error("SPP не подключён")
        withTimeout(7000) {
            suspendCancellableCoroutine<Unit> { continuation ->
                continuation.invokeOnCancellation { runCatching { s.close() } }
                scope.launch { try { s.outputStream.write(bytes); s.outputStream.flush(); if (continuation.isActive) continuation.resume(Unit) } catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) } }
            }
        }
    }
    override fun close() { if (closed) return; closed = true; runCatching { socket?.close() }; socket = null; scope.cancel(); packets.close() }
}
