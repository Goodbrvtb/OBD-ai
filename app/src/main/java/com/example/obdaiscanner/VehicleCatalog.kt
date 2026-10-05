package com.example.obdaiscanner

/**
 * Описание PID / датчика.
 * @param command команда ELM, например "010C", "221155" или PSA "21CB8001"
 * @param decode Mode 01 → "41xx"; Mode 22 → "62xxxx"; Mode 21 slice → hex[hexStart,hexEnd)
 * @param hexStart индекс символа в ответе (без пробелов), для MODE21
 * @param hexEnd конец slice (exclusive), для MODE21
 */
data class PidDef(
    val command: String,
    val name: String,
    val unit: String,
    val bytes: Int = 2,
    val decode: Decode = Decode.MODE01,
    /** Подсказка для UI / AI (DPF, EGR, OEM). */
    val hint: String = "",
    val hexStart: Int = 0,
    val hexEnd: Int = 0,
    val scale: Double = 1.0,
    val offset: Double = 0.0,
    val formula: (List<Int>) -> Double? = { bytes ->
        val a = bytes.getOrElse(0) { 0 }
        val b = bytes.getOrElse(1) { 0 }
        (a * 256 + b).toDouble()
    }
) {
    enum class Decode { MODE01, MODE22, MODE21, RAW }
}

/**
 * Блок автомобиля (ЭБУ) + CAN-заголовок для ELM327 (ISO 15765-4).
 * Адреса типичны для большинства CAN-авто; у ряда марок ABS/SRS могут отличаться.
 */
data class EcuModule(
    val id: String,
    val title: String,
    val description: String,
    /** ATSH — куда слать запрос (пустая = широковещательный 7DF / по умолчанию ELM) */
    val requestHeader: String,
    /** ATCRA — фильтр ответа (опционально) */
    val responseFilter: String? = null,
    val pids: List<PidDef>,
    val supportsMode03Dtc: Boolean = false
)

object VehicleCatalog {

    // --- формулы Mode 01 ---
    private fun u8(bytes: List<Int>) = bytes.getOrElse(0) { 0 }.toDouble()
    private fun temp(bytes: List<Int>) = bytes.getOrElse(0) { 0 } - 40.0
    private fun pct(bytes: List<Int>) = bytes.getOrElse(0) { 0 } * 100.0 / 255.0
    private fun fuelTrim(bytes: List<Int>) = bytes.getOrElse(0) { 0 } * 100.0 / 128.0 - 100.0
    private fun rpm(bytes: List<Int>) =
        (bytes.getOrElse(0) { 0 } * 256 + bytes.getOrElse(1) { 0 }) / 4.0
    private fun maf(bytes: List<Int>) =
        (bytes.getOrElse(0) { 0 } * 256 + bytes.getOrElse(1) { 0 }) / 100.0
    private fun voltage(bytes: List<Int>) =
        (bytes.getOrElse(0) { 0 } * 256 + bytes.getOrElse(1) { 0 }) / 1000.0
    private fun timing(bytes: List<Int>) = bytes.getOrElse(0) { 0 } / 2.0 - 64.0
    private fun u16(bytes: List<Int>) =
        (bytes.getOrElse(0) { 0 } * 256 + bytes.getOrElse(1) { 0 }).toDouble()
    private fun fuelRate(bytes: List<Int>) =
        (bytes.getOrElse(0) { 0 } * 256 + bytes.getOrElse(1) { 0 }) * 0.05
    private fun o2Volt(bytes: List<Int>) = bytes.getOrElse(0) { 0 } / 200.0
    private fun catalyst(bytes: List<Int>) =
        (bytes.getOrElse(0) { 0 } * 256 + bytes.getOrElse(1) { 0 }) / 10.0 - 40.0
    private fun absLoad(bytes: List<Int>) =
        (bytes.getOrElse(0) { 0 } * 256 + bytes.getOrElse(1) { 0 }) * 100.0 / 255.0
    private fun eqRatio(bytes: List<Int>) =
        (bytes.getOrElse(0) { 0 } * 256 + bytes.getOrElse(1) { 0 }) * 2.0 / 65536.0
    private fun dist(bytes: List<Int>) = u16(bytes)
    private fun runtime(bytes: List<Int>) = u16(bytes)

    /** Стандартные датчики двигателя (SAE J1979 Mode 01). */
    val ENGINE_PIDS: List<PidDef> = listOf(
        PidDef("0104", "Расчётная нагрузка", "%", 1, formula = ::pct),
        PidDef("0105", "Темп. охл. жидкости", "°C", 1, formula = ::temp),
        PidDef("0106", "STFT банк 1", "%", 1, formula = ::fuelTrim),
        PidDef("0107", "LTFT банк 1", "%", 1, formula = ::fuelTrim),
        PidDef("0108", "STFT банк 2", "%", 1, formula = ::fuelTrim),
        PidDef("0109", "LTFT банк 2", "%", 1, formula = ::fuelTrim),
        PidDef("010A", "Давление топлива", "кПа", 1) { u8(it) * 3 },
        PidDef("010B", "Абс. давление коллектора (MAP)", "кПа", 1, formula = ::u8),
        PidDef("010C", "Обороты двигателя", "RPM", 2, formula = ::rpm),
        PidDef("010D", "Скорость", "км/ч", 1, formula = ::u8),
        PidDef("010E", "УОЗ", "°", 1, formula = ::timing),
        PidDef("010F", "Темп. всасываемого воздуха", "°C", 1, formula = ::temp),
        PidDef("0110", "MAF (расход воздуха)", "г/с", 2, formula = ::maf),
        PidDef("0111", "Положение дросселя", "%", 1, formula = ::pct),
        PidDef("0114", "ДК банк1 датчик1", "В", 2, formula = ::o2Volt),
        PidDef("0115", "ДК банк1 датчик2", "В", 2, formula = ::o2Volt),
        PidDef("011C", "Стандарт OBD", "", 1, formula = ::u8),
        PidDef("011F", "Время работы двигателя", "сек", 2, formula = ::runtime),
        PidDef("0121", "Дистанция с MIL", "км", 2, formula = ::dist),
        PidDef("012F", "Уровень топлива", "%", 1, formula = ::pct),
        PidDef("0130", "Прогревы с сброса", "", 1, formula = ::u8),
        PidDef("0131", "Дистанция с сброса кодов", "км", 2, formula = ::dist),
        PidDef("0133", "Абс. давление барометра", "кПа", 1, formula = ::u8),
        PidDef("013C", "Темп. катализатора B1S1", "°C", 2, formula = ::catalyst),
        PidDef("0142", "Напряжение бортсети", "В", 2, formula = ::voltage),
        PidDef("0143", "Абс. нагрузка", "%", 2, formula = ::absLoad),
        PidDef("0144", "Коэфф. избытка воздуха", "", 2, formula = ::eqRatio),
        PidDef("0145", "Относит. положение дросселя", "%", 1, formula = ::pct),
        PidDef("0146", "Темп. окружающего воздуха", "°C", 1, formula = ::temp),
        PidDef("0147", "Абс. положение дросселя B", "%", 1, formula = ::pct),
        PidDef("0149", "Положение педали A", "%", 1, formula = ::pct),
        PidDef("014A", "Положение педали B", "%", 1, formula = ::pct),
        PidDef("014C", "Команда дросселя", "%", 1, formula = ::pct),
        PidDef("0151", "Тип топлива", "", 1, formula = ::u8),
        PidDef("015C", "Темп. масла двигателя", "°C", 1, formula = ::temp),
        PidDef("015E", "Расход топлива", "л/ч", 2, formula = ::fuelRate),
    )

    /** Датчики, часто доступные с TCM (часть Mode 01 дублируется с шины). */
    val TCM_PIDS: List<PidDef> = listOf(
        PidDef("010C", "Обороты двигателя", "RPM", 2, formula = ::rpm),
        PidDef("010D", "Скорость автомобиля", "км/ч", 1, formula = ::u8),
        PidDef("0142", "Напряжение бортсети", "В", 2, formula = ::voltage),
        // Типичные Mode 22 (многие авто; NO DATA если не поддерживается)
        PidDef("221101", "Темп. масла АКПП (22)", "°C", 1, PidDef.Decode.MODE22) { temp(it) },
        PidDef("221130", "Передаточное / передача (22)", "", 1, PidDef.Decode.MODE22) { u8(it) },
        PidDef("221E1C", "Давление линии АКПП (22)", "кПа", 2, PidDef.Decode.MODE22) { u16(it) },
    )

    val ABS_PIDS: List<PidDef> = listOf(
        PidDef("010D", "Скорость (с шины)", "км/ч", 1, formula = ::u8),
        PidDef("0142", "Напряжение бортсети", "В", 2, formula = ::voltage),
        PidDef("222B1D", "Скорость колеса FL (22)", "км/ч", 2, PidDef.Decode.MODE22) { u16(it) / 100.0 },
        PidDef("222B1E", "Скорость колеса FR (22)", "км/ч", 2, PidDef.Decode.MODE22) { u16(it) / 100.0 },
        PidDef("222B1F", "Скорость колеса RL (22)", "км/ч", 2, PidDef.Decode.MODE22) { u16(it) / 100.0 },
        PidDef("222B20", "Скорость колеса RR (22)", "км/ч", 2, PidDef.Decode.MODE22) { u16(it) / 100.0 },
    )

    val SRS_PIDS: List<PidDef> = listOf(
        PidDef("0142", "Напряжение бортсети", "В", 2, formula = ::voltage),
        // Диагностика SRS через generic OBD ограничена; Mode 22 зависит от марки
        PidDef("225910", "Статус SRS (22, если есть)", "", 1, PidDef.Decode.MODE22) { u8(it) },
    )

    val BCM_PIDS: List<PidDef> = listOf(
        PidDef("0142", "Напряжение бортсети", "В", 2, formula = ::voltage),
        PidDef("0146", "Темп. окружающего воздуха", "°C", 1, formula = ::temp),
        PidDef("012F", "Уровень топлива", "%", 1, formula = ::pct),
    )

    val HYBRID_PIDS: List<PidDef> = listOf(
        PidDef("010C", "Обороты ДВС", "RPM", 2, formula = ::rpm),
        PidDef("0142", "Напряжение 12В", "В", 2, formula = ::voltage),
        PidDef("015B", "Заряд гибридной АКБ", "%", 1, formula = ::pct),
        PidDef("015C", "Темп. масла ДВС", "°C", 1, formula = ::temp),
        PidDef("220100", "Напряжение HV батареи (22)", "В", 2, PidDef.Decode.MODE22) { u16(it) / 10.0 },
        PidDef("220101", "Ток HV батареи (22)", "А", 2, PidDef.Decode.MODE22) {
            (u16(it) - 32768) / 100.0
        },
    )

    val GATEWAY_PIDS: List<PidDef> = ENGINE_PIDS.take(12)

    val MODULES: List<EcuModule> = listOf(
        EcuModule(
            id = "ecm",
            title = "Двигатель (ECM)",
            description = "Силовой агрегат, Mode 01/03. Заголовок 7E0.",
            requestHeader = "7E0",
            responseFilter = "7E8",
            pids = ENGINE_PIDS,
            supportsMode03Dtc = true
        ),
        EcuModule(
            id = "broadcast",
            title = "Все ЭБУ (broadcast 7DF)",
            description = "Функциональный запрос ко всем блокам. Удобно для стандартных PID.",
            requestHeader = "7DF",
            responseFilter = null,
            pids = ENGINE_PIDS,
            supportsMode03Dtc = true
        ),
        EcuModule(
            id = "tcm",
            title = "АКПП / CVT (TCM)",
            description = "Трансмиссия 7E1. Часть PID — Mode 22 (зависит от марки).",
            requestHeader = "7E1",
            responseFilter = "7E9",
            pids = TCM_PIDS,
            supportsMode03Dtc = true
        ),
        EcuModule(
            id = "abs",
            title = "ABS / ESP",
            description = "Типичный адрес 760 (многие авто). У VW/Toyota/Hyundai может отличаться.",
            requestHeader = "760",
            responseFilter = "768",
            pids = ABS_PIDS,
            supportsMode03Dtc = false
        ),
        EcuModule(
            id = "abs_alt",
            title = "ABS (альт. 7B0)",
            description = "Альтернативный адрес ABS/ESP (Ford/некоторые азиатские).",
            requestHeader = "7B0",
            responseFilter = "7B8",
            pids = ABS_PIDS,
            supportsMode03Dtc = false
        ),
        EcuModule(
            id = "srs",
            title = "Подушки (SRS)",
            description = "Часто 780. Полный доступ у многих марок закрыт / нужен дилерский протокол.",
            requestHeader = "780",
            responseFilter = "788",
            pids = SRS_PIDS,
            supportsMode03Dtc = false
        ),
        EcuModule(
            id = "bcm",
            title = "Кузов (BCM)",
            description = "Типичный 726. Доступные PID сильно зависят от авто.",
            requestHeader = "726",
            responseFilter = "72E",
            pids = BCM_PIDS,
            supportsMode03Dtc = false
        ),
        EcuModule(
            id = "hybrid",
            title = "Гибрид / HV-батарея",
            description = "Часто 7E2/7E3. Mode 22 — OEM-специфика.",
            requestHeader = "7E2",
            responseFilter = "7EA",
            pids = HYBRID_PIDS,
            supportsMode03Dtc = true
        ),
        EcuModule(
            id = "gateway",
            title = "Шлюз / приборка",
            description = "Адрес 720 (часто Gateway). Базовые PID с шины.",
            requestHeader = "720",
            responseFilter = "728",
            pids = GATEWAY_PIDS,
            supportsMode03Dtc = false
        ),
    )

    fun moduleById(id: String): EcuModule =
        MODULES.firstOrNull { it.id == id } ?: MODULES.first()

    /** Наборы PID для JSON vehicles (поле pidSet). */
    fun pidsForSet(pidSet: String): List<PidDef> = when (pidSet.lowercase()) {
        "engine" -> ENGINE_PIDS
        "tcm" -> TCM_PIDS
        "abs" -> ABS_PIDS
        "srs" -> SRS_PIDS
        "bcm" -> BCM_PIDS
        "hybrid" -> HYBRID_PIDS
        "gateway", "engine_basic" -> GATEWAY_PIDS
        else -> ENGINE_PIDS
    }

    /** Обратная совместимость: команда → PidDef из каталога. */
    fun findPid(command: String): PidDef? =
        ENGINE_PIDS.firstOrNull { it.command.equals(command, true) }
            ?: MODULES.asSequence().flatMap { it.pids.asSequence() }
                .firstOrNull { it.command.equals(command, true) }
}
