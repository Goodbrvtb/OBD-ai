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

class SensorsActivity : BaseScreenActivity() {

    private lateinit var listSensors: RecyclerView
    private lateinit var txtEmpty: TextView
    private lateinit var txtHeader: TextView
    private lateinit var txtPollHint: TextView
    private var activePids: List<PidDef> = emptyList()
    private val latest = linkedMapOf<String, Double>()
    private val adapter = SensorAdapter { openChart(it) }
    @Volatile private var pollGeneration = 0
    @Volatile private var autoStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupScreen(getString(R.string.screen_sensors), R.layout.content_sensors)
        listSensors = findViewById(R.id.listSensors)
        txtEmpty = findViewById(R.id.txtSensorsEmpty)
        txtHeader = findViewById(R.id.txtSensorsHeader)
        txtPollHint = findViewById(R.id.txtPollHint)
        listSensors.layoutManager = LinearLayoutManager(this)
        listSensors.adapter = adapter
        applyFont()

        findViewById<Button>(R.id.btnScanAll).setOnClickListener { scanAll() }
        findViewById<Button>(R.id.btnPoll).setOnClickListener { startPoll(manual = true) }
        findViewById<Button>(R.id.btnStopPoll).setOnClickListener { stopPoll("Опрос остановлен") }
        findViewById<Button>(R.id.btnAi).setOnClickListener {
            val mode = ObdSession.activeAiMode()
            startActivity(
                Intent(this, AiActivity::class.java)
                    .putExtra(AiActivity.EXTRA_MODE, mode.key)
            )
        }
        findViewById<Button>(R.id.btnFontMinus).setOnClickListener {
            AppPrefs.bumpFont(this, -AppPrefs.FONT_STEP)
            applyFont()
        }
        findViewById<Button>(R.id.btnFontPlus).setOnClickListener {
            AppPrefs.bumpFont(this, AppPrefs.FONT_STEP)
            applyFont()
        }

        hydrateFromSession()
        refreshHint()
        ensureSensorsReady(autoPoll = true)
    }

    override fun onResume() {
        super.onResume()
        applyFont()
        refreshHint()
        if (ObdSession.elmConnected && activePids.isNotEmpty() &&
            !ObdSession.isPolling(PollOwner.Sensors) &&
            ObdSession.pollOwner == PollOwner.None &&
            !autoStarted
        ) {
            startPoll(manual = false)
        }
    }

    override fun onStop() {
        stopPoll(null)
        autoStarted = false
        super.onStop()
    }

    private fun hydrateFromSession() {
        latest.clear()
        ObdSession.lastFoundSensors.forEach { reading ->
            if (reading.value.isFinite()) latest[reading.def.name] = reading.value
        }
        ObdSession.sensorData.forEach { (name, value) ->
            if (value.isFinite()) latest.putIfAbsent(name, value)
        }
        when {
            ObdSession.supportedPids.isNotEmpty() -> {
                activePids = ObdSession.supportedPids
                renderLatest("Датчики")
            }
            ObdSession.lastFoundSensors.isNotEmpty() -> {
                activePids = ObdSession.lastFoundSensors.map { it.def }
                renderLatest("Последний скан")
            }
            ObdSession.sensorData.isNotEmpty() -> {
                renderLatest("Кэш")
            }
            ObdSession.elmConnected -> {
                txtHeader.text = getString(R.string.sensors_discovering)
                showEmpty(false)
                adapter.submit(emptyList())
            }
            else -> showEmpty(true)
        }
    }

    /** Если список пуст, но ELM подключён — discover в фоне. */
    private fun ensureSensorsReady(autoPoll: Boolean) {
        if (!ObdSession.elmConnected) {
            if (activePids.isEmpty() && latest.isEmpty()) showEmpty(true)
            return
        }
        if (activePids.isNotEmpty()) {
            if (autoPoll) startPoll(manual = false)
            return
        }
        val obd = ObdSession.manager ?: return
        if (ObdSession.sensorsDiscovering) {
            txtHeader.text = getString(R.string.sensors_discovering)
            return
        }
        txtHeader.text = getString(R.string.sensors_discovering)
        showEmpty(false)
        ObdSession.sensorsDiscovering = true
        thread {
            try {
                val pids = obd.discoverSupportedPids()
                ObdSession.applySupportedPids(pids)
                WorkLog.append("Датчики (bitmask): ${pids.size}")
                runOnUi {
                    activePids = pids
                    hydrateValuesOnly()
                    renderLatest("Датчики")
                    if (autoPoll) startPoll(manual = false)
                }
            } catch (e: Exception) {
                DebugLog.e("ensureSensorsReady", e)
                runOnUi {
                    txtHeader.text = "Ошибка: ${e.message}"
                    if (activePids.isEmpty()) showEmpty(true)
                }
            } finally {
                ObdSession.sensorsDiscovering = false
            }
        }
    }

    private fun hydrateValuesOnly() {
        ObdSession.lastFoundSensors.forEach { reading ->
            if (reading.value.isFinite()) latest[reading.def.name] = reading.value
        }
        ObdSession.sensorData.forEach { (name, value) ->
            if (value.isFinite()) latest.putIfAbsent(name, value)
        }
    }

    private fun applyFont() {
        val sp = AppPrefs.fontSp(this)
        adapter.fontSp = sp
        adapter.notifyDataSetChanged()
        refreshHint()
    }

    private fun refreshHint() {
        val speed = when (AppPrefs.pollSpeed(this)) {
            AppPrefs.SPEED_TURBO -> "турбо"
            AppPrefs.SPEED_FAST -> "быстрый"
            else -> "обычный"
        }
        val sp = AppPrefs.fontSp(this).toInt()
        txtPollHint.text = "Шрифт ${sp}sp · опрос: $speed · тап → график"
    }

    private fun stopPoll(message: String?) {
        pollGeneration++
        ObdSession.releasePoll(PollOwner.Sensors)
        if (message != null) {
            WorkLog.append(message)
            toast("Стоп")
        }
    }

    private fun openChart(def: PidDef) {
        ObdSession.lastFoundSensors = activePids.map {
            ObdManager.SensorReading(it, latest[it.name] ?: Double.NaN)
        }
        startActivity(Intent(this, ChartActivity::class.java))
    }

    private fun scanAll() {
        val obd = requireObdOrToast() ?: return
        stopPoll(null)
        txtHeader.text = "Перескан…"
        showEmpty(false)
        thread {
            try {
                val found = obd.scanFoundSensors()
                // Перескан расширяет список: ЭБУ может отвечать на PID, которого нет в bitmask
                val catalog = (ObdSession.supportedPids + found.map { it.def })
                    .distinctBy { it.key() }
                ObdSession.applySupportedPids(catalog)
                synchronized(latest) {
                    found.forEach {
                        latest[it.def.name] = it.value
                        ObdSession.putSensor(it.def.name, it.value, it.def.unit)
                    }
                }
                // Сохраняем полный каталог + свежие значения
                val snapshot = synchronized(latest) { LinkedHashMap(latest) }
                ObdSession.lastFoundSensors = catalog.map { def ->
                    ObdManager.SensorReading(def, snapshot[def.name] ?: Double.NaN)
                }
                activePids = catalog
                WorkLog.append("Перескан датчиков: ответили ${found.size} из ${catalog.size}")
                runOnUi {
                    renderLatest("Перескан")
                    startPoll(manual = false)
                }
            } catch (e: Exception) {
                DebugLog.e("scanAll", e)
                runOnUi {
                    txtHeader.text = "Ошибка: ${e.message}"
                    if (activePids.isEmpty()) showEmpty(true)
                }
            }
        }
    }

    private fun showEmpty(empty: Boolean) {
        txtEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        listSensors.visibility = if (empty) View.GONE else View.VISIBLE
    }

    private fun renderLatest(header: String) {
        val pids = activePids
        val snap = synchronized(latest) { LinkedHashMap(latest) }
        val withValue = pids.count { snap[it.name] != null }
        txtHeader.text = buildString {
            append(header).append(" · ").append(ObdSession.ecuLabel)
            if (pids.isNotEmpty()) append(" · ").append(withValue).append('/').append(pids.size)
            if (ObdSession.isPolling(PollOwner.Sensors)) append(" · LIVE")
            val candidates = pids.count { it.candidate }
            if (candidates > 0) append(" · ⚠ OEM: $candidates не проверено")
        }
        val order = when {
            pids.isNotEmpty() -> pids
            snap.isNotEmpty() -> snap.keys.map { name ->
                ObdSession.lastFoundSensors.firstOrNull { it.def.name == name }?.def
                    ?: PidDef(command = "", name = name, unit = "", bytes = 1, decode = PidDef.Decode.RAW)
            }
            else -> emptyList()
        }
        if (order.isEmpty()) {
            adapter.submit(emptyList())
            showEmpty(!ObdSession.elmConnected)
            return
        }
        showEmpty(false)
        val rows = order.map { def ->
            val v = snap[def.name]
            val text = if (v == null) "—" else formatValue(def.name, v)
            SensorRow(def, text, if (v == null) "" else def.unit)
        } + snap.keys.filter { name -> order.none { it.name == name } }.map { name ->
            SensorRow(
                PidDef(command = "", name = name, unit = "", bytes = 1, decode = PidDef.Decode.RAW),
                formatValue(name, snap[name] ?: 0.0),
                ""
            )
        }
        adapter.submit(rows)
    }

    private fun formatValue(name: String, v: Double): String {
        if (!v.isFinite()) return "—"
        val def = activePids.firstOrNull { it.name == name }
        val cmd = def?.command.orEmpty()
        val unit = def?.unit.orEmpty()
        return when {
            cmd == "010C" || name.contains("Обороты", ignoreCase = true) -> "%.0f".format(v)
            cmd == "010D" || name.contains("Скорость", ignoreCase = true) -> "%.0f".format(v)
            unit in INT_UNITS -> "%.0f".format(v)
            unit == "%" -> "%.1f".format(v)
            else -> "%.2f".format(v)
        }
    }

    private companion object {
        /** Единицы, которые в UI читаются только целыми. */
        val INT_UNITS = setOf("°C", "км/ч", "Па", "кПа", "Н·м", "мин", "шт.")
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
        val all = when {
            activePids.isNotEmpty() -> activePids
            ObdSession.supportedPids.isNotEmpty() -> {
                activePids = ObdSession.supportedPids
                activePids
            }
            ObdSession.lastFoundSensors.isNotEmpty() -> {
                activePids = ObdSession.lastFoundSensors.map { it.def }
                activePids
            }
            else -> {
                if (manual) toast("Нет списка датчиков — подождите обнаружение")
                ensureSensorsReady(autoPoll = true)
                return
            }
        }
        if (all.isEmpty()) {
            if (manual) toast("Нет датчиков")
            return
        }

        val cmdFilter = AppPrefs.pollCommands(this)
        val fast = if (cmdFilter == null) all else all.filter { it.command in cmdFilter }.ifEmpty { all }
        val slow = if (cmdFilter == null) emptyList() else all.filter { it !in fast }

        ObdSession.claimPoll(PollOwner.Sensors)
        autoStarted = true
        val gen = ++pollGeneration
        val timeout = AppPrefs.pollTimeoutMs(this)
        val pause = AppPrefs.pollPauseMs(this)
        WorkLog.append(
            "Старт опроса (${fast.size}+${slow.size} PID, timeout=${timeout}ms, pause=${pause}ms)"
        )
        renderLatest("Опрос")

        thread(name = "obd-poll") {
            var lastUi = 0L
            SensorPollLoop.run(
                obd,
                SensorPollLoop.Options(
                    owner = PollOwner.Sensors,
                    timeoutMs = timeout,
                    pauseMs = pause,
                    prepare = { obd.restoreObdBusAfterPsa() },
                    logTag = "Опрос",
                    isAlive = { gen == pollGeneration },
                    defsForCycle = { cycle ->
                        when {
                            slow.isEmpty() -> fast
                            cycle % 4 == 0 -> fast + slow
                            else -> fast
                        }
                    },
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
                            runOnUi { if (gen == pollGeneration) renderLatest("Опрос") }
                        }
                    }
                    is SensorPollLoop.Event.LinkLost -> {
                        ObdSession.markLinkLost(event.reason)
                        runOnUi {
                            if (gen == pollGeneration) {
                                toast("Связь потеряна")
                                renderLatest("Связь потеряна")
                            }
                        }
                    }
                }
            }
            if (gen == pollGeneration) {
                ObdSession.releasePoll(PollOwner.Sensors)
                runOnUi { renderLatest("Стоп") }
            }
        }
    }

    private fun runOnUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else Handler(Looper.getMainLooper()).post(block)
    }

    data class SensorRow(val def: PidDef, val valueText: String, val unit: String)

    private class SensorAdapter(
        private val onClick: (PidDef) -> Unit
    ) : RecyclerView.Adapter<SensorAdapter.VH>() {
        private var items: List<SensorRow> = emptyList()
        var fontSp: Float = 14f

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
            holder.name.textSize = fontSp
            holder.value.textSize = fontSp + 2f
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
}
