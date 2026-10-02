package com.example.obdaiscanner

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Отдельный экран debug-лога: просмотр, сброс, экспорт, возврат в меню.
 */
class DebugLogActivity : AppCompatActivity() {

    private lateinit var txt: TextView
    private lateinit var scroll: ScrollView
    private var pendingExport: String? = null

    private val listener: (String) -> Unit = { line ->
        runOnUiThread {
            appendLine(line)
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_debug_log)
        supportActionBar?.hide()

        txt = findViewById(R.id.txtDebugFull)
        scroll = findViewById(R.id.scrollDebug)
        DebugLog.enabled = true

        val snap = DebugLog.snapshot()
        val crashHint = try {
            val f = java.io.File(filesDir, ObdApp.CRASH_FILE)
            if (f.exists() && f.length() > 0) {
                "\n\n——— последний crash (${f.length()} байт) ———\n" +
                    f.readText(Charsets.UTF_8).takeLast(4_000)
            } else ""
        } catch (_: Exception) {
            ""
        }
        txt.text = when {
            snap.isBlank() && crashHint.isBlank() ->
                "Лог пуст — подключитесь и выполните команды.\nПосле вылета смотрите файл crash_last.txt (подгружается сюда)."
            snap.isBlank() -> "Лог в памяти пуст (процесс перезапускался).$crashHint"
            else -> snap + crashHint
        }

        findViewById<Button>(R.id.btnDebugClear).setOnClickListener {
            DebugLog.clear()
            txt.text = "Лог сброшен."
        }
        findViewById<Button>(R.id.btnDebugExport).setOnClickListener { exportLog() }
        findViewById<Button>(R.id.btnDebugHome).setOnClickListener { goHome() }
    }

    private fun exportLog() {
        val body = DebugLog.snapshot().ifBlank { txt.text?.toString().orEmpty() }
        if (body.isBlank() || body.startsWith("Лог пуст") || body.startsWith("Лог сброшен")) {
            toast("Debug-лог пуст")
            return
        }
        pendingExport = buildString {
            appendLine("OBD AI Scanner — Debug log (TX/RX)")
            appendLine("================================")
            appendLine(body)
        }
        LogExport.startSaveDialog(this, "obd_debug_log.txt")
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == LogExport.REQ_EXPORT && resultCode == RESULT_OK) {
            val text = pendingExport ?: return
            if (LogExport.writeUri(this, data?.data, text)) {
                DebugLog.i("Debug log exported")
            }
            pendingExport = null
        }
    }

    override fun onStart() {
        super.onStart()
        DebugLog.addListener(listener)
    }

    override fun onStop() {
        DebugLog.removeListener(listener)
        super.onStop()
    }

    private fun appendLine(line: String) {
        val cur = txt.text?.toString().orEmpty()
        val base = if (cur == "Лог пуст — подключитесь и выполните команды." || cur == "Лог сброшен.") "" else cur
        val next = if (base.length > 50000) base.takeLast(30000) else base
        txt.text = next + (if (next.isEmpty()) "" else "\n") + line
    }
}
