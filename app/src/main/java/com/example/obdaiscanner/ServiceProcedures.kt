package com.example.obdaiscanner

/**
 * Сервисные процедуры OBD / OEM.
 * Доступность зависит от выбранного блока ЭБУ ([moduleIds]) и опционально марки ([brandIds]).
 */
enum class ServiceAction {
    /** Mode 02 — снимок при DTC */
    FREEZE_FRAME,
    /** Mode 01 PID 01 — readiness / мониторы */
    READINESS,
    /** Mode 06 — итоги бортовых тестов */
    MODE06,
    /** Mode 0A — permanent DTC */
    PERMANENT_DTC,
    /** Mode 09 — CALID / CVN */
    VEHICLE_INFO,
    /** Mode 08 — тест EVAP (если ЭБУ поддерживает) */
    MODE08_EVAP,
    /** Сброс адаптации дросселя (OEM / UDS best-effort) */
    RESET_THROTTLE_ADAPT,
    /** Сброс топливных коррекций / обучения */
    RESET_FUEL_TRIM,
    /** Сброс обучения пропусков / ДПКВ */
    RESET_MISFIRE_LEARN,
    /** Полный сброс самообучения ЭБУ */
    RESET_ECU_LEARNING,
    /** Сброс адаптаций АКПП/АМТ */
    RESET_TCM_ADAPT,
    /** Активация клапана продувки адсорбера */
    ACT_EVAP_PURGE,
    /**
     * Короткий тест исполнительного механизма: сессия, команда включения,
     * удержание [ServiceProcedure.holdMs], затем стоп и возврат в default session.
     * Команды лежат в [ServiceProcedure.startCommands] / [ServiceProcedure.stopCommands].
     */
    ACTUATOR,
    /** Инфо / попытка сервисной процедуры ABS */
    ABS_SERVICE_INFO
}

data class ServiceProcedure(
    val id: String,
    val title: String,
    val description: String,
    val category: String,
    val action: ServiceAction,
    /** Блоки, на которых процедура видна */
    val moduleIds: Set<String>,
    /** null = любая марка; иначе только эти brand id */
    val brandIds: Set<String>? = null,
    val needsConfirm: Boolean = false,
    val confirmText: String = "",
    val warning: String = "",
    /** Включение, по порядку, до первого положительного ответа (48 / 6F / 71). */
    val startCommands: List<String> = emptyList(),
    /** Всегда отправляются после теста, даже если включение не подтвердилось. */
    val stopCommands: List<String> = emptyList(),
    /** Пауза после подтверждённого включения, чтобы услышать щелчок. */
    val holdMs: Long = 0
)

object ServiceProcedures {

    val ALL: List<ServiceProcedure> = listOf(
        // —— ECM / broadcast: стандарт OBD ——
        ServiceProcedure(
            id = "freeze_frame",
            title = "Freeze Frame (Mode 02)",
            description = "Снимок датчиков в момент записи ошибки. Полезно для AI и разбора «плавающих» DTC.",
            category = "Диагностика",
            action = ServiceAction.FREEZE_FRAME,
            moduleIds = setOf("ecm", "broadcast", "hybrid")
        ),
        ServiceProcedure(
            id = "readiness",
            title = "Readiness / мониторы",
            description = "Статус бортовых тестов после сброса ошибок (катализатор, лямбды, EVAP и т.д.).",
            category = "Диагностика",
            action = ServiceAction.READINESS,
            moduleIds = setOf("ecm", "broadcast", "hybrid")
        ),
        ServiceProcedure(
            id = "mode06",
            title = "Mode 06 — тесты компонентов",
            description = "Результаты непродолжительных мониторов (лямбды, катализатор…). До Check Engine.",
            category = "Диагностика",
            action = ServiceAction.MODE06,
            moduleIds = setOf("ecm", "broadcast")
        ),
        ServiceProcedure(
            id = "permanent_dtc",
            title = "Permanent DTC (0A)",
            description = "Постоянные коды, которые не стираются обычным Mode 04.",
            category = "Диагностика",
            action = ServiceAction.PERMANENT_DTC,
            moduleIds = setOf("ecm", "broadcast", "tcm", "hybrid")
        ),
        ServiceProcedure(
            id = "vehicle_info",
            title = "CALID / CVN (Mode 09)",
            description = "Идентификатор калибровки и контрольная сумма прошивки ЭБУ.",
            category = "Диагностика",
            action = ServiceAction.VEHICLE_INFO,
            moduleIds = setOf("ecm", "broadcast")
        ),
        ServiceProcedure(
            id = "mode08_evap",
            title = "Mode 08 — тест EVAP",
            description = "Запрос бортового теста системы улавливания паров (если ЭБУ поддерживает).",
            category = "Исполнители",
            action = ServiceAction.MODE08_EVAP,
            moduleIds = setOf("ecm"),
            needsConfirm = true,
            confirmText = "Запустить тест EVAP? Двигатель лучше заглушить, зажигание включено.",
            warning = "Не все авто отвечают на Mode 08 через ELM."
        ),
        ServiceProcedure(
            id = "act_evap_purge",
            title = "Клапан продувки адсорбера",
            description = "Попытка управления клапаном продувки (Mode 08 / OEM). Слушайте щелчок.",
            category = "Исполнители",
            action = ServiceAction.ACT_EVAP_PURGE,
            moduleIds = setOf("ecm"),
            needsConfirm = true,
            confirmText = "Включить тест клапана продувки? Только при зажигании ON, двигатель OFF.",
            warning = "На части авто команда вернёт NO DATA — это нормально для дешёвого ELM."
        ),

        // —— ВАЗ ECM: исполнительные механизмы (только блок двигателя) ——
        actuator(
            id = "vaz_act_fan",
            title = "Вентилятор охлаждения",
            description = "Короткое включение реле вентилятора. Смотрите крыльчатку и слушайте щелчок реле.",
            brand = "vaz",
            confirm = "Включить вентилятор на ~1 с?\nЗажигание ON, двигатель OFF. Уберите руки и провода от крыльчатки.",
            start = listOf("2FF1900301"),
            stop = listOf("2FF19000"),
            holdMs = 1200
        ),
        actuator(
            id = "vaz_act_pump",
            title = "Реле бензонасоса",
            description = "Короткий импульс реле насоса (подкачка). Форсунки не открываются.",
            brand = "vaz",
            confirm = "Включить бензонасос на долю секунды?\nЗажигание ON, двигатель OFF. Не крутите стартер.",
            start = listOf("2FF1910301"),
            stop = listOf("2FF19100"),
            holdMs = 700
        ),
        actuator(
            id = "vaz_act_purge",
            title = "Клапан продувки (ВАЗ)",
            description = "Сначала стандартный Mode 08, затем кандидат UDS. Слушайте щелчок клапана адсорбера.",
            brand = "vaz",
            confirm = "Открыть клапан продувки на ~1 с?\nЗажигание ON, двигатель OFF.",
            start = listOf("0802", "2FF19203FF"),
            stop = listOf("2FF19200"),
            holdMs = 1000
        ),
        actuator(
            id = "vaz_act_mil",
            title = "Лампа Check Engine",
            description = "Короткое включение лампы неисправности, затем возврат управления ЭБУ.",
            brand = "vaz",
            confirm = "Мигнуть лампой Check Engine?\nЗажигание ON, двигатель OFF.",
            start = listOf("2FF1930301"),
            stop = listOf("2FF19300"),
            holdMs = 600
        ),

        // —— PSA ECM: исполнительные механизмы ——
        actuator(
            id = "psa_act_fan",
            title = "Вентилятор охлаждения",
            description = "Короткое включение реле вентилятора (EDC17/MED17, кандидат UDS).",
            brand = "psa",
            confirm = "Включить вентилятор на ~1 с?\nЗажигание ON, двигатель OFF. Уберите руки от крыльчатки.",
            start = listOf("2FF1A00301"),
            stop = listOf("2FF1A000"),
            holdMs = 1200
        ),
        actuator(
            id = "psa_act_egr",
            title = "Клапан EGR",
            description = "Короткий ход клапана EGR. На бензиновых PSA часто будет 7F — это дизельный тест.",
            brand = "psa",
            confirm = "Сдвинуть клапан EGR на ~1 с?\nЗажигание ON, двигатель OFF.",
            start = listOf("2FF1A10364"),
            stop = listOf("2FF1A100"),
            holdMs = 1000
        ),
        actuator(
            id = "psa_act_purge",
            title = "Клапан продувки (PSA)",
            description = "Сначала Mode 08, затем кандидат UDS. Слушайте щелчок клапана адсорбера.",
            brand = "psa",
            confirm = "Открыть клапан продувки на ~1 с?\nЗажигание ON, двигатель OFF.",
            start = listOf("0802", "2FF1A203FF"),
            stop = listOf("2FF1A200"),
            holdMs = 1000
        ),
        actuator(
            id = "psa_act_pump",
            title = "Реле бензонасоса",
            description = "Короткий импульс реле насоса. Форсунки и стартер не трогаем.",
            brand = "psa",
            confirm = "Включить бензонасос на долю секунды?\nЗажигание ON, двигатель OFF. Не крутите стартер.",
            start = listOf("2FF1A30301"),
            stop = listOf("2FF1A300"),
            holdMs = 700
        ),

        // —— ВАЗ ECM: адаптации ——
        ServiceProcedure(
            id = "vaz_throttle",
            title = "Адаптация дросселя",
            description = "Сброс обучения минимального положения электронной заслонки (М74 / ME17 / M86).",
            category = "Адаптации",
            action = ServiceAction.RESET_THROTTLE_ADAPT,
            moduleIds = setOf("ecm"),
            brandIds = setOf("vaz"),
            needsConfirm = true,
            confirmText = "Сбросить адаптацию дросселя?\nПосле: зажигание ON ≥30 с при t°≥+7°C, затем ХХ ~3 мин.",
            warning = "OEM-команда. Дешёвый ELM 2.1 может не пройти. После сброса нужна процедура обучения."
        ),
        ServiceProcedure(
            id = "vaz_fuel_trim",
            title = "Сброс топливных коррекций",
            description = "Сброс обучения STFT/LTFT и связанных топливных адаптаций.",
            category = "Адаптации",
            action = ServiceAction.RESET_FUEL_TRIM,
            moduleIds = setOf("ecm"),
            brandIds = setOf("vaz"),
            needsConfirm = true,
            confirmText = "Сбросить топливные коррекции? ЭБУ будет заново обучаться несколько поездок.",
            warning = "После сброса расход/ХХ могут временно «плавать»."
        ),
        ServiceProcedure(
            id = "vaz_misfire",
            title = "Сброс обучения пропусков / ДПКВ",
            description = "Сброс адаптации диагностики пропусков зажигания и обучения ДПКВ.",
            category = "Адаптации",
            action = ServiceAction.RESET_MISFIRE_LEARN,
            moduleIds = setOf("ecm"),
            brandIds = setOf("vaz"),
            needsConfirm = true,
            confirmText = "Сбросить обучение пропусков/ДПКВ? После: 6 торможений двигателем 4000→1000 об/мин на 2-й передаче.",
            warning = "Важно после замены ЭБУ / сброса контроллера (М74 / ME17)."
        ),
        ServiceProcedure(
            id = "vaz_ecu_learn",
            title = "Полный сброс самообучения ЭБУ",
            description = "Очистка накопленных адаптаций контроллера (аналог «сброс контроллера» в OpenDiag).",
            category = "Адаптации",
            action = ServiceAction.RESET_ECU_LEARNING,
            moduleIds = setOf("ecm"),
            brandIds = setOf("vaz"),
            needsConfirm = true,
            confirmText = "Полный сброс самообучения? DTC тоже могут быть затронуты. Действие необратимо из приложения.",
            warning = "Агрессивная процедура. Делайте на холодную, затем обучите дроссель и пропуски."
        ),

        // —— TCM ——
        ServiceProcedure(
            id = "tcm_adapt",
            title = "Сброс адаптаций АКПП / АМТ",
            description = "Сброс обучения коробки (давления, точки переключения). Зависит от блока.",
            category = "Адаптации",
            action = ServiceAction.RESET_TCM_ADAPT,
            moduleIds = setOf("tcm"),
            needsConfirm = true,
            confirmText = "Сбросить адаптации трансмиссии? После может понадобиться адаптационная поездка.",
            warning = "На части АМТ/Jatco команда через ELM недоступна (NO DATA)."
        ),
        ServiceProcedure(
            id = "tcm_permanent",
            title = "Permanent DTC АКПП",
            description = "Постоянные коды трансмиссии (Mode 0A), если блок отвечает.",
            category = "Диагностика",
            action = ServiceAction.PERMANENT_DTC,
            moduleIds = setOf("tcm")
        ),

        // —— ABS ——
        ServiceProcedure(
            id = "abs_info",
            title = "Сервис ABS (информация)",
            description = "Проверка связи с ABS и подсказка по вакуумизации/заполнению (дилер / OpenDiag).",
            category = "Сервис",
            action = ServiceAction.ABS_SERVICE_INFO,
            moduleIds = setOf("abs", "abs_alt"),
            brandIds = setOf("vaz"),
            warning = "Полная прокачка АБС через дешёвый ELM обычно недоступна — нужен K-Line/дилер."
        )
    )

    fun forModule(moduleId: String, brandId: String): List<ServiceProcedure> {
        val mid = moduleId.lowercase()
        val bid = brandId.lowercase()
        return ALL.filter { p ->
            mid in p.moduleIds && (p.brandIds == null || bid in p.brandIds)
        }
    }

    fun categories(procedures: List<ServiceProcedure>): List<String> =
        procedures.map { it.category }.distinct()

    /**
     * DID F19x (ВАЗ) и F1Ax (PSA) — кандидаты в зоне производителя, не заводская карта
     * конкретного ПО. ЭБУ без этого DID отвечает 7F/NO DATA и выход не берёт.
     * 2F … 03 = shortTermAdjustment, 2F … 00 = returnControlToECU.
     */
    private const val ACTUATOR_WARNING =
        "Только зажигание ON, двигатель OFF. DID — кандидат UDS: точная карта зависит от ПО ЭБУ " +
            "(ME17 / M74 / EDC17). NO DATA или 7F значит, что механизм не включался. " +
            "После теста приложение само возвращает управление и сессию 10 01."

    private fun actuator(
        id: String,
        title: String,
        description: String,
        brand: String,
        confirm: String,
        start: List<String>,
        stop: List<String>,
        holdMs: Long
    ) = ServiceProcedure(
        id = id,
        title = title,
        description = description,
        category = "Исполнители",
        action = ServiceAction.ACTUATOR,
        moduleIds = setOf("ecm"),
        brandIds = setOf(brand),
        needsConfirm = true,
        confirmText = confirm,
        warning = ACTUATOR_WARNING,
        startCommands = start,
        stopCommands = stop,
        holdMs = holdMs
    )
}
