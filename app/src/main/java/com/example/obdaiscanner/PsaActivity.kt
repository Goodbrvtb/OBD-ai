package com.example.obdaiscanner

import android.content.Intent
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
 * Рабочий стол PSA режима после [PsaConnectActivity].
 * OEM-каталог + опрос unique-команд + keepalive; Mode 01 — явный fallback.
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
    private lateinit var dtcModel: LocalDiagnosticModel
    private var oemProfiles: List<PsaOemCatalog.OemProfile> = emptyList()
    private var suppressProfile = false
    private val latest = linkedMapOf<String, ObdManager.SensorReading>()
    private var active: List<PidDef> = emptyList()
    private val adapter = SensorAdapter()
    @Volatile private var pollGeneration = 0
    @Volatile private var oemOk: Boolean? = null
    /** Идёт опрос, запущенный этим окном (опрос мог остаться от «Датчиков»). */
    @Volatile private var pollActive = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupScreen(getString(R.string.screen_psa), R.layout.content_psa)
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
        findViewById<Button>(R.id.btnPsaMode01).setOnClickListener { showMode01Fallback() }
        btnAi.setOnClickListener { openAiScreen() }

        if (ObdSession.aiReport(AiMode.PSA).isNotBlank()) {
            showAiText(ObdSession.aiReport(AiMode.PSA))
        }

        refreshHeader()
        showEmpty(true)
        if (!ObdSession.elmConnected) {
            txtStatus.setText(R.string.psa_need_connect)
        } else if (!PsaOemCatalog.isPsaSession()) {
            txtStatus.setText(R.string.psa_need_brand)
        } else if (savedInstanceState == null) {
            hydrateFromSession()
            if (PsaOemCatalog.bootstrapReady) {
                if (PsaOemCatalog.isChannelVerified) {
                    // Карта уже выбрана на PsaConnect — не гоняем повторный identify.
                    active = PsaOemCatalog.oemSensorsOnly(this)
                    txtStatus.text = buildString {
                        append(
                            getString(
                                R.string.psa_scan_identity,
                                ObdSession.psaEcuIdentity,
                                PsaOemCatalog.lastIdentity.family,
                                PsaOemCatalog.activeProfileId
                            )
                        )
                        append('\n')
                        append("канал подтверждён ЭБУ: ${PsaOemCatalog.activeChannel.label}")
                    }
                    render("Bootstrap")
                } else {
                    // Без ответа ЭБУ — не вешаем OEM-карту и не стартуем LIVE.
                    active = emptyList()
                    txtStatus.setText(R.string.psa_ecu_silent)
                    showEmpty(true)
                    render("Silent")
                }
            } else {
                txtStatus.setText(R.string.psa_scanning)
                scan()
            }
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
                    active = PsaOemCatalog.oemSensorsOnly(this@PsaActivity)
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
        pollActive = false
        ObdSession.releasePoll(PollOwner.Sensors)
        if (message != null) {
            WorkLog.append(message)
            toast("Стоп")
            render("Стоп")
        }
    }

    /**
     * Показать значения из кэша сессии, пока идёт скан: после Connect («Датчики» по bitmask)
     * и после прошлого скана часть значений уже есть — иначе окно PSA пустое до конца скана.
     */
    private fun hydrateFromSession() {
        val cached = ObdSession.lastFoundSensors.filter { it.value.isFinite() }
        if (active.isEmpty()) {
            active = cached.map { it.def }.ifEmpty {
                PsaOemCatalog.oemSensorsOnly(this).ifEmpty { PsaOemCatalog.allSensors(this) }
            }
        }
        synchronized(latest) {
            latest.clear()
            cached.forEach { latest[it.def.key()] = it }
            active.forEach { def ->
                if (latest.containsKey(def.key())) return@forEach
                val v = ObdSession.sensorData[def.name]
                if (v != null && v.isFinite()) latest[def.key()] = ObdManager.SensorReading(def, v)
            }
        }
        render("Кэш")
    }

    private fun scan() {
        val obd = requireObdOrToast() ?: return
        if (!PsaOemCatalog.isPsaSession()) {
            toast(getString(R.string.psa_need_brand))
            return
        }
        if (!PsaOemCatalog.tryBeginBusWork("psaScan")) {
            toast(getString(R.string.psa_connect_bus_busy))
            return
        }
        stopPoll(null)
        txtStatus.setText(R.string.psa_scanning)
        thread {
            val startedAt = System.currentTimeMillis()
            try {
                DebugLog.sep("PSA скан")
                val selected = if (PsaOemCatalog.bootstrapReady && PsaOemCatalog.isChannelVerified) {
                    // Карта уже с bootstrap — только чтение OEM, без повторного identify.
                    PsaOemCatalog.SelectResult(
                        PsaOemCatalog.activeProfile(this@PsaActivity),
                        PsaOemCatalog.lastIdentity,
                        0
                    )
                } else {
                    PsaOemCatalog.selectProfile(this@PsaActivity, obd)
                }
                val chosen = selected.profile
                val identity = selected.identity
                val oemDefs = chosen.pids
                PsaOemCatalog.prepareActiveBus(obd)
                if (!PsaOemCatalog.activeChannel.isObd) {
                    obd.enterPsaDiagnosticSession(PsaOemCatalog.activeChannel)
                }
                val tOem = System.currentTimeMillis()
                val oem = obd.readPidsGrouped(oemDefs, timeoutMs = 2500)
                val oemMs = System.currentTimeMillis() - tOem
                oemOk = oem.isNotEmpty()
                // Основной список — OEM-карта; Mode 01 не подмешиваем в скан.
                synchronized(latest) {
                    latest.clear()
                    oem.forEach {
                        latest[it.def.key()] = it
                        ObdSession.putSensor(it.def.name, it.value, it.def.unit)
                    }
                }
                val verified = PsaOemCatalog.isChannelVerified
                active = if (oem.isNotEmpty()) {
                    oemDefs.ifEmpty { oem.map { it.def } }
                } else if (verified) {
                    oemDefs
                } else {
                    emptyList()
                }
                ObdSession.lastFoundSensors = oem
                val busLine = if (verified) {
                    "Канал подтверждён ЭБУ: ${PsaOemCatalog.activeChannel.label}"
                } else {
                    getString(R.string.psa_ecu_silent)
                } + " (протокол ${obd.lockedProtocol ?: "?"})"
                val totalMs = System.currentTimeMillis() - startedAt
                WorkLog.append(
                    "PSA скан [${chosen.id}] ЭБУ=${identity.label}/${identity.family} " +
                        "via ${identity.sourceCmd}: OEM=${oem.size}/${oemDefs.size} " +
                        "каталог=${active.size}, $busLine, oem=${oemMs}ms всего=${totalMs}ms"
                )
                if (oem.isEmpty()) {
                    DebugLog.w(
                        "PSA скан: OEM не ответил ни на одну из ${oemDefs.size} PID " +
                            "(команды ${chosen.commands().joinToString(",").take(300)})"
                    )
                    obd.adapterStateLine()
                }
                runOnUi {
                    rebindProfileSpinnerLabels()
                    syncSpinnerToActive()
                    val idLine = getString(
                        R.string.psa_scan_identity,
                        identity.label,
                        identity.family,
                        chosen.id
                    )
                    txtStatus.text = buildString {
                        append(idLine).append('\n').append(busLine).append('\n')
                        if (oem.isNotEmpty()) {
                            append(getString(R.string.psa_scan_answered, oem.size, oemDefs.size))
                        } else {
                            append(getString(R.string.psa_ecu_silent))
                            append('\n').append(getString(R.string.psa_show_mode01))
                        }
                    }
                    render("Скан")
                }
            } catch (e: Exception) {
                DebugLog.e("psaScan", e)
                runOnUi { txtStatus.text = "Ошибка: ${e.message}" }
            } finally {
                PsaOemCatalog.endBusWork()
            }
        }
    }

    /** Явный fallback: стандартные Mode 01 на 7DF, без смешивания с OEM-poll. */
    private fun showMode01Fallback() {
        val obd = requireObdOrToast() ?: return
        stopPoll(null)
        txtStatus.setText(R.string.psa_scanning)
        thread {
            try {
                obd.restoreObdBusAfterPsa()
                val mode01 = obd.readPidsGrouped(PsaOemCatalog.MODE01_CORE, timeoutMs = 1500)
                synchronized(latest) {
                    latest.clear()
                    mode01.forEach {
                        latest[it.def.key()] = it
                        ObdSession.putSensor(it.def.name, it.value, it.def.unit)
                    }
                }
                active = PsaOemCatalog.MODE01_CORE
                ObdSession.lastFoundSensors = mode01
                WorkLog.append("PSA Mode01 fallback: ${mode01.size}/${PsaOemCatalog.MODE01_CORE.size}")
                runOnUi {
                    txtStatus.text = getString(R.string.psa_mode01_fallback) +
                        " · ${mode01.size}/${PsaOemCatalog.MODE01_CORE.size}"
                    render("Mode01")
                }
            } catch (e: Exception) {
                DebugLog.e("psaMode01", e)
                runOnUi { txtStatus.text = "Mode 01: ${e.message}" }
            }
        }
    }

    private fun startPoll() {
        val obd = requireObdOrToast() ?: return
        if (pollActive) {
            toast("Уже идёт опрос")
            return
        }
        // Шина одна: опрос мог остаться от «Датчиков» (тот же PollOwner.Sensors) —
        // забираем его у прошлого экрана, иначе кнопка LIVE отказывала «Уже идёт опрос».
        stopPoll(null)
        // Опрос OEM-карты; Mode01 только если пользователь явно переключил список.
        val defs = when {
            active.isNotEmpty() -> active
            PsaOemCatalog.isChannelVerified -> PsaOemCatalog.oemSensorsOnly(this)
            else -> emptyList()
        }.also { active = it }
        if (defs.isEmpty()) {
            if (!PsaOemCatalog.isChannelVerified) {
                toast(getString(R.string.psa_oem_poll_blocked))
            } else {
                toast(getString(R.string.psa_empty))
            }
            return
        }
        val mode01Only = defs.all { it.command.startsWith("01") }
        if (!mode01Only && !PsaOemCatalog.isChannelVerified) {
            toast(getString(R.string.psa_oem_poll_blocked))
            return
        }
        ObdSession.claimPoll(PollOwner.Sensors)
        pollActive = true
        val gen = ++pollGeneration
        val timeout = AppPrefs.pollTimeoutMs(this).coerceAtLeast(1500L)
        val pause = AppPrefs.pollPauseMs(this)
        WorkLog.append(
            "PSA опрос: ${defs.size} PID, pause=${pause}ms" +
                if (mode01Only) " (Mode01)" else ""
        )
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
                    prepare = {
                        if (mode01Only) {
                            obd.restoreObdBusAfterPsa()
                            "Mode01"
                        } else {
                            PsaOemCatalog.prepareActiveBus(obd)
                        }
                    },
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
                pollActive = false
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
                PsaOemCatalog.prepareActiveBus(obd)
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
                DebugLog.sep("PSA глубокий поиск")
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
                notes += "Каналы: ${deep.channelsTried.joinToString(", ").ifBlank { "—" }}"
                deep.answered.take(12).forEach { (cmd, raw) ->
                    notes += "  OK $cmd → $raw"
                }
                val best = deep.profile
                if (best != null) {
                    PsaOemCatalog.setActiveProfile(this@PsaActivity, best.id)
                    active = PsaOemCatalog.oemSensorsOnly(this@PsaActivity)
                    synchronized(latest) { latest.clear() }
                    notes += "Карта по ответам: ${PsaOemCatalog.displayTitle(best)}"
                } else if (deep.answered.isEmpty()) {
                    notes += "Ни одна OEM-команда не ответила — ЭБУ не поддерживает Mode 21/22 " +
                        "или адаптер не пропускает нестандартные сервисы"
                    notes += obd.adapterStateLine()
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

    /** AI-диагностика PSA открывается отдельным экраном (общий экран AI в PSA-режиме). */
    override fun onResume() {
        super.onResume()
        // Отчёт готовится на отдельном экране AI — подхватываем его при возврате.
        val report = ObdSession.aiReport(AiMode.PSA)
        if (report.isNotBlank() && txtAi.text != report) showAiText(report)
    }

    private fun openAiScreen() {
        if (ObdSession.activeAiMode() != AiMode.PSA) {
            toast(getString(R.string.psa_need_brand))
            return
        }
        stopPoll(null)
        startActivity(
            Intent(this, AiActivity::class.java)
                .putExtra(AiActivity.EXTRA_MODE, AiActivity.MODE_PSA)
        )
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
