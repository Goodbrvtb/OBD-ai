package com.example.obdaiscanner

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * JSON-профили OEM Mode 22 (assets/ecu_profiles/).
 * Схема PID: command, name, unit, bytes, scale, offset, signed, hint.
 */
data class EcuProfile(
    val id: String,
    val title: String,
    val description: String,
    val requestHeader: String,
    val responseFilter: String?,
    val vinPrefixes: List<String>,
    val detectCommands: List<String>,
    val pids: List<PidDef>,
    /**
     * Строка инициализации ELM327 именно для этого блока (ATSP/ATSH/ATIB…).
     * Применяется после ATSH профиля; пусто — штатная инициализация приложения.
     */
    val initSequence: List<String> = emptyList()
)

object EcuProfiles {

    private const val INDEX = "ecu_profiles/index.json"
    @Volatile private var cached: List<EcuProfile>? = null

    fun all(context: Context): List<EcuProfile> {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val loaded = loadAll(context.applicationContext)
            cached = loaded
            return loaded
        }
    }

    fun byId(context: Context, id: String): EcuProfile? =
        all(context).firstOrNull { it.id.equals(id, true) }

    fun matchByVin(context: Context, vin: String?): EcuProfile? {
        if (vin.isNullOrBlank() || vin.length < 3) return null
        val wmi = vin.take(3).uppercase()
        return all(context).firstOrNull { p ->
            p.vinPrefixes.any { wmi.startsWith(it.uppercase()) || vin.uppercase().startsWith(it.uppercase()) }
        }
    }

    fun toPidDef(
        command: String,
        name: String,
        unit: String,
        bytes: Int = 2,
        decode: PidDef.Decode = PidDef.Decode.MODE22,
        scale: Double = 1.0,
        offset: Double = 0.0,
        signed: Boolean = false,
        hint: String = "",
        candidate: Boolean = false
    ): PidDef = PidDef(
        command = command.uppercase(),
        name = name,
        unit = unit,
        bytes = bytes.coerceAtLeast(1),
        decode = decode,
        hint = hint,
        candidate = candidate,
        formula = { raw -> decodeBytes(raw, bytes, scale, offset, signed) }
    )

    private fun decodeBytes(
        raw: List<Int>,
        bytes: Int,
        scale: Double,
        offset: Double,
        signed: Boolean
    ): Double? {
        if (raw.isEmpty()) return null
        val need = bytes.coerceAtLeast(1)
        if (raw.size < need) return null
        val value = when (need) {
            1 -> {
                val v = raw[0] and 0xFF
                if (signed) v.toByte().toInt().toDouble() else v.toDouble()
            }
            2 -> {
                val v = ((raw[0] and 0xFF) shl 8) or (raw[1] and 0xFF)
                if (signed) v.toShort().toInt().toDouble() else v.toDouble()
            }
            3 -> {
                val v = ((raw[0] and 0xFF) shl 16) or ((raw[1] and 0xFF) shl 8) or (raw[2] and 0xFF)
                v.toDouble()
            }
            else -> {
                var v = 0L
                for (i in 0 until need.coerceAtMost(4)) {
                    v = (v shl 8) or (raw[i] and 0xFF).toLong()
                }
                if (signed && need == 4) v.toInt().toDouble() else v.toDouble()
            }
        }
        return value * scale + offset
    }

    private fun loadAll(context: Context): List<EcuProfile> {
        return try {
            val indexRaw = context.assets.open(INDEX).bufferedReader().use { it.readText() }
            val files = JSONObject(indexRaw).getJSONArray("profiles")
            buildList {
                for (i in 0 until files.length()) {
                    val name = files.getString(i)
                    try {
                        add(parseProfile(context, name))
                    } catch (e: Exception) {
                        DebugLog.w("EcuProfiles: skip $name — ${e.message}")
                    }
                }
            }
        } catch (e: Exception) {
            DebugLog.e("EcuProfiles load", e)
            emptyList()
        }
    }

    private fun parseProfile(context: Context, assetName: String): EcuProfile {
        val path = if (assetName.startsWith("ecu_profiles/")) assetName else "ecu_profiles/$assetName"
        val root = JSONObject(context.assets.open(path).bufferedReader().use { it.readText() })
        val pids = mutableListOf<PidDef>()
        val arr = root.optJSONArray("pids") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val decode = when (o.optString("decode", "MODE22").uppercase()) {
                "MODE01" -> PidDef.Decode.MODE01
                "RAW" -> PidDef.Decode.RAW
                else -> PidDef.Decode.MODE22
            }
            pids += toPidDef(
                command = o.getString("command"),
                name = o.getString("name"),
                unit = o.optString("unit", ""),
                bytes = o.optInt("bytes", 2),
                decode = decode,
                scale = o.optDouble("scale", 1.0),
                offset = o.optDouble("offset", 0.0),
                signed = o.optBoolean("signed", false),
                hint = o.optString("hint", ""),
                candidate = o.optBoolean("candidate", false)
            )
        }
        return EcuProfile(
            id = root.getString("id"),
            title = root.getString("title"),
            description = root.optString("description", ""),
            requestHeader = root.optString("requestHeader", "7E0"),
            responseFilter = root.optString("responseFilter").takeIf { it.isNotBlank() },
            vinPrefixes = root.optJSONArray("vinPrefixes").toStringList(),
            detectCommands = root.optJSONArray("detectCommands").toStringList(),
            pids = pids,
            initSequence = buildList {
                addAll(root.optJSONArray("initSequence").toStringList())
                val single = root.optString("initString")
                if (single.isNotBlank()) add(single)
            }.flatMap { ElmInitCatalog.splitSequence(it) }.distinct()
        )
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return buildList {
            for (i in 0 until length()) add(getString(i))
        }
    }
}
