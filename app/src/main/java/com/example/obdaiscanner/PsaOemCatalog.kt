package com.example.obdaiscanner

import android.content.Context
import org.json.JSONObject

/**
 * Полный OEM-каталог PSA (64 карты ЭБУ из FAP-данных стороннего сканера) + таблица
 * распознавания `reco` (identity → карта, 9369 номеров).
 * Индексы: hexStart=t/4, hexEnd=u/3, scale=y/5; Mode 21 + суффикс 8001.
 * Генератор: `tools/gen_psa_oem_full.py`.
 */
object PsaOemCatalog {

    data class OemProfile(
        val id: String,
        val title: String,
        val pids: List<PidDef>,
        /** Имя ЭБУ из FAP, напр. EDC17C10. */
        val ecu: String = "",
        /** Категория FAP: 0=INJECTION, 1=CLIM, 2=MF DISPLAY, 4=STEER, 8=GEARBOX. */
        val category: Int = 0,
        val categoryName: String = ""
    ) {
        /** Mode 22 UDS-карты vs KWP Mode 21 (DPF/FAP). */
        val isMode22Map: Boolean
            get() = pids.any { it.command.uppercase().startsWith("22") }
        val isMode21FapMap: Boolean
            get() = pids.any {
                val c = it.command.uppercase()
                c.startsWith("21CB") || c.startsWith("21C9") || c.startsWith("21CA")
            }

        /** Уникальные команды карты в порядке появления (одна TX → много датчиков). */
        fun commands(): List<String> = pids.asSequence()
            .map { it.command.uppercase() }
            .filter { it.startsWith("21") || it.startsWith("22") }
            .distinct()
            .toList()
    }

    /**
     * Результат FAP-style identify: 21FE / 2180 / 22F080 / 22F0FE → ASCII имя ЭБУ.
     * @param identityNumber 3 байта из FAP-среза (21FE: 48..54, 22F0FE: 50..56) — ключ
     *   таблицы распознавания `reco.crr`; null, если срез не число.
     */
    data class EcuIdentity(
        val label: String,
        val family: String,
        val sourceCmd: String,
        val rawByCmd: Map<String, String>,
        val preferMode22: Boolean,
        val identityNumber: Int? = null
    ) {
        val isKnown: Boolean get() = label.isNotBlank() && label != "—"
        /** Ключ для таблицы reco: 6 hex-символов. */
        val identityHex: String?
            get() = identityNumber?.let { "%06X".format(it) }
        companion object {
            val EMPTY = EcuIdentity("—", "UNKNOWN", "", emptyMap(), preferMode22 = false)
        }
    }

    data class SelectResult(
        val profile: OemProfile,
        val identity: EcuIdentity,
        val score: Int
    )

    const val OEM_FRAME_CMD = "21CB8001"
    /** Порядок как в FAP: сначала KWP identity, затем UDS DID. */
    val IDENTIFY_CMDS: List<String> = listOf("21FE", "2180", "22F080", "22F0FE")
    private const val ASSET = "psa_oem_catalog.json"
    private const val RECO_ASSET = "psa_oem_reco.json"

    /** WMI концерна PSA/Stellantis — синхронно с assets/vehicles/psa.json. */
    val PSA_WMI: List<String> = listOf(
        "VF3", "VF7", "VR3", "VR7", "UU1", "W0L", "W0V", "1C4", "VS7"
    )

    /** Бюджет автоподбора: не больше одной сигнатурной команды на карту. */
    private const val PROBE_BUDGET = 12
    /** Слепой поиск (identity неизвестна): шире бюджет + частые команды PSA первыми. */
    private const val PROBE_BUDGET_BLIND = 16
    private const val PROBE_TIMEOUT_MS = 900L
    /** Ранний выход из пробы: карта уже уверенно опознана. */
    private const val EARLY_MATCH = 4
    private const val EARLY_COVERAGE = 0.25

    /**
     * Самые распространённые OEM-команды PSA (отвечают на большинстве бензиновых
     * Sagem/J34P/MM6LP и части дизельных ЭБУ). Для слепого поиска — первыми.
     */
    private val COMMON_ENGINE_CMDS = listOf(
        "21C08001", "21C18001", "21C28001", "21C38001", "21C48001", "21C58001"
    )

    /** Выученные связки «метка ЭБУ → карта» в пределах сессии. */
    private val identityCache = HashMap<String, String>()

    /** Таблица распознавания FAP (reco.crr/reco1.crr): identity → карта. */
    private val recoByIdentity = HashMap<Int, String>()
    private val recoByName = HashMap<String, String>()

    /** Когда последний раз читали identity: не долбим ЭБУ одними и теми же DID. */
    @Volatile private var identityAtMs = 0L
    private const val IDENTITY_TTL_MS = 3 * 60 * 1000L

    /** Шина, на которой ответил ЭБУ: 7DF (broadcast) или 7E0 (физический ECM). */
    @Volatile var busHeader: String = "7DF"
        private set

    private fun loadReco(context: Context) {
        try {
            val root = JSONObject(
                context.assets.open(RECO_ASSET).bufferedReader().use { it.readText() }
            )
            root.optJSONObject("byName")?.let { names ->
                names.keys().forEach { key ->
                    recoByName[key.uppercase()] = names.getString(key)
                }
            }
            root.optJSONObject("identities")?.let { ids ->
                ids.keys().forEach { profileId ->
                    ids.getString(profileId).split(',').forEach { hex ->
                        val value = hex.trim().toIntOrNull(16) ?: return@forEach
                        recoByIdentity[value] = profileId
                    }
                }
            }
        } catch (e: Exception) {
            DebugLog.w("PsaOemCatalog: reco-таблица недоступна (${e.message})")
        }
    }

    /** Карта по таблице распознавания: сначала номер ЭБУ, затем имя. */
    fun profileIdForIdentity(identity: EcuIdentity): String? {
        identity.identityNumber?.let { num ->
            recoByIdentity[num]?.let { return it }
        }
        val label = identity.label.uppercase()
        if (label.isNotBlank() && label != "—") {
            recoByName[label]?.let { return it }
        }
        return null
    }

    @Volatile private var loaded = false
    private var profiles: List<OemProfile> = emptyList()
    var activeProfileId: String = "v"
        private set
    @Volatile
    var lastIdentity: EcuIdentity = EcuIdentity.EMPTY
        private set

    fun clearIdentityCache() {
        synchronized(identityCache) { identityCache.clear() }
    }

    /** Сброс выученного состояния при отключении адаптера. */
    fun resetSession() {
        clearIdentityCache()
        identityAtMs = 0L
        busHeader = "7DF"
        lastIdentity = EcuIdentity.EMPTY
        activeProfileId = if (profiles.any { it.id == "v" }) "v"
        else profiles.firstOrNull()?.id ?: "v"
    }

    /** Режим 21/22 slice по абсолютным индексам кадра. */
    fun mode21(
        command: String,
        name: String,
        unit: String,
        hexStart: Int,
        hexEnd: Int,
        scale: Double,
        offset: Double = 0.0,
        hint: String = ""
    ): PidDef = PidDef(
        command = command.uppercase(),
        name = name,
        unit = unit,
        bytes = ((hexEnd - hexStart) / 2).coerceAtLeast(1),
        decode = PidDef.Decode.MODE21,
        hint = hint,
        hexStart = hexStart,
        hexEnd = hexEnd,
        scale = scale,
        offset = offset,
        formula = { raw ->
            if (raw.isEmpty()) return@PidDef null
            var v = 0
            raw.forEach { v = (v shl 8) or (it and 0xFF) }
            v * scale + offset
        }
    )

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            try {
                val root = JSONObject(
                    context.assets.open(ASSET).bufferedReader().use { it.readText() }
                )
                val arr = root.getJSONArray("profiles")
                val list = ArrayList<OemProfile>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val pidsArr = o.getJSONArray("pids")
                    val pids = ArrayList<PidDef>(pidsArr.length())
                    for (j in 0 until pidsArr.length()) {
                        val p = pidsArr.getJSONObject(j)
                        pids += mode21(
                            command = p.getString("command"),
                            name = p.getString("name"),
                            unit = p.optString("unit", ""),
                            hexStart = p.getInt("hexStart"),
                            hexEnd = p.getInt("hexEnd"),
                            scale = p.getDouble("scale"),
                            offset = p.optDouble("offset", 0.0),
                            hint = p.optString("hint", "")
                        )
                    }
                    list += OemProfile(
                        id = o.getString("id"),
                        title = o.getString("title"),
                        pids = pids,
                        ecu = o.optString("ecu", ""),
                        category = o.optInt("category", 0),
                        categoryName = o.optString("categoryName", "")
                    )
                }
                profiles = list
                loadReco(context)
                if (profiles.none { it.id == activeProfileId }) {
                    activeProfileId = profiles.firstOrNull()?.id ?: "v"
                }
                loaded = true
                DebugLog.i("PsaOemCatalog: ${profiles.size} профилей, " +
                    "${profiles.sumOf { it.pids.size }} PID, " +
                    "reco: ${recoByName.size} имён / ${recoByIdentity.size} identity")
            } catch (e: Exception) {
                DebugLog.e("PsaOemCatalog load", e)
                profiles = listOf(OemProfile("fallback", "PSA OEM fallback", OEM_21CB_FALLBACK))
                activeProfileId = "fallback"
                loaded = true
            }
        }
    }

    fun profileList(context: Context): List<OemProfile> {
        ensureLoaded(context)
        return profiles
    }

    fun activeProfile(context: Context): OemProfile {
        ensureLoaded(context)
        return profiles.firstOrNull { it.id == activeProfileId }
            ?: profiles.firstOrNull()
            ?: OemProfile("fallback", "PSA OEM fallback", OEM_21CB_FALLBACK)
    }

    fun setActiveProfile(context: Context, id: String) {
        ensureLoaded(context)
        if (profiles.any { it.id == id }) activeProfileId = id
    }

    /** OEM PID активного профиля. */
    fun oemPids(context: Context): List<PidDef> = activeProfile(context).pids

    /** Совместимость со старым именем. */
    val OEM_21CB: List<PidDef>
        get() = profiles.firstOrNull { it.id == activeProfileId }?.pids
            ?: OEM_21CB_FALLBACK

    val MODE01_CORE: List<PidDef> by lazy {
        val want = setOf("010C", "0105", "010B", "0110", "0104", "0142")
        VehicleCatalog.ENGINE_PIDS.filter { it.command in want }
    }

    fun allSensors(context: Context): List<PidDef> =
        (oemPids(context) + MODE01_CORE).distinctBy { it.key() }

    fun allSensors(): List<PidDef> =
        (OEM_21CB + MODE01_CORE).distinctBy { it.key() }

    /** Подпись в спиннере: категория · ЭБУ · тип карты, при известном ЭБУ — имя сверху. */
    fun displayTitle(profile: OemProfile, identity: EcuIdentity = lastIdentity): String {
        val kind = when {
            profile.isMode22Map -> "UDS"
            profile.isMode21FapMap -> "DPF"
            else -> "OEM"
        }
        val name = profile.ecu.ifBlank { profile.id }
        val parts = buildList {
            if (profile.categoryName.isNotBlank()) add(profile.categoryName)
            add(name)
            add(kind)
        }
        val base = parts.joinToString(" · ") + " (${profile.pids.size})"
        return if (identity.isKnown && profile.id == activeProfileId) {
            "${identity.label} · $base"
        } else {
            base
        }
    }

    /**
     * FAP-style identify: 21FE / 2180 / 22F080 / 22F0FE → имя семейства ЭБУ.
     * Метка берётся не «самая длинная ASCII» (это обычно номер запчасти), а по
     * рангу: известное семейство (EDC/MED/SID/DCM…) важнее номера.
     */
    fun identifyEcu(obd: ObdManager, reuseRecent: Boolean = true): EcuIdentity {
        if (reuseRecent && lastIdentity.isKnown &&
            System.currentTimeMillis() - identityAtMs < IDENTITY_TTL_MS
        ) {
            DebugLog.d("PSA identify: reuse ${lastIdentity.label}")
            return lastIdentity
        }
        obd.preparePsaOemBus(busHeader)
        val rawByCmd = linkedMapOf<String, String>()
        var bestLabel = ""
        var bestCmd = ""
        var bestRank = Int.MIN_VALUE

        fun collect(): Int {
            var positive = 0
            for (cmd in IDENTIFY_CMDS) {
                val raw = try {
                    obd.sendCommand(cmd, timeoutMs = 1500).replace(" ", "").uppercase()
                } catch (_: Exception) {
                    ""
                }
                if (raw.isBlank()) continue
                rawByCmd.putIfAbsent(cmd, raw)
                if (!isPositiveFrame(raw, cmd)) continue
                positive++
                for (candidate in identityCandidates(raw, cmd)) {
                    val cleaned = normalizeEcuLabel(candidate)
                    if (cleaned.length < 3) continue
                    val rank = identityRank(cleaned, cmd)
                    if (rank > bestRank) {
                        bestRank = rank
                        bestLabel = cleaned
                        bestCmd = cmd
                    }
                }
            }
            return positive
        }

        if (collect() == 0 && busHeader != "7E0") {
            // Блок может отвечать только на физический адрес — как и в пробе карт.
            DebugLog.w("PSA identify: 7DF молчит → повтор на ATSH7E0")
            obd.preparePsaOemBus("7E0")
            if (collect() > 0) busHeader = "7E0"
        } else if (bestLabel.isEmpty() && identityNumberFrom(rawByCmd) == null &&
            busHeader != "7E0" && rawByCmd.isNotEmpty()
        ) {
            // Кадры были, но метки и номера в них нет — возможно, ответил не тот адрес.
            DebugLog.w("PSA identify: метки нет → повтор на ATSH7E0")
            obd.preparePsaOemBus("7E0")
            rawByCmd.clear()
            bestRank = Int.MIN_VALUE
            if (collect() > 0) busHeader = "7E0"
        }
        val identity = if (bestLabel.isEmpty()) {
            EcuIdentity.EMPTY.copy(
                rawByCmd = rawByCmd,
                preferMode22 = bestCmd.startsWith("22"),
                identityNumber = identityNumberFrom(rawByCmd)
            )
        } else {
            EcuIdentity(
                label = bestLabel,
                family = familyFromLabel(bestLabel),
                sourceCmd = bestCmd,
                rawByCmd = rawByCmd,
                // FAP: отвечает 22xxxx → UDS-карта; 21xx → KWP/DPF-карта.
                preferMode22 = bestCmd.startsWith("22"),
                identityNumber = identityNumberFrom(rawByCmd)
            )
        }
        lastIdentity = identity
        identityAtMs = if (identity.isKnown) System.currentTimeMillis() else 0L
        ObdSession.psaEcuIdentity = identity.label
        if (identity.isKnown) {
            DebugLog.i(
                "PSA identify → ${identity.label} family=${identity.family} " +
                    "via ${identity.sourceCmd} mode22=${identity.preferMode22} " +
                    "id=${identity.identityHex ?: "—"} bus=$busHeader"
            )
        } else {
            // Диагностика для «чужого» ЭБУ: что именно ответило на identify-команды.
            val preview = rawByCmd.entries.joinToString("; ") { (c, r) ->
                "$c→${r.take(28).ifBlank { "—" }}"
            }.ifBlank { "нет кадров" }
            DebugLog.w("PSA identify: метка не получена, bus=$busHeader, $preview")
            WorkLog.append("PSA identity: не опознан, bus=$busHeader, $preview")
        }
        return identity
    }

    /** 3 байта из FAP-срезов (21FE: 48..54, 22F0FE: 50..56) — ключ таблицы reco. */
    internal fun identityNumberFrom(rawByCmd: Map<String, String>): Int? {
        val slices = listOf("21FE" to (48 to 54), "22F0FE" to (50 to 56))
        for ((cmd, range) in slices) {
            val raw = rawByCmd[cmd]?.takeIf { it.isNotBlank() } ?: continue
            if (!isPositiveFrame(raw, cmd)) continue
            val digits = raw.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }
            val start = payloadStart(digits, positiveMarker(cmd)) ?: continue
            val frame = digits.substring(start)
            if (frame.length < range.second) continue
            val value = frame.substring(range.first, range.second).toIntOrNull(16) ?: continue
            // 0 — это либо «байты не заполнены», либо DCM35v2; на живой машине чаще шум.
            if (value != 0) return value
        }
        return null
    }

    /** Срезы FAP по символам hex-кадра (start включительно, end исключительно):
     * 21FE/22F0FE — 3-байтовый номер ЭБУ, 2180/22F080 — 5-байтовая ASCII-метка.
     */
    internal fun fapIdentitySlices(command: String): List<Pair<Int, Int>> =
        when (command.uppercase()) {
            "21FE" -> listOf(48 to 54)
            "22F0FE" -> listOf(50 to 56)
            "2180" -> listOf(20 to 30, 6 to 16)
            "22F080" -> listOf(22 to 32, 8 to 18)
            else -> emptyList()
        }

    /** Кандидаты в метку ЭБУ: полезная нагрузка после маркера + FAP-срезы. */
    internal fun identityCandidates(hexRaw: String, command: String): List<String> {
        val digits = hexRaw.filter { it in '0'..'9' || it in 'A'..'F' }
        val out = LinkedHashSet<String>()
        extractAsciiPayload(hexRaw, positiveMarker(command))?.let { out += it }
        fapIdentitySlices(command).forEach { (from, to) ->
            if (from >= 0 && to <= digits.length && to > from) {
                asciiOfHex(digits.substring(from, to))?.let { out += it }
            }
        }
        return out.toList()
    }

    /** Вес кандидата в метку: семейство ЭБУ важнее длинного парт-номера. */
    internal fun identityRank(label: String, command: String): Int {
        if (label.isBlank()) return Int.MIN_VALUE
        var rank = 0
        if (familyFromLabel(label) != "UNKNOWN") rank += 100
        if (label.all { it.isDigit() }) rank -= 80
        if (label.any { it.isLetter() } && label.any { it.isDigit() }) rank += 20
        rank += if (label.length in 4..14) 10 else -10
        if (command.startsWith("22")) rank += 5
        return rank
    }

    private fun asciiOfHex(hex: String): String? {
        if (hex.length < 6 || hex.length % 2 != 0) return null
        val sb = StringBuilder()
        var i = 0
        while (i + 1 < hex.length) {
            val b = hex.substring(i, i + 2).toIntOrNull(16) ?: return null
            if (b !in 0x20..0x7E) return null
            sb.append(b.toChar())
            i += 2
        }
        return sb.toString().trim().takeIf { it.length >= 3 }
    }

    /** Identify + автовыбор карты OEM. */
    fun selectProfile(context: Context, obd: ObdManager): SelectResult {
        ensureLoaded(context)
        val identity = identifyEcu(obd)
        val (chosen, score) = autoSelectProfileScored(context, obd, identity)
        return SelectResult(chosen, identity, score)
    }

    fun autoSelectProfile(
        context: Context,
        obd: ObdManager,
        identity: EcuIdentity = lastIdentity
    ): OemProfile = autoSelectProfileScored(context, obd, identity).first

    /**
     * Автовыбор карты + счёт (сколько датчиков карты декодировалось из проб).
     *
     * Порядок: выученный кэш по метке ЭБУ → совпадение id карты с меткой →
     * проба сигнатурных команд по одной на карту (FAP-стиль) с ранним выходом.
     * Раньше проба брала первые 24 команды каталога — все из Mode-22 карт,
     * поэтому Mode-21 карты не получали кадров и выбор всегда падал на "v".
     */
    fun autoSelectProfileScored(
        context: Context,
        obd: ObdManager,
        identity: EcuIdentity = lastIdentity
    ): Pair<OemProfile, Int> {
        ensureLoaded(context)
        if (profiles.isEmpty()) return activeProfile(context) to 0

        if (identity.isKnown) {
            val cachedId = synchronized(identityCache) { identityCache[identity.label.uppercase()] }
            val cached = cachedId?.let { id -> profiles.firstOrNull { it.id == id } }
            if (cached != null) {
                activeProfileId = cached.id
                DebugLog.i("PsaOemCatalog autoSelect cache → ${cached.id} (${identity.label})")
                return cached to scoreProfile(cached, emptyMap(), identity)
            }
        }

        // Таблица распознавания FAP: номер/имя ЭБУ → карта, без единой пробы.
        val recoId = profileIdForIdentity(identity)
        val recoProfile = recoId?.let { id -> profiles.firstOrNull { it.id == id } }
        if (recoProfile != null) {
            remember(identity, recoProfile.id)
            activeProfileId = recoProfile.id
            DebugLog.i(
                "PsaOemCatalog autoSelect reco → ${recoProfile.id} " +
                    "(${identity.identityHex ?: identity.label})"
            )
            return recoProfile to scoreProfile(recoProfile, emptyMap(), identity)
        }

        if (identity.isKnown) {
            // Точное совпадение id карты с меткой ЭБУ (напр. C0065r)
            val exact = profiles.firstOrNull {
                it.id.equals(identity.label, ignoreCase = true) ||
                    (it.id.length >= 4 && identity.label.contains(it.id, ignoreCase = true))
            }
            if (exact != null) {
                remember(identity, exact.id)
                activeProfileId = exact.id
                DebugLog.i("PsaOemCatalog autoSelect exact → ${exact.id} by ${identity.label}")
                return exact to scoreProfile(exact, emptyMap(), identity)
            }
        }

        obd.preparePsaOemBus(busHeader)
        val frames = probeSignatureFrames(obd, identity)
        val best = chooseByProbes(frames, identity)
        val chosen = best ?: fallbackProfile(identity) ?: profiles.first()
        if (best != null) remember(identity, chosen.id)
        activeProfileId = chosen.id
        val score = scoreProfile(chosen, frames, identity)
        DebugLog.i(
            "PsaOemCatalog autoSelect → ${chosen.id} score=$score " +
                "coverage=${coverageScore(chosen, frames)}% frames=${frames.size} id=${identity.label}"
        )
        return chosen to score
    }

    /**
     * План проб: по одной сигнатурной команде на карту, редкие команды — первыми.
     * Карты семейства, которое подтвердила identity (KWP 21xx / UDS 22xxxx), идут раньше.
     */
    internal fun buildProbePlan(
        all: List<OemProfile>,
        identity: EcuIdentity,
        maxCommands: Int = PROBE_BUDGET
    ): List<String> {
        if (all.isEmpty() || maxCommands <= 0) return emptyList()
        val support = HashMap<String, Int>()
        all.forEach { prof ->
            prof.commands().forEach { cmd -> support[cmd] = (support[cmd] ?: 0) + 1 }
        }
        val ordered = all.sortedWith(
            compareBy<OemProfile> { familyRank(it, identity) }
                .thenByDescending { it.pids.size }
                .thenBy { it.id }
        )
        val picked = LinkedHashSet<String>()
        if (!identity.isKnown && identity.identityNumber == null) {
            // Слепой поиск: сначала частые OEM-команды PSA — они отвечают на большинстве
            // бензиновых ЭБУ (Sagem 2000, J34P, MM6LP) и на части дизельных. Редкие
            // «различающие» команды идут следом.
            COMMON_ENGINE_CMDS.filter { it in support }.forEach { cmd ->
                if (picked.size < maxCommands) picked += cmd
            }
        }
        for (prof in ordered) {
            if (picked.size >= maxCommands) break
            val perProfile = HashMap<String, Int>()
            prof.pids.forEach { def ->
                val cmd = def.command.uppercase()
                if (cmd.startsWith("21") || cmd.startsWith("22")) {
                    perProfile[cmd] = (perProfile[cmd] ?: 0) + 1
                }
            }
            // Самая редкая (значит, различающая) команда; при равенстве — та,
            // за которой стоит больше датчиков (одна TX → максимум доказательств).
            val cmd = perProfile.keys.sortedWith(
                compareBy({ support[it] ?: 0 }, { -(perProfile[it] ?: 0) }, { it })
            ).firstOrNull()
            if (cmd != null) picked += cmd
        }
        return picked.toList()
    }

    /** Все уникальные команды каталога (для глубокого поиска «а что вообще отвечает»). */
    fun allCommands(): List<String> {
        val support = HashMap<String, Int>()
        profiles.forEach { prof ->
            prof.commands().forEach { cmd -> support[cmd] = (support[cmd] ?: 0) + 1 }
        }
        // Редкие команды первыми: они различают карты, частые — в конце.
        return support.keys.sortedWith(compareBy({ support[it] ?: 0 }, { it }))
    }

    /** Результат глубокого поиска: что ответило и какая карта подошла. */
    data class DeepProbeResult(
        val total: Int,
        val bus: String,
        val answered: List<Pair<String, String>>,
        val profile: OemProfile?
    )

    /**
     * Глубокий поиск: перебирает ВСЕ команды каталога (а не только 12 сигнатурных)
     * на 7DF, при полной тишине — на физическом 7E0. Возвращает всё, что ответило,
     * и лучшую карту. Нужен для ЭБУ, которых нет в плане проб.
     */
    fun deepProbe(
        obd: ObdManager,
        timeoutMs: Long = 700,
        budgetMs: Long = 60_000
    ): DeepProbeResult {
        val cmds = allCommands()
        val frames = linkedMapOf<String, String>()
        val answered = mutableListOf<Pair<String, String>>()
        val deadline = System.currentTimeMillis() + budgetMs

        fun sweep(): Int {
            var hits = 0
            for (cmd in cmds) {
                if (System.currentTimeMillis() > deadline) break
                val raw = try {
                    obd.sendCommand(cmd, timeoutMs).replace(" ", "").uppercase()
                } catch (_: Exception) {
                    continue
                }
                if (!isPositiveFrame(raw, cmd)) continue
                frames[cmd] = raw
                answered += cmd to raw.take(40)
                hits++
                val best = chooseByProbes(frames, lastIdentity)
                if (best != null && matchedCount(best, frames) >= EARLY_MATCH) return hits
            }
            return hits
        }

        obd.preparePsaOemBus(busHeader)
        var hits = sweep()
        if (hits == 0 && busHeader != "7E0") {
            DebugLog.w("PSA deep: 7DF молчит → 7E0")
            obd.preparePsaOemBus("7E0")
            busHeader = "7E0"
            hits = sweep()
        }
        val best = chooseByProbes(frames, lastIdentity)
        DebugLog.i(
            "PSA deep: ${answered.size}/${cmds.size} ответили, bus=$busHeader, " +
                "карта=${best?.id ?: "—"}"
        )
        return DeepProbeResult(cmds.size, busHeader, answered, best)
    }

    /** Проба сигнатурных команд; если broadcast 7DF молчит — повтор на физическом ECM. */
    private fun probeSignatureFrames(
        obd: ObdManager,
        identity: EcuIdentity
    ): Map<String, String> {
        val plan = buildProbePlan(
            profiles,
            identity,
            if (identity.isKnown || identity.identityNumber != null) PROBE_BUDGET
            else PROBE_BUDGET_BLIND
        )
        DebugLog.i("PSA проба: ${plan.size} команд (${plan.joinToString(",")})")
        val frames = runProbePlan(obd, plan, identity)
        if (frames.isNotEmpty()) return frames

        // Часть PSA-блоков не отвечает на функциональный адрес — пробуем физический ECM.
        DebugLog.w("PSA проба: 7DF молчит → повтор на ATSH7E0")
        obd.preparePsaOemBus("7E0")
        busHeader = "7E0"
        val physical = runProbePlan(obd, plan, identity)
        if (physical.isEmpty()) {
            obd.preparePsaOemBus("7DF")
            busHeader = "7DF"
        }
        return physical
    }

    private fun runProbePlan(
        obd: ObdManager,
        plan: List<String>,
        identity: EcuIdentity
    ): Map<String, String> {
        val frames = linkedMapOf<String, String>()
        for (cmd in plan) {
            val raw = try {
                obd.sendCommand(cmd, timeoutMs = PROBE_TIMEOUT_MS)
                    .replace(" ", "").uppercase()
            } catch (_: Exception) {
                continue
            }
            if (!isPositiveFrame(raw, cmd)) continue
            frames[cmd] = raw
            val best = chooseByProbes(frames, identity) ?: continue
            val matched = matchedCount(best, frames)
            val coverage = matched.toDouble() / best.pids.size.coerceAtLeast(1)
            if (matched >= EARLY_MATCH && coverage >= EARLY_COVERAGE) {
                DebugLog.i("PSA проба: ранний выход на ${best.id} ($matched/${best.pids.size})")
                break
            }
        }
        return frames
    }

    /** Лучшая карта по кадрам: сначала покрытие карты, затем число датчиков, затем identity. */
    internal fun chooseByProbes(
        frames: Map<String, String>,
        identity: EcuIdentity,
        all: List<OemProfile> = profiles
    ): OemProfile? {
        if (frames.isEmpty()) return null
        var best: OemProfile? = null
        var bestKey = Long.MIN_VALUE
        for (prof in all) {
            val matched = matchedCount(prof, frames)
            if (matched == 0) continue
            val coverage = coverageScore(prof, frames)
            val bonus = identityBonus(prof, identity).toLong()
            val key = coverage * 1000L + matched * 10L + bonus
            if (key > bestKey) {
                bestKey = key
                best = prof
            }
        }
        return best
    }

    /** Сколько датчиков карты декодировалось из полученных кадров. */
    internal fun matchedCount(prof: OemProfile, frames: Map<String, String>): Int =
        prof.pids.count { def ->
            val hex = frames[def.command.uppercase()] ?: return@count false
            isPlausible(decodeSlice(def, hex))
        }

    /** Покрытие карты в процентах: главный признак «это та карта». */
    internal fun coverageScore(prof: OemProfile, frames: Map<String, String>): Int =
        matchedCount(prof, frames) * 100 / prof.pids.size.coerceAtLeast(1)

    internal fun scoreProfile(
        prof: OemProfile,
        frames: Map<String, String>,
        identity: EcuIdentity
    ): Int = matchedCount(prof, frames) + identityBonus(prof, identity)

    internal fun identityBonus(prof: OemProfile, identity: EcuIdentity): Int {
        if (!identity.isKnown) return 0
        var score = 0
        if (identity.preferMode22 && prof.isMode22Map) score += 8
        if (!identity.preferMode22 && prof.isMode21FapMap) score += 8
        when (identity.family) {
            "DCM", "SID" -> if (prof.isMode21FapMap) score += 4
            "EDC17", "MED17", "MD1" -> if (prof.isMode22Map) score += 4
        }
        return score
    }

    private fun familyRank(prof: OemProfile, identity: EcuIdentity): Int = when {
        identity.preferMode22 && prof.isMode22Map -> 0
        !identity.preferMode22 && prof.isMode21FapMap -> 0
        identity.preferMode22 && prof.isMode21FapMap -> 2
        !identity.preferMode22 && prof.isMode22Map -> 2
        else -> 1
    }

    private fun fallbackProfile(identity: EcuIdentity): OemProfile? {
        if (identity.preferMode22) {
            return profiles.filter { it.isMode22Map }.maxByOrNull { it.pids.size }
        }
        // Неизвестный ЭБУ: дефолтная DPF-карта PSA (EDC17C10_BR2 = v), иначе самая широкая Mode 21.
        profiles.firstOrNull { it.id == "v" && it.isMode21FapMap }?.let { return it }
        return profiles.filter { it.isMode21FapMap }.maxByOrNull { it.pids.size }
            ?: profiles.firstOrNull()
    }

    private fun remember(identity: EcuIdentity, profileId: String) {
        if (!identity.isKnown) return
        synchronized(identityCache) {
            identityCache[identity.label.uppercase()] = profileId
        }
    }

    private fun isPlausible(v: Double?): Boolean =
        v != null && v.isFinite() && v > -1.0e6 && v < 1.0e6

    private val NEGATIVE_TOKENS = listOf(
        "NODATA", "NO DATA", "DATAERROR", "ERROR", "UNABLE", "STOPPED", "BUSY", "?", "CANERROR"
    )

    /** Смещения начала кадра: сам payload, после CAN-id (3), после CAN-id+PCI (5), после MF-заголовка. */
    private val FRAME_OFFSETS = intArrayOf(0, 3, 5, 7)

    /**
     * Позиция положительного маркера, если он стоит в начале кадра
     * (0 / после CAN-заголовка / после PCI), а не где-то в середине payload.
     */
    fun frameStartFor(digits: String, marker: String): Int? {
        if (marker.isEmpty() || digits.isEmpty()) return null
        for (offset in FRAME_OFFSETS) {
            if (offset + marker.length > digits.length) continue
            if (digits.startsWith(marker, offset)) return offset
        }
        return null
    }

    /** Негативный ответ 7F <SID> <код> в начале кадра. */
    fun isNegativeResponse(digits: String): Boolean =
        FRAME_OFFSETS.any { offset ->
            offset + 2 <= digits.length && digits.startsWith("7F", offset)
        }

    /**
     * Начало полезной нагрузки: сначала пробуем известные смещения кадра,
     * затем — первое вхождение маркера (многокадровые ответы с префиксами строк).
     * null — маркера нет, ответ не от этой команды.
     */
    fun payloadStart(digits: String, marker: String): Int? {
        if (marker.isEmpty()) return 0
        frameStartFor(digits, marker)?.let { return it }
        val idx = digits.indexOf(marker)
        return if (idx >= 0) idx else null
    }

    fun isPositiveFrame(raw: String): Boolean {
        val up = raw.replace(" ", "").uppercase()
        if (up.isBlank()) return false
        if (NEGATIVE_TOKENS.any { up.contains(it.replace(" ", "")) }) return false
        // 7F — негативный ответ только в начале кадра; байт 0x7F в payload не ошибка.
        return !isNegativeResponse(up.filter { it in '0'..'9' || it in 'A'..'F' })
    }

    /** Кадр положительный и содержит маркер именно этой команды. */
    fun isPositiveFrame(raw: String, command: String): Boolean {
        if (!isPositiveFrame(raw)) return false
        val marker = positiveMarker(command)
        if (marker.isEmpty()) return true
        val digits = raw.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }
        return payloadStart(digits, marker) != null
    }

    /**
     * ASCII после маркера положительного ответа (61xx / 62xxxx).
     * Маркер ищется от начала кадра — payload с такой же последовательностью
     * байт больше не сдвигает разбор.
     */
    fun extractAsciiPayload(hexRaw: String, marker: String): String? {
        val digits = hexRaw.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }
        if (digits.length < 4) return null
        val base = if (marker.isNotEmpty()) {
            val start = payloadStart(digits, marker) ?: return null
            start + marker.length
        } else {
            0
        }
        if (base >= digits.length) return null
        val payload = digits.substring(base)
        if (payload.length < 2) return null
        val sb = StringBuilder()
        var i = 0
        while (i + 1 < payload.length) {
            val b = payload.substring(i, i + 2).toIntOrNull(16) ?: break
            when {
                b in 0x20..0x7E -> sb.append(b.toChar())
                b == 0x00 || b == 0xFF -> break
                sb.isNotEmpty() -> break
            }
            i += 2
        }
        val s = sb.toString().trim().trimEnd('\u0000', ' ', '\t')
        return s.takeIf { it.length >= 2 }
    }

    fun normalizeEcuLabel(raw: String): String {
        val cleaned = raw.filter { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }
            .uppercase()
        return cleaned
    }

    fun familyFromLabel(label: String): String {
        val u = label.uppercase()
        return when {
            u.contains("EDC17") || u.startsWith("EDC") -> "EDC17"
            u.contains("MED17") || u.startsWith("MED") -> "MED17"
            u.contains("DCM") -> "DCM"
            u.contains("SID") -> "SID"
            u.contains("MD1") || u.startsWith("MD") -> "MD1"
            u.contains("IAP") -> "IAP"
            else -> "UNKNOWN"
        }
    }

    private fun decodeSlice(def: PidDef, hexRaw: String): Double? {
        val digits = hexRaw.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }
        val marker = positiveMarker(def.command)
        val base = if (marker.isEmpty()) 0
        else payloadStart(digits, marker) ?: return null
        val frame = digits.substring(base)
        if (def.hexEnd <= def.hexStart || def.hexEnd > frame.length) return null
        val slice = frame.substring(def.hexStart, def.hexEnd)
        val raw = slice.toIntOrNull(16) ?: return null
        return raw * def.scale + def.offset
    }

    fun positiveMarker(command: String): String {
        val c = command.uppercase()
        return when {
            c.startsWith("21") && c.length >= 4 -> "61" + c.substring(2, 4)
            c.startsWith("22") && c.length >= 6 -> "62" + c.substring(2, 6)
            c.startsWith("22") && c.length >= 4 -> "62" + c.substring(2)
            else -> ""
        }
    }

    fun looksLikePsaVin(vin: String?): Boolean {
        val up = vin?.trim()?.uppercase() ?: return false
        if (up.length < 3) return false
        return PSA_WMI.any { up.startsWith(it) }
    }

    fun isPsaSession(): Boolean =
        ObdSession.brandId.equals("psa", ignoreCase = true) ||
            ObdSession.profileLabel.contains("PSA", ignoreCase = true) ||
            looksLikePsaVin(ObdSession.vin)

    /** Минимальный fallback, если asset не загрузился. */
    private val OEM_21CB_FALLBACK: List<PidDef> = listOf(
        mode21(OEM_FRAME_CMD, "ΔP фильтра (давление)", "mbar", 36, 40, 1.0),
        mode21(OEM_FRAME_CMD, "Темп. газов фильтра", "°C", 56, 60, 1.0),
        mode21(OEM_FRAME_CMD, "Сажа в фильтре", "g/l", 24, 28, 0.001),
        mode21(OEM_FRAME_CMD, "Зола / cinder", "%", 28, 30, 1.0),
        mode21(OEM_FRAME_CMD, "Отложения аддитива", "g", 48, 52, 1.0),
        mode21(OEM_FRAME_CMD, "С регенерации", "км", 62, 66, 1.0),
        mode21(OEM_FRAME_CMD, "Средн. 10 реген.", "км", 66, 70, 1.0),
        mode21(OEM_FRAME_CMD, "Пробег фильтра", "км", 74, 80, 1.0),
        mode21(OEM_FRAME_CMD, "Аддитив остаток", "мл", 44, 48, 1.0),
        mode21(OEM_FRAME_CMD, "Объём бачка аддитива", "мл", 40, 44, 1.0),
        mode21(OEM_FRAME_CMD, "REGEN активна", "", 61, 62, 1.0)
    )
}
