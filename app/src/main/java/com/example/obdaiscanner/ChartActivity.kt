package com.example.obdaiscanner

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.AdapterView
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import kotlin.concurrent.thread

/** Отдельный экран: график одного датчика с быстрым опросом. */
class ChartActivity : BaseScreenActivity() {

    private lateinit var spin: Spinner
    private lateinit var chart: LineChartView
    private lateinit var txtValue: TextView
    private var pids: List<PidDef> = emptyList()
    @Volatile private var selected: PidDef? = null
    @Volatile private var pollGen = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupScreen("График", R.layout.content_chart)
        spin = findViewById(R.id.spinChartSensor)
        chart = findViewById(R.id.chart)
        txtValue = findViewById(R.id.txtChartValue)
        AppPrefs.applyContentText(txtValue, this)

        reloadSensors()

        spin.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                selected = pids.getOrNull(position)
                chart.clear()
                chart.unit = selected?.unit.orEmpty()
                selected?.let { def ->
                    ObdSession.sensorData[def.name]?.let { v ->
                        chart.add(v)
                        txtValue.text = format(def, v)
                    } ?: run { txtValue.text = def.name }
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {
                selected = null
            }
        }

        findViewById<Button>(R.id.btnChartPoll).setOnClickListener { startPoll() }
        findViewById<Button>(R.id.btnChartStop).setOnClickListener { stopPoll() }
        findViewById<Button>(R.id.btnChartClear).setOnClickListener {
            chart.clear()
            toast("График очищен")
        }
    }

    override fun onResume() {
        super.onResume()
        reloadSensors()
        AppPrefs.applyContentText(txtValue, this)
    }

    override fun onStop() {
        stopPoll()
        super.onStop()
    }

    private fun reloadSensors() {
        pids = when {
            ObdSession.lastFoundSensors.isNotEmpty() ->
                ObdSession.lastFoundSensors.map { it.def }.distinctBy { it.command }
            else -> VehicleCatalog.ENGINE_PIDS.filter {
                it.command in setOf("010C", "010D", "010B", "0110", "0111", "0104", "0105", "0106", "0142")
            }
        }
        val names = pids.map { it.name }
        val prev = selected?.name
        spin.adapter = SpinnerAdapters.of(this, names)
        val idx = prev?.let { names.indexOf(it) }?.takeIf { it >= 0 } ?: 0
        if (names.isNotEmpty()) {
            spin.setSelection(idx)
            selected = pids[idx]
            chart.unit = selected?.unit.orEmpty()
        }
    }

    private fun stopPoll() {
        pollGen++
        ObdSession.releasePoll(PollOwner.Chart)
    }

    private fun startPoll() {
        val obd = requireObdOrToast() ?: return
        val def = selected ?: run {
            toast("Выберите датчик")
            return
        }
        stopPoll()
        ObdSession.claimPoll(PollOwner.Chart)
        val gen = ++pollGen
        WorkLog.append("График: быстрый опрос ${def.name} (${def.command})")
        val timeout = AppPrefs.pollTimeoutMs(this)
        thread(name = "obd-chart") {
            var failStreak = 0
            var reconnectTried = false
            while (ObdSession.isPolling(PollOwner.Chart) && ObdSession.elmConnected && gen == pollGen) {
                try {
                    if (!obd.isConnected) {
                        if (!reconnectTried && obd.trySoftReconnect()) {
                            reconnectTried = true
                            failStreak = 0
                            WorkLog.append("График: soft-reconnect OK")
                            continue
                        }
                        WorkLog.append(
                            "График link-lost: isConnected=${obd.isConnected} failStreak=$failStreak owner=Chart"
                        )
                        ObdSession.markLinkLost("Связь потеряна на экране графика")
                        runOnUi {
                            if (gen == pollGen) {
                                toast("Связь потеряна")
                                txtValue.text = "Связь потеряна"
                            }
                        }
                        return@thread
                    }
                    val v = obd.readPid(def, timeoutMs = timeout)
                    if (v != null) {
                        failStreak = 0
                        ObdSession.putSensor(def.name, v, def.unit)
                        runOnUi {
                            if (gen != pollGen) return@runOnUi
                            chart.add(v)
                            txtValue.text = format(def, v)
                        }
                    } else {
                        failStreak++
                        // NODATA по PID ≠ мёртвый BT: soft-reconnect только если сокет уже мёртв
                        if (failStreak >= 5 && !obd.isConnected) {
                            if (!reconnectTried && obd.trySoftReconnect()) {
                                reconnectTried = true
                                failStreak = 0
                                WorkLog.append("График: soft-reconnect после потери сокета")
                            } else {
                                WorkLog.append(
                                    "График link-lost: NODATA streak isConnected=${obd.isConnected} " +
                                        "failStreak=$failStreak cmd=${def.command} owner=Chart"
                                )
                                ObdSession.markLinkLost("Адаптер не отвечает (график)")
                                runOnUi {
                                    if (gen == pollGen) {
                                        toast("Связь потеряна")
                                        txtValue.text = "Связь потеряна"
                                    }
                                }
                                return@thread
                            }
                        } else if (failStreak == 5 && obd.isConnected) {
                            DebugLog.w("График: 5× NODATA, BT жив — продолжаем без reconnect")
                            failStreak = 0
                        }
                    }
                    Thread.sleep(AppPrefs.pollPauseMs(this@ChartActivity))
                } catch (e: Exception) {
                    DebugLog.e("chart-poll", e)
                    failStreak++
                    runOnUi {
                        if (gen == pollGen) txtValue.text = "Ошибка: ${e.message}"
                    }
                    if (failStreak >= 5) {
                        if (!obd.isConnected && !reconnectTried && obd.trySoftReconnect()) {
                            reconnectTried = true
                            failStreak = 0
                            WorkLog.append("График: soft-reconnect после ошибки")
                        } else if (!obd.isConnected) {
                            WorkLog.append(
                                "График link-lost: ex=${e.message} isConnected=${obd.isConnected} " +
                                    "failStreak=$failStreak owner=Chart"
                            )
                            ObdSession.markLinkLost("Ошибка графика: ${e.message}")
                            return@thread
                        } else {
                            DebugLog.w("График: ошибки при живом BT — продолжаем без reconnect")
                            failStreak = 0
                        }
                    }
                    Thread.sleep(200)
                }
            }
            if (gen == pollGen) ObdSession.releasePoll(PollOwner.Chart)
        }
    }

    private fun format(def: PidDef, v: Double): String {
        val num = when (def.command) {
            "010C", "010D", "0105", "010F", "0146", "015C" -> "%.0f".format(v)
            else -> "%.2f".format(v)
        }
        return if (def.unit.isNotBlank()) "$num ${def.unit}" else num
    }

    private fun runOnUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else Handler(Looper.getMainLooper()).post(block)
    }
}
