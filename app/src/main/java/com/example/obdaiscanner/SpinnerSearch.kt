package com.example.obdaiscanner

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import androidx.core.content.ContextCompat

/**
 * Выбор из длинного списка с поиском: диалог с полем ввода и отфильтрованным списком.
 * Нужен там, где обычный Spinner неудобен — например, 69 марок в экране «Подключение».
 *
 * @param label текст строки в списке
 * @param searchText по чему искать (по умолчанию [label]) — удобно добавить id латиницей
 */
object SpinnerSearch {

    fun <T> show(
        context: Context,
        title: String,
        items: List<T>,
        label: (T) -> String,
        searchText: (T) -> String = label,
        onPick: (Int) -> Unit
    ) {
        if (items.isEmpty()) return
        var visible = items.indices.toList()
        val adapter = ArrayAdapter(context, R.layout.item_dialog_choice, visible.map { label(items[it]) })

        val search = EditText(context).apply {
            setSingleLine()
            hint = context.getString(R.string.search_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(ContextCompat.getColor(context, R.color.obd_dialog_text))
            setHintTextColor(ContextCompat.getColor(context, R.color.obd_dialog_text_secondary))
            setPadding(0, 0, 0, dp(context, 8))
        }
        val list = ListView(context)
        list.adapter = adapter

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 20), dp(context, 8), dp(context, 20), 0)
            addView(
                search,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            addView(
                list,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 360))
            )
        }

        val dialog = ObdDialogs.builder(context)
            .setTitle(title)
            .setView(root)
            .setNegativeButton(R.string.cancel_action, null)
            .create()

        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString().orEmpty().trim()
                visible = items.indices.filter {
                    query.isEmpty() || searchText(items[it]).contains(query, ignoreCase = true)
                }
                adapter.clear()
                adapter.addAll(visible.map { label(items[it]) })
                adapter.notifyDataSetChanged()
            }

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        list.setOnItemClickListener { _, _, position, _ ->
            visible.getOrNull(position)?.let(onPick)
            dialog.dismiss()
        }

        dialog.show()
        search.requestFocus()
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()
}
