package com.example.obdaiscanner

/**
 * Временные флаги упрощения приложения.
 * false — блок скрыт из интерфейса и отключён в рабочих ветках, код и ассеты остаются:
 * вернуть всё можно одним переключением.
 */
object Features {
    /** Облачные AI-провайдеры (Groq, Gemini, OpenRouter, Mistral, свой URL). */
    const val CLOUD_AI = false

    /** Уровни выбора авто: марка → модель → мотор → блок ЭБУ и автодетект ЭБУ. */
    const val VEHICLE_LEVELS = false

    /** Расширенные PID: наборы PID, CSV-импорт, пресеты инициализации ELM и ручной протокол. */
    const val EXTENDED_PIDS = false
}
