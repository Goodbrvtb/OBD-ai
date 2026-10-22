package com.example.obdaiscanner

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Подготовка и снимок контекста для AI: DTC, датчики, лог работы, поездка CSV — по отдельности или вместе.
 */
object AiContextPrep {

    data class Options(
        val includeDtcs: Boolean,
        val includeSensors: Boolean,
        val includeWorkLog: Boolean,
        val includeTrip: Boolean = false
    ) {
        fun any(): Boolean = includeDtcs || includeSensors || includeWorkLog || includeTrip
        fun label(): String = buildList {
            if (includeDtcs) add("DTC")
            if (includeSensors) add("датчики")
            if (includeWorkLog) add("лог")
            if (includeTrip) add("поездка")
        }.joinToString(" + ").ifBlank { "ничего" }
    }

    data class Pack(
        val options: Options,
        val dtcs: List<String>,
        val pendingDtcs: List<String>,
        val milOn: Boolean,
        val milCount: Int,
        val sensors: Map<String, Double>,
        val workLog: String,
        val workLogLabel: String,
        val preparedAtMs: Long,
        val notes: List<String>,
        val workLogSessionId: String? = null,
        val tripSummary: String = "",
        val tripLabel: String = "",
        val tripSessionId: String? = null
    ) {
        fun summary(): String {
            val df = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            return buildString {
                append("Собрано в ").append(df.format(Date(preparedAtMs)))
                append(" · ").append(options.label()).append('\n')
                ObdApp.instance?.let { ctx ->
                    val v = VehicleProfiles.active(ctx)
                    if (!v.isEmpty()) {
                        append("Авто: ").append(v.label()).append('\n')
                    }
                    v.fuelLabelRu().takeIf { it.isNotBlank() }?.let {
                        append("Топливо: ").append(it).append('\n')
                    }
                }
                if (options.includeDtcs) {
                    append("DTC: ").append(if (dtcs.isEmpty()) "нет" else dtcs.joinToString(", "))
                    if (pendingDtcs.isNotEmpty()) append(" · ожид. ").append(pendingDtcs.joinToString(", "))
                    append(" · MIL ").append(if (milOn) "ON" else "OFF")
                    if (milCount > 0) append(" ($milCount)")
                    append('\n')
                }
                if (options.includeSensors) {
                    append("Датчики: ").append(sensors.size)
                    if (sensors.isNotEmpty()) {
                        append(" (")
                        append(sensors.entries.take(4).joinToString { "${it.key}=${"%.1f".format(it.value)}" })
                        if (sensors.size > 4) append("…")
                        append(')')
                    }
                    append('\n')
                }
                if (options.includeWorkLog) {
                    val lines = workLog.lineSequence().count { it.isNotBlank() }
                    append("Лог: ").append(workLogLabel).append(" · ").append(lines).append(" строк")
                    if (workLog.isBlank()) append(" (пусто)")
                    append('\n')
                }
                if (options.includeTrip) {
                    append("Поездка: ").append(tripLabel.ifBlank { "—" })
                    if (tripSummary.isBlank()) append(" (пусто)")
                    else append(" · ").append(tripSummary.lineSequence().firstOrNull().orEmpty())
                    append('\n')
                }
                if (notes.isNotEmpty()) {
                    append("Заметки:\n")
                    notes.forEach { append("• ").append(it).append('\n') }
                }
            }.trim()
        }

        /**
         * Ужать пакет перед локальной нейросетью: большой контекст
         * часто роняет MediaPipe/llama native → процесс убивается, debug в памяти пуст.
         */
        fun shrinkForOnDevice(): Pack {
            val sources = listOf(
                options.includeDtcs,
                options.includeSensors,
                options.includeWorkLog,
                options.includeTrip
            ).count { it }
            val logMax = when {
                sources >= 4 -> 500
                options.includeDtcs && options.includeSensors && options.includeWorkLog -> 700
                options.includeWorkLog && options.includeSensors -> 1_000
                options.includeWorkLog -> 1_500
                else -> 2_000
            }
            val tripMax = when {
                sources >= 3 -> 700
                options.includeTrip && options.includeWorkLog -> 1_000
                else -> 1_500
            }
            val sensorLimit = when {
                options.includeWorkLog && options.includeDtcs -> 14
                options.includeWorkLog || options.includeTrip -> 18
                else -> 24
            }
            return copy(
                sensors = if (sensors.size <= sensorLimit) sensors
                else sensors.entries.take(sensorLimit).associate { it.key to it.value },
                workLog = truncateLog(workLog, logMax),
                tripSummary = truncateLog(tripSummary, tripMax)
            )
        }

        fun shrinkForCloud(): Pack = copy(
            workLog = truncateLog(workLog, 5_000),
            tripSummary = truncateLog(tripSummary, 3_000),
            sensors = if (sensors.size <= 40) sensors
            else sensors.entries.take(40).associate { it.key to it.value }
        )
    }

    /**
     * Срез для запуска анализа с учётом текущих галочек.
     * Берёт свежий pack, если он есть, иначе — данные из сессии / лога на лету.
     */
    fun sliceForAnalysis(
        options: Options,
        prepared: Pack?,
        workLogSession: WorkLog.SessionInfo?,
        tripSession: TripRecorder.TripInfo? = null
    ): Pack {
        val base = prepared ?: Pack(
            options = options,
            dtcs = ObdSession.lastDtcs,
            pendingDtcs = ObdSession.lastPendingDtcs,
            milOn = ObdSession.milOn,
            milCount = ObdSession.milCount,
            sensors = ObdSession.sensorSnapshot(),
            workLog = "",
            workLogLabel = "",
            preparedAtMs = System.currentTimeMillis(),
            notes = listOf("Контекст не готовили — взяты текущие данные сессии"),
            workLogSessionId = null
        )
        val logText: String
        val logLabel: String
        val logId: String?
        if (options.includeWorkLog) {
            val sameSession = prepared != null &&
                prepared.options.includeWorkLog &&
                prepared.workLog.isNotBlank() &&
                (workLogSession == null ||
                    prepared.workLogSessionId == workLogSession.id ||
                    prepared.workLogLabel == workLogSession.label())
            if (sameSession) {
                logText = prepared!!.workLog
                logLabel = prepared.workLogLabel
                logId = prepared.workLogSessionId
            } else {
                val loaded = loadWorkLog(workLogSession)
                logText = loaded.first
                logLabel = loaded.second
                logId = loaded.third
            }
        } else {
            logText = ""
            logLabel = ""
            logId = null
        }

        val tripText: String
        val tripLabel: String
        val tripId: String?
        if (options.includeTrip) {
            val sameTrip = prepared != null &&
                prepared.options.includeTrip &&
                prepared.tripSummary.isNotBlank() &&
                (tripSession == null ||
                    prepared.tripSessionId == tripSession.id ||
                    prepared.tripLabel == tripSession.label())
            if (sameTrip) {
                tripText = prepared!!.tripSummary
                tripLabel = prepared.tripLabel
                tripId = prepared.tripSessionId
            } else {
                val loaded = loadTrip(tripSession)
                tripText = loaded.first
                tripLabel = loaded.second
                tripId = loaded.third
            }
        } else {
            tripText = ""
            tripLabel = ""
            tripId = null
        }

        return Pack(
            options = options,
            dtcs = if (options.includeDtcs) {
                if (prepared != null && prepared.options.includeDtcs) prepared.dtcs else ObdSession.lastDtcs
            } else emptyList(),
            pendingDtcs = if (options.includeDtcs) {
                if (prepared != null && prepared.options.includeDtcs) prepared.pendingDtcs else ObdSession.lastPendingDtcs
            } else emptyList(),
            milOn = if (options.includeDtcs) {
                if (prepared != null && prepared.options.includeDtcs) prepared.milOn else ObdSession.milOn
            } else false,
            milCount = if (options.includeDtcs) {
                if (prepared != null && prepared.options.includeDtcs) prepared.milCount else ObdSession.milCount
            } else 0,
            sensors = if (options.includeSensors) {
                if (prepared != null && prepared.options.includeSensors && prepared.sensors.isNotEmpty()) {
                    prepared.sensors
                } else ObdSession.sensorSnapshot()
            } else emptyMap(),
            workLog = logText,
            workLogLabel = logLabel,
            preparedAtMs = prepared?.preparedAtMs ?: System.currentTimeMillis(),
            notes = base.notes,
            workLogSessionId = logId,
            tripSummary = tripText,
            tripLabel = tripLabel,
            tripSessionId = tripId
        )
    }

    /**
     * Контекст для экрана PSA: OEM Mode 21 + Mode 01 + DTC/MIL (+ опционально лог).
     * Не использует общий scanFoundSensors(), чтобы не потерять OEM-срезы.
     */
    fun preparePsa(obd: ObdManager?, includeWorkLog: Boolean = false): Pack {
        val notes = mutableListOf<String>()
        var dtcs = emptyList<String>()
        var pending = emptyList<String>()
        var milOn = false
        var milCount = 0
        var sensors = linkedMapOf<String, Double>()

        if (obd != null) {
            try {
                obd.preparePsaOemBus(PsaOemCatalog.busHeader)
            } catch (e: Exception) {
                notes += "Шина PSA: ${e.message}"
            }
            try {
                val mil = obd.readMilStatus()
                milOn = mil.first
                milCount = mil.second
                dtcs = obd.readDtcs()
                pending = obd.readPendingDtcs()
                ObdSession.milOn = milOn
                ObdSession.milCount = milCount
                ObdSession.lastDtcs = dtcs
                ObdSession.lastPendingDtcs = pending
                notes += "DTC с адаптера"
            } catch (e: Exception) {
                dtcs = ObdSession.lastDtcs
                pending = ObdSession.lastPendingDtcs
                milOn = ObdSession.milOn
                milCount = ObdSession.milCount
                notes += "DTC из кэша (${e.message})"
            }
            try {
                val oem = obd.readPidsGrouped(PsaOemCatalog.OEM_21CB, timeoutMs = 2500)
                val mode01 = obd.readPidsGrouped(PsaOemCatalog.MODE01_CORE, timeoutMs = 1500)
                val found = if (oem.isNotEmpty()) oem + mode01 else mode01
                found.forEach {
                    sensors[it.def.name] = it.value
                    ObdSession.putSensor(it.def.name, it.value, it.def.unit)
                }
                ObdSession.lastFoundSensors = found
                notes += "PSA [${PsaOemCatalog.activeProfileId}]: OEM=${oem.size}, Mode01=${mode01.size}"
            } catch (e: Exception) {
                sensors.putAll(ObdSession.sensorSnapshot())
                notes += "Скан PSA не удался (${e.message}) — кэш (${sensors.size})"
            }
        } else {
            dtcs = ObdSession.lastDtcs
            pending = ObdSession.lastPendingDtcs
            milOn = ObdSession.milOn
            milCount = ObdSession.milCount
            sensors.putAll(ObdSession.sensorSnapshot())
            notes += "Нет подключения — кэш сессии"
        }

        var workLog = ""
        var workLogLabel = ""
        var workLogSessionId: String? = null
        if (includeWorkLog) {
            val loaded = loadWorkLog(null)
            workLog = loaded.first
            workLogLabel = loaded.second
            workLogSessionId = loaded.third
            notes += "Лог: $workLogLabel"
        }
        appendVehicleFuelNote(notes)

        val opts = Options(includeDtcs = true, includeSensors = true, includeWorkLog = includeWorkLog)
        return Pack(
            options = opts,
            dtcs = dtcs,
            pendingDtcs = pending,
            milOn = milOn,
            milCount = milCount,
            sensors = sensors,
            workLog = workLog,
            workLogLabel = workLogLabel,
            preparedAtMs = System.currentTimeMillis(),
            notes = notes,
            workLogSessionId = workLogSessionId
        )
    }

    /**
     * Активный сбор: с адаптера (если подключён) + лог + поездка.
     * Вызывать в фоне.
     */
    fun prepare(
        obd: ObdManager?,
        options: Options,
        workLogSession: WorkLog.SessionInfo?,
        tripSession: TripRecorder.TripInfo? = null,
        frozenWorkLog: Triple<String, String, String?>? = null,
        frozenTrip: Triple<String, String, String?>? = null,
        useSessionCache: Boolean = false
    ): Pack {
        if (!options.any()) throw IllegalStateException("Отметьте хотя бы один источник")
        val notes = mutableListOf<String>()
        var dtcs = emptyList<String>()
        var pending = emptyList<String>()
        var milOn = false
        var milCount = 0
        var sensors = emptyMap<String, Double>()
        var workLog = ""
        var workLogLabel = ""
        val liveAdapter = obd != null && !useSessionCache

        if (options.includeDtcs) {
            if (liveAdapter && obd != null) {
                try {
                    val mil = obd.readMilStatus()
                    milOn = mil.first
                    milCount = mil.second
                    dtcs = obd.readDtcs()
                    pending = obd.readPendingDtcs()
                    ObdSession.milOn = milOn
                    ObdSession.milCount = milCount
                    ObdSession.lastDtcs = dtcs
                    ObdSession.lastPendingDtcs = pending
                    WorkLog.append(
                        "AI-контекст DTC: MIL=${if (milOn) "ON" else "OFF"} " +
                            "count=$milCount stored=$dtcs pending=$pending"
                    )
                    notes += "DTC считаны с адаптера"
                } catch (e: Exception) {
                    dtcs = ObdSession.lastDtcs
                    pending = ObdSession.lastPendingDtcs
                    milOn = ObdSession.milOn
                    milCount = ObdSession.milCount
                    notes += "DTC с адаптера не удалось (${e.message}) — взяты кэш сессии"
                }
            } else {
                dtcs = ObdSession.lastDtcs
                pending = ObdSession.lastPendingDtcs
                milOn = ObdSession.milOn
                milCount = ObdSession.milCount
                notes += when {
                    useSessionCache ->
                        "DTC на момент нажатия: лог пишется, адаптер не читаем повторно"
                    dtcs.isEmpty() && !milOn ->
                        "Нет подключения и сохранённых DTC — сначала подключитесь или откройте экран «Ошибки»"
                    else ->
                        "Нет подключения — DTC из кэша сессии"
                }
            }
        }

        if (options.includeSensors) {
            if (liveAdapter && obd != null) {
                try {
                    val found = obd.scanFoundSensors()
                    ObdSession.lastFoundSensors = found
                    found.forEach { ObdSession.putSensor(it.def.name, it.value, it.def.unit) }
                    sensors = found.associate { it.def.name to it.value }
                    WorkLog.append("AI-контекст датчики: найдено ${found.size}")
                    notes += "Датчики отсканированы с адаптера (${found.size})"
                } catch (e: Exception) {
                    sensors = ObdSession.sensorSnapshot()
                    notes += "Скан датчиков не удался (${e.message}) — кэш сессии (${sensors.size})"
                }
            } else {
                sensors = ObdSession.sensorSnapshot()
                notes += when {
                    useSessionCache ->
                        "Датчики на момент нажатия (${sensors.size}): лог пишется, повторный скан не запускаем"
                    sensors.isEmpty() ->
                        "Нет подключения и показаний — подключитесь или откройте «Датчики»"
                    else ->
                        "Нет подключения — показания из кэша (${sensors.size})"
                }
            }
        }

        var workLogSessionId: String? = null
        if (options.includeWorkLog) {
            val loaded = frozenWorkLog ?: loadWorkLog(workLogSession)
            workLog = truncateLog(loaded.first)
            workLogLabel = loaded.second
            workLogSessionId = loaded.third
            notes += when {
                workLog.isBlank() -> "Лог работы пуст ($workLogLabel)"
                frozenWorkLog != null -> "Лог зафиксирован на момент нажатия: $workLogLabel"
                else -> "Лог работы: $workLogLabel"
            }
        }

        var tripSummary = ""
        var tripLabel = ""
        var tripSessionId: String? = null
        if (options.includeTrip) {
            val loaded = frozenTrip ?: loadTrip(tripSession)
            tripSummary = truncateLog(loaded.first, 4_000)
            tripLabel = loaded.second
            tripSessionId = loaded.third
            notes += when {
                tripSummary.isBlank() -> "Поездка пуста ($tripLabel)"
                frozenTrip != null -> "Поездка зафиксирована: $tripLabel"
                else -> "Поездка: $tripLabel"
            }
        }
        appendVehicleFuelNote(notes)

        return Pack(
            options = options,
            dtcs = dtcs,
            pendingDtcs = pending,
            milOn = milOn,
            milCount = milCount,
            sensors = sensors,
            workLog = workLog,
            workLogLabel = workLogLabel,
            preparedAtMs = System.currentTimeMillis(),
            notes = notes,
            workLogSessionId = workLogSessionId,
            tripSummary = tripSummary,
            tripLabel = tripLabel,
            tripSessionId = tripSessionId
        )
    }

    private fun appendVehicleFuelNote(notes: MutableList<String>) {
        val ctx = ObdApp.instance ?: return
        val v = VehicleProfiles.active(ctx)
        val fuel = v.fuelLabelRu()
        when {
            fuel.isNotBlank() -> notes += "Профиль авто: ${v.label()} · топливо $fuel"
            !v.isEmpty() -> notes += "Профиль авто: ${v.label()} · топливо не указано"
        }
    }

    /** text, label, sessionId */
    fun loadWorkLog(prefer: WorkLog.SessionInfo?): Triple<String, String, String?> {
        val sessions = WorkLog.listSessions()
        val info = prefer ?: sessions.firstOrNull()
            ?: return Triple("", "нет сессий", null)
        val raw = WorkLog.loadSessionText(info)
        val capped = truncateLog(raw, 6_000)
        return Triple(capped, info.label(), info.id)
    }

    /** summary, label, tripId */
    fun loadTrip(prefer: TripRecorder.TripInfo?): Triple<String, String, String?> {
        val trips = TripRecorder.listTrips()
        val info = prefer ?: trips.firstOrNull()
            ?: return Triple("", "нет поездок", null)
        val summary = TripRecorder.buildAiSummary(info, maxChars = 3_500)
        return Triple(summary, info.label(), info.id)
    }

    fun truncateLog(raw: String, maxChars: Int = 6_000): String {
        val t = raw.trim()
        if (t.length <= maxChars) return t
        return "…(начало лога обрезано)…\n" + t.takeLast(maxChars)
    }
}
