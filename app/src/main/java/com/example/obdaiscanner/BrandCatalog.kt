package com.example.obdaiscanner

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.Collator
import java.util.Locale

/** Концерн / марка с набором блоков ЭБУ. */
data class BrandGroup(
    val id: String,
    val title: String,
    val description: String,
    val vinPrefixes: List<String>,
    val ecuProfileId: String?,
    val modules: List<EcuModule>,
    /** Модели или платформы марки; пусто — выбор моделей не показывается. */
    val models: List<CarModel> = emptyList()
)

/**
 * Модель (или платформа) внутри марки. Мотор может уточнять профиль ЭБУ и протокол.
 * Данные необязательные: у большинства марок этого уровня нет, и выбирается «Авто».
 */
data class CarModel(
    val id: String,
    val title: String,
    val platform: String = "",
    val engines: List<EngineOption> = emptyList()
) {
    val isAuto: Boolean get() = id == BrandCatalog.AUTO_ID
}

/** Семейство ЭБУ, выбираемое внутри модели. */
data class EngineOption(
    val id: String,
    val title: String,
    val ecuProfileId: String? = null,
    /** Номер протокола ELM327 (ATSP<n>), если для этого ЭБУ он отличается от авто. */
    val protocolId: Int? = null,
    val requestHeader: String? = null,
    /** "petrol" | "diesel" | "" — по этому полю список сужается после чтения PID 0x51. */
    val fuel: String = "",
    val note: String = ""
) {
    val isAuto: Boolean get() = id == BrandCatalog.AUTO_ID
}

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

    /**
     * Марки для выбора в UI: «Универсальный» остаётся первым (это значение по умолчанию),
     * остальные — по алфавиту. Порядок [all] не меняем: от него зависит приоритет поиска по VIN.
     */
    fun sortedForUi(context: Context): List<BrandGroup> {
        val all = all(context)
        val collator = Collator.getInstance(Locale("ru"))
        val rest = all.filterNot { it.id == GENERIC_ID }
            .sortedWith { a, b -> collator.compare(a.title, b.title) }
        val generic = all.firstOrNull { it.id == GENERIC_ID }
        return listOfNotNull(generic) + rest
    }

    /** Текст для поиска: название и id латиницей (например, «vaz» находит «LADA»/«ВАЗ»). */
    fun searchText(brand: BrandGroup): String = "${brand.title} ${brand.id}"

    /**
     * Блок ЭБУ по умолчанию — «Все ЭБУ (broadcast 7DF)»: запрос уходит ко всем блокам,
     * и bitmask-обнаружение датчиков видит весь список, а не только двигатель.
     */
    fun defaultModule(brand: BrandGroup?): EcuModule? =
        brand?.modules?.firstOrNull { it.id == DEFAULT_MODULE_ID }
            ?: brand?.modules?.firstOrNull()

    const val DEFAULT_MODULE_ID = "broadcast"

    /**
     * Варианты для второго уровня. Пусто — уровень не показывается:
     * марка без моделей сразу переходит к выбору блока.
     */
    fun modelChoices(brand: BrandGroup?): List<CarModel> =
        if (brand == null || brand.models.isEmpty()) emptyList() else listOf(AUTO_MODEL) + brand.models

    /** Варианты для третьего уровня. Пусто — уровень не показывается. */
    fun engineChoices(model: CarModel?): List<EngineOption> =
        if (model == null || model.isAuto || model.engines.isEmpty()) {
            emptyList()
        } else {
            listOf(AUTO_ENGINE) + model.engines
        }

    /**
     * Профиль ЭБУ с учётом выбора: мотор уточняет профиль марки, «Авто» оставляет профиль марки.
     */
    fun effectiveProfileId(brand: BrandGroup?, engine: EngineOption?): String? =
        engine?.takeIf { !it.isAuto }?.ecuProfileId ?: brand?.ecuProfileId

    /** Протокол выбранного мотора или null, если мотор его не задаёт. */
    fun protocolOverride(engine: EngineOption?): Int? =
        engine?.takeIf { !it.isAuto }?.protocolId

    /**
     * Моторы модели, подходящие под определённый тип топлива. Моторы без поля fuel
     * не отбрасываются — они просто не уточнены.
     */
    fun filterEngines(model: CarModel?, fuel: String?): List<EngineOption> {
        if (model == null || model.engines.isEmpty() || fuel.isNullOrBlank()) return emptyList()
        return model.engines.filter { it.fuel.isBlank() || it.fuel.equals(fuel, ignoreCase = true) }
    }

    /**
     * Единственный подходящий мотор — его можно подставить автоматически.
     * Если подходит несколько или ни одного, возвращаем null: выбор остаётся за пользователем.
     */
    fun suggestEngine(model: CarModel?, fuel: String?): EngineOption? =
        filterEngines(model, fuel).singleOrNull()

    const val AUTO_ID = "auto"
    private val AUTO_MODEL = CarModel(AUTO_ID, "Авто — все модели")
    private val AUTO_ENGINE = EngineOption(AUTO_ID, "Авто — по VIN")

    private const val GENERIC_ID = "generic"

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
            modules = modules,
            models = parseModels(root.optJSONArray("models"))
        )
    }

    private fun parseModels(arr: JSONArray?): List<CarModel> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val engines = mutableListOf<EngineOption>()
                val engineArr = o.optJSONArray("engines") ?: JSONArray()
                for (j in 0 until engineArr.length()) {
                    val e = engineArr.getJSONObject(j)
                    engines += EngineOption(
                        id = e.getString("id"),
                        title = e.getString("title"),
                        ecuProfileId = e.optString("ecuProfileId").takeIf { it.isNotBlank() },
                        protocolId = if (e.has("protocolId")) e.optInt("protocolId") else null,
                        requestHeader = e.optString("requestHeader").takeIf { it.isNotBlank() },
                        fuel = e.optString("fuel").lowercase(),
                        note = e.optString("note", "")
                    )
                }
                add(
                    CarModel(
                        id = o.getString("id"),
                        title = o.getString("title"),
                        platform = o.optString("platform", ""),
                        engines = engines
                    )
                )
            }
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return buildList {
            for (i in 0 until length()) add(getString(i))
        }
    }
}
