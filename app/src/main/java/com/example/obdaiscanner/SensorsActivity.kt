package com.example.obdaiscanner

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Button
import android.widget.TextView
import kotlin.concurrent.thread

class SensorsActivity : BaseScreenActivity() {

    private lateinit var txtSensors: TextView
    private lateinit var txtPollHint: TextView
    private var activePids: List<PidDef> = emptyList()
    private val latest = linkedMapOf<String, Double>()
    @Volatile private var pollGeneration = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupScreen("Все датчики", R.layout.content_sensors)
        txtSensors = findViewById(R.id.txtSensors)
        txtPollHint = findViewById(R.id.txtPollHint)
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
        AppPrefs.applyContentText(txtSensors, this)
        refreshHint()
    }

    private fun refreshHint() {
        val speed = when (AppPrefs.pollSpeed(this)) {
            AppPrefs.SPEED_TURBO -> "турбо"
            AppPrefs.SPEED_FAST -> "быстрый"
            else -> "обычный"
        }
        val sp = AppPrefs.fontSp(this).toInt()
        txtPollHint.text = "Шрифт ${sp}sp · опрос: $speed · график — отдельное меню"
    }

    private fun stopPoll(message: String?) {
        pollGeneration++
        ObdSession.releasePoll(PollOwner.Sensors)
        if (message != null) {
            WorkLog.append(message)
            toast("Стоп")
        }
    }

    private fun scanAll() {
        val obd = requireObdOrToast() ?: return
        stopPoll(null)
        txtSensors.text = "Сканирование..."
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
                found.forEach {
                    WorkLog.append("  ${it.def.name}=${"%.2f".format(it.value)} ${it.def.unit}")
                }
                runOnUi { renderLatest("Найдено") }
            } catch (e: Exception) {
                DebugLog.e("scanAll", e)
                runOnUi { txtSensors.text = "Ошибка: ${e.message}" }
            }
        }
    }

    private fun renderLatest(header: String) {
        val pids = activePids
        val snap = synchronized(latest) { LinkedHashMap(latest) }
        txtSensors.text = buildString {
            append("$header · ${ObdSession.ecuLabel}")
            if (ObdSession.isPolling(PollOwner.Sensors)) append(" · LIVE")
            append("\n\n")
            if (snap.isEmpty()) {
                append("Нет данных — нажмите «Скан»")
                return@buildString
            }
            val order = if (pids.isNotEmpty()) pids.map { it.name } else snap.keys.toList()
            order.forEach { name ->
                val v = snap[name] ?: return@forEach
                val unit = pids.firstOrNull { it.name == name }?.unit
                    ?: ObdSession.lastFoundSensors.firstOrNull { it.def.name == name }?.def?.unit
                    ?: ""
                append("• $name: ${formatValue(name, v)}")
                if (unit.isNotBlank()) append(" $unit")
                append("\n")
            }
            snap.keys.filter { it !in order }.forEach { name ->
                val v = snap[name] ?: return@forEach
                append("• $name: ${formatValue(name, v)}\n")
            }
        }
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
                    if (gotAny) {
                        failStreak = 0
                    } else {
                        failStreak++
                        if (failStreak >= 3) {
                            if (!reconnectTried && obd.trySoftReconnect()) {
                                reconnectTried = true
                                failStreak = 0
                                WorkLog.append("Опрос: soft-reconnect после пустых ответов")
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
                        }
                    }
                    cycle++
                    val now = SystemClock.uptimeMillis()
                    if (now - lastUi >= 120) {
                        lastUi = now
                        runOnUi {
                            if (gen == pollGeneration) renderLatest("Опрос")
                        }
                    }
                    if (pause > 0) Thread.sleep(pause)
                } catch (e: Exception) {
                    DebugLog.e("poll", e)
                    WorkLog.append("Ошибка опроса: ${e.message}")
                    failStreak++
                    runOnUi {
                        if (gen == pollGeneration) {
                            txtSensors.text = "Ошибка: ${e.message}\n\n" + (txtSensors.text ?: "")
                        }
                    }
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
}
