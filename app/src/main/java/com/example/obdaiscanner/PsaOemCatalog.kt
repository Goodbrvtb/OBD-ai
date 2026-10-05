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
    )

    const val OEM_FRAME_CMD = "21CB8001"
    private const val ASSET = "psa_oem_catalog.json"

    @Volatile private var loaded = false
    private var profiles: List<OemProfile> = emptyList()
    var activeProfileId: String = "v"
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

    /**
     * Автовыбор профиля: шлём уникальные команды, считаем сколько PID декодируется
     * в разумном диапазоне относительно max из scale/offset.
     */
    fun autoSelectProfile(context: Context, obd: ObdManager): OemProfile {
        ensureLoaded(context)
        if (profiles.isEmpty()) return activeProfile(context)
        obd.preparePsaOemBus()
        val frames = linkedMapOf<String, String>()
        val cmds = profiles.asSequence()
            .flatMap { it.pids.asSequence() }
            .map { it.command.uppercase() }
            .filter { it.startsWith("21") || it.startsWith("22") }
            .distinct()
            .take(24) // не долбим шину всеми DID сразу
            .toList()
        for (cmd in cmds) {
            try {
                val raw = obd.sendCommand(cmd, 1800).replace(" ", "").uppercase()
                if (raw.isNotBlank() && !raw.contains("NODATA") && !raw.contains("ERROR") &&
                    !raw.contains("?") && !raw.contains("7F")
                ) {
                    frames[cmd] = raw
                }
            } catch (_: Exception) {
            }
        }
        var best: OemProfile? = null
        var bestScore = -1
        for (prof in profiles) {
            var score = 0
            for (def in prof.pids) {
                val hex = frames[def.command.uppercase()] ?: continue
                val v = decodeSlice(def, hex) ?: continue
                if (v.isFinite() && v > -200 && v < 1_000_000) score++
            }
            if (score > bestScore) {
                bestScore = score
                best = prof
            }
        }
        val chosen = best ?: profiles.firstOrNull { it.id == "v" } ?: profiles.first()
        activeProfileId = chosen.id
        DebugLog.i("PsaOemCatalog autoSelect → ${chosen.id} score=$bestScore frames=${frames.size}")
        return chosen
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
