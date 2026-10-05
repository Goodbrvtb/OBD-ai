package com.example.obdaiscanner

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.AdapterView
import android.widget.Button
import android.widget.CheckBox
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat

/** Запись поездки CSV + GPS (журналы). */
class TripActivity : AppCompatActivity() {

    private lateinit var txtStatus: TextView
    private lateinit var txtPreview: TextView
    private lateinit var scroll: ScrollView
    private lateinit var spinTrip: Spinner
    private lateinit var chkGps: CheckBox
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button

    private var trips: List<TripRecorder.TripInfo> = emptyList()
    private var selected: TripRecorder.TripInfo? = null
    private var pendingExport: String? = null
    private var suppressSpinner = false
    private var pendingStartAfterPermission = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private val statusTicker = object : Runnable {
        override fun run() {
            if (TripRecorder.isRecording()) {
                txtStatus.text = TripRecorder.statusLine()
                refreshTrips(selectCurrent = true)
            }
            uiHandler.postDelayed(this, 1_000L)
        }
    }

    private val tripListener: (TripRecorder.TripInfo?) -> Unit = {
        runOnUiThread {
            txtStatus.text = TripRecorder.statusLine()
            updateButtons()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TripRecorder.init(this)
        GpsFeed.init(this)
        setContentView(R.layout.activity_trip)
        supportActionBar?.hide()

        txtStatus = findViewById(R.id.txtTripStatus)
        txtPreview = findViewById(R.id.txtTripPreview)
        scroll = findViewById(R.id.scrollTrip)
        spinTrip = findViewById(R.id.spinTrip)
        chkGps = findViewById(R.id.chkTripGps)
        btnStart = findViewById(R.id.btnTripStart)
        btnStop = findViewById(R.id.btnTripStop)

        spinTrip.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressSpinner) return
                if (pos !in trips.indices) return
                showTrip(trips[pos])
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        btnStart.setOnClickListener { onStartTrip() }
        btnStop.setOnClickListener { onStopTrip() }
        findViewById<Button>(R.id.btnTripExport).setOnClickListener { exportCsv() }
        findViewById<Button>(R.id.btnTripDelete).setOnClickListener { onDelete() }
        findViewById<Button>(R.id.btnTripHome).setOnClickListener { goHome() }

        refreshTrips(selectCurrent = true)
        updateButtons()
    }

    private fun onStartTrip() {
        if (TripRecorder.isRecording()) {
            toast("Запись уже идёт")
            return
        }
        if (chkGps.isChecked && !GpsFeed.hasPermission(this)) {
            pendingStartAfterPermission = true
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                REQ_LOC
            )
            return
        }
        beginRecording()
    }

    private fun beginRecording() {
        val msg = TripRecorder.start(this, useGps = chkGps.isChecked)
        toast(msg)
        txtStatus.text = TripRecorder.statusLine()
        refreshTrips(selectCurrent = true)
        updateButtons()
        if (!ObdSession.polling) {
            toast("Откройте «Датчики» или «График» для опроса OBD")
        }
    }

    private fun onStopTrip() {
        val info = TripRecorder.stop()
        if (info == null) {
            toast("Запись не была активна")
            return
        }
        toast("Сохранено: ${info.rowCount} строк")
        refreshTrips(selectCurrent = false)
        val idx = trips.indexOfFirst { it.id == info.id }.coerceAtLeast(0)
        if (trips.isNotEmpty()) {
            suppressSpinner = true
            spinTrip.setSelection(idx)
            showTrip(trips[idx])
            suppressSpinner = false
        }
        updateButtons()
        txtStatus.text = TripRecorder.statusLine()
    }

    private fun refreshTrips(selectCurrent: Boolean) {
        trips = TripRecorder.listTrips()
        val labels = if (trips.isEmpty()) listOf("Нет поездок") else trips.map { it.label() }
        suppressSpinner = true
        spinTrip.adapter = SpinnerAdapters.of(this, labels)
        val idx = when {
            trips.isEmpty() -> 0
            selectCurrent -> trips.indexOfFirst { it.isCurrent }.coerceAtLeast(0)
            selected != null -> trips.indexOfFirst { it.id == selected!!.id }.coerceAtLeast(0)
            else -> 0
        }
        if (trips.isNotEmpty()) {
            spinTrip.setSelection(idx)
            showTrip(trips[idx])
        } else {
            selected = null
            txtPreview.text = "Нет поездок.\nНажмите «Старт», затем опрашивайте датчики."
        }
        suppressSpinner = false
        txtStatus.text = TripRecorder.statusLine()
    }

    private fun showTrip(info: TripRecorder.TripInfo) {
        selected = info
        val csv = TripRecorder.loadCsv(info)
        val preview = when {
            csv.isBlank() -> "Пусто"
            csv.length > 12_000 -> csv.take(4_000) + "\n…\n" + csv.takeLast(4_000)
            else -> csv
        }
        val summary = TripRecorder.buildAiSummary(info, maxChars = 1_200)
        txtPreview.text = "— Сводка —\n$summary\n\n— CSV —\n$preview"
        if (info.isCurrent) {
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun exportCsv() {
        val info = selected ?: trips.firstOrNull()
        val body = when {
            info != null -> TripRecorder.loadCsv(info)
            else -> ""
        }
        if (body.isBlank()) {
            toast("Нечего экспортировать")
            return
        }
        pendingExport = body
        val name = "obd_trip_${info?.id ?: "current"}.csv"
        LogExport.startSaveDialog(this, name, mimeType = "text/csv")
    }

    private fun onDelete() {
        val sel = selected
        when {
            sel == null -> toast("Нечего удалять")
            sel.isCurrent -> {
                ObdDialogs.appCompatBuilder(this)
                    .setTitle("Остановить и удалить?")
                    .setMessage("Текущая запись будет остановлена и не сохранится как отдельный файл после стопа — лучше сначала «Стоп».\nОстановить сейчас?")
                    .setPositiveButton("Стоп") { _, _ -> onStopTrip() }
                    .setNegativeButton("Отмена", null)
                    .create()
                    .also { ObdDialogs.ensureReadable(it) }
                    .show()
            }
            else -> {
                ObdDialogs.appCompatBuilder(this)
                    .setTitle("Удалить поездку?")
                    .setMessage(sel.label())
                    .setPositiveButton("Удалить") { _, _ ->
                        TripRecorder.deleteTrip(sel)
                        refreshTrips(selectCurrent = true)
                        toast("Удалено")
                    }
                    .setNeutralButton("Удалить все") { _, _ ->
                        TripRecorder.deleteAllSaved()
                        refreshTrips(selectCurrent = true)
                        toast("История очищена")
                    }
                    .setNegativeButton("Отмена", null)
                    .create()
                    .also { ObdDialogs.ensureReadable(it) }
                    .show()
            }
        }
    }

    private fun updateButtons() {
        val rec = TripRecorder.isRecording()
        btnStart.isEnabled = !rec
        btnStop.isEnabled = rec
        chkGps.isEnabled = !rec
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_LOC) return
        val granted = grantResults.any { it == PackageManager.PERMISSION_GRANTED }
        if (pendingStartAfterPermission) {
            pendingStartAfterPermission = false
            if (!granted) {
                toast("GPS без разрешения — пишем только OBD")
                chkGps.isChecked = false
            }
            beginRecording()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == LogExport.REQ_EXPORT && resultCode == RESULT_OK) {
            val text = pendingExport ?: return
            if (LogExport.writeUri(this, data?.data, text)) {
                WorkLog.append("Поездка CSV экспортирована")
            }
            pendingExport = null
        }
    }

    override fun onStart() {
        super.onStart()
        TripRecorder.addListener(tripListener)
        uiHandler.post(statusTicker)
        refreshTrips(selectCurrent = selected?.isCurrent != false)
        updateButtons()
    }

    override fun onStop() {
        uiHandler.removeCallbacks(statusTicker)
        TripRecorder.removeListener(tripListener)
        super.onStop()
    }

    companion object {
        private const val REQ_LOC = 77
    }
}
