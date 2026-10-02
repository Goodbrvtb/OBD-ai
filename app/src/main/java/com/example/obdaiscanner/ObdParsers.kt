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
            var i = idx + sid.length
            val remaining = hex.length - i
            if (remaining < 2) break
            val withCount = parseDtcPairs(hex, i + 2, decodeCountByte(hex, i))
            val withoutCount = parseDtcPairs(hex, i, remaining / 4)
            val chosen = when {
                withCount.isNotEmpty() && looksLikeCount(hex, i) -> withCount
                withoutCount.isNotEmpty() -> withoutCount
                else -> withCount
            }
            codes.addAll(chosen)
            from = idx + sid.length
        }
        return codes.toList()
    }

    private fun decodeCountByte(hex: String, i: Int): Int {
        if (i + 2 > hex.length) return 0
        return hex.substring(i, i + 2).toIntOrNull(16) ?: 0
    }

    /** Счётчик правдоподобен, если 1..32 и хватает байт на пары. */
    private fun looksLikeCount(hex: String, i: Int): Boolean {
        val n = decodeCountByte(hex, i)
        if (n !in 1..32) return false
        return hex.length >= i + 2 + n * 4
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

    /** Из ответа ATDPN вытащить код протокола (цифра/hex). */
    fun parseProtocolNumber(raw: String): String? {
        val s = raw.replace(" ", "").uppercase()
            .replace("OK", "")
            .replace(">", "")
            .trim()
        if (s.isEmpty() || s.contains("ERROR") || s == "?") return null
        val m = Regex("[0-9A-F]{1,2}").find(s) ?: return null
        return m.value
    }
}
