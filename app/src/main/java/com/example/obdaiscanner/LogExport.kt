package com.example.obdaiscanner

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/** Экспорт текста лога / CSV через системный диалог «Сохранить как». */
object LogExport {
    const val REQ_EXPORT = 91

    fun startSaveDialog(
        activity: Activity,
        defaultFileName: String,
        mimeType: String = "text/plain"
    ) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType
            putExtra(Intent.EXTRA_TITLE, defaultFileName)
        }
        activity.startActivityForResult(intent, REQ_EXPORT)
    }

    fun writeUri(activity: Activity, uri: Uri?, text: String): Boolean {
        if (uri == null || text.isBlank()) {
            Toast.makeText(activity, "Нечего сохранять", Toast.LENGTH_SHORT).show()
            return false
        }
        return try {
            activity.contentResolver.openOutputStream(uri)?.use { os ->
                os.write(text.toByteArray(Charsets.UTF_8))
            }
            Toast.makeText(activity, "Сохранено", Toast.LENGTH_SHORT).show()
            true
        } catch (e: Exception) {
            Toast.makeText(activity, "Ошибка: ${e.message}", Toast.LENGTH_LONG).show()
            false
        }
    }
}
