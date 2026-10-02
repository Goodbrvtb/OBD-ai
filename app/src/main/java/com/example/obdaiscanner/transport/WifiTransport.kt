package com.example.obdaiscanner.transport

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Wi-Fi ELM327 (TCP): адаптер создаёт точку доступа,
 * телефон подключается к ней, адаптер доступен по адресу хост:порт.
 * Типичные адреса: 192.168.0.10:35000, 192.168.1.10:35000, 10.0.0.10:35000
 */
class WifiTransport(
    private val host: String,
    private val port: Int = 35000,
    private val timeoutMs: Int = 10000
) : ObdTransport {

    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    override val isConnected: Boolean get() = socket?.isConnected == true && socket?.isClosed == false

    override fun connect() {
        socket = Socket()
        socket!!.connect(InetSocketAddress(host, port), timeoutMs)
        socket!!.soTimeout = 200
        input = socket!!.inputStream
        output = socket!!.outputStream
    }

    override fun disconnect() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    override fun write(data: ByteArray) {
        val out = output ?: throw java.io.IOException("Wi-Fi не подключён")
        out.write(data)
        out.flush()
    }

    override fun read(buffer: ByteArray, timeoutMs: Long): Int {
        val inp = input ?: return -1
        val s = socket
        if (s == null || s.isClosed || !s.isConnected) return -1
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            while (System.currentTimeMillis() < deadline) {
                if (inp.available() > 0) {
                    val n = inp.read(buffer, 0, minOf(buffer.size, inp.available()))
                    return if (n < 0) -1 else n
                }
                Thread.sleep(10)
            }
        } catch (_: java.io.IOException) {
            return -1
        }
        return 0
    }
}
