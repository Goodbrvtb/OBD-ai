package com.example.obdaiscanner

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.Button
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.concurrent.thread

/**
 * Рабочий стол PSA после BT-подключения.
 * Полный OEM-каталог (профили ЭБУ) + Mode 01 + DTC + OEM-проба + AI.
 */
class PsaActivity : BaseScreenActivity() {

    private lateinit var txtHeader: TextView
    private lateinit var txtHint: TextView
    private lateinit var txtStatus: TextView
    private lateinit var txtEmpty: TextView
    private lateinit var txtAi: TextView
    private lateinit var scrollAi: ScrollView
    private lateinit var spinProfile: Spinner
    private lateinit var btnAi: Button
    private lateinit var list: RecyclerView
    private lateinit var ai: AiAnalyzer
    private lateinit var dtcModel: LocalDiagnosticModel
    private var oemProfiles: List<PsaOemCatalog.OemProfile> = emptyList()
    private var suppressProfile = false
    private val latest = linkedMapOf<String, Double>()
    private var active: List<PidDef> = emptyList()
    private val adapter = SensorAdapter()
    @Volatile private var pollGeneration = 0
    @Volatile private var oemOk: Boolean? = null
    @Volatile private var aiBusy = false
    @Volatile private var aiRunId = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupScreen(getString(R.string.screen_psa), R.layout.content_psa)
        ai = AiAnalyzer(this)
        dtcModel = LocalDiagnosticModel(this)
        PsaOemCatalog.ensureLoaded(this)
        txtHeader = findViewById(R.id.txtPsaHeader)
        txtHint = findViewById(R.id.txtPsaHint)
        txtStatus = findViewById(R.id.txtPsaStatus)
        txtEmpty = findViewById(R.id.txtPsaEmpty)
        txtAi = findViewById(R.id.txtPsaAi)
        scrollAi = findViewById(R.id.scrollPsaAi)
        spinProfile = findViewById(R.id.spinPsaProfile)
        btnAi = findViewById(R.id.btnPsaAi)
        list = findViewById(R.id.listPsa)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        bindProfileSpinner()

        findViewById<Button>(R.id.btnPsaScan).setOnClickListener { scan() }
        findViewById<Button>(R.id.btnPsaPoll).setOnClickListener { startPoll() }
        findViewById<Button>(R.id.btnPsaStop).setOnClickListener { stopPoll("Опрос PSA остановлен") }
        findViewById<Button>(R.id.btnPsaDtc).setOnClickListener { readDtc() }
        findViewById<Button>(R.id.btnPsaClearDtc).setOnClickListener { confirmClearDtc() }
        findViewById<Button>(R.id.btnPsaOemProbe).setOnClickListener { oemProbe() }
        btnAi.setOnClickListener { runAi() }

        if (ObdSession.lastAiReport.isNotBlank()) {
            showAiText(ObdSession.lastAiReport)
        }

        refreshHeader()
        showEmpty(true)
        if (!ObdSession.elmConnected) {
            txtStatus.setText(R.string.psa_need_connect)
        } else if (!PsaOemCatalog.isPsaSession()) {
            txtStatus.setText(R.string.psa_need_brand)
        }
    }

    private fun bindProfileSpinner() {
        oemProfiles = PsaOemCatalog.profileList(this)
        val labels = oemProfiles.map { it.title }
        spinProfile.adapter = SpinnerAdapters.of(this, labels.ifEmpty { listOf("—") })
        val idx = oemProfiles.indexOfFirst { it.id == PsaOemCatalog.activeProfileId }.coerceAtLeast(0)
        suppressProfile = true
        if (labels.isNotEmpty()) spinProfile.setSelection(idx)
        suppressProfile = false
        spinProfile.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressProfile || pos !in oemProfiles.indices) return
                PsaOemCatalog.setActiveProfile(this@PsaActivity, oemProfiles[pos].id)
                active = emptyList()
                oemOk = null
                txtStatus.text = "Профиль: ${oemProfiles[pos].title}"
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun syncSpinnerToActive() {
        val idx = oemProfiles.indexOfFirst { it.id == PsaOemCatalog.activeProfileId }
        if (idx >= 0 && spinProfile.selectedItemPosition != idx) {
            suppressProfile = true
            spinProfile.setSelection(idx)
            suppressProfile = false
        }
    }

    override fun onStop() {
        stopPoll(null)
        super.onStop()
    }

    private fun refreshHeader() {
        txtHeader.text = getString(
            R.string.psa_header_line,
            ObdSession.ecuLabel,
            ObdSession.brandId,
            ObdSession.profileLabel
        )
    }

    private fun stopPoll(message: String?) {
        pollGeneration++
        ObdSession.releasePoll(PollOwner.Sensors)
        if (message != null) {
            WorkLog.append(message)
            toast("Стоп")
            render("Стоп")
        }
    }

    private fun scan() {
        val obd = requireObdOrToast() ?: return
        if (!PsaOemCatalog.isPsaSession()) {
            toast(getString(R.string.psa_need_brand))
            return
        }
        stopPoll(null)
        txtStatus.setText(R.string.psa_scanning)
        thread {
            try {
                val chosen = PsaOemCatalog.autoSelectProfile(this@PsaActivity, obd)
                val oemDefs = chosen.pids
                val oem = obd.readPidsGrouped(oemDefs, timeoutMs = 2500)
                oemOk = oem.isNotEmpty()
                val mode01 = obd.readPidsGrouped(PsaOemCatalog.MODE01_CORE, timeoutMs = 1500)
                val found = if (oem.isNotEmpty()) oem + mode01 else mode01
                synchronized(latest) {
                    latest.clear()
                    found.forEach {
                        latest[it.def.name] = it.value
                        ObdSession.putSensor(it.def.name, it.value, it.def.unit)
                    }
                }
                active = found.map { it.def }
                ObdSession.lastFoundSensors = found
                WorkLog.append(
                    "PSA скан [${chosen.id}]: OEM=${oem.size}/${oemDefs.size} Mode01=${mode01.size}"
                )
                runOnUi {
                    syncSpinnerToActive()
                    txtStatus.text = if (oem.isNotEmpty()) {
                        "${chosen.title}\n" + getString(R.string.psa_scan_ok_oem, oem.size, mode01.size)
                    } else {
                        getString(R.string.psa_scan_ok_mode01, mode01.size)
                    }
                    render("Скан")
                }
            } catch (e: Exception) {
                DebugLog.e("psaScan", e)
                runOnUi { txtStatus.text = "Ошибка: ${e.message}" }
            }
        }
    }

    private fun startPoll() {
        val obd = requireObdOrToast() ?: return
        if (ObdSession.isPolling(PollOwner.Sensors)) {
            toast("Уже идёт опрос")
            return
        }
        val defs = when {
            active.isNotEmpty() -> active
            oemOk == true -> PsaOemCatalog.allSensors(this)
            else -> PsaOemCatalog.MODE01_CORE
        }.also { active = it }
        if (defs.isEmpty()) {
            toast(getString(R.string.psa_empty))
            return
        }
        ObdSession.claimPoll(PollOwner.Sensors)
        val gen = ++pollGeneration
        WorkLog.append("PSA опрос: ${defs.size} PID")
        thread(name = "psa-poll") {
            try {
                obd.preparePsaOemBus()
            } catch (_: Exception) {
            }
            var lastUi = 0L
            while (ObdSession.isPolling(PollOwner.Sensors) && ObdSession.elmConnected && gen == pollGeneration) {
                try {
                    if (!obd.isConnected) {
                        ObdSession.markLinkLost("Связь потеряна (PSA)")
                        runOnUi { txtStatus.setText(R.string.psa_link_lost) }
                        return@thread
                    }
                    val batch = obd.readPidsGrouped(defs, timeoutMs = 2000)
                    synchronized(latest) {
                        batch.forEach {
                            latest[it.def.name] = it.value
                            ObdSession.putSensor(it.def.name, it.value, it.def.unit)
                        }
                    }
                    val now = SystemClock.uptimeMillis()
                    if (now - lastUi >= 150) {
                        lastUi = now
                        runOnUi { if (gen == pollGeneration) render("LIVE") }
                    }
                    Thread.sleep(80)
                } catch (e: Exception) {
                    DebugLog.e("psaPoll", e)
                    Thread.sleep(250)
                }
            }
            if (gen == pollGeneration) {
                ObdSession.releasePoll(PollOwner.Sensors)
                runOnUi { render("Стоп") }
            }
        }
    }

    private fun readDtc() {
        val obd = requireObdOrToast() ?: return
        txtStatus.setText(R.string.psa_dtc_reading)
        thread {
            try {
                obd.preparePsaOemBus()
                val stored = obd.readDtcs()
                val pending = obd.readPendingDtcs()
                ObdSession.lastDtcs = stored
                ObdSession.lastPendingDtcs = pending
                WorkLog.append("PSA DTC: ${stored.size} stored, ${pending.size} pending")
                runOnUi {
                    DtcWebSearch.bind(
                        txtStatus,
                        buildString {
                            append("Сохранённые:\n")
                            append(formatDtcList(stored))
                            append("\nОжидающие:\n")
                            append(formatDtcList(pending))
                        }
                    ) { dtcModel.dtcTitle(it) }
                }
            } catch (e: Exception) {
                DebugLog.e("psaDtc", e)
                runOnUi { txtStatus.text = "DTC ошибка: ${e.message}" }
            }
        }
    }

    private fun formatDtcList(codes: List<String>): String {
        if (codes.isEmpty()) return "нет"
        return codes.joinToString("\n") { code ->
            "$code — ${dtcModel.dtcTitle(code)}"
        }
    }

    private fun confirmClearDtc() {
        if (requireObdOrToast() == null) return
        if (!PsaOemCatalog.isPsaSession()) {
            toast(getString(R.string.psa_need_brand))
            return
        }
        ObdDialogs.appCompatBuilder(this)
            .setTitle(R.string.psa_clear_title)
            .setMessage(R.string.psa_clear_message)
            .setPositiveButton(R.string.dtc_clear_confirm) { _, _ -> clearDtc() }
            .setNegativeButton(R.string.dtc_clear_cancel, null)
            .create()
            .also { ObdDialogs.ensureReadable(it) }
            .show()
    }

    private fun clearDtc() {
        val obd = requireObdOrToast() ?: return
        stopPoll(null)
        txtStatus.setText(R.string.psa_clear_running)
        thread {
            try {
                val result = obd.clearPsaDtcs()
                if (result.accepted) {
                    ObdSession.lastDtcs = emptyList()
                    ObdSession.lastPendingDtcs = emptyList()
                    ObdSession.milOn = false
                    ObdSession.milCount = 0
                }
                WorkLog.append(
                    "PSA сброс DTC: ${if (result.accepted) "OK" else "нет подтверждения"} " +
                        "04=${result.mode04.take(40)} 14=${result.uds.take(40)}"
                )
                runOnUi {
                    txtStatus.text = buildString {
                        append(getString(if (result.accepted) R.string.psa_clear_ok else R.string.psa_clear_fail))
                        append("\n04 → ").append(result.mode04.take(60).ifBlank { "(пусто)" })
                        append("\n14FFFFFF → ").append(result.uds.take(60).ifBlank { "(пусто)" })
                    }
                }
            } catch (e: Exception) {
                DebugLog.e("psaClearDtc", e)
                runOnUi { txtStatus.text = "Сброс: ${e.message}" }
            }
        }
    }

    private fun oemProbe() {
        val obd = requireObdOrToast() ?: return
        txtStatus.setText(R.string.psa_probe_running)
        thread {
            try {
                obd.preparePsaOemBus()
                val notes = mutableListOf<String>()
                for (cmd in listOf("22F080", "22F0FE", "2180", "21FE", PsaOemCatalog.OEM_FRAME_CMD)) {
                    val raw = obd.sendCommand(cmd, 1500)
                    val up = raw.replace(" ", "").uppercase()
                    val ok = up.isNotBlank() && !up.contains("NODATA") && !up.contains("ERROR") &&
                        !up.contains("7F")
                    notes += if (ok) "OK $cmd → ${up.take(48)}" else "— $cmd → ${up.take(32)}"
                }
                runOnUi { txtStatus.text = notes.joinToString("\n") }
            } catch (e: Exception) {
                DebugLog.e("psaProbe", e)
                runOnUi { txtStatus.text = "Probe: ${e.message}" }
            }
        }
    }

    private fun runAi() {
        if (aiBusy) {
            toast("AI уже выполняется")
            return
        }
        if (!PsaOemCatalog.isPsaSession()) {
            toast(getString(R.string.psa_need_brand))
            return
        }
        stopPoll(null)
        aiBusy = true
        val myRun = ++aiRunId
        btnAi.isEnabled = false
        txtStatus.setText(R.string.psa_ai_running)
        showAiText("Сбор PSA-контекста (OEM + Mode 01 + DTC)…")
        val obd = try {
            ObdSession.requireConnected()
        } catch (_: Exception) {
            null
        }
        thread(name = "psa-ai") {
            try {
                val pack = AiContextPrep.preparePsa(obd, includeWorkLog = false)
                ObdSession.aiPreparedContext = pack
                if (pack.sensors.isEmpty() && pack.dtcs.isEmpty() && !pack.milOn) {
                    runOnUi {
                        if (myRun != aiRunId) return@runOnUi
                        aiBusy = false
                        btnAi.isEnabled = true
                        txtStatus.setText(R.string.psa_ai_need_data)
                        showAiText(getString(R.string.psa_ai_need_data))
                    }
                    return@thread
                }
                synchronized(latest) {
                    pack.sensors.forEach { (k, v) -> latest[k] = v }
                }
                active = if (ObdSession.lastFoundSensors.isNotEmpty()) {
                    ObdSession.lastFoundSensors.map { it.def }
                } else active
                runOnUi {
                    if (myRun == aiRunId) {
                        txtStatus.text = pack.summary().lines().firstOrNull().orEmpty()
                        render("AI")
                        showAiText("Локальные правила…\n\n" + pack.summary())
                    }
                }

                val local = ai.analyzeLocal(pack)
                val cfg = ai.loadRemoteConfig()
                val out = when {
                    cfg.provider.id == "local_only" -> local
                    cfg.provider.id == "ondevice_llm" -> {
                        if (!ai.onDeviceStore().isDownloaded()) {
                            local + "\n\n— Локальная нейросеть не скачана (Настройки → скачать модель)."
                        } else {
                            runOnUi {
                                if (myRun == aiRunId) showAiText("Локальные правила готовы.\nOn-device…")
                            }
                            try {
                                local + "\n\n=== On-device: ${ai.onDeviceEngine().modelLabel()} ===\n" +
                                    ai.analyzeOnDevice(pack)
                            } catch (t: Throwable) {
                                local + "\n\n❌ On-device: ${t.message}"
                            }
                        }
                    }
                    !ai.isRemoteEnabled() ->
                        local + "\n\n— Облако не настроено (API-ключ в Настройках)."
                    !VehicleProfiles.cloudConsent(this@PsaActivity) ->
                        local + "\n\n— Нет согласия на облачный AI (Настройки)."
                    else -> {
                        runOnUi {
                            if (myRun == aiRunId) {
                                showAiText("Локальные правила готовы.\nОблако: ${cfg.provider.title}…")
                            }
                        }
                        try {
                            val remote = ai.analyzeRemote(pack, isCancelled = { myRun != aiRunId })
                            local + "\n\n=== ${cfg.provider.title} / ${remote.modelUsed} ===\n" + remote.text
                        } catch (e: AiAnalyzer.AiCancelledException) {
                            return@thread
                        } catch (e: Exception) {
                            local + "\n\n❌ Облако: ${e.message}"
                        }
                    }
                }
                if (myRun != aiRunId) return@thread
                ObdSession.lastAiReport = out
                WorkLog.append("PSA AI: готово (${pack.sensors.size} датч., ${pack.dtcs.size} DTC)")
                runOnUi {
                    aiBusy = false
                    btnAi.isEnabled = true
                    txtStatus.text = "AI готово · ${pack.sensors.size} датч. · DTC ${pack.dtcs.size}"
                    showAiText(out)
                }
            } catch (t: Throwable) {
                DebugLog.e("psaAi", t as? Exception ?: Exception(t))
                if (myRun != aiRunId) return@thread
                runOnUi {
                    aiBusy = false
                    btnAi.isEnabled = true
                    txtStatus.text = "AI ошибка: ${t.message}"
                    showAiText("Ошибка AI:\n${t.message}")
                }
            }
        }
    }

    private fun showAiText(text: String) {
        scrollAi.visibility = View.VISIBLE
        txtAi.text = text
    }

    private fun render(tag: String) {
        refreshHeader()
        val snap = synchronized(latest) { LinkedHashMap(latest) }
        if (snap.isEmpty()) {
            adapter.submit(emptyList())
            showEmpty(true)
            return
        }
        showEmpty(false)
        val order = if (active.isNotEmpty()) active else snap.keys.map {
            PidDef(command = "", name = it, unit = "", bytes = 1)
        }
        val rows = order.mapNotNull { def ->
            val v = snap[def.name] ?: return@mapNotNull null
            val text = when {
                def.name.contains("REGEN", true) -> if (v > 0) "ДА" else "нет"
                def.unit == "RPM" || def.name.contains("Обороты") -> "%.0f".format(v)
                def.scale != 0.0 && def.scale < 0.01 -> "%.3f".format(v)
                else -> "%.1f".format(v)
            }
            SensorsActivity.SensorRow(def, text, def.unit)
        }
        adapter.submit(rows)
        if (tag.isNotBlank()) {
            // header already set
        }
    }

    private fun showEmpty(empty: Boolean) {
        txtEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        list.visibility = if (empty) View.GONE else View.VISIBLE
    }

    private fun runOnUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else Handler(Looper.getMainLooper()).post(block)
    }

    private class SensorAdapter : RecyclerView.Adapter<SensorAdapter.VH>() {
        private var items: List<SensorsActivity.SensorRow> = emptyList()

        fun submit(rows: List<SensorsActivity.SensorRow>) {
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
            holder.cmd.text = buildString {
                append(row.def.command)
                if (row.def.decode == PidDef.Decode.MODE21) {
                    append(" [").append(row.def.hexStart).append(':').append(row.def.hexEnd).append(']')
                }
            }
            holder.value.text = if (row.unit.isNotBlank()) "${row.valueText} ${row.unit}" else row.valueText
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.txtSensorName)
            val cmd: TextView = v.findViewById(R.id.txtSensorCmd)
            val value: TextView = v.findViewById(R.id.txtSensorValue)
        }
    }
}
