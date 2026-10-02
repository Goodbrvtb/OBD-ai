package com.example.obdaiscanner

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.AdapterView
import android.widget.ArrayAdapter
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
        spin.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        val idx = prev?.let { names.indexOf(it) }?.takeIf { it >= 0 } ?: 0
        if (names.isNotEmpty()) {
            spin.setSelection(idx)
            selected = pids[idx]
            chart.unit = selected?.unit.orEmpty()
        }
    }

    private fun stopPoll() {
        ObdSession.polling = false
        pollGen++
    }

    private fun startPoll() {
        val obd = requireObdOrToast() ?: return
        val def = selected ?: run {
            toast("Выберите датчик")
            return
        }
        stopPoll()
        val gen = ++pollGen
        ObdSession.polling = true
        WorkLog.append("График: быстрый опрос ${def.name} (${def.command})")
        val timeout = AppPrefs.pollTimeoutMs(this).coerceAtMost(450L)
        thread(name = "obd-chart") {
            while (ObdSession.polling && ObdSession.elmConnected && gen == pollGen) {
                try {
                    val v = obd.readPid(def, timeoutMs = timeout)
                    if (v != null) {
                        ObdSession.putSensor(def.name, v, def.unit)
                        runOnUi {
                            if (gen != pollGen) return@runOnUi
                            chart.add(v)
                            txtValue.text = format(def, v)
                        }
                    }
                    Thread.sleep(AppPrefs.pollPauseMs(this@ChartActivity))
                } catch (e: Exception) {
                    DebugLog.e("chart-poll", e)
                    runOnUi {
                        if (gen == pollGen) txtValue.text = "Ошибка: ${e.message}"
                    }
                    Thread.sleep(200)
                }
            }
            if (gen == pollGen) ObdSession.polling = false
        }
    }

    private fun format(def: PidDef, v: Double): String {
        val num = when (def.command) {
            "010C", "010D", "0105", "010F", "0146", "015C" -> "%.0f".format(v)
            else -> "%.2f".format(v)
        }
        val u = def.unit
        return if (u.isBlank()) "${def.name}: $num" else "${def.name}: $num $u"
    }

    private fun runOnUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else Handler(Looper.getMainLooper()).post(block)
    }
}
