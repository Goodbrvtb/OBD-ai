package com.example.obdaiscanner

import android.content.Context
import org.json.JSONObject

/**
 * Полный OEM-каталог PSA (из карт ECU стороннего сканера).
 * Индексы: hexStart=t/4, hexEnd=u/3, scale=y/5; Mode 21 + суффикс 8001.
 */
object PsaOemCatalog {

    data class OemProfile(
        val id: String,
        val title: String,
        val pids: List<PidDef>
    ) {
        /** Mode 22 UDS-карты vs KWP Mode 21 (DPF/FAP). */
        val isMode22Map: Boolean
            get() = pids.any { it.command.uppercase().startsWith("22") }
        val isMode21FapMap: Boolean
            get() = pids.any {
                val c = it.command.uppercase()
                c.startsWith("21CB") || c.startsWith("21C9") || c.startsWith("21CA")
            }
    }

    /**
     * Результат FAP-style identify: 21FE / 2180 / 22F080 / 22F0FE → ASCII имя ЭБУ.
     */
    data class EcuIdentity(
        val label: String,
        val family: String,
        val sourceCmd: String,
        val rawByCmd: Map<String, String>,
        val preferMode22: Boolean
    ) {
        val isKnown: Boolean get() = label.isNotBlank() && label != "—"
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

    @Volatile private var loaded = false
    private var profiles: List<OemProfile> = emptyList()
    var activeProfileId: String = "v"
        private set
    @Volatile
    var lastIdentity: EcuIdentity = EcuIdentity.EMPTY
        private set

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
                    list += OemProfile(o.getString("id"), o.getString("title"), pids)
                }
                profiles = list
                if (profiles.none { it.id == activeProfileId }) {
                    activeProfileId = profiles.firstOrNull()?.id ?: "v"
                }
                loaded = true
                DebugLog.i("PsaOemCatalog: ${profiles.size} профилей, " +
                    "${profiles.sumOf { it.pids.size }} PID")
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
        (oemPids(context) + MODE01_CORE).distinctBy { it.name }

    fun allSensors(): List<PidDef> =
        (OEM_21CB + MODE01_CORE).distinctBy { it.name }

    /** Подпись в спиннере: семейство карты + id, при известном ЭБУ — имя сверху. */
    fun displayTitle(profile: OemProfile, identity: EcuIdentity = lastIdentity): String {
        val kind = when {
            profile.isMode22Map -> "UDS"
            profile.isMode21FapMap -> "DPF"
            else -> "OEM"
        }
        val base = "$kind · ${profile.id} (${profile.pids.size})"
        return if (identity.isKnown && profile.id == activeProfileId) {
            "${identity.label} · $base"
        } else {
            base
        }
    }

    /**
     * FAP-style identify: 21FE / 2180 / 22F080 / 22F0FE → ASCII (EDC17C10, DCM…).
     * Шина: ATH0 + ATSH7DF без ATCRA.
     */
    fun identifyEcu(obd: ObdManager): EcuIdentity {
        obd.preparePsaOemBus()
        val rawByCmd = linkedMapOf<String, String>()
        var bestLabel = ""
        var bestCmd = ""
        var preferMode22 = false
        for (cmd in IDENTIFY_CMDS) {
            try {
                val raw = obd.sendCommand(cmd, timeoutMs = 1500).replace(" ", "").uppercase()
                rawByCmd[cmd] = raw
                if (!isPositiveFrame(raw)) continue
                val ascii = extractAsciiPayload(raw, positiveMarker(cmd)) ?: continue
                val cleaned = normalizeEcuLabel(ascii)
                if (cleaned.length < 3) continue
                // Предпочитаем более длинную/информативную строку; UDS DID важнее короткого KWP
                val better = cleaned.length > bestLabel.length ||
                    (cleaned.length == bestLabel.length && cmd.startsWith("22"))
                if (better || bestLabel.isEmpty()) {
                    bestLabel = cleaned
                    bestCmd = cmd
                    preferMode22 = cmd.startsWith("22") ||
                        cleaned.contains("EDC", ignoreCase = true) ||
                        cleaned.contains("MED", ignoreCase = true)
                }
            } catch (_: Exception) {
            }
        }
        val identity = if (bestLabel.isEmpty()) {
            EcuIdentity.EMPTY.copy(rawByCmd = rawByCmd)
        } else {
            EcuIdentity(
                label = bestLabel,
                family = familyFromLabel(bestLabel),
                sourceCmd = bestCmd,
                rawByCmd = rawByCmd,
                preferMode22 = preferMode22 || bestLabel.contains("EDC", true) ||
                    bestLabel.contains("MED", true)
            )
        }
        lastIdentity = identity
        ObdSession.psaEcuIdentity = identity.label
        DebugLog.i(
            "PSA identify → ${identity.label} family=${identity.family} " +
                "via ${identity.sourceCmd} mode22=${identity.preferMode22}"
        )
        return identity
    }

    /** Identify + автовыбор карты OEM. */
    fun selectProfile(context: Context, obd: ObdManager): SelectResult {
        ensureLoaded(context)
        val identity = identifyEcu(obd)
        val chosen = autoSelectProfile(context, obd, identity)
        return SelectResult(chosen, identity, scoreProfile(chosen, emptyMap(), identity))
    }

    /**
     * Автовыбор профиля: уникальные команды → сколько PID декодируется + бонус по identity.
     */
    fun autoSelectProfile(
        context: Context,
        obd: ObdManager,
        identity: EcuIdentity = lastIdentity
    ): OemProfile {
        ensureLoaded(context)
        if (profiles.isEmpty()) return activeProfile(context)
        obd.preparePsaOemBus()

        // Точное совпадение id карты с меткой ЭБУ (напр. C0065r)
        val exact = profiles.firstOrNull {
            it.id.equals(identity.label, ignoreCase = true) ||
                identity.label.contains(it.id, ignoreCase = true) && it.id.length >= 4
        }
        if (exact != null && identity.isKnown) {
            activeProfileId = exact.id
            DebugLog.i("PsaOemCatalog autoSelect exact → ${exact.id} by ${identity.label}")
            return exact
        }

        val frames = linkedMapOf<String, String>()
        val cmds = profiles.asSequence()
            .flatMap { it.pids.asSequence() }
            .map { it.command.uppercase() }
            .filter { it.startsWith("21") || it.startsWith("22") }
            .distinct()
            .take(24)
            .toList()
        for (cmd in cmds) {
            try {
                val raw = obd.sendCommand(cmd, 1800).replace(" ", "").uppercase()
                if (isPositiveFrame(raw)) frames[cmd] = raw
            } catch (_: Exception) {
            }
        }
        var best: OemProfile? = null
        var bestScore = Int.MIN_VALUE
        for (prof in profiles) {
            val score = scoreProfile(prof, frames, identity)
            if (score > bestScore) {
                bestScore = score
                best = prof
            }
        }
        val chosen = best
            ?: profiles.firstOrNull { if (identity.preferMode22) it.isMode22Map else it.isMode21FapMap }
            ?: profiles.firstOrNull { it.id == "v" }
            ?: profiles.first()
        activeProfileId = chosen.id
        DebugLog.i(
            "PsaOemCatalog autoSelect → ${chosen.id} score=$bestScore " +
                "frames=${frames.size} id=${identity.label}"
        )
        return chosen
    }

    internal fun scoreProfile(
        prof: OemProfile,
        frames: Map<String, String>,
        identity: EcuIdentity
    ): Int {
        var score = 0
        for (def in prof.pids) {
            val hex = frames[def.command.uppercase()] ?: continue
            val v = decodeSlice(def, hex) ?: continue
            if (v.isFinite() && v > -200 && v < 1_000_000) score++
        }
        if (identity.isKnown) {
            if (identity.preferMode22 && prof.isMode22Map) score += 8
            if (!identity.preferMode22 && prof.isMode21FapMap) score += 8
            when (identity.family) {
                "DCM", "SID" -> if (prof.isMode21FapMap) score += 4
                "EDC17", "MED17", "MD1" -> if (prof.isMode22Map) score += 4
            }
        }
        return score
    }

    fun isPositiveFrame(raw: String): Boolean {
        val up = raw.replace(" ", "").uppercase()
        return up.isNotBlank() &&
            !up.contains("NODATA") &&
            !up.contains("ERROR") &&
            !up.contains("?") &&
            !up.contains("UNABLE") &&
            !up.contains("STOPPED") &&
            !up.contains("7F")
    }

    /** ASCII после маркера положительного ответа (61xx / 62xxxx). */
    fun extractAsciiPayload(hexRaw: String, marker: String): String? {
        val digits = hexRaw.filter { it in '0'..'9' || it in 'A'..'F' }
        if (digits.length < 4) return null
        val base = if (marker.isNotEmpty()) {
            digits.indexOf(marker).let { if (it >= 0) it + marker.length else 0 }
        } else 0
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
        val digits = hexRaw.filter { it in '0'..'9' || it in 'A'..'F' }
        val marker = positiveMarker(def.command)
        val base = digits.indexOf(marker).let { if (it >= 0) it else 0 }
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

    fun isPsaSession(): Boolean =
        ObdSession.brandId.equals("psa", ignoreCase = true) ||
            ObdSession.profileLabel.contains("PSA", ignoreCase = true) ||
            ObdSession.vin?.uppercase()?.let {
                it.startsWith("VF3") || it.startsWith("VF7") ||
                    it.startsWith("VR3") || it.startsWith("VR7")
            } == true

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
