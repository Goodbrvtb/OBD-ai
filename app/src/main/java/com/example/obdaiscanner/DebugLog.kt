package com.example.obdaiscanner

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Кольцевой debug-лог: Logcat + слушатели UI.
 */
object DebugLog {

    private const val TAG = "ObdAiScanner"
    private const val MAX = 400

    @Volatile
    var enabled: Boolean = true

    private val lines = ArrayDeque<String>(MAX)
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun addListener(listener: (String) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (String) -> Unit) {
        listeners.remove(listener)
    }

    fun clear() {
        synchronized(lines) { lines.clear() }
        listeners.forEach { it("— debug cleared —\n") }
    }

    fun snapshot(): String = synchronized(lines) { lines.joinToString("\n") }

    fun d(msg: String) = write("D", msg)
    fun i(msg: String) = write("I", msg)
    fun w(msg: String) = write("W", msg)
    fun e(msg: String, t: Throwable? = null) {
        write("E", if (t != null) "$msg | ${t.message}" else msg)
        if (t != null) Log.e(TAG, msg, t)
    }

    fun tx(cmd: String) = d("TX >> $cmd")
    fun rx(resp: String) = d("RX << ${resp.take(200)}")

    private fun write(level: String, msg: String) {
        when (level) {
            "D" -> Log.d(TAG, msg)
            "I" -> Log.i(TAG, msg)
            "W" -> Log.w(TAG, msg)
            else -> Log.e(TAG, msg)
        }
        if (!enabled) return
        val line = "${timeFmt.format(Date())} [$level] $msg"
        synchronized(lines) {
            if (lines.size >= MAX) lines.removeFirst()
            lines.addLast(line)
        }
        listeners.forEach { it(line) }
    }
}
