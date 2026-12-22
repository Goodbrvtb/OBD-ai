package com.example.obdaiscanner

import kotlin.math.abs

/**
 * Общий построитель промптов для облака, MediaPipe (.task) и GGUF.
 * system — роль, правила и формат ответа; user — данные автомобиля с трендами.
 */
object AiPromptBuilder {

    data class Prompt(val system: String, val user: String) {
        /** Для движков без отдельного system-канала. */
        fun merged(): String = system + "\n\n" + user
    }

    /**
     * @param compact true для маленьких локальных моделей (меньше датчиков, короче формат).
     * @param localSummary сжатый вывод локальных правил — как гипотеза для проверки.
     * @param workLog фрагмент лога работы (уже обрезанный).
     * @param workLogLabel подпись сессии лога.
     * @param includeDtcs / includeSensors — галочки источников (если false, блок не пишется).
     */
    fun build(
        dtcs: List<String>,
        sensors: Map<String, Double>,
        localSummary: String = "",
        compact: Boolean = false,
        workLog: String = "",
        workLogLabel: String = "",
        includeDtcs: Boolean = true,
        includeSensors: Boolean = true,
        pendingDtcs: List<String> = ObdSession.lastPendingDtcs,
        permanentDtcs: List<String> = emptyList(),
        milOn: Boolean = ObdSession.milOn,
        milCount: Int = ObdSession.milCount,
        tripSummary: String = "",
        tripLabel: String = ""
    ): Prompt = Prompt(
        system = if (compact) SYSTEM_COMPACT else SYSTEM_FULL,
        user = buildUser(
            dtcs = dtcs,
            sensors = sensors,
            localSummary = localSummary,
            compact = compact,
            workLog = workLog,
            workLogLabel = workLogLabel,
            includeDtcs = includeDtcs,
            includeSensors = includeSensors,
            pendingDtcs = pendingDtcs,
            permanentDtcs = permanentDtcs,
            milOn = milOn,
            milCount = milCount,
            tripSummary = tripSummary,
            tripLabel = tripLabel
        )
    )

    fun buildFromPack(
        pack: AiContextPrep.Pack,
        localSummary: String = "",
        compact: Boolean = false
    ): Prompt = build(
        dtcs = pack.dtcs,
        sensors = pack.sensors,
        localSummary = localSummary,
        compact = compact,
        workLog = if (pack.options.includeWorkLog) {
            truncateForPrompt(pack.workLog, if (compact) 900 else 5_000)
        } else "",
        workLogLabel = pack.workLogLabel,
        includeDtcs = pack.options.includeDtcs,
        includeSensors = pack.options.includeSensors,
        pendingDtcs = pack.pendingDtcs,
        permanentDtcs = pack.permanentDtcs,
        milOn = pack.milOn,
        milCount = pack.milCount,
        tripSummary = if (pack.options.includeTrip) {
            truncateForPrompt(pack.tripSummary, if (compact) 700 else 3_000)
        } else "",
        tripLabel = pack.tripLabel
    )

    private fun buildUser(
        dtcs: List<String>,
        sensors: Map<String, Double>,
        localSummary: String,
        compact: Boolean,
        workLog: String,
        workLogLabel: String,
        includeDtcs: Boolean,
        includeSensors: Boolean,
        pendingDtcs: List<String>,
        permanentDtcs: List<String>,
        milOn: Boolean,
        milCount: Int,
        tripSummary: String,
        tripLabel: String
    ): String = buildString {
        val ctx = ObdApp.instance
        val vehicleProfile = ctx?.let { VehicleProfiles.load(it) }
        val vehicle = vehicleProfile?.forPrompt().orEmpty()
        val fuelRu = vehicleProfile?.fuelLabelRu().orEmpty()
        val vinRaw = ObdSession.vin?.takeIf { it.isNotBlank() }
        val vinShown = if (ctx != null) VehicleProfiles.vinForPrompt(ctx, vinRaw) else vinRaw.orEmpty()
        val profile = ObdSession.profileLabel.takeIf { it.isNotBlank() && it != "—" }
        append("Автомобиль: ")
        if (vehicle.isNotBlank()) append(vehicle).append(" · ")
        append(if (vinShown.isNotBlank()) "VIN $vinShown" else "VIN неизвестен")
        if (vinRaw != null && ctx != null && !VehicleProfiles.sendFullVin(ctx) && vinShown.contains('*')) {
            append(" (полный VIN скрыт)")
        }
        profile?.let { append(" · профиль ЭБУ: ").append(it) }
        append('\n')
        if (fuelRu.isNotBlank()) {
            append("Топливо: ").append(fuelRu).append('\n')
        } else {
            append("Топливо: не указано в профиле\n")
        }
        if (includeSensors) {
            append("Режим при съёмке: ").append(detectMode(sensors)).append('\n')
        }

        if (includeDtcs) {
            append("DTC сохранённые: ").append(dtcs.joinToString(", ").ifEmpty { "нет" }).append('\n')
            if (pendingDtcs.isNotEmpty()) {
                append("DTC ожидающие: ").append(pendingDtcs.joinToString(", ")).append('\n')
            }
            if (permanentDtcs.isNotEmpty()) {
                append("DTC постоянные (0A): ").append(permanentDtcs.joinToString(", ")).append('\n')
            }
            append("MIL (Check Engine): ")
                .append(if (milOn) "горит" else "не горит")
                .append(if (milCount > 0) ", кодов по MIL: $milCount" else "")
                .append('\n')
        } else {
            append("DTC: источник не выбран (не учитывать коды).\n")
        }

        if (includeSensors) {
            val stats = ObdSession.sensorStats()
            val limit = if (compact) 14 else 40
            append("\nДатчики")
            append(if (stats.isNotEmpty()) " (сейчас | min…max | среднее | тренд за окно записи):\n" else ":\n")
            if (sensors.isEmpty()) {
                append("- нет данных\n")
            } else {
                sensors.entries.take(limit).forEach { (name, now) ->
                    append("- ").append(name).append(": ")
                    val st = stats[name]
                    val unit = st?.unit.orEmpty()
                    append(fmt(now)).append(if (unit.isNotBlank()) " $unit" else "")
                    if (st != null && st.count >= 3) {
                        append(" | ").append(fmt(st.min)).append("…").append(fmt(st.max))
                        append(" | ср. ").append(fmt(st.avg))
                        append(" | ").append(trend(st))
                        if (!compact) append(" (n=${st.count})")
                    }
                    append('\n')
                }
                if (sensors.size > limit) append("(ещё ${sensors.size - limit} датчиков опущено)\n")
            }
        } else {
            append("\nДатчики: источник не выбран.\n")
        }

        if (workLog.isNotBlank()) {
            append("\nЛог работы")
            if (workLogLabel.isNotBlank()) append(" («").append(workLogLabel).append("»)")
            append(":\n")
            append(workLog.trim()).append('\n')
        }

        if (tripSummary.isNotBlank()) {
            append("\nПоездка CSV+GPS")
            if (tripLabel.isNotBlank()) append(" («").append(tripLabel).append("»)")
            append(":\n")
            append(tripSummary.trim()).append('\n')
        }

        val sum = localSummary.trim()
        if (sum.isNotEmpty()) {
            append("\nПредварительный разбор правил (гипотеза — проверь по данным выше):\n")
            append(sum.take(if (compact) 700 else 1600)).append('\n')
        }

        val dtcForHint = if (includeDtcs) dtcs else emptyList()
        val sensorsForHint = if (includeSensors) sensors else emptyMap()
        val fuelType = vehicleProfile?.fuelType.orEmpty()
        val hint = listOf(
            DiagnosticHints.forFuelType(fuelType),
            DiagnosticHints.forDtcs(dtcForHint),
            DiagnosticHints.forSensors(sensorsForHint)
        ).firstOrNull { it.isNotBlank() }.orEmpty()
        if (hint.isNotBlank() && !compact) append('\n').append(hint).append('\n')

        append("\nСделай разбор по заданному формату.")
    }

    private fun truncateForPrompt(raw: String, max: Int): String {
        val t = raw.trim()
        if (t.length <= max) return t
        return "…(обрезано)…\n" + t.takeLast(max)
    }

    // ---------- тренды / режим ----------

    private fun trend(st: ObdSession.SensorStats): String {
        if (st.spanSec < 5.0) return "окно <5с"
        val range = (st.max - st.min)
        val scale = maxOf(abs(st.avg), range, 1e-6)
        val rel = st.delta / scale
        return when {
            range < maxOf(abs(st.avg) * 0.03, 0.2) -> "стабильно"
            rel > 0.15 -> "рост ${signed(st.delta)} за ${st.spanSec.toInt()}с"
            rel < -0.15 -> "падение ${signed(st.delta)} за ${st.spanSec.toInt()}с"
            range / scale > 0.5 -> "скачет (размах ${fmt(range)})"
            else -> "почти без изменений"
        }
    }

    internal fun detectMode(sensors: Map<String, Double>): String {
        val rpm = sensors.entries.firstOrNull { it.key.startsWith("Обороты", ignoreCase = true) }?.value
        val speed = sensors.entries.firstOrNull {
            it.key.startsWith("Скорость", ignoreCase = true) && !it.key.contains("колеса", ignoreCase = true)
        }?.value
        val coolant = sensors.entries.firstOrNull {
            it.key.contains("охлажд", ignoreCase = true) || it.key.contains("ОЖ")
        }?.value
        val base = when {
            rpm == null -> "неизвестен (нет оборотов)"
            rpm < 100 -> "двигатель заглушен"
            speed != null && speed < 1 && rpm < 1100 -> "холостой ход"
            speed != null && speed < 1 -> "стоит, повышенные обороты (${rpm.toInt()})"
            speed != null && speed < 60 -> "движение по городу (${speed.toInt()} км/ч)"
            speed != null -> "движение на трассе (${speed.toInt()} км/ч)"
            else -> "обороты ${rpm.toInt()}, скорость неизвестна"
        }
        return if (coolant != null && coolant < 60) "$base, двигатель ещё холодный (ОЖ ${coolant.toInt()}°)" else base
    }

    private fun fmt(v: Double): String = when {
        abs(v) >= 1000 -> "%.0f".format(v)
        abs(v) >= 100 -> "%.1f".format(v)
        else -> "%.2f".format(v)
    }

    private fun signed(v: Double): String = (if (v >= 0) "+" else "") + fmt(v)

    // ---------- system-промпты ----------

    private val SYSTEM_FULL = """
Ты — опытный автодиагност (OBD-II/UDS, бензин и дизель, турбо, DPF/сажевый фильтр, EGR). Анализируешь данные сканера для владельца автомобиля. Отвечай по-русски.

Правила:
- Опирайся ТОЛЬКО на присланные данные. Если данных мало — прямо скажи и перечисли, что снять дополнительно. Не выдумывай значения и коды.
- Учитывай поле «Топливо» из профиля: для дизеля — DPF/сажевый фильтр, EGR, аддитив PSA; для бензина — лямбда, катализатор, топливные коррекции. Не путай дизельные и бензиновые сценарии.
- Смотри на тренды (min/max/среднее, рост/падение), а не только на текущее значение; учитывай режим работы (холодный пуск, холостой ход, нагрузка).
- «Предварительный разбор правил» — это гипотеза: подтверди или опровергни её данными.
- Ранжируй причины по вероятности, а проверки — от дешёвых и простых к дорогим.
- Безопасность: при признаках опасной неисправности (тормоза, SRS, перегрев, давление масла, пропуски при мигающем MIL) прямо скажи не ехать. Не советуй отключать или удалять сажевый фильтр/DPF, EGR, катализатор, SRS, ABS.

Формат ответа (строго, Markdown без таблиц, коротко):
**Итог:** 1–2 предложения.
**Что видно в данных:** 3–6 пунктов с числами и трендами.
**Вероятные причины:** нумерованный список; у каждой — вероятность в % и почему.
**Что проверить по порядку:** конкретные шаги (что измерить, какая норма).
**Срочность:** низкая / средняя / высокая — и можно ли ехать дальше.
**Чего не хватает:** какие PID или условия снять для уточнения (или «достаточно данных»).
""".trimIndent()

    private val SYSTEM_COMPACT = """
Ты автодиагност OBD-II. Отвечай по-русски, коротко, только по присланным данным, ничего не выдумывай. Учитывай поле «Топливо» (дизель≠бензин), тренды и режим. Не советуй отключать сажевый фильтр/DPF/EGR/катализатор/SRS/ABS. При опасных признаках скажи не ехать.

Формат:
Итог: 1 предложение.
Причины: 2–4 пункта с вероятностью в %.
Проверить: 3–5 шагов от простого к сложному.
Срочность: низкая/средняя/высокая; можно ли ехать.
""".trimIndent()
}

/** Очистка ответов моделей (reasoning-теги Qwen3/DeepSeek и т.п.). */
object AiText {
    private val THINK = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)

    fun clean(raw: String): String {
        var t = THINK.replace(raw, "")
        val open = t.indexOf("<think>", ignoreCase = true)
        if (open >= 0) t = t.substring(0, open) // обрезанный reasoning без ответа
        return t.trim()
    }
}
