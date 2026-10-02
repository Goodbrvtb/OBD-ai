package com.example.obdaiscanner.transport

/**
 * Абстракция транспорта подключения к OBD-адаптеру.
 * Реализации: Bluetooth Classic, BLE, Wi-Fi (TCP).
 */
interface ObdTransport {
    val isConnected: Boolean
    /** Установить соединение (блокирующий вызов — вызывать в фоновом потоке). */
    fun connect()
    fun disconnect()
    /** Отправить байты адаптеру. */
    fun write(data: ByteArray)
    /**
     * Прочитать до buffer.size байт. Блокирует до timeoutMs.
     * @return количество прочитанных байт (0 — таймаут, -1 — соединение закрыто).
     */
    fun read(buffer: ByteArray, timeoutMs: Long): Int
}
