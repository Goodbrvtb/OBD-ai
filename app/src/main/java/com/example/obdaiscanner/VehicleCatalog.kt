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
    /**
     * Датчик не проверен на реальном авто (OEM-кандидат): UI помечает его предупреждением,
     * а в контекст AI уходит пометка «не проверено».
     */
    val candidate: Boolean = false,
    val hexStart: Int = 0,
    val hexEnd: Int = 0,
    val scale: Double = 1.0,
    val offset: Double = 0.0,
    /** Формула расширенного PID (`Equation` из CSV-набора): при её наличии читается весь payload. */
    val expr: String = "",
    /** ATSH конкретной строки набора PID (пусто — заголовок блока/профиля). */
    val pidHeader: String = "",
    /** id набора PID, из которого пришёл PID (пусто — штатный каталог). */
    val pidSetId: String = "",
    val formula: (List<Int>) -> Double? = { bytes ->
        val a = bytes.getOrElse(0) { 0 }
        val b = bytes.getOrElse(1) { 0 }
        (a * 256 + b).toDouble()
    }
) {
    enum class Decode { MODE01, MODE22, MODE21, RAW }

    /** PID импортирован из набора расширенных PID: читается целым payload по своей формуле. */
    val fromPidSet: Boolean get() = expr.isNotBlank() && pidSetId.isNotBlank()

    /** Ключ уникальности набора: одна команда может давать несколько датчиков. */
    fun key(): String = "${command.uppercase()}|${name.lowercase()}"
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

    // --- дополнительные формулы Mode 01 ---
    private fun b(bytes: List<Int>, i: Int) = bytes.getOrElse(i) { 0 } and 0xFF
    private fun s16(bytes: List<Int>) = ((b(bytes, 0) shl 8) or b(bytes, 1)).toShort().toInt().toDouble()
    private fun u32(bytes: List<Int>) = (
        (b(bytes, 0).toLong() shl 24) or (b(bytes, 1).toLong() shl 16) or
            (b(bytes, 2).toLong() shl 8) or b(bytes, 3).toLong()
        ).toDouble()

    private fun bitCount(v: Int) = Integer.bitCount(v).toDouble()

    /** PID 0101: байт A, бит 7 — лампа MIL. */
    private fun milLamp(bytes: List<Int>) = ((b(bytes, 0) and 0x80) ushr 7).toDouble()

    /** PID 0101: байт A, биты 0–6 — число кодов в памяти. */
    private fun milCount(bytes: List<Int>) = (b(bytes, 0) and 0x7F).toDouble()

    /** PID 0113/011D: сколько ДК заявлено в банке (полубайт бит). */
    private fun bankO2(bytes: List<Int>, byteIdx: Int, high: Boolean): Double {
        val v = b(bytes, byteIdx)
        return bitCount(if (high) (v ushr 4) and 0x0F else v and 0x0F)
    }

    /** 0x14–0x1B: байт B — топливная коррекция по этому ДК (A/1.28−100). */
    private fun o2Trim(bytes: List<Int>) = b(bytes, 1) * 100.0 / 128.0 - 100.0

    /** 0x24–0x2B / 0x34–0x3B: λ = пара байт / 32768. */
    private fun lambda(bytes: List<Int>) = u16(bytes) / 32768.0

    /** Проценты крутящего момента: A − 125. */
    private fun torquePct(bytes: List<Int>) = b(bytes, 0) - 125.0

    /** 0x64: пять точек кривой момента, каждая байт − 125 %. */
    private fun torqueAt(bytes: List<Int>, i: Int) = b(bytes, i) - 125.0

    /** 0x66: расход одного из двух MAF-датчиков — пара байт / 32 г/с. */
    private fun mafSensor(bytes: List<Int>, i: Int) = ((b(bytes, i) shl 8) or b(bytes, i + 1)) / 32.0

    private fun evapPa(bytes: List<Int>) = s16(bytes) / 4.0
    private fun railRelKpa(bytes: List<Int>) = u16(bytes) * 0.079
    private fun railAbsKpa(bytes: List<Int>) = u16(bytes) * 10.0
    private fun odometerKm(bytes: List<Int>) = u32(bytes) / 10.0

    /** Угол впрыска 0x5D: (256A+B)/128 − 210°. */
    private fun injectionTiming(bytes: List<Int>) = u16(bytes) / 128.0 - 210.0

    /** Стандартные датчики двигателя (SAE J1979 / ISO 15031-5, Mode 01). */
    val ENGINE_PIDS: List<PidDef> = listOf(
        // — состояние и ошибки —
        PidDef("0101", "MIL (Check Engine)", "", 1, hint = "PID 0101, бит 7") { milLamp(it) },
        PidDef("0101", "Ошибок в памяти", "шт.", 1, hint = "PID 0101, биты 0–6") { milCount(it) },
        PidDef("0103", "Топливная система 1 (статус)", "", 2,
            hint = "0=двигатель заглушен, 1=OL холодный, 2=CL (ДК), 4=OL отсечка, 8=OL неисправность, 16=CL с ошибкой") { u8(it) },
        PidDef("0103", "Топливная система 2 (статус)", "", 2) { b(it, 1).toDouble() },

        // — базовые параметры —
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

        // — вторичный воздух и кислородные датчики —
        PidDef("0112", "Подача вторичного воздуха", "", 1,
            hint = "1=до катализатора, 2=после, 4=атмосфера/выкл, 8=насос включён для теста") { u8(it) },
        // Порядок банков в полубайтах — по SAE J1979 (банк 1 = младший полубайт); на части ЭБУ
        // порядок обратный, поэтому проверяем по числу заявленных датчиков.
        PidDef("0113", "ДК банк 1 (заявлено)", "шт.", 1,
            hint = "Младший полубайт байта A") { bankO2(it, 0, high = false) },
        PidDef("0113", "ДК банк 2 (заявлено)", "шт.", 1,
            hint = "Старший полубайт байта A") { bankO2(it, 0, high = true) },
        PidDef("0114", "ДК B1S1 (напряжение)", "В", 2, formula = ::o2Volt),
        PidDef("0114", "ДК B1S1 (STFT)", "%", 2, formula = ::o2Trim),
        PidDef("0115", "ДК B1S2 (напряжение)", "В", 2, formula = ::o2Volt),
        PidDef("0115", "ДК B1S2 (STFT)", "%", 2, formula = ::o2Trim),
        PidDef("0116", "ДК B1S3 (напряжение)", "В", 2, formula = ::o2Volt),
        PidDef("0116", "ДК B1S3 (STFT)", "%", 2, formula = ::o2Trim),
        PidDef("0117", "ДК B1S4 (напряжение)", "В", 2, formula = ::o2Volt),
        PidDef("0117", "ДК B1S4 (STFT)", "%", 2, formula = ::o2Trim),
        PidDef("0118", "ДК B2S1 (напряжение)", "В", 2, formula = ::o2Volt),
        PidDef("0118", "ДК B2S1 (STFT)", "%", 2, formula = ::o2Trim),
        PidDef("0119", "ДК B2S2 (напряжение)", "В", 2, formula = ::o2Volt),
        PidDef("0119", "ДК B2S2 (STFT)", "%", 2, formula = ::o2Trim),
        PidDef("011A", "ДК B2S3 (напряжение)", "В", 2, formula = ::o2Volt),
        PidDef("011A", "ДК B2S3 (STFT)", "%", 2, formula = ::o2Trim),
        PidDef("011B", "ДК B2S4 (напряжение)", "В", 2, formula = ::o2Volt),
        PidDef("011B", "ДК B2S4 (STFT)", "%", 2, formula = ::o2Trim),
        PidDef("011C", "Стандарт OBD", "", 1,
            hint = "1=OBD-II (CARB), 2=OBD (EPA), 3=OBD+OBD-II, 5=не соответствует, 6=EOBD, 10=JOBD, 21=WWH OBD") { u8(it) },
        PidDef("011D", "ДК банк 3 (заявлено)", "шт.", 2,
            hint = "Байт B, младший полубайт") { bankO2(it, 1, high = false) },
        PidDef("011D", "ДК банк 4 (заявлено)", "шт.", 3,
            hint = "Байт C, младший полубайт") { bankO2(it, 2, high = false) },
        PidDef("011E", "PTO активно", "", 1,
            hint = "Бит A0 по SAE; часть ЭБУ отдаёт признак в A7") { (b(it, 0) and 0x01).toDouble() },

        // — нормы, ресурс, дистанции —
        PidDef("011F", "Время работы двигателя", "сек", 2, formula = ::runtime),
        PidDef("0121", "Дистанция с MIL", "км", 2, formula = ::dist),
        PidDef("0130", "Прогревы с сброса", "шт.", 1, formula = ::u8),
        PidDef("0131", "Дистанция с сброса кодов", "км", 2, formula = ::dist),
        PidDef("0133", "Абс. давление барометра", "кПа", 1, formula = ::u8),

        // — топливная рампа, EGR, EVAP —
        PidDef("0122", "Давление в рампе (отн. коллектора)", "кПа", 2) { railRelKpa(it) },
        PidDef("0123", "Давление в рампе (дизель, манометр)", "кПа", 2) { railAbsKpa(it) },
        PidDef("012C", "EGR (команда)", "%", 1, formula = ::pct),
        PidDef("012D", "EGR (ошибка)", "%", 1, formula = ::fuelTrim),
        PidDef("012E", "Продувка адсорбера (команда)", "%", 1, formula = ::pct),
        PidDef("012F", "Уровень топлива", "%", 1, formula = ::pct),
        PidDef("0132", "Давление паров (EVAP)", "Па", 2) { evapPa(it) },

        // — широкополосные ДК (λ) —
        PidDef("0124", "ДК B1S1 (λ)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("0125", "ДК B1S2 (λ)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("0126", "ДК B1S3 (λ)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("0127", "ДК B1S4 (λ)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("0128", "ДК B2S1 (λ)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("0129", "ДК B2S2 (λ)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("012A", "ДК B2S3 (λ)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("012B", "ДК B2S4 (λ)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("0134", "ДК B1S1 (λ, ток)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("0135", "ДК B1S2 (λ, ток)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("0136", "ДК B1S3 (λ, ток)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("0137", "ДК B1S4 (λ, ток)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("0138", "ДК B2S1 (λ, ток)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("0139", "ДК B2S2 (λ, ток)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("013A", "ДК B2S3 (λ, ток)", "", 2, hint = "широкополосный ДК") { lambda(it) },
        PidDef("013B", "ДК B2S4 (λ, ток)", "", 2, hint = "широкополосный ДК") { lambda(it) },

        // — катализаторы —
        PidDef("013C", "Темп. катализатора B1S1", "°C", 2, formula = ::catalyst),
        PidDef("013D", "Темп. катализатора B1S2", "°C", 2, formula = ::catalyst),
        PidDef("013E", "Темп. катализатора B2S1", "°C", 2, formula = ::catalyst),
        PidDef("013F", "Темп. катализатора B2S2", "°C", 2, formula = ::catalyst),

        // — блок 0x40–0x4E —
        PidDef("0142", "Напряжение бортсети", "В", 2, formula = ::voltage),
        PidDef("0143", "Абс. нагрузка", "%", 2, formula = ::absLoad),
        PidDef("0144", "Коэфф. избытка воздуха", "", 2, formula = ::eqRatio),
        PidDef("0145", "Относит. положение дросселя", "%", 1, formula = ::pct),
        PidDef("0146", "Темп. окружающего воздуха", "°C", 1, formula = ::temp),
        PidDef("0147", "Абс. положение дросселя B", "%", 1, formula = ::pct),
        PidDef("0148", "Абс. положение дросселя C", "%", 1, formula = ::pct),
        PidDef("0149", "Положение педали D", "%", 1, formula = ::pct),
        PidDef("014A", "Положение педали E", "%", 1, formula = ::pct),
        PidDef("014B", "Положение педали F", "%", 1, formula = ::pct),
        PidDef("014C", "Команда дросселя", "%", 1, formula = ::pct),
        PidDef("014D", "Время с MIL", "мин", 2, formula = ::runtime),
        PidDef("014E", "Время с сброса кодов", "мин", 2, formula = ::runtime),

        // — блок 0x50–0x5F —
        PidDef("0150", "Макс. расход воздуха (MAF)", "г/с", 1) { u8(it) * 10 },
        PidDef("0151", "Тип топлива", "", 1,
            hint = "1=бензин, 4=дизель, 9=bifuel бензин, 17=гибрид бензин, 19=гибрид дизель") { u8(it) },
        PidDef("0152", "Этанол в топливе", "%", 1, formula = ::pct),
        PidDef("0159", "Давление в рампе (абс., дизель/GDI)", "кПа", 2) { railAbsKpa(it) },
        PidDef("015A", "Педаль (относит.)", "%", 1, formula = ::pct),
        PidDef("015B", "Заряд HV-батареи", "%", 1, formula = ::pct),
        PidDef("015C", "Темп. масла двигателя", "°C", 1, formula = ::temp),
        PidDef("015D", "Угол впрыска", "°", 2) { injectionTiming(it) },
        PidDef("015E", "Расход топлива", "л/ч", 2, formula = ::fuelRate),
        // Энумерация 0x5F в открытых источниках не подтверждена — отдаём как есть, без трактовки
        PidDef("015F", "Эко-норма (требования)", "", 1, hint = "код требований по J1979 (enum)") { u8(it) },

        // — блок 0x60–0x64: крутящий момент —
        PidDef("0161", "Момент: запрос водителя", "%", 1) { torquePct(it) },
        PidDef("0162", "Момент: фактический", "%", 1) { torquePct(it) },
        PidDef("0163", "Опорный момент двигателя", "Н·м", 2, formula = ::u16),
        PidDef("0164", "Момент: холостой ход", "%", 5) { torqueAt(it, 0) },
        PidDef("0164", "Момент: точка 1", "%", 5) { torqueAt(it, 1) },
        PidDef("0164", "Момент: точка 2", "%", 5) { torqueAt(it, 2) },
        PidDef("0164", "Момент: точка 3", "%", 5) { torqueAt(it, 3) },
        PidDef("0164", "Момент: точка 4", "%", 5) { torqueAt(it, 4) },

        // — блок 0x66–0x68: дублирующие датчики (ответ до 7 байт, один кадр) —
        PidDef("0166", "MAF датчик A", "г/с", 5, hint = "байты B,C / 32") { mafSensor(it, 1) },
        PidDef("0166", "MAF датчик B", "г/с", 5, hint = "байты D,E / 32") { mafSensor(it, 3) },
        PidDef("0167", "Датчик ОЖ 1", "°C", 3, hint = "байт B − 40") { temp(it.drop(1)) },
        PidDef("0167", "Датчик ОЖ 2", "°C", 3, hint = "байт C − 40") { temp(it.drop(2)) },
        PidDef("0168", "Датчик темп. впуска 1", "°C", 3, hint = "байт B − 40") { temp(it.drop(1)) },
        PidDef("0168", "Датчик темп. впуска 2", "°C", 3, hint = "байт C − 40") { temp(it.drop(2)) },

        // 0x69–0x7F (EGR, наддув, турбина, DPF, NOx, EGT) в каталог не заведены:
        // в открытых источниках нет их байтового формата, а ответы длиннее 7 байт
        // требуют сборки ISO-TP, которой у нас нет. Расшифровка требует проверки на дизеле.

        // — пробег —
        PidDef("01A6", "Пробег (одометр)", "км", 4) { odometerKm(it) },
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
