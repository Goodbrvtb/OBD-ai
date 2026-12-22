package com.example.obdaiscanner

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Набор расширенных PID в CSV-формате (колонки
 * `Name, ShortName, ModeAndPID, Equation, Min Value, Max Value, Units, Header`).
 *
 * Встроенные наборы лежат в `assets/pid_sets/`, импортированные пользователем —
 * в `filesDir/pid_sets/`. Каждый PID несёт свой `ATSH`-заголовок, поэтому один
 * набор может покрывать несколько блоков (ЭСУД, UCH, ABS).
 */
data class PidSet(
    val id: String,
    val title: String,
    val description: String,
    /** Строка инициализации ELM327 в нотации ELM327 (`ATSP5\nATSH8110F1`). */
    val initString: String,
    val pids: List<PidDef>,
    val imported: Boolean = false
)

object PidSets {

    private const val ASSET_DIR = "pid_sets"
    private const val ASSET_INDEX = "$ASSET_DIR/index.json"
    private const val DIR = "pid_sets"
    private const val KEY_SELECTED = "ext_pid_set"
    private const val KEY_SELECTED_TITLE = "ext_pid_set_title"
    private const val MAX_PIDS = 4000

    private val MODE = Regex("[0-9A-Fa-f]{4,}")
    private val HEADER = Regex("[0-9A-Fa-f]{3}|[0-9A-Fa-f]{6}")

    @Volatile
    private var bundledCache: List<PidSet>? = null

    fun bundled(context: Context): List<PidSet> {
        bundledCache?.let { return it }
        synchronized(this) {
            bundledCache?.let { return it }
            val loaded = loadBundled(context.applicationContext)
            bundledCache = loaded
            return loaded
        }
    }

    fun imported(context: Context): List<PidSet> {
        val dir = File(context.applicationContext.filesDir, DIR)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".json", true) }
            .orEmpty()
            .sortedBy { it.name }
            .mapNotNull { f ->
                runCatching { parseSet(JSONObject(f.readText()), imported = true) }
                    .onFailure { DebugLog.w("pid set ${f.name}: ${it.message}") }
                    .getOrNull()
            }
    }

    fun all(context: Context): List<PidSet> = bundled(context) + imported(context)

    fun byId(context: Context, id: String?): PidSet? =
        if (id.isNullOrBlank()) null else all(context).firstOrNull { it.id == id }

    fun selectedId(context: Context): String =
        AppPrefs.prefs(context).getString(KEY_SELECTED, "").orEmpty()

    fun selected(context: Context): PidSet? = byId(context, selectedId(context))

    fun setSelected(context: Context, id: String?) {
        AppPrefs.prefs(context).edit()
            .putString(KEY_SELECTED, id.orEmpty())
            .putString(KEY_SELECTED_TITLE, byId(context, id)?.title.orEmpty())
            .apply()
    }

    fun selectedTitle(context: Context): String =
        AppPrefs.prefs(context).getString(KEY_SELECTED_TITLE, "").orEmpty()

    fun delete(context: Context, id: String): Boolean {
        if (selectedId(context) == id) setSelected(context, null)
        val file = File(File(context.applicationContext.filesDir, DIR), "$id.json")
        return file.exists() && file.delete()
    }

    /** Импорт CSV-набора расширенных PID из файла. */
    fun importCsv(context: Context, fileName: String, bytes: ByteArray): ImportResult {
        val title = fileName.substringBeforeLast('.').ifBlank { "Импорт PID" }
        val id = "csv_" + slug(title)
        val parsed = parseCsvSet(decodeText(bytes), id, title)
        if (parsed.set.pids.isEmpty()) {
            return ImportResult(false, null, 0, parsed.skipped, "В файле нет поддерживаемых PID")
        }
        return runCatching {
            val dir = File(context.applicationContext.filesDir, DIR).apply { mkdirs() }
            File(dir, "$id.json").writeText(parsed.set.toJson().toString())
            setSelected(context, id)
            ImportResult(true, parsed.set, parsed.set.pids.size, parsed.skipped)
        }.getOrElse { e ->
            DebugLog.e("pid import", e)
            ImportResult(false, null, 0, parsed.skipped, e.message ?: "Ошибка записи")
        }
    }

    data class ImportResult(
        val ok: Boolean,
        val set: PidSet?,
        val imported: Int,
        val skipped: Int,
        val error: String = ""
    )

    internal data class CsvResult(val set: PidSet, val skipped: Int)

    internal fun parseCsvSet(
        text: String,
        id: String,
        title: String,
        initString: String = ""
    ): CsvResult {
        val rows = PidCsv.rows(text)
        if (rows.isEmpty()) {
            return CsvResult(PidSet(id, title, "", initString, emptyList(), true), 0)
        }
        val header = rows.first().map { normalizeKey(it) }
        val idx = header.withIndex().associate { it.value to it.index }
        val iCmd = idx["modeandpid"]
        if (iCmd == null) {
            return CsvResult(PidSet(id, title, "", initString, emptyList(), true), rows.size - 1)
        }
        fun cell(row: List<String>, name: String): String {
            val i = idx[name] ?: return ""
            return row.getOrNull(i)?.trim().orEmpty()
        }

        val pids = mutableListOf<PidDef>()
        val seen = HashSet<String>()
        var skipped = 0
        for (row in rows.drop(1)) {
            val command = row.getOrNull(iCmd)?.trim()?.uppercase().orEmpty()
            if (!MODE.matches(command)) {
                skipped++
                continue
            }
            val expr = cell(row, "equation")
            val formula = PidFormula.compile(expr)
            if (formula == null) {
                skipped++
                continue
            }
            val rawHeader = cell(row, "header").uppercase()
            val pidHeader = if (HEADER.matches(rawHeader)) rawHeader else ""
            val name = cell(row, "name").ifBlank { cell(row, "shortname") }.ifBlank { command }
            if (!seen.add("$pidHeader|$command|$expr")) continue
            pids += PidDef(
                command = command,
                name = name,
                unit = cell(row, "units"),
                bytes = 1,
                decode = decodeFor(command),
                hint = "CSV-набор: $title",
                candidate = true,
                expr = expr,
                pidHeader = pidHeader,
                pidSetId = id,
                formula = formula
            )
            if (pids.size >= MAX_PIDS) break
        }
        val description = "Импортированный набор расширенных PID. Поддерживаемых PID: ${pids.size}, " +
            "пропущено строк: $skipped (неподдерживаемые формулы Lookup/VAL{}, битые ModeAndPID)."
        return CsvResult(PidSet(id, title, description, initString, pids, true), skipped)
    }

    private fun decodeFor(command: String): PidDef.Decode = when {
        command.length == 4 && command.startsWith("01") -> PidDef.Decode.MODE01
        command.startsWith("22") && command.length >= 4 -> PidDef.Decode.MODE22
        command.startsWith("21") && command.length >= 4 -> PidDef.Decode.MODE21
        else -> PidDef.Decode.RAW
    }

    private fun normalizeKey(raw: String): String =
        raw.removePrefix("\uFEFF")
            .lowercase()
            .filter { it.isLetterOrDigit() }

    private fun slug(raw: String): String {
        val s = raw.lowercase().map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")
        return s.trim('_').take(40).ifBlank { "set" }
    }

    internal fun decodeText(bytes: ByteArray): String {
        val utf8 = String(bytes, Charsets.UTF_8)
        if (utf8.contains('\uFFFD')) {
            val cp1251 = runCatching { String(bytes, charset("windows-1251")) }.getOrNull()
            if (cp1251 != null && !cp1251.contains('\uFFFD')) return cp1251.removePrefix("\uFEFF")
        }
        return utf8.removePrefix("\uFEFF")
    }

    private fun loadBundled(context: Context): List<PidSet> = try {
        val indexRaw = context.assets.open(ASSET_INDEX).bufferedReader().use { it.readText() }
        val files = JSONObject(indexRaw.removePrefix("\uFEFF")).getJSONArray("sets")
        buildList {
            for (i in 0 until files.length()) {
                val name = files.getString(i)
                try {
                    val text = context.assets.open("$ASSET_DIR/$name")
                        .bufferedReader().use { it.readText() }
                    add(parseSet(JSONObject(text.removePrefix("\uFEFF")), imported = false))
                } catch (e: Exception) {
                    DebugLog.w("pid set $name: ${e.message}")
                }
            }
        }
    } catch (e: Exception) {
        DebugLog.e("PidSets load", e)
        emptyList()
    }

    private fun parseSet(root: JSONObject, imported: Boolean): PidSet {
        val id = root.getString("id")
        val arr = root.optJSONArray("pids") ?: JSONArray()
        val pids = mutableListOf<PidDef>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val command = o.getString("command").uppercase()
            val expr = o.optString("expr")
            val formula = PidFormula.compile(expr) ?: continue
            pids += PidDef(
                command = command,
                name = o.optString("name").ifBlank { command },
                unit = o.optString("unit"),
                bytes = 1,
                decode = decodeFor(command),
                hint = o.optString("hint", "Набор PID: $id"),
                candidate = o.optBoolean("candidate", true),
                expr = expr,
                pidHeader = o.optString("header").uppercase(),
                pidSetId = id,
                formula = formula
            )
        }
        return PidSet(
            id = id,
            title = root.optString("title").ifBlank { id },
            description = root.optString("description"),
            initString = root.optString("initString"),
            pids = pids,
            imported = imported
        )
    }

    private fun PidSet.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("description", description)
        put("initString", initString)
        put("pids", JSONArray().apply {
            pids.forEach { p ->
                put(JSONObject().apply {
                    put("command", p.command)
                    put("header", p.pidHeader)
                    put("name", p.name)
                    put("unit", p.unit)
                    put("expr", p.expr)
                })
            }
        })
    }
}

/**
 * Разбор CSV расширенных PID: кавычки, запятые/точки с запятой внутри полей, CRLF.
 * Ошибки оформления (как в Focus 1.8 TDCi, где шапка `"Max Value,"Units"`) не роняют
 * импорт — просто колонка попадает не туда и строка отбрасывается при валидации.
 */
internal object PidCsv {

    fun rows(text: String): List<List<String>> {
        val s = text.removePrefix("\uFEFF")
        if (s.isBlank()) return emptyList()
        val delimiter = detectDelimiter(s)
        val out = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                inQuotes -> when {
                    c == '"' && i + 1 < s.length && s[i + 1] == '"' -> {
                        field.append('"')
                        i++
                    }
                    c == '"' -> inQuotes = false
                    else -> field.append(c)
                }
                c == '"' -> inQuotes = true
                c == delimiter -> {
                    row.add(field.toString())
                    field.setLength(0)
                }
                c == '\n' -> {
                    row.add(field.toString())
                    field.setLength(0)
                    out.add(row)
                    row = mutableListOf()
                }
                c == '\r' -> Unit
                else -> field.append(c)
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row.add(field.toString())
            out.add(row)
        }
        return out.filter { r -> r.any { it.isNotBlank() } }
    }

    private fun detectDelimiter(text: String): Char {
        val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        val commas = firstLine.count { it == ',' }
        val semicolons = firstLine.count { it == ';' }
        return if (semicolons > commas) ';' else ','
    }
}
