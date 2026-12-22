package com.example.obdaiscanner

/**
 * Чистые парсеры ответов ELM327 (multi-line / multi-frame).
 * Вход — hex без обязательных пробелов; регистр не важен.
 */
object ObdParsers {

    /** Mode 03 → SID 43, Mode 07 → 47, Mode 0A → 4A. */
    fun parseDtcPayload(rawHex: String, positiveSid: String): List<String> {
        val hex = rawHex.replace(" ", "").uppercase()
            .replace("SEARCHING...", "", ignoreCase = true)
        if (hex.contains("NODATA") || hex.contains("ERROR") || hex.contains("UNABLETOCONNECT")) {
            return emptyList()
        }
        val sid = positiveSid.uppercase()
        val codes = linkedSetOf<String>()
        var from = 0
        while (true) {
            val idx = hex.indexOf(sid, from)
            if (idx < 0) break
            val i = idx + sid.length
            val remaining = hex.length - i
            if (remaining < 2) break
            // Счётчик кодов есть только у Mode 03 (43 03 ...); 47/4A идут парами DTC.
            val hasCount = sid == "43" && looksLikeCount(hex, i)
            if (hasCount) {
                val count = decodeCountByte(hex, i)
                codes.addAll(parseDtcPairs(hex, i + 2, count))
                from = (i + 2 + count * 4).coerceAtLeast(i)
            } else {
                val next = findNextSidAligned(hex, sid, i)
                val end = if (next >= 0) next else hex.length
                codes.addAll(parseDtcPairs(hex, i, (end - i) / 4))
                from = end.coerceAtLeast(i)
            }
            if (from <= idx) from = idx + sid.length
        }
        return codes.toList()
    }

    private fun decodeCountByte(hex: String, i: Int): Int {
        if (i + 2 > hex.length) return 0
        return hex.substring(i, i + 2).toIntOrNull(16) ?: 0
    }

    /** Счётчик правдоподобен, если 1..32 и хватает байт на пары; 0 — нет сохранённых кодов. */
    private fun looksLikeCount(hex: String, i: Int): Boolean {
        val n = decodeCountByte(hex, i)
        if (n == 0) return true
        if (n !in 1..32) return false
        return hex.length >= i + 2 + n * 4
    }

    /** Следующий ответ ЭБУ начинается с SID на границе пары DTC (4 hex-символа). */
    private fun findNextSidAligned(hex: String, sid: String, from: Int): Int {
        var p = from + 4
        while (p + sid.length <= hex.length) {
            if (hex.regionMatches(p, sid, 0, sid.length, ignoreCase = true)) return p
            p += 4
        }
        return -1
    }

    private fun parseDtcPairs(hex: String, start: Int, maxCodes: Int): List<String> {
        if (maxCodes <= 0) return emptyList()
        val out = mutableListOf<String>()
        var i = start
        var left = maxCodes
        while (left > 0 && i + 4 <= hex.length) {
            val pair = hex.substring(i, i + 4)
            if (pair.any { it !in '0'..'9' && it !in 'A'..'F' }) break
            val two = pair.toIntOrNull(16) ?: break
            i += 4
            left--
            if (two == 0) continue
            out.add(decodeDtc(two))
        }
        return out
    }

    fun decodeDtc(twoBytes: Int): String {
        val b1 = (twoBytes shr 8) and 0xFF
        val b2 = twoBytes and 0xFF
        val system = when (b1 shr 6) {
            0 -> 'P'
            1 -> 'C'
            2 -> 'B'
            else -> 'U'
        }
        val digits = "0123456789ABCDEF"
        val d2 = digits[(b1 shr 4) and 0x0F]
        val d3 = digits[b1 and 0x0F]
        val d4 = digits[(b2 shr 4) and 0x0F]
        val d5 = digits[b2 and 0x0F]
        return "$system$d2$d3$d4$d5"
    }

    /**
     * Mode 09 PID 02 VIN. Собирает ASCII из фрагментов после 4902,
     * пропуская мелкие индексы кадров.
     */
    fun parseVinPayload(rawHex: String): String? {
        val hex = rawHex.replace(" ", "").uppercase()
        if (hex.contains("NODATA") || hex.contains("ERROR")) return null
        val marker = "4902"
        val idx = hex.indexOf(marker)
        if (idx < 0) return null
        val data = hex.substring(idx + marker.length).filter { it in '0'..'9' || it in 'A'..'F' }
        val sb = StringBuilder()
        var i = 0
        var skippedIndex = false
        while (i + 1 < data.length) {
            val b = data.substring(i, i + 2).toIntOrNull(16) ?: break
            i += 2
            if (!skippedIndex && b in 1..20 && sb.isEmpty()) {
                skippedIndex = true
                continue
            }
            if (b in 1..5 && sb.isNotEmpty() && sb.length % 7 == 0) {
                continue
            }
            if (b in 32..126) sb.append(b.toChar())
        }
        val vin = sb.toString().filter { it.isLetterOrDigit() }
        return vin.takeIf { it.length >= 8 }
    }

    data class ReadinessReport(
        val milOn: Boolean,
        val dtcCount: Int,
        val lines: List<String>
    )

    /**
     * Mode 01 PID 01 — MIL + readiness monitors.
     * Байты B/C/D: availability/completeness (spark vs compression).
     */
    fun parseReadiness(rawHex: String): ReadinessReport? {
        val hex = rawHex.replace(" ", "").uppercase()
        val idx = hex.indexOf("4101")
        if (idx < 0 || hex.contains("NODATA")) return null
        if (idx + 4 + 8 > hex.length) return null
        val a = hex.substring(idx + 4, idx + 6).toIntOrNull(16) ?: return null
        val b = hex.substring(idx + 6, idx + 8).toIntOrNull(16) ?: 0
        val c = hex.substring(idx + 8, idx + 10).toIntOrNull(16) ?: 0
        val d = hex.substring(idx + 10, idx + 12).toIntOrNull(16) ?: 0
        val mil = (a and 0x80) != 0
        val count = a and 0x7F
        val diesel = (b and 0x08) != 0
        val lines = mutableListOf<String>()
        lines += "MIL: ${if (mil) "ГОРИТ" else "выкл"} · DTC: $count"
        lines += if (diesel) "Тип: дизель" else "Тип: бензин"
        fun mon(name: String, availBit: Int, doneBit: Int, availByte: Int, doneByte: Int) {
            val avail = (availByte and availBit) != 0
            if (!avail) return
            val done = (doneByte and doneBit) == 0 // 0 = complete
            lines += "• $name: ${if (done) "готов" else "не готов"}"
        }
        // Common (byte B): misfire, fuel, components — avail bits 0..2, complete inverted in same byte often
        mon("Пропуски", 0x01, 0x10, b, b)
        mon("Топливная система", 0x02, 0x20, b, b)
        mon("Компоненты", 0x04, 0x40, b, b)
        if (!diesel) {
            mon("Катализатор", 0x01, 0x10, c, c)
            mon("Подогрев катализатора", 0x02, 0x20, c, c)
            mon("EVAP", 0x04, 0x40, c, c)
            mon("Вторичный воздух", 0x08, 0x80, c, c)
            mon("A/C refrigerant", 0x01, 0x10, d, d)
            mon("Лямбда (O2)", 0x02, 0x20, d, d)
            mon("Подогрев лямбды", 0x04, 0x40, d, d)
            mon("EGR/VVT", 0x08, 0x80, d, d)
        } else {
            mon("NMHC cat", 0x01, 0x10, c, c)
            mon("NOx/SCR", 0x02, 0x20, c, c)
            mon("Boost", 0x04, 0x40, c, c)
            mon("Exhaust gas", 0x08, 0x80, c, c)
            mon("PM filter", 0x01, 0x10, d, d)
            mon("EGR/VVT", 0x02, 0x20, d, d)
        }
        if (lines.size <= 2) lines += "Детали мониторов: ЭБУ не отдал биты / ATH?"
        return ReadinessReport(mil, count, lines)
    }

    /** Краткий разбор Mode 06: сколько тидов ответило. */
    fun summarizeMode06(rawHex: String): String {
        val hex = rawHex.replace(" ", "").uppercase()
        if (hex.contains("NODATA") || hex.contains("ERROR")) {
            return "Mode 06: нет данных (ЭБУ не поддерживает или нужен другой протокол)"
        }
        val idx = hex.indexOf("46")
        if (idx < 0) return "Mode 06: ответ без SID 46\n$hex".take(200)
        val payload = hex.substring(idx + 2)
        val pairs = payload.length / 2
        return "Mode 06: получен ответ (~$pairs байт данных)\n" +
            payload.chunked(32).joinToString("\n") { it.chunked(2).joinToString(" ") }.take(400)
    }

    /** Mode 02: DTC, вызвавший freeze frame + несколько PID. */
    fun parseFreezeFrame(
        dtcRaw: String,
        pidValues: List<Pair<String, String>>
    ): String {
        val hex = dtcRaw.replace(" ", "").uppercase()
        val trigger = if (hex.contains("4202")) {
            val i = hex.indexOf("4202") + 4
            if (i + 4 <= hex.length) {
                val two = hex.substring(i, i + 4).toIntOrNull(16) ?: 0
                if (two == 0) "нет кадра"
                else decodeDtc(two)
            } else "—"
        } else if (hex.contains("NODATA")) {
            "нет данных"
        } else {
            "—"
        }
        return buildString {
            appendLine("Freeze Frame")
            appendLine("DTC-триггер: $trigger")
            if (pidValues.isEmpty()) {
                appendLine("Нет PID снимка (NO DATA / нет сохранённого кадра)")
            } else {
                pidValues.forEach { (name, v) -> appendLine("• $name: $v") }
            }
        }.trim()
    }

    /**
     * Из ответа ATDPN вытащить код протокола ELM (1 цифра/буква: 1–9, A–C).
     * «0» / «A0» и прочий мусор клонов до BUS INIT — не фиксируем (иначе soft-reconnect шлёт ATSPA0).
     */
    fun parseProtocolNumber(raw: String): String? {
        val s = raw.replace(" ", "").uppercase()
            .replace("OK", "")
            .replace(">", "")
            .trim()
        if (s.isEmpty() || s.contains("ERROR") || s == "?") return null
        // один валидный код протокола; не жадничаем к двум hex-цифрам («A0»)
        val m = Regex("^[\\s\\S]*?([1-9A-C])(?:[^0-9A-C]|$)").find(s) ?: return null
        return m.groupValues[1]
    }

    /**
     * Тип топлива из ответа Mode 01 PID 0x51 (SAE J1979).
     * Возвращает "petrol", "diesel" или null, если ответа нет или тип неоднозначный.
     * Гибриды с бензиновым/дизельным ДВС определяются по топливу двигателя,
     * а газ и электро — нет: сужать по ним список моторов нельзя.
     */
    fun fuelTypeFromPid51(raw: String): String? {
        val hex = raw.replace(" ", "").uppercase()
        val idx = hex.indexOf("4151")
        if (idx < 0 || idx + 6 > hex.length) return null
        val code = hex.substring(idx + 4, idx + 6).toIntOrNull(16) ?: return null
        return when (code) {
            4, 19, 23 -> "diesel"
            1, 9, 17 -> "petrol"
            else -> null
        }
    }
}
