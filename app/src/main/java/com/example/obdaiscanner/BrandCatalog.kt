package com.example.obdaiscanner

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Концерн / марка с набором блоков ЭБУ. */
data class BrandGroup(
    val id: String,
    val title: String,
    val description: String,
    val vinPrefixes: List<String>,
    val ecuProfileId: String?,
    val modules: List<EcuModule>
)

/**
 * Каталог марок из assets/vehicles/.
 * pidSet в JSON → готовые списки PID из [VehicleCatalog].
 */
object BrandCatalog {

    private const val INDEX = "vehicles/index.json"
    const val KEY_LAST_BRAND = "last_brand_id"

    @Volatile private var cached: List<BrandGroup>? = null

    fun all(context: Context): List<BrandGroup> {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val loaded = loadAll(context.applicationContext)
            cached = loaded
            return loaded
        }
    }

    fun byId(context: Context, id: String): BrandGroup? =
        all(context).firstOrNull { it.id.equals(id, true) }

    fun matchByVin(context: Context, vin: String?): BrandGroup? {
        if (vin.isNullOrBlank() || vin.length < 3) return null
        val upper = vin.uppercase()
        val wmi = upper.take(3)
        return all(context).firstOrNull { b ->
            b.id != "generic" && b.vinPrefixes.any {
                wmi.startsWith(it.uppercase()) || upper.startsWith(it.uppercase())
            }
        }
    }

    fun lastBrandId(context: Context): String =
        AppPrefs.prefs(context).getString(KEY_LAST_BRAND, "generic") ?: "generic"

    fun setLastBrandId(context: Context, id: String) {
        AppPrefs.prefs(context).edit().putString(KEY_LAST_BRAND, id).apply()
    }

    fun modulesFor(context: Context, brandId: String): List<EcuModule> =
        byId(context, brandId)?.modules ?: VehicleCatalog.MODULES

    private fun loadAll(context: Context): List<BrandGroup> {
        return try {
            val indexRaw = context.assets.open(INDEX).bufferedReader().use { it.readText() }
            val files = JSONObject(indexRaw).getJSONArray("brands")
            buildList {
                for (i in 0 until files.length()) {
                    val name = files.getString(i)
                    try {
                        add(parseBrand(context, name))
                    } catch (e: Exception) {
                        DebugLog.w("BrandCatalog: skip $name — ${e.message}")
                    }
                }
            }.ifEmpty {
                listOf(
                    BrandGroup(
                        id = "generic",
                        title = "Универсальный",
                        description = VehicleCatalog.MODULES.first().description,
                        vinPrefixes = emptyList(),
                        ecuProfileId = "generic_uds",
                        modules = VehicleCatalog.MODULES
                    )
                )
            }
        } catch (e: Exception) {
            DebugLog.e("BrandCatalog load", e)
            listOf(
                BrandGroup(
                    id = "generic",
                    title = "Универсальный",
                    description = "Fallback",
                    vinPrefixes = emptyList(),
                    ecuProfileId = null,
                    modules = VehicleCatalog.MODULES
                )
            )
        }
    }

    private fun parseBrand(context: Context, assetName: String): BrandGroup {
        val path = if (assetName.startsWith("vehicles/")) assetName else "vehicles/$assetName"
        val root = JSONObject(context.assets.open(path).bufferedReader().use { it.readText() })
        val modules = mutableListOf<EcuModule>()
        val arr = root.optJSONArray("modules") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val pidSet = o.optString("pidSet", "engine")
            val filter = o.optString("responseFilter").takeIf { it.isNotBlank() }
            modules += EcuModule(
                id = o.getString("id"),
                title = o.getString("title"),
                description = o.optString("description", ""),
                requestHeader = o.optString("requestHeader", "7E0"),
                responseFilter = filter,
                pids = VehicleCatalog.pidsForSet(pidSet),
                supportsMode03Dtc = o.optBoolean("supportsMode03Dtc", false)
            )
        }
        return BrandGroup(
            id = root.getString("id"),
            title = root.getString("title"),
            description = root.optString("description", ""),
            vinPrefixes = root.optJSONArray("vinPrefixes").toStringList(),
            ecuProfileId = root.optString("ecuProfileId").takeIf { it.isNotBlank() },
            modules = modules
        )
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return buildList {
            for (i in 0 until length()) add(getString(i))
        }
    }
}
