package com.example.obdaiscanner

/**
 * Канал OEM-диагностики PSA (порядок AT как у reference PSA-сканера).
 *
 * PSA не отвечает на Mode 21/22 по стандартным OBD-адресам (7DF/7E0):
 * - CAN (`ATSP6`): собственные 11-битные ID, ответ приходит не с `ID+8`, поэтому
 *   flow control задаётся вручную (`ATFCSH` + `ATFCSD300000` + `ATFCSM1`);
 * - K-line (`ATSP5` / `ATSP4`): заголовок `8110F1`, fast init — `ATFI`, затем `ATSW00`.
 *
 * После настройки канала адаптер шлёт tester present (`3E00` для CAN, `3E` для KWP)
 * не реже, чем раз в ~3 с — иначе ЭБУ выходит из сессии.
 *
 * Индекс `prot_` (0..3 для INJECTION, 0..1 для прочих):
 * 0 = CAN + ATCRA + ATV0, 1 = CAN без ATCRA + ATV1, 2 = KWP fast, 3 = KWP slow.
 */
data class PsaChannel(
    val id: String,
    val label: String,
    /** `ATSP<n>`; null — протокол адаптера не менять (OBD-канал). */
    val protocol: Int?,
    /** `ATSH`: 11-битный CAN ID (`6A8`) или 3-байтовый заголовок KWP (`8110F1`). */
    val header: String,
    /** `ATCRA`: ID, с которого отвечает ЭБУ (только CAN). */
    val filter: String? = null,
    /** `ATFCSH`: ID, на который ЭБУ ждёт flow control. */
    val fcHeader: String? = null,
    /** `ATFI` — fast init для KWP. */
    val fastInit: Boolean = false,
    /** `ATVn` перед `ATSP6` (0 или 1); null — не слать. */
    val atvMode: Int? = null,
    /** После KWP init — `ATSW00` (reference PSA). */
    val sendAtsw00: Boolean = false
) {
    /** Штатный OBD-канал: протокол не задан, адресация обычная (7DF/7E0). */
    val isObd: Boolean get() = protocol == null

    val isCan: Boolean get() = protocol != null && protocol in CAN_PROTOCOLS

    /** Tester present: `3E00` для CAN/UDS, `3E` для KWP; для OBD-канала не нужен. */
    val testerPresent: String
        get() = when {
            isObd -> ""
            isCan -> "3E00"
            else -> "3E"
        }

    companion object {
        val CAN_PROTOCOLS = setOf(6, 7, 8, 9, 10, 11, 12)
    }
}

object PsaChannels {

    /** Индекс ЭБУ в таблице каналов (INJECTION…GEARBOX). */
    val ECU_NAMES: List<String> = listOf(
        "INJECTION", "CLIM", "MF DISPLAY", "ABS", "STEER",
        "ADDITIVE", "INSTRMENT PANEL", "RADIO", "GEARBOX"
    )

    /** Категория «впрыск» — основной экран PSA. */
    const val CATEGORY_INJECTION = 0
    /** Категория «АКПП». */
    const val CATEGORY_GEARBOX = 8

    /** Пары «заголовок запроса → ID ответа» (CAN 11/500). */
    private val CAN_IDS: List<Pair<String, String>> = listOf(
        "6A8" to "665", "765" to "66D", "76D" to "688", "6AD" to "68D", "6B5" to "695",
        "6C1" to "601", "75F" to "65F", "760" to "660", "6A9" to "689"
    )

    /** Сколько вариантов `prot_` крутить: INJECTION — 4, остальные — 2. */
    fun protModulus(category: Int): Int =
        if (category == CATEGORY_INJECTION) 4 else 2

    /** CAN-канал ЭБУ по индексу категории (0 — впрыск, 8 — АКПП). */
    fun canForEcu(index: Int, atvMode: Int? = null): PsaChannel {
        val i = index.coerceIn(0, CAN_IDS.lastIndex)
        val (header, filter) = CAN_IDS[i]
        return PsaChannel(
            id = "can-${header.lowercase()}",
            label = "CAN $header/$filter ${ECU_NAMES[i]}",
            protocol = 6,
            header = header,
            filter = filter,
            fcHeader = header,
            atvMode = atvMode
        )
    }

    val CAN_INJECTION: PsaChannel get() = canForEcu(CATEGORY_INJECTION)
    val CAN_GEARBOX: PsaChannel get() = canForEcu(CATEGORY_GEARBOX)

    /**
     * Тот же CAN-канал без `ATCRA`: часть клонов ELM327 «залипает» на фильтре
     * и перестаёт отдавать ответы, которые не совпали по ID.
     */
    fun withoutFilter(channel: PsaChannel, atvMode: Int? = 1): PsaChannel =
        if (channel.filter == null && channel.atvMode == atvMode) channel
        else channel.copy(
            id = channel.id + "-nofilter",
            label = channel.label + " без ATCRA",
            filter = null,
            atvMode = atvMode
        )

    fun kwpFast(): PsaChannel = PsaChannel(
        id = "kwp-fast", label = "KWP 8110F1 (fast)", protocol = 5,
        header = "8110F1", fastInit = true, sendAtsw00 = true
    )

    fun kwpSlow(): PsaChannel = PsaChannel(
        id = "kwp-slow", label = "KWP 8110F1 (5 baud)", protocol = 4,
        header = "8110F1", sendAtsw00 = true
    )

    /** Штатный OBD-канал (текущее поведение до правок). */
    fun obdFunctional(): PsaChannel = PsaChannel("obd-7df", "OBD 7DF", null, "7DF")

    fun obdPhysical(): PsaChannel = PsaChannel("obd-7e0", "OBD 7E0", null, "7E0")

    /**
     * Канал для сохранённого `prot_<ecu>` (как ротация reference-сканера).
     * 0 = CAN+ATCRA+ATV0, 1 = CAN без ATCRA+ATV1, 2 = KWP fast, 3 = KWP slow.
     */
    fun channelForProt(category: Int, prot: Int): PsaChannel {
        val cat = category.coerceIn(0, ECU_NAMES.lastIndex)
        val mod = protModulus(cat)
        val p = ((prot % mod) + mod) % mod
        return when (p) {
            0 -> canForEcu(cat, atvMode = 0)
            1 -> withoutFilter(canForEcu(cat), atvMode = 1)
            2 -> kwpFast()
            else -> kwpSlow()
        }
    }

    /**
     * Порядок перебора каналов под конкретный ЭБУ.
     *
     * @param category категория карты (0 — впрыск, 8 — АКПП)
     * @param protocol зафиксированный `ATDPN` («6», «5»…), если известен;
     *   для PSA-режима обычно null (без блокировки KWP).
     * @param deep добавить все 9 CAN-адресов и K-line при неизвестном протоколе
     * @param preferredId канал, который уже отвечал в этой сессии
     * @param allowKwpOnCan если true — пробовать KWP даже при известном CAN (PSA bootstrap)
     */
    fun candidates(
        category: Int = CATEGORY_INJECTION,
        protocol: String? = null,
        deep: Boolean = false,
        preferredId: String? = null,
        allowKwpOnCan: Boolean = false
    ): List<PsaChannel> {
        val proto = protocol?.trim()?.uppercase()
        val knownCan = proto != null && proto in CAN_PROTOCOL_CODES
        val knownKwp = proto != null && proto in KWP_PROTOCOL_CODES
        val unknown = !knownCan && !knownKwp

        val ecus = if (deep) CAN_IDS.indices.toList() else listOf(category)
        val can = buildList {
            if (!knownKwp) {
                ecus.forEach { idx ->
                    val ch = canForEcu(idx, atvMode = 0)
                    add(ch)
                    add(withoutFilter(ch, atvMode = 1))
                }
            }
        }
        val kwp = buildList {
            if (allowKwpOnCan || !knownCan && (!unknown || deep)) {
                add(kwpFast())
                add(kwpSlow())
            }
        }
        val obd = listOf(obdFunctional(), obdPhysical())
        val ordered = if (knownKwp && !allowKwpOnCan) kwp + obd + can else can + kwp + obd
        val preferred = preferredId?.let { id -> ordered.firstOrNull { it.id == id } }
        return (listOfNotNull(preferred) + ordered).distinctBy { it.id }
    }

    /** Коды `ATDPN`, означающие CAN (6–9, B, C; «A» — авто-префикс, не считаем). */
    private val CAN_PROTOCOL_CODES = setOf("6", "7", "8", "9", "B", "C")

    /** Коды `ATDPN` K-line / J1850 (1–5). */
    private val KWP_PROTOCOL_CODES = setOf("1", "2", "3", "4", "5")

    /** Все каналы PSA OEM: 9 CAN + K-line + OBD. */
    fun all(): List<PsaChannel> = candidates(deep = true, allowKwpOnCan = true)

    fun byId(id: String?): PsaChannel? =
        if (id.isNullOrBlank()) null
        else all().firstOrNull { it.id == id }

    /** Категория по id карты: АКПП — 8, всё остальное — впрыск. */
    fun categoryOf(profile: PsaOemCatalog.OemProfile?): Int =
        if (profile?.category == CATEGORY_GEARBOX) CATEGORY_GEARBOX else CATEGORY_INJECTION
}
