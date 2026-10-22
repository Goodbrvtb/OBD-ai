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
    private val latest = linkedMapOf<String, ObdManager.SensorReading>()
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
        } else if (savedInstanceState == null && !ObdSession.isPolling(PollOwner.Sensors) &&
            (!PsaOemCatalog.lastIdentity.isKnown || ObdSession.lastFoundSensors.isEmpty())
        ) {
            // Карта ещё не определена (вошли не из Connect) — определяем сразу.
            txtStatus.setText(R.string.psa_scanning)
            scan()
        }
    }

    private fun bindProfileSpinner() {
        oemProfiles = PsaOemCatalog.profileList(this)
        val labels = oemProfiles.map { PsaOemCatalog.displayTitle(it) }
        spinProfile.adapter = SpinnerAdapters.of(this, labels.ifEmpty { listOf("—") })
        val idx = oemProfiles.indexOfFirst { it.id == PsaOemCatalog.activeProfileId }.coerceAtLeast(0)
        suppressProfile = true
        if (labels.isNotEmpty()) spinProfile.setSelection(idx)
        spinProfile.post { suppressProfile = false }
        spinProfile.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressProfile || pos !in oemProfiles.indices) return
                val prevId = PsaOemCatalog.activeProfileId
                PsaOemCatalog.setActiveProfile(this@PsaActivity, oemProfiles[pos].id)
                // Ручная смена карты: полный каталог (не Mode01-core), значения «—» до скана/опроса
                if (oemProfiles[pos].id != prevId || active.isEmpty()) {
                    active = PsaOemCatalog.allSensors(this@PsaActivity)
                    oemOk = null
                    synchronized(latest) { latest.clear() }
                    txtStatus.text = "Карта: ${PsaOemCatalog.displayTitle(oemProfiles[pos])}"
                    render("Карта")
                }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun syncSpinnerToActive() {
        val idx = oemProfiles.indexOfFirst { it.id == PsaOemCatalog.activeProfileId }
        if (idx >= 0 && spinProfile.selectedItemPosition != idx) {
            suppressProfile = true
            spinProfile.setSelection(idx)
            spinProfile.post { suppressProfile = false }
        }
    }

    override fun onStop() {
        stopPoll(null)
        super.onStop()
    }

    private fun refreshHeader() {
        val identity = ObdSession.psaEcuIdentity.takeIf { it.isNotBlank() && it != "—" }
        txtHeader.text = if (identity != null) {
            getString(
                R.string.psa_identity_line,
                identity,
                PsaOemCatalog.activeProfileId
            )
        } else {
            getString(
                R.string.psa_header_line,
                ObdSession.ecuLabel,
                ObdSession.brandId,
                ObdSession.profileLabel
            )
        }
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
                val selected = PsaOemCatalog.selectProfile(this@PsaActivity, obd)
                val chosen = selected.profile
                val identity = selected.identity
                val oemDefs = chosen.pids
                val oem = obd.readPidsGrouped(oemDefs, timeoutMs = 2500)
                oemOk = oem.isNotEmpty()
                val mode01 = obd.readPidsGrouped(PsaOemCatalog.MODE01_CORE, timeoutMs = 1500)
                val found = if (oem.isNotEmpty()) oem + mode01 else mode01
                val fullList = PsaOemCatalog.allSensors(this@PsaActivity)
                synchronized(latest) {
                    latest.clear()
                    found.forEach {
                        latest[it.def.key()] = it
                        ObdSession.putSensor(it.def.name, it.value, it.def.unit)
                    }
                }
                // Полный каталог профиля: без ответа — «—» в UI
                active = fullList.ifEmpty { found.map { it.def } }
                ObdSession.lastFoundSensors = found
                WorkLog.append(
                    "PSA скан [${chosen.id}] ЭБУ=${identity.label}/${identity.family} " +
                        "via ${identity.sourceCmd}: OEM=${oem.size}/${oemDefs.size} " +
                        "Mode01=${mode01.size} каталог=${active.size}"
                )
                runOnUi {
                    rebindProfileSpinnerLabels()
                    syncSpinnerToActive()
                    val idLine = getString(
                        R.string.psa_scan_identity,
                        identity.label,
                        identity.family,
                        chosen.id
                    )
                    txtStatus.text = if (oem.isNotEmpty()) {
                        "$idLine\n" + getString(R.string.psa_scan_ok_oem, oem.size, mode01.size) +
                            "\n" + getString(R.string.psa_scan_answered, oem.size, oemDefs.size)
                    } else {
                        "$idLine\n" + getString(R.string.psa_scan_ok_mode01, mode01.size)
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
        // Всегда полный каталог активной карты (как после скана), не ужимать до Mode01
        val defs = when {
            active.isNotEmpty() -> active
            else -> PsaOemCatalog.allSensors(this).ifEmpty { PsaOemCatalog.MODE01_CORE }
        }.also { active = it }
        if (defs.isEmpty()) {
            toast(getString(R.string.psa_empty))
            return
        }
        ObdSession.claimPoll(PollOwner.Sensors)
        val gen = ++pollGeneration
        val timeout = AppPrefs.pollTimeoutMs(this).coerceAtLeast(1500L)
        val pause = AppPrefs.pollPauseMs(this)
        WorkLog.append("PSA опрос FAP-style: ${defs.size} PID, pause=${pause}ms")
        runOnUi { render("LIVE") }
        thread(name = "psa-poll") {
            var lastUi = 0L
            SensorPollLoop.run(
                obd,
                SensorPollLoop.Options(
                    owner = PollOwner.Sensors,
                    defs = defs,
                    timeoutMs = timeout,
                    pauseMs = pause,
                    prepare = { obd.preparePsaOemBus(PsaOemCatalog.busHeader) },
                    logTag = "PSA",
                    isAlive = { gen == pollGeneration }
                )
            ) { event ->
                when (event) {
                    is SensorPollLoop.Event.Batch -> {
                        synchronized(latest) {
                            event.readings.forEach {
                                latest[it.def.key()] = it
                                ObdSession.putSensor(it.def.name, it.value, it.def.unit)
                            }
                        }
                        val now = SystemClock.uptimeMillis()
                        if (now - lastUi >= 150) {
                            lastUi = now
                            runOnUi { if (gen == pollGeneration) render("LIVE") }
                        }
                    }
                    is SensorPollLoop.Event.LinkLost -> {
                        ObdSession.markLinkLost(event.reason)
                        runOnUi {
                            if (gen == pollGeneration) {
                                txtStatus.setText(R.string.psa_link_lost)
                                render("Связь")
                            }
                        }
                    }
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
                obd.preparePsaOemBus(PsaOemCatalog.busHeader)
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
        if (ObdSession.isPolling(PollOwner.Sensors)) {
            toast("Сначала остановите опрос")
            return
        }
        txtStatus.setText(R.string.psa_probe_running)
        thread(name = "psa-deep") {
            try {
                val identity = PsaOemCatalog.identifyEcu(obd)
                val notes = mutableListOf<String>()
                notes += "ЭБУ: ${identity.label} · ${identity.family} · " +
                    "via ${identity.sourceCmd.ifBlank { "—" }} · id=${identity.identityHex ?: "—"}"
                // Что ответило на identify-команды — даже если метки нет
                for (cmd in PsaOemCatalog.IDENTIFY_CMDS) {
                    val up = identity.rawByCmd[cmd] ?: "нет кадра"
                    notes += "$cmd → ${up.take(40)}"
                }
                val deep = PsaOemCatalog.deepProbe(obd)
                notes += "Глубокий поиск: ${deep.answered.size} из ${deep.total} команд, шина ${deep.bus}"
                deep.answered.take(12).forEach { (cmd, raw) ->
                    notes += "  OK $cmd → $raw"
                }
                val best = deep.profile
                if (best != null) {
                    PsaOemCatalog.setActiveProfile(this@PsaActivity, best.id)
                    active = PsaOemCatalog.allSensors(this@PsaActivity)
                    synchronized(latest) { latest.clear() }
                    notes += "Карта по ответам: ${PsaOemCatalog.displayTitle(best)}"
                } else if (deep.answered.isEmpty()) {
                    notes += "Ни одна OEM-команда не ответила — ЭБУ не поддерживает Mode 21/22 " +
                        "или адаптер не пропускает нестандартные сервисы"
                }
                WorkLog.append(notes.joinToString("\n"))
                runOnUi {
                    rebindProfileSpinnerLabels()
                    syncSpinnerToActive()
                    txtStatus.text = notes.joinToString("\n")
                    render("Глубокий поиск")
                }
            } catch (e: Exception) {
                DebugLog.e("psaDeepProbe", e)
                runOnUi { txtStatus.text = "Глубокий поиск: ${e.message}" }
            }
        }
    }

    private fun rebindProfileSpinnerLabels() {
        oemProfiles = PsaOemCatalog.profileList(this)
        val labels = oemProfiles.map { PsaOemCatalog.displayTitle(it) }
        val wantIdx = oemProfiles.indexOfFirst { it.id == PsaOemCatalog.activeProfileId }
            .takeIf { it >= 0 }
            ?: spinProfile.selectedItemPosition.coerceAtLeast(0)
        suppressProfile = true
        spinProfile.adapter = SpinnerAdapters.of(this, labels.ifEmpty { listOf("—") })
        if (labels.isNotEmpty()) {
            spinProfile.setSelection(wantIdx.coerceAtMost(labels.lastIndex))
        }
        // onItemSelected приходит асинхронно после setAdapter — не сбрасывать active после скана
        spinProfile.post { suppressProfile = false }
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
                    pack.sensors.forEach { (name, v) ->
                        val def = active.firstOrNull { it.name == name }
                            ?: PidDef(command = "", name = name, unit = "", bytes = 1)
                        latest[def.key()] = ObdManager.SensorReading(def, v)
                    }
                }
                if (active.isEmpty()) {
                    active = PsaOemCatalog.allSensors(this@PsaActivity)
                        .ifEmpty { ObdSession.lastFoundSensors.map { it.def } }
                }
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
        val order = when {
            active.isNotEmpty() -> active
            snap.isNotEmpty() -> snap.values.map { it.def }
            else -> emptyList()
        }
        if (order.isEmpty()) {
            adapter.submit(emptyList())
            showEmpty(true)
            return
        }
        showEmpty(false)
        val rows = order.map { def ->
            val v = snap[def.key()]?.value
            if (v == null) {
                SensorsActivity.SensorRow(def, "—", "")
            } else {
                val text = when {
                    def.name.contains("REGEN", true) -> if (v > 0) "ДА" else "нет"
                    def.unit == "RPM" || def.name.contains("Обороты") -> "%.0f".format(v)
                    def.scale != 0.0 && def.scale < 0.01 -> "%.3f".format(v)
                    else -> "%.1f".format(v)
                }
                SensorsActivity.SensorRow(def, text, def.unit)
            }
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
