package com.example.obdaiscanner

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.concurrent.thread

/**
 * Универсальный OBD-II режим без привязки к марке/модели:
 * подтверждённое обнаружение датчиков, стабильный опрос только ответивших PID,
 * чтение ошибок с расшифровкой и сброс DTC.
 */
class UniversalActivity : BaseScreenActivity() {

    private lateinit var txtStatus: TextView
    private lateinit var txtHeader: TextView
    private lateinit var txtEmpty: TextView
    private lateinit var txtMil: TextView
    private lateinit var txtDtcEmpty: TextView
    private lateinit var listSensors: RecyclerView
    private lateinit var listDtc: RecyclerView
    private lateinit var layoutSensors: View
    private lateinit var layoutDtc: View

    private lateinit var model: LocalDiagnosticModel
    private var activePids: List<PidDef> = emptyList()
    private val latest = linkedMapOf<String, Double>()
    private val sensorAdapter = SensorAdapter { openChart(it) }
    private val dtcAdapter = DtcAdapter { code, kind -> showDtcDetails(code, kind) }

    @Volatile private var pollGeneration = 0
    @Volatile private var autoStarted = false
    @Volatile private var discovering = false
    @Volatile private var dtcLoaded = false
    @Volatile private var showingDtc = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupScreen(getString(R.string.screen_universal), R.layout.content_universal)
        model = LocalDiagnosticModel(this)

        txtStatus = findViewById(R.id.txtUniversalStatus)
        txtHeader = findViewById(R.id.txtUniversalHeader)
        txtEmpty = findViewById(R.id.txtUniversalEmpty)
        txtMil = findViewById(R.id.txtUniversalMil)
        txtDtcEmpty = findViewById(R.id.txtUniversalDtcEmpty)
        listSensors = findViewById(R.id.listUniversalSensors)
        listDtc = findViewById(R.id.listUniversalDtc)
        layoutSensors = findViewById(R.id.layoutUniversalSensors)
        layoutDtc = findViewById(R.id.layoutUniversalDtc)

        listSensors.layoutManager = LinearLayoutManager(this)
        listSensors.adapter = sensorAdapter
        listDtc.layoutManager = LinearLayoutManager(this)
        listDtc.adapter = dtcAdapter

        findViewById<Button>(R.id.btnUniversalConnect).setOnClickListener {
            startActivity(
                Intent(this, ConnectActivity::class.java)
                    .putExtra(ConnectActivity.EXTRA_UNIVERSAL, true)
            )
        }
        findViewById<Button>(R.id.btnUniversalRescan).setOnClickListener { rescan() }
        findViewById<Button>(R.id.btnUniversalStop).setOnClickListener { stopPoll("Опрос остановлен") }
        findViewById<Button>(R.id.btnUniversalTabSensors).setOnClickListener { switchTab(false) }
        findViewById<Button>(R.id.btnUniversalTabDtc).setOnClickListener { switchTab(true) }
        findViewById<Button>(R.id.btnUniversalReadDtc).setOnClickListener { readDtc() }
        findViewById<Button>(R.id.btnUniversalClearDtc).setOnClickListener { confirmClear() }
        findViewById<Button>(R.id.btnUniversalAi).setOnClickListener {
            startActivity(
                Intent(this, AiActivity::class.java)
                    .putExtra(AiActivity.EXTRA_MODE, AiMode.UNIVERSAL.key)
            )
        }

        hydrateFromSession()
        refreshStatus()
        ensureReady(autoPoll = true)
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        if (ObdSession.elmConnected && activePids.isNotEmpty() &&
            !ObdSession.isPolling(PollOwner.Sensors) &&
            ObdSession.pollOwner == PollOwner.None &&
            !autoStarted
        ) {
            startPoll(manual = false)
        } else if (ObdSession.elmConnected && activePids.isEmpty()) {
            ensureReady(autoPoll = true)
        }
    }

    override fun onStop() {
        stopPoll(null)
        autoStarted = false
        super.onStop()
    }

    private fun switchTab(dtc: Boolean) {
        showingDtc = dtc
        layoutSensors.visibility = if (dtc) View.GONE else View.VISIBLE
        layoutDtc.visibility = if (dtc) View.VISIBLE else View.GONE
        txtHeader.visibility = if (dtc) View.GONE else View.VISIBLE
        if (dtc && !dtcLoaded && ObdSession.elmConnected) readDtc()
    }

    private fun refreshStatus() {
        txtStatus.text = if (ObdSession.elmConnected) {
            "Подключено · ${ObdSession.ecuLabel} · ${ObdSession.connLabel}"
        } else {
            getString(R.string.universal_not_connected)
        }
    }

    private fun hydrateFromSession() {
        synchronized(latest) {
            latest.clear()
            ObdSession.lastFoundSensors.forEach { reading ->
                if (reading.value.isFinite()) latest[reading.def.name] = reading.value
            }
            ObdSession.sensorData.forEach { (name, value) ->
                if (value.isFinite()) latest.putIfAbsent(name, value)
            }
        }
        if (!ObdSession.universalSession) {
            synchronized(latest) { latest.clear() }
            activePids = emptyList()
        } else {
            activePids = when {
                ObdSession.supportedPids.isNotEmpty() -> ObdSession.supportedPids
                ObdSession.lastFoundSensors.isNotEmpty() -> ObdSession.lastFoundSensors.map { it.def }
                else -> emptyList()
            }
        }
        if (activePids.isNotEmpty()) renderSensors("Датчики")
        if (ObdSession.lastDtcs.isNotEmpty() || ObdSession.lastPendingDtcs.isNotEmpty() ||
            ObdSession.milCount > 0
        ) {
            dtcLoaded = true
            renderDtc(
                ObdSession.lastDtcs,
                ObdSession.lastPendingDtcs,
                ObdSession.milOn,
                ObdSession.milCount
            )
        }
    }

    /** Если датчиков ещё нет — универсальный скан, затем опрос и чтение DTC. */
    private fun ensureReady(autoPoll: Boolean) {
        if (!ObdSession.elmConnected) {
            txtEmpty.text = getString(R.string.universal_not_connected)
            txtEmpty.visibility = View.VISIBLE
            listSensors.visibility = View.GONE
            return
        }
        if (activePids.isNotEmpty()) {
            if (autoPoll) startPoll(manual = false)
            if (!dtcLoaded) readDtc()
            return
        }
        if (discovering) {
            txtHeader.text = getString(R.string.universal_discovering)
            return
        }
        val obd = ObdSession.manager ?: return
        discovering = true
        txtHeader.text = getString(R.string.universal_discovering)
        txtEmpty.visibility = View.GONE
        listSensors.visibility = View.VISIBLE
        thread(name = "universal-discover") {
            try {
                val wasUniversal = ObdSession.universalSession
                obd.prepareUniversalMode()
                ObdSession.universalSession = true
                if (!wasUniversal) ObdSession.clearSupportedSensors()
                ObdSession.markConnected(
                    ObdSession.connLabel,
                    VehicleCatalog.moduleById("broadcast").title,
                    moduleIdValue = "broadcast",
                    brandIdValue = "generic"
                )
                val found = obd.discoverUniversalSensors(
                    full = false,
                    onProgress = { probed, total, foundCount ->
                        runOnUi {
                            txtHeader.text = "Поиск датчиков… $probed/$total · найдено $foundCount"
                        }
                    }
                )
                ObdSession.applyFoundSensors(found)
                runOnUi {
                    activePids = found.map { it.def }
                    hydrateValuesOnly()
                    refreshStatus()
                    renderSensors("Датчики")
                }
                val snapshot = try {
                    obd.readDtcSnapshot()
                } catch (e: Exception) {
                    DebugLog.w("universal dtc: ${e.message}")
                    null
                }
                snapshot?.let { applyDtcSnapshot(it) }
                runOnUi {
                    snapshot?.let {
                        dtcLoaded = true
                        renderDtc(it.stored, it.pending, it.milOn, it.milCount, it.permanent)
                    }
                    if (autoPoll) startPoll(manual = false)
                }
            } catch (e: Exception) {
                DebugLog.e("universal discover", e)
                runOnUi {
                    txtHeader.text = "Ошибка поиска: ${e.message}"
                    txtEmpty.text = getString(R.string.universal_no_sensors)
                    txtEmpty.visibility = View.VISIBLE
                    listSensors.visibility = View.GONE
                }
            } finally {
                discovering = false
            }
        }
    }

    /** Полный перескан стандартного каталога Mode 01: добавляет датчики, скрытые bitmask. */
    private fun rescan() {
        val obd = requireObdOrToast() ?: return
        if (discovering) {
            toast("Поиск уже идёт")
            return
        }
        stopPoll(null)
        discovering = true
        txtHeader.text = "Перескан…"
        txtEmpty.visibility = View.GONE
        listSensors.visibility = View.VISIBLE
        thread(name = "universal-rescan") {
            try {
                obd.prepareUniversalMode()
                ObdSession.universalSession = true
                val found = obd.discoverUniversalSensors(
                    full = true,
                    onProgress = { probed, total, foundCount ->
                        runOnUi {
                            txtHeader.text = "Перескан… $probed/$total · найдено $foundCount"
                        }
                    }
                )
                ObdSession.applyFoundSensors(found)
                runOnUi {
                    activePids = found.map { it.def }
                    hydrateValuesOnly()
                    renderSensors("Перескан")
                    if (found.isNotEmpty()) startPoll(manual = false)
                }
            } catch (e: Exception) {
                DebugLog.e("universal rescan", e)
                runOnUi { txtHeader.text = "Ошибка перескана: ${e.message}" }
            } finally {
                discovering = false
            }
        }
    }

    private fun hydrateValuesOnly() {
        synchronized(latest) {
            ObdSession.lastFoundSensors.forEach { reading ->
                if (reading.value.isFinite()) latest[reading.def.name] = reading.value
            }
            ObdSession.sensorData.forEach { (name, value) ->
                if (value.isFinite()) latest.putIfAbsent(name, value)
            }
        }
    }

    private fun openChart(def: PidDef) {
        ObdSession.lastFoundSensors = activePids.map {
            ObdManager.SensorReading(it, synchronized(latest) { latest[it.name] ?: Double.NaN })
        }
        startActivity(Intent(this, ChartActivity::class.java))
    }

    private fun stopPoll(message: String?) {
        pollGeneration++
        ObdSession.releasePoll(PollOwner.Sensors)
        if (message != null) {
            WorkLog.append(message)
            toast("Стоп")
        }
    }

    private fun startPoll(manual: Boolean) {
        val obd = if (manual) requireObdOrToast() ?: return else {
            if (!ObdSession.elmConnected) return
            ObdSession.manager ?: return
        }
        if (ObdSession.pollOwner != PollOwner.None && !ObdSession.isPolling(PollOwner.Sensors)) {
            if (manual) toast("Опрос занят другим экраном")
            return
        }
        if (ObdSession.isPolling(PollOwner.Sensors)) {
            if (manual) toast("Уже идёт опрос")
            return
        }
        val all = activePids.ifEmpty { ObdSession.supportedPids }
        if (all.isEmpty()) {
            if (manual) toast("Нет датчиков — нажмите «Перескан»")
            return
        }
        ObdSession.claimPoll(PollOwner.Sensors)
        autoStarted = true
        val gen = ++pollGeneration
        // Для стабильности на разных ЭБУ нижняя граница таймаута не ниже 800 мс.
        val timeout = maxOf(AppPrefs.pollTimeoutMs(this), 800L)
        val pause = AppPrefs.pollPauseMs(this).coerceAtLeast(15L)
        WorkLog.append("Универсальный опрос: ${all.size} PID, timeout=${timeout}ms, pause=${pause}ms")
        renderSensors("Опрос")

        thread(name = "universal-poll") {
            var lastUi = 0L
            SensorPollLoop.run(
                obd,
                SensorPollLoop.Options(
                    owner = PollOwner.Sensors,
                    timeoutMs = timeout,
                    pauseMs = pause,
                    prepare = { obd.restoreObdBusAfterPsa() },
                    logTag = "Универсальный опрос",
                    isAlive = { gen == pollGeneration },
                    defsForCycle = { all },
                    adaptiveSkipAfter = 3,
                    adaptiveRetryEvery = 10,
                    onBusStall = { obd.recoverPollingBus() }
                )
            ) { event ->
                when (event) {
                    is SensorPollLoop.Event.Batch -> {
                        synchronized(latest) {
                            event.readings.forEach {
                                latest[it.def.name] = it.value
                                ObdSession.putSensor(it.def.name, it.value, it.def.unit)
                            }
                        }
                        val now = SystemClock.uptimeMillis()
                        if (now - lastUi >= 120) {
                            lastUi = now
                            runOnUi { if (gen == pollGeneration) renderSensors("Опрос") }
                        }
                    }
                    is SensorPollLoop.Event.LinkLost -> {
                        ObdSession.markLinkLost(event.reason)
                        runOnUi {
                            if (gen == pollGeneration) {
                                toast("Связь потеряна")
                                renderSensors("Связь потеряна")
                                refreshStatus()
                            }
                        }
                    }
                }
            }
            if (gen == pollGeneration) {
                ObdSession.releasePoll(PollOwner.Sensors)
                runOnUi { renderSensors("Стоп") }
            }
        }
    }

    private fun renderSensors(header: String) {
        val pids = activePids
        val snap = synchronized(latest) { LinkedHashMap(latest) }
        val withValue = pids.count { snap[it.name] != null }
        txtHeader.visibility = if (showingDtc) View.GONE else View.VISIBLE
        txtHeader.text = buildString {
            append(header)
            if (ObdSession.ecuLabel.isNotBlank()) append(" · ").append(ObdSession.ecuLabel)
            if (pids.isNotEmpty()) append(" · ").append(withValue).append('/').append(pids.size)
            if (ObdSession.isPolling(PollOwner.Sensors)) append(" · LIVE")
        }
        if (pids.isEmpty()) {
            sensorAdapter.submit(emptyList())
            if (ObdSession.elmConnected) {
                txtEmpty.text = getString(R.string.universal_no_sensors)
                txtEmpty.visibility = View.VISIBLE
                listSensors.visibility = View.GONE
            } else {
                txtEmpty.text = getString(R.string.universal_not_connected)
                txtEmpty.visibility = View.VISIBLE
                listSensors.visibility = View.GONE
            }
            return
        }
        txtEmpty.visibility = View.GONE
        listSensors.visibility = View.VISIBLE
        val rows = pids.map { def ->
            val v = snap[def.name]
            SensorRow(def, if (v == null) "—" else formatValue(def, v), if (v == null) "" else def.unit)
        }
        sensorAdapter.submit(rows)
    }

    private fun formatValue(def: PidDef, v: Double): String {
        if (!v.isFinite()) return "—"
        val cmd = def.command
        val unit = def.unit
        return when {
            cmd == "010C" || def.name.contains("Обороты", ignoreCase = true) -> "%.0f".format(v)
            cmd == "010D" || def.name.contains("Скорость", ignoreCase = true) -> "%.0f".format(v)
            unit in INT_UNITS -> "%.0f".format(v)
            unit == "%" -> "%.1f".format(v)
            else -> "%.2f".format(v)
        }
    }

    private fun readDtc() {
        val obd = requireObdOrToast() ?: return
        txtDtcEmpty.text = getString(R.string.dtc_reading)
        txtDtcEmpty.visibility = View.VISIBLE
        listDtc.visibility = View.GONE
        thread(name = "universal-dtc") {
            try {
                val snapshot = obd.readDtcSnapshot()
                applyDtcSnapshot(snapshot)
                WorkLog.append(
                    "DTC: MIL=${if (snapshot.milOn) "ON" else "OFF"} count=${snapshot.milCount} " +
                        "stored=${snapshot.stored} pending=${snapshot.pending} permanent=${snapshot.permanent}"
                )
                runOnUi {
                    dtcLoaded = true
                    renderDtc(
                        snapshot.stored,
                        snapshot.pending,
                        snapshot.milOn,
                        snapshot.milCount,
                        snapshot.permanent
                    )
                }
            } catch (e: Exception) {
                DebugLog.e("universal readDtc", e)
                runOnUi {
                    txtDtcEmpty.visibility = View.VISIBLE
                    listDtc.visibility = View.GONE
                    txtDtcEmpty.text = "Ошибка: ${e.message}"
                }
            }
        }
    }

    private fun applyDtcSnapshot(snapshot: ObdManager.DtcSnapshot) {
        ObdSession.milOn = snapshot.milOn
        ObdSession.milCount = snapshot.milCount
        ObdSession.lastDtcs = snapshot.stored
        ObdSession.lastPendingDtcs = snapshot.pending
        ObdSession.lastPermanentDtcs = snapshot.permanent
    }

    private fun confirmClear() {
        if (requireObdOrToast() == null) return
        ObdDialogs.appCompatBuilder(this)
            .setTitle(R.string.dtc_clear_title)
            .setMessage(R.string.dtc_clear_message)
            .setPositiveButton(R.string.dtc_clear_confirm) { _, _ -> clearDtc() }
            .setNegativeButton(R.string.dtc_clear_cancel, null)
            .create()
            .also { ObdDialogs.ensureReadable(it) }
            .show()
    }

    private fun clearDtc() {
        val obd = requireObdOrToast() ?: return
        thread(name = "universal-clear-dtc") {
            try {
                val result = obd.clearDtcsConfirmed()
                if (!result.accepted) {
                    runOnUi {
                        txtDtcEmpty.visibility = View.VISIBLE
                        listDtc.visibility = View.GONE
                        txtDtcEmpty.text =
                            "ЭБУ не подтвердил сброс: ${result.raw.take(40).ifBlank { "нет ответа" }}"
                    }
                    return@thread
                }
                ObdSession.lastDtcs = emptyList()
                ObdSession.lastPendingDtcs = emptyList()
                ObdSession.lastPermanentDtcs = emptyList()
                ObdSession.milOn = false
                ObdSession.milCount = 0
                WorkLog.append("DTC сброшены (универсальный режим)")
                runOnUi {
                    txtMil.setText(R.string.dtc_mil_cleared)
                    dtcAdapter.submit(emptyList())
                    txtDtcEmpty.visibility = View.VISIBLE
                    listDtc.visibility = View.GONE
                    txtDtcEmpty.setText(R.string.dtc_cleared)
                }
            } catch (e: Exception) {
                DebugLog.e("universal clearDtc", e)
                runOnUi {
                    txtDtcEmpty.visibility = View.VISIBLE
                    txtDtcEmpty.text = "Не удалось сбросить: ${e.message}"
                }
            }
        }
    }

    private fun renderDtc(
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
        val rows = mutableListOf<Row>()
        if (stored.isEmpty() && pending.isEmpty() && permanent.isEmpty()) {
            rows += Row.Section(getString(R.string.dtc_none_stored))
        } else {
            if (stored.isNotEmpty()) {
                rows += Row.Section("${getString(R.string.dtc_section_stored)} (${stored.size})")
                stored.forEach {
                    rows += Row.Code(it, getString(R.string.dtc_section_stored), model.dtcTitle(it))
                }
            } else {
                rows += Row.Section(getString(R.string.dtc_none_stored))
            }
            if (pending.isNotEmpty()) {
                rows += Row.Section("${getString(R.string.dtc_section_pending)} (${pending.size})")
                pending.forEach {
                    rows += Row.Code(it, getString(R.string.dtc_section_pending), model.dtcTitle(it))
                }
            }
            if (permanent.isNotEmpty()) {
                rows += Row.Section("${getString(R.string.dtc_section_permanent)} (${permanent.size})")
                permanent.forEach {
                    rows += Row.Code(it, getString(R.string.dtc_section_permanent), model.dtcTitle(it))
                }
            }
        }
        dtcAdapter.submit(rows)
        val hasCodes = stored.isNotEmpty() || pending.isNotEmpty() || permanent.isNotEmpty()
        txtDtcEmpty.visibility = if (hasCodes) View.GONE else View.VISIBLE
        listDtc.visibility = if (hasCodes) View.VISIBLE else View.GONE
        if (!hasCodes) txtDtcEmpty.setText(R.string.dtc_none_stored)
    }

    private fun showDtcDetails(code: String, kind: String) {
        DtcDetailsDialog.show(this, model, code, kind)
    }

    private fun runOnUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else Handler(Looper.getMainLooper()).post(block)
    }

    private data class SensorRow(val def: PidDef, val valueText: String, val unit: String)

    private class SensorAdapter(
        private val onClick: (PidDef) -> Unit
    ) : RecyclerView.Adapter<SensorAdapter.VH>() {
        private var items: List<SensorRow> = emptyList()

        fun submit(rows: List<SensorRow>) {
            items = rows
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_sensor_row, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = items[position]
            holder.name.text = row.def.name
            holder.cmd.text = row.def.command
            holder.value.text = if (row.unit.isNotBlank()) "${row.valueText} ${row.unit}" else row.valueText
            holder.itemView.setOnClickListener {
                if (row.def.command.isNotBlank()) onClick(row.def)
            }
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.txtSensorName)
            val cmd: TextView = v.findViewById(R.id.txtSensorCmd)
            val value: TextView = v.findViewById(R.id.txtSensorValue)
        }
    }

    private sealed class Row {
        data class Section(val title: String) : Row()
        data class Code(val code: String, val kind: String, val title: String) : Row()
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

    private companion object {
        val INT_UNITS = setOf("°C", "км/ч", "Па", "кПа", "Н·м", "мин", "шт.")
    }
}
