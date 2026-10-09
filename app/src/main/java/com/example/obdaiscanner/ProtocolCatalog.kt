package com.example.obdaiscanner

import android.content.Context
import org.json.JSONObject

/** Формат обмена ELM327: влияет на разбор ответов и работу с заголовками. */
enum class ProtocolFormat { AUTO, J1850, KWP, CAN11, CAN29, J1939, USER_CAN, UNKNOWN }

data class ElmProtocol(
    val id: Int,
    val label: String,
    val format: ProtocolFormat
) {
    val isAuto: Boolean get() = format == ProtocolFormat.AUTO

    /** Команда выбора протокола для адаптера. */
    fun selectCommand(): String = if (isAuto) "ATSP0" else "ATSP$id"
}

/**
 * Каталог протоколов ELM327 (assets/protocols.json).
 *
 * Используются стандартные номера ATSP<n> (0–12): у них общеизвестный смысл,
 * поэтому выбранный номер настраивает адаптер предсказуемо. Номера выше 12
 * задаются прошивкой адаптера и в разных приложениях означают разное —
 * без парной init-последовательности их отправка настраивает адаптер неверно.
 */
object ProtocolCatalog {
    const val AUTO = 0
    private const val ASSET = "protocols.json"

    @Volatile private var cached: List<ElmProtocol>? = null

    fun all(context: Context): List<ElmProtocol> {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val loaded = load(context.applicationContext)
            cached = loaded
            return loaded
        }
    }

    /** Протокол по номеру. Номер вне каталога не теряется — возвращается запись-заглушка. */
    fun byId(context: Context, id: Int): ElmProtocol =
        all(context).firstOrNull { it.id == id }
            ?: ElmProtocol(id, "Протокол $id (вне каталога)", formatFor(id))

    fun labelFor(context: Context, id: Int): String = byId(context, id).label

    /** Сопоставление номера протокола и формата — без assets, чтобы проверять в unit-тестах. */
    fun formatFor(id: Int): ProtocolFormat = when (id) {
        AUTO -> ProtocolFormat.AUTO
        1, 2 -> ProtocolFormat.J1850
        3, 4, 5 -> ProtocolFormat.KWP
        6, 8 -> ProtocolFormat.CAN11
        7, 9 -> ProtocolFormat.CAN29
        10 -> ProtocolFormat.J1939
        11, 12 -> ProtocolFormat.USER_CAN
        else -> ProtocolFormat.UNKNOWN
    }

    private fun load(context: Context): List<ElmProtocol> = try {
        val text = context.assets.open(ASSET).bufferedReader().use { it.readText() }
        val arr = JSONObject(text.removePrefix("\uFEFF")).getJSONArray("protocols")
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.getInt("id")
                add(
                    ElmProtocol(
                        id = id,
                        label = o.optString("label").ifBlank { "Протокол $id" },
                        format = runCatching {
                            ProtocolFormat.valueOf(o.optString("format", "UNKNOWN").uppercase())
                        }.getOrDefault(formatFor(id))
                    )
                )
            }
        }.sortedBy { it.id }
    } catch (e: Exception) {
        DebugLog.e("ProtocolCatalog load", e)
        listOf(ElmProtocol(AUTO, "Авто — по адаптеру (ATSP0)", ProtocolFormat.AUTO))
    }
}
