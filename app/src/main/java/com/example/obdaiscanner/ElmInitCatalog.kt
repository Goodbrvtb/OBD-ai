package com.example.obdaiscanner

import android.content.Context
import org.json.JSONObject

/**
 * Пресет строки инициализации ELM327 — для машин, которые не на 100 % совместимы
 * с OBD2 и не подключаются на стандартном `ATSP0`.
 */
data class ElmInitPreset(
    val id: String,
    val title: String,
    val protocol: String,
    val sequence: String
)

/**
 * Справочник строк инициализации ELM327 (assets/elm_init_strings.json).
 *
 * Применяются после штатной инициализации адаптера: последовательность может
 * переопределить протокол (`ATSP5`), заголовок (`ATSH8110F1`), тайминги (`ATST32`)
 * и добавить сервисные команды (`10C0`, `3E`, `81`).
 */
object ElmInitCatalog {

    /** «Из набора PID»: взять строку из выбранного набора расширенных PID. */
    const val AUTO = ""

    /** Своя строка из настроек. */
    const val CUSTOM = "custom"

    private const val ASSET = "elm_init_strings.json"
    private const val KEY_PRESET = "elm_init_preset"
    private const val KEY_CUSTOM = "elm_init_custom"

    /** Режимы адаптера, которые приложение задаёт само, — из пресетов не применяем. */
    private val REJECT = setOf(
        "ATZ", "ATWS", "ATD", "ATE0", "ATE1", "ATL0", "ATL1", "ATS0", "ATS1", "ATH0", "ATH1"
    )

    @Volatile
    private var cache: List<ElmInitPreset>? = null

    fun presets(context: Context): List<ElmInitPreset> {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val loaded = load(context.applicationContext)
            cache = loaded
            return loaded
        }
    }

    fun byId(context: Context, id: String?): ElmInitPreset? =
        if (id.isNullOrBlank()) null else presets(context).firstOrNull { it.id == id }

    fun selectedId(context: Context): String =
        AppPrefs.prefs(context).getString(KEY_PRESET, AUTO).orEmpty()

    fun setSelectedId(context: Context, id: String) {
        AppPrefs.prefs(context).edit().putString(KEY_PRESET, id).apply()
    }

    fun customText(context: Context): String =
        AppPrefs.prefs(context).getString(KEY_CUSTOM, "").orEmpty()

    fun setCustomText(context: Context, text: String) {
        AppPrefs.prefs(context).edit().putString(KEY_CUSTOM, text.trim()).apply()
    }

    /**
     * Команды для применения при подключении.
     * @param setInit строка инициализации выбранного набора PID (может быть пустой)
     */
    fun commands(context: Context, setInit: String?): List<String> {
        val selected = selectedId(context)
        val raw = when (selected) {
            CUSTOM -> customText(context)
            AUTO -> setInit.orEmpty()
            else -> byId(context, selected)?.sequence ?: setInit.orEmpty()
        }
        return splitSequence(raw)
    }

    /** Человекочитаемое описание выбранного режима. */
    fun describe(context: Context, setInit: String?): String {
        val selected = selectedId(context)
        val raw = when (selected) {
            CUSTOM -> customText(context)
            AUTO -> setInit.orEmpty()
            else -> byId(context, selected)?.sequence ?: setInit.orEmpty()
        }
        val cmds = splitSequence(raw)
        return when {
            cmds.isEmpty() -> "Не задана — адаптер работает на штатной инициализации"
            selected == AUTO -> "Из набора PID: " + cmds.joinToString(" ")
            else -> cmds.joinToString(" ")
        }
    }

    /**
     * Разбирает строку инициализации (`ATSP5\nATSH8110F1`), в том числе с типовыми
     * ошибками источников: литерал `\n`, опечатка `/n`, разделитель-запятая.
     */
    fun splitSequence(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val normalized = raw
            .replace("\\n", "\n", ignoreCase = true)
            .replace("/n", "\n", ignoreCase = true)
            .replace(';', '\n')
            .replace(',', '\n')
        return normalized.split('\n')
            .map { line -> line.filterNot { it.isWhitespace() }.uppercase() }
            .filter { it.length >= 2 }
            .filter { it !in REJECT }
            .distinct()
    }

    private fun load(context: Context): List<ElmInitPreset> = try {
        val text = context.assets.open(ASSET).bufferedReader().use { it.readText() }
        val arr = JSONObject(text.removePrefix("\uFEFF")).getJSONArray("presets")
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(
                    ElmInitPreset(
                        id = o.getString("id"),
                        title = o.optString("title").ifBlank { o.getString("id") },
                        protocol = o.optString("protocol"),
                        sequence = o.optString("sequence")
                    )
                )
            }
        }
    } catch (e: Exception) {
        DebugLog.e("ElmInitCatalog load", e)
        emptyList()
    }
}
