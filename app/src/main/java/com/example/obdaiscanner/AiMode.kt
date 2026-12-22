package com.example.obdaiscanner

/** Режим приложения, для которого собирается AI-контекст и хранится отчёт. */
enum class AiMode(val key: String, val title: String, val shortLabel: String) {
    OBD("obd", "AI / диагностика", "OBD"),
    UNIVERSAL("universal", "AI / диагностика · Универсальный режим", "Универсальный"),
    PSA("psa", "AI / диагностика PSA", "PSA");

    companion object {
        fun fromKey(key: String?): AiMode =
            values().firstOrNull { it.key.equals(key, ignoreCase = true) } ?: OBD
    }
}
