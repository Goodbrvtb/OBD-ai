package com.example.obdaiscanner

import android.content.Context
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/** Общие настройки UI / опроса (SharedPreferences). */
object AppPrefs {
    private const val PREFS = "obd_prefs"
    const val KEY_FONT_SP = "ui_font_sp"
    const val KEY_POLL_SPEED = "poll_speed"
    const val KEY_DEBUG = "debug_log"
    const val KEY_LAST_MAC = "last_mac"
    const val KEY_ELM_PROTOCOL = "elm_protocol"

    const val FONT_MIN = 10f
    const val FONT_MAX = 22f
    const val FONT_DEFAULT = 13f
    const val FONT_STEP = 1f

    /** normal | fast | turbo */
    const val SPEED_NORMAL = "normal"
    const val SPEED_FAST = "fast"
    const val SPEED_TURBO = "turbo"

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun fontSp(ctx: Context): Float =
        prefs(ctx).getFloat(KEY_FONT_SP, FONT_DEFAULT).coerceIn(FONT_MIN, FONT_MAX)

    fun setFontSp(ctx: Context, sp: Float) {
        prefs(ctx).edit().putFloat(KEY_FONT_SP, sp.coerceIn(FONT_MIN, FONT_MAX)).apply()
    }

    fun bumpFont(ctx: Context, delta: Float): Float {
        val next = fontSp(ctx) + delta
        setFontSp(ctx, next)
        return fontSp(ctx)
    }

    fun pollSpeed(ctx: Context): String =
        prefs(ctx).getString(KEY_POLL_SPEED, SPEED_FAST) ?: SPEED_FAST

    fun setPollSpeed(ctx: Context, speed: String) {
        prefs(ctx).edit().putString(KEY_POLL_SPEED, speed).apply()
    }

    /** Выбранный протокол ELM327 (ATSP<n>); 0 — автоопределение адаптером. */
    fun elmProtocolId(ctx: Context): Int =
        prefs(ctx).getInt(KEY_ELM_PROTOCOL, ProtocolCatalog.AUTO)

    fun setElmProtocolId(ctx: Context, id: Int) {
        prefs(ctx).edit().putInt(KEY_ELM_PROTOCOL, id.coerceAtLeast(ProtocolCatalog.AUTO)).apply()
    }

    fun pollTimeoutMs(ctx: Context): Long = when (pollSpeed(ctx)) {
        SPEED_TURBO -> 500L
        SPEED_FAST -> 500L
        else -> 900L
    }

    fun pollPauseMs(ctx: Context): Long = when (pollSpeed(ctx)) {
        SPEED_TURBO -> 25L
        SPEED_FAST -> 15L
        else -> 60L
    }

    /** Команды PID для скорости опроса списка датчиков. */
    fun pollCommands(ctx: Context): Set<String>? = when (pollSpeed(ctx)) {
        SPEED_TURBO -> setOf("010C", "010D", "0111", "010B", "0142")
        SPEED_FAST -> setOf(
            "010C", "010D", "010B", "0110", "0111", "0104", "0105", "0106", "0142", "0145", "0149"
        )
        else -> null // все active
    }

    fun applyFontToTree(root: View, sp: Float) {
        if (root is TextView && root.id != R.id.txtScreenTitle) {
            // не трогаем кнопки — у них свой размер; только «контентные» TextView
            val isButton = root is android.widget.Button || root is android.widget.CheckBox
            if (!isButton) {
                root.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            }
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) applyFontToTree(root.getChildAt(i), sp)
        }
    }

    fun applyContentText(view: TextView, ctx: Context) {
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSp(ctx))
    }
}
