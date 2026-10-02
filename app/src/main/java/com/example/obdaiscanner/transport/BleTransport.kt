package com.example.obdaiscanner.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import com.example.obdaiscanner.DebugLog
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * BLE-транспорт для ELM327 с UART-профилем.
 * Подключение только по MAC (выбор устройства — в UI).
 * Сервис Nordic-UART: FFE0 / FFE1 (с fallback на любую writable-характеристику).
 */
@SuppressLint("MissingPermission")
class BleTransport(
    private val context: Context,
    private val macAddress: String,
    private val serviceUuid: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"),
    private val charUuid: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
) : ObdTransport {

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private val rxQueue = ArrayBlockingQueue<Byte>(4096)
    @Volatile private var connected = false
    private val connectLatch = AtomicReference<CountDownLatch?>(null)
    private val cccdLatch = AtomicReference<CountDownLatch?>(null)
    private val writeLatch = AtomicReference<CountDownLatch?>(null)
    @Volatile private var connectError: String? = null

    override val isConnected: Boolean get() = connected

    override fun connect() {
        disconnectInternal(clearError = true)
        connectError = null
        val latch = CountDownLatch(1)
        connectLatch.set(latch)

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = btManager.adapter ?: throw Exception("Bluetooth недоступен")
        if (!adapter.isEnabled) throw Exception("Bluetooth выключен")

        val device = adapter.getRemoteDevice(macAddress.uppercase())
        DebugLog.i("BLE connect $macAddress")
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(context, false, gattCallback)
        }
        if (!latch.await(15, TimeUnit.SECONDS) || !connected) {
            disconnectInternal(clearError = false)
            throw Exception(connectError ?: "Таймаут подключения BLE")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    DebugLog.i("BLE STATE_CONNECTED status=$status")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        g.requestMtu(512)
                    }
                    g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    DebugLog.w("BLE STATE_DISCONNECTED status=$status")
                    connected = false
                    connectError = "BLE отключён (status=$status)"
                    connectLatch.get()?.countDown()
                    writeLatch.get()?.countDown()
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            DebugLog.d("BLE MTU=$mtu status=$status")
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                connectError = "discoverServices status=$status"
                connectLatch.get()?.countDown()
                return
            }
            val svc = g.getService(serviceUuid)
            if (svc == null) {
                writeChar = g.services.flatMap { it.characteristics }.firstOrNull {
                    (it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                }
            } else {
                writeChar = svc.getCharacteristic(charUuid)
                    ?: svc.characteristics.firstOrNull {
                        (it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                    }
            }
            if (writeChar == null) {
                connectError = "Записываемая характеристика не найдена"
                connectLatch.get()?.countDown()
                return
            }
            g.setCharacteristicNotification(writeChar, true)
            val cccd = writeChar!!.getDescriptor(
                UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
            )
            if (cccd != null) {
                val waitCccd = CountDownLatch(1)
                cccdLatch.set(waitCccd)
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                val ok = g.writeDescriptor(cccd)
                if (!ok) {
                    DebugLog.w("BLE CCCD writeDescriptor returned false — continue")
                    finishConnectReady()
                } else {
                    // не блокируем callback-поток; ready выставит onDescriptorWrite
                    // fallback: если дескриптор не придёт — таймаут в connect() уже сработал бы
                    // здесь ждём на отдельном коротком пути через finish из onDescriptorWrite
                }
            } else {
                DebugLog.w("BLE CCCD отсутствует — notifications best-effort")
                finishConnectReady()
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            DebugLog.d("BLE CCCD write status=$status")
            cccdLatch.get()?.countDown()
            finishConnectReady()
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                DebugLog.w("BLE write status=$status")
            }
            writeLatch.get()?.countDown()
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            val data = characteristic.value ?: return
            offerRx(data)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            offerRx(value)
        }
    }

    private fun offerRx(data: ByteArray) {
        for (b in data) {
            if (!rxQueue.offer(b)) {
                rxQueue.poll()
                rxQueue.offer(b)
            }
        }
    }

    private fun finishConnectReady() {
        if (writeChar == null) return
        connected = true
        connectError = null
        connectLatch.get()?.countDown()
        DebugLog.i("BLE ready")
    }

    override fun write(data: ByteArray) {
        val ch = writeChar ?: throw Exception("BLE не подключён")
        val g = gatt ?: throw Exception("BLE не подключён")
        if (!connected) throw Exception("BLE отключён")

        val wait = CountDownLatch(1)
        writeLatch.set(wait)
        @Suppress("DEPRECATION")
        ch.value = data
        ch.writeType = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        val ok = g.writeCharacteristic(ch)
        if (!ok) {
            writeLatch.compareAndSet(wait, null)
            throw Exception("BLE writeCharacteristic failed")
        }
        // NO_RESPONSE часто не даёт callback — короткий wait
        val got = wait.await(400, TimeUnit.MILLISECONDS)
        if (!got && ch.writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) {
            DebugLog.w("BLE write callback timeout")
        }
    }

    override fun read(buffer: ByteArray, timeoutMs: Long): Int {
        if (!connected && rxQueue.isEmpty()) return -1
        var n = 0
        val deadline = System.currentTimeMillis() + timeoutMs
        while (n < buffer.size && System.currentTimeMillis() < deadline) {
            val b = rxQueue.poll(50, TimeUnit.MILLISECONDS) ?: continue
            buffer[n++] = b
            while (n < buffer.size) {
                val more = rxQueue.poll() ?: break
                buffer[n++] = more
            }
            break
        }
        return n
    }

    override fun disconnect() {
        disconnectInternal(clearError = true)
    }

    private fun disconnectInternal(clearError: Boolean) {
        connected = false
        if (clearError) connectError = null
        try {
            gatt?.disconnect()
        } catch (_: Exception) {
        }
        try {
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        writeChar = null
        rxQueue.clear()
        connectLatch.get()?.countDown()
        cccdLatch.get()?.countDown()
        writeLatch.get()?.countDown()
        connectLatch.set(null)
        cccdLatch.set(null)
        writeLatch.set(null)
    }
}
