package com.example.obdaiscanner

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Запись поездки в CSV (идея AndrOBD CsvLogger): OBD-снимки + GPS.
 * Пока идёт запись — строки в памяти; при stop — файл в filesDir/trips/.
 */
object TripRecorder {
    private const val TAG = "ObdTrip"
    private const val DIR = "trips"
    private const val INDEX = "index.json"
    private const val MAX_TRIPS = 30
    private const val MAX_ROWS = 7_200 // ~1 ч при 0.5 с
    private const val FLUSH_MS = 500L

    data class TripInfo(
        val id: String,
        val startedAt: Long,
        val endedAt: Long?,
        val conn: String,
        val ecu: String,
        val vin: String?,
        val rowCount: Int,
        val withGps: Boolean,
        val fileName: String?
    ) {
        val isCurrent: Boolean get() = fileName == null
        fun label(): String {
            val df = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())
            val start = df.format(Date(startedAt))
            val gps = if (withGps) "GPS" else "без GPS"
            val state = if (isCurrent) "пишется" else "сохранён"
            return "$start · $rowCount стр · $gps ($state)"
        }
    }

    data class Row(
        val tMs: Long,
        val lat: Double?,
        val lon: Double?,
        val altM: Double?,
        val gpsSpeedKmh: Double?,
        val gpsAccM: Float?,
        val sensors: Map<String, Double>
    )

    private var appCtx: Context? = null
    private val listeners = CopyOnWriteArrayList<(TripInfo?) -> Unit>()
    private val idFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    private val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)

    private val lock = Any()
    private val rows = ArrayList<Row>(512)
    private val columns = LinkedHashSet<String>()
    @Volatile private var tripId: String? = null
    @Volatile private var startedAt = 0L
    @Volatile private var withGps = false
    @Volatile private var dirty = false
    @Volatile private var lastFlushSensorsHash = 0

    private val flushHandler by lazy { Handler(Looper.getMainLooper()) }
    private val flushRunnable = object : Runnable {
        override fun run() {
            if (!isRecording()) return
            flushRowIfNeeded(force = false)
            flushHandler.postDelayed(this, FLUSH_MS)
        }
    }

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    fun addListener(l: (TripInfo?) -> Unit) { listeners.add(l) }
    fun removeListener(l: (TripInfo?) -> Unit) { listeners.remove(l) }

    fun isRecording(): Boolean = tripId != null

    fun currentTripInfo(): TripInfo? {
        val id = tripId ?: return null
        return TripInfo(
            id = id,
            startedAt = startedAt,
            endedAt = null,
            conn = ObdSession.connLabel,
            ecu = ObdSession.ecuLabel,
            vin = ObdSession.vin,
            rowCount = synchronized(lock) { rows.size },
            withGps = withGps,
            fileName = null
        )
    }

    /**
     * Начать запись. GPS включается если [useGps] и есть разрешение.
     * @return сообщение статуса для UI.
     */
    fun start(context: Context, useGps: Boolean = true): String {
        ensureInit(context)
        if (isRecording()) return "Запись уже идёт"
        synchronized(lock) {
            rows.clear()
            columns.clear()
            dirty = false
            lastFlushSensorsHash = 0
            tripId = "t_" + idFmt.format(Date())
            startedAt = System.currentTimeMillis()
        }
        withGps = false
        if (useGps) {
            withGps = GpsFeed.start(context)
        }
        flushHandler.removeCallbacks(flushRunnable)
        flushHandler.postDelayed(flushRunnable, FLUSH_MS)
        // первый кадр сразу, если уже есть показания
        flushRowIfNeeded(force = true)
        notifyListeners()
        val gpsNote = when {
            !useGps -> "без GPS"
            withGps -> "GPS вкл"
            else -> "GPS нет разрешения / провайдера"
        }
        WorkLog.append("Поездка CSV: старт ${tripId} ($gpsNote)")
        DebugLog.i("TripRecorder start $tripId $gpsNote")
        return "Запись начата ($gpsNote)"
    }

    fun stop(): TripInfo? {
        val id = tripId ?: return null
        flushHandler.removeCallbacks(flushRunnable)
        flushRowIfNeeded(force = true)
        val ended = System.currentTimeMillis()
        val snapRows: List<Row>
        val cols: List<String>
        val gps = withGps
        val started = startedAt
        synchronized(lock) {
            snapRows = ArrayList(rows)
            cols = columns.toList()
            tripId = null
        }
        if (gps) GpsFeed.stop()
        withGps = false
        val csv = buildCsv(snapRows, cols, started, ended, id)
        val fileName = "$id.csv"
        val info = TripInfo(
            id = id,
            startedAt = started,
            endedAt = ended,
            conn = ObdSession.connLabel,
            ecu = ObdSession.ecuLabel,
            vin = ObdSession.vin,
            rowCount = snapRows.size,
            withGps = gps,
            fileName = fileName
        )
        persistTrip(info, csv)
        WorkLog.append("Поездка CSV: стоп $id · ${snapRows.size} строк")
        DebugLog.i("TripRecorder stop $id rows=${snapRows.size}")
        notifyListeners()
        return info
    }

    /** Вызвать из [ObdSession.putSensor] — помечает буфер грязным. */
    fun onSensorUpdate(name: String) {
        if (!isRecording()) return
        synchronized(lock) {
            columns.add(name)
            dirty = true
        }
    }

    fun listTrips(): List<TripInfo> {
        val ctx = appCtx ?: return listOfNotNull(currentTripInfo())
        val saved = loadIndex(ctx).sortedByDescending { it.startedAt }
        val current = currentTripInfo()
        return buildList {
            if (current != null) add(current)
            addAll(saved)
        }
    }

    fun loadCsv(info: TripInfo): String {
        if (info.isCurrent) {
            val (rowsSnap, cols) = synchronized(lock) { ArrayList(rows) to columns.toList() }
            return buildCsv(rowsSnap, cols, info.startedAt, null, info.id)
        }
        val ctx = appCtx ?: return ""
        val f = File(dir(ctx), info.fileName!!)
        return if (f.exists()) f.readText(Charsets.UTF_8) else ""
    }

    fun deleteTrip(info: TripInfo): Boolean {
        if (info.isCurrent) {
            stop()
            return true
        }
        val ctx = appCtx ?: return false
        val list = loadIndex(ctx).toMutableList()
        val removed = list.removeAll { it.id == info.id }
        info.fileName?.let { File(dir(ctx), it).delete() }
        if (removed) saveIndex(ctx, list)
        return removed
    }

    fun deleteAllSaved() {
        val ctx = appCtx ?: return
        loadIndex(ctx).forEach { it.fileName?.let { n -> File(dir(ctx), n).delete() } }
        saveIndex(ctx, emptyList())
    }

    /**
     * Краткая сводка для AI (не весь CSV).
     * Дистанция по GPS haversine, агрегаты ключевых колонок.
     */
    fun buildAiSummary(info: TripInfo?, maxChars: Int = 2_500): String {
        val target = info ?: currentTripInfo() ?: listTrips().firstOrNull()
            ?: return ""
        val csv = loadCsv(target)
        if (csv.isBlank()) return "Поездка ${target.id}: пусто"
        val parsed = parseCsvForSummary(csv)
        return buildString {
            append("Поездка ").append(target.id).append('\n')
            append("Начало: ").append(formatFull(target.startedAt)).append('\n')
            target.endedAt?.let { append("Конец: ").append(formatFull(it)).append('\n') }
                ?: append("Статус: идёт запись\n")
            append("Строк: ").append(target.rowCount).append(
                if (target.withGps) " · GPS да" else " · GPS нет"
            ).append('\n')
            if (parsed.durationSec > 0) {
                append("Длительность: ~").append(parsed.durationSec.toInt()).append(" с\n")
            }
            if (parsed.distanceKm != null) {
                append("Дистанция GPS: ~").append("%.2f".format(parsed.distanceKm)).append(" км\n")
            }
            parsed.maxGpsKmh?.let {
                append("Макс. GPS-скорость: ").append("%.0f".format(it)).append(" км/ч\n")
            }
            if (parsed.sensorRanges.isNotEmpty()) {
                append("Датчики за поездку (min…max):\n")
                parsed.sensorRanges.entries.take(16).forEach { (name, mm) ->
                    append("- ").append(name).append(": ")
                        .append(fmt(mm.first)).append("…").append(fmt(mm.second)).append('\n')
                }
            }
            if (parsed.tailLines.isNotBlank()) {
                append("Хвост CSV:\n").append(parsed.tailLines).append('\n')
            }
        }.let { text ->
            if (text.length <= maxChars) text
            else text.take(maxChars) + "\n…(сводка обрезана)"
        }
    }

    fun statusLine(): String {
        val cur = currentTripInfo() ?: return "Запись поездки не идёт"
        val gps = GpsFeed.lastFix()
        val gpsPart = when {
            !cur.withGps -> "GPS выкл"
            gps == null -> "GPS ждём фикса"
            else -> "GPS ${"%.5f".format(gps.lat)}, ${"%.5f".format(gps.lon)}" +
                (gps.speedKmh?.let { " · ${"%.0f".format(it)} км/ч" } ?: "")
        }
        return "Запись ${cur.id} · ${cur.rowCount} стр · $gpsPart"
    }

    // ---- flush / CSV ----

    private fun flushRowIfNeeded(force: Boolean) {
        if (!isRecording()) return
        val sensors = ObdSession.sensorSnapshot()
        val hash = sensors.hashCode()
        val gps = GpsFeed.lastFix()
        val should = force || dirty || hash != lastFlushSensorsHash || gps != null
        if (!should && !force) return
        if (sensors.isEmpty() && gps == null && !force) return

        val row = Row(
            tMs = System.currentTimeMillis(),
            lat = gps?.lat,
            lon = gps?.lon,
            altM = gps?.altM,
            gpsSpeedKmh = gps?.speedKmh,
            gpsAccM = gps?.accuracyM,
            sensors = LinkedHashMap(sensors)
        )
        synchronized(lock) {
            sensors.keys.forEach { columns.add(it) }
            if (rows.size >= MAX_ROWS) rows.removeAt(0)
            rows.add(row)
            dirty = false
            lastFlushSensorsHash = hash
        }
        notifyListeners()
    }

    internal fun buildCsv(
        rows: List<Row>,
        columns: List<String>,
        startedAt: Long,
        endedAt: Long?,
        id: String
    ): String = buildString {
        appendLine("# OBD AI Scanner trip $id")
        appendLine("# started=${formatFull(startedAt)}")
        endedAt?.let { appendLine("# ended=${formatFull(it)}") }
        appendLine("# conn=${ObdSession.connLabel} ecu=${ObdSession.ecuLabel} vin=${ObdSession.vin ?: ""}")
        val header = mutableListOf(
            "t_ms", "iso", "lat", "lon", "alt_m", "gps_kmh", "gps_acc_m"
        )
        header.addAll(columns)
        appendLine(header.joinToString(",") { csvEscape(it) })
        rows.forEach { r ->
            val cells = mutableListOf(
                r.tMs.toString(),
                csvEscape(isoFmt.format(Date(r.tMs))),
                r.lat?.let { "%.6f".format(Locale.US, it) }.orEmpty(),
                r.lon?.let { "%.6f".format(Locale.US, it) }.orEmpty(),
                r.altM?.let { "%.1f".format(Locale.US, it) }.orEmpty(),
                r.gpsSpeedKmh?.let { "%.1f".format(Locale.US, it) }.orEmpty(),
                r.gpsAccM?.let { "%.1f".format(Locale.US, it) }.orEmpty()
            )
            columns.forEach { col ->
                val v = r.sensors[col]
                cells.add(v?.let { "%.3f".format(Locale.US, it) }.orEmpty())
            }
            appendLine(cells.joinToString(","))
        }
    }

    internal fun csvEscape(s: String): String {
        if (s.none { it == ',' || it == '"' || it == '\n' || it == '\r' }) return s
        return "\"" + s.replace("\"", "\"\"") + "\""
    }

    private data class SummaryParsed(
        val durationSec: Double,
        val distanceKm: Double?,
        val maxGpsKmh: Double?,
        val sensorRanges: Map<String, Pair<Double, Double>>,
        val tailLines: String
    )

    private fun parseCsvForSummary(csv: String): SummaryParsed {
        val lines = csv.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.toList()
        if (lines.isEmpty()) {
            return SummaryParsed(0.0, null, null, emptyMap(), "")
        }
        val header = splitCsvLine(lines.first())
        val data = lines.drop(1)
        val idxT = header.indexOf("t_ms")
        val idxLat = header.indexOf("lat")
        val idxLon = header.indexOf("lon")
        val idxSpd = header.indexOf("gps_kmh")
        val sensorIdx = header.mapIndexedNotNull { i, name ->
            if (i <= 6) null else name to i
        }
        var t0 = -1L
        var t1 = -1L
        var distM = 0.0
        var prevLat: Double? = null
        var prevLon: Double? = null
        var maxSpd: Double? = null
        val ranges = LinkedHashMap<String, Pair<Double, Double>>()

        data.forEach { line ->
            val cells = splitCsvLine(line)
            fun cell(i: Int): String = cells.getOrNull(i).orEmpty()
            if (idxT >= 0) {
                cell(idxT).toLongOrNull()?.let { t ->
                    if (t0 < 0) t0 = t
                    t1 = t
                }
            }
            val lat = if (idxLat >= 0) cell(idxLat).toDoubleOrNull() else null
            val lon = if (idxLon >= 0) cell(idxLon).toDoubleOrNull() else null
            if (lat != null && lon != null) {
                if (prevLat != null && prevLon != null) {
                    distM += haversineM(prevLat!!, prevLon!!, lat, lon)
                }
                prevLat = lat
                prevLon = lon
            }
            if (idxSpd >= 0) {
                cell(idxSpd).toDoubleOrNull()?.let { sp ->
                    maxSpd = max(maxSpd ?: sp, sp)
                }
            }
            sensorIdx.forEach { (name, i) ->
                val v = cell(i).toDoubleOrNull() ?: return@forEach
                val cur = ranges[name]
                ranges[name] = if (cur == null) v to v else min(cur.first, v) to max(cur.second, v)
            }
        }
        val duration = if (t0 >= 0 && t1 >= t0) (t1 - t0) / 1000.0 else 0.0
        val tail = data.takeLast(8).joinToString("\n")
        return SummaryParsed(
            durationSec = duration,
            distanceKm = if (distM > 5) distM / 1000.0 else null,
            maxGpsKmh = maxSpd,
            sensorRanges = ranges,
            tailLines = tail
        )
    }

    /** Простой split с учётом кавычек (достаточно для наших CSV). */
    internal fun splitCsvLine(line: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var inQ = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' -> {
                    if (inQ && i + 1 < line.length && line[i + 1] == '"') {
                        cur.append('"')
                        i++
                    } else {
                        inQ = !inQ
                    }
                }
                c == ',' && !inQ -> {
                    out.add(cur.toString())
                    cur.clear()
                }
                else -> cur.append(c)
            }
            i++
        }
        out.add(cur.toString())
        return out
    }

    private fun haversineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dPhi = Math.toRadians(lat2 - lat1)
        val dLambda = Math.toRadians(lon2 - lon1)
        val a = sin(dPhi / 2) * sin(dPhi / 2) +
            cos(p1) * cos(p2) * sin(dLambda / 2) * sin(dLambda / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    private fun fmt(v: Double): String = when {
        kotlin.math.abs(v) >= 100 -> "%.0f".format(v)
        else -> "%.2f".format(v)
    }

    private fun formatFull(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ms))

    private fun persistTrip(info: TripInfo, csv: String) {
        val ctx = appCtx ?: return
        try {
            val d = dir(ctx)
            d.mkdirs()
            File(d, info.fileName!!).writeText(csv, Charsets.UTF_8)
            val list = loadIndex(ctx).toMutableList()
            list.removeAll { it.id == info.id }
            list.add(0, info)
            while (list.size > MAX_TRIPS) {
                val old = list.removeAt(list.lastIndex)
                old.fileName?.let { File(d, it).delete() }
            }
            saveIndex(ctx, list)
        } catch (e: Exception) {
            Log.e(TAG, "persistTrip", e)
        }
    }

    private fun dir(ctx: Context) = File(ctx.filesDir, DIR)

    private fun loadIndex(ctx: Context): List<TripInfo> {
        val f = File(dir(ctx), INDEX)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        TripInfo(
                            id = o.getString("id"),
                            startedAt = o.getLong("startedAt"),
                            endedAt = if (o.has("endedAt") && !o.isNull("endedAt")) o.getLong("endedAt") else null,
                            conn = o.optString("conn", "—"),
                            ecu = o.optString("ecu", "—"),
                            vin = o.optString("vin").takeIf { it.isNotBlank() && it != "null" },
                            rowCount = o.optInt("rowCount", 0),
                            withGps = o.optBoolean("withGps", false),
                            fileName = o.optString("fileName").takeIf { it.isNotBlank() && it != "null" }
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "loadIndex", e)
            emptyList()
        }
    }

    private fun saveIndex(ctx: Context, list: List<TripInfo>) {
        val arr = JSONArray()
        list.forEach { t ->
            arr.put(JSONObject().apply {
                put("id", t.id)
                put("startedAt", t.startedAt)
                put("endedAt", t.endedAt ?: JSONObject.NULL)
                put("conn", t.conn)
                put("ecu", t.ecu)
                put("vin", t.vin ?: JSONObject.NULL)
                put("rowCount", t.rowCount)
                put("withGps", t.withGps)
                put("fileName", t.fileName ?: JSONObject.NULL)
            })
        }
        dir(ctx).mkdirs()
        File(dir(ctx), INDEX).writeText(arr.toString(2), Charsets.UTF_8)
    }

    private fun notifyListeners() {
        val info = currentTripInfo()
        listeners.forEach { it(info) }
    }

    private fun ensureInit(context: Context) {
        if (appCtx == null) appCtx = context.applicationContext
    }
}
