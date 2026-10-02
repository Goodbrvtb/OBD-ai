package com.example.obdaiscanner

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

class WorkLogActivity : AppCompatActivity() {

    private lateinit var txt: TextView
    private lateinit var scroll: ScrollView
    private lateinit var spinSession: Spinner
    private var sessions: List<WorkLog.SessionInfo> = emptyList()
    private var selected: WorkLog.SessionInfo? = null
    private var pendingExport: String? = null
    private var suppressSpinner = false

    private val listener: (String) -> Unit = { line ->
        runOnUiThread {
            if (selected?.isCurrent != true) return@runOnUiThread
            val cur = txt.text?.toString().orEmpty()
            val base = when {
                cur.startsWith("Лог пуст") || cur.startsWith("Лог сброшен") ||
                    cur.startsWith("Нет данных") -> ""
                else -> cur
            }
            val next = if (base.length > 40000) base.takeLast(25000) else base
            txt.text = next + (if (next.isEmpty()) "" else "\n") + line
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WorkLog.init(this)
        setContentView(R.layout.activity_work_log)
        supportActionBar?.hide()
        txt = findViewById(R.id.txtWorkFull)
        scroll = findViewById(R.id.scrollWork)
        spinSession = findViewById(R.id.spinWorkSession)

        spinSession.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressSpinner) return
                if (pos !in sessions.indices) return
                showSession(sessions[pos])
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        findViewById<Button>(R.id.btnWorkClear).setOnClickListener { onClear() }
        findViewById<Button>(R.id.btnWorkExport).setOnClickListener { exportLog() }
        findViewById<Button>(R.id.btnWorkHome).setOnClickListener { goHome() }

        refreshSessions(selectCurrent = true)
    }

    private fun refreshSessions(selectCurrent: Boolean) {
        sessions = WorkLog.listSessions()
        val labels = if (sessions.isEmpty()) {
            listOf("Нет сессий")
        } else {
            sessions.map { it.label() }
        }
        suppressSpinner = true
        spinSession.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        val idx = when {
            sessions.isEmpty() -> 0
            selectCurrent -> sessions.indexOfFirst { it.isCurrent }.coerceAtLeast(0)
            selected != null -> sessions.indexOfFirst { it.id == selected!!.id }.coerceAtLeast(0)
            else -> 0
        }
        if (sessions.isNotEmpty()) {
            spinSession.setSelection(idx)
            showSession(sessions[idx])
        } else {
            selected = null
            txt.text = "Лог пуст — подключитесь и выполните скан / чтение ошибок."
        }
        suppressSpinner = false
    }

    private fun showSession(info: WorkLog.SessionInfo) {
        selected = info
        val body = WorkLog.loadSessionText(info)
        txt.text = when {
            body.isNotBlank() -> body
            info.isCurrent -> "Лог пуст — выполните скан датчиков или чтение ошибок."
            else -> "Нет данных в файле сессии ${info.id}"
        }
        if (info.isCurrent) {
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun onClear() {
        val sel = selected
        when {
            sel == null -> {
                WorkLog.clearCurrentOnly()
                txt.text = "Лог сброшен."
            }
            sel.isCurrent -> {
                WorkLog.clearCurrentOnly()
                txt.text = "Лог сброшен."
                refreshSessions(selectCurrent = true)
            }
            else -> {
                AlertDialog.Builder(this)
                    .setTitle("Удалить сессию?")
                    .setMessage(sel.label())
                    .setPositiveButton("Удалить") { _, _ ->
                        WorkLog.deleteSession(sel)
                        refreshSessions(selectCurrent = true)
                        toast("Сессия удалена")
                    }
                    .setNeutralButton("Удалить все сохранённые") { _, _ ->
                        WorkLog.deleteAllSaved()
                        refreshSessions(selectCurrent = true)
                        toast("История очищена")
                    }
                    .setNegativeButton("Отмена", null)
                    .show()
            }
        }
    }

    private fun exportLog() {
        val info = selected
        val body = when {
            info != null -> WorkLog.loadSessionText(info)
            else -> WorkLog.snapshot()
        }
        if (body.isBlank()) {
            toast("Лог работы пуст")
            return
        }
        pendingExport = if (info != null) WorkLog.buildExportText(info) else body
        LogExport.startSaveDialog(this, defaultExportName(info))
    }

    private fun defaultExportName(info: WorkLog.SessionInfo?): String {
        val id = info?.id ?: "current"
        return "obd_work_${id}.txt"
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == LogExport.REQ_EXPORT && resultCode == RESULT_OK) {
            val text = pendingExport ?: return
            if (LogExport.writeUri(this, data?.data, text)) {
                WorkLog.append("Лог экспортирован")
                if (selected?.isCurrent == true) {
                    // listener already adds line
                }
            }
            pendingExport = null
        }
    }

    override fun onStart() {
        super.onStart()
        WorkLog.addListener(listener)
        refreshSessions(selectCurrent = selected?.isCurrent != false)
    }

    override fun onStop() {
        WorkLog.removeListener(listener)
        super.onStop()
    }
}
