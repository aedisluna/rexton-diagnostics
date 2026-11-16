@file:Suppress("MissingPermission", "DEPRECATION")
package dev.rexton.transport

import android.bluetooth.*
import android.content.Context
import android.os.Build
import dev.rexton.core.ElmTransport
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class GattChannel(val service: String, val rx: String, val tx: String, val writeWithoutResponse: Boolean) {
    val label: String get() = "Service $service\nRX $rx\nTX $tx · ${if (writeWithoutResponse) "без ACK" else "с ACK"}"
}
class BleTransport(private val context: Context, address: String, private val diagnostic: (String) -> Unit, private val lost: (String) -> Unit) : ElmTransport {
    private val device = context.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)
    override val name = "BLE ${device.address}"
    private val packets = Channel<ByteArray>(512)
    override val incoming = packets.receiveAsFlow()
    private val connected = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean(false)
    private val operationMutex = Mutex()
    @Volatile private var pending: Pair<String, CompletableDeferred<Unit>>? = null
    @Volatile private var gatt: BluetoothGatt? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var mtu = 23
    private var writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
    private fun finish(key: String, status: Int) {
        val op = pending ?: return
        if (op.first != key) return
        if (status == BluetoothGatt.GATT_SUCCESS) op.second.complete(Unit)
        else op.second.completeExceptionally(IOException("GATT $key: status=$status"))
    }
    private fun receive(value: ByteArray) {
        if (packets.trySend(value.copyOf()).isFailure && !closed.get()) {
            lost("Переполнен буфер BLE; запись остановлена"); close()
        }
    }
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            diagnostic("GATT connection: status=$status, state=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) connected.complete(Unit)
            else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val error = IOException("BLE отключён: GATT status=$status")
                connected.completeExceptionally(error); pending?.second?.completeExceptionally(error); packets.close(error)
                if (!closed.get()) { lost(error.message!!); close() }
            }
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = finish("services", status)
        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = finish("cccd", status)
        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = finish("write", status)
        override fun onMtuChanged(g: BluetoothGatt, value: Int, status: Int) { if (status == BluetoothGatt.GATT_SUCCESS) mtu = value; diagnostic("MTU=$value status=$status") }
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) = receive(value)
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) { if (Build.VERSION.SDK_INT < 33) receive(characteristic.value ?: byteArrayOf()) }
    }
    private suspend fun operation(key: String, start: () -> Boolean) = operationMutex.withLock {
        check(!closed.get()) { "BLE закрыт" }
        val deferred = CompletableDeferred<Unit>(); pending = key to deferred
        try {
            withTimeout(7000) { check(start()) { "GATT $key: операция не принята Android" }; deferred.await() }
        } catch (e: Exception) { close(); throw e }
        finally { pending = null }
    }
    suspend fun discover(): List<GattChannel> {
        try {
            withTimeout(15000) {
                gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE) ?: throw IOException("connectGatt вернул null")
                connected.await()
            }
            val g = gatt ?: error("GATT отсутствует")
            operation("services") { g.discoverServices() }
            val candidates = mutableListOf<GattChannel>()
            for (service in g.services) {
                diagnostic("Service ${service.uuid}")
                service.characteristics.forEach { c -> diagnostic("Characteristic ${c.uuid}: properties=0x${c.properties.toString(16)} descriptors=${c.descriptors.map { it.uuid }}") }
                val inputs = service.characteristics.filter { it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 }
                val outputs = service.characteristics.filter { it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 }
                for (input in inputs) for (output in outputs) {
                    candidates += GattChannel(service.uuid.toString(), input.uuid.toString(), output.uuid.toString(), output.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0)
                }
            }
            diagnostic("Найдено ${candidates.size} сочетаний RX/TX; MTU=$mtu. Команды ещё не отправлены")
            return candidates
        } catch (e: Exception) { close(); throw e }
    }
    suspend fun activate(channel: GattChannel) {
        val g = gatt ?: error("GATT не подключён")
        val service = g.getService(UUID.fromString(channel.service)) ?: error("Сервис не найден")
        val input = service.getCharacteristic(UUID.fromString(channel.rx)) ?: error("RX не найден")
        val output = service.getCharacteristic(UUID.fromString(channel.tx)) ?: error("TX не найден")
        val cccd = input.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")) ?: error("У RX нет стандартного CCCD; канал непригоден для уведомлений")
        check(g.setCharacteristicNotification(input, true)) { "Не удалось включить уведомления GATT" }
        val value = if (input.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        operation("cccd") {
            if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
            else { cccd.value = value; g.writeDescriptor(cccd) }
        }
        tx = output
        writeType = if (channel.writeWithoutResponse) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        diagnostic("Подписка RX включена; выбран канал ${channel.label}")
    }
    override suspend fun write(bytes: ByteArray) {
        val g = gatt ?: error("GATT не подключён"); val output = tx ?: error("RX/TX канал не выбран")
        for (chunk in bytes.toList().chunked((mtu - 3).coerceAtLeast(20))) {
            val value = chunk.toByteArray()
            operation("write") {
                if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(output, value, writeType) == BluetoothStatusCodes.SUCCESS
                else { output.writeType = writeType; output.value = value; g.writeCharacteristic(output) }
            }
        }
    }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pending?.second?.completeExceptionally(IOException("BLE закрыт"))
        connected.completeExceptionally(IOException("BLE закрыт"))
        runCatching { gatt?.disconnect() }; runCatching { gatt?.close() }; gatt = null; packets.close()
    }
}
