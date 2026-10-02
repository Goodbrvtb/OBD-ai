package com.example.obdaiscanner

import android.content.Context
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Диалоги со светлым фоном и тёмным читаемым текстом. */
object ObdDialogs {

    fun builder(context: Context): MaterialAlertDialogBuilder =
        MaterialAlertDialogBuilder(
            ContextThemeWrapper(context, R.style.ThemeOverlay_Obd_AlertDialog),
            R.style.ThemeOverlay_Obd_AlertDialog
        )

    /** AppCompat Builder на случай старых вызовов. */
    fun appCompatBuilder(context: Context): AlertDialog.Builder =
        AlertDialog.Builder(ContextThemeWrapper(context, R.style.ThemeOverlay_Obd_AlertDialog))

    fun ensureReadable(dialog: AlertDialog) {
        dialog.setOnShowListener {
            val dark = contextColor(dialog.context, R.color.obd_dialog_text)
            dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(dark)
            dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.setTextColor(dark)
            // Material title id
            runCatching {
                val id = dialog.context.resources.getIdentifier(
                    "alertTitle", "id", dialog.context.packageName
                )
                if (id != 0) dialog.findViewById<TextView>(id)?.setTextColor(dark)
            }
        }
    }

    private fun contextColor(ctx: Context, res: Int): Int =
        androidx.core.content.ContextCompat.getColor(ctx, res)
}
