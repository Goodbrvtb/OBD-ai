package com.example.obdaiscanner

/**
 * Краткие доменные подсказки (DPF / сажевый фильтр, EGR) для промптов AI и локальных правил.
 * Не привязаны к проприетарным картам команд сторонних приложений.
 */
object DiagnosticHints {

    val DPF_EGR_BLOCK = """
Контекст дизель / сажевый фильтр (DPF) / EGR (если релевантно по кодам или датчикам):
- ΔP сажевого фильтра растёт при засорении; сравнивайте с пробегом после регенерации.
- Счётчик сажи / золы: высокая зола после многих регенераций → часто нужна замена/чистка фильтра.
- Аддитив (PSA): низкий уровень → дозаправка жидкости и сброс счётчика у дилера/спец.ПО.
- Регенерация: кратковременный рост температуры выхлопа и расхода; частые неудачные регены → короткие поездки, EGR, датчики давления/температуры.
- EGR: нагар, заклинивание клапана, ошибки потока (P0401/P0402) — чистка каналов и проверка привода.
- Не путать с катализатором бензина (P0420): у дизеля смотрите DPF/датчик дифференциального давления.
""".trimIndent()

    fun forSensors(sensors: Map<String, Double>): String {
        val names = sensors.keys.joinToString(" ").lowercase()
        val needDpf = names.contains("dpf") || names.contains("саж") || names.contains("фильтр") ||
            names.contains("реген") || names.contains("зола") || names.contains("аддитив") ||
            names.contains("egr") || names.contains("выхлоп")
        return if (needDpf) DPF_EGR_BLOCK else ""
    }

    fun forDtcs(dtcs: List<String>): String {
        val up = dtcs.map { it.uppercase() }
        val dpfLike = up.any {
            it.startsWith("P24") || it.startsWith("P20") || it == "P242F" ||
                it == "P2452" || it == "P2453" || it == "P2454" || it == "P2463" ||
                it == "P2002" || it.startsWith("P040")
        }
        return if (dpfLike) DPF_EGR_BLOCK else ""
    }

    /** Дизель из профиля пользователя → блок DPF/EGR даже без соответствующих PID/DTC. */
    fun forFuelType(fuelType: String): String =
        if (VehicleProfile.normalizeFuelType(fuelType) == VehicleProfile.FUEL_DIESEL) DPF_EGR_BLOCK
        else ""

    fun appendToPrompt(base: StringBuilder, dtcs: List<String>, sensors: Map<String, Double>) {
        val fuel = ObdApp.instance?.let { VehicleProfiles.active(it).fuelType }.orEmpty()
        val block = listOf(forFuelType(fuel), forDtcs(dtcs), forSensors(sensors))
            .firstOrNull { it.isNotBlank() }.orEmpty()
        if (block.isNotBlank()) {
            base.append('\n').append(block).append('\n')
        }
        ObdApp.instance?.let { VehicleProfiles.active(it) }?.fuelLabelRu()?.takeIf { it.isNotBlank() }?.let {
            base.append("Топливо (профиль): ").append(it).append('\n')
        }
        ObdSession.profileLabel.takeIf { it.isNotBlank() && it != "—" }?.let {
            base.append("Профиль ЭБУ: ").append(it).append('\n')
        }
        ObdSession.vin.takeIf { !it.isNullOrBlank() }?.let {
            base.append("VIN: ").append(it).append('\n')
        }
    }
}
