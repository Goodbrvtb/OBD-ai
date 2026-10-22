package com.example.obdaiscanner

import android.content.Context
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Локальная диагностическая модель OBD (assets/diagnostic_model.json).
 * Взвешивает гипотезы по DTC + сенсорным правилам, считает уверенность %.
 */
class LocalDiagnosticModel(context: Context) {

    data class HypothesisScore(
        val id: String,
        val label: String,
        val score: Double,
        val confidence: Int,
        val checks: List<String>,
        val evidence: List<String>
    )

    data class Result(
        val modelName: String,
        val modelVersion: String,
        val dtcLines: List<String>,
        val sensorLines: List<String>,
        val topHypotheses: List<HypothesisScore>,
        val overallConfidence: Int
    )

    private data class DtcInfo(
        val title: String,
        val severity: Int,
        val causes: List<String>,
        val hypotheses: List<String>
    )

    private data class HypInfo(val label: String, val checks: List<String>)

    /** Расшифровка, выводимая из номера кода. */
    private data class RuleInfo(
        val title: String,
        val severity: Int,
        val causes: List<String>,
        val hypotheses: List<String>
    )

    private data class SensorRule(
        val sensor: String,
        val pids: List<String>,
        val op: String,
        val threshold: Double,
        val rpmMin: Double?,
        val weight: Double,
        val hypotheses: List<String>,
        val message: String
    )

    private val modelName: String
    private val modelVersion: String
    private val dtcs: Map<String, DtcInfo>
    private val hypotheses: Map<String, HypInfo>
    private val sensorRules: List<SensorRule>

    init {
        val raw = context.assets.open(ASSET).bufferedReader().use { it.readText() }
        val root = JSONObject(raw)
        modelName = root.optString("name", "obd-local")
        modelVersion = root.optString("version", "?")

        val dtcMap = mutableMapOf<String, DtcInfo>()
        val dtcObj = root.getJSONObject("dtcs")
        dtcObj.keys().forEach { code ->
            val o = dtcObj.getJSONObject(code)
            dtcMap[code.uppercase()] = DtcInfo(
                title = o.getString("title"),
                severity = o.optInt("severity", 50),
                causes = o.getJSONArray("causes").toStringList(),
                hypotheses = o.getJSONArray("hypotheses").toStringList()
            )
        }
        mergeExtraDtcs(context, dtcMap)
        dtcs = dtcMap

        val hypMap = mutableMapOf<String, HypInfo>()
        val hypObj = root.getJSONObject("hypotheses")
        hypObj.keys().forEach { id ->
            val o = hypObj.getJSONObject(id)
            hypMap[id] = HypInfo(
                label = o.getString("label"),
                checks = o.getJSONArray("checks").toStringList()
            )
        }
        hypotheses = hypMap

        val rules = mutableListOf<SensorRule>()
        val arr = root.getJSONArray("sensor_rules")
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            rules += SensorRule(
                sensor = o.getString("sensor"),
                pids = if (o.has("pids")) o.getJSONArray("pids").toStringList() else emptyList(),
                op = o.getString("op"),
                threshold = o.getDouble("threshold"),
                rpmMin = if (o.has("rpm_min")) o.getDouble("rpm_min") else null,
                weight = o.getDouble("weight"),
                hypotheses = o.getJSONArray("hypotheses").toStringList(),
                message = o.getString("message")
            )
        }
        sensorRules = rules
    }

    /** Расшифровка одного DTC для экрана ошибок. */
    fun describeDtc(codeRaw: String): String {
        val code = codeRaw.uppercase().trim()
        dtcs[code]?.let { return renderDtc(code, it) }
        describeByRule(code)?.let { rule ->
            return buildString {
                append("$code — ${rule.title}\n")
                append("Тяжесть: ${rule.severity}/100\n")
                if (rule.causes.isNotEmpty()) {
                    append("Возможные причины:\n")
                    rule.causes.forEach { append("  • $it\n") }
                }
                if (rule.hypotheses.isNotEmpty()) {
                    append("Связанные гипотезы: ")
                    append(rule.hypotheses.mapNotNull { hypotheses[it]?.label }.joinToString(", "))
                    append("\n")
                }
                append("Расшифровка по структуре кода (SAE J2012); полного описания в базе нет.")
            }.trim()
        }
        val system = systemByCode(code)
        return if (system != null) {
            "$code — $system. Точной расшифровки в локальной базе нет, смотрите каталог DTC / облачный AI."
        } else {
            "$code — код отсутствует в локальной базе. Смотрите каталог DTC / облачный AI."
        }
    }

    private fun renderDtc(code: String, info: DtcInfo): String = buildString {
        append("$code — ${info.title}\n")
        append("Тяжесть: ${info.severity}/100\n")
        append("Возможные причины:\n")
        info.causes.forEach { append("  • $it\n") }
        if (info.hypotheses.isNotEmpty()) {
            append("Связанные гипотезы: ")
            append(info.hypotheses.mapNotNull { hypotheses[it]?.label }.joinToString(", "))
        }
    }.trim()

    /** Короткий заголовок для списка DTC. */
    fun dtcTitle(codeRaw: String): String {
        val code = codeRaw.uppercase().trim()
        dtcs[code]?.let { return it.title }
        describeByRule(code)?.let { return it.title }
        return systemByCode(code)?.let { "нет расшифровки — $it" } ?: UNKNOWN_DTC_TITLE
    }

    fun dtcSeverity(codeRaw: String): Int {
        val code = codeRaw.uppercase().trim()
        dtcs[code]?.let { return it.severity }
        return describeByRule(code)?.severity ?: 0
    }

    private fun getStringFallback(code: String): String = UNKNOWN_DTC_TITLE

    /**
     * Расшифровка по номеру кода — то, что читается однозначно и не требует словаря:
     * пропуски зажигания и цепи форсунок пронумерованы по цилиндрам.
     */
    private fun describeByRule(code: String): RuleInfo? {
        val hex = (if (code.length >= 5 && code[0] == 'P') code.substring(1, 5).toIntOrNull(16) else null)
            ?: return null
        return when (hex) {
            0x0300 -> RuleInfo(
                "Пропуски зажигания: случайные или в нескольких цилиндрах", 75,
                listOf("свечи и катушки", "подсос воздуха", "форсунки", "компрессия", "топливо"),
                listOf("ignition", "compression")
            )
            in 0x0301..0x0312 -> {
                val cylinder = hex - 0x0300
                RuleInfo(
                    "Пропуски зажигания: цилиндр $cylinder", 75,
                    listOf("свеча или катушка цилиндра $cylinder", "форсунка", "компрессия", "подсос у впуска"),
                    listOf("ignition", "compression")
                )
            }
            in 0x0201..0x0212 -> {
                val cylinder = hex - 0x0200
                RuleInfo(
                    "Цепь форсунки цилиндра $cylinder", 70,
                    listOf("форсунка", "проводка и разъём", "ЭБУ"),
                    listOf("fuel_delivery")
                )
            }
            else -> null
        }
    }

    /** Раздел диагностики по префиксу кода — для кодов без описания в словарях. */
    private fun systemByCode(code: String): String? = when {
        code.startsWith("P00") || code.startsWith("P01") -> "топливно-воздушное измерение"
        code.startsWith("P02") -> "топливная система и форсунки"
        code.startsWith("P03") -> "зажигание и пропуски воспламенения"
        code.startsWith("P04") -> "системы снижения токсичности"
        code.startsWith("P05") -> "скорость, холостой ход, питание"
        code.startsWith("P06") -> "электроника ЭБУ"
        code.startsWith("P07") || code.startsWith("P08") || code.startsWith("P09") -> "трансмиссия"
        code.startsWith("P2") || code.startsWith("P3") -> "наддув, впуск, нейтрализация выхлопа"
        code.startsWith("U") -> "сеть и связь блоков"
        code.startsWith("B") -> "кузовное оборудование"
        code.startsWith("C") -> "ходовая часть, тормоза, ABS"
        else -> null
    }


    fun infer(dtcCodes: List<String>, sensors: Map<String, Double>): Result {
        val scores = mutableMapOf<String, Double>()
        val evidence = mutableMapOf<String, MutableList<String>>()
        fun add(id: String, w: Double, note: String) {
            scores[id] = (scores[id] ?: 0.0) + w
            evidence.getOrPut(id) { mutableListOf() }.add(note)
        }

        val dtcLines = mutableListOf<String>()
        if (dtcCodes.isEmpty()) {
            dtcLines += "Сохранённых DTC нет"
        } else {
            dtcCodes.forEach { raw ->
                val code = raw.uppercase().trim()
                val info = dtcs[code]
                if (info != null) {
                    dtcLines += "$code — ${info.title} (тяж. ${info.severity})"
                    dtcLines += "  причины: ${info.causes.joinToString(", ")}"
                    val w = info.severity / info.hypotheses.size.coerceAtLeast(1).toDouble()
                    info.hypotheses.forEach { h -> add(h, w, "DTC $code") }
                } else {
                    val rule = describeByRule(code)
                    if (rule != null) {
                        dtcLines += "$code — ${rule.title} (тяж. ${rule.severity})"
                        if (rule.causes.isNotEmpty()) {
                            dtcLines += "  причины: ${rule.causes.joinToString(", ")}"
                        }
                        val w = rule.severity / rule.hypotheses.size.coerceAtLeast(1).toDouble()
                        rule.hypotheses.forEach { h -> add(h, w, "DTC $code") }
                    } else {
                        // кода нет ни в словаре, ни в правилах — работают префиксные эвристики
                        val system = systemByCode(code)
                        dtcLines += if (system != null) {
                            "$code — нет в модели ($system)"
                        } else {
                            "$code — нет в модели (общий профиль)"
                        }
                        when {
                            code.startsWith("P03") -> add("ignition", 40.0, "DTC $code (пропуски)")
                            code.startsWith("P01") && code >= "P0170" -> add("fuel_trim", 35.0, "DTC $code")
                            code.startsWith("P04") -> add("evap", 30.0, "DTC $code / EVAP-кат")
                            code.startsWith("P05") -> add("charging", 30.0, "DTC $code")
                            else -> add("fuel_trim", 15.0, "DTC $code (неизвестный)")
                        }
                    }
                }
            }
        }

        val sensorLines = mutableListOf<String>()
        val rpm = resolveSensor(sensors, "Обороты двигателя", listOf("010C"))
        sensorRules.forEach { rule ->
            val value = resolveSensor(sensors, rule.sensor, rule.pids)
            val fired = when (rule.op) {
                "lt" -> value != null && value < rule.threshold
                "gt" -> value != null && value > rule.threshold
                "abs_gt" -> value != null && abs(value) > rule.threshold
                "combo_rpm_maf_low" ->
                    value != null && rpm != null &&
                        rpm >= (rule.rpmMin ?: 700.0) && value < rule.threshold
                else -> false
            }
            if (fired && value != null) {
                val msg = rule.message
                    .replace("{value}", "%.1f".format(value))
                sensorLines += msg
                val w = rule.weight / rule.hypotheses.size.coerceAtLeast(1)
                rule.hypotheses.forEach { h -> add(h, w, msg) }
            }
        }
        if (sensorLines.isEmpty() && sensors.isNotEmpty()) {
            sensorLines += "Аномалий по порогам сенсоров не найдено"
        } else if (sensors.isEmpty()) {
            sensorLines += "Нет данных датчиков — сначала нажмите «Датчики»"
        }

        val ranked = scores.entries
            .sortedByDescending { it.value }
            .map { (id, score) ->
                val info = hypotheses[id]
                val conf = confidenceFromScore(score)
                HypothesisScore(
                    id = id,
                    label = info?.label ?: id,
                    score = score,
                    confidence = conf,
                    checks = info?.checks.orEmpty(),
                    evidence = evidence[id].orEmpty().distinct()
                )
            }
            .filter { it.confidence >= 20 }
            .take(5)

        val overall = when {
            ranked.isEmpty() && dtcCodes.isEmpty() && sensorLines.any { it.contains("не найдено") } -> 85
            ranked.isEmpty() -> 20
            else -> ranked.first().confidence
        }

        return Result(
            modelName = modelName,
            modelVersion = modelVersion,
            dtcLines = dtcLines,
            sensorLines = sensorLines,
            topHypotheses = ranked,
            overallConfidence = overall
        )
    }

    fun format(result: Result): String = buildString {
        appendLine("=== AI-анализ (локальная модель ${result.modelName} v${result.modelVersion}) ===")
        appendLine("Уверенность итога: ${result.overallConfidence}%")
        appendLine()
        appendLine("— DTC —")
        result.dtcLines.forEach { appendLine(it) }
        appendLine()
        appendLine("— Датчики —")
        result.sensorLines.forEach { appendLine(it) }
        appendLine()
        if (result.topHypotheses.isEmpty()) {
            appendLine("— Гипотезы —")
            appendLine("Явных гипотез нет. Системы выглядят нормально или данных мало.")
        } else {
            appendLine("— Топ гипотез —")
            result.topHypotheses.forEachIndexed { i, h ->
                appendLine("${i + 1}. ${h.label} — ${h.confidence}%")
                if (h.checks.isNotEmpty()) {
                    appendLine("   проверить: ${h.checks.take(3).joinToString("; ")}")
                }
                if (h.evidence.isNotEmpty()) {
                    appendLine("   признаки: ${h.evidence.take(3).joinToString("; ")}")
                }
            }
        }
        appendLine()
        appendLine("Модель офлайн, не заменяет диагностику мастера.")
    }

    /** Сжатая сводка для промпта LLM (без заголовков и дисклеймера). */
    fun formatForPrompt(result: Result): String = buildString {
        result.dtcLines.filter { it.isNotBlank() && !it.startsWith("Сохранённых DTC нет") }
            .forEach { appendLine(it.trim()) }
        result.sensorLines.filter { !it.contains("Нет данных") && !it.contains("не найдено") }
            .forEach { appendLine("Аномалия: ${it.trim()}") }
        result.topHypotheses.take(4).forEach { h ->
            append("Гипотеза: ${h.label} (${h.confidence}%)")
            if (h.evidence.isNotEmpty()) append(" — ${h.evidence.take(3).joinToString("; ")}")
            appendLine()
        }
        if (isEmpty()) append("Правила аномалий не нашли.")
    }.trim()

    private fun resolveSensor(
        sensors: Map<String, Double>,
        name: String,
        pids: List<String>
    ): Double? {
        sensors[name]?.let { return it }
        // частичное совпадение имени (локализация / сокращения)
        sensors.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.let { return it }
        sensors.entries.firstOrNull {
            it.key.contains(name, ignoreCase = true) || name.contains(it.key, ignoreCase = true)
        }?.value?.let { return it }
        pids.forEach { pid ->
            val defName = VehicleCatalog.findPid(pid)?.name
            if (defName != null) sensors[defName]?.let { return it }
            sensors.entries.firstOrNull { e ->
                e.key.contains(pid, ignoreCase = true)
            }?.value?.let { return it }
        }
        return null
    }

    private fun confidenceFromScore(score: Double): Int {
        // score ~30–90 на одно срабатывание; несколько усиливают
        val pct = 100.0 * (1.0 - 1.0 / (1.0 + score / 55.0))
        return min(95, pct.roundToInt()).coerceAtLeast(0)
    }

    private fun org.json.JSONArray.toStringList(): List<String> =
        (0 until length()).map { getString(it) }

    companion object {
        const val UNKNOWN_DTC_TITLE = "код отсутствует в локальной базе"
        private const val ASSET = "diagnostic_model.json"
        private const val DTC_INDEX = "dtc/index.json"
        private val FALLBACK_DTC_FILES = listOf("dtc/brand_extra.json", "dtc/psa.json", "dtc/psa_oem.json")
    }

    /**
     * Дополняющие словари по списку из dtc/index.json: файлы читаются по порядку,
     * первое совпадение выигрывает — сначала брендовые уточнения, затем общий OBD-II.
     * Новый словарь = строка в индексе, правки кода не нужны.
     */
    private fun mergeExtraDtcs(context: Context, into: MutableMap<String, DtcInfo>) {
        val files = try {
            val raw = context.assets.open(DTC_INDEX).bufferedReader().use { it.readText() }
            val arr = JSONObject(raw).getJSONArray("files")
            (0 until arr.length()).map { arr.getString(it) }
        } catch (e: Exception) {
            DebugLog.w("DTC index: ${e.message}")
            FALLBACK_DTC_FILES
        }
        files.forEach { name ->
            loadDtcFile(context, if (name.startsWith("dtc/")) name else "dtc/$name", into)
        }
    }


    private fun loadDtcFile(context: Context, asset: String, into: MutableMap<String, DtcInfo>) {
        try {
            val raw = context.assets.open(asset).bufferedReader().use { it.readText() }
            val obj = JSONObject(raw)
            obj.keys().forEach { code ->
                val key = code.uppercase()
                if (into.containsKey(key)) return@forEach
                val o = obj.getJSONObject(code)
                into[key] = DtcInfo(
                    title = o.getString("title"),
                    severity = o.optInt("severity", 50),
                    causes = o.getJSONArray("causes").toStringList(),
                    hypotheses = o.getJSONArray("hypotheses").toStringList()
                )
            }
        } catch (e: Exception) {
            DebugLog.w("DTC $asset: ${e.message}")
        }
    }
}
