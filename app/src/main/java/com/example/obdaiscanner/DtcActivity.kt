package com.example.obdaiscanner

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import kotlin.concurrent.thread

class DtcActivity : BaseScreenActivity() {

    private lateinit var model: LocalDiagnosticModel
    private lateinit var txtMil: TextView
    private lateinit var txtDtc: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupScreen("Ошибки (DTC)", R.layout.content_dtc)
        model = LocalDiagnosticModel(this)
        txtMil = findViewById(R.id.txtMil)
        txtDtc = findViewById(R.id.txtDtc)

        findViewById<Button>(R.id.btnReadDtc).setOnClickListener { read() }
        findViewById<Button>(R.id.btnClearDtc).setOnClickListener { clear() }

        if (ObdSession.lastDtcs.isNotEmpty() || ObdSession.milCount > 0) {
            render(ObdSession.lastDtcs, ObdSession.lastPendingDtcs, ObdSession.milOn, ObdSession.milCount)
        }
    }

    private fun read() {
        val obd = requireObdOrToast() ?: return
        txtDtc.text = "Чтение..."
        thread {
            try {
                val (mil, count) = obd.readMilStatus()
                val stored = obd.readDtcs()
                val pending = obd.readPendingDtcs()
                val permanent = try {
                    obd.readPermanentDtcs()
                } catch (_: Exception) {
                    emptyList()
                }
                ObdSession.milOn = mil
                ObdSession.milCount = count
                ObdSession.lastDtcs = stored
                ObdSession.lastPendingDtcs = pending
                WorkLog.append(
                    "DTC: MIL=${if (mil) "ON" else "OFF"} count=$count " +
                        "stored=$stored pending=$pending permanent=$permanent"
                )
                runOnUi { render(stored, pending, mil, count, permanent) }
            } catch (e: Exception) {
                DebugLog.e("readDtc", e)
                runOnUi { txtDtc.text = "Ошибка: ${e.message}" }
            }
        }
    }

    private fun clear() {
        val obd = requireObdOrToast() ?: return
        thread {
            try {
                obd.clearDtcs()
                ObdSession.lastDtcs = emptyList()
                ObdSession.lastPendingDtcs = emptyList()
                ObdSession.milOn = false
                ObdSession.milCount = 0
                WorkLog.append("DTC сброшены")
                runOnUi {
                    txtMil.text = "MIL: сброшено"
                    txtDtc.text = "Ошибки сброшены в ЭБУ."
                }
            } catch (e: Exception) {
                runOnUi { txtDtc.text = "Не удалось сбросить: ${e.message}" }
            }
        }
    }

    private fun render(
        stored: List<String>,
        pending: List<String>,
        mil: Boolean,
        count: Int,
        permanent: List<String> = emptyList()
    ) {
        txtMil.text = "Check Engine (MIL): ${if (mil) "ГОРИТ" else "не горит"} · по ECU: $count"
        txtDtc.text = buildString {
            append("Блок: ${ObdSession.ecuLabel}\n\n")
            if (stored.isEmpty()) append("Сохранённых ошибок нет.\n")
            else {
                append("=== Сохранённые (${stored.size}) ===\n\n")
                stored.forEach { code ->
                    append(model.describeDtc(code))
                    append("\n\n")
                }
            }
            if (pending.isNotEmpty()) {
                append("=== Ожидающие (${pending.size}) ===\n\n")
                pending.forEach { code ->
                    append(model.describeDtc(code))
                    append("\n\n")
                }
            }
            if (permanent.isNotEmpty()) {
                append("=== Постоянные / Mode 0A (${permanent.size}) ===\n\n")
                permanent.forEach { code ->
                    append(model.describeDtc(code))
                    append("\n\n")
                }
            }
        }.trim()
    }

    private fun runOnUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else Handler(Looper.getMainLooper()).post(block)
    }
}
