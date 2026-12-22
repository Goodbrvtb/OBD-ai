package com.example.obdaiscanner

import android.app.Activity

/** Диалог с полной расшифровкой DTC, причинами и переходом в веб-поиск. */
object DtcDetailsDialog {

    fun show(activity: Activity, model: LocalDiagnosticModel, code: String, kind: String) {
        val title = model.dtcTitle(code)
        ObdDialogs.builder(activity)
            .setTitle("$code · $kind")
            .setMessage(model.describeDtc(code))
            .setPositiveButton("Поиск в интернете") { _, _ ->
                DtcWebSearch.open(activity, code, title)
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }
}
