package com.example.obdaiscanner

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Профиль автомобиля для UI и AI-контекста. */
data class VehicleProfile(
    val id: String = UUID.randomUUID().toString(),
    val make: String = "",
    val model: String = "",
    val displacementL: String = "",
    val year: String = "",
    /** "" | petrol | diesel */
    val fuelType: String = FUEL_UNKNOWN
) {
    fun isEmpty(): Boolean =
        make.isBlank() && model.isBlank() && displacementL.isBlank() &&
            year.isBlank() && fuelType.isBlank()

    fun fuelLabelRu(): String = when (fuelType) {
        FUEL_PETROL -> "бензин"
        FUEL_DIESEL -> "дизель"
        else -> ""
    }

    fun label(): String = buildString {
        if (make.isNotBlank()) append(make.trim())
        if (model.isNotBlank()) {
            if (isNotEmpty()) append(' ')
            append(model.trim())
        }
        if (year.isNotBlank()) {
            if (isNotEmpty()) append(", ")
            append(year.trim())
        }
        if (displacementL.isNotBlank()) {
            if (isNotEmpty()) append(", ")
            append(displacementL.trim())
            if (!displacementL.contains("л", ignoreCase = true)) append(" л")
        }
        fuelLabelRu().takeIf { it.isNotBlank() }?.let {
            if (isNotEmpty()) append(", ")
            append(it)
        }
    }.ifBlank { "—" }

    fun forPrompt(): String = label().takeIf { it != "—" }.orEmpty()

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("make", make)
        put("model", model)
        put("displacementL", displacementL)
        put("year", year)
        put("fuelType", fuelType)
    }

    companion object {
        const val FUEL_UNKNOWN = ""
        const val FUEL_PETROL = "petrol"
        const val FUEL_DIESEL = "diesel"

        fun normalizeFuelType(raw: String?): String = when (raw?.trim()?.lowercase()) {
            FUEL_PETROL, "gasoline", "gas", "бензин" -> FUEL_PETROL
            FUEL_DIESEL, "дизель" -> FUEL_DIESEL
            else -> FUEL_UNKNOWN
        }

        fun fromJson(o: JSONObject): VehicleProfile = VehicleProfile(
            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
            make = o.optString("make"),
            model = o.optString("model"),
            displacementL = o.optString("displacementL"),
            year = o.optString("year"),
            fuelType = normalizeFuelType(o.optString("fuelType"))
        )
    }
}

object VehicleProfiles {
    private const val KEY_LIST = "vehicle_profiles_json"
    private const val KEY_ACTIVE = "vehicle_active_id"
    // legacy single-profile keys (миграция)
    private const val KEY_MAKE = "vehicle_make"
    private const val KEY_MODEL = "vehicle_model"
    private const val KEY_DISP = "vehicle_displacement"
    private const val KEY_YEAR = "vehicle_year"

    const val KEY_SEND_FULL_VIN = "ai_send_full_vin"
    const val KEY_CLOUD_CONSENT = "ai_cloud_consent"

    /** Активный профиль (для AI и Home). */
    fun load(ctx: Context): VehicleProfile = active(ctx)

    fun active(ctx: Context): VehicleProfile {
        val all = all(ctx)
        if (all.isEmpty()) return VehicleProfile()
        val id = activeId(ctx)
        return all.firstOrNull { it.id == id } ?: all.first()
    }

    fun activeId(ctx: Context): String =
        AppPrefs.prefs(ctx).getString(KEY_ACTIVE, "").orEmpty()

    fun setActiveId(ctx: Context, id: String) {
        AppPrefs.prefs(ctx).edit().putString(KEY_ACTIVE, id).apply()
    }

    fun all(ctx: Context): List<VehicleProfile> {
        migrateLegacyIfNeeded(ctx)
        val raw = AppPrefs.prefs(ctx).getString(KEY_LIST, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { VehicleProfile.fromJson(arr.getJSONObject(it)) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveAll(ctx: Context, profiles: List<VehicleProfile>, activeId: String? = null) {
        val arr = JSONArray()
        profiles.forEach { arr.put(it.toJson()) }
        val ed = AppPrefs.prefs(ctx).edit().putString(KEY_LIST, arr.toString())
        val aid = activeId ?: activeId(ctx)
        if (aid.isNotBlank() && profiles.any { it.id == aid }) {
            ed.putString(KEY_ACTIVE, aid)
        } else if (profiles.isNotEmpty()) {
            ed.putString(KEY_ACTIVE, profiles.first().id)
        } else {
            ed.remove(KEY_ACTIVE)
        }
        ed.apply()
    }

    fun upsert(ctx: Context, profile: VehicleProfile, makeActive: Boolean = false) {
        val list = all(ctx).toMutableList()
        val idx = list.indexOfFirst { it.id == profile.id }
        if (idx >= 0) list[idx] = profile else list.add(profile)
        val active = when {
            makeActive -> profile.id
            activeId(ctx).isBlank() -> profile.id
            else -> activeId(ctx)
        }
        saveAll(ctx, list, active)
    }

    fun delete(ctx: Context, id: String) {
        val list = all(ctx).filterNot { it.id == id }
        val nextActive = when {
            activeId(ctx) == id -> list.firstOrNull()?.id
            else -> activeId(ctx)
        }
        saveAll(ctx, list, nextActive)
    }

    /** Совместимость: сохранить один профиль как единственный/активный. */
    fun save(ctx: Context, profile: VehicleProfile) {
        upsert(ctx, profile, makeActive = true)
    }

    private fun migrateLegacyIfNeeded(ctx: Context) {
        val p = AppPrefs.prefs(ctx)
        if (p.contains(KEY_LIST)) return
        val legacy = VehicleProfile(
            make = p.getString(KEY_MAKE, "").orEmpty(),
            model = p.getString(KEY_MODEL, "").orEmpty(),
            displacementL = p.getString(KEY_DISP, "").orEmpty(),
            year = p.getString(KEY_YEAR, "").orEmpty()
        )
        if (legacy.isEmpty()) {
            p.edit().putString(KEY_LIST, "[]").apply()
            return
        }
        val arr = JSONArray().put(legacy.toJson())
        p.edit()
            .putString(KEY_LIST, arr.toString())
            .putString(KEY_ACTIVE, legacy.id)
            .remove(KEY_MAKE)
            .remove(KEY_MODEL)
            .remove(KEY_DISP)
            .remove(KEY_YEAR)
            .apply()
    }

    fun sendFullVin(ctx: Context): Boolean =
        AppPrefs.prefs(ctx).getBoolean(KEY_SEND_FULL_VIN, false)

    fun setSendFullVin(ctx: Context, value: Boolean) {
        AppPrefs.prefs(ctx).edit().putBoolean(KEY_SEND_FULL_VIN, value).apply()
    }

    fun cloudConsent(ctx: Context): Boolean =
        AppPrefs.prefs(ctx).getBoolean(KEY_CLOUD_CONSENT, false)

    fun setCloudConsent(ctx: Context, value: Boolean) {
        AppPrefs.prefs(ctx).edit().putBoolean(KEY_CLOUD_CONSENT, value).apply()
    }

    fun vinForPrompt(ctx: Context, vin: String?): String {
        val v = vin?.trim().orEmpty()
        if (v.isBlank()) return ""
        if (sendFullVin(ctx)) return v
        if (v.length <= 3) return "***"
        return v.take(3) + "*".repeat(v.length - 3)
    }
}
