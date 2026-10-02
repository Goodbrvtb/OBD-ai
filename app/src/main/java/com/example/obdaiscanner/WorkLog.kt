package com.example.obdaiscanner

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Пользовательский лог работы (датчики, DTC) — отдельно от Debug TX/RX.
 * Каждое подключение = отдельная сессия; завершённые пишутся на диск.
 */
object WorkLog {
    private const val TAG = "ObdWorkLog"
    private const val MAX_LINES = 800
    private const val MAX_SESSIONS = 40
    private const val DIR = "work_logs"
    private const val INDEX = "index.json"

    data class SessionInfo(
        val id: String,
        val startedAt: Long,
        val endedAt: Long?,
        val conn: String,
        val ecu: String,
        val vin: String?,
        val profile: String?,
        val lineCount: Int,
        /** null = текущая (в памяти) */
        val fileName: String?
    ) {
        val isCurrent: Boolean get() = fileName == null
        fun label(): String {
            val df = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())
            val start = df.format(Date(startedAt))
            val state = if (isCurrent) "сейчас" else "сохранён"
            return "$start · $conn · $ecu ($state)"
        }
    }

    private var appCtx: Context? = null
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val idFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    @Volatile private var sessionId: String? = null
    @Volatile private var sessionStartedAt: Long = 0L
    @Volatile private var sessionConn: String = "—"
    @Volatile private var sessionEcu: String = "—"
    @Volatile private var sessionVin: String? = null
    @Volatile private var sessionProfile: String? = null

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    fun addListener(l: (String) -> Unit) { listeners.add(l) }
    fun removeListener(l: (String) -> Unit) { listeners.remove(l) }

    fun hasActiveSession(): Boolean = sessionId != null

    fun currentSessionInfo(): SessionInfo? {
        val id = sessionId ?: return null
        return SessionInfo(
            id = id,
            startedAt = sessionStartedAt,
            endedAt = null,
            conn = sessionConn,
            ecu = sessionEcu,
            vin = sessionVin,
            profile = sessionProfile,
            lineCount = synchronized(lines) { lines.size },
            fileName = null
        )
    }

    /** Начать сессию при подключении (предыдущую незакрытую — сохранить). */
    fun startSession(conn: String, ecu: String, vin: String? = null, profile: String? = null) {
        ensureInitFromAnywhere()
        if (sessionId != null) {
            endSessionInternal(appendDisconnect = false)
        }
        synchronized(lines) { lines.clear() }
        sessionId = "s_" + idFmt.format(Date())
        sessionStartedAt = System.currentTimeMillis()
        sessionConn = conn
        sessionEcu = ecu
        sessionVin = vin
        sessionProfile = profile
        append("=== Сессия ${sessionId} ===")
        append("Подключено: $conn · $ecu")
        if (!vin.isNullOrBlank()) append("VIN: $vin")
        if (!profile.isNullOrBlank() && profile != "—") append("Профиль: $profile")
    }

    fun updateSessionMeta(vin: String? = null, profile: String? = null, ecu: String? = null) {
        if (!vin.isNullOrBlank()) sessionVin = vin
        if (!profile.isNullOrBlank()) sessionProfile = profile
        if (!ecu.isNullOrBlank()) sessionEcu = ecu
    }

    /** Завершить и сохранить сессию (при отключении). */
    fun endSession() {
        endSessionInternal(appendDisconnect = true)
    }

    private fun endSessionInternal(appendDisconnect: Boolean) {
        val id = sessionId ?: return
        if (appendDisconnect) append("Отключено от адаптера")
        val body = snapshot()
        val started = sessionStartedAt
        val conn = sessionConn
        val ecu = sessionEcu
        val vin = sessionVin
        val profile = sessionProfile
        val count = synchronized(lines) { lines.size }
        val ended = System.currentTimeMillis()
        val fileName = "$id.txt"
        persistSession(
            SessionInfo(id, started, ended, conn, ecu, vin, profile, count, fileName),
            body
        )
        sessionId = null
        sessionVin = null
        sessionProfile = null
        // оставляем lines в памяти как «последняя завершённая», пока не начнётся новая
        listeners.forEach { it("— сессия сохранена: $id —") }
        Log.i(TAG, "session saved $id ($count lines)")
    }

    fun clear() {
        synchronized(lines) { lines.clear() }
        listeners.forEach { it("— лог работы очищен —") }
    }

    fun clearCurrentOnly() {
        clear()
        if (sessionId != null) {
            append("=== Сессия ${sessionId} (продолжение после сброса) ===")
        }
    }

    fun snapshot(): String = synchronized(lines) { lines.joinToString("\n") }

    fun append(msg: String) {
        ensureInitFromAnywhere()
        // если пишут до startSession — откроем «orphan» сессию
        if (sessionId == null && msg !in listOf("Отключено от адаптера")) {
            // не автостартуем на каждое сообщение из настроек; только если уже были в сессии
        }
        val line = "${timeFmt.format(Date())}  $msg"
        Log.i(TAG, msg)
        synchronized(lines) {
            if (lines.size >= MAX_LINES) lines.removeFirst()
            lines.addLast(line)
        }
        listeners.forEach { it(line) }
    }

    fun listSessions(): List<SessionInfo> {
        val ctx = appCtx ?: return listOfNotNull(currentSessionInfo())
        val saved = loadIndex(ctx).sortedByDescending { it.startedAt }
        val current = currentSessionInfo()
        return buildList {
            if (current != null) add(current)
            addAll(saved)
        }
    }

    fun loadSessionText(info: SessionInfo): String {
        if (info.isCurrent) return snapshot()
        val ctx = appCtx ?: return ""
        val f = File(dir(ctx), info.fileName!!)
        return if (f.exists()) f.readText(Charsets.UTF_8) else ""
    }

    fun buildExportText(info: SessionInfo): String {
        val body = loadSessionText(info).ifBlank { snapshot() }
        return buildString {
            appendLine("OBD AI Scanner — лог работы")
            appendLine("Сессия: ${info.id}")
            appendLine("Начало: ${formatFull(info.startedAt)}")
            info.endedAt?.let { appendLine("Конец: ${formatFull(it)}") }
                ?: appendLine("Конец: (текущая / не завершена)")
            appendLine("Связь: ${info.conn}")
            appendLine("ЭБУ: ${info.ecu}")
            info.vin?.takeIf { it.isNotBlank() }?.let { appendLine("VIN: $it") }
            info.profile?.takeIf { it.isNotBlank() && it != "—" }?.let { appendLine("Профиль: $it") }
            appendLine("Строк: ${info.lineCount}")
            appendLine("================================")
            appendLine(body)
            if (info.isCurrent) {
                if (ObdSession.sensorData.isNotEmpty()) {
                    appendLine()
                    appendLine("--- Последние показания ---")
                    ObdSession.sensorData.forEach { (k, v) ->
                        appendLine("$k = ${"%.2f".format(v)}")
                    }
                }
                if (ObdSession.lastDtcs.isNotEmpty()) {
                    appendLine()
                    appendLine("--- Последние DTC ---")
                    ObdSession.lastDtcs.forEach { appendLine(it) }
                }
            }
        }
    }

    fun deleteSession(info: SessionInfo): Boolean {
        if (info.isCurrent) {
            clearCurrentOnly()
            return true
        }
        val ctx = appCtx ?: return false
        val list = loadIndex(ctx).toMutableList()
        val removed = list.removeAll { it.id == info.id }
        info.fileName?.let { File(dir(ctx), it).delete() }
        if (removed) saveIndex(ctx, list)
        return removed
    }

    fun deleteAllSaved() {
        val ctx = appCtx ?: return
        loadIndex(ctx).forEach { it.fileName?.let { n -> File(dir(ctx), n).delete() } }
        saveIndex(ctx, emptyList())
    }

    private fun persistSession(info: SessionInfo, body: String) {
        val ctx = appCtx ?: return
        try {
            val d = dir(ctx)
            d.mkdirs()
            File(d, info.fileName!!).writeText(body, Charsets.UTF_8)
            val list = loadIndex(ctx).toMutableList()
            list.removeAll { it.id == info.id }
            list.add(0, info)
            while (list.size > MAX_SESSIONS) {
                val old = list.removeAt(list.lastIndex)
                old.fileName?.let { File(d, it).delete() }
            }
            saveIndex(ctx, list)
        } catch (e: Exception) {
            Log.e(TAG, "persistSession", e)
        }
    }

    private fun dir(ctx: Context) = File(ctx.filesDir, DIR)

    private fun loadIndex(ctx: Context): List<SessionInfo> {
        val f = File(dir(ctx), INDEX)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        SessionInfo(
                            id = o.getString("id"),
                            startedAt = o.getLong("startedAt"),
                            endedAt = if (o.has("endedAt") && !o.isNull("endedAt")) o.getLong("endedAt") else null,
                            conn = o.optString("conn", "—"),
                            ecu = o.optString("ecu", "—"),
                            vin = o.optString("vin").takeIf { it.isNotBlank() && it != "null" },
                            profile = o.optString("profile").takeIf { it.isNotBlank() && it != "null" },
                            lineCount = o.optInt("lineCount", 0),
                            fileName = o.optString("fileName").takeIf { it.isNotBlank() && it != "null" }
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "loadIndex", e)
            emptyList()
        }
    }

    private fun saveIndex(ctx: Context, list: List<SessionInfo>) {
        val arr = JSONArray()
        list.forEach { s ->
            arr.put(JSONObject().apply {
                put("id", s.id)
                put("startedAt", s.startedAt)
                put("endedAt", s.endedAt ?: JSONObject.NULL)
                put("conn", s.conn)
                put("ecu", s.ecu)
                put("vin", s.vin ?: JSONObject.NULL)
                put("profile", s.profile ?: JSONObject.NULL)
                put("lineCount", s.lineCount)
                put("fileName", s.fileName ?: JSONObject.NULL)
            })
        }
        dir(ctx).mkdirs()
        File(dir(ctx), INDEX).writeText(arr.toString(2), Charsets.UTF_8)
    }

    private fun formatFull(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ms))

    private fun ensureInitFromAnywhere() {
        // no-op if already set; callers should init from Activity
    }
}
