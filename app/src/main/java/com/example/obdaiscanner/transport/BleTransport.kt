package com.example.obdaiscanner.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
    private val connectLatch = CountDownLatch(1)
    @Volatile private var connectError: String? = null

    override val isConnected: Boolean get() = connected

    override fun connect() {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = btManager.adapter ?: throw Exception("Bluetooth недоступен")
        if (!adapter.isEnabled) throw Exception("Bluetooth выключен")

        val device = adapter.getRemoteDevice(macAddress.uppercase())
        gatt = device.connectGatt(context, false, gattCallback)
        if (!connectLatch.await(15, TimeUnit.SECONDS) || !connected) {
            throw Exception(connectError ?: "Таймаут подключения BLE")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices()
            } else {
                connected = false
                connectError = "BLE отключён (status=$status)"
                connectLatch.countDown()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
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
                connectLatch.countDown()
                return
            }
            g.setCharacteristicNotification(writeChar, true)
            val cccd = writeChar!!.getDescriptor(
                UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
            cccd?.let {
                it.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(it)
            }
            connected = true
            connectLatch.countDown()
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val data = characteristic.value ?: return
            data.forEach { b -> rxQueue.offer(b) }
        }
    }

    override fun write(data: ByteArray) {
        val ch = writeChar ?: throw Exception("BLE не подключён")
        ch.value = data
        ch.writeType = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        gatt!!.writeCharacteristic(ch)
    }

    override fun read(buffer: ByteArray, timeoutMs: Long): Int {
        var n = 0
        val deadline = System.currentTimeMillis() + timeoutMs
        while (n < buffer.size && System.currentTimeMillis() < deadline) {
            val b = rxQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
            buffer[n++] = b
            if (rxQueue.isEmpty()) break
        }
        return n
    }

    override fun disconnect() {
        connected = false
        try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {}
        gatt = null
        rxQueue.clear()
    }
}
