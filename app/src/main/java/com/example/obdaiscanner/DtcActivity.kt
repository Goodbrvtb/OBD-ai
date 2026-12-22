package com.example.obdaiscanner

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.concurrent.thread

class DtcActivity : BaseScreenActivity() {

    private lateinit var model: LocalDiagnosticModel
    private lateinit var txtMil: TextView
    private lateinit var txtEcu: TextView
    private lateinit var listDtc: RecyclerView
    private lateinit var txtEmpty: TextView
    private val adapter = DtcAdapter { code, kind ->
        DtcDetailsDialog.show(this, model, code, kind)
    }

    private sealed class Row {
        data class Section(val title: String) : Row()
        data class Code(val code: String, val kind: String, val title: String) : Row()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupScreen(getString(R.string.screen_dtc), R.layout.content_dtc)
        model = LocalDiagnosticModel(this)
        txtMil = findViewById(R.id.txtMil)
        txtEcu = findViewById(R.id.txtDtcEcu)
        listDtc = findViewById(R.id.listDtc)
        txtEmpty = findViewById(R.id.txtDtcEmpty)
        listDtc.layoutManager = LinearLayoutManager(this)
        listDtc.adapter = adapter

        findViewById<Button>(R.id.btnReadDtc).setOnClickListener { read() }
        findViewById<Button>(R.id.btnClearDtc).setOnClickListener { confirmClear() }

        if (ObdSession.lastDtcs.isNotEmpty() || ObdSession.milCount > 0) {
            render(ObdSession.lastDtcs, ObdSession.lastPendingDtcs, ObdSession.milOn, ObdSession.milCount)
        }
    }

    private fun read() {
        val obd = requireObdOrToast() ?: return
        txtEmpty.text = getString(R.string.dtc_reading)
        txtEmpty.visibility = View.VISIBLE
        listDtc.visibility = View.GONE
        thread {
            try {
                val snapshot = obd.readDtcSnapshot()
                val mil = snapshot.milOn
                val count = snapshot.milCount
                val stored = snapshot.stored
                val pending = snapshot.pending
                val permanent = snapshot.permanent
                ObdSession.milOn = mil
                ObdSession.milCount = count
                ObdSession.lastDtcs = stored
                ObdSession.lastPendingDtcs = pending
                ObdSession.lastPermanentDtcs = permanent
                WorkLog.append(
                    "DTC: MIL=${if (mil) "ON" else "OFF"} count=$count " +
                        "stored=$stored pending=$pending permanent=$permanent"
                )
                runOnUi { render(stored, pending, mil, count, permanent) }
            } catch (e: Exception) {
                DebugLog.e("readDtc", e)
                runOnUi {
                    txtEmpty.visibility = View.VISIBLE
                    listDtc.visibility = View.GONE
                    txtEmpty.text = "Ошибка: ${e.message}"
                }
            }
        }
    }

    private fun confirmClear() {
        if (requireObdOrToast() == null) return
        ObdDialogs.appCompatBuilder(this)
            .setTitle(R.string.dtc_clear_title)
            .setMessage(R.string.dtc_clear_message)
            .setPositiveButton(R.string.dtc_clear_confirm) { _, _ -> clear() }
            .setNegativeButton(R.string.dtc_clear_cancel, null)
            .create()
            .also { ObdDialogs.ensureReadable(it) }
            .show()
    }

    private fun clear() {
        val obd = requireObdOrToast() ?: return
        thread {
            try {
                val result = obd.clearDtcsConfirmed()
                if (!result.accepted) {
                    runOnUi {
                        txtEmpty.visibility = View.VISIBLE
                        listDtc.visibility = View.GONE
                        txtEmpty.text =
                            "ЭБУ не подтвердил сброс: ${result.raw.take(40).ifBlank { "нет ответа" }}"
                    }
                    return@thread
                }
                ObdSession.lastDtcs = emptyList()
                ObdSession.lastPendingDtcs = emptyList()
                ObdSession.lastPermanentDtcs = emptyList()
                ObdSession.milOn = false
                ObdSession.milCount = 0
                WorkLog.append("DTC сброшены")
                runOnUi {
                    txtMil.setText(R.string.dtc_mil_cleared)
                    adapter.submit(emptyList())
                    txtEmpty.visibility = View.VISIBLE
                    listDtc.visibility = View.GONE
                    txtEmpty.setText(R.string.dtc_cleared)
                }
            } catch (e: Exception) {
                runOnUi {
                    txtEmpty.visibility = View.VISIBLE
                    txtEmpty.text = "Не удалось сбросить: ${e.message}"
                }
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
        txtMil.text = if (mil) {
            getString(R.string.dtc_mil_on, count)
        } else {
            getString(R.string.dtc_mil_off, count)
        }
        txtEcu.text = getString(R.string.home_ecu_line, ObdSession.ecuLabel)

        val rows = mutableListOf<Row>()
        if (stored.isEmpty() && pending.isEmpty() && permanent.isEmpty()) {
            rows += Row.Section(getString(R.string.dtc_none_stored))
        } else {
            if (stored.isNotEmpty()) {
                rows += Row.Section("${getString(R.string.dtc_section_stored)} (${stored.size})")
                stored.forEach { rows += Row.Code(it, getString(R.string.dtc_section_stored), model.dtcTitle(it)) }
            } else {
                rows += Row.Section(getString(R.string.dtc_none_stored))
            }
            if (pending.isNotEmpty()) {
                rows += Row.Section("${getString(R.string.dtc_section_pending)} (${pending.size})")
                pending.forEach { rows += Row.Code(it, getString(R.string.dtc_section_pending), model.dtcTitle(it)) }
            }
            if (permanent.isNotEmpty()) {
                rows += Row.Section("${getString(R.string.dtc_section_permanent)} (${permanent.size})")
                permanent.forEach {
                    rows += Row.Code(it, getString(R.string.dtc_section_permanent), model.dtcTitle(it))
                }
            }
        }
        adapter.submit(rows)
        val hasCodes = stored.isNotEmpty() || pending.isNotEmpty() || permanent.isNotEmpty()
        txtEmpty.visibility = if (hasCodes) View.GONE else View.VISIBLE
        listDtc.visibility = View.VISIBLE
        if (!hasCodes) txtEmpty.setText(R.string.dtc_none_stored)
    }

    private fun runOnUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else Handler(Looper.getMainLooper()).post(block)
    }

    private class DtcAdapter(
        private val onCode: (String, String) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var items: List<Row> = emptyList()

        fun submit(rows: List<Row>) {
            items = rows
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = when (items[position]) {
            is Row.Section -> 0
            is Row.Code -> 1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == 0) {
                SectionVH(inflater.inflate(R.layout.item_list_section, parent, false))
            } else {
                CodeVH(inflater.inflate(R.layout.item_dtc_row, parent, false))
            }
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = items[position]) {
                is Row.Section -> (holder as SectionVH).title.text = row.title
                is Row.Code -> {
                    val h = holder as CodeVH
                    h.code.text = row.code
                    h.kind.text = row.kind
                    h.title.text = row.title
                    h.itemView.setOnClickListener { onCode(row.code, row.kind) }
                }
            }
        }

        class SectionVH(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.txtListSection)
        }

        class CodeVH(v: View) : RecyclerView.ViewHolder(v) {
            val code: TextView = v.findViewById(R.id.txtDtcCode)
            val kind: TextView = v.findViewById(R.id.txtDtcKind)
            val title: TextView = v.findViewById(R.id.txtDtcTitle)
        }
    }
}
