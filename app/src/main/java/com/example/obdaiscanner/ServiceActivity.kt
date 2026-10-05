package com.example.obdaiscanner

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.concurrent.thread

/** Сервисные процедуры — список зависит от текущего блока ЭБУ и марки. */
class ServiceActivity : BaseScreenActivity() {

    private lateinit var txtEcu: TextView
    private lateinit var txtHint: TextView
    private lateinit var list: RecyclerView
    private lateinit var txtEmpty: TextView
    private lateinit var txtResult: TextView
    private lateinit var dtcModel: LocalDiagnosticModel
    private val adapter = ServiceAdapter { onProc(it) }

    private sealed class Row {
        data class Section(val title: String) : Row()
        data class Item(val proc: ServiceProcedure) : Row()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupScreen(getString(R.string.screen_service), R.layout.content_service)
        txtEcu = findViewById(R.id.txtServiceEcu)
        txtHint = findViewById(R.id.txtServiceHint)
        list = findViewById(R.id.listService)
        txtEmpty = findViewById(R.id.txtServiceEmpty)
        txtResult = findViewById(R.id.txtServiceResult)
        dtcModel = LocalDiagnosticModel(this)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        refreshList()
    }

    override fun onResume() {
        super.onResume()
        refreshList()
    }

    private fun refreshList() {
        val connected = ObdSession.elmConnected
        val moduleId = ObdSession.moduleId
        val brandId = ObdSession.brandId
        txtEcu.text = getString(
            R.string.service_ecu_line,
            if (connected) ObdSession.ecuLabel else "—",
            moduleId,
            brandId
        )
        if (!connected) {
            adapter.submit(emptyList())
            list.visibility = View.GONE
            txtEmpty.visibility = View.VISIBLE
            txtEmpty.setText(R.string.service_need_connect)
            txtHint.setText(R.string.service_hint)
            return
        }
        val procs = ServiceProcedures.forModule(moduleId, brandId)
        if (procs.isEmpty()) {
            adapter.submit(emptyList())
            list.visibility = View.GONE
            txtEmpty.visibility = View.VISIBLE
            txtEmpty.text = getString(R.string.service_empty_for_module, ObdSession.ecuLabel)
            txtHint.setText(R.string.service_hint_switch)
            return
        }
        val rows = mutableListOf<Row>()
        ServiceProcedures.categories(procs).forEach { cat ->
            rows += Row.Section(cat)
            procs.filter { it.category == cat }.forEach { rows += Row.Item(it) }
        }
        adapter.submit(rows)
        list.visibility = View.VISIBLE
        txtEmpty.visibility = View.GONE
        txtHint.setText(R.string.service_hint)
    }

    private fun onProc(proc: ServiceProcedure) {
        if (requireObdOrToast() == null) return
        if (proc.needsConfirm) {
            ObdDialogs.appCompatBuilder(this)
                .setTitle(proc.title)
                .setMessage(
                    buildString {
                        append(proc.confirmText.ifBlank { proc.description })
                        if (proc.warning.isNotBlank()) {
                            append("\n\n")
                            append(proc.warning)
                        }
                    }
                )
                .setPositiveButton(R.string.service_run) { _, _ -> execute(proc) }
                .setNegativeButton(R.string.dtc_clear_cancel, null)
                .create()
                .also { ObdDialogs.ensureReadable(it) }
                .show()
        } else {
            execute(proc)
        }
    }

    private fun execute(proc: ServiceProcedure) {
        val obd = requireObdOrToast() ?: return
        txtResult.setText(R.string.service_running)
        ObdSession.stopAllPolling()
        thread {
            try {
                val result = obd.runService(proc)
                WorkLog.append("Сервис [${proc.id}] ${if (result.ok) "OK" else "FAIL"}: ${result.report.take(200)}")
                runOnUi {
                    DtcWebSearch.bind(
                        txtResult,
                        buildString {
                            append(if (result.ok) "✅ " else "⚠ ")
                            appendLine(result.title)
                            appendLine()
                            append(result.report)
                        }
                    ) { dtcModel.dtcTitle(it) }
                }
            } catch (e: Exception) {
                DebugLog.e("service", e)
                runOnUi { txtResult.text = "Ошибка: ${e.message}" }
            }
        }
    }

    private fun runOnUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else Handler(Looper.getMainLooper()).post(block)
    }

    private class ServiceAdapter(
        private val onItem: (ServiceProcedure) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var items: List<Row> = emptyList()

        fun submit(rows: List<Row>) {
            items = rows
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = when (items[position]) {
            is Row.Section -> 0
            is Row.Item -> 1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == 0) {
                SectionVH(inflater.inflate(R.layout.item_list_section, parent, false))
            } else {
                ItemVH(inflater.inflate(R.layout.item_service_row, parent, false))
            }
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = items[position]) {
                is Row.Section -> (holder as SectionVH).title.text = row.title
                is Row.Item -> {
                    val h = holder as ItemVH
                    h.title.text = row.proc.title
                    h.desc.text = row.proc.description
                    h.itemView.setOnClickListener { onItem(row.proc) }
                }
            }
        }

        class SectionVH(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.txtListSection)
        }

        class ItemVH(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.txtServiceTitle)
            val desc: TextView = v.findViewById(R.id.txtServiceDesc)
        }
    }
}
