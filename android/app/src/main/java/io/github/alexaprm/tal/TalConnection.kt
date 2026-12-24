package io.github.alexaprm.tal

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** The Bluetooth LE transport of a [ModuleLink]. */
@SuppressLint("MissingPermission")
class TalConnection(private val context: Context, private val device: BluetoothDevice) : ModuleLink() {
    private var gatt: BluetoothGatt? = null
    private var command: BluetoothGattCharacteristic? = null
    private var data: BluetoothGattCharacteristic? = null
    private var mtu = 23

    private var connected: CompletableDeferred<Unit>? = null
    private var mtuChanged: CompletableDeferred<Int>? = null
    private var discovered: CompletableDeferred<Unit>? = null
    private var descriptorWritten: CompletableDeferred<Int>? = null
    private var written: CompletableDeferred<Int>? = null
    private val responses = Channel<ByteArray>(Channel.UNLIMITED)
    private val acks = Channel<ByteArray>(Channel.UNLIMITED)

    @Volatile
    override var isConnected = false
        private set

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                isConnected = true
                connected?.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                isConnected = false
                val error = ModuleException("Bluetooth connection lost (status $status)")
                connected?.completeExceptionally(error)
                mtuChanged?.completeExceptionally(error)
                discovered?.completeExceptionally(error)
                descriptorWritten?.completeExceptionally(error)
                written?.completeExceptionally(error)
                responses.close(error)
                acks.close(error)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, value: Int, status: Int) {
            mtuChanged?.complete(if (status == BluetoothGatt.GATT_SUCCESS) value else 23)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) discovered?.complete(Unit)
            else discovered?.completeExceptionally(ModuleException("Service discovery failed (status $status)"))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            descriptorWritten?.complete(status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            written?.complete(status)
        }

        // Android 13+
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            dispatch(value)
        }

        // Android 12 and older
        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            dispatch(c.value?.copyOf() ?: return)
        }
    }

    private fun dispatch(value: ByteArray) {
        if (value.size < 3) return
        if (Protocol.u8(value, 0) == Protocol.OP_OTA_ACK) acks.trySend(value) else responses.trySend(value)
    }

    override suspend fun connect() {
        connected = CompletableDeferred()
        val g = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw ModuleException("Bluetooth is not available")
        gatt = g
        try {
            withTimeout(15_000) { connected!!.await() }

            mtuChanged = CompletableDeferred()
            if (g.requestMtu(517)) mtu = withTimeoutOrNull(5_000) { mtuChanged!!.await() } ?: 23
            if (mtu < 100) throw ModuleException("The phone and the module could not agree on a usable packet size (MTU $mtu)")

            discovered = CompletableDeferred()
            if (!g.discoverServices()) throw ModuleException("Service discovery could not start")
            withTimeout(15_000) { discovered!!.await() }

            val service = g.getService(Protocol.SERVICE) ?: throw ModuleException("This is not an ambient light module")
            command = service.getCharacteristic(Protocol.COMMAND)
            data = service.getCharacteristic(Protocol.DATA)
            val response = service.getCharacteristic(Protocol.RESPONSE)
            if (command == null || data == null || response == null) throw ModuleException("The module's firmware is not compatible with this app")

            g.setCharacteristicNotification(response, true)
            val cccd = response.getDescriptor(Protocol.CCCD) ?: throw ModuleException("The module does not offer notifications")
            descriptorWritten = CompletableDeferred()
            val started = if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            if (!started) throw ModuleException("Could not enable notifications")
            val status = withTimeout(5_000) { descriptorWritten!!.await() }
            if (status != BluetoothGatt.GATT_SUCCESS) throw ModuleException("Could not enable notifications (status $status)")
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        } catch (e: Exception) {
            close()
            throw if (e is ModuleException) e else ModuleException("Could not connect: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun close() {
        isConnected = false
        gatt?.let {
            try {
                it.disconnect()
                it.close()
            } catch (_: Exception) {
            }
        }
        gatt = null
    }

    private suspend fun write(c: BluetoothGattCharacteristic, value: ByteArray, type: Int) {
        val g = gatt ?: throw ModuleException("Not connected")
        var attempt = 0
        while (true) {
            val w = CompletableDeferred<Int>()
            written = w
            val started = if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, value, type) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                c.value = value
                c.writeType = type
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
            if (started) {
                val status = withTimeout(10_000) { w.await() }
                if (status != BluetoothGatt.GATT_SUCCESS) throw ModuleException("Bluetooth write failed (status $status)")
                return
            }
            // The stack is still busy with the previous packet.
            if (!isConnected || ++attempt > 200) throw ModuleException("Bluetooth write could not start")
            delay(10)
        }
    }

    override suspend fun transact(op: Int, seq: Int, request: ByteArray, timeoutMs: Long): ByteArray {
        val c = command ?: throw ModuleException("Not connected")
        // Drop answers nobody waited for.
        while (responses.tryReceive().isSuccess) Unit
        write(c, request, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        return withTimeoutOrNull(timeoutMs) {
            var r: ByteArray
            do {
                r = responses.receive()
            } while (Protocol.u8(r, 0) != op || Protocol.u8(r, 1) != seq)
            r
        } ?: throw ModuleException("The module did not answer")
    }

    override val chunkSize get() = (mtu - 3).coerceAtMost(509)

    override suspend fun sendData(chunk: ByteArray) {
        write(data ?: throw ModuleException("Not connected"), chunk, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
    }

    override fun discardAcks() {
        while (acks.tryReceive().isSuccess) Unit
    }

    override suspend fun receiveAck(timeoutMs: Long): ByteArray? = withTimeoutOrNull(timeoutMs) { acks.receive() }
}
