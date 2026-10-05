package com.example.obdaiscanner

import android.app.Application
import android.os.Process
import java.io.File
import kotlin.concurrent.thread

/**
 * Ловит необработанные исключения и пишет их в файл —
 * после «вылета на главный экран» (убийство процесса) in-memory DebugLog пуст.
 */
class ObdApp : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        WorkLog.init(this)
        TripRecorder.init(this)
        GpsFeed.init(this)
        DebugLog.initPersistence(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                DebugLog.e("FATAL ${t.name}", e)
                DebugLog.persistNow()
                File(filesDir, CRASH_FILE).writeText(
                    buildString {
                        appendLine(DebugLog.timestamp())
                        appendLine("thread=${t.name}")
                        appendLine(e.stackTraceToString())
                        appendLine()
                        appendLine("--- debug ring ---")
                        appendLine(DebugLog.snapshot())
                    },
                    Charsets.UTF_8
                )
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(t, e)
                ?: run {
                    Process.killProcess(Process.myPid())
                    kotlin.system.exitProcess(10)
                }
        }
        // подтянуть прошлый crash в кольцо (если процесс умер)
        thread(name = "crash-load", isDaemon = true) {
            try {
                val f = File(filesDir, CRASH_FILE)
                if (f.exists() && f.length() in 1..200_000) {
                    DebugLog.w("Последний crash-файл найден (${f.length()} байт) — см. Debug / файл crash_last.txt")
                }
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val CRASH_FILE = "crash_last.txt"
        @Volatile var instance: ObdApp? = null
            private set
    }
}
