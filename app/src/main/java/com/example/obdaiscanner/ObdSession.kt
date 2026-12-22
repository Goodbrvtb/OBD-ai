package com.example.obdaiscanner

import com.example.obdaiscanner.transport.BtClassicTransport

/** Кто сейчас владеет опросом адаптера. */
enum class PollOwner {
    None,
    Sensors,
    Chart
}

/** Общее состояние приложения между экранами меню. */
object ObdSession {
    @Volatile
    var manager: ObdManager? = null
        private set

    @Volatile
    var elmConnected: Boolean = false

    @Volatile
    var ecuLabel: String = "—"

    /** id блока из VehicleCatalog / BrandCatalog (ecm, tcm, abs…). */
    @Volatile
    var moduleId: String = BrandCatalog.DEFAULT_MODULE_ID

    /** id марки (generic, vaz, psa…). */
    @Volatile
    var brandId: String = "generic"

    /** Текущая сессия открыта в универсальном режиме (broadcast 7DF, без профиля марки). */
    @Volatile
    var universalSession: Boolean = false

    @Volatile
    var connLabel: String = "Не подключено"

    @Volatile
    var vin: String? = null

    @Volatile
    var profileLabel: String = "—"

    /** PSA ECU ASCII из 21FE/2180/22F080/22F0FE (EDC17C10, DCM…). */
    @Volatile
    var psaEcuIdentity: String = "—"

    @Volatile
    var pollOwner: PollOwner = PollOwner.None
        private set

    /** Совместимость: идёт ли любой опрос. */
    val polling: Boolean get() = pollOwner != PollOwner.None

    private val pollLock = Any()

    /**
     * Забрать опрос. Если занят другим владельцем — останавливает его (garage UX).
     * @return true если claim успешен.
     */
    fun claimPoll(owner: PollOwner): Boolean {
        if (owner == PollOwner.None) return false
        synchronized(pollLock) {
            pollOwner = owner
            return true
        }
    }

    fun releasePoll(owner: PollOwner) {
        synchronized(pollLock) {
            if (pollOwner == owner) pollOwner = PollOwner.None
        }
    }

    fun isPolling(owner: PollOwner): Boolean = pollOwner == owner

    fun stopAllPolling() {
        synchronized(pollLock) {
            pollOwner = PollOwner.None
        }
    }

    val sensorData: MutableMap<String, Double> = linkedMapOf()

    /** Один замер датчика (для трендов в AI-анализе). */
    data class Sample(val tMs: Long, val value: Double)

    /** Статистика по окну записи датчика. */
    data class SensorStats(
        val name: String,
        val unit: String,
        val count: Int,
        val first: Double,
        val last: Double,
        val min: Double,
        val max: Double,
        val avg: Double,
        val spanSec: Double
    ) {
        val delta: Double get() = last - first
    }

    private val historyLock = Any()
    private val history = LinkedHashMap<String, ArrayDeque<Sample>>()
    private val units = HashMap<String, String>()
    private const val HISTORY_MAX = 240

    /** Записать значение датчика: текущее значение + история для трендов. */
    fun putSensor(name: String, value: Double, unit: String = "") {
        if (!value.isFinite()) return
        synchronized(historyLock) {
            sensorData[name] = value
            if (unit.isNotBlank()) units[name] = unit
            val q = history.getOrPut(name) { ArrayDeque() }
            q.addLast(Sample(System.currentTimeMillis(), value))
            while (q.size > HISTORY_MAX) q.removeFirst()
        }
        TripRecorder.onSensorUpdate(name)
    }

    /** Потокобезопасная копия текущих показаний (без CME при опросе). */
    fun sensorSnapshot(): Map<String, Double> = synchronized(historyLock) {
        LinkedHashMap(sensorData)
    }

    fun clearSensorHistory() {
        synchronized(historyLock) {
            history.clear()
            units.clear()
        }
    }

    /** Снимок статистики по всем датчикам, у которых есть история. */
    fun sensorStats(): Map<String, SensorStats> = synchronized(historyLock) {
        val out = LinkedHashMap<String, SensorStats>()
        history.forEach { (name, q) ->
            if (q.isEmpty()) return@forEach
            var mn = Double.MAX_VALUE
            var mx = -Double.MAX_VALUE
            var sum = 0.0
            q.forEach {
                if (it.value < mn) mn = it.value
                if (it.value > mx) mx = it.value
                sum += it.value
            }
            out[name] = SensorStats(
                name = name,
                unit = units[name].orEmpty(),
                count = q.size,
                first = q.first().value,
                last = q.last().value,
                min = mn,
                max = mx,
                avg = sum / q.size,
                spanSec = (q.last().tMs - q.first().tMs) / 1000.0
            )
        }
        out
    }

    var lastDtcs: List<String> = emptyList()
    var lastPendingDtcs: List<String> = emptyList()
    var lastPermanentDtcs: List<String> = emptyList()
    var milOn: Boolean = false
    var milCount: Int = 0
    var lastFoundSensors: List<ObdManager.SensorReading> = emptyList()

    /** Кандидаты All Sensors после bitmask-discover (без обязательного probe). */
    @Volatile
    var supportedPids: List<PidDef> = emptyList()

    @Volatile
    var sensorsDiscovering: Boolean = false

    /** Какой режим сейчас активен: от него зависит меню AI и источник контекста. */
    fun activeAiMode(): AiMode = when {
        universalSession -> AiMode.UNIVERSAL
        PsaOemCatalog.isPsaSession() -> AiMode.PSA
        else -> AiMode.OBD
    }

    private val aiPreparedByMode = java.util.concurrent.ConcurrentHashMap<AiMode, AiContextPrep.Pack>()
    private val aiReportByMode = java.util.concurrent.ConcurrentHashMap<AiMode, String>()

    fun aiPrepared(mode: AiMode): AiContextPrep.Pack? = aiPreparedByMode[mode]

    fun setAiPrepared(mode: AiMode, pack: AiContextPrep.Pack) {
        aiPreparedByMode[mode] = pack
    }

    fun aiReport(mode: AiMode): String = aiReportByMode[mode].orEmpty()

    fun setAiReport(mode: AiMode, report: String) {
        aiReportByMode[mode] = report
    }

    /** Совместимость со старым API: общий отчёт/контекст относятся к OBD-режиму. */
    var lastAiReport: String
        get() = aiReport(AiMode.OBD)
        set(value) = setAiReport(AiMode.OBD, value)

    /** Сохранить список датчиков после connect/discover (значения ещё могут быть пустыми). */
    fun applySupportedPids(pids: List<PidDef>) {
        supportedPids = pids
        val prevByCmd = lastFoundSensors
            .filter { it.value.isFinite() }
            .associate { it.def.command.uppercase() to it.value }
        lastFoundSensors = pids.map { def ->
            val prev = prevByCmd[def.command.uppercase()]
            ObdManager.SensorReading(def, prev ?: Double.NaN)
        }
    }

    /** Сохранить подтверждённо обнаруженные датчики вместе с их первыми значениями. */
    fun applyFoundSensors(readings: List<ObdManager.SensorReading>) {
        supportedPids = readings.map { it.def }
        lastFoundSensors = readings
        readings.forEach {
            if (it.value.isFinite()) putSensor(it.def.name, it.value, it.def.unit)
        }
    }

    fun clearSupportedSensors() {
        supportedPids = emptyList()
        lastFoundSensors = emptyList()
        sensorsDiscovering = false
        synchronized(historyLock) {
            sensorData.clear()
        }
        clearSensorHistory()
    }

    /** Совместимость: подготовленный контекст OBD-режима (для остальных — aiPrepared(mode)). */
    var aiPreparedContext: AiContextPrep.Pack?
        get() = aiPrepared(AiMode.OBD)
        set(value) {
            if (value == null) aiPreparedByMode.remove(AiMode.OBD) else setAiPrepared(AiMode.OBD, value)
        }

    fun ensureManager(): ObdManager {
        val existing = manager
        if (existing != null) return existing
        val created = ObdManager(BtClassicTransport("00:00:00:00:00:00"))
        manager = created
        return created
    }

    fun requireConnected(): ObdManager {
        val m = ensureManager()
        if (!elmConnected || !m.isConnected) {
            throw IllegalStateException("Сначала подключитесь (меню → Подключение / Демо)")
        }
        return m
    }

    fun markConnected(
        conn: String,
        ecu: String,
        vinValue: String? = vin,
        profileValue: String? = profileLabel,
        moduleIdValue: String? = null,
        brandIdValue: String? = null
    ) {
        if (!moduleIdValue.isNullOrBlank()) moduleId = moduleIdValue
        if (!brandIdValue.isNullOrBlank()) brandId = brandIdValue
        if (elmConnected && WorkLog.hasActiveSession()) {
            connLabel = conn
            ecuLabel = ecu
            WorkLog.updateSessionMeta(ecu = ecu)
            WorkLog.append("Смена блока ЭБУ: $ecu ($moduleId)")
            return
        }
        elmConnected = true
        connLabel = conn
        ecuLabel = ecu
        if (!vinValue.isNullOrBlank()) vin = vinValue
        if (!profileValue.isNullOrBlank()) profileLabel = profileValue
        WorkLog.startSession(conn = conn, ecu = ecu, vin = vin, profile = profileLabel)
    }

    fun markDetect(vinValue: String?, profile: EcuProfile?) {
        vin = vinValue
        profileLabel = profile?.title ?: "—"
        WorkLog.updateSessionMeta(vin = vinValue, profile = profileLabel, ecu = ecuLabel)
        if (profile != null) {
            WorkLog.append("ЭБУ профиль: ${profile.title}" + (vinValue?.let { " · VIN $it" } ?: ""))
        } else if (!vinValue.isNullOrBlank()) {
            WorkLog.append("VIN: $vinValue")
        }
    }

    /**
     * Связь оборвалась mid-session: стоп опроса, флаг ELM, лог.
     * Сокет закрываем best-effort; сессию WorkLog не завершаем полностью —
     * пользователь может переподключиться с Connect.
     */
    fun markLinkLost(reason: String = "Связь с адаптером потеряна") {
        stopAllPolling()
        elmConnected = false
        connLabel = "Связь потеряна"
        sensorsDiscovering = false
        DebugLog.w("ObdSession: $reason")
        WorkLog.append(reason)
        try {
            manager?.disconnect()
        } catch (_: Exception) {
        }
    }

    fun disconnect() {
        stopAllPolling()
        if (TripRecorder.isRecording()) {
            TripRecorder.stop()
        }
        try {
            manager?.clearProfile()
            manager?.disconnect()
        } catch (_: Exception) {
        }
        elmConnected = false
        connLabel = "Не подключено"
        ecuLabel = "—"
        moduleId = BrandCatalog.DEFAULT_MODULE_ID
        brandId = "generic"
        universalSession = false
        vin = null
        profileLabel = "—"
        psaEcuIdentity = "—"
        PsaOemCatalog.resetSession()
        clearSupportedSensors()
        DebugLog.i("ObdSession: отключено")
        WorkLog.endSession()
    }
}
