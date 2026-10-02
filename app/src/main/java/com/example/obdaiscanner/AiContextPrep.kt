package com.example.obdaiscanner

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Подготовка и снимок контекста для AI: DTC, датчики, лог работы — по отдельности или вместе.
 */
object AiContextPrep {

    data class Options(
        val includeDtcs: Boolean,
        val includeSensors: Boolean,
        val includeWorkLog: Boolean
    ) {
        fun any(): Boolean = includeDtcs || includeSensors || includeWorkLog
        fun label(): String = buildList {
            if (includeDtcs) add("DTC")
            if (includeSensors) add("датчики")
            if (includeWorkLog) add("лог")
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
        val notes: List<String>
    ) {
        fun summary(): String {
            val df = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            return buildString {
                append("Собрано в ").append(df.format(Date(preparedAtMs)))
                append(" · ").append(options.label()).append('\n')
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
                if (notes.isNotEmpty()) {
                    append("Заметки:\n")
                    notes.forEach { append("• ").append(it).append('\n') }
                }
            }.trim()
        }
    }

    /**
     * Срез для запуска анализа с учётом текущих галочек.
     * Берёт свежий pack, если он есть, иначе — данные из сессии / лога на лету.
     */
    fun sliceForAnalysis(options: Options, prepared: Pack?, workLogSession: WorkLog.SessionInfo?): Pack {
        val base = prepared ?: Pack(
            options = options,
            dtcs = ObdSession.lastDtcs,
            pendingDtcs = ObdSession.lastPendingDtcs,
            milOn = ObdSession.milOn,
            milCount = ObdSession.milCount,
            sensors = ObdSession.sensorData.toMap(),
            workLog = "",
            workLogLabel = "",
            preparedAtMs = System.currentTimeMillis(),
            notes = listOf("Контекст не готовили — взяты текущие данные сессии")
        )
        val logText: String
        val logLabel: String
        if (options.includeWorkLog) {
            if (prepared != null && prepared.options.includeWorkLog && prepared.workLog.isNotBlank() &&
                (workLogSession == null || prepared.workLogLabel.contains(workLogSession.id))
            ) {
                logText = prepared.workLog
                logLabel = prepared.workLogLabel
            } else {
                val (t, l) = loadWorkLog(workLogSession)
                logText = t
                logLabel = l
            }
        } else {
            logText = ""
            logLabel = ""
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
                } else ObdSession.sensorData.toMap()
            } else emptyMap(),
            workLog = logText,
            workLogLabel = logLabel,
            preparedAtMs = prepared?.preparedAtMs ?: System.currentTimeMillis(),
            notes = base.notes
        )
    }

    /**
     * Активный сбор: с адаптера (если подключён) + лог.
     * Вызывать в фоне.
     */
    fun prepare(
        obd: ObdManager?,
        options: Options,
        workLogSession: WorkLog.SessionInfo?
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

        if (options.includeDtcs) {
            if (obd != null) {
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
                notes += if (dtcs.isEmpty() && !milOn) {
                    "Нет подключения и сохранённых DTC — сначала подключитесь или откройте экран «Ошибки»"
                } else {
                    "Нет подключения — DTC из кэша сессии"
                }
            }
        }

        if (options.includeSensors) {
            if (obd != null) {
                try {
                    val found = obd.scanFoundSensors()
                    ObdSession.lastFoundSensors = found
                    found.forEach { ObdSession.putSensor(it.def.name, it.value, it.def.unit) }
                    sensors = found.associate { it.def.name to it.value }
                    WorkLog.append("AI-контекст датчики: найдено ${found.size}")
                    notes += "Датчики отсканированы с адаптера (${found.size})"
                } catch (e: Exception) {
                    sensors = ObdSession.sensorData.toMap()
                    notes += "Скан датчиков не удался (${e.message}) — кэш сессии (${sensors.size})"
                }
            } else {
                sensors = ObdSession.sensorData.toMap()
                notes += if (sensors.isEmpty()) {
                    "Нет подключения и показаний — подключитесь или откройте «Датчики»"
                } else {
                    "Нет подключения — показания из кэша (${sensors.size})"
                }
            }
        }

        if (options.includeWorkLog) {
            val (text, label) = loadWorkLog(workLogSession)
            workLog = text
            workLogLabel = label
            notes += if (text.isBlank()) "Лог работы пуст ($label)" else "Лог работы: $label"
        }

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
            notes = notes
        )
    }

    fun loadWorkLog(prefer: WorkLog.SessionInfo?): Pair<String, String> {
        val sessions = WorkLog.listSessions()
        val info = prefer ?: sessions.firstOrNull()
            ?: return "" to "нет сессий"
        val raw = WorkLog.loadSessionText(info)
        val capped = truncateLog(raw)
        return capped to info.label()
    }

    fun truncateLog(raw: String, maxChars: Int = 8_000): String {
        val t = raw.trim()
        if (t.length <= maxChars) return t
        // берём хвост — обычно там свежие события
        return "…(начало лога обрезано)…\n" + t.takeLast(maxChars)
    }
}
