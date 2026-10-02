package com.example.obdaiscanner

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/** Подсказки по on-device моделям с учётом телефона / RAM. */
object DeviceAiHints {

    data class Advice(
        val recommendedId: String,
        val headline: String,
        val detail: String
    )

    fun totalRamGb(context: Context): Int {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mem)
        return ((mem.totalMem / (1024.0 * 1024.0 * 1024.0)) + 0.5).toInt().coerceAtLeast(1)
    }

    fun isHonorMagic5Pro(): Boolean {
        val model = Build.MODEL.orEmpty()
        val device = Build.DEVICE.orEmpty()
        val product = Build.PRODUCT.orEmpty()
        val brand = Build.BRAND.orEmpty()
        val hay = "$brand $model $device $product".lowercase()
        // Global: PGT-N19, CN: PGT-AN10, marketing: Magic5 Pro / Magic 5 Pro
        return model.equals("PGT-N19", ignoreCase = true) ||
            model.equals("PGT-AN10", ignoreCase = true) ||
            device.equals("pgt", ignoreCase = true) ||
            (hay.contains("magic") && hay.contains("5") && hay.contains("pro"))
    }

    fun advice(context: Context): Advice {
        val ram = totalRamGb(context)
        if (isHonorMagic5Pro() || (ram >= 12 && isHonorFamily())) {
            return Advice(
                recommendedId = "qwen25_15b_q8",
                headline = "Honor Magic 5 Pro · рекомендовано Qwen2.5 1.5B",
                detail = "У вас флагман (~${ram} ГБ RAM, Snapdragon 8 Gen 2). " +
                    "Оптимум: Qwen2.5 1.5B (~1.5 ГБ). " +
                    "Ещё мощнее: Gemma 2 2B или Gemma 3 4B. " +
                    "GPU должен работать; если модель не грузится — попробуйте другую."
            )
        }
        return when {
            ram >= 12 -> Advice(
                "gemma2_2b_q8",
                "Много RAM (${ram} ГБ) · можно Gemma 2 2B / Qwen 1.5B",
                "Телефон тянет мощные on-device модели. Старт: Qwen2.5 1.5B или Gemma 2 2B."
            )
            ram >= 8 -> Advice(
                "gemma3_1b_q8",
                "RAM ${ram} ГБ · Gemma 3 1B Q8 или Qwen 1.5B",
                "Берите 1B Q8 / Qwen 1.5B. 4B только если не будет OOM."
            )
            ram >= 6 -> Advice(
                "gemma3_1b_int4",
                "RAM ${ram} ГБ · Gemma 3 1B INT4",
                "Сбалансированный вариант без риска нехватки памяти."
            )
            else -> Advice(
                "gemma3_270m_q8",
                "RAM ${ram} ГБ · Gemma 3 270M",
                "Лёгкая модель — стабильнее на этом объёме памяти."
            )
        }
    }

    private fun isHonorFamily(): Boolean {
        val b = "${Build.BRAND} ${Build.MANUFACTURER}".lowercase()
        return b.contains("honor") || b.contains("huawei")
    }

    /** Дефолт, если пользователь ещё ничего не выбирал. */
    fun defaultModelId(context: Context): String = advice(context).recommendedId
}
