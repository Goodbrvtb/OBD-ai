package com.example.obdaiscanner.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import com.example.obdaiscanner.DebugLog
import java.io.IOException
import java.util.UUID

/**
 * Bluetooth Classic SPP — классические ELM327 v1.5/2.1 (HC-05/HC-06).
 *
 * Цепочка fallback (как у многих «капризных» клонов):
 * 1) secure RFCOMM по SPP UUID
 * 2) insecure RFCOMM
 * 3) reflection createRfcommSocket(channel=1)
 */
@SuppressLint("MissingPermission")
class BtClassicTransport(private val mac: String) : ObdTransport {

    private var socket: BluetoothSocket? = null
    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    override val isConnected: Boolean get() = socket?.isConnected == true

    override fun connect() {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: throw Exception("Bluetooth недоступен")
        val device = adapter.getRemoteDevice(mac)
        adapter.cancelDiscovery()

        val errors = mutableListOf<String>()
        val attempts = listOf(
            "secure SPP" to { device.createRfcommSocketToServiceRecord(SPP_UUID) },
            "insecure SPP" to { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            "RFCOMM ch1" to { createChannelSocket(device, 1) }
        )

        for ((label, factory) in attempts) {
            var candidate: BluetoothSocket? = null
            try {
                candidate = factory()
                DebugLog.i("BT Classic try: $label → $mac")
                candidate.connect()
                socket = candidate
                DebugLog.i("BT Classic OK: $label")
                return
            } catch (e: Exception) {
                errors += "$label: ${e.message ?: e.javaClass.simpleName}"
                DebugLog.w("BT Classic fail $label: ${e.message}")
                try {
                    candidate?.close()
                } catch (_: Exception) {
                }
            }
        }
        throw IOException("Bluetooth: не удалось подключиться ($mac)\n" + errors.joinToString("\n"))
    }

    private fun createChannelSocket(device: BluetoothDevice, channel: Int): BluetoothSocket {
        val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
        return method.invoke(device, channel) as BluetoothSocket
    }

    override fun disconnect() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
    }

    override fun write(data: ByteArray) {
        val s = socket ?: throw IOException("BT Classic не подключён")
        s.outputStream.write(data)
        s.outputStream.flush()
    }

    override fun read(buffer: ByteArray, timeoutMs: Long): Int {
        val s = socket ?: return -1
        val inp = try {
            s.inputStream
        } catch (_: Exception) {
            return -1
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            while (System.currentTimeMillis() < deadline) {
                if (!s.isConnected) return -1
                if (inp.available() > 0) {
                    val n = inp.read(buffer, 0, minOf(buffer.size, inp.available()))
                    return if (n < 0) -1 else n
                }
                Thread.sleep(10)
            }
        } catch (e: IOException) {
            DebugLog.w("BT Classic read: ${e.message}")
            return -1
        }
        return 0
    }
}
