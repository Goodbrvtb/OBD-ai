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
        findViewById<Button>(R.id.btnPoll).setOnClickListener { startPoll() }
        findViewById<Button>(R.id.btnStopPoll).setOnClickListener { stopPoll("Опрос остановлен") }
        findViewById<Button>(R.id.btnFontMinus).setOnClickListener {
            AppPrefs.bumpFont(this, -AppPrefs.FONT_STEP)
            applyFont()
        }
        findViewById<Button>(R.id.btnFontPlus).setOnClickListener {
            AppPrefs.bumpFont(this, AppPrefs.FONT_STEP)
            applyFont()
        }

        ObdSession.lastFoundSensors.forEach { latest[it.def.name] = it.value }
        if (ObdSession.lastFoundSensors.isNotEmpty()) {
            activePids = ObdSession.lastFoundSensors.map { it.def }
            renderLatest("Последний скан")
        } else if (ObdSession.sensorData.isNotEmpty()) {
            latest.putAll(ObdSession.sensorData)
            renderLatest("Кэш")
        } else {
            showEmpty(true)
        }
        refreshHint()
    }

    override fun onResume() {
        super.onResume()
        applyFont()
        refreshHint()
    }

    override fun onStop() {
        stopPoll(null)
        super.onStop()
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
        ObdSession.lastFoundSensors = activePids.map { ObdManager.SensorReading(it, latest[it.name] ?: 0.0) }
        startActivity(Intent(this, ChartActivity::class.java))
    }

    private fun scanAll() {
        val obd = requireObdOrToast() ?: return
        stopPoll(null)
        txtHeader.text = "Сканирование…"
        showEmpty(false)
        thread {
            try {
                val found = obd.scanFoundSensors()
                ObdSession.lastFoundSensors = found
                synchronized(latest) {
                    latest.clear()
                    found.forEach {
                        latest[it.def.name] = it.value
                        ObdSession.putSensor(it.def.name, it.value, it.def.unit)
                    }
                }
                activePids = found.map { it.def }
                WorkLog.append("Скан датчиков: найдено ${found.size}")
                runOnUi { renderLatest("Найдено") }
            } catch (e: Exception) {
                DebugLog.e("scanAll", e)
                runOnUi {
                    txtHeader.text = "Ошибка: ${e.message}"
                    showEmpty(true)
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
        txtHeader.text = buildString {
            append(header).append(" · ").append(ObdSession.ecuLabel)
            if (ObdSession.isPolling(PollOwner.Sensors)) append(" · LIVE")
        }
        if (snap.isEmpty()) {
            adapter.submit(emptyList())
            showEmpty(true)
            return
        }
        showEmpty(false)
        val order = if (pids.isNotEmpty()) {
            pids
        } else {
            snap.keys.map { name ->
                ObdSession.lastFoundSensors.firstOrNull { it.def.name == name }?.def
                    ?: PidDef(command = "", name = name, unit = "", bytes = 1, decode = PidDef.Decode.RAW)
            }
        }
        val rows = order.mapNotNull { def ->
            val v = snap[def.name] ?: return@mapNotNull null
            SensorRow(def, formatValue(def.name, v), def.unit)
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
        val cmd = activePids.firstOrNull { it.name == name }?.command.orEmpty()
        return when {
            cmd == "010C" || name.contains("Обороты", ignoreCase = true) -> "%.0f".format(v)
            cmd == "010D" || name.contains("Скорость", ignoreCase = true) -> "%.0f".format(v)
            cmd == "0105" || cmd == "010F" || cmd == "0146" || cmd == "015C" -> "%.0f".format(v)
            else -> "%.2f".format(v)
        }
    }

    private fun startPoll() {
        val obd = requireObdOrToast() ?: return
        if (ObdSession.isPolling(PollOwner.Sensors)) {
            toast("Уже идёт опрос")
            return
        }
        val all = when {
            activePids.isNotEmpty() -> activePids
            ObdSession.lastFoundSensors.isNotEmpty() -> {
                activePids = ObdSession.lastFoundSensors.map { it.def }
                activePids
            }
            else -> {
                val cmdFilter = AppPrefs.pollCommands(this)
                    ?: setOf("010C", "010D", "010B", "0110", "0111", "0104", "0105", "0106", "0142")
                VehicleCatalog.ENGINE_PIDS.filter { it.command in cmdFilter }
                    .let { base ->
                        val extra = ObdSession.manager?.profilePids.orEmpty()
                            .filter { it.command in cmdFilter || it.decode == PidDef.Decode.MODE01 }
                        (base + extra).distinctBy { it.command }.also { activePids = it }
                    }
            }
        }
        if (all.isEmpty()) {
            toast("Сначала «Скан»")
            return
        }

        val cmdFilter = AppPrefs.pollCommands(this)
        val fast = if (cmdFilter == null) all else all.filter { it.command in cmdFilter }.ifEmpty { all }
        val slow = if (cmdFilter == null) emptyList() else all.filter { it !in fast }

        ObdSession.claimPoll(PollOwner.Sensors)
        val gen = ++pollGeneration
        val timeout = AppPrefs.pollTimeoutMs(this)
        val pause = AppPrefs.pollPauseMs(this)
        WorkLog.append("Старт опроса (${fast.size}+${slow.size} PID, timeout=${timeout}ms)")
        renderLatest("Опрос")

        thread(name = "obd-poll") {
            var cycle = 0
            var lastUi = 0L
            var failStreak = 0
            var reconnectTried = false
            while (ObdSession.isPolling(PollOwner.Sensors) && ObdSession.elmConnected && gen == pollGeneration) {
                try {
                    if (!obd.isConnected) {
                        if (!reconnectTried && obd.trySoftReconnect()) {
                            reconnectTried = true
                            failStreak = 0
                            WorkLog.append("Опрос: soft-reconnect OK")
                            continue
                        }
                        ObdSession.markLinkLost("Связь потеряна во время опроса датчиков")
                        runOnUi {
                            if (gen == pollGeneration) {
                                toast("Связь потеряна")
                                renderLatest("Связь потеряна")
                            }
                        }
                        return@thread
                    }
                    val batch = when {
                        slow.isEmpty() -> fast
                        cycle % 4 == 0 -> fast + slow
                        else -> fast
                    }
                    var gotAny = false
                    batch.forEach { def ->
                        if (!ObdSession.isPolling(PollOwner.Sensors) || gen != pollGeneration) return@thread
                        val v = obd.readPid(def, timeoutMs = timeout) ?: return@forEach
                        gotAny = true
                        synchronized(latest) {
                            latest[def.name] = v
                            ObdSession.putSensor(def.name, v, def.unit)
                        }
                    }
                    if (gotAny) failStreak = 0 else {
                        failStreak++
                        // NODATA по PID ≠ мёртвый BT: soft-reconnect только если сокет уже мёртв
                        if (failStreak >= 3 && !obd.isConnected) {
                            if (!reconnectTried && obd.trySoftReconnect()) {
                                reconnectTried = true
                                failStreak = 0
                                WorkLog.append("Опрос: soft-reconnect после потери сокета")
                            } else {
                                ObdSession.markLinkLost("Адаптер не отвечает (опрос датчиков)")
                                runOnUi {
                                    if (gen == pollGeneration) {
                                        toast("Связь потеряна")
                                        renderLatest("Связь потеряна")
                                    }
                                }
                                return@thread
                            }
                        } else if (failStreak == 3 && obd.isConnected) {
                            DebugLog.w("Опрос: 3 пустых цикла, BT жив — продолжаем без reconnect")
                            failStreak = 0
                        }
                    }
                    cycle++
                    val now = SystemClock.uptimeMillis()
                    if (now - lastUi >= 120) {
                        lastUi = now
                        runOnUi { if (gen == pollGeneration) renderLatest("Опрос") }
                    }
                    if (pause > 0) Thread.sleep(pause)
                } catch (e: Exception) {
                    DebugLog.e("poll", e)
                    WorkLog.append("Ошибка опроса: ${e.message}")
                    failStreak++
                    if (failStreak >= 3) {
                        if (!reconnectTried && obd.trySoftReconnect()) {
                            reconnectTried = true
                            failStreak = 0
                        } else {
                            ObdSession.markLinkLost("Ошибка опроса: ${e.message}")
                            return@thread
                        }
                    }
                    Thread.sleep(200)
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
