package com.example.obdaiscanner

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Кольцевой debug-лог: Logcat + слушатели UI + файл (переживает рестарт процесса).
 */
object DebugLog {

    private const val TAG = "ObdAiScanner"
    /** Кольцо под подробные PSA-логи: настройка канала + identify + проба дают 100+ строк. */
    private const val MAX = 1200
    private const val PERSIST_FILE = "debug_ring.log"
    private const val PERSIST_EVERY = 8

    @Volatile
    var enabled: Boolean = true

    private val lines = ArrayDeque<String>(MAX)
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var persistDir: File? = null
    private val writesSinceFlush = AtomicInteger(0)
    private val persistQueued = AtomicBoolean(false)
    private val persistLock = Any()

    fun initPersistence(context: Context) {
        persistDir = context.applicationContext.filesDir
        try {
            val f = File(persistDir, PERSIST_FILE)
            if (f.exists()) {
                val restored = f.readText(Charsets.UTF_8).lines().filter { it.isNotBlank() }.takeLast(MAX)
                synchronized(lines) {
                    lines.clear()
                    restored.forEach { lines.addLast(it) }
                }
            }
        } catch (_: Exception) {
        }
    }

    fun timestamp(): String = timeFmt.format(Date())

    fun addListener(listener: (String) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (String) -> Unit) {
        listeners.remove(listener)
    }

    fun clear() {
        synchronized(lines) { lines.clear() }
        persistNow()
        listeners.forEach { it("— debug cleared —\n") }
    }

    fun snapshot(): String = synchronized(lines) { lines.joinToString("\n") }

    fun persistNow() {
        val dir = persistDir ?: return
        val text = snapshot()
        synchronized(persistLock) {
            try {
                File(dir, PERSIST_FILE).writeText(text, Charsets.UTF_8)
                writesSinceFlush.set(0)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Сброс на диск вне вызывающего потока.
     * sendCommand держит lock адаптера и логирует TX/RX — синхронная запись файла
     * в этот момент подвешивает и опрос, и «Подготовить контекст».
     */
    private fun persistAsync() {
        if (persistDir == null) return
        if (!persistQueued.compareAndSet(false, true)) return
        thread(name = "debug-persist", isDaemon = true) {
            try {
                persistNow()
            } finally {
                persistQueued.set(false)
            }
        }
    }

    fun d(msg: String) = write("D", msg)
    fun i(msg: String) = write("I", msg)
    fun w(msg: String) = write("W", msg)
    fun e(msg: String, t: Throwable? = null) {
        write("E", if (t != null) "$msg | ${t.javaClass.simpleName}: ${t.message}" else msg)
        if (t != null) {
            Log.e(TAG, msg, t)
            t.stackTrace.take(12).forEach { write("E", "  at $it") }
        }
        persistAsync()
    }

    fun tx(cmd: String) = d("TX >> $cmd")
    fun rx(resp: String) = d("RX << ${resp.take(200)}")

    /** Заголовок блока: выгрузку лога проще читать глазами, когда у этапов есть границы. */
    fun sep(title: String) = i("──── $title ────")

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
        listeners.forEach {
            try {
                it(line)
            } catch (_: Exception) {
            }
        }
        if (writesSinceFlush.incrementAndGet() >= PERSIST_EVERY) {
            persistAsync()
        }
    }
}
