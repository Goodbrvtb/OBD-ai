package com.example.obdaiscanner

import android.content.Context
import org.json.JSONObject

/**
 * Полный OEM-каталог PSA (64 карты ЭБУ) + таблица распознавания `reco`
 * (identity → карта, 9369 номеров).
 * Индексы: hexStart=t/4, hexEnd=u/3, scale=y/5; Mode 21 + суффикс 8001.
 * Генератор: `tools/gen_psa_oem_full.py`.
 */
object PsaOemCatalog {

    data class OemProfile(
        val id: String,
        val title: String,
        val pids: List<PidDef>,
        /** Имя ЭБУ, напр. EDC17C10. */
        val ecu: String = "",
        /** Категория: 0=INJECTION, 1=CLIM, 2=MF DISPLAY, 4=STEER, 8=GEARBOX. */
        val category: Int = 0,
        val categoryName: String = ""
    ) {
        /** Mode 22 UDS-карты vs KWP Mode 21 (DPF). */
        val isMode22Map: Boolean
            get() = pids.any { it.command.uppercase().startsWith("22") }
        val isMode21Map: Boolean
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
     * Результат identify: 21FE / 2180 / 22F080 / 22F0FE → ASCII имя ЭБУ.
     * @param identityNumber 3 байта из среза (21FE: 48..54, 22F0FE: 50..56) — ключ
     *   таблицы распознавания `reco`; null, если срез не число.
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
    /** Сначала KWP identity, затем UDS DID. */
    val IDENTIFY_CMDS: List<String> = listOf("21FE", "2180", "22F080", "22F0FE")
    private const val ASSET = "psa_oem_catalog.json"
    private const val RECO_ASSET = "psa_oem_reco.json"

    /** WMI концерна PSA/Stellantis — синхронно с assets/vehicles/psa.json. */
    val PSA_WMI: List<String> = listOf(
        "VF3", "VF7", "VR3", "VR7", "UU1", "W0L", "W0V", "1C4", "VS7"
    )

    /** id марки PSA в `assets/vehicles/index.json` — «режим PSA» выбран вручную. */
    const val BRAND_ID = "psa"

    /** Бюджет автоподбора: не больше одной сигнатурной команды на карту. */
    private const val PROBE_BUDGET = 12
    /** Слепой поиск (identity неизвестна): шире бюджет + частые команды PSA первыми. */
    private const val PROBE_BUDGET_BLIND = 16
    private const val PROBE_TIMEOUT_MS = 900L
    /** Бюджет перебора каналов при пробе карт: молчащие каналы не должны съесть минуту. */
    private const val PROBE_CHANNELS_BUDGET_MS = 45_000L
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

    /** Таблица распознавания (reco): identity → карта. */
    private val recoByIdentity = HashMap<Int, String>()
    private val recoByName = HashMap<String, String>()

    /** Когда последний раз читали identity: не долбим ЭБУ одними и теми же DID. */
    @Volatile private var identityAtMs = 0L
    private const val IDENTITY_TTL_MS = 3 * 60 * 1000L

    /**
     * Канал OEM-диагностики, на котором ответил ЭБУ (CAN 6A8/665, KWP 8110F1, OBD 7DF).
     * По умолчанию — штатный OBD-канал: до автодетекта адресация не меняется.
     */
    @Volatile var activeChannel: PsaChannel = PsaChannels.obdFunctional()
        private set

    /** Канал подтверждён ответом ЭБУ — им можно пользоваться без повторного перебора. */
    @Volatile private var channelVerified = false

    /** Канал подтверждён кадрами ЭБУ (61/62 или 7F на верном адресе), не AT OK. */
    val isChannelVerified: Boolean get() = channelVerified

    /**
     * Категория ЭБУ: 0=INJECTION … 8=GEARBOX.
     * Задаётся на экране PSA-connect до identify.
     */
    @Volatile var ecuCategory: Int = PsaChannels.CATEGORY_INJECTION
        private set

    /** Идёт PSA bootstrap / identify — второй поток не стартует. */
    @Volatile private var busBusy = false

    /** Bootstrap уже выбрал карту в этой сессии — PsaActivity не гоняет повторный selectProfile. */
    @Volatile var bootstrapReady: Boolean = false
        private set

    /** Заголовок активного канала (для тестов и логов): 6A8 / 8110F1 / 7DF / 7E0. */
    val busHeader: String get() = activeChannel.header

    private const val PREFS_PROT = "psa_prot"

    /** Пауза между попытками prot_ (reference ~1000 ms). В тестах — 0. */
    @Volatile var protRotateDelayMs: Long = 1000L

    fun setEcuCategory(category: Int) {
        ecuCategory = category.coerceIn(0, PsaChannels.ECU_NAMES.lastIndex)
    }

    /** `prot_<ecu>`: индекс варианта протокола для категории. */
    fun savedProtIndex(context: Context, category: Int = ecuCategory): Int =
        context.getSharedPreferences(PREFS_PROT, Context.MODE_PRIVATE)
            .getInt("prot_$category", 0)

    fun saveProtIndex(context: Context, category: Int, index: Int) {
        context.getSharedPreferences(PREFS_PROT, Context.MODE_PRIVATE)
            .edit().putInt("prot_$category", index).apply()
    }

    /**
     * Захватить шину для одного PSA-потока. false — уже занята другим identify/scan.
     */
    fun tryBeginBusWork(tag: String): Boolean {
        synchronized(this) {
            if (busBusy) {
                DebugLog.w("PSA шина занята — пропуск [$tag]")
                return false
            }
            busBusy = true
            return true
        }
    }

    fun endBusWork() {
        busBusy = false
    }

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
        activeChannel = PsaChannels.obdFunctional()
        channelVerified = false
        bootstrapReady = false
        busBusy = false
        ecuCategory = PsaChannels.CATEGORY_INJECTION
        lastIdentity = EcuIdentity.EMPTY
        activeProfileId = if (profiles.any { it.id == "v" }) "v"
        else profiles.firstOrNull()?.id ?: "v"
    }

    /** Карта активного профиля (нужна для выбора канала по категории). */
    fun activeProfileOrNull(): OemProfile? =
        profiles.firstOrNull { it.id == activeProfileId }

    /**
     * Порядок каналов для текущего ЭБУ: подтверждённый в этой сессии — первым,
     * затем CAN/K-line, в конце — штатный OBD.
     * По умолчанию уважает [lockedProtocol] (на CAN-машине не трогаем KWP).
     * PSA bootstrap крутит KWP через [PsaChannels.channelForProt], не через этот список.
     */
    fun candidateChannels(
        obd: ObdManager,
        deep: Boolean = false,
        allowKwpOnCan: Boolean = false
    ): List<PsaChannel> {
        val category = if (ecuCategory in PsaChannels.ECU_NAMES.indices) ecuCategory
        else PsaChannels.categoryOf(activeProfileOrNull())
        return PsaChannels.candidates(
            category = category,
            protocol = if (allowKwpOnCan) null else obd.lockedProtocol,
            deep = deep,
            preferredId = if (channelVerified) activeChannel.id else null,
            allowKwpOnCan = allowKwpOnCan
        )
    }

    /** Выставить активный канал (идемпотентно) — вызывается каждым циклом опроса. */
    fun prepareActiveBus(obd: ObdManager): String {
        val applied = obd.preparePsaOemBus(activeChannel)
        if (!applied) channelVerified = false
        return activeChannel.label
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

    /** Только OEM-карта (без Mode 01) — основной список датчиков PSA режима. */
    fun oemSensorsOnly(context: Context): List<PidDef> = oemPids(context)

    /** Подпись в спиннере: категория · ЭБУ · тип карты, при известном ЭБУ — имя сверху. */
    fun displayTitle(profile: OemProfile, identity: EcuIdentity = lastIdentity): String {
        val kind = when {
            profile.isMode22Map -> "UDS"
            profile.isMode21Map -> "DPF"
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
     * Identify: 21FE / 2180 / 22F080 / 22F0FE → имя семейства ЭБУ.
     * Метка по рангу: известное семейство (EDC/MED/SID/DCM…) важнее номера.
     */
    fun identifyEcu(obd: ObdManager, reuseRecent: Boolean = true): EcuIdentity {
        if (reuseRecent && lastIdentity.isKnown &&
            System.currentTimeMillis() - identityAtMs < IDENTITY_TTL_MS
        ) {
            DebugLog.d("PSA identify: reuse ${lastIdentity.label}")
            return lastIdentity
        }
        val channels = candidateChannels(obd)
        DebugLog.sep("PSA identify: ${channels.size} каналов")
        DebugLog.i(
            "PSA identify: ЭБУ=${PsaChannels.ECU_NAMES.getOrElse(ecuCategory) { "?" }} " +
                "порядок [${channels.joinToString(" → ") { it.label }}]"
        )
        var hit: ChannelIdentifyHit? = null
        for (channel in channels) {
            hit = identifyOnChannel(obd, channel)
            if (hit.positive > 0 || hit.refusals > 0) break
            hit = null
        }
        return finishIdentify(obd, hit, restoreIfSilent = true)
    }

    private data class ChannelIdentifyHit(
        val channel: PsaChannel,
        val frames: Map<String, String>,
        val label: String,
        val cmd: String,
        val positive: Int,
        val refusals: Int,
        /** true если 21FE дал NODATA/ERROR/BUSY (нужна ротация prot_). */
        val identify21FeFailed: Boolean
    )

    /**
     * Один канал: apply → сессия → identify-команды.
     * Не меняет [channelVerified], если тишина (для ротации prot_ снаружи).
     */
    private fun identifyOnChannel(obd: ObdManager, channel: PsaChannel): ChannelIdentifyHit {
        val t0 = System.currentTimeMillis()
        obd.applyPsaChannel(channel)
        if (!channel.isObd) obd.enterPsaDiagnosticSession(channel)
        val frames = linkedMapOf<String, String>()
        val perCmd = StringBuilder()
        var label = ""
        var cmd = ""
        var rank = Int.MIN_VALUE
        var positive = 0
        var refusals = 0
        var feFailed = false
        for (c in IDENTIFY_CMDS) {
            val raw = try {
                obd.sendCommand(c, timeoutMs = 1500).replace(" ", "").uppercase()
            } catch (_: Exception) {
                ""
            }
            perCmd.append(c).append('=')
                .append(raw.take(18).ifBlank { "(пусто)" }).append(' ')
            if (raw.isBlank()) {
                if (c == "21FE") feFailed = true
                continue
            }
            frames.putIfAbsent(c, raw)
            if (!isPositiveFrame(raw, c)) {
                val digits = raw.filter { it in '0'..'9' || it in 'A'..'F' }
                if (isNegativeResponse(digits)) refusals++
                if (c == "21FE" && isIdentifyBusFailure(raw)) feFailed = true
                continue
            }
            positive++
            for (candidate in identityCandidates(raw, c)) {
                val cleaned = normalizeEcuLabel(candidate)
                if (cleaned.length < 3) continue
                val r = identityRank(cleaned, c)
                if (r > rank) {
                    rank = r
                    label = cleaned
                    cmd = c
                }
            }
        }
        val ms = System.currentTimeMillis() - t0
        if (positive == 0 && refusals == 0) {
            DebugLog.d("PSA identify [${channel.label}] $ms ms: ${perCmd.toString().trim()}")
            if (frames["21FE"].isNullOrBlank() ||
                frames["21FE"]?.let { isIdentifyBusFailure(it) } == true
            ) {
                feFailed = true
            }
        } else if (positive == 0 && refusals > 0) {
            DebugLog.w(
                "PSA identify [${channel.label}]: ЭБУ ответил отказом ($refusals) — " +
                    "адрес верный, канал подтверждён; нужен вход в сессию (10C0/10A4/1003) или другой сервис"
            )
        } else {
            DebugLog.i(
                "PSA identify [${channel.label}] $ms ms: ${perCmd.toString().trim()}\n" +
                    "  ответов=$positive/${IDENTIFY_CMDS.size} метка=${label.ifBlank { "—" }} " +
                    "rank=$rank через ${cmd.ifBlank { "—" }}"
            )
        }
        return ChannelIdentifyHit(channel, frames, label, cmd, positive, refusals, feFailed)
    }

    /** NODATA / UNABLE / ERROR / BUSY / DATA — сигнал крутить prot_ (reference). */
    private fun isIdentifyBusFailure(raw: String): Boolean {
        val up = raw.uppercase()
        return up.contains("NODATA") || up.contains("NO DATA") ||
            up.contains("UNABLE") || up.contains("ERROR") ||
            up.contains("BUSY") || up.contains("STOPPED") ||
            (up.contains("DATA") && !up.contains("61") && !up.contains("62"))
    }

    private fun finishIdentify(
        obd: ObdManager,
        hit: ChannelIdentifyHit?,
        restoreIfSilent: Boolean
    ): EcuIdentity {
        var rawByCmd: Map<String, String> = emptyMap()
        var bestLabel = ""
        var bestCmd = ""
        var answered = 0

        if (hit != null && (hit.positive > 0 || hit.refusals > 0)) {
            rawByCmd = hit.frames
            bestLabel = hit.label
            bestCmd = hit.cmd
            answered = hit.positive
            activeChannel = hit.channel
            channelVerified = true
            DebugLog.i(
                if (hit.positive > 0) "PSA канал подтверждён ЭБУ: ${hit.channel.label}"
                else "PSA канал подтверждён ЭБУ (7F): ${hit.channel.label}"
            )
        } else {
            activeChannel = PsaChannels.obdFunctional()
            channelVerified = false
            DebugLog.w("PSA identify: ни один канал не ответил")
            if (restoreIfSilent) {
                obd.restoreObdBusAfterPsa()
                obd.adapterStateLine()
            }
        }

        if (answered > 0) {
            DebugLog.i(
                "PSA identity: канал ${activeChannel.label} (${answered}/${IDENTIFY_CMDS.size} ответов)"
            )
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
                    "id=${identity.identityHex ?: "—"} bus=${activeChannel.label}"
            )
        } else {
            val preview = rawByCmd.entries.joinToString("; ") { (c, r) ->
                "$c→${r.take(28).ifBlank { "—" }}"
            }.ifBlank { "нет кадров" }
            DebugLog.w("PSA identify: метка не получена, bus=${activeChannel.label}, $preview")
            WorkLog.append("PSA identity: не опознан, bus=${activeChannel.label}, $preview")
        }
        return identity
    }

    /** 3 байта из срезов (21FE: 48..54, 22F0FE: 50..56) — ключ таблицы reco. */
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

    /** Срезы по символам hex-кадра (start включительно, end исключительно):
     * 21FE/22F0FE — 3-байтовый номер ЭБУ, 2180/22F080 — 5-байтовая ASCII-метка.
     */
    internal fun identitySlices(command: String): List<Pair<Int, Int>> =
        when (command.uppercase()) {
            "21FE" -> listOf(48 to 54)
            "22F0FE" -> listOf(50 to 56)
            "2180" -> listOf(20 to 30, 6 to 16)
            "22F080" -> listOf(22 to 32, 8 to 18)
            else -> emptyList()
        }

    @Deprecated("Use identitySlices", ReplaceWith("identitySlices(command)"))
    internal fun fapIdentitySlices(command: String): List<Pair<Int, Int>> =
        identitySlices(command)

    /** Кандидаты в метку ЭБУ: полезная нагрузка после маркера + срезы. */
    internal fun identityCandidates(hexRaw: String, command: String): List<String> {
        val digits = hexRaw.filter { it in '0'..'9' || it in 'A'..'F' }
        val out = LinkedHashSet<String>()
        extractAsciiPayload(hexRaw, positiveMarker(command))?.let { out += it }
        identitySlices(command).forEach { (from, to) ->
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

    data class BootstrapResult(
        val identity: EcuIdentity,
        val profile: OemProfile,
        val score: Int,
        val channelVerified: Boolean,
        val channelLabel: String,
        val note: String
    )

    /**
     * PSA bootstrap: категория ЭБУ → ротация prot_ (CAN↔KWP) → identify → reco/карта.
     * Без Mode 01 и без параллельного discoverSupportedPids.
     */
    fun psaBootstrap(
        context: Context,
        obd: ObdManager,
        category: Int = ecuCategory
    ): BootstrapResult? {
        if (!tryBeginBusWork("psaBootstrap")) return null
        return try {
            ensureLoaded(context)
            setEcuCategory(category)
            val mod = PsaChannels.protModulus(category)
            val startProt = savedProtIndex(context, category).coerceIn(0, mod - 1)
            DebugLog.sep("PSA bootstrap")
            DebugLog.i(
                "PSA: ЭБУ=${PsaChannels.ECU_NAMES.getOrElse(category) { "?" }} " +
                    "prot_$category start=$startProt (mod=$mod)"
            )

            var identity = EcuIdentity.EMPTY
            var hit: ChannelIdentifyHit? = null
            for (attempt in 0 until mod) {
                val prot = (startProt + attempt) % mod
                saveProtIndex(context, category, prot)
                val channel = PsaChannels.channelForProt(category, prot)
                DebugLog.i("PSA bootstrap: prot_$category=$prot → ${channel.label}")
                hit = identifyOnChannel(obd, channel)
                if (hit.positive > 0 || hit.refusals > 0) {
                    identity = finishIdentify(obd, hit, restoreIfSilent = false)
                    break
                }
                // Тишина / fail 21FE → следующая prot_ после паузы (reference e()+d(1000)).
                DebugLog.w(
                    "PSA bootstrap: молчит ${channel.label} " +
                        "(21FE fail=${hit.identify21FeFailed}) → следующий prot_"
                )
                hit = null
                val delay = protRotateDelayMs
                if (attempt < mod - 1 && delay > 0) Thread.sleep(delay)
            }

            if (!channelVerified) {
                // Deep: остальные CAN ЭБУ (prot 0), без Mode 01.
                DebugLog.i("PSA bootstrap: deep по другим ЭБУ")
                val primaryHeader = PsaChannels.channelForProt(category, 0).header
                val deepChannels = PsaChannels.ECU_NAMES.indices
                    .filter { it != category }
                    .map { PsaChannels.canForEcu(it, atvMode = 0) }
                    .filter { it.header != primaryHeader }
                for (channel in deepChannels) {
                    hit = identifyOnChannel(obd, channel)
                    if (hit.positive > 0 || hit.refusals > 0) {
                        identity = finishIdentify(obd, hit, restoreIfSilent = false)
                        break
                    }
                    hit = null
                }
            }

            if (!channelVerified) {
                identity = finishIdentify(obd, null, restoreIfSilent = true)
                val next = (startProt + 1) % mod
                saveProtIndex(context, category, next)
                DebugLog.w("PSA bootstrap: каналы молчат → prot_$category=$next")
            }

            // Проба карты не должна перезаписать успех identify (лог #8).
            val identifyVerified = channelVerified
            val identifyChannel = activeChannel
            val (profile, score) = autoSelectProfileScored(context, obd, identity)
            if (identifyVerified && !channelVerified) {
                channelVerified = true
                activeChannel = identifyChannel
                DebugLog.w(
                    "PSA bootstrap: восстановлен канал identify ${identifyChannel.label} " +
                        "после пробы"
                )
            }
            bootstrapReady = true
            val verified = channelVerified || identifyVerified
            val note = buildString {
                append("PSA: ${identity.label} (${identity.family}) → карта ${profile.id}, ")
                append("${profile.pids.size} PID, score=$score, ")
                append(
                    when {
                        verified && identity.isKnown ->
                            "канал подтверждён ЭБУ: ${activeChannel.label}"
                        verified ->
                            "канал подтверждён ЭБУ: ${activeChannel.label} (метка не в reco)"
                        else ->
                            "ЭБУ не ответил на PSA-каналах, bus=${activeChannel.label}"
                    }
                )
            }
            DebugLog.i(note)
            WorkLog.append(note)
            BootstrapResult(
                identity = identity,
                profile = profile,
                score = score,
                channelVerified = verified,
                channelLabel = activeChannel.label,
                note = note
            )
        } finally {
            endBusWork()
        }
    }

    @Deprecated("Use psaBootstrap", ReplaceWith("psaBootstrap(context, obd, category)"))
    fun fapBootstrap(
        context: Context,
        obd: ObdManager,
        category: Int = ecuCategory
    ): BootstrapResult? = psaBootstrap(context, obd, category)

    fun autoSelectProfile(
        context: Context,
        obd: ObdManager,
        identity: EcuIdentity = lastIdentity
    ): OemProfile = autoSelectProfileScored(context, obd, identity).first

    /**
     * Автовыбор карты + счёт (сколько датчиков карты декодировалось из проб).
     *
     * Порядок: выученный кэш по метке ЭБУ → совпадение id карты с меткой →
     * проба сигнатурных команд по одной на карту с ранним выходом.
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

        // Таблица распознавания: номер/имя ЭБУ → карта, без единой пробы.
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
        val profile: OemProfile?,
        /** Перебранные каналы (CAN-таблица + K-line + OBD) — для лога и экрана. */
        val channelsTried: List<String> = emptyList()
    )

    /**
     * Глубокий поиск: перебирает ВСЕ команды каталога (а не только 12 сигнатурных)
     * на каналах PSA (CAN 6A8/665, 9 адресов ЭБУ, K-line 8110F1), в конце — OBD 7DF/7E0.
     * Возвращает всё, что ответило, и лучшую карту.
     */
    fun deepProbe(
        obd: ObdManager,
        timeoutMs: Long = 700,
        budgetMs: Long = 60_000,
        allChannels: Boolean = true
    ): DeepProbeResult {
        val cmds = allCommands()
        val frames = linkedMapOf<String, String>()
        val answered = mutableListOf<Pair<String, String>>()
        val tried = mutableListOf<String>()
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

        var hits = 0
        val deepChannels = candidateChannels(obd, deep = allChannels)
        DebugLog.sep("PSA deep: ${deepChannels.size} каналов × ${cmds.size} команд")
        for (channel in deepChannels) {
            if (System.currentTimeMillis() > deadline) {
                DebugLog.w("PSA deep: бюджет ${budgetMs} ms исчерпан на ${channel.label}")
                break
            }
            val t0 = System.currentTimeMillis()
            obd.applyPsaChannel(channel)
            if (!channel.isObd) obd.enterPsaDiagnosticSession(channel)
            tried += channel.label
            hits = sweep()
            DebugLog.d(
                "PSA deep [${channel.label}]: +$hits ответов за ${System.currentTimeMillis() - t0} ms"
            )
            if (hits > 0) {
                activeChannel = channel
                channelVerified = true
                DebugLog.i("PSA канал подтверждён ЭБУ (deep): ${channel.label}")
                break
            }
        }
        if (hits == 0) {
            DebugLog.w("PSA deep: молчат все каналы ($tried)")
            obd.adapterStateLine()
        }
        val best = chooseByProbes(frames, lastIdentity)
        DebugLog.i(
            "PSA deep: ${answered.size}/${cmds.size} ответили, bus=${activeChannel.label}, " +
                "каналы=$tried, карта=${best?.id ?: "—"}"
        )
        return DeepProbeResult(cmds.size, activeChannel.label, answered, best, tried)
    }

    /** Проба сигнатурных команд; каналы перебираются, пока хоть один не ответит. */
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
        // Если identify уже подтвердил канал — не крутим sibling с ATCRA и не уходим на 7DF
        // (лог #8: повтор ATCRA убивал ответы).
        val channels = if (channelVerified) {
            listOf(activeChannel)
        } else {
            candidateChannels(obd)
        }
        DebugLog.i("PSA проба: каналы [${channels.joinToString(" → ") { it.label }}]")
        val hadVerified = channelVerified
        val verifiedChannel = activeChannel
        val deadline = System.currentTimeMillis() + PROBE_CHANNELS_BUDGET_MS
        for ((index, channel) in channels.withIndex()) {
            if (System.currentTimeMillis() > deadline) {
                DebugLog.w("PSA проба: бюджет каналов исчерпан, не проверено ${channels.size - index}")
                obd.adapterStateLine()
                break
            }
            val t0 = System.currentTimeMillis()
            obd.applyPsaChannel(channel)
            if (!channel.isObd) obd.enterPsaDiagnosticSession(channel)
            val frames = runProbePlan(obd, plan, identity)
            val ms = System.currentTimeMillis() - t0
            if (frames.isEmpty()) {
                DebugLog.d("PSA проба [${channel.label}]: 0/${plan.size} ответов за $ms ms")
                continue
            }
            DebugLog.i(
                "PSA проба [${channel.label}]: ${frames.size}/${plan.size} ответов за $ms ms, " +
                    "кадры=${frames.keys.joinToString(",")}"
            )
            activeChannel = channel
            channelVerified = true
            DebugLog.i("PSA канал подтверждён ЭБУ (проба): ${channel.label}")
            return frames
        }
        if (hadVerified) {
            // Identify уже нашёл ЭБУ — не обнуляем verified и не уходим на OBD 7DF.
            activeChannel = verifiedChannel
            channelVerified = true
            DebugLog.w(
                "PSA проба: кадры не набраны на ${verifiedChannel.label}, " +
                    "но канал identify сохранён"
            )
            obd.applyPsaChannel(verifiedChannel)
            if (!verifiedChannel.isObd) obd.enterPsaDiagnosticSession(verifiedChannel)
            return emptyMap()
        }
        // Никто не ответил и identify не подтверждал — штатная OBD-адресация.
        DebugLog.w("PSA проба: молчат все каналы (${channels.joinToString { it.label }})")
        obd.adapterStateLine()
        activeChannel = PsaChannels.obdFunctional()
        channelVerified = false
        obd.restoreObdBusAfterPsa()
        return emptyMap()
    }

    private fun runProbePlan(
        obd: ObdManager,
        plan: List<String>,
        identity: EcuIdentity
    ): Map<String, String> {
        val frames = linkedMapOf<String, String>()
        // Что именно пришло вместо ответа: «NODATA» и «7F 21 12» — разные диагнозы.
        val misses = mutableListOf<String>()
        var refusals = 0
        for (cmd in plan) {
            val raw = try {
                obd.sendCommand(cmd, timeoutMs = PROBE_TIMEOUT_MS)
                    .replace(" ", "").uppercase()
            } catch (_: Exception) {
                misses += "$cmd=исключение"
                continue
            }
            if (!isPositiveFrame(raw, cmd)) {
                val digits = raw.filter { it in '0'..'9' || it in 'A'..'F' }
                if (raw.isNotBlank() && isNegativeResponse(digits)) refusals++
                misses += "$cmd=${raw.take(18).ifBlank { "(пусто)" }}"
                continue
            }
            frames[cmd] = raw
            val best = chooseByProbes(frames, identity) ?: continue
            val matched = matchedCount(best, frames)
            val coverage = matched.toDouble() / best.pids.size.coerceAtLeast(1)
            if (matched >= EARLY_MATCH && coverage >= EARLY_COVERAGE) {
                DebugLog.i("PSA проба: ранний выход на ${best.id} ($matched/${best.pids.size})")
                break
            }
        }
        if (frames.isEmpty()) {
            val channel = obd.psaChannel?.label ?: "?"
            DebugLog.d(
                "PSA проба [$channel]: ответов нет, было: " +
                    misses.take(8).joinToString(" ").ifBlank { "—" }
            )
            // 7F <SID> <код>: адрес и канал верные, но сервис/сессия не приняты.
            if (refusals > 0) {
                DebugLog.w(
                    "PSA проба [$channel]: ЭБУ ответил отказом ($refusals из ${plan.size}) — " +
                        "канал верный, нужен вход в сессию (10C0/10A4/1003) или другой сервис"
                )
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
        if (!identity.preferMode22 && prof.isMode21Map) score += 8
        when (identity.family) {
            "DCM", "SID" -> if (prof.isMode21Map) score += 4
            "EDC17", "MED17", "MD1" -> if (prof.isMode22Map) score += 4
        }
        return score
    }

    private fun familyRank(prof: OemProfile, identity: EcuIdentity): Int = when {
        identity.preferMode22 && prof.isMode22Map -> 0
        !identity.preferMode22 && prof.isMode21Map -> 0
        identity.preferMode22 && prof.isMode21Map -> 2
        !identity.preferMode22 && prof.isMode22Map -> 2
        else -> 1
    }

    private fun fallbackProfile(identity: EcuIdentity): OemProfile? {
        if (identity.preferMode22) {
            return profiles.filter { it.isMode22Map }.maxByOrNull { it.pids.size }
        }
        // Неизвестный ЭБУ: дефолтная DPF-карта PSA (EDC17C10_BR2 = v), иначе самая широкая Mode 21.
        profiles.firstOrNull { it.id == "v" && it.isMode21Map }?.let { return it }
        return profiles.filter { it.isMode21Map }.maxByOrNull { it.pids.size }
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
        val digits = raw.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }
        return resolvePayloadMarker(digits, command) != null
    }

    /**
     * Маркер полезной нагрузки: штатный `61xx`/`62xxxx`, либо PSA-quirk **`61FF`**
     * для Mode 21 (лог #8: `21C38001` → `61FF…` вместо `61C3`).
     * null — маркера нет.
     */
    fun resolvePayloadMarker(digits: String, command: String): String? {
        val marker = positiveMarker(command)
        if (marker.isEmpty()) return ""
        if (payloadStart(digits, marker) != null) return marker
        val cmd = command.uppercase()
        if (cmd.startsWith("21") && payloadStart(digits, "61FF") != null) return "61FF"
        return null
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
        val marker = resolvePayloadMarker(digits, def.command) ?: return null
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
        ObdSession.brandId.equals(BRAND_ID, ignoreCase = true) ||
            ObdSession.profileLabel.contains("PSA", ignoreCase = true) ||
            looksLikePsaVin(ObdSession.vin)

    /** Марка PSA выбрана вручную на экране «Подключение» — пользователь уже в PSA-режиме. */
    fun isPsaBrandChosen(brandId: String?): Boolean =
        brandId.equals(BRAND_ID, ignoreCase = true)

    /**
     * Спрашивать ли «открыть окно PSA или продолжить в универсальном OBD».
     * При ручном выборе марки PSA не спрашиваем: предлагать уход в универсальный
     * (авто) режим незачем — сразу открываем PSA.
     */
    fun needsPsaOffer(chosenBrandId: String?): Boolean = !isPsaBrandChosen(chosenBrandId)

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
